<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'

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

onMounted(() => {
  void loadPolicy()
  void load()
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

async function startPlayback() {
  if (!detail.value || playbackLoading.value) return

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
  if (value === null || value < 0) return '待探测'
  const seconds = Math.floor(value / 1000)
  const hours = Math.floor(seconds / 3600)
  const minutes = Math.floor((seconds % 3600) / 60)
  const rest = seconds % 60
  if (hours > 0) {
    return `${hours}:${String(minutes).padStart(2, '0')}:${String(rest).padStart(2, '0')}`
  }
  return `${minutes}:${String(rest).padStart(2, '0')}`
}

function formatDate(value: string) {
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString()
}

</script>

<template>
  <section class="page media-page">
    <header class="page-header media-header">
      <h1>素材库</h1>
      <button class="primary" type="button" :disabled="!policy" @click="uploadOpen = true">
        添加视频
      </button>
    </header>

    <section class="media-toolbar" aria-label="素材筛选">
      <div class="media-search">
        <label for="media-search">搜索</label>
        <input
          id="media-search"
          v-model="filters.q"
          type="search"
          maxlength="100"
          placeholder="按素材名称搜索"
        >
      </div>
      <label class="media-select">
        状态
        <select v-model="filters.status">
          <option value="">全部</option>
          <option value="READY">可播放</option>
          <option value="PROBE_PENDING">处理中</option>
          <option value="FAILED">处理失败</option>
        </select>
      </label>
      <label class="media-select">
        排序
        <select v-model="filters.sort">
          <option value="CREATED_DESC">最近添加</option>
          <option value="NAME_ASC">名称</option>
        </select>
      </label>
      <div class="media-view" role="group" aria-label="视图">
        <button type="button" :aria-pressed="view === 'grid'" @click="view = 'grid'">网格</button>
        <button type="button" :aria-pressed="view === 'list'" @click="view = 'list'">列表</button>
      </div>
    </section>

    <section v-if="errorMessage" class="media-state media-error" role="alert">
      <h2>加载失败</h2>
      <p>{{ errorMessage }}</p>
      <button class="primary" type="button" @click="load">重试</button>
    </section>

    <section v-else-if="loading && items.length === 0" class="media-state" aria-live="polite">
      <h2>加载中</h2>
    </section>

    <section v-else-if="items.length === 0" class="media-state media-empty">
      <h2>{{ hasFilters ? '没有符合条件的素材' : '还没有素材' }}</h2>
      <button v-if="hasFilters" class="primary" type="button" @click="clearFilters">清除筛选</button>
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
        <button
          v-if="item.allowedActions.includes('DELETE')"
          class="media-card-delete"
          type="button"
          :aria-label="`删除 ${item.displayName}`"
          @click.stop="requestDelete(item)"
        >×</button>
        <div class="media-cover" aria-hidden="true">
          <span>{{ item.displayName.slice(0, 1).toUpperCase() }}</span>
        </div>
        <div class="media-card-body">
          <div class="media-card-title">
            <h2>{{ item.displayName }}</h2>
            <span :class="['media-status', item.status.toLowerCase()]">
              {{ statusLabel(item.status) }}
            </span>
          </div>
          <p class="media-meta">
            {{ formatDuration(item.durationMs) }} · {{ formatBytes(item.sizeBytes) }}
          </p>
          <p class="media-meta">{{ formatDate(item.createdAt) }}</p>
        </div>
      </article>
    </section>

    <nav v-if="!errorMessage && total > 0" class="media-pagination" aria-label="素材分页">
      <button type="button" :disabled="page <= 1 || loading" @click="goPage(page - 1)">上一页</button>
      <span>第 {{ page }} / {{ totalPages }} 页，共 {{ total }} 个素材</span>
      <button type="button" :disabled="page >= totalPages || loading" @click="goPage(page + 1)">下一页</button>
    </nav>
  </section>

  <div v-if="selectedId" class="media-drawer-backdrop" @click.self="closeDetail">
    <aside class="media-drawer" role="dialog" aria-modal="true" aria-labelledby="media-detail-title">
      <header class="media-drawer-header">
        <div>
          <p class="eyebrow">素材详情</p>
          <h2 id="media-detail-title">{{ detail?.displayName || selectedId }}</h2>
        </div>
        <button class="media-close" type="button" aria-label="关闭详情" @click="closeDetail">关闭</button>
      </header>

      <p v-if="detailLoading" class="media-state-text">正在加载详情…</p>
      <p v-else-if="detailError" class="media-state-text media-error-text" role="alert">{{ detailError }}</p>

      <template v-else-if="detail">
        <div class="media-detail-hero" aria-hidden="true">
          <span>{{ detail.displayName.slice(0, 1).toUpperCase() }}</span>
        </div>

        <dl class="media-facts">
          <div><dt>状态</dt><dd>{{ statusLabel(detail.status) }}</dd></div>
          <div><dt>时长</dt><dd>{{ formatDuration(detail.durationMs) }}</dd></div>
          <div><dt>大小</dt><dd>{{ formatBytes(detail.sizeBytes) }}</dd></div>
          <div><dt>版本</dt><dd>{{ detail.version }}</dd></div>
          <div><dt>原始名称</dt><dd>{{ detail.originalName }}</dd></div>
          <div><dt>容器/编码</dt><dd>{{ detail.container || '待探测' }} / {{ detail.videoCodec || '待探测' }}</dd></div>
          <div><dt>分辨率</dt><dd>{{ detail.width && detail.height ? `${detail.width} × ${detail.height}` : '待探测' }}</dd></div>
                  </dl>

        <section v-if="detail.status === 'READY'" class="media-playback">
          <video
            v-if="playbackUrl"
            class="media-player"
            :src="playbackUrl"
            controls
            playsinline
            @error="playbackFailed"
          ></video>
          <button
            v-else
            class="primary"
            type="button"
            :disabled="playbackLoading"
            @click="startPlayback"
          >{{ playbackLoading ? '加载中…' : '播放' }}</button>
          <p v-if="playbackError" class="auth-field-error" role="alert">{{ playbackError }}</p>
        </section>

        <section v-if="detail.failure" class="media-failure" role="alert">
          <h3>处理失败</h3>
          <p>{{ detail.failure.message }}</p>
          <code>{{ detail.failure.code }}</code>
        </section>

        <section v-if="!detail.deletion.canDelete" class="media-blockers">
          <h3>暂不可删除</h3>
          <p>{{ detail.deletion.blockers.join(', ') || '处理中' }}</p>
        </section>

        <section v-if="detail.allowedActions.includes('DELETE')" class="media-delete">
          <button
            class="media-delete-button"
            type="button"
            @click="requestDelete({ mediaId: detail.mediaId, displayName: detail.displayName, version: detail.version })"
          >删除</button>
        </section>
      </template>
    </aside>
  </div>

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
  gap: 16px;
}

.media-header {
  display: flex;
  max-width: none;
  align-items: flex-start;
  justify-content: space-between;
  gap: 20px;
}

.media-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  gap: 12px;
  padding: 14px;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: var(--panel);
}

