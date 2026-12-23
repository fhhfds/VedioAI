<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'

import { AuthApiError } from '@/api/auth'
import {
  applyHighlightCandidates,
  createHighlightCandidates,
  createHighlightExport,
  createHighlightRevision,
  downloadHighlightExport,
  fetchHighlightCandidateJob,
  fetchHighlightExport,
  fetchHighlightRevisions,
  fetchHighlightSet,
  restoreHighlightRevision,
  saveHighlightSet,
  type HighlightCandidateJob,
  type HighlightExport,
  type HighlightItem,
  type HighlightRevision,
  type HighlightStatus,
} from '@/api/highlights'
import { fetchMediaList, fetchPlaybackTicket, type MediaSummary } from '@/api/media'

interface HighlightMarker {
  id: string
  startSec: number
  endSec: number
  title: string
  status: 'accepted' | 'pending' | 'rejected'
}

const route = useRoute()

const mediaList = ref<MediaSummary[]>([])
const loadingList = ref(false)
const listError = ref('')
const selectedMediaId = ref('')

const playbackUrl = ref('')
const playbackLoading = ref(false)
const playbackError = ref('')
const videoRef = ref<HTMLVideoElement | null>(null)
const playing = ref(false)
const currentTime = ref(0)
const duration = ref(0)

const markers = ref<HighlightMarker[]>([])
const notice = ref('')
const revision = ref(0)
const setLoaded = ref(false)
const saving = ref(false)
const saveError = ref('')
const savedSignature = ref('')
const exportStatus = ref<'IDLE' | HighlightExport['status']>('IDLE')
const exportId = ref('')
const exportFileName = ref('')
const exportError = ref('')
const candidateCount = ref(5)
const candidateJob = ref<HighlightCandidateJob | null>(null)
const candidateSelected = ref<string[]>([])
const candidateError = ref('')
const candidateRequesting = ref(false)
const revisions = ref<HighlightRevision[]>([])
const selectedRevisionId = ref('')
const revisionLoading = ref(false)
const savingRevision = ref(false)
const restoringRevision = ref(false)
const revisionError = ref('')

const selectedMedia = computed(() =>
  mediaList.value.find((item) => item.mediaId === selectedMediaId.value) ?? null,
)
const effectiveDuration = computed(() => {
  if (duration.value > 0) return duration.value
  const ms = selectedMedia.value?.durationMs
  return ms && ms > 0 ? ms / 1000 : 0
})
const progressPercent = computed(() =>
  effectiveDuration.value > 0
    ? Math.min(100, Math.max(0, (currentTime.value / effectiveDuration.value) * 100))
    : 0,
)
const acceptedCount = computed(() =>
  markers.value.filter((item) => item.status === 'accepted').length,
)
const activeMarker = computed(() =>
  markers.value.find(
    (item) => item.status !== 'rejected' && currentTime.value >= item.startSec && currentTime.value <= item.endSec,
  ) ?? null,
)
const dirty = computed(() =>
  setLoaded.value && signature(markers.value) !== savedSignature.value,
)
const exporting = computed(() =>
  exportStatus.value === 'QUEUED' || exportStatus.value === 'RUNNING',
)
const candidateGenerating = computed(() =>
  candidateJob.value?.status === 'QUEUED' || candidateJob.value?.status === 'RUNNING',
)
const allCandidatesSelected = computed(() =>
  (candidateJob.value?.candidates.length ?? 0) > 0
  && candidateJob.value?.candidates.every(
    (candidate) => candidateSelected.value.includes(candidate.candidateId),
  ) === true,
)

const rulerTicks = computed(() => {
  const total = effectiveDuration.value
  if (total <= 0) return ['00:00', '00:00', '00:00', '00:00', '00:00']
  return [0, 0.25, 0.5, 0.75, 1].map((ratio) => formatClock(total * ratio))
})

const waveformBars = Array.from({ length: 84 }, (_, idx) => {
  const energy = Math.sin(idx * 0.29) * 0.34 + Math.cos(idx * 0.73) * 0.24 + 0.48
  return Math.max(14, Math.min(96, Math.round(energy * 100)))
})

let ticketSequence = 0
let setSequence = 0
let saveTimer: number | undefined
let saveInFlight: Promise<boolean> | null = null
let exportTimer: number | undefined
let exportSequence = 0
let candidateTimer: number | undefined
let candidateSequence = 0
let revisionSequence = 0

async function loadMedia() {
  loadingList.value = true
  listError.value = ''
  try {
    const page = await fetchMediaList({
      status: 'READY',
      page: 1,
      pageSize: 50,
      sort: 'CREATED_DESC',
    })
    mediaList.value = page.items
    const queryId = typeof route.query.mediaId === 'string' ? route.query.mediaId : ''
    if (queryId && page.items.some((item) => item.mediaId === queryId)) {
      selectedMediaId.value = queryId
    } else if (page.items[0]) {
      selectedMediaId.value = page.items[0].mediaId
    }
  } catch (error) {
    listError.value = error instanceof AuthApiError ? error.message : '无法加载可用素材。'
  } finally {
    loadingList.value = false
  }
}

let playbackRetried = false
let playbackResumeSec = 0
let playbackShouldResume = false

