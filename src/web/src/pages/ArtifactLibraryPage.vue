<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'

import { deleteArtifact, downloadArtifact, fetchArtifacts, type Artifact, type ArtifactKind } from '@/api/artifacts'
import { AuthApiError } from '@/api/auth'
import { audioPlayback } from '@/api/wiki'
import {
  createPublishBatch,
  createPublishTarget,
  fetchPublishBatch,
  fetchPublishTargets,
  reconcilePublishBatch,
  retryPublishBatch,
  type PublishBatch,
  type PublishTarget,
} from '@/api/publish'
import ConfirmDialog from '@/components/common/ConfirmDialog.vue'

type Filter = 'ALL' | ArtifactKind

const filters: { value: Filter; label: string }[] = [
  { value: 'ALL', label: '全部' },
  { value: 'HIGHLIGHT_ZIP', label: '历史高光' },
  { value: 'NARRATION_MP4', label: 'AI 解说' },
  { value: 'SUBTITLE', label: '字幕包' },
  { value: 'AUDIO_MP3', label: '通勤听背' },
  { value: 'STUDY_NOTE_MD', label: '课程笔记' },
]

const route = useRoute()
const workspaceFilter = computed(() => typeof route.query.workspaceId === 'string' ? route.query.workspaceId : undefined)
const filter = ref<Filter>('ALL')
const items = ref<Artifact[]>([])
const loading = ref(false)
const loadError = ref('')
const page = ref(1)
const pageSize = 20
const total = ref(0)
const notice = ref('')
const pendingDelete = ref<Artifact | null>(null)
const deleting = ref(false)
const deleteError = ref('')
const downloadingId = ref('')
const selectedArtifactIds = ref<string[]>([])
const publishOpen = ref(false)
const targets = ref<PublishTarget[]>([])
const selectedTargetId = ref('')
const publishError = ref('')
const publishLoading = ref(false)
const activeBatch = ref<PublishBatch | null>(null)

let publishTimer: number | undefined
let publishSequence = 0

const totalPages = computed(() => Math.max(1, Math.ceil(total.value / pageSize)))

onMounted(() => {
  void loadArtifacts()
})
onUnmounted(stopPublishPolling)

watch(filter, () => {
  if (page.value === 1) {
    void loadArtifacts()
  } else {
    page.value = 1
  }
})

watch(page, () => {
  void loadArtifacts()
})

watch(workspaceFilter, () => { if (page.value === 1) void loadArtifacts(); else page.value = 1 })

async function loadArtifacts() {
  loading.value = true
  loadError.value = ''
  try {
    const result = await fetchArtifacts({
      kind: filter.value === 'ALL' ? undefined : filter.value,
      workspaceId: workspaceFilter.value,
      page: page.value,
      pageSize,
    })
    items.value = result.items
    total.value = result.total
    if (result.items.length === 0 && page.value > 1) {
      page.value = Math.max(1, page.value - 1)
    }
  } catch (error) {
    emptyList()
    loadError.value = error instanceof AuthApiError ? error.message : '无法加载成果'
  } finally {
    loading.value = false
  }
}

function emptyList() {
  items.value = []
  total.value = 0
}

async function download(item: Artifact) {
  if (downloadingId.value) return
  downloadingId.value = item.artifactId
  notice.value = ''
  try {
    await downloadArtifact(item.artifactId, item.fileName)
  } catch (error) {
    loadError.value = error instanceof AuthApiError ? error.message : '下载失败'
  } finally {
    downloadingId.value = ''
  }
}

function toggleArtifact(artifactId: string) {
  selectedArtifactIds.value = selectedArtifactIds.value.includes(artifactId)
    ? selectedArtifactIds.value.filter((id) => id !== artifactId)
    : [...selectedArtifactIds.value, artifactId]
}

async function openPublish() {
  if (selectedArtifactIds.value.length === 0) return
  publishOpen.value = true
  activeBatch.value = null
  publishError.value = ''
  try {
    targets.value = await fetchPublishTargets()
    if (!targets.value.some((target) => target.targetId === selectedTargetId.value)) {
      selectedTargetId.value = targets.value[0]?.targetId ?? ''
    }
  } catch (error) {
    publishError.value = error instanceof AuthApiError ? error.message : '无法加载发布目标'
  }
}

