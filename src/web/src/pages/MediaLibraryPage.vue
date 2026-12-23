<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'

import { AuthApiError } from '@/api/auth'
import {
  deleteMedia,
  fetchMediaDetail,
  fetchMediaList,
  fetchMediaPolicy,
  fetchPlaybackTicket,
  type MediaDetail,
  type MediaPolicy,
  type MediaSort,
  type MediaStatus,
  type MediaSummary,
} from '@/api/media'
import ConfirmDialog from '@/components/common/ConfirmDialog.vue'
import UploadDialog from '@/components/media/UploadDialog.vue'
import { useTasksStore } from '@/stores/tasks'

const router = useRouter()
const tasksStore = useTasksStore()

const statusOptions: ReadonlyArray<{ value: '' | MediaStatus; label: string }> = [
  { value: '', label: '全部' },
  { value: 'READY', label: '可播放' },
  { value: 'PROBE_PENDING', label: '处理中' },
  { value: 'FAILED', label: '失败' },
]

const filters = ref<{
  q: string
  status: '' | MediaStatus
  sort: MediaSort
}>({ q: '', status: '', sort: 'CREATED_DESC' })
const view = ref<'grid' | 'list'>('grid')
const page = ref(1)
const pageSize = 20
const items = ref<MediaSummary[]>([])
const total = ref(0)
const loading = ref(false)
const errorMessage = ref('')
const policy = ref<MediaPolicy | null>(null)
const uploadOpen = ref(false)

const selectedId = ref('')
const detail = ref<MediaDetail | null>(null)
const detailLoading = ref(false)
const detailError = ref('')
const playbackUrl = ref('')
const playbackLoading = ref(false)
const playbackError = ref('')

type DeleteTarget = { mediaId: string; displayName: string; version: number }
const deleteTarget = ref<DeleteTarget | null>(null)
const deleteDialogOpen = ref(false)
const deleteBusy = ref(false)
const deleteDialogError = ref('')

let loadSequence = 0
let detailSequence = 0
let searchTimer: number | undefined

const totalPages = computed(() => Math.max(1, Math.ceil(total.value / pageSize)))
const hasFilters = computed(() => Boolean(filters.value.q || filters.value.status))

function onGlobalKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape' && selectedId.value && !deleteDialogOpen.value) {
    closeDetail()
  }
}

onMounted(() => {
  document.addEventListener('keydown', onGlobalKeydown)
  void loadPolicy()
  void load()
})

onUnmounted(() => {
  document.removeEventListener('keydown', onGlobalKeydown)
  if (searchTimer !== undefined) window.clearTimeout(searchTimer)
})

watch(
  () => filters.value.q,
  () => {
    if (searchTimer !== undefined) window.clearTimeout(searchTimer)
    searchTimer = window.setTimeout(() => {
      page.value = 1
      void load()
    }, 250)
  },
)

watch(
  () => [filters.value.status, filters.value.sort],
  () => {
    page.value = 1
    void load()
  },
)

async function loadPolicy() {
  try {
    policy.value = await fetchMediaPolicy()
  } catch {
    // Policy is supplementary on this page; list errors are shown separately.
  }
}

async function load() {
  const sequence = ++loadSequence
  loading.value = true
  errorMessage.value = ''

  try {
    const result = await fetchMediaList({
      q: filters.value.q.trim() || undefined,
      status: filters.value.status || undefined,
      page: page.value,
      pageSize,
      sort: filters.value.sort,
    })
    if (sequence !== loadSequence) return
    items.value = result.items
    total.value = result.total
    if (!hasFilters.value) {
      tasksStore.setMediaTotal(result.total)
    }
  } catch (error) {
    if (sequence !== loadSequence) return
    items.value = []
    total.value = 0
    errorMessage.value = error instanceof AuthApiError
      ? error.message
      : '无法加载素材列表。'
  } finally {
    if (sequence === loadSequence) loading.value = false
  }
}

function goPage(next: number) {
  if (next < 1 || next > totalPages.value || loading.value) return
  page.value = next
  void load()
}

function clearFilters() {
  filters.value.q = ''
  filters.value.status = ''
  filters.value.sort = 'CREATED_DESC'
}