async function loadTicket(mediaId: string, isRetry = false) {
  const seq = ++ticketSequence
  if (!isRetry) {
    playbackRetried = false
    playbackResumeSec = 0
    playbackShouldResume = false
    playing.value = false
    currentTime.value = 0
    duration.value = 0
  }
  playbackUrl.value = ''
  playbackError.value = ''
  if (!mediaId) return

  playbackLoading.value = true
  try {
    const ticket = await fetchPlaybackTicket(mediaId)
    if (seq !== ticketSequence) return
    playbackUrl.value = ticket.url
  } catch (error) {
    if (seq !== ticketSequence) return
    playbackError.value = error instanceof AuthApiError ? error.message : '无法获取播放地址。'
  } finally {
    if (seq === ticketSequence) playbackLoading.value = false
  }
}

function handlePlaybackError() {
  if (!playbackRetried && selectedMediaId.value) {
    playbackRetried = true
    const video = videoRef.value
    playbackResumeSec = video && Number.isFinite(video.currentTime) ? video.currentTime : 0
    playbackShouldResume = Boolean(video && !video.paused)
    void loadTicket(selectedMediaId.value, true)
    return
  }
  playbackUrl.value = ''
  playing.value = false
  playbackError.value = '视频加载失败'
}

function onPlaybackStarted() {
  playbackRetried = false
  playing.value = true
}

watch(selectedMediaId, (id) => {
  cancelSaveTimer()
  resetExport()
  resetCandidates()
  void loadTicket(id)
  void loadHighlights(id)
})

watch(markers, () => {
  if (!setLoaded.value) return
  cancelSaveTimer()
  saveTimer = window.setTimeout(() => {
    void saveMarkers()
  }, 800)
}, { deep: true })

async function loadHighlights(mediaId: string) {
  const seq = ++setSequence
  cancelSaveTimer()
  revision.value = 0
  markers.value = []
  setLoaded.value = false
  savedSignature.value = ''
  saveError.value = ''
  notice.value = ''
  revisionSequence += 1
  revisions.value = []
  selectedRevisionId.value = ''
  revisionError.value = ''
  if (!mediaId) return

  try {
    const view = await fetchHighlightSet(mediaId)
    if (seq !== setSequence || mediaId !== selectedMediaId.value) return
    revision.value = view.revision
    markers.value = view.items.map(toMarker)
    savedSignature.value = signature(markers.value)
    setLoaded.value = true
    void loadRevisions(mediaId)
  } catch (error) {
    if (seq !== setSequence) return
    saveError.value = error instanceof AuthApiError ? error.message : '无法加载高光打点'
  }
}

function cancelSaveTimer() {
  if (saveTimer !== undefined) {
    window.clearTimeout(saveTimer)
    saveTimer = undefined
  }
}

async function saveMarkers(): Promise<boolean> {
  if (!selectedMediaId.value || !setLoaded.value || !dirty.value) {
    return setLoaded.value
  }
  if (saveInFlight) return saveInFlight

  const mediaId = selectedMediaId.value
  const before = signature(markers.value)
  saveInFlight = (async () => {
    saving.value = true
    saveError.value = ''
    try {
      const view = await saveHighlightSet(
        mediaId,
        revision.value,
        markers.value.map(toApiItem),
      )
      if (mediaId !== selectedMediaId.value) return false
      revision.value = view.revision
      markers.value = view.items.map(toMarker)
      savedSignature.value = signature(markers.value)
      notice.value = '已保存'
      return true
    } catch (error) {
      if (mediaId !== selectedMediaId.value) return false
      saveError.value = error instanceof AuthApiError ? error.message : '保存失败'
      return false
    } finally {
      saving.value = false
      saveInFlight = null
      if (before !== signature(markers.value)) {
        cancelSaveTimer()
        saveTimer = window.setTimeout(() => {
          void saveMarkers()
        }, 500)
      }
    }
  })()
  return saveInFlight
}

async function requestExport() {
  if (!selectedMediaId.value || acceptedCount.value === 0) return
  const saved = await saveMarkers()
  if (!saved) return
  const mediaId = selectedMediaId.value
  if (!mediaId) return

  resetExport()
  exportStatus.value = 'QUEUED'
  try {
    const job = await createHighlightExport(mediaId, revision.value)
    if (mediaId !== selectedMediaId.value) return
    exportId.value = job.exportId
    exportFileName.value = job.fileName ?? ''
    exportStatus.value = job.status
    pollExport(job.exportId)
  } catch (error) {
    exportStatus.value = 'FAILED'
    exportError.value = error instanceof AuthApiError ? error.message : '导出失败'
  }
}

function pollExport(id: string) {
  const seq = ++exportSequence
  const tick = async () => {
    if (seq !== exportSequence) return
    try {
      const job = await fetchHighlightExport(id)
      if (seq !== exportSequence) return
      exportStatus.value = job.status
      exportFileName.value = job.fileName ?? ''
      if (job.status === 'QUEUED' || job.status === 'RUNNING') {
        exportTimer = window.setTimeout(tick, 2000)
      } else if (job.status === 'SUCCEEDED') {
        notice.value = `已导出 ${job.itemCount} 个高光片段`
      } else {
        exportError.value = job.failureMessage || '导出失败'
      }
    } catch (error) {
      if (seq !== exportSequence) return
      exportStatus.value = 'FAILED'
      exportError.value = error instanceof AuthApiError ? error.message : '无法读取导出进度'
    }
  }
  void tick()
}