.media-search {
  display: grid;
  flex: 1 1 220px;
  gap: 6px;
  font-size: 13px;
  font-weight: 650;
}

.media-search input,
.media-select select {
  min-height: 38px;
  padding: 7px 10px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--panel);
  color: var(--text);
  font: inherit;
}

.media-select {
  display: grid;
  gap: 6px;
  color: var(--muted);
  font-size: 13px;
  font-weight: 650;
}

.media-select select {
  min-width: 120px;
}

.media-view {
  display: flex;
  gap: 4px;
  padding: 4px;
  border: 1px solid var(--line);
  border-radius: 9px;
}

.media-view button {
  padding: 6px 10px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--muted);
  cursor: pointer;
}

.media-view button[aria-pressed='true'] {
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 650;
}


.media-state {
  padding: 42px 20px;
  border: 1px dashed var(--line);
  border-radius: 14px;
  text-align: center;
}

.media-state h2 {
  margin: 0 0 8px;
}

.media-state p {
  margin: 0 auto 14px;
  max-width: 520px;
  color: var(--muted);
}

.media-error {
  border-color: #e0b4ae;
  background: #fff8f6;
}

.media-results.grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
  gap: 14px;
}

.media-results.list {
  display: grid;
  gap: 10px;
}

.media-card {
  position: relative;
  display: flex;
  min-width: 0;
  overflow: hidden;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: var(--panel);
  cursor: pointer;
  text-align: left;
  transition: border-color 120ms ease, transform 120ms ease;
}

.media-card-delete {
  position: absolute;
  z-index: 2;
  top: 8px;
  right: 8px;
  display: grid;
  width: 30px;
  height: 30px;
  place-items: center;
  padding: 0;
  border: 0;
  border-radius: 50%;
  background: rgb(20 16 40 / 72%);
  color: #fff;
  cursor: pointer;
  font-size: 21px;
  line-height: 1;
  opacity: 0;
  pointer-events: none;
  transition: opacity 120ms ease, background 120ms ease;
}

.media-card:hover .media-card-delete,
.media-card:focus-within .media-card-delete {
  opacity: 1;
  pointer-events: auto;
}

.media-card-delete:hover {
  background: var(--error);
}