function jumpToWorkflow(mediaId: string, target: 'highlights' | 'narration') {
  closeDetail()
  void router.push({ name: target, query: { mediaId } })
}

async function openDetail(item: MediaSummary) {
  selectedId.value = item.mediaId
  detail.value = null
  detailError.value = ''
  detailLoading.value = true
  playbackUrl.value = ''
  playbackError.value = ''
  playbackLoading.value = false
  const sequence = ++detailSequence

  try {
    const result = await fetchMediaDetail(item.mediaId)
    if (sequence !== detailSequence) return
    detail.value = result
  } catch (error) {
    if (sequence !== detailSequence) return
    detailError.value = error instanceof AuthApiError
      ? error.message
      : '无法加载素材详情。'
  } finally {
    if (sequence === detailSequence) detailLoading.value = false
  }
}

function closeDetail() {
  detailSequence += 1
  selectedId.value = ''
  detail.value = null
  detailError.value = ''
  detailLoading.value = false
  playbackUrl.value = ''
  playbackError.value = ''
  playbackLoading.value = false
}

function requestDelete(item: DeleteTarget) {
  if (deleteBusy.value) return
  deleteTarget.value = item
  deleteDialogError.value = ''
  deleteDialogOpen.value = true
}

function cancelDelete() {
  if (deleteBusy.value) return
  deleteDialogOpen.value = false
  deleteTarget.value = null
  deleteDialogError.value = ''
}

async function confirmDelete() {
  const target = deleteTarget.value
  if (!target || deleteBusy.value) return

  deleteBusy.value = true
  deleteDialogError.value = ''
  try {
    await deleteMedia(target.mediaId, target.version)
    deleteDialogOpen.value = false
    deleteTarget.value = null
    if (selectedId.value === target.mediaId) closeDetail()
    await load()
  } catch (error) {
    deleteDialogError.value = error instanceof AuthApiError
      ? error.message
      : '删除失败'
  } finally {
    deleteBusy.value = false
  }
}

let playbackRetried = false

function startPlayback() {
  void loadPlaybackTicket(false)
}

async function loadPlaybackTicket(isRetry: boolean) {
  if (!detail.value || playbackLoading.value) return

  if (!isRetry) {
    playbackRetried = false
  }
  playbackLoading.value = true
  playbackError.value = ''
  try {
    const ticket = await fetchPlaybackTicket(detail.value.mediaId)
    playbackUrl.value = ticket.url
  } catch (error) {
    playbackError.value = error instanceof AuthApiError
      ? error.message
      : '播放失败'
  } finally {
    playbackLoading.value = false
  }
}

function playbackFailed() {
  if (!playbackRetried && detail.value) {
    playbackRetried = true
    void loadPlaybackTicket(true)
    return
  }
  playbackUrl.value = ''
  playbackError.value = '播放失败'
}

function statusLabel(status: MediaStatus) {
  if (status === 'READY') return '可播放'
  if (status === 'FAILED') return '处理失败'
  return '处理中'
}

function formatBytes(value: number) {
  if (value < 1024) return `${value} B`
  if (value < 1024 * 1024) return `${(value / 1024).toFixed(1)} KB`
  if (value < 1024 * 1024 * 1024) return `${(value / 1024 / 1024).toFixed(1)} MB`
  return `${(value / 1024 / 1024 / 1024).toFixed(2)} GB`
}

function formatDuration(value: number | null) {
  if (value === null || value < 0) return '探测中'
  const seconds = Math.floor(value / 1000)
  const hours = Math.floor(seconds / 3600)
  const minutes = Math.floor((seconds % 3600) / 60)
  const rest = seconds % 60
  if (hours > 0) {
    return `${hours}:${String(minutes).padStart(2, '0')}:${String(rest).padStart(2, '0')}`
  }
  return `${String(minutes).padStart(2, '0')}:${String(rest).padStart(2, '0')}`
}

