<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'

import { AuthApiError } from '@/api/auth'
import {
  createMediaFolder,
  deleteMedia,
  deleteMediaFolder,
  fetchMediaDetail,
  fetchMediaFolders,
  fetchMediaList,
  fetchMediaPolicy,
  fetchPlaybackTicket,
  renameMediaFolder,
  updateMediaFolder,
  type MediaDetail,
  type MediaFolder,
  type MediaPolicy,
  type MediaSort,
  type MediaStatus,
  type MediaSummary,
} from '@/api/media'
import {
  createStudyWorkspace,
  fetchStudyWorkspace,
  fetchStudyWorkspaces,
  updateStudyWorkspace,
  type StudyWorkspaceSummary,
} from '@/api/study'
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

const UNFILED_FOLDER = 'UNFILED'

const filters = ref<{
  q: string
  status: '' | MediaStatus
  sort: MediaSort
}>({ q: '', status: '', sort: 'CREATED_DESC' })
const folders = ref<MediaFolder[]>([])
const foldersLoading = ref(false)
const unfiledCount = ref(0)
const totalMediaCount = ref(0)
const selectedFolderId = ref('')
const folderActionError = ref('')
const movingMediaId = ref('')
const folderDialogOpen = ref(false)
const folderDialogMode = ref<'create' | 'rename'>('create')
const folderDialogTarget = ref<MediaFolder | null>(null)
const folderNameInput = ref('')
const folderNameInputRef = ref<HTMLInputElement | null>(null)
const folderDialogError = ref('')
const folderDialogBusy = ref(false)
const deleteFolderTarget = ref<MediaFolder | null>(null)
const deleteFolderDialogOpen = ref(false)
const deleteFolderBusy = ref(false)
const deleteFolderError = ref('')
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
const videoRef = ref<HTMLVideoElement | null>(null)
const playbackUrl = ref('')
const playbackLoading = ref(false)
const playbackError = ref('')

type DeleteTarget = { mediaId: string; displayName: string; version: number }
const deleteTarget = ref<DeleteTarget | null>(null)
const deleteDialogOpen = ref(false)
const deleteBusy = ref(false)
const deleteDialogError = ref('')

// Add to course dialog state
const courseTarget = ref<{ mediaId: string; displayName: string } | null>(null)
const courseDialogOpen = ref(false)
const courseWorkspaces = ref<StudyWorkspaceSummary[]>([])
const courseLoading = ref(false)
const courseMode = ref<'existing' | 'create'>('existing')
const selectedCourseId = ref('')
const newCourseName = ref('')
const newCourseCategory = ref('')
const courseBusy = ref(false)
const courseError = ref('')
const courseAddedResult = ref<{ workspaceId: string; name: string; alreadyIn: boolean } | null>(null)

let loadSequence = 0
let detailSequence = 0
let ticketSequence = 0
let searchTimer: number | undefined

const totalPages = computed(() => Math.max(1, Math.ceil(total.value / pageSize)))
const hasFilters = computed(() => Boolean(filters.value.q || filters.value.status))
const selectedFolder = computed(() =>
  folders.value.find((folder) => folder.folderId === selectedFolderId.value) ?? null,
)
const defaultUploadFolderId = computed(() => selectedFolder.value?.folderId ?? '')
const emptyStateTitle = computed(() => {
  if (hasFilters.value) return '没有符合条件的素材'
  if (selectedFolderId.value === UNFILED_FOLDER) return '未分类暂无素材'
  if (selectedFolder.value) return '该文件夹暂无素材'
  return '还没有素材'
})

function onGlobalKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape' && courseDialogOpen.value) {
    closeCourseDialog()
    return
  }
  if (event.key === 'Escape' && selectedId.value && !deleteDialogOpen.value) {
    closeDetail()
  }
}