function resetExport() {
  exportSequence += 1
  if (exportTimer !== undefined) {
    window.clearTimeout(exportTimer)
    exportTimer = undefined
  }
  exportStatus.value = 'IDLE'
  exportId.value = ''
  exportFileName.value = ''
  exportError.value = ''
}

async function downloadExport() {
  if (!exportId.value) return
  try {
    await downloadHighlightExport(exportId.value, exportFileName.value)
    notice.value = '已开始下载'
  } catch (error) {
    exportError.value = error instanceof AuthApiError ? error.message : '下载失败'
  }
}

async function loadRevisions(mediaId: string) {
  const seq = ++revisionSequence
  revisionLoading.value = true
  revisionError.value = ''
  try {
    const list = await fetchHighlightRevisions(mediaId)
    if (seq !== revisionSequence || mediaId !== selectedMediaId.value) return
    revisions.value = list
    const selected = list.some((item) => item.revisionId === selectedRevisionId.value)
    if (!selected) {
      selectedRevisionId.value = list[0]?.revisionId ?? ''
    }
  } catch (error) {
    if (seq !== revisionSequence) return
    revisionError.value = error instanceof AuthApiError ? error.message : '无法加载高光版本'
  } finally {
    if (seq === revisionSequence) revisionLoading.value = false
  }
}

async function saveRevision() {
  if (!selectedMediaId.value || !setLoaded.value || savingRevision.value) return
  const saved = await saveMarkers()
  if (!saved) return
  savingRevision.value = true
  revisionError.value = ''
  try {
    const revisionRow = await createHighlightRevision(selectedMediaId.value)
    selectedRevisionId.value = revisionRow.revisionId
    await loadRevisions(selectedMediaId.value)
    notice.value = `已保存高光版本 v${revisionRow.revisionNo}`
  } catch (error) {
    revisionError.value = error instanceof AuthApiError ? error.message : '保存版本失败'
  } finally {
    savingRevision.value = false
  }
}

async function restoreRevision() {
  if (!selectedRevisionId.value || restoringRevision.value) return
  restoringRevision.value = true
  revisionError.value = ''
  try {
    const result = await restoreHighlightRevision(
      selectedRevisionId.value,
      revision.value,
    )
    markers.value = result.set.items.map(toMarker)
    revision.value = result.set.revision
    savedSignature.value = signature(markers.value)
    notice.value = '已恢复所选版本'
  } catch (error) {
    revisionError.value = error instanceof AuthApiError ? error.message : '恢复版本失败'
  } finally {
    restoringRevision.value = false
  }
}

async function requestCandidates() {
  if (!selectedMediaId.value || candidateRequesting.value || candidateGenerating.value) {
    return
  }
  resetCandidates()
  candidateRequesting.value = true
  try {
    const job = await createHighlightCandidates(
      selectedMediaId.value,
      candidateCount.value,
    )
    candidateJob.value = job
    pollCandidates(job.jobId)
  } catch (error) {
    candidateError.value = error instanceof AuthApiError ? error.message : '无法生成高光候选'
  } finally {
    candidateRequesting.value = false
  }
}

function pollCandidates(jobId: string) {
  const seq = ++candidateSequence
  const tick = async () => {
    if (seq !== candidateSequence) return
    try {
      const job = await fetchHighlightCandidateJob(jobId)
      if (seq !== candidateSequence) return
      candidateJob.value = job
      if (job.status === 'QUEUED' || job.status === 'RUNNING') {
        candidateTimer = window.setTimeout(tick, 2000)
      } else if (job.status === 'SUCCEEDED') {
        candidateSelected.value = job.candidates.map((candidate) => candidate.candidateId)
      } else {
        candidateError.value = job.failureMessage || '高光候选生成失败'
      }
    } catch (error) {
      if (seq !== candidateSequence) return
      candidateError.value = error instanceof AuthApiError ? error.message : '无法读取候选进度'
    }
  }
  void tick()
}

function toggleCandidate(candidateId: string) {
  candidateSelected.value = candidateSelected.value.includes(candidateId)
    ? candidateSelected.value.filter((id) => id !== candidateId)
    : [...candidateSelected.value, candidateId]
}

function selectAllCandidates() {
  if (!candidateJob.value) return
  candidateSelected.value = allCandidatesSelected.value
    ? []
    : candidateJob.value.candidates.map((candidate) => candidate.candidateId)
}

async function applyCandidates() {
  if (!candidateJob.value || candidateSelected.value.length === 0) return
  const saved = await saveMarkers()
  if (!saved) return
  try {
    const result = await applyHighlightCandidates(
      candidateJob.value.jobId,
      revision.value,
      candidateSelected.value,
    )
    markers.value = result.set.items.map(toMarker)
    revision.value = result.set.revision
    savedSignature.value = signature(markers.value)
    notice.value = result.added > 0
      ? `已导入 ${result.added} 条候选${result.skipped > 0 ? `，跳过 ${result.skipped} 条重复` : ''}`
      : `没有导入：${result.skipped} 条与现有点位重复`
    resetCandidates()
  } catch (error) {
    candidateError.value = error instanceof AuthApiError ? error.message : '导入候选失败'
  }
}