function formatDate(value: string) {
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return value
  return new Intl.DateTimeFormat('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  }).format(date)
}

function coverTone(id: string, status: MediaStatus) {
  if (status === 'FAILED') return 'tone-failed'
  let hash = 0
  for (let i = 0; i < id.length; i += 1) {
    hash = ((hash << 5) - hash + id.charCodeAt(i)) | 0
  }
  return `tone-${Math.abs(hash) % 4}`
}
</script>

<template>
  <section class="page media-page">
    <header class="page-header">
      <h1>素材库</h1>
      <button class="primary" type="button" :disabled="!policy" @click="uploadOpen = true">
        <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" aria-hidden="true">
          <path d="M12 5v14M5 12h14" />
        </svg>
        添加视频
      </button>
    </header>

    <section class="media-toolbar" aria-label="素材筛选">
      <div class="toolbar-left">
        <div class="media-search">
          <svg class="search-icon" width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
            <circle cx="11" cy="11" r="7" />
            <path d="m20 20-3.5-3.5" />
          </svg>
          <input
            id="media-search"
            v-model="filters.q"
            type="search"
            maxlength="100"
            aria-label="搜索素材"
            placeholder="搜索素材名称…"
          >
        </div>

        <div class="segmented" role="group" aria-label="状态筛选">
          <button
            v-for="opt in statusOptions"
            :key="opt.value"
            type="button"
            class="seg-btn"
            :class="{ active: filters.status === opt.value }"
            :aria-pressed="filters.status === opt.value"
            @click="filters.status = opt.value"
          >{{ opt.label }}</button>
        </div>
      </div>

      <div class="toolbar-right">
        <select v-model="filters.sort" class="sort-select" aria-label="排序方式">
          <option value="CREATED_DESC">最近添加</option>
          <option value="NAME_ASC">名称 A–Z</option>
        </select>

        <div class="segmented" role="group" aria-label="视图切换">
          <button
            type="button"
            class="seg-btn icon-only"
            :class="{ active: view === 'grid' }"
            :aria-pressed="view === 'grid'"
            title="网格视图"
            aria-label="网格视图"
            @click="view = 'grid'"
          >
            <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
              <rect x="3" y="3" width="7" height="7" rx="1" />
              <rect x="14" y="3" width="7" height="7" rx="1" />
              <rect x="3" y="14" width="7" height="7" rx="1" />
              <rect x="14" y="14" width="7" height="7" rx="1" />
            </svg>
          </button>
          <button
            type="button"
            class="seg-btn icon-only"
            :class="{ active: view === 'list' }"
            :aria-pressed="view === 'list'"
            title="列表视图"
            aria-label="列表视图"
            @click="view = 'list'"
          >
            <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
              <line x1="8" y1="6" x2="21" y2="6" />
              <line x1="8" y1="12" x2="21" y2="12" />
              <line x1="8" y1="18" x2="21" y2="18" />
              <circle cx="4" cy="6" r="1" />
              <circle cx="4" cy="12" r="1" />
              <circle cx="4" cy="18" r="1" />
            </svg>
          </button>
        </div>
      </div>
    </section>

    <section v-if="errorMessage" class="media-state media-error" role="alert">
      <h2>加载失败</h2>
      <p>{{ errorMessage }}</p>
      <button class="primary" type="button" @click="load">重试</button>
    </section>

    <section v-else-if="loading && items.length === 0" class="media-skeleton-grid" aria-live="polite" aria-label="加载中">
      <div v-for="n in 6" :key="n" class="skeleton-card">
        <div class="skeleton-frame"></div>
        <div class="skeleton-body">
          <div class="skeleton-line wide"></div>
          <div class="skeleton-line short"></div>
        </div>
      </div>
    </section>

    <section v-else-if="items.length === 0" class="media-state media-empty">
      <h2>{{ hasFilters ? '没有符合条件的素材' : '还没有素材' }}</h2>
      <button v-if="hasFilters" class="btn-ghost" type="button" @click="clearFilters">清除筛选</button>
      <button v-else class="primary" type="button" :disabled="!policy" @click="uploadOpen = true">添加视频</button>
    </section>

    <section v-else :class="['media-results', view]" aria-live="polite">
      <article
        v-for="item in items"
        :key="item.mediaId"
        class="media-card"
        tabindex="0"
        role="button"
        @click="openDetail(item)"
        @keydown.enter.self="openDetail(item)"
      >
        <div :class="['media-cover', coverTone(item.mediaId, item.status)]">
          <div class="cover-reticle" aria-hidden="true">
            <svg width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5">
              <rect x="2.5" y="4.5" width="19" height="15" rx="2.5" />
              <path v-if="item.status === 'READY'" d="M10 9.2L15.2 12L10 14.8V9.2Z" fill="currentColor" stroke="none" />
              <path v-else-if="item.status === 'FAILED'" d="M10 10l4 4M14 10l-4 4" stroke-linecap="round" />
              <circle v-else cx="12" cy="12" r="2.2" />
            </svg>
          </div>

          <div v-if="item.status === 'READY' && view === 'grid'" class="cover-actions">
            <button
              type="button"
              class="cover-chip amber"
              @click.stop="jumpToWorkflow(item.mediaId, 'highlights')"
            >高光打点</button>
            <button
              type="button"
              class="cover-chip"
              @click.stop="jumpToWorkflow(item.mediaId, 'narration')"
            >AI 解说</button>
          </div>

          <button
            v-if="item.allowedActions.includes('DELETE')"
            class="media-card-delete"
            type="button"
            :aria-label="`删除 ${item.displayName}`"
            title="删除"
            @click.stop="requestDelete(item)"
          >
            <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" aria-hidden="true">
              <path d="M18 6 6 18M6 6l12 12" />
            </svg>
          </button>

          <span class="cover-duration mono">{{ formatDuration(item.durationMs) }}</span>

          <div v-if="item.status === 'PROBE_PENDING'" class="cover-probe-bar" aria-hidden="true">
            <span></span>
          </div>
        </div>

        <div class="media-card-body">
          <div class="media-card-title">
            <h2 :title="item.displayName">{{ item.displayName }}</h2>
            <span :class="['media-status', item.status.toLowerCase()]">
              <i class="status-dot" aria-hidden="true"></i>
              {{ statusLabel(item.status) }}
            </span>
          </div>

          <div class="media-card-footer">
            <span class="mono">{{ formatBytes(item.sizeBytes) }}</span>
            <span>{{ formatDate(item.createdAt) }}</span>
          </div>
        </div>

        <div v-if="view === 'list' && item.status === 'READY'" class="list-quick-actions">
          <button
            type="button"
            class="btn-ghost list-chip"
            @click.stop="jumpToWorkflow(item.mediaId, 'highlights')"
          >高光打点</button>
          <button
            type="button"
            class="btn-ghost list-chip"
            @click.stop="jumpToWorkflow(item.mediaId, 'narration')"
          >AI 解说</button>
        </div>
      </article>
    </section>

    <nav v-if="!errorMessage && total > 0" class="media-pagination" aria-label="素材分页">
      <button class="btn-ghost page-btn" type="button" :disabled="page <= 1 || loading" @click="goPage(page - 1)">上一页</button>
      <span class="mono">第 {{ page }} / {{ totalPages }} 页 · 共 {{ total }} 项</span>
      <button class="btn-ghost page-btn" type="button" :disabled="page >= totalPages || loading" @click="goPage(page + 1)">下一页</button>
    </nav>
  </section>

  <Teleport to="body">
    <Transition name="drawer">
      <div v-if="selectedId" class="media-drawer-backdrop" @click.self="closeDetail">
        <aside class="media-drawer" role="dialog" aria-modal="true" aria-labelledby="media-detail-title">
          <header class="media-drawer-header">
            <h2 id="media-detail-title">{{ detail?.displayName || selectedId }}</h2>
            <button class="btn-ghost drawer-close" type="button" aria-label="关闭详情" @click="closeDetail">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
                <path d="M18 6 6 18M6 6l12 12" />
              </svg>
            </button>
          </header>

          <div class="media-drawer-body">
            <p v-if="detailLoading" class="drawer-state">正在加载详情…</p>
            <p v-else-if="detailError" class="drawer-state drawer-error" role="alert">{{ detailError }}</p>

            <template v-else-if="detail">
              <div class="inspector-stage">
                <video
                  v-if="playbackUrl"
                  class="media-player"
                  :src="playbackUrl"
                  controls
                  autoplay
                  playsinline
                  @error="playbackFailed"
                ></video>

                <div v-else :class="['inspector-poster', coverTone(detail.mediaId, detail.status)]">
                  <button
                    v-if="detail.status === 'READY'"
                    class="poster-play"
                    type="button"
                    :disabled="playbackLoading"
                    :aria-label="playbackLoading ? '加载中' : '播放视频'"
                    @click="startPlayback"
                  >
                    <svg v-if="!playbackLoading" width="20" height="20" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
                      <path d="M8 5v14l11-7z" />
                    </svg>
                    <span v-else class="mono" style="font-size: 11px;">…</span>
                  </button>
                  <span v-else class="poster-status">{{ statusLabel(detail.status) }}</span>
                  <span class="cover-duration mono">{{ formatDuration(detail.durationMs) }}</span>
                </div>
              </div>

              <p v-if="playbackError" class="auth-message auth-field-error" role="alert">{{ playbackError }}</p>

              <div v-if="detail.status === 'READY'" class="inspector-handoff">
                <button
                  type="button"
                  class="primary"
                  @click="jumpToWorkflow(detail.mediaId, 'highlights')"
                >高光打点 →</button>
                <button
                  type="button"
                  class="btn-ghost"
                  @click="jumpToWorkflow(detail.mediaId, 'narration')"
                >AI 解说 →</button>
              </div>

              <section class="facts-section">
                <h3>技术参数</h3>
                <dl class="media-facts">
                  <div>
                    <dt>状态</dt>
                    <dd>{{ statusLabel(detail.status) }}</dd>
                  </div>
                  <div>
                    <dt>时长</dt>
                    <dd class="mono">{{ formatDuration(detail.durationMs) }}</dd>
                  </div>
                  <div>
                    <dt>大小</dt>
                    <dd class="mono">{{ formatBytes(detail.sizeBytes) }}</dd>
                  </div>
                  <div>
                    <dt>分辨率</dt>
                    <dd class="mono">{{ detail.width && detail.height ? `${detail.width} × ${detail.height}` : '待探测' }}</dd>
                  </div>
                  <div>
                    <dt>容器 / 视频</dt>
                    <dd class="mono">{{ detail.container || '待探测' }} / {{ detail.videoCodec || '待探测' }}</dd>
                  </div>
                  <div>
                    <dt>音频编码</dt>
                    <dd class="mono">{{ detail.audioCodec || '待探测' }}</dd>
                  </div>
                  <div>
                    <dt>版本号</dt>
                    <dd class="mono">v{{ detail.version }}</dd>
                  </div>
                  <div>
                    <dt>原始名称</dt>
                    <dd class="mono" :title="detail.originalName">{{ detail.originalName }}</dd>
                  </div>
                </dl>
              </section>

              <section v-if="detail.failure" class="inspector-alert error" role="alert">
                <strong>处理失败 · {{ detail.failure.code }}</strong>
                <p>{{ detail.failure.message }}</p>
              </section>

              <section v-if="!detail.deletion.canDelete" class="inspector-alert warn">
                <strong>暂不可删除</strong>
                <p>{{ detail.deletion.blockers.join('、') || '处理中' }}</p>
              </section>

              <section v-if="detail.allowedActions.includes('DELETE')" class="media-delete">
                <button
                  class="btn-danger"
                  type="button"
                  :disabled="!detail.deletion.canDelete"
                  @click="requestDelete({ mediaId: detail.mediaId, displayName: detail.displayName, version: detail.version })"
                >删除素材</button>
              </section>
            </template>
          </div>
        </aside>
      </div>
    </Transition>
  </Teleport>

  <UploadDialog
    :open="uploadOpen"
    :policy="policy"
    @close="uploadOpen = false"
    @uploaded="load"
  />

  <ConfirmDialog
    :open="deleteDialogOpen"
    title="删除素材"
    :message="`确定删除「${deleteTarget?.displayName || ''}」？`"
    confirm-label="删除"
    danger
    :loading="deleteBusy"
    :error="deleteDialogError"
    @cancel="cancelDelete"
    @confirm="confirmDelete"
  />
</template>

<style scoped>
.media-page {
  gap: 18px;
}

.media-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: var(--panel);
}

