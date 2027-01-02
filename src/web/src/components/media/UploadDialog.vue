<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'

import { AuthApiError } from '@/api/auth'
import {
  cancelUploadSession,
  completeUpload,
  createUploadSession,
  fetchJob,
  fetchUploadSession,
  putUploadPart,
  updateMediaFolder,
  type JobView,
  type MediaFolder,
  type MediaPolicy,
  type UploadSession,
} from '@/api/media'
import { useTasksStore } from '@/stores/tasks'

const props = withDefaults(defineProps<{
  open: boolean
  policy: MediaPolicy | null
  folders?: MediaFolder[]
  defaultFolderId?: string
}>(), {
  folders: () => [],
  defaultFolderId: '',
})

const emit = defineEmits<{ close: []; uploaded: [] }>()

type Status = 'idle' | 'creating' | 'uploading' | 'paused' | 'processing' | 'done' | 'error'

const tasksStore = useTasksStore()

const file = ref<File | null>(null)
const session = ref<UploadSession | null>(null)
const idempotencyKey = ref('')
const status = ref<Status>('idle')
const progress = ref(0)
const errorMessage = ref('')
const job = ref<JobView | null>(null)
const dragging = ref(false)
const targetFolderId = ref('')

let paused = false
let cancelled = false

const busy = computed(() => status.value === 'creating' || status.value === 'uploading')
const receivedCount = computed(() => session.value?.receivedParts.length ?? 0)
const totalParts = computed(() => session.value?.totalParts ?? 0)

const chunkBlocks = computed(() => {
  const total = totalParts.value
  if (total <= 0) return []
  const slots = Math.min(total, 24)
  const receivedRatio = receivedCount.value / total
  const doneSlots = Math.floor(receivedRatio * slots)
  return Array.from({ length: slots }, (_, idx) => {
    if (idx < doneSlots) return 'done'
    if (idx === doneSlots && status.value === 'uploading') return 'active'
    return 'pending'
  })
})

function onKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape' && props.open && !busy.value) {
    close()
  }
}

watch(() => props.open, (open) => {
  if (open) {
    targetFolderId.value = props.folders.some((folder) => folder.folderId === props.defaultFolderId)
      ? props.defaultFolderId
      : ''
    document.addEventListener('keydown', onKeydown)
  } else {
    document.removeEventListener('keydown', onKeydown)
  }
})

onUnmounted(() => {
  document.removeEventListener('keydown', onKeydown)
})

function syncTask(stage: string, taskStatus: 'running' | 'paused' | 'done' | 'error', pct: number | null) {
  if (!file.value || !idempotencyKey.value) return
  tasksStore.upsertTask({
    id: idempotencyKey.value,
    name: file.value.name,
    stage,
    progress: pct,
    status: taskStatus,
  })
}

function applySelectedFile(selected: File | undefined) {
  if (!selected || busy.value) return

  errorMessage.value = ''
  const extension = selected.name.split('.').pop()?.toLowerCase() ?? ''
  if (!props.policy?.allowedExtensions.includes(extension)) {
    errorMessage.value = `仅支持 ${props.policy?.allowedExtensions.join(', ') || 'mp4'} 文件。`
    file.value = null
    return
  }
  if (props.policy && selected.size > props.policy.maxFileBytes) {
    errorMessage.value = '文件超过当前大小限制。'
    file.value = null
    return
  }

  file.value = selected
  session.value = null
  idempotencyKey.value = crypto.randomUUID()
  status.value = 'idle'
  progress.value = 0
}

function chooseFile(event: Event) {
  const input = event.target as HTMLInputElement
  applySelectedFile(input.files?.[0])
}

function onDrop(event: DragEvent) {
  dragging.value = false
  if (busy.value) return
  applySelectedFile(event.dataTransfer?.files?.[0])
}