function resetCandidates() {
  candidateSequence += 1
  if (candidateTimer !== undefined) {
    window.clearTimeout(candidateTimer)
    candidateTimer = undefined
  }
  candidateJob.value = null
  candidateSelected.value = []
  candidateError.value = ''
}

function candidateSourceLabel(source: string | null) {
  if (source === 'AI') return 'AI'
  if (source === 'TRANSCRIPT') return '字幕'
  return source ?? ''
}

function toMarker(item: HighlightItem): HighlightMarker {
  return {
    id: item.itemId,
    startSec: item.startMs / 1000,
    endSec: item.endMs / 1000,
    title: item.title,
    status: item.status.toLowerCase() as HighlightMarker['status'],
  }
}

function normalizeMarker(item: HighlightMarker) {
  const total = effectiveDuration.value
  let start = Number(item.startSec)
  if (!Number.isFinite(start)) start = 0
  start = Math.max(0, Math.round(start * 10) / 10)
  if (total > 0) {
    start = Math.min(start, Math.max(0, total - 0.1))
  }
  let end = Number(item.endSec)
  if (!Number.isFinite(end) || end <= start) {
    end = start + 1
  }
  end = Math.round(end * 10) / 10
  if (total > 0) {
    end = Math.min(total, end)
  }
  item.startSec = start
  item.endSec = Math.max(start + 0.1, end)
}

function toApiItem(item: HighlightMarker): HighlightItem {
  const startSec = Number.isFinite(item.startSec) ? item.startSec : 0
  const endSec = Number.isFinite(item.endSec)
    ? Math.max(startSec + 0.1, item.endSec)
    : startSec + 1
  return {
    itemId: item.id,
    startMs: Math.round(startSec * 1000),
    endMs: Math.round(endSec * 1000),
    title: item.title.trim() || '未命名片段',
    status: item.status.toUpperCase() as HighlightStatus,
  }
}

function signature(items: HighlightMarker[]) {
  return JSON.stringify(items.map((item) => [
    item.id,
    Math.round(item.startSec * 1000),
    Math.round(item.endSec * 1000),
    item.title,
    item.status,
  ]))
}

function onTimeUpdate() {
  if (!videoRef.value) return
  currentTime.value = videoRef.value.currentTime
}

function onLoadedMetadata() {
  if (!videoRef.value) return
  duration.value = Number.isFinite(videoRef.value.duration) ? videoRef.value.duration : 0
  if (playbackResumeSec > 0) {
    const resumeAt = playbackResumeSec
    playbackResumeSec = 0
    seekTo(resumeAt)
    if (playbackShouldResume) {
      playbackShouldResume = false
      void videoRef.value.play()
    }
  }
}

function togglePlay() {
  const video = videoRef.value
  if (!video) return
  if (video.paused) {
    void video.play()
  } else {
    video.pause()
  }
}

function seekTo(seconds: number) {
  const video = videoRef.value
  const total = effectiveDuration.value
  const clamped = Math.max(0, total > 0 ? Math.min(total, seconds) : seconds)
  currentTime.value = clamped
  if (video) video.currentTime = clamped
}

function stepSeconds(delta: number) {
  seekTo(currentTime.value + delta)
}

function scrubTimeline(event: MouseEvent) {
  const total = effectiveDuration.value
  if (total <= 0) return
  const target = event.currentTarget as HTMLElement
  const rect = target.getBoundingClientRect()
  const ratio = Math.max(0, Math.min(1, (event.clientX - rect.left) / rect.width))
  seekTo(total * ratio)
}

function addMarkerAtPlayhead() {
  const total = effectiveDuration.value
  if (total <= 0) return
  const startSec = Math.max(0, currentTime.value - 3)
  const endSec = Math.min(total, Math.max(startSec + 4, currentTime.value + 5))
  const nextMarker: HighlightMarker = {
    id: `hl-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
    startSec,
    endSec,
    title: `高光片段 #${markers.value.length + 1}`,
    status: 'accepted',
  }
  markers.value = [...markers.value, nextMarker].sort((a, b) => a.startSec - b.startSec)
  notice.value = ''
}

function setMarkerStatus(id: string, status: HighlightMarker['status']) {
  const target = markers.value.find((item) => item.id === id)
  if (target) target.status = status
}

function removeMarker(id: string) {
  markers.value = markers.value.filter((item) => item.id !== id)
}


function onKeydown(event: KeyboardEvent) {
  const tag = (document.activeElement as HTMLElement | null)?.tagName
  if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return
  if (event.code === 'Space' && videoRef.value) {
    event.preventDefault()
    togglePlay()
  } else if (event.key.toLowerCase() === 'm' && effectiveDuration.value > 0) {
    event.preventDefault()
    addMarkerAtPlayhead()
  }
}

function formatClock(seconds: number) {
  const s = Math.max(0, Math.floor(seconds))
  const m = Math.floor(s / 60)
  const r = s % 60
  return `${String(m).padStart(2, '0')}:${String(r).padStart(2, '0')}`
}