async function createLocalTarget() {
  if (publishLoading.value) return
  publishLoading.value = true
  publishError.value = ''
  try {
    const target = await createPublishTarget('本地发布')
    targets.value = [target, ...targets.value]
    selectedTargetId.value = target.targetId
  } catch (error) {
    publishError.value = error instanceof AuthApiError ? error.message : '无法创建发布目标'
  } finally {
    publishLoading.value = false
  }
}

async function startPublish() {
  if (!selectedTargetId.value || selectedArtifactIds.value.length === 0) return
  publishLoading.value = true
  publishError.value = ''
  try {
    const batch = await createPublishBatch(
      selectedTargetId.value,
      selectedArtifactIds.value,
    )
    activeBatch.value = batch
    pollBatch(batch.batchId)
  } catch (error) {
    publishError.value = error instanceof AuthApiError ? error.message : '无法创建发布批次'
  } finally {
    publishLoading.value = false
  }
}

function pollBatch(batchId: string) {
  stopPublishPolling()
  const seq = ++publishSequence
  const tick = async () => {
    if (seq !== publishSequence) return
    try {
      const batch = await fetchPublishBatch(batchId)
      if (seq !== publishSequence) return
      activeBatch.value = batch
      if (batch.status === 'QUEUED' || batch.status === 'RUNNING') {
        publishTimer = window.setTimeout(tick, 2000)
      } else if (batch.status === 'SUCCEEDED') {
        notice.value = '发布完成'
      }
    } catch (error) {
      if (seq !== publishSequence) return
      publishError.value = error instanceof AuthApiError ? error.message : '无法读取发布进度'
    }
  }
  void tick()
}

async function retryPublish() {
  if (!activeBatch.value) return
  publishLoading.value = true
  publishError.value = ''
  try {
    activeBatch.value = await retryPublishBatch(activeBatch.value.batchId)
    pollBatch(activeBatch.value.batchId)
  } catch (error) {
    publishError.value = error instanceof AuthApiError ? error.message : '重试失败'
  } finally {
    publishLoading.value = false
  }
}

async function reconcilePublish() {
  if (!activeBatch.value) return
  publishLoading.value = true
  publishError.value = ''
  try {
    activeBatch.value = await reconcilePublishBatch(activeBatch.value.batchId)
  } catch (error) {
    publishError.value = error instanceof AuthApiError ? error.message : '核对失败'
  } finally {
    publishLoading.value = false
  }
}

function stopPublishPolling() {
  publishSequence += 1
  if (publishTimer !== undefined) {
    window.clearTimeout(publishTimer)
    publishTimer = undefined
  }
}

function closePublish() {
  stopPublishPolling()
  publishOpen.value = false
  activeBatch.value = null
  publishError.value = ''
}

function publishStatusLabel(status: PublishBatch['status']) {
  const labels: Record<PublishBatch['status'], string> = {
    QUEUED: '排队中',
    RUNNING: '发布中',
    PARTIAL: '部分成功',
    SUCCEEDED: '已完成',
    FAILED: '失败',
    UNKNOWN: '待核对',
  }
  return labels[status]
}

function itemStatusLabel(status: string) {
  if (status === 'SENT') return '已发送'
  if (status === 'FAILED') return '失败'
  if (status === 'UNKNOWN') return '待核对'
  return '等待中'
}

function askDelete(item: Artifact) {
  pendingDelete.value = item
  deleteError.value = ''
}

async function confirmDelete() {
  if (!pendingDelete.value || deleting.value) return
  deleting.value = true
  deleteError.value = ''
  try {
    await deleteArtifact(pendingDelete.value.artifactId, pendingDelete.value.version)
    pendingDelete.value = null
    notice.value = '成果已删除'
    await loadArtifacts()
  } catch (error) {
    deleteError.value = error instanceof AuthApiError ? error.message : '删除失败'
  } finally {
    deleting.value = false
  }
}

function kindLabel(kind: ArtifactKind) {
  return filters.find((item) => item.value === kind)?.label ?? kind
}