onMounted(() => {
  document.addEventListener('keydown', onGlobalKeydown)
  void loadPolicy()
  void loadFolders()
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

async function loadFolders() {
  foldersLoading.value = true
  folderActionError.value = ''
  try {
    const result = await fetchMediaFolders()
    folders.value = result.items
    unfiledCount.value = result.unfiledCount
    totalMediaCount.value = result.totalCount
    if (
      selectedFolderId.value
      && selectedFolderId.value !== UNFILED_FOLDER
      && !result.items.some((folder) => folder.folderId === selectedFolderId.value)
    ) {
      selectedFolderId.value = ''
    }
  } catch (error) {
    folderActionError.value = error instanceof AuthApiError
      ? error.message
      : '无法加载文件夹。'
  } finally {
    foldersLoading.value = false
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
      folderId: selectedFolderId.value || undefined,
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

async function selectFolder(folderId: string) {
  if (selectedFolderId.value === folderId) return
  selectedFolderId.value = folderId
  folderActionError.value = ''
  page.value = 1
  await load()
}

function openCreateFolder() {
  folderDialogMode.value = 'create'
  folderDialogTarget.value = null
  folderNameInput.value = ''
  folderDialogError.value = ''
  folderDialogOpen.value = true
  void focusFolderNameInput()
}

function openRenameFolder(folder: MediaFolder) {
  folderDialogMode.value = 'rename'
  folderDialogTarget.value = folder
  folderNameInput.value = folder.name
  folderDialogError.value = ''
  folderDialogOpen.value = true
  void focusFolderNameInput()
}

async function focusFolderNameInput() {
  await nextTick()
  folderNameInputRef.value?.focus()
  folderNameInputRef.value?.select()
}

function closeFolderDialog() {
  if (folderDialogBusy.value) return
  folderDialogOpen.value = false
  folderDialogError.value = ''
}

async function submitFolderDialog() {
  if (folderDialogBusy.value) return
  const name = folderNameInput.value.trim()
  if (!name) {
    folderDialogError.value = '请输入文件夹名称'
    return
  }
  if ([...name].length > 80) {
    folderDialogError.value = '文件夹名称最长 80 个字符'
    return
  }
  folderDialogBusy.value = true
  folderDialogError.value = ''
  try {
    if (folderDialogMode.value === 'create') {
      const created = await createMediaFolder(name)
      folderDialogOpen.value = false
      await loadFolders()
      await selectFolder(created.folderId)
    } else {
      const target = folderDialogTarget.value
      if (!target) return
      const updated = await renameMediaFolder(target.folderId, name)
      folderDialogOpen.value = false
      await loadFolders()
      if (detail.value?.folderId === updated.folderId) {
        detail.value = { ...detail.value, folderName: updated.name }
      }
      await load()
    }
  } catch (error) {
    folderDialogError.value = error instanceof AuthApiError ? error.message : '操作失败'
  } finally {
    folderDialogBusy.value = false
  }
}

function requestDeleteFolder(folder: MediaFolder) {
  deleteFolderTarget.value = folder
  deleteFolderError.value = ''
  deleteFolderDialogOpen.value = true
}

function cancelDeleteFolder() {
  if (deleteFolderBusy.value) return
  deleteFolderDialogOpen.value = false
  deleteFolderTarget.value = null
  deleteFolderError.value = ''
}

async function confirmDeleteFolder() {
  const target = deleteFolderTarget.value
  if (!target || deleteFolderBusy.value) return
  deleteFolderBusy.value = true
  deleteFolderError.value = ''
  try {
    const wasSelected = selectedFolderId.value === target.folderId
    await deleteMediaFolder(target.folderId)
    deleteFolderDialogOpen.value = false
    deleteFolderTarget.value = null
    if (detail.value?.folderId === target.folderId) {
      detail.value = { ...detail.value, folderId: null, folderName: null }
    }
    await loadFolders()
    if (wasSelected) {
      selectedFolderId.value = ''
      page.value = 1
    }
    await load()
  } catch (error) {
    deleteFolderError.value = error instanceof AuthApiError ? error.message : '删除失败'
  } finally {
    deleteFolderBusy.value = false
  }
}

async function moveMedia(mediaId: string, folderId: string): Promise<boolean> {
  if (movingMediaId.value) return false
  movingMediaId.value = mediaId
  folderActionError.value = ''
  try {
    const result = await updateMediaFolder(mediaId, folderId || null)
    if (detail.value?.mediaId === mediaId) {
      detail.value = {
        ...detail.value,
        folderId: result.folderId,
        folderName: result.folderName,
      }
    }
    await loadFolders()
    await load()
    return true
  } catch (error) {
    folderActionError.value = error instanceof AuthApiError ? error.message : '移动失败'
    return false
  } finally {
    movingMediaId.value = ''
  }
}

async function onCardFolderChange(item: MediaSummary, event: Event) {
  const select = event.target as HTMLSelectElement
  const previous = item.folderId || ''
  const moved = await moveMedia(item.mediaId, select.value)
  if (!moved) select.value = previous
}

async function onDetailFolderChange(event: Event) {
  const select = event.target as HTMLSelectElement
  if (!detail.value) return
  const previous = detail.value.folderId || ''
  const moved = await moveMedia(detail.value.mediaId, select.value)
  if (!moved) select.value = previous
}

async function onUploaded() {
  await loadFolders()
  await load()
}

function jumpToNarration(mediaId: string) {
  closeDetail()
  void router.push({ name: 'narration', query: { mediaId } })
}

async function openCourseDialog(item: { mediaId: string; displayName: string }) {
  courseTarget.value = item
  courseDialogOpen.value = true
  courseError.value = ''
  courseAddedResult.value = null
  newCourseName.value = ''
  newCourseCategory.value = ''
  courseLoading.value = true
  try {
    const res = await fetchStudyWorkspaces()
    courseWorkspaces.value = res.items
    if (res.items.length > 0) {
      courseMode.value = 'existing'
      selectedCourseId.value = res.items[0]!.workspaceId
    } else {
      courseMode.value = 'create'
      selectedCourseId.value = ''
    }
  } catch (error) {
    courseWorkspaces.value = []
    courseMode.value = 'create'
    courseError.value = error instanceof AuthApiError ? error.message : '无法加载已有课程'
  } finally {
    courseLoading.value = false
  }
}

function closeCourseDialog() {
  if (courseBusy.value) return
  courseDialogOpen.value = false
  courseTarget.value = null
  courseError.value = ''
  courseAddedResult.value = null
}

async function submitAddToCourse() {
  const target = courseTarget.value
  if (!target || courseBusy.value) return

  courseBusy.value = true
  courseError.value = ''
  try {
    if (courseMode.value === 'existing') {
      if (!selectedCourseId.value) {
        courseError.value = '请选择课程'
        return
      }
      const detail = await fetchStudyWorkspace(selectedCourseId.value)
      const orderedIds = [...detail.members]
        .sort((a, b) => a.sortOrder - b.sortOrder)
        .map((m) => m.mediaId)
      if (orderedIds.includes(target.mediaId)) {
        courseAddedResult.value = {
          workspaceId: detail.workspaceId,
          name: detail.name,
          alreadyIn: true,
        }
        return
      }
      const updated = await updateStudyWorkspace(detail.workspaceId, {
        name: detail.name,
        category: detail.category ?? undefined,
        mediaIds: [...orderedIds, target.mediaId],
        expectedVersion: detail.version,
      })
      courseAddedResult.value = {
        workspaceId: updated.workspaceId,
        name: updated.name,
        alreadyIn: false,
      }
    } else {
      const name = newCourseName.value.trim()
      if (!name) {
        courseError.value = '请输入课程名称'
        return
      }
      const created = await createStudyWorkspace({
        name,
        category: newCourseCategory.value.trim() || undefined,
        mediaIds: [target.mediaId],
      })
      courseAddedResult.value = {
        workspaceId: created.workspaceId,
        name: created.name,
        alreadyIn: false,
      }
    }
  } catch (error) {
    courseError.value = error instanceof AuthApiError ? error.message : '加入课程失败'
  } finally {
    courseBusy.value = false
  }
}

function goToStudyWorkspace(workspaceId: string) {
  courseDialogOpen.value = false
  closeDetail()
  void router.push({ name: 'study', query: { workspaceId } })
}

async function openDetail(item: MediaSummary) {
  selectedId.value = item.mediaId
  detail.value = null
  detailError.value = ''
  detailLoading.value = true
  ticketSequence += 1
  playbackRetried = false
  playbackResumeSec = 0
  playbackShouldResume = false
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
  ticketSequence += 1
  selectedId.value = ''
  detail.value = null
  detailError.value = ''
  detailLoading.value = false
  playbackRetried = false
  playbackResumeSec = 0
  playbackShouldResume = false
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
let playbackResumeSec = 0
let playbackShouldResume = false

function startPlayback() {
  void loadPlaybackTicket(false)
}

async function loadPlaybackTicket(isRetry: boolean) {
  const mediaId = detail.value?.mediaId
  if (!mediaId || playbackLoading.value) return
  const seq = ++ticketSequence

  if (!isRetry) {
    playbackRetried = false
    playbackResumeSec = 0
    playbackShouldResume = false
  }
  playbackUrl.value = ''
  playbackLoading.value = true
  playbackError.value = ''
  try {
    const ticket = await fetchPlaybackTicket(mediaId)
    if (seq !== ticketSequence || detail.value?.mediaId !== mediaId) return
    playbackUrl.value = ticket.url
  } catch (error) {
    if (seq !== ticketSequence || detail.value?.mediaId !== mediaId) return
    playbackError.value = error instanceof AuthApiError
      ? error.message
      : '播放失败'
  } finally {
    if (seq === ticketSequence) playbackLoading.value = false
  }
}

function onPlaybackStarted() {
  playbackRetried = false
}

function onPlaybackLoaded() {
  const video = videoRef.value
  if (!video) return
  if (playbackResumeSec > 0) {
    video.currentTime = playbackResumeSec
    playbackResumeSec = 0
    if (playbackShouldResume) {
      void video.play()
    } else {
      video.pause()
    }
  }
}

function playbackFailed() {
  if (!playbackRetried && detail.value) {
    playbackRetried = true
    const video = videoRef.value
    playbackResumeSec = video && Number.isFinite(video.currentTime) ? video.currentTime : 0
    playbackShouldResume = Boolean(video && !video.paused)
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

    <div class="media-layout">
      <aside class="folder-sidebar" aria-label="素材文件夹">
        <div class="folder-sidebar-head">
          <span>文件夹</span>
          <button class="folder-add-btn" type="button" title="新建文件夹" aria-label="新建文件夹" @click="openCreateFolder">
            <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" aria-hidden="true">
              <path d="M12 5v14M5 12h14" />
            </svg>
          </button>
        </div>
        <div class="folder-list">
          <button
            type="button"
            class="folder-item"
            :class="{ active: selectedFolderId === '' }"
            :aria-pressed="selectedFolderId === ''"
            @click="selectFolder('')"
          >
            <span class="folder-label">全部素材</span>
            <span class="folder-count mono">{{ totalMediaCount }}</span>
          </button>
          <button
            type="button"
            class="folder-item"
            :class="{ active: selectedFolderId === UNFILED_FOLDER }"
            :aria-pressed="selectedFolderId === UNFILED_FOLDER"
            @click="selectFolder(UNFILED_FOLDER)"
          >
            <span class="folder-label">未分类</span>
            <span class="folder-count mono">{{ unfiledCount }}</span>
          </button>

          <div
            v-for="folder in folders"
            :key="folder.folderId"
            class="folder-row"
            :class="{ active: selectedFolderId === folder.folderId }"
          >
            <button
              type="button"
              class="folder-item"
              :aria-pressed="selectedFolderId === folder.folderId"
              @click="selectFolder(folder.folderId)"
            >
              <span class="folder-label" :title="folder.name">{{ folder.name }}</span>
              <span class="folder-count mono">{{ folder.mediaCount }}</span>
            </button>
            <div class="folder-actions">
              <button
                type="button"
                class="folder-icon-btn"
                :aria-label="`重命名 ${folder.name}`"
                title="重命名"
                @click.stop="openRenameFolder(folder)"
              >
                <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <path d="M12 20h9" />
                  <path d="M16.5 3.5a2.1 2.1 0 0 1 3 3L7 19l-4 1 1-4Z" />
                </svg>
              </button>
              <button
                type="button"
                class="folder-icon-btn"
                :aria-label="`删除 ${folder.name}`"
                title="删除"
                @click.stop="requestDeleteFolder(folder)"
              >
                <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" aria-hidden="true">
                  <path d="M18 6 6 18M6 6l12 12" />
                </svg>
              </button>
            </div>
          </div>

          <p v-if="foldersLoading && folders.length === 0" class="folder-hint">加载中…</p>
          <p v-else-if="folders.length === 0" class="folder-hint">暂无文件夹</p>
        </div>
        <p v-if="folderActionError" class="folder-action-error" role="alert">{{ folderActionError }}</p>
      </aside>

      <div class="media-main">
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
      <h2>{{ emptyStateTitle }}</h2>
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

          <div v-if="view === 'grid'" class="cover-actions">
            <button
              type="button"
              class="cover-chip amber"
              @click.stop="openCourseDialog(item)"
            >加入课程</button>
            <button
              v-if="item.status === 'READY'"
              type="button"
              class="cover-chip"
              @click.stop="jumpToNarration(item.mediaId)"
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

          <label class="card-folder-field" @click.stop>
            <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linejoin="round" aria-hidden="true">
              <path d="M3.5 6.5a1.5 1.5 0 0 1 1.5-1.5h4l2 2.2h8a1.5 1.5 0 0 1 1.5 1.5v8.8a1.5 1.5 0 0 1-1.5 1.5H5a1.5 1.5 0 0 1-1.5-1.5Z" />
            </svg>
            <select
              class="card-folder-select"
              :value="item.folderId || ''"
              :disabled="movingMediaId === item.mediaId"
              aria-label="所属文件夹"
              @change.stop="onCardFolderChange(item, $event)"
            >
              <option value="">未分类</option>
              <option v-for="folder in folders" :key="folder.folderId" :value="folder.folderId">
                {{ folder.name }}
              </option>
            </select>
          </label>

          <div class="media-card-footer">
            <span class="mono">{{ formatBytes(item.sizeBytes) }}</span>
            <span>{{ formatDate(item.createdAt) }}</span>
          </div>
        </div>

        <div v-if="view === 'list'" class="list-quick-actions">
          <button
            type="button"
            class="btn-ghost list-chip"
            @click.stop="openCourseDialog(item)"
          >加入课程</button>
          <button
            v-if="item.status === 'READY'"
            type="button"
            class="btn-ghost list-chip"
            @click.stop="jumpToNarration(item.mediaId)"
          >AI 解说</button>
        </div>
      </article>
    </section>

    <nav v-if="!errorMessage && total > 0" class="media-pagination" aria-label="素材分页">
      <button class="btn-ghost page-btn" type="button" :disabled="page <= 1 || loading" @click="goPage(page - 1)">上一页</button>
      <span class="mono">第 {{ page }} / {{ totalPages }} 页 · 共 {{ total }} 项</span>
      <button class="btn-ghost page-btn" type="button" :disabled="page >= totalPages || loading" @click="goPage(page + 1)">下一页</button>
    </nav>
      </div>
    </div>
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
                  ref="videoRef"
                  class="media-player"
                  :src="playbackUrl"
                  controls
                  autoplay
                  playsinline
                  @playing="onPlaybackStarted"
                  @loadedmetadata="onPlaybackLoaded"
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

              <section class="detail-folder-section">
                <label class="detail-folder-field">
                  <span>文件夹</span>
                  <select
                    :value="detail.folderId || ''"
                    :disabled="movingMediaId === detail.mediaId"
                    aria-label="所属文件夹"
                    @change="onDetailFolderChange"
                  >
                    <option value="">未分类</option>
                    <option v-for="folder in folders" :key="folder.folderId" :value="folder.folderId">
                      {{ folder.name }}
                    </option>
                  </select>
                </label>
                <p v-if="folderActionError" class="auth-message auth-field-error" role="alert">{{ folderActionError }}</p>
              </section>

              <div class="inspector-handoff">
                <button
                  type="button"
                  class="primary"
                  @click="openCourseDialog(detail)"
                >加入课程</button>
                <button
                  v-if="detail.status === 'READY'"
                  type="button"
                  class="btn-ghost"
                  @click="jumpToNarration(detail.mediaId)"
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

  <Teleport to="body">
    <Transition name="confirm">
      <div v-if="folderDialogOpen" class="folder-dialog-backdrop" @mousedown.self="closeFolderDialog">
        <section class="folder-dialog" role="dialog" aria-modal="true" aria-labelledby="folder-dialog-title">
          <h2 id="folder-dialog-title">{{ folderDialogMode === 'create' ? '新建文件夹' : '重命名文件夹' }}</h2>
          <input
            ref="folderNameInputRef"
            v-model="folderNameInput"
            class="folder-name-input"
            type="text"
            maxlength="80"
            placeholder="文件夹名称"
            aria-label="文件夹名称"
            :disabled="folderDialogBusy"
            @keydown.enter.prevent="submitFolderDialog"
            @keydown.esc.prevent="closeFolderDialog"
          >
          <p v-if="folderDialogError" class="folder-dialog-error" role="alert">{{ folderDialogError }}</p>
          <div class="folder-dialog-actions">
            <button class="btn-ghost" type="button" :disabled="folderDialogBusy" @click="closeFolderDialog">取消</button>
            <button class="primary" type="button" :disabled="folderDialogBusy" @click="submitFolderDialog">
              {{ folderDialogBusy ? '处理中…' : folderDialogMode === 'create' ? '创建' : '保存' }}
            </button>
          </div>
        </section>
      </div>
    </Transition>
  </Teleport>

  <Teleport to="body">
    <Transition name="confirm">
      <div v-if="courseDialogOpen" class="folder-dialog-backdrop" @mousedown.self="closeCourseDialog">
        <section class="folder-dialog course-dialog" role="dialog" aria-modal="true" aria-labelledby="course-dialog-title">
          <h2 id="course-dialog-title">加入课程</h2>
          <p v-if="courseTarget" class="course-target-name" :title="courseTarget.displayName">
            {{ courseTarget.displayName }}
          </p>

          <template v-if="courseAddedResult">
            <p class="course-success">
              {{ courseAddedResult.alreadyIn ? `已在「${courseAddedResult.name}」中` : `已加入「${courseAddedResult.name}」` }}
            </p>
            <div class="folder-dialog-actions">
              <button class="btn-ghost" type="button" @click="closeCourseDialog">完成</button>
              <button class="primary" type="button" @click="goToStudyWorkspace(courseAddedResult.workspaceId)">
                进入学习工作台
              </button>
            </div>
          </template>

          <template v-else>
            <div class="segmented course-mode-tabs" role="tablist">
              <button
                type="button"
                class="seg-btn"
                :class="{ active: courseMode === 'existing' }"
                :disabled="courseBusy"
                @click="courseMode = 'existing'; courseError = ''"
              >已有课程</button>
              <button
                type="button"
                class="seg-btn"
                :class="{ active: courseMode === 'create' }"
                :disabled="courseBusy"
                @click="courseMode = 'create'; courseError = ''"
              >新建课程</button>
            </div>

            <div v-if="courseMode === 'existing'" class="course-field">
              <p v-if="courseLoading" class="course-hint">加载中…</p>
              <p v-else-if="courseWorkspaces.length === 0" class="course-hint">暂无课程</p>
              <label v-else class="course-label">
                <span>选择课程</span>
                <select v-model="selectedCourseId" class="course-select" :disabled="courseBusy">
                  <option v-for="ws in courseWorkspaces" :key="ws.workspaceId" :value="ws.workspaceId">
                    {{ ws.name }}（{{ ws.mediaCount }} 个视频）
                  </option>
                </select>
              </label>
            </div>

            <div v-else class="course-field">
              <label class="course-label">
                <span>课程名称</span>
                <input
                  v-model="newCourseName"
                  class="folder-name-input"
                  type="text"
                  maxlength="80"
                  placeholder="输入新课程名称"
                  :disabled="courseBusy"
                  @keydown.enter.prevent="submitAddToCourse"
                >
              </label>
              <label class="course-label">
                <span>分类（可选）</span>
                <input
                  v-model="newCourseCategory"
                  class="folder-name-input"
                  type="text"
                  maxlength="40"
                  placeholder="例如：计算机"
                  :disabled="courseBusy"
                  @keydown.enter.prevent="submitAddToCourse"
                >
              </label>
            </div>

            <p v-if="courseError" class="folder-dialog-error" role="alert">{{ courseError }}</p>

            <div class="folder-dialog-actions">
              <button class="btn-ghost" type="button" :disabled="courseBusy" @click="closeCourseDialog">取消</button>
              <button
                class="primary"
                type="button"
                :disabled="courseBusy || (courseMode === 'existing' && courseWorkspaces.length === 0)"
                @click="submitAddToCourse"
              >{{ courseBusy ? '处理中…' : courseMode === 'create' ? '创建并加入' : '确认加入' }}</button>
            </div>
          </template>
        </section>
      </div>
    </Transition>
  </Teleport>

  <UploadDialog
    :open="uploadOpen"
    :policy="policy"
    :folders="folders"
    :default-folder-id="defaultUploadFolderId"
    @close="uploadOpen = false"
    @uploaded="onUploaded"
  />

  <ConfirmDialog
    :open="deleteFolderDialogOpen"
    title="删除文件夹"
    :message="`删除文件夹「${deleteFolderTarget?.name || ''}」？其中的视频会移到未分类。`"
    confirm-label="删除"
    danger
    :loading="deleteFolderBusy"
    :error="deleteFolderError"
    @cancel="cancelDeleteFolder"
    @confirm="confirmDeleteFolder"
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

.media-layout {
  display: grid;
  grid-template-columns: 188px minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}

.folder-sidebar {
  position: sticky;
  top: 16px;
  display: flex;
  min-width: 0;
  flex-direction: column;
  gap: 10px;
  padding: 10px;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: var(--panel);
}

.folder-sidebar-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 2px 4px;
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 600;
}

.folder-add-btn {
  display: grid;
  width: 24px;
  height: 24px;
  place-items: center;
  padding: 0;
  border: 1px solid var(--line);
  border-radius: 7px;
  background: transparent;
  color: var(--text-secondary);
  cursor: pointer;
}

.folder-add-btn:hover {
  border-color: var(--line-strong);
  background: var(--hover);
  color: var(--text);
}

.folder-list {
  display: grid;
  gap: 3px;
}

.folder-row {
  display: flex;
  align-items: center;
  gap: 2px;
  border-radius: 8px;
}

.folder-item {
  display: flex;
  flex: 1;
  min-width: 0;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  height: 32px;
  padding: 0 8px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--text-secondary);
  font: inherit;
  font-size: 12.5px;
  text-align: left;
  cursor: pointer;
}

.folder-item:hover {
  background: var(--hover);
  color: var(--text);
}

.folder-item[aria-pressed='true'],
.folder-row.active {
  background: var(--amber-soft);
}

.folder-item[aria-pressed='true'] {
  color: var(--text);
}

.folder-label {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.folder-count {
  flex: 0 0 auto;
  color: var(--muted);
  font-size: 11px;
}

.folder-actions {
  display: flex;
  flex: 0 0 auto;
  gap: 1px;
  opacity: 0;
  transition: opacity 140ms ease;
}

.folder-row:hover .folder-actions,
.folder-row:focus-within .folder-actions {
  opacity: 1;
}

.folder-icon-btn {
  display: grid;
  width: 22px;
  height: 22px;
  place-items: center;
  padding: 0;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--muted);
  cursor: pointer;
}

.folder-icon-btn:hover {
  background: var(--hover);
  color: var(--text);
}

.folder-icon-btn:last-child:hover {
  color: var(--error);
}

.folder-hint {
  margin: 4px 8px;
  color: var(--muted);
  font-size: 12px;
}

.folder-action-error {
  margin: 0;
  color: var(--error);
  font-size: 12px;
  line-height: 1.5;
}

.media-main {
  display: grid;
  min-width: 0;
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

.card-folder-field {
  display: flex;
  align-items: center;
  gap: 6px;
  color: var(--muted);
}

.card-folder-select {
  min-width: 0;
  flex: 1;
  height: 26px;
  padding: 0 6px;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: var(--inset);
  color: var(--text-secondary);
  font: inherit;
  font-size: 11.5px;
  cursor: pointer;
}

.card-folder-select:hover:not(:disabled) {
  border-color: var(--line-strong);
  color: var(--text);
}

.card-folder-select:disabled {
  cursor: wait;
  opacity: 0.6;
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

.detail-folder-section {
  display: grid;
  gap: 8px;
}

.detail-folder-field {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 11px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: var(--inset);
  color: var(--text-secondary);
  font-size: 12.5px;
}

.detail-folder-field select {
  min-width: 0;
  flex: 0 1 230px;
  height: 30px;
  padding: 0 8px;
  border: 1px solid var(--line);
  border-radius: 7px;
  background: var(--panel);
  color: var(--text);
  font: inherit;
  font-size: 12.5px;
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

.folder-dialog-backdrop {
  position: fixed;
  z-index: 110;
  inset: 0;
  display: grid;
  place-items: center;
  padding: 16px;
  background: var(--backdrop);
  backdrop-filter: blur(4px);
}

.folder-dialog {
  display: grid;
  gap: 14px;
  width: min(100%, 380px);
  padding: 20px;
  border: 1px solid var(--line-strong);
  border-radius: 16px;
  background: var(--elevated);
  box-shadow: var(--shadow-popover);
}

.folder-dialog h2 {
  margin: 0;
  font-size: 16.5px;
  font-weight: 620;
  letter-spacing: -0.02em;
}

.folder-name-input {
  height: 38px;
  padding: 0 11px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: var(--inset);
  color: var(--text);
  font: inherit;
  font-size: 13.5px;
}

.folder-name-input:focus {
  border-color: var(--amber);
  outline: none;
}

.folder-dialog-error {
  margin: 0;
  color: var(--error);
  font-size: 12.5px;
}

.folder-dialog-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.course-dialog {
  width: min(100%, 420px);
}

.course-target-name {
  margin: -6px 0 0;
  overflow: hidden;
  color: var(--text-secondary);
  font-size: 12.5px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.course-mode-tabs {
  width: fit-content;
}

.course-field {
  display: grid;
  gap: 10px;
}

.course-label {
  display: grid;
  gap: 6px;
  color: var(--text-secondary);
  font-size: 12.5px;
  font-weight: 550;
}

.course-select {
  height: 38px;
  padding: 0 10px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: var(--inset);
  color: var(--text);
  font: inherit;
  font-size: 13px;
}

.course-select:focus {
  border-color: var(--amber);
  outline: none;
}

.course-hint {
  margin: 4px 0;
  color: var(--muted);
  font-size: 12.5px;
}

.course-success {
  margin: 4px 0;
  padding: 10px 12px;
  border: 1px solid var(--ok-line);
  border-radius: 9px;
  background: var(--ok-soft);
  color: var(--ok);
  font-size: 13px;
  font-weight: 560;
}

.confirm-enter-active,
.confirm-leave-active {
  transition: opacity 160ms ease;
}

.confirm-enter-from,
.confirm-leave-to {
  opacity: 0;
}

@media (max-width: 900px) {
  .media-layout {
    grid-template-columns: 1fr;
  }

  .folder-sidebar {
    position: static;
  }

  .folder-list {
    display: flex;
    flex-wrap: wrap;
    gap: 4px;
  }

  .folder-row {
    flex: 0 1 auto;
    max-width: 220px;
  }

  .folder-actions {
    opacity: 1;
  }

  .folder-hint {
    width: 100%;
  }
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