function formatTimecode(seconds: number) {
  const safe = Math.max(0, seconds)
  const h = Math.floor(safe / 3600)
  const m = Math.floor((safe % 3600) / 60)
  const s = Math.floor(safe % 60)
  const f = Math.floor((safe % 1) * 24)
  return `${String(h).padStart(2, '0')}:${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}:${String(f).padStart(2, '0')}`
}

onMounted(() => {
  document.addEventListener('keydown', onKeydown)
  void loadMedia()
})

onUnmounted(() => {
  document.removeEventListener('keydown', onKeydown)
  setSequence += 1
  ticketSequence += 1
  cancelSaveTimer()
  resetExport()
  resetCandidates()
})
</script>

<template>
  <section class="page">
    <header class="page-header">
      <h1>高光打点</h1>
      <div v-if="mediaList.length > 0" class="hl-header-actions">
        <select v-model="selectedMediaId" class="studio-select" aria-label="选择视频素材">
          <option v-for="item in mediaList" :key="item.mediaId" :value="item.mediaId">
            {{ item.displayName }}
          </option>
        </select>
        <button class="btn-ghost" type="button" :disabled="effectiveDuration <= 0" @click="addMarkerAtPlayhead">
          <span class="amber-dot" aria-hidden="true"></span>
          当前位置打点
        </button>
        <button
          class="btn-ghost"
          type="button"
          :disabled="!setLoaded || saving || !dirty"
          @click="saveMarkers"
        >
          {{ saving ? '保存中…' : dirty ? '保存' : '已保存' }}
        </button>
        <select
          v-model.number="candidateCount"
          class="studio-select candidate-count"
          aria-label="候选数量"
        >
          <option v-for="n in 10" :key="n" :value="n">{{ n }} 条</option>
        </select>
        <button
          class="btn-ghost"
          type="button"
          :disabled="candidateRequesting || candidateGenerating || !selectedMediaId"
          @click="requestCandidates"
        >
          {{ candidateGenerating ? '寻找中…' : 'AI 找高光' }}
        </button>
        <button
          v-if="exportStatus === 'SUCCEEDED'"
          class="primary"
          type="button"
          @click="downloadExport"
        >
          下载导出 ZIP
        </button>
        <button
          v-else
          class="primary"
          type="button"
          :disabled="acceptedCount === 0 || exporting"
          @click="requestExport"
        >
          {{ exporting ? '导出中…' : `导出已采纳片段 (${acceptedCount})` }}
        </button>
      </div>
    </header>

    <p v-if="saveError || exportError || revisionError" class="auth-message auth-field-error" role="alert">
      {{ saveError || exportError || revisionError }}
    </p>
    <p v-else-if="notice" class="auth-message" role="status">{{ notice }}</p>

    <section v-if="listError" class="empty-box error" role="alert">
      <h2>加载失败</h2>
      <p>{{ listError }}</p>
      <button class="primary" type="button" @click="loadMedia">重试</button>
    </section>

    <section v-else-if="loadingList" class="empty-box">
      <p>正在加载素材…</p>
    </section>

    <section v-else-if="mediaList.length === 0" class="empty-box">
      <h2>暂无可打点的就绪素材</h2>
      <RouterLink class="primary" :to="{ name: 'media' }">前往素材库上传</RouterLink>
    </section>

    <div v-else class="hl-grid">
      <div class="hl-main">
        <div class="card monitor-card">
          <div class="monitor-viewport">
            <video
              v-if="playbackUrl"
              ref="videoRef"
              class="monitor-video"
              :src="playbackUrl"
              playsinline
              @timeupdate="onTimeUpdate"
              @loadedmetadata="onLoadedMetadata"
              @playing="onPlaybackStarted"
              @pause="playing = false"
              @ended="playing = false"
              @error="handlePlaybackError"
            ></video>
            <div v-else class="monitor-placeholder">
              <span>{{ playbackLoading ? '正在加载视频…' : playbackError || '选择素材开始审片' }}</span>
            </div>

            <div class="monitor-hud mono">
              <span>{{ formatTimecode(currentTime) }}</span>
              <span class="hud-sep">/</span>
              <span class="hud-total">{{ formatTimecode(effectiveDuration) }}</span>
            </div>

            <div v-if="activeMarker" class="monitor-tag">
              {{ activeMarker.title }}
            </div>
          </div>

          <div class="transport-bar">
            <div class="transport-controls">
              <button
                class="primary play-btn"
                type="button"
                :disabled="!playbackUrl"
                :aria-label="playing ? '暂停' : '播放'"
                @click="togglePlay"
              >
                <svg v-if="playing" width="14" height="14" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
                  <rect x="6" y="5" width="4" height="14" rx="1" />
                  <rect x="14" y="5" width="4" height="14" rx="1" />
                </svg>
                <svg v-else width="14" height="14" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
                  <path d="M8 5v14l11-7z" />
                </svg>
              </button>
              <button class="btn-ghost step-btn mono" type="button" :disabled="!playbackUrl" @click="stepSeconds(-5)">-5s</button>
              <button class="btn-ghost step-btn mono" type="button" :disabled="!playbackUrl" @click="stepSeconds(5)">+5s</button>
            </div>
          </div>
        </div>

        <div class="card timeline-card">
          <div class="timeline-head">
            <span class="timeline-title">时间线</span>
            <div class="timeline-legend mono">
              <span><i class="legend-swatch amber"></i>已采纳</span>
              <span><i class="legend-swatch muted"></i>待审</span>
            </div>
          </div>

          <div class="timeline-ruler mono">
            <span v-for="(tick, i) in rulerTicks" :key="i">{{ tick }}</span>
          </div>

          <div class="timeline-track" @click="scrubTimeline">
            <div class="segments-lane">
              <button
                v-for="item in markers"
                :key="item.id"
                type="button"
                :class="['segment-block', item.status]"
                :style="{
                  left: effectiveDuration > 0 ? `${(item.startSec / effectiveDuration) * 100}%` : '0%',
                  width: effectiveDuration > 0 ? `${Math.max(2, ((item.endSec - item.startSec) / effectiveDuration) * 100)}%` : '4%',
                }"
                :title="item.title"
                @click.stop="seekTo(item.startSec)"
              ></button>
            </div>

            <div class="waveform-lane" aria-hidden="true">
              <span v-for="(pct, idx) in waveformBars" :key="idx" :style="{ height: `${pct}%` }"></span>
            </div>

            <div class="playhead" :style="{ left: `${progressPercent}%` }" aria-hidden="true">
              <i></i>
            </div>
          </div>
        </div>
      </div>

      <aside class="card markers-panel">
        <div class="markers-head">
          <h2>高光片段</h2>
          <span class="mono markers-count">{{ markers.length }}</span>
        </div>

        <div class="revision-bar">
          <select
            v-model="selectedRevisionId"
            class="revision-select"
            aria-label="高光版本"
            :disabled="revisionLoading || revisions.length === 0"
          >
            <option v-if="revisions.length === 0" value="">暂无版本</option>
            <option
              v-for="rev in revisions"
              :key="rev.revisionId"
              :value="rev.revisionId"
            >v{{ rev.revisionNo }} · {{ rev.itemCount }} 条</option>
          </select>
          <button
            class="btn-ghost revision-btn"
            type="button"
            :disabled="savingRevision || !setLoaded"
            @click="saveRevision"
          >
            {{ savingRevision ? '保存中…' : '保存版本' }}
          </button>
          <button
            class="btn-ghost revision-btn"
            type="button"
            :disabled="!selectedRevisionId || restoringRevision"
            @click="restoreRevision"
          >
            {{ restoringRevision ? '恢复中…' : '恢复' }}
          </button>
        </div>

        <section v-if="candidateJob || candidateError" class="candidate-panel">
          <div class="candidate-head">
            <strong>高光候选</strong>
            <button class="marker-remove" type="button" aria-label="关闭候选" @click="resetCandidates">×</button>
          </div>

          <p v-if="candidateGenerating" class="candidate-status">正在分析字幕…</p>
          <p v-else-if="candidateError" class="candidate-error" role="alert">{{ candidateError }}</p>
          <template v-else-if="candidateJob?.status === 'SUCCEEDED'">
            <p class="candidate-meta">
              {{ candidateSourceLabel(candidateJob.source) }} ·
              实际 {{ candidateJob.actualCount }} / 请求 {{ candidateJob.requestedCount }}
            </p>
            <ul class="candidate-list">
              <li
                v-for="candidate in candidateJob.candidates"
                :key="candidate.candidateId"
                class="candidate-item"
              >
                <label class="candidate-check">
                  <input
                    type="checkbox"
                    :checked="candidateSelected.includes(candidate.candidateId)"
                    @change="toggleCandidate(candidate.candidateId)"
                  >
                  <span class="mono">{{ formatClock(candidate.startMs / 1000) }} – {{ formatClock(candidate.endMs / 1000) }}</span>
                </label>
                <button
                  class="candidate-title"
                  type="button"
                  @click="seekTo(candidate.startMs / 1000)"
                >{{ candidate.title }}</button>
                <p v-if="candidate.reason">{{ candidate.reason }}</p>
              </li>
            </ul>
            <div class="candidate-actions">
              <button class="btn-ghost" type="button" @click="selectAllCandidates">
                {{ allCandidatesSelected ? '取消全选' : '全选' }}
              </button>
              <button
                class="primary"
                type="button"
                :disabled="candidateSelected.length === 0"
                @click="applyCandidates"
              >
                导入选中 ({{ candidateSelected.length }})
              </button>
            </div>
          </template>
        </section>

        <div v-if="markers.length === 0" class="markers-empty">
          <p>暂无高光片段</p>
          <button class="btn-ghost" type="button" :disabled="effectiveDuration <= 0" @click="addMarkerAtPlayhead">
            添加首个打点
          </button>
        </div>

        <ul v-else class="markers-list">
          <li
            v-for="item in markers"
            :key="item.id"
            :class="['marker-card', item.status, { active: activeMarker?.id === item.id }]"
            @click="seekTo(item.startSec)"
          >
            <div class="marker-top">
              <div class="marker-range-edit">
                <input
                  v-model.number="item.startSec"
                  class="marker-time-input mono"
                  type="number"
                  min="0"
                  step="0.1"
                  aria-label="开始秒"
                  @input="normalizeMarker(item)"
                  @click.stop
                >
                <span>–</span>
                <input
                  v-model.number="item.endSec"
                  class="marker-time-input mono"
                  type="number"
                  min="0"
                  step="0.1"
                  aria-label="结束秒"
                  @input="normalizeMarker(item)"
                  @click.stop
                >
              </div>
              <button class="marker-remove" type="button" aria-label="移除打点" @click.stop="removeMarker(item.id)">×</button>
            </div>
            <input
              v-model="item.title"
              class="marker-title-input"
              type="text"
              maxlength="40"
              @click.stop
            >
            <div class="marker-actions">
              <button
                type="button"
                :class="['marker-btn', { active: item.status === 'accepted', ok: item.status === 'accepted' }]"
                @click.stop="setMarkerStatus(item.id, 'accepted')"
              >{{ item.status === 'accepted' ? '✓ 已采纳' : '采纳' }}</button>
              <button
                type="button"
                :class="['marker-btn', { active: item.status === 'rejected', err: item.status === 'rejected' }]"
                @click.stop="setMarkerStatus(item.id, 'rejected')"
              >{{ item.status === 'rejected' ? '已剔除' : '剔除' }}</button>
            </div>
          </li>
        </ul>
      </aside>
    </div>
  </section>