.toolbar-left,
.toolbar-right {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.toolbar-left {
  flex: 1 1 320px;
}

.media-search {
  position: relative;
  flex: 1 1 200px;
  max-width: 300px;
}

.search-icon {
  position: absolute;
  top: 50%;
  left: 11px;
  color: var(--muted);
  pointer-events: none;
  transform: translateY(-50%);
}

.media-search input {
  width: 100%;
  height: 34px;
  padding: 0 10px 0 34px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: transparent;
  color: var(--text);
  font-size: 13px;
  transition: border-color 150ms ease;
}

.media-search input::placeholder {
  color: var(--muted);
}

.media-search input:focus {
  border-color: var(--amber);
  outline: none;
}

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
  white-space: nowrap;
  cursor: pointer;
  transition: background-color 140ms ease, color 140ms ease;
}

.seg-btn.icon-only {
  display: grid;
  width: 28px;
  padding: 0;
  place-items: center;
}

.seg-btn:hover {
  color: var(--text);
}

.seg-btn.active {
  background: var(--elevated);
  color: var(--text);
  box-shadow: 0 1px 2px rgb(0 0 0 / 16%), inset 0 0 0 1px var(--line);
}

.sort-select {
  height: 34px;
  padding: 0 10px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--inset);
  color: var(--text-secondary);
  font-size: 12px;
  cursor: pointer;
}

