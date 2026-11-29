<script setup lang="ts">
import { computed, ref } from 'vue'

import { AuthApiError } from '@/api/auth'
import {
  cancelUploadSession,
  completeUpload,
  createUploadSession,
  fetchJob,
  fetchUploadSession,
  putUploadPart,
  type JobView,
  type MediaPolicy,
  type UploadSession,
} from '@/api/media'

const props = defineProps<{
  open: boolean
  policy: MediaPolicy | null
}>()

const emit = defineEmits<{ close: []; uploaded: [] }>()

type Status = 'idle' | 'creating' | 'uploading' | 'paused' | 'processing' | 'done' | 'error'

const file = ref<File | null>(null)
const session = ref<UploadSession | null>(null)
const idempotencyKey = ref('')
const status = ref<Status>('idle')
const progress = ref(0)
const errorMessage = ref('')
const job = ref<JobView | null>(null)

let paused = false
let cancelled = false

const busy = computed(() => status.value === 'creating' || status.value === 'uploading')
const receivedCount = computed(() => session.value?.receivedParts.length ?? 0)
const totalParts = computed(() => session.value?.totalParts ?? 0)

function chooseFile(event: Event) {
  const input = event.target as HTMLInputElement
  const selected = input.files?.[0]
  if (!selected) return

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

async function start() {
  if (!file.value || !props.policy || status.value === 'uploading') return

  paused = false
  cancelled = false
  errorMessage.value = ''
  status.value = 'creating'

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
      return
    }

    if (current.sizeBytes !== file.value.size) {
      throw new Error('服务器会话与当前文件大小不一致，请重新选择原文件。')
    }

    const received = new Set(current.receivedParts.map((part) => part.partNo))
    progress.value = Math.round((received.size / current.totalParts) * 100)
    // shortcut: parts upload sequentially; add bounded concurrency when large files become common.
    for (let partNo = 0; partNo < current.totalParts; partNo += 1) {
      if (cancelled) return
      if (paused) {
        status.value = 'paused'
        return
      }
      if (received.has(partNo)) continue

      const startByte = partNo * current.chunkSizeBytes
      const endByte = Math.min(startByte + current.chunkSizeBytes, file.value.size)
      const blob = file.value.slice(startByte, endByte)
      const sha256 = await sha256Hex(await blob.arrayBuffer())
      const receipt = await putUploadPart(current.uploadId, partNo, blob, sha256)
      received.add(receipt.partNo)
      current.receivedParts = [...current.receivedParts, receipt]
      session.value = { ...current, receivedParts: [...current.receivedParts] }
      progress.value = Math.round((received.size / current.totalParts) * 100)
    }

    progress.value = 100
    status.value = 'processing'
    const completion = await completeUpload(current.uploadId)
    await pollJob(completion.jobId)
  } catch (error) {
    status.value = 'error'
    errorMessage.value = error instanceof AuthApiError || error instanceof Error
      ? error.message
      : '上传失败，请稍后重试。'
  }
}

async function pollJob(jobId: string) {
  for (let attempt = 0; attempt < 150; attempt += 1) {
    const current = await fetchJob(jobId)
    job.value = current
    if (current.status === 'SUCCEEDED') {
      status.value = 'done'
      emit('uploaded')
      return
    }
    if (current.status === 'FAILED') {
      status.value = 'error'
      errorMessage.value = current.failureMessage || '视频处理失败'
      return
    }
    await sleep(2000)
  }
  status.value = 'error'
  errorMessage.value = '处理超时，请稍后在素材库查看'
}

function pause() {
  if (!busy.value) return
  paused = true
  status.value = 'paused'
}

function cancel() {
  cancelled = true
  paused = false
  void cancelAndClose()
}

async function cancelAndClose() {
  const current = session.value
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
  return `${(value / 1024 / 1024).toFixed(1)} MB`
}
</script>

<template>
  <Teleport to="body">
    <div v-if="open" class="upload-backdrop" @click.self="close">
      <section class="upload-dialog" role="dialog" aria-modal="true" aria-labelledby="upload-title">
        <header class="upload-header">
          <h2 id="upload-title">添加视频</h2>
          <button class="upload-close" type="button" :disabled="busy" aria-label="关闭" @click="close">关闭</button>
        </header>

        <label class="upload-picker">
          <span>{{ file ? file.name : '选择 MP4 视频' }}</span>
          <input
            type="file"
            accept=".mp4,video/mp4"
            :disabled="busy"
            @change="chooseFile"
          >
        </label>
        <p v-if="file" class="auth-hint">
          {{ formatBytes(file.size) }}
        </p>

        <div v-if="session" class="upload-progress" aria-live="polite">
          <div class="upload-progress-track">
            <span :style="{ width: `${progress}%` }"></span>
          </div>
          <p class="auth-hint">
            已确认 {{ receivedCount }} / {{ totalParts }} 片 · {{ progress }}%
          </p>
        </div>

        <p v-if="errorMessage" class="auth-message auth-field-error" role="alert">{{ errorMessage }}</p>
        <p v-if="status === 'processing'" class="auth-message" role="status">处理中</p>
        <p v-if="status === 'done'" class="auth-message" role="status">处理完成</p>

        <div class="upload-actions">
          <button
            v-if="status === 'idle' || status === 'error'"
            class="primary"
            type="button"
            :disabled="!file || !policy"
            @click="start"
          >开始上传</button>
          <button v-else-if="status === 'paused'" class="primary" type="button" @click="start">继续上传</button>
          <button v-else-if="busy" class="upload-secondary" type="button" @click="pause">暂停</button>
          <button
            v-if="session && status !== 'processing' && status !== 'done'"
            class="upload-cancel"
            type="button"
            :disabled="status === 'creating'"
            @click="cancel"
          >取消上传</button>
          <button v-if="status === 'done'" class="upload-secondary" type="button" @click="close">完成</button>
        </div>
      </section>
    </div>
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
  background: rgb(20 16 40 / 44%);
}

.upload-dialog {
  width: min(100%, 520px);
  padding: 22px;
  border: 1px solid var(--line);
  border-radius: 16px;
  background: var(--panel);
  box-shadow: 0 24px 64px rgb(20 16 40 / 26%);
}

.upload-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 14px;
  margin-bottom: 12px;
}

.upload-header h2 {
  margin: 0;
}

.upload-close,
.upload-secondary,
.upload-cancel {
  padding: 7px 11px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--panel);
  color: var(--text);
  cursor: pointer;
}

.upload-close:disabled {
  cursor: wait;
  opacity: 0.5;
}

.upload-picker {
  display: block;
  margin: 16px 0 8px;
  padding: 22px;
  border: 1px dashed #b8aaf5;
  border-radius: 12px;
  background: var(--accent-soft);
  color: var(--accent);
  cursor: pointer;
  font-weight: 650;
  text-align: center;
}

.upload-picker input {
  display: none;
}

.upload-progress {
  margin: 14px 0;
}

.upload-progress-track {
  height: 8px;
  overflow: hidden;
  border-radius: 999px;
  background: var(--bg);
}

.upload-progress-track span {
  display: block;
  height: 100%;
  border-radius: inherit;
  background: var(--accent);
  transition: width 160ms ease;
}

.upload-actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 9px;
  margin-top: 16px;
}

.upload-cancel {
  color: var(--error);
}
</style>