</template>

<style scoped>
.hl-header-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.studio-select {
  height: 36px;
  max-width: 260px;
  padding: 0 11px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: var(--panel);
  color: var(--text);
  font-size: 13px;
}

.candidate-count {
  max-width: 82px;
}

.amber-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--amber);
}

.empty-box {
  display: grid;
  justify-items: center;
  gap: 12px;
  padding: 56px 20px;
  border: 1px dashed var(--line-strong);
  border-radius: 14px;
  text-align: center;
}

.empty-box.error {
  border-color: var(--error-line);
  background: var(--error-soft);
}

.empty-box h2 {
  margin: 0;
  font-size: 15px;
}

.empty-box p {
  margin: 0;
  color: var(--text-secondary);
  font-size: 13px;
}

.hl-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.85fr) minmax(280px, 1fr);
  gap: 18px;
  align-items: start;
}

.hl-main {
  display: grid;
  gap: 16px;
  min-width: 0;
}

.monitor-card {
  padding: 0;
  overflow: hidden;
}

.monitor-viewport {
  position: relative;
  aspect-ratio: 16 / 9;
  background: #000;
  overflow: hidden;
}

.monitor-video {
  display: block;
  width: 100%;
  height: 100%;
  object-fit: contain;
}

.monitor-placeholder {
  display: grid;
  width: 100%;
  height: 100%;
  place-items: center;
  color: var(--muted);
  font-size: 13px;
}