async function start() {
  if (!file.value || !props.policy || status.value === 'uploading') return

  paused = false
  cancelled = false
  errorMessage.value = ''
  status.value = 'creating'
  syncTask('创建上传会话', 'running', 0)

  try {
    let current = session.value
    if (!current || current.status === 'CANCELLED' || current.status === 'EXPIRED') {
      current = await createUploadSession({
        filename: file.value.name,
        sizeBytes: file.value.size,
        contentType: file.value.type || 'video/mp4',
      }, idempotencyKey.value)
      session.value = current
    }

    status.value = 'uploading'
    current = await fetchUploadSession(current.uploadId)
    session.value = current
    if (paused) {
      status.value = 'paused'
      syncTask('已暂停上传', 'paused', progress.value)
      return
    }

    if (current.sizeBytes !== file.value.size) {
      throw new Error('服务器会话与当前文件大小不一致，请重新选择原文件。')
    }

    const received = new Set(current.receivedParts.map((part) => part.partNo))
    progress.value = Math.round((received.size / current.totalParts) * 100)
    syncTask(`上传分片 ${received.size} / ${current.totalParts}`, 'running', progress.value)

    // shortcut: parts upload sequentially; add bounded concurrency when large files become common.
    for (let partNo = 0; partNo < current.totalParts; partNo += 1) {
      if (cancelled) return
      if (paused) {
        status.value = 'paused'
        syncTask(`已暂停 · ${received.size} / ${current.totalParts} 分片`, 'paused', progress.value)
        return
      }
      if (received.has(partNo)) continue

      const startByte = partNo * current.chunkSizeBytes
      const endByte = Math.min(startByte + current.chunkSizeBytes, file.value.size)
      const blob = file.value.slice(startByte, endByte)
      const sha256 = await sha256Hex(await blob.arrayBuffer())
      const receipt = await putPartWithRetry(current.uploadId, partNo, blob, sha256)
      if (cancelled) return
      received.add(receipt.partNo)
      current.receivedParts = [...current.receivedParts, receipt]
      session.value = { ...current, receivedParts: [...current.receivedParts] }
      progress.value = Math.round((received.size / current.totalParts) * 100)
      syncTask(`上传分片 ${received.size} / ${current.totalParts}`, 'running', progress.value)
    }

    progress.value = 100
    status.value = 'processing'
    syncTask('正在探测媒体信息', 'running', null)
    const completion = await completeUpload(current.uploadId)
    await pollJob(completion.jobId)
  } catch (error) {
    if (cancelled) return
    if (paused) {
      status.value = 'paused'
      syncTask(`已暂停 · ${receivedCount.value} / ${totalParts.value} 分片`, 'paused', progress.value)
      return
    }
    status.value = 'error'
    errorMessage.value = error instanceof AuthApiError || error instanceof Error
      ? error.message
      : '上传失败，请稍后重试。'
    syncTask(errorMessage.value, 'error', progress.value)
  }
}

async function putPartWithRetry(uploadId: string, partNo: number, blob: Blob, sha256: string) {
  for (let attempt = 0; ; attempt += 1) {
    if (cancelled || paused) throw new Error('上传已中断')
    try {
      return await putUploadPart(uploadId, partNo, blob, sha256)
    } catch (error) {
      const retryable = error instanceof AuthApiError && (error.status === 0 || error.status >= 500)
      if (attempt >= 2 || !retryable || cancelled || paused) throw error
      await sleep(500 * (attempt + 1))
    }
  }
}

async function pollJob(jobId: string) {
  for (let attempt = 0; attempt < 150; attempt += 1) {
    const current = await fetchJob(jobId)
    job.value = current
    if (current.status === 'SUCCEEDED') {
      if (targetFolderId.value) {
        try {
          await updateMediaFolder(current.mediaId, targetFolderId.value)
        } catch (error) {
          errorMessage.value = error instanceof Error
            ? `视频已上传，移动到文件夹失败：${error.message}`
            : '视频已上传，移动到文件夹失败'
          status.value = 'done'
          syncTask(errorMessage.value, 'error', 100)
          emit('uploaded')
          return
        }
      }
      status.value = 'done'
      syncTask('媒体探测完成', 'done', 100)
      emit('uploaded')
      return
    }
    if (current.status === 'FAILED') {
      status.value = 'error'
      errorMessage.value = current.failureMessage || '视频处理失败'
      syncTask(errorMessage.value, 'error', current.progressPercent)
      return
    }
    syncTask(current.stage || '正在探测媒体信息', 'running', current.progressPercent)
    await sleep(2000)
  }
  status.value = 'error'
  errorMessage.value = '处理超时，请稍后在素材库查看'
  syncTask(errorMessage.value, 'error', null)
}

function pause() {
  if (!busy.value) return
  paused = true
  status.value = 'paused'
  syncTask('正在暂停…', 'paused', progress.value)
}

function cancel() {
  cancelled = true
  paused = false
  void cancelAndClose()
}