function sourceLabel(item: Artifact) {
  if (item.sourceType === 'HIGHLIGHT_EXPORT') return '高光导出'
  if (item.sourceType === 'NARRATION_RENDER') return '解说合成'
  if (item.sourceType === 'STUDY_AUDIO') return '课程听背'
  if (item.sourceType === 'STUDY_NOTE') return '课程笔记'
  return item.sourceType
}

function formatSize(bytes: number) {
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / 1024 / 1024).toFixed(1)} MB`
  return `${(bytes / 1024 / 1024 / 1024).toFixed(1)} GB`
}

function formatTime(value: string) {
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return ''
  return new Intl.DateTimeFormat('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  }).format(date)
}
</script>

<template>
  <section class="page">
    <header class="page-header">
      <h1>成果库</h1>
      <div class="segmented" role="group" aria-label="成果类型筛选">
        <button
          v-for="item in filters"
          :key="item.value"
          type="button"
          class="seg-btn"
          :class="{ active: filter === item.value }"
          @click="filter = item.value"
        >{{ item.label }}</button>
      </div>
      <button
        class="primary"
        type="button"
        :disabled="selectedArtifactIds.length === 0"
        @click="openPublish"
      >
        发布选中 ({{ selectedArtifactIds.length }})
      </button>
    </header>

    <section v-if="publishOpen" class="publish-panel">
      <div class="publish-head">
        <strong>发布成果</strong>
        <button class="publish-close" type="button" aria-label="关闭发布" @click="closePublish">×</button>
      </div>
      <p class="publish-meta">已选 {{ selectedArtifactIds.length }} 个成果</p>
      <div class="publish-target-row">
        <select
          v-model="selectedTargetId"
          class="publish-select"
          aria-label="发布目标"
          :disabled="targets.length === 0"
        >
          <option v-if="targets.length === 0" value="">暂无发布目标</option>
          <option
            v-for="target in targets"
            :key="target.targetId"
            :value="target.targetId"
          >{{ target.name }}</option>
        </select>
        <button
          v-if="targets.length === 0"
          class="btn-ghost"
          type="button"
          :disabled="publishLoading"
          @click="createLocalTarget"
        >
          创建本地发布目标
        </button>
        <button
          class="primary"
          type="button"
          :disabled="!selectedTargetId || publishLoading"
          @click="startPublish"
        >
          {{ publishLoading ? '提交中…' : '开始发布' }}
        </button>
      </div>

      <p v-if="publishError" class="auth-message auth-field-error" role="alert">{{ publishError }}</p>

      <div v-if="activeBatch" class="publish-batch">
        <p class="publish-meta">
          {{ activeBatch.batchId }} · {{ publishStatusLabel(activeBatch.status) }}
        </p>
        <ul class="publish-items">
          <li v-for="item in activeBatch.items" :key="item.rowKey">
            <span class="publish-item-name">{{ item.fileName || item.rowKey }}</span>
            <span :class="['publish-item-status', item.status.toLowerCase()]">
              {{ itemStatusLabel(item.status) }}
            </span>
            <span v-if="item.lastError" class="publish-item-error">{{ item.lastError }}</span>
          </li>
        </ul>
        <div class="publish-actions">
          <button
            v-if="activeBatch.status === 'PARTIAL' || activeBatch.status === 'FAILED'"
            class="btn-ghost"
            type="button"
            :disabled="publishLoading"
            @click="retryPublish"
          >重试失败项</button>
          <button
            v-if="activeBatch.status === 'UNKNOWN'"
            class="btn-ghost"
            type="button"
            :disabled="publishLoading"
            @click="reconcilePublish"
          >核对 UNKNOWN</button>
        </div>
      </div>
    </section>

    <p v-if="notice" class="auth-message" role="status">{{ notice }}</p>
    <p v-if="loadError" class="auth-message auth-field-error" role="alert">{{ loadError }}</p>

    <section v-if="loading" class="artifacts-empty">
      <p class="empty-text">正在加载成果…</p>
    </section>

    <section v-else-if="items.length === 0" class="artifacts-empty">
      <div class="empty-icon" aria-hidden="true">
        <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round">
          <path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4" />
          <polyline points="7 10 12 15 17 10" />
          <line x1="12" y1="15" x2="12" y2="3" />
        </svg>
      </div>
      <h2>暂无已导出成果</h2>
      <div class="empty-actions">
        <RouterLink class="primary" :to="{ name: 'media' }">前往素材库</RouterLink>
      </div>
    </section>

    <section v-else class="artifact-card">
      <div class="artifact-head">
        <span>文件</span>
        <span>素材或课程</span>
        <span>来源</span>
        <span>大小</span>
        <span>生成时间</span>
        <span></span>
      </div>

      <article v-for="item in items" :key="item.artifactId" class="artifact-row">
        <div class="artifact-file">
          <input
            class="artifact-pick"
            type="checkbox"
            :checked="selectedArtifactIds.includes(item.artifactId)"
            :aria-label="`选择 ${item.fileName}`"
            @change="toggleArtifact(item.artifactId)"
          >
          <div class="artifact-file-text">
            <strong :title="item.fileName">{{ item.fileName }}</strong>
            <span>{{ kindLabel(item.kind) }}</span>
            <audio v-if="item.kind === 'AUDIO_MP3'" controls preload="none" style="max-width: 100%" :src="audioPlayback(item.artifactId)"></audio>
          </div>
        </div>
        <span class="artifact-media" :title="item.workspaceName || item.mediaName || undefined">{{ item.workspaceName || item.mediaName }}</span>
        <span class="artifact-source" :title="item.sourceUid">
          {{ sourceLabel(item) }} · {{ item.sourceUid.slice(-8) }}
        </span>
        <span class="mono artifact-size">{{ formatSize(item.sizeBytes) }}</span>
        <span class="mono artifact-time">{{ formatTime(item.createdAt) }}</span>
        <div class="artifact-actions">
          <button
            class="btn-ghost artifact-btn"
            type="button"
            :disabled="downloadingId === item.artifactId"
            @click="download(item)"
          >
            {{ downloadingId === item.artifactId ? '下载中…' : '下载' }}
          </button>
          <button class="artifact-delete" type="button" @click="askDelete(item)">删除</button>
        </div>
      </article>

      <div v-if="totalPages > 1" class="artifact-pager">
        <button class="btn-ghost" type="button" :disabled="page <= 1" @click="page -= 1">上一页</button>
        <span class="mono">{{ page }} / {{ totalPages }}</span>
        <button class="btn-ghost" type="button" :disabled="page >= totalPages" @click="page += 1">下一页</button>
      </div>
    </section>

    <ConfirmDialog
      :open="pendingDelete !== null"
      title="删除成果"
      :message="pendingDelete ? `确定删除「${pendingDelete.fileName}」？文件会在后台清理。` : ''"
      confirm-label="删除"
      danger
      :loading="deleting"
      :error="deleteError"
      @cancel="pendingDelete = null"
      @confirm="confirmDelete"
    />
  </section>
</template>

<style scoped>
.segmented {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 3px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: var(--inset);
}

.seg-btn {
  height: 28px;
  padding: 0 10px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--text-secondary);
  font-size: var(--fs-meta);
  font-weight: 540;
  cursor: pointer;
  transition: background-color 140ms ease, color 140ms ease;
}

.seg-btn:hover {
  color: var(--text);
}

.seg-btn.active {
  background: var(--elevated);
  color: var(--text);
  box-shadow: 0 1px 2px rgb(0 0 0 / 16%), inset 0 0 0 1px var(--line);
}

.artifacts-empty {
  display: grid;
  justify-items: center;
  gap: 14px;
  padding: 64px 20px;
  border: 1px dashed var(--line-strong);
  border-radius: 14px;
  text-align: center;
}

.empty-text {
  margin: 0;
  color: var(--muted);
  font-size: var(--fs-ui);
}

.empty-icon {
  display: grid;
  width: 44px;
  height: 44px;
  place-items: center;
  border: 1px solid var(--line);
  border-radius: 11px;
  background: var(--panel);
  color: var(--amber);
}

.artifacts-empty h2 {
  margin: 0;
  font-size: var(--fs-card-title);
  font-weight: 600;
}

.empty-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.artifact-card {
  overflow: hidden;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: var(--panel);
}

.artifact-head,
.artifact-row {
  display: grid;
  grid-template-columns: minmax(180px, 2fr) minmax(120px, 1.3fr) minmax(140px, 1.2fr) 80px 90px 120px;
  align-items: center;
  gap: 12px;
  padding: 10px 14px;
}

.artifact-head {
  border-bottom: 1px solid var(--line);
  background: var(--inset);
  color: var(--muted);
  font-size: var(--fs-micro);
}

.artifact-row {
  border-bottom: 1px solid var(--line);
  color: var(--text-secondary);
  font-size: var(--fs-meta);
}

.artifact-row:last-of-type {
  border-bottom: 0;
}

.artifact-row:hover {
  background: var(--hover);
}

.artifact-file {
  display: flex;
  min-width: 0;
  align-items: center;
  gap: 8px;
}

.artifact-file-text {
  display: grid;
  min-width: 0;
  gap: 2px;
}

.artifact-pick {
  flex: 0 0 auto;
  accent-color: var(--amber);
}

.artifact-file-text strong,
.artifact-media {
  overflow: hidden;
  color: var(--text);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.artifact-file-text span {
  color: var(--muted);
  font-size: var(--fs-micro);
}

.artifact-source {
  overflow: hidden;
  color: var(--muted);
  font-size: var(--fs-micro);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.artifact-size,
.artifact-time {
  color: var(--muted);
  font-size: var(--fs-micro);
}

.artifact-actions {
  display: flex;
  justify-content: flex-end;
  gap: 6px;
}

.artifact-btn {
  min-height: 28px;
  padding: 0 10px;
  font-size: var(--fs-meta);
}

.artifact-delete {
  min-height: 28px;
  padding: 0 8px;
  border: 1px solid transparent;
  border-radius: 7px;
  background: transparent;
  color: var(--muted);
  font-size: var(--fs-meta);
  cursor: pointer;
}

.artifact-delete:hover {
  border-color: var(--error-line);
  background: var(--error-soft);
  color: var(--error);
}

.artifact-pager {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 10px;
  padding: 12px 14px;
  border-top: 1px solid var(--line);
  color: var(--muted);
  font-size: var(--fs-meta);
}

.publish-panel {
  display: grid;
  gap: 10px;
  padding: 14px;
  border: 1px solid var(--amber-line);
  border-radius: 12px;
  background: var(--amber-soft);
}

.publish-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.publish-close {
  border: 0;
  background: transparent;
  color: var(--muted);
  font-size: var(--fs-title);
  line-height: 1;
  cursor: pointer;
}

.publish-close:hover {
  color: var(--error);
}

.publish-meta {
  margin: 0;
  color: var(--muted);
  font-size: var(--fs-micro);
}

.publish-target-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.publish-select {
  min-width: 180px;
  height: 32px;
  padding: 0 8px;
  border: 1px solid var(--line);
  border-radius: 7px;
  background: var(--panel);
  color: var(--text);
  font-size: var(--fs-meta);
}

.publish-batch {
  display: grid;
  gap: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--line);
}

.publish-items {
  display: grid;
  gap: 5px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.publish-items li {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  font-size: var(--fs-meta);
}

.publish-item-name {
  min-width: 0;
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.publish-item-status {
  flex: 0 0 auto;
  padding: 1px 7px;
  border-radius: 999px;
  background: var(--inset);
  color: var(--muted);
  font-size: var(--fs-micro);
}

.publish-item-status.sent {
  background: var(--ok-soft);
  color: var(--ok);
}

.publish-item-status.failed {
  background: var(--error-soft);
  color: var(--error);
}

.publish-item-status.unknown {
  background: var(--amber-soft);
  color: var(--amber);
}

.publish-item-error {
  flex: 1 0 100%;
  color: var(--error);
  font-size: var(--fs-micro);
}

.publish-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

@media (max-width: 900px) {
  .artifact-head {
    display: none;
  }

  .artifact-row {
    grid-template-columns: minmax(0, 1fr) auto;
    gap: 8px;
  }

  .artifact-media,
  .artifact-source,
  .artifact-size,
  .artifact-time {
    display: none;
  }
}
</style>