.media-state {
  padding: 56px 20px;
  border: 1px dashed var(--line-strong);
  border-radius: 14px;
  text-align: center;
}

.media-state h2 {
  margin: 0 0 12px;
  font-size: 15px;
  font-weight: 600;
}

.media-state p {
  margin: 0 auto 14px;
  max-width: 480px;
  color: var(--text-secondary);
  font-size: 13px;
}

.media-error {
  border-color: var(--error-line);
  background: var(--error-soft);
}

.media-skeleton-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(280px, 1fr));
  gap: 16px;
}

.skeleton-card {
  overflow: hidden;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: var(--panel);
}

.skeleton-frame {
  aspect-ratio: 16 / 9;
  background: var(--inset);
  animation: studioPulse 1.6s ease-in-out infinite;
}

.skeleton-body {
  display: grid;
  gap: 8px;
  padding: 14px;
}

.skeleton-line {
  height: 12px;
  border-radius: 4px;
  background: var(--hover);
  animation: studioPulse 1.6s ease-in-out infinite;
}

.skeleton-line.wide {
  width: 68%;
}

.skeleton-line.short {
  width: 38%;
}

.media-results.grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(280px, 1fr));
  gap: 16px;
}

.media-results.list {
  display: grid;
  gap: 8px;
}