.monitor-hud {
  position: absolute;
  top: 12px;
  left: 12px;
  padding: 4px 10px;
  border-radius: 7px;
  background: rgb(10 10 14 / 72%);
  color: #f4f4f6;
  font-size: 12px;
  backdrop-filter: blur(8px);
}

.hud-sep {
  margin: 0 6px;
  opacity: 0.45;
}

.hud-total {
  opacity: 0.72;
}

.monitor-tag {
  position: absolute;
  top: 12px;
  right: 12px;
  padding: 4px 10px;
  border-radius: 7px;
  background: rgb(232 160 62 / 92%);
  color: #140e04;
  font-size: 12px;
  font-weight: 600;
}

.transport-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 10px 14px;
  border-top: 1px solid var(--line);
}

.transport-controls {
  display: flex;
  align-items: center;
  gap: 8px;
}

.play-btn {
  width: 34px;
  min-height: 32px;
  padding: 0;
}

.step-btn {
  min-height: 32px;
  padding: 0 10px;
  font-size: 12px;
}

.timeline-card {
  padding: 16px;
  user-select: none;
}

.timeline-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 12px;
}

.timeline-title {
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 600;
}

.timeline-legend {
  display: flex;
  gap: 12px;
  color: var(--muted);
  font-size: 11px;
}

.timeline-legend span {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

.legend-swatch {
  display: inline-block;
  width: 9px;
  height: 9px;
  border-radius: 2px;
}

.legend-swatch.amber {
  background: var(--amber);
}

.legend-swatch.muted {
  background: var(--line-strong);
}

.timeline-ruler {
  display: flex;
  justify-content: space-between;
  margin-bottom: 6px;
  color: var(--muted);
  font-size: 11px;
}

.timeline-track {
  position: relative;
  padding: 10px;
  border: 1px solid var(--line);
  border-radius: 10px;
  background: var(--inset);
  cursor: pointer;
  overflow: hidden;
}

.segments-lane {
  position: relative;
  height: 26px;
  margin-bottom: 8px;
  border-radius: 5px;
  background: rgb(255 255 255 / 3%);
}

.segment-block {
  position: absolute;
  top: 3px;
  bottom: 3px;
  padding: 0;
  border: 0;
  border-radius: 4px;
  background: var(--amber-line);
  cursor: pointer;
}

.segment-block.accepted {
  background: var(--amber);
}

.segment-block.rejected {
  background: var(--line-strong);
  opacity: 0.35;
}

.waveform-lane {
  display: flex;
  height: 46px;
  align-items: flex-end;
  gap: 2px;
}

.waveform-lane span {
  flex: 1;
  border-radius: 2px 2px 0 0;
  background: var(--line-strong);
}

.playhead {
  position: absolute;
  top: 0;
  bottom: 0;
  width: 2px;
  background: var(--amber);
  pointer-events: none;
}

.playhead i {
  display: block;
  width: 10px;
  height: 10px;
  margin-top: -1px;
  margin-left: -4px;
  background: var(--amber);
  transform: rotate(45deg);
}

.markers-panel {
  display: flex;
  flex-direction: column;
  padding: 16px;
}

.markers-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding-bottom: 12px;
  margin-bottom: 12px;
  border-bottom: 1px solid var(--line);
}