.media-card-delete:disabled {
  cursor: wait;
  opacity: 0.6;
}

.media-card:hover,
.media-card:focus-visible {
  border-color: #b8aaf5;
  transform: translateY(-1px);
}

.media-results.grid .media-card {
  flex-direction: column;
}

.media-results.list .media-card {
  align-items: center;
}

.media-cover {
  display: grid;
  min-height: 116px;
  flex: 0 0 116px;
  place-items: center;
  background:
    radial-gradient(circle at 30% 25%, rgb(255 178 36 / 34%), transparent 40%),
    linear-gradient(145deg, #262040, #4c3c8c);
  color: #fff;
  font-size: 34px;
  font-weight: 750;
}

.media-results.list .media-cover {
  min-height: 76px;
  flex-basis: 76px;
  font-size: 24px;
}

.media-card-body {
  min-width: 0;
  padding: 13px 14px;
}

.media-card-title {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
}

.media-card-title h2 {
  margin: 0;
  overflow: hidden;
  font-size: 15px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.media-status {
  flex: 0 0 auto;
  padding: 2px 7px;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 12px;
  font-weight: 650;
}

.media-status.ready {
  background: #eaf7ef;
  color: var(--ok);
}

.media-status.failed {
  background: #fff1ef;
  color: var(--error);
}

.media-meta {
  margin: 5px 0 0;
  color: var(--muted);
  font-size: 13px;
}

.media-pagination {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: center;
  gap: 12px;
  color: var(--muted);
  font-size: 13px;
}

.media-pagination button,
.media-close {
  padding: 7px 11px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--panel);
  color: var(--text);
  cursor: pointer;
}

.media-pagination button:disabled {
  cursor: not-allowed;
  opacity: 0.5;
}

.media-drawer-backdrop {
  position: fixed;
  z-index: 80;
  inset: 0;
  display: flex;
  justify-content: flex-end;
  background: rgb(20 16 40 / 42%);
}

.media-drawer {
  width: min(100%, 480px);
  height: 100%;
  overflow: auto;
  padding: 22px;
  background: var(--panel);
  box-shadow: -18px 0 44px rgb(20 16 40 / 20%);
}

.media-drawer-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 14px;
  margin-bottom: 16px;
}

.media-drawer-header h2 {
  margin: 0;
  overflow-wrap: anywhere;
  font-size: 22px;
}

.media-detail-hero {
  display: grid;
  min-height: 190px;
  place-items: center;
  border-radius: 12px;
  background:
    radial-gradient(circle at 30% 25%, rgb(255 178 36 / 30%), transparent 40%),
    linear-gradient(145deg, #262040, #4c3c8c);
  color: #fff;
  font-size: 54px;
  font-weight: 750;
}

.media-facts {
  display: grid;
  gap: 9px;
  margin: 18px 0;
}

.media-facts div {
  display: grid;
  grid-template-columns: 92px minmax(0, 1fr);
  gap: 10px;
  padding-bottom: 8px;
  border-bottom: 1px solid var(--line);
  font-size: 14px;
}

.media-facts dt {
  color: var(--muted);
}

.media-facts dd {
  margin: 0;
  overflow-wrap: anywhere;
}

.media-playback {
  display: grid;
  gap: 8px;
  margin: 14px 0;
}

.media-player {
  width: 100%;
  max-height: 300px;
  border-radius: 10px;
  background: #000;
}

.media-delete {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  padding-top: 12px;
  border-top: 1px solid var(--line);
}

.media-delete-button {
  padding: 8px 12px;
  border: 1px solid #e0b4ae;
  border-radius: 8px;
  background: var(--panel);
  color: var(--error);
  cursor: pointer;
}

.media-failure,
.media-blockers {
  margin: 14px 0;
  padding: 12px;
  border-radius: 10px;
  background: #fff8f6;
}

.media-failure h3,
.media-blockers h3 {
  margin: 0 0 6px;
  font-size: 15px;
}

.media-failure p,
.media-blockers p {
  margin: 0 0 6px;
  color: var(--muted);
  font-size: 13px;
  line-height: 1.6;
}

.media-failure code {
  font-size: 12px;
}

.media-state-text,
.media-error-text {
  color: var(--muted);
  font-size: 14px;
}

.media-error-text {
  color: var(--error);
}

@media (hover: none) {
  .media-card-delete {
    opacity: 1;
    pointer-events: auto;
  }
}

@media (max-width: 700px) {
  .media-header {
    flex-direction: column;
  }

  .media-header .primary {
    width: 100%;
  }

  .media-results.grid {
    grid-template-columns: repeat(auto-fill, minmax(160px, 1fr));
  }

  .media-drawer {
    width: 100%;
  }
}
</style>