async function cancelAndClose() {
  const current = session.value
  if (idempotencyKey.value) {
    tasksStore.removeTask(idempotencyKey.value)
  }
  if (current && (current.status === 'CREATED' || current.status === 'UPLOADING')) {
    try {
      await cancelUploadSession(current.uploadId)
    } catch {
      // The server is the source of truth; leave the session for expiry if this fails.
    }
  }
  reset()
  emit('close')
}

function close() {
  if (busy.value) return
  if (status.value === 'done') reset()
  emit('close')
}

function reset() {
  file.value = null
  session.value = null
  idempotencyKey.value = ''
  job.value = null
  status.value = 'idle'
  progress.value = 0
  errorMessage.value = ''
  dragging.value = false
  paused = false
  cancelled = false
}

function sleep(milliseconds: number) {
  return new Promise((resolve) => window.setTimeout(resolve, milliseconds))
}

async function sha256Hex(data: ArrayBuffer) {
  const digest = await crypto.subtle.digest('SHA-256', data)
  return [...new Uint8Array(digest)]
    .map((byte) => byte.toString(16).padStart(2, '0'))
    .join('')
}

function formatBytes(value: number) {
  if (value < 1024 * 1024) return `${(value / 1024).toFixed(1)} KB`
  if (value < 1024 * 1024 * 1024) return `${(value / 1024 / 1024).toFixed(1)} MB`
  return `${(value / 1024 / 1024 / 1024).toFixed(2)} GB`
}
</script>

<template>
  <Teleport to="body">
    <Transition name="upload-modal">
      <div v-if="open" class="upload-backdrop" @click.self="close">
        <section class="upload-dialog" role="dialog" aria-modal="true" aria-labelledby="upload-title">
          <header class="upload-header">
            <h2 id="upload-title">添加视频</h2>
            <button class="btn-ghost upload-close" type="button" :disabled="busy" aria-label="关闭" @click="close">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
                <path d="M18 6 6 18M6 6l12 12" />
              </svg>
            </button>
          </header>

          <label
            class="upload-picker"
            :class="{ dragging, selected: Boolean(file), disabled: busy }"
            @dragover.prevent="dragging = !busy"
            @dragleave.prevent="dragging = false"
            @drop.prevent="onDrop"
          >
            <span class="picker-icon" aria-hidden="true">
              <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8">
                <path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4" />
                <polyline points="17 8 12 3 7 8" />
                <line x1="12" y1="3" x2="12" y2="15" />
              </svg>
            </span>
            <span class="picker-name">{{ file ? file.name : '拖拽或点击选择视频文件' }}</span>
            <span class="picker-meta mono">
              <template v-if="file">{{ formatBytes(file.size) }}</template>
              <template v-else-if="policy">
                最大 {{ formatBytes(policy.maxFileBytes) }} · {{ policy.allowedExtensions.map((e) => e.toUpperCase()).join(' / ') }}
              </template>
              <template v-else>MP4</template>
            </span>
            <input
              type="file"
              :accept="policy ? policy.allowedExtensions.map((e) => `.${e}`).join(',') : '.mp4,video/mp4'"
              :disabled="busy"
              @change="chooseFile"
            >
          </label>

          <label v-if="folders.length > 0" class="upload-folder-field">
            <span>保存到</span>
            <select v-model="targetFolderId" :disabled="busy" aria-label="保存到文件夹">
              <option value="">未分类</option>
              <option v-for="folder in folders" :key="folder.folderId" :value="folder.folderId">
                {{ folder.name }}
              </option>
            </select>
          </label>

          <div v-if="session" class="upload-progress" aria-live="polite">
            <div class="progress-head">
              <span>
                {{
                  status === 'processing'
                    ? (job?.stage || '正在探测媒体信息…')
                    : status === 'done'
                      ? '处理完成'
                      : status === 'paused'
                        ? '已暂停'
                        : '正在上传分片…'
                }}
              </span>
              <span class="mono progress-pct">{{ progress }}%</span>
            </div>

            <div class="chunk-strip" :style="{ gridTemplateColumns: `repeat(${chunkBlocks.length}, minmax(0, 1fr))` }">
              <span v-for="(block, idx) in chunkBlocks" :key="idx" :class="['chunk-block', block]"></span>
            </div>

            <div class="progress-foot mono">
              <span>已确认 {{ receivedCount }} / {{ totalParts }} 分片</span>
            </div>
          </div>

          <p v-if="errorMessage" class="auth-message auth-field-error" role="alert">{{ errorMessage }}</p>
          <p v-else-if="status === 'done'" class="upload-done" role="status">上传并处理完成</p>

          <div class="upload-actions">
            <button v-if="busy" class="btn-ghost" type="button" @click="pause">暂停</button>
            <button
              v-if="session && status !== 'processing' && status !== 'done'"
              class="btn-danger"
              type="button"
              :disabled="status === 'creating'"
              @click="cancel"
            >取消上传</button>
            <button
              v-if="status === 'idle' || status === 'error'"
              class="primary"
              type="button"
              :disabled="!file || !policy"
              @click="start"
            >开始上传</button>
            <button v-else-if="status === 'paused'" class="primary" type="button" @click="start">继续上传</button>
            <button v-else-if="status === 'done'" class="primary" type="button" @click="close">完成</button>
          </div>
        </section>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.upload-backdrop {
  position: fixed;
  z-index: 90;
  inset: 0;
  display: grid;
  place-items: center;
  padding: 16px;
  background: var(--backdrop);
  backdrop-filter: blur(4px);
}

