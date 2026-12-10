<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'

import { deleteArtifact, downloadArtifact, fetchArtifacts, type Artifact, type ArtifactKind } from '@/api/artifacts'
import { AuthApiError } from '@/api/auth'
import ConfirmDialog from '@/components/common/ConfirmDialog.vue'

type Filter = 'ALL' | ArtifactKind

const filters: { value: Filter; label: string }[] = [
  { value: 'ALL', label: '全部' },
  { value: 'HIGHLIGHT_ZIP', label: '高光成片' },
  { value: 'NARRATION_MP4', label: 'AI 解说' },
  { value: 'SUBTITLE', label: '字幕包' },
]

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

const totalPages = computed(() => Math.max(1, Math.ceil(total.value / pageSize)))

onMounted(() => {
  void loadArtifacts()
})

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

async function loadArtifacts() {
  loading.value = true
  loadError.value = ''
  try {
    const result = await fetchArtifacts({
      kind: filter.value === 'ALL' ? undefined : filter.value,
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
    </header>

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
        <RouterLink class="btn-ghost" :to="{ name: 'highlights' }">前往高光打点</RouterLink>
      </div>
    </section>

    <section v-else class="artifact-card">
      <div class="artifact-head">
        <span>文件</span>
        <span>来源素材</span>
        <span>来源</span>
        <span>大小</span>
        <span>生成时间</span>
        <span></span>
      </div>

      <article v-for="item in items" :key="item.artifactId" class="artifact-row">
        <div class="artifact-file">
          <strong :title="item.fileName">{{ item.fileName }}</strong>
          <span>{{ kindLabel(item.kind) }}</span>
        </div>
        <span class="artifact-media" :title="item.mediaName">{{ item.mediaName }}</span>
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
  font-size: 12px;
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
  font-size: 13px;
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
  font-size: 15px;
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
  font-size: 11.5px;
}

.artifact-row {
  border-bottom: 1px solid var(--line);
  color: var(--text-secondary);
  font-size: 12.5px;
}

.artifact-row:last-of-type {
  border-bottom: 0;
}

.artifact-row:hover {
  background: var(--hover);
}

.artifact-file {
  display: grid;
  min-width: 0;
  gap: 2px;
}

.artifact-file strong,
.artifact-media {
  overflow: hidden;
  color: var(--text);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.artifact-file span {
  color: var(--muted);
  font-size: 11px;
}

.artifact-source {
  overflow: hidden;
  color: var(--muted);
  font-size: 11.5px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.artifact-size,
.artifact-time {
  color: var(--muted);
  font-size: 11.5px;
}

.artifact-actions {
  display: flex;
  justify-content: flex-end;
  gap: 6px;
}

.artifact-btn {
  min-height: 28px;
  padding: 0 10px;
  font-size: 12px;
}

.artifact-delete {
  min-height: 28px;
  padding: 0 8px;
  border: 1px solid transparent;
  border-radius: 7px;
  background: transparent;
  color: var(--muted);
  font-size: 12px;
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
  font-size: 12px;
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