.markers-head h2 {
  margin: 0;
  font-size: 14px;
}

.revision-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-bottom: 10px;
}

.revision-select {
  min-width: 140px;
  height: 28px;
  padding: 0 7px;
  border: 1px solid var(--line);
  border-radius: 7px;
  background: var(--panel);
  color: var(--text);
  font-size: 11.5px;
}

.revision-btn {
  min-height: 28px;
  padding: 0 9px;
  font-size: 11.5px;
}

.markers-count {
  color: var(--muted);
  font-size: 12px;
}

.markers-empty {
  display: grid;
  justify-items: center;
  gap: 10px;
  padding: 36px 12px;
  text-align: center;
}

.markers-empty p {
  margin: 0;
  color: var(--muted);
  font-size: 13px;
}

.candidate-panel {
  display: grid;
  gap: 8px;
  margin-bottom: 12px;
  padding: 10px;
  border: 1px solid var(--amber-line);
  border-radius: 10px;
  background: var(--amber-soft);
}

.candidate-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.candidate-head strong {
  font-size: 12.5px;
}

.candidate-status,
.candidate-meta {
  margin: 0;
  color: var(--muted);
  font-size: 11.5px;
}

.candidate-error {
  margin: 0;
  color: var(--error);
  font-size: 12px;
}

.candidate-list {
  display: grid;
  gap: 7px;
  max-height: 260px;
  margin: 0;
  padding: 0;
  overflow-y: auto;
  list-style: none;
}

.candidate-item {
  display: grid;
  gap: 3px;
  padding: 7px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--panel);
}

.candidate-check {
  display: flex;
  align-items: center;
  gap: 6px;
  color: var(--amber);
  font-size: 11px;
  cursor: pointer;
}

.candidate-title {
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--text);
  font-size: 12px;
  font-weight: 560;
  text-align: left;
  cursor: pointer;
}

.candidate-title:hover {
  color: var(--amber);
}

.candidate-item p {
  margin: 0;
  color: var(--muted);
  font-size: 11.5px;
  line-height: 1.5;
}

.candidate-actions {
  display: flex;
  justify-content: flex-end;
  gap: 6px;
}

.candidate-actions .btn-ghost,
.candidate-actions .primary {
  min-height: 28px;
  padding: 0 10px;
  font-size: 12px;
}

.markers-list {
  display: grid;
  gap: 10px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.marker-card {
  display: grid;
  gap: 8px;
  padding: 12px;
  border: 1px solid var(--line);
  border-radius: 10px;
  background: var(--inset);
  cursor: pointer;
  transition: border-color 150ms ease, background-color 150ms ease, opacity 150ms ease;
}

.marker-card.active {
  border-color: var(--amber-line);
  background: var(--elevated);
}

.marker-card.rejected {
  opacity: 0.48;
}

.marker-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.marker-range-edit {
  display: flex;
  align-items: center;
  gap: 4px;
  color: var(--muted);
  font-size: 11px;
}

.marker-time-input {
  width: 56px;
  height: 24px;
  padding: 0 4px;
  border: 1px solid var(--line);
  border-radius: 5px;
  background: var(--panel);
  color: var(--amber);
  font-size: 11px;
  text-align: right;
}

.marker-time-input:focus {
  border-color: var(--line-strong);
  outline: none;
}

.marker-remove {
  border: 0;
  background: transparent;
  color: var(--muted);
  font-size: 16px;
  line-height: 1;
  cursor: pointer;
}

.marker-remove:hover {
  color: var(--error);
}

.marker-title-input {
  width: 100%;
  padding: 4px 6px;
  border: 1px solid transparent;
  border-radius: 6px;
  background: transparent;
  color: var(--text);
  font-size: 13px;
  font-weight: 560;
}

.marker-title-input:focus {
  border-color: var(--line-strong);
  background: var(--panel);
  outline: none;
}

.marker-actions {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 6px;
}

.marker-btn {
  height: 28px;
  border: 1px solid var(--line);
  border-radius: 7px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 540;
  cursor: pointer;
  transition: all 140ms ease;
}

.marker-btn.ok {
  border-color: var(--ok-line);
  background: var(--ok-soft);
  color: var(--ok);
}

.marker-btn.err {
  border-color: var(--error-line);
  background: var(--error-soft);
  color: var(--error);
}

@media (max-width: 960px) {
  .hl-grid {
    grid-template-columns: 1fr;
  }
}
</style>