.upload-dialog {
  display: grid;
  gap: 16px;
  width: min(100%, 490px);
  padding: 20px;
  border: 1px solid var(--line-strong);
  border-radius: 16px;
  background: var(--elevated);
  box-shadow: var(--shadow-popover);
}

.upload-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.upload-header h2 {
  margin: 0;
  font-size: var(--fs-card-title);
  font-weight: 620;
  letter-spacing: -0.02em;
}

.upload-close {
  width: 32px;
  min-height: 32px;
  padding: 0;
}

.upload-picker {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  padding: 26px 20px;
  border: 1px dashed var(--line-strong);
  border-radius: 12px;
  background: var(--inset);
  text-align: center;
  cursor: pointer;
  transition: border-color 150ms ease, background-color 150ms ease;
}

.upload-picker:hover:not(.disabled),
.upload-picker.dragging,
.upload-picker.selected {
  border-color: var(--amber-line);
}

.upload-picker.disabled {
  cursor: default;
  opacity: 0.72;
}

.upload-picker input {
  display: none;
}

.picker-icon {
  display: grid;
  width: 40px;
  height: 40px;
  place-items: center;
  border: 1px solid var(--line);
  border-radius: 10px;
  background: var(--panel);
  color: var(--amber);
}

.picker-name {
  max-width: 100%;
  overflow: hidden;
  font-size: var(--fs-ui);
  font-weight: 560;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.picker-meta {
  color: var(--muted);
  font-size: var(--fs-meta);
}

.upload-folder-field {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  color: var(--text-secondary);
  font-size: var(--fs-meta);
}

.upload-folder-field select {
  min-width: 0;
  flex: 0 1 220px;
  height: 32px;
  padding: 0 8px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--inset);
  color: var(--text);
  font-size: var(--fs-meta);
}

.upload-progress {
  display: grid;
  gap: 10px;
  padding: 14px;
  border: 1px solid var(--line);
  border-radius: 11px;
  background: var(--panel);
}

.progress-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: var(--fs-meta);
  font-weight: 550;
}

.progress-pct {
  color: var(--amber);
  font-weight: 620;
}

.chunk-strip {
  display: grid;
  gap: 4px;
}

.chunk-block {
  height: 8px;
  border-radius: 3px;
  background: var(--inset);
  transition: background-color 150ms ease;
}

.chunk-block.done {
  background: var(--ok);
}

.chunk-block.active {
  background: var(--amber);
  animation: studioPulse 1.2s ease-in-out infinite;
}

.progress-foot {
  color: var(--muted);
  font-size: var(--fs-micro);
}

.upload-done {
  margin: 0;
  padding: 10px 12px;
  border: 1px solid var(--ok-line);
  border-radius: 9px;
  background: var(--ok-soft);
  color: var(--ok);
  font-size: var(--fs-ui);
  font-weight: 560;
}

.upload-actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 8px;
}

.upload-modal-enter-active,
.upload-modal-leave-active {
  transition: opacity 180ms ease;
}

.upload-modal-enter-active .upload-dialog,
.upload-modal-leave-active .upload-dialog {
  transition: transform 220ms var(--ease-spring), opacity 180ms ease;
}

.upload-modal-enter-from,
.upload-modal-leave-to {
  opacity: 0;
}

.upload-modal-enter-from .upload-dialog,
.upload-modal-leave-to .upload-dialog {
  opacity: 0;
  transform: translateY(8px) scale(0.98);
}
</style>