.media-card {
  position: relative;
  display: flex;
  min-width: 0;
  overflow: hidden;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: var(--panel);
  box-shadow: var(--shadow-card);
  cursor: pointer;
  text-align: left;
  transition: border-color 180ms var(--ease-spring), transform 200ms var(--ease-spring);
}

.media-card:hover,
.media-card:focus-visible {
  border-color: var(--line-strong);
  transform: translateY(-2px);
}

.media-card:active {
  transform: translateY(0) scale(0.992);
}

.media-results.grid .media-card {
  flex-direction: column;
}

.media-results.list .media-card {
  align-items: center;
  gap: 14px;
  padding: 10px;
}

.media-cover {
  position: relative;
  display: grid;
  aspect-ratio: 16 / 9;
  place-items: center;
  overflow: hidden;
  background: #0d0e12;
  color: rgb(255 255 255 / 38%);
}

.media-results.list .media-cover {
  width: 116px;
  flex: 0 0 116px;
  border-radius: 8px;
}

.tone-0 {
  background:
    radial-gradient(circle at 26% 36%, rgb(232 160 62 / 26%), transparent 46%),
    radial-gradient(circle at 76% 64%, rgb(56 162 175 / 20%), transparent 48%),
    linear-gradient(145deg, #0b0e14, #181614);
}

.tone-1 {
  background:
    radial-gradient(circle at 70% 30%, rgb(244 244 248 / 16%), transparent 44%),
    radial-gradient(circle at 30% 72%, rgb(232 160 62 / 18%), transparent 46%),
    linear-gradient(145deg, #0e1015, #17181d);
}

.tone-2 {
  background:
    radial-gradient(circle at 52% 48%, rgb(212 132 58 / 28%), transparent 52%),
    linear-gradient(155deg, #12151c, #1d1510);
}

.tone-3 {
  background:
    radial-gradient(circle at 35% 40%, rgb(196 158 106 / 20%), transparent 50%),
    linear-gradient(145deg, #111317, #191916);
}

.tone-failed {
  background:
    repeating-linear-gradient(0deg, rgb(229 83 75 / 9%) 0 1px, transparent 1px 7px),
    #181113;
  color: rgb(229 83 75 / 72%);
}

.cover-reticle {
  display: grid;
  width: 44px;
  height: 44px;
  place-items: center;
  border-radius: 50%;
  background: rgb(0 0 0 / 28%);
  transition: transform 180ms var(--ease-spring), color 180ms ease;
}

.media-card:hover .cover-reticle {
  color: #f4f4f6;
  transform: scale(1.06);
}

.cover-actions {
  position: absolute;
  top: 9px;
  left: 9px;
  z-index: 2;
  display: flex;
  gap: 5px;
  opacity: 0;
  transition: opacity 150ms ease;
}

.media-card:hover .cover-actions,
.media-card:focus-within .cover-actions {
  opacity: 1;
}

.cover-chip {
  padding: 4px 8px;
  border: 1px solid rgb(255 255 255 / 18%);
  border-radius: 6px;
  background: rgb(12 12 16 / 74%);
  color: #f4f4f6;
  font-size: 11px;
  font-weight: 560;
  backdrop-filter: blur(8px);
  cursor: pointer;
  transition: filter 140ms ease, background-color 140ms ease;
}

.cover-chip:hover {
  background: rgb(255 255 255 / 20%);
}

.cover-chip.amber {
  border-color: transparent;
  background: rgb(232 160 62 / 94%);
  color: #140e04;
}

.cover-chip.amber:hover {
  filter: brightness(1.08);
}

.media-card-delete {
  position: absolute;
  top: 9px;
  right: 9px;
  z-index: 2;
  display: grid;
  width: 26px;
  height: 26px;
  place-items: center;
  padding: 0;
  border: 1px solid rgb(255 255 255 / 14%);
  border-radius: 7px;
  background: rgb(12 12 16 / 72%);
  color: #f4f4f6;
  backdrop-filter: blur(8px);
  cursor: pointer;
  opacity: 0;
  pointer-events: none;
  transition: opacity 140ms ease, background-color 140ms ease, border-color 140ms ease;
}

.media-card:hover .media-card-delete,
.media-card:focus-within .media-card-delete {
  opacity: 1;
  pointer-events: auto;
}

.media-card-delete:hover {
  border-color: transparent;
  background: var(--error);
}

.cover-duration {
  position: absolute;
  right: 9px;
  bottom: 9px;
  padding: 2px 7px;
  border-radius: 6px;
  background: rgb(10 10 14 / 76%);
  color: #f4f4f6;
  font-size: 11px;
  backdrop-filter: blur(6px);
}

.cover-probe-bar {
  position: absolute;
  inset: auto 0 0;
  height: 3px;
  background: rgb(255 255 255 / 14%);
}

.cover-probe-bar span {
  display: block;
  width: 58%;
  height: 100%;
  background: var(--amber);
  animation: studioPulse 1.6s ease-in-out infinite;
}

.media-card-body {
  display: flex;
  min-width: 0;
  flex: 1;
  flex-direction: column;
  justify-content: space-between;
  gap: 8px;
  padding: 13px 14px;
}

.media-results.list .media-card-body {
  padding: 2px 0;
  gap: 5px;
}

.media-card-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.media-card-title h2 {
  margin: 0;
  overflow: hidden;
  font-size: 14px;
  font-weight: 600;
  letter-spacing: -0.01em;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.media-status {
  display: inline-flex;
  flex: 0 0 auto;
  align-items: center;
  gap: 5px;
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--amber-soft);
  color: var(--amber);
  font-size: 11px;
  font-weight: 580;
}

.status-dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: currentColor;
}

.media-status.ready {
  background: var(--ok-soft);
  color: var(--ok);
}

.media-status.failed {
  background: var(--error-soft);
  color: var(--error);
}

.media-card-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  color: var(--muted);
  font-size: 12px;
}

.list-quick-actions {
  display: flex;
  flex: 0 0 auto;
  gap: 6px;
}

.list-chip {
  min-height: 28px;
  padding: 0 10px;
  font-size: 12px;
}

.media-pagination {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: center;
  gap: 14px;
  margin-top: 6px;
  color: var(--muted);
  font-size: 12.5px;
}

.page-btn {
  min-height: 32px;
  padding: 0 12px;
  font-size: 12.5px;
}

.media-drawer-backdrop {
  position: fixed;
  z-index: 80;
  inset: 0;
  display: flex;
  justify-content: flex-end;
  background: var(--backdrop);
  backdrop-filter: blur(4px);
}

.media-drawer {
  display: flex;
  width: min(100%, 460px);
  height: 100%;
  flex-direction: column;
  border-left: 1px solid var(--line);
  background: var(--panel);
  box-shadow: var(--shadow-drawer);
}

.media-drawer-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 16px 20px;
  border-bottom: 1px solid var(--line);
}

.media-drawer-header h2 {
  margin: 0;
  overflow: hidden;
  font-size: 16.5px;
  font-weight: 620;
  letter-spacing: -0.02em;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.drawer-close {
  width: 32px;
  min-height: 32px;
  padding: 0;
  flex: 0 0 32px;
}

.media-drawer-body {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: 18px;
  overflow-y: auto;
  padding: 20px;
}

.drawer-state {
  margin: 24px 0;
  color: var(--muted);
  text-align: center;
}

.drawer-error {
  color: var(--error);
}

.inspector-stage {
  overflow: hidden;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: #000;
}

.media-player {
  display: block;
  width: 100%;
  aspect-ratio: 16 / 9;
  background: #000;
}

.inspector-poster {
  position: relative;
  display: grid;
  aspect-ratio: 16 / 9;
  place-items: center;
}

.poster-play {
  display: grid;
  width: 50px;
  height: 50px;
  place-items: center;
  padding-left: 3px;
  border: 1px solid rgb(255 255 255 / 22%);
  border-radius: 50%;
  background: rgb(12 12 16 / 74%);
  color: #fff;
  backdrop-filter: blur(8px);
  cursor: pointer;
  transition: transform 150ms ease, background-color 150ms ease;
}

.poster-play:hover:not(:disabled) {
  background: rgb(232 160 62 / 94%);
  border-color: transparent;
  color: #140e04;
  transform: scale(1.06);
}

.poster-status {
  padding: 4px 10px;
  border-radius: 999px;
  background: rgb(12 12 16 / 72%);
  color: #d6d6de;
  font-size: 12px;
}

.inspector-handoff {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
}

.facts-section h3 {
  margin: 0 0 10px;
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 600;
}

.media-facts {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;
  margin: 0;
}

.media-facts > div {
  min-width: 0;
  padding: 10px 11px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: var(--inset);
}

.media-facts dt {
  color: var(--muted);
  font-size: 11px;
}

.media-facts dd {
  margin: 3px 0 0;
  overflow: hidden;
  font-size: 12.5px;
  font-weight: 540;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.inspector-alert {
  padding: 12px 14px;
  border: 1px solid var(--line);
  border-radius: 10px;
  font-size: 12.5px;
}

.inspector-alert strong {
  display: block;
  margin-bottom: 4px;
}

.inspector-alert p {
  margin: 0;
  color: var(--text-secondary);
  line-height: 1.55;
}

.inspector-alert.error {
  border-color: var(--error-line);
  background: var(--error-soft);
}

.inspector-alert.error strong {
  color: var(--error);
}

.inspector-alert.warn {
  border-color: var(--amber-line);
  background: var(--amber-soft);
}

.inspector-alert.warn strong {
  color: var(--amber);
}

.media-delete {
  display: flex;
  justify-content: flex-end;
  padding-top: 14px;
  border-top: 1px solid var(--line);
}

.drawer-enter-active,
.drawer-leave-active {
  transition: opacity 220ms ease;
}

.drawer-enter-active .media-drawer,
.drawer-leave-active .media-drawer {
  transition: transform 280ms var(--ease-spring);
}

.drawer-enter-from,
.drawer-leave-to {
  opacity: 0;
}

.drawer-enter-from .media-drawer,
.drawer-leave-to .media-drawer {
  transform: translateX(100%);
}

@media (max-width: 640px) {
  .list-quick-actions {
    display: none;
  }

  .media-facts {
    grid-template-columns: 1fr;
  }
}
</style>