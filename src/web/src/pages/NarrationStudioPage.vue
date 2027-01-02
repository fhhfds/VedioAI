<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { onBeforeRouteLeave, useRoute } from 'vue-router'

import { AuthApiError } from '@/api/auth'
import { useAuthStore } from '@/stores/auth'
import { fetchMediaList, fetchPlaybackTicket, type MediaSummary } from '@/api/media'
import {
  approveNarrationRevision,
  createNarration,
  createNarrationRender,
  createNarrationRevision,
  downloadNarrationRender,
  fetchNarration,
  fetchNarrationById,
  fetchNarrationRender,
  fetchNarrationRevisions,
  generateNarration,
  previewNarrationSegment,
  saveNarration,
  type NarrationProject,
  type NarrationRender,
  type NarrationRevision,
  type NarrationSegment,
} from '@/api/narrations'

interface ScriptSegment {
  id: string
  startSec: number
  endSec: number
  text: string
}

const RENDER_KEY = 'vedioai:narration:render:'

const voicePresets = [
  { id: 'doc', name: '沉稳纪录', desc: '低沉克制' },
  { id: 'tech', name: '干练测评', desc: '节奏明快' },
  { id: 'film', name: '电影叙事', desc: '情绪丰沛' },
] as const

const route = useRoute()

const mediaList = ref<MediaSummary[]>([])
const loadingList = ref(false)
const listError = ref('')
const accountSession = useAuthStore().session
const draftOwner = accountSession.status === 'authenticated' ? accountSession.account.user.userId : ''
const selectedMediaId = ref('')
const switchingMedia = ref(false)

const playbackUrl = ref('')
const playbackLoading = ref(false)
const playbackError = ref('')
const videoRef = ref<HTMLVideoElement | null>(null)

const voice = ref<(typeof voicePresets)[number]['id']>('doc')
const speed = ref(1.05)
const duckingDb = ref(-14)
const segments = ref<ScriptSegment[]>([])
const activeSegmentId = ref('')
const notice = ref('')

const projectId = ref('')
const projectStatus = ref<NarrationProject['status']>('DRAFT')
const revision = ref(0)
const scriptSource = ref('')
const scriptNote = ref('')
const scriptError = ref('')
const saving = ref(false)
const saveError = ref('')
const savedSignature = ref('')
const duration = ref(0)

const renderStatus = ref<'IDLE' | NarrationRender['status']>('IDLE')
const renderId = ref('')
const renderFileName = ref('')
const renderError = ref('')
const previewingId = ref('')
const previewError = ref('')
const revisions = ref<NarrationRevision[]>([])
const selectedRevisionId = ref('')
const revisionLoading = ref(false)
const revisionError = ref('')
const creatingRevision = ref(false)
const approvingRevision = ref(false)

const activeSegment = computed(() =>
  segments.value.find((item) => item.id === activeSegmentId.value) ?? null,
)
const totalChars = computed(() =>
  segments.value.reduce((sum, item) => sum + item.text.trim().length, 0),
)

let ticketSequence = 0
let projectSequence = 0
let revisionSequence = 0
let saveTimer: number | undefined
let saveInFlight: Promise<boolean> | null = null
let projectTimer: number | undefined
let renderTimer: number | undefined
let renderSequence = 0
let previewAudio: HTMLAudioElement | null = null
let previewUrl = ''

const generating = computed(() =>
  projectStatus.value === 'QUEUED' || projectStatus.value === 'GENERATING',
)
const dirty = computed(() =>
  projectId.value.length > 0
  && signature() !== savedSignature.value,
)
const rendering = computed(() =>
  renderStatus.value === 'QUEUED' || renderStatus.value === 'RUNNING',
)
const approvedRevision = computed(() =>
  revisions.value.find((revision) => revision.approvalStatus === 'APPROVED') ?? null,
)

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
    notice.value = ''
    segments.value = []
    activeSegmentId.value = ''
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
  playbackError.value = '视频加载失败'
}

function onPlaybackStarted() {
  playbackRetried = false
}

watch(selectedMediaId, (id) => {
  cancelSaveTimer()
  resetRender()
  void loadTicket(id)
  void loadProject(id)
})

watch([segments, voice, speed, duckingDb], () => {
  if (!projectId.value || generating.value) return
  cancelSaveTimer()
  saveTimer = window.setTimeout(() => {
    void saveProject()
  }, 800)
}, { deep: true })

async function loadProject(mediaId: string) {
  const seq = ++projectSequence
  cancelSaveTimer()
  resetRender()
  projectId.value = ''
  projectStatus.value = 'DRAFT'
  revision.value = 0
  segments.value = []
  activeSegmentId.value = ''
  scriptSource.value = ''
  scriptNote.value = ''
  scriptError.value = ''
  saveError.value = ''
  savedSignature.value = ''
  notice.value = ''
  revisionSequence += 1
  revisions.value = []
  selectedRevisionId.value = ''
  revisionError.value = ''
  if (!mediaId) return

  try {
    let project = await fetchNarration(mediaId)
    if (!project) {
      project = await createNarration(mediaId)
    }
    if (seq !== projectSequence || mediaId !== selectedMediaId.value) return
    applyProject(project)
    recoverDraft()
    restoreRender(project.projectId)
    void loadRevisions(project.projectId)
    if (project.status === 'QUEUED' || project.status === 'GENERATING') {
      pollProject(project.projectId)
    }
  } catch (error) {
    if (seq !== projectSequence) return
    saveError.value = error instanceof AuthApiError ? error.message : '无法加载解说项目'
  }
}

function applyProject(project: NarrationProject) {
  const previousActiveId = activeSegmentId.value
  projectId.value = project.projectId
  projectStatus.value = project.status
  revision.value = project.revision
  voice.value = (['doc', 'tech', 'film'].includes(project.voice)
    ? project.voice
    : 'doc') as (typeof voicePresets)[number]['id']
  speed.value = project.speed
  duckingDb.value = project.duckingDb
  scriptSource.value = project.scriptSource ?? ''
  scriptNote.value = project.scriptNote ?? ''
  scriptError.value = project.scriptError ?? ''
  segments.value = project.segments.map((segment) => ({
    id: segment.segmentId,
    startSec: segment.startMs / 1000,
    endSec: segment.endMs / 1000,
    text: segment.text,
  }))
  activeSegmentId.value = segments.value.find((segment) => segment.id === previousActiveId)?.id
    ?? segments.value[0]?.id
    ?? ''
  savedSignature.value = signature()
  renderError.value = ''
}

function cancelSaveTimer() {
  if (saveTimer !== undefined) {
    window.clearTimeout(saveTimer)
    saveTimer = undefined
  }
}

async function saveProject(): Promise<boolean> {
  if (!projectId.value || generating.value) return false
  if (!dirty.value) return true
  if (saveInFlight) return saveInFlight

  const id = projectId.value
  const before = signature()
  saveInFlight = (async () => {
    saving.value = true
    saveError.value = ''
    try {
      const project = await saveNarration(
        id,
        revision.value,
        voice.value,
        speed.value,
        duckingDb.value,
        segments.value.map(toApiSegment),
      )
      if (id !== projectId.value) return false
      if (before === signature()) {
        applyProject(project)
      } else {
        revision.value = project.revision
        savedSignature.value = before
      }
      if (!dirty.value) removeDraft(id)
      notice.value = '脚本已保存'
      return true
    } catch (error) {
      if (id !== projectId.value) return false
      saveError.value = error instanceof AuthApiError ? error.message : '保存失败'
      return false
    } finally {
      saving.value = false
      saveInFlight = null
      if (before !== signature()) {
        cancelSaveTimer()
        saveTimer = window.setTimeout(() => {
          void saveProject()
        }, 500)
      }
    }
  })()
  return saveInFlight
}

async function saveBeforeLeaving(): Promise<boolean> {
  cancelSaveTimer()
  if (saveInFlight && !(await saveInFlight)) return false
  if (!dirty.value || !projectId.value) return true
  return (await saveProject()) && !dirty.value
}

async function switchMedia(event: Event) {
  const select = event.target as HTMLSelectElement
  const next = select.value
  select.value = selectedMediaId.value
  switchingMedia.value = true
  try {
    if (await saveBeforeLeaving()) selectedMediaId.value = next
  } finally {
    switchingMedia.value = false
  }
}

function warnUnsaved(event: BeforeUnloadEvent) {
  if (!projectId.value || !dirty.value) return
  rememberDraft()
  event.preventDefault()
  event.returnValue = ''
}

function draftKey(id: string) {
  return 'vedioai:narration:draft:' + draftOwner + ':' + id
}

function rememberDraft() {
  if (!draftOwner || !projectId.value || !dirty.value) return
  try {
    window.sessionStorage.setItem(draftKey(projectId.value), JSON.stringify({
      revision: revision.value, voice: voice.value, speed: speed.value,
      duckingDb: duckingDb.value, segments: segments.value,
    }))
  } catch {
    // The editor remains usable when browser storage is unavailable.
  }
}

function recoverDraft() {
  if (!draftOwner || !projectId.value) return
  try {
    const raw = window.sessionStorage.getItem(draftKey(projectId.value))
    if (!raw) return
    const draft = JSON.parse(raw)
    if (draft.revision !== revision.value) {
      saveError.value = '服务器脚本已有新版本，本标签页仍保留旧草稿'
      return
    }
    if (!Array.isArray(draft.segments)) return
    segments.value = draft.segments
    voice.value = draft.voice
    speed.value = draft.speed
    duckingDb.value = draft.duckingDb
    notice.value = '已恢复本标签页中未保存的草稿'
  } catch {
    // Keep the server version when browser draft storage is unreadable.
  }
}

function removeDraft(id: string) {
  if (!draftOwner) return
  try {
    window.sessionStorage.removeItem(draftKey(id))
  } catch {
    // Browser storage is optional.
  }
}

onBeforeRouteLeave((to) => {
  if (to.name === 'login' || to.name === 'forbidden') {
    rememberDraft()
    return true
  }
  return saveBeforeLeaving()
})

async function generateScript() {
  if (!projectId.value || generating.value) return
  cancelSaveTimer()
  scriptError.value = ''
  saveError.value = ''
  notice.value = ''
  try {
    const project = await generateNarration(projectId.value)
    projectStatus.value = project.status
    pollProject(project.projectId)
  } catch (error) {
    saveError.value = error instanceof AuthApiError ? error.message : '无法启动脚本生成'
  }
}

function pollProject(id: string) {
  const seq = ++projectSequence
  const tick = async () => {
    if (seq !== projectSequence) return
    try {
      const project = await fetchNarrationById(id)
      if (seq !== projectSequence) return
      applyProject(project)
      if (project.status === 'QUEUED' || project.status === 'GENERATING') {
        projectTimer = window.setTimeout(tick, 2000)
      } else if (project.status === 'READY') {
        notice.value = project.scriptSource === 'AI'
          ? 'AI 解说脚本已生成'
          : project.scriptNote || '解说脚本已生成'
      }
    } catch (error) {
      if (seq !== projectSequence) return
      scriptError.value = error instanceof AuthApiError ? error.message : '无法读取脚本生成进度'
    }
  }
  void tick()
}

async function loadRevisions(id: string) {
  const seq = ++revisionSequence
  revisionLoading.value = true
  revisionError.value = ''
  try {
    const list = await fetchNarrationRevisions(id)
    if (seq !== revisionSequence || id !== projectId.value) return
    revisions.value = list
    const known = list.some((revision) => revision.revisionId === selectedRevisionId.value)
    if (!known) {
      selectedRevisionId.value = (list.find(
        (revision) => revision.approvalStatus === 'APPROVED',
      ) ?? list[0])?.revisionId ?? ''
    }
  } catch (error) {
    if (seq !== revisionSequence) return
    revisionError.value = error instanceof AuthApiError ? error.message : '无法加载版本'
  } finally {
    if (seq === revisionSequence) revisionLoading.value = false
  }
}

function revisionStatusLabel(revision: NarrationRevision) {
  if (revision.approvalStatus === 'APPROVED') return '已批准'
  if (revision.approvalStatus === 'REVOKED') return '已撤销'
  return '待批准'
}

async function saveRevision() {
  if (!projectId.value || generating.value || creatingRevision.value) return
  const saved = await saveProject()
  if (!saved) return
  creatingRevision.value = true
  revisionError.value = ''
  try {
    const revision = await createNarrationRevision(projectId.value)
    selectedRevisionId.value = revision.revisionId
    await loadRevisions(projectId.value)
    notice.value = `已保存版本 v${revision.revisionNo}`
  } catch (error) {
    revisionError.value = error instanceof AuthApiError ? error.message : '保存版本失败'
  } finally {
    creatingRevision.value = false
  }
}

async function approveSelectedRevision() {
  if (!selectedRevisionId.value || approvingRevision.value) return
  approvingRevision.value = true
  revisionError.value = ''
  try {
    const revision = await approveNarrationRevision(selectedRevisionId.value)
    await loadRevisions(projectId.value)
    notice.value = `已批准版本 v${revision.revisionNo}`
  } catch (error) {
    revisionError.value = error instanceof AuthApiError ? error.message : '批准版本失败'
  } finally {
    approvingRevision.value = false
  }
}

async function renderNarration() {
  if (!projectId.value || generating.value || rendering.value) return
  if (!approvedRevision.value) {
    renderError.value = '请先保存版本并批准，再生成成片'
    return
  }

  resetRender()
  renderStatus.value = 'QUEUED'
  try {
    const render = await createNarrationRender(
      projectId.value,
      approvedRevision.value.revisionId,
    )
    renderId.value = render.renderId
    renderFileName.value = render.fileName ?? ''
    renderStatus.value = render.status
    rememberRender(projectId.value, render.renderId)
    pollRender(render.renderId)
  } catch (error) {
    renderStatus.value = 'FAILED'
    renderError.value = error instanceof AuthApiError ? error.message : '无法启动解说成片'
  }
}

function pollRender(id: string) {
  const seq = ++renderSequence
  const tick = async () => {
    if (seq !== renderSequence) return
    try {
      const render = await fetchNarrationRender(id)
      if (seq !== renderSequence) return
      renderStatus.value = render.status
      renderFileName.value = render.fileName ?? ''
      if (render.status === 'QUEUED' || render.status === 'RUNNING') {
        renderTimer = window.setTimeout(tick, 2000)
      } else if (render.status === 'SUCCEEDED') {
        notice.value = '解说成片已生成'
      } else {
        renderError.value = render.failureMessage || '解说成片生成失败'
      }
    } catch (error) {
      if (seq !== renderSequence) return
      renderStatus.value = 'FAILED'
      renderError.value = error instanceof AuthApiError ? error.message : '无法读取合成进度'
    }
  }
  void tick()
}

function resetRender() {
  renderSequence += 1
  if (renderTimer !== undefined) {
    window.clearTimeout(renderTimer)
    renderTimer = undefined
  }
  renderStatus.value = 'IDLE'
  renderId.value = ''
  renderFileName.value = ''
  renderError.value = ''
}

function rememberRender(id: string, currentRenderId: string) {
  try {
    localStorage.setItem(RENDER_KEY + id, currentRenderId)
  } catch {
    // Private browsing can disable storage; the current session still works.
  }
}

function restoreRender(id: string) {
  try {
    const currentRenderId = localStorage.getItem(RENDER_KEY + id)
    if (!currentRenderId) return
    renderId.value = currentRenderId
    pollRender(currentRenderId)
  } catch {
    // Private browsing can disable storage; the current session still works.
  }
}

async function downloadRender() {
  if (!renderId.value) return
  try {
    await downloadNarrationRender(renderId.value, renderFileName.value)
    notice.value = '已开始下载'
  } catch (error) {
    renderError.value = error instanceof AuthApiError ? error.message : '下载失败'
  }
}

function normalizeSegment(segment: ScriptSegment) {
  const total = effectiveDuration()
  let start = Number(segment.startSec)
  if (!Number.isFinite(start)) start = 0
  start = Math.max(0, Math.round(start * 10) / 10)
  if (total > 0) {
    start = Math.min(start, Math.max(0, total - 0.1))
  }
  let end = Number(segment.endSec)
  if (!Number.isFinite(end) || end <= start) {
    end = start + 1
  }
  end = Math.round(end * 10) / 10
  if (total > 0) {
    end = Math.min(total, end)
  }
  segment.startSec = start
  segment.endSec = Math.max(start + 0.1, end)
}

function toApiSegment(segment: ScriptSegment): NarrationSegment {
  const startSec = Number.isFinite(segment.startSec) ? segment.startSec : 0
  const endSec = Number.isFinite(segment.endSec)
    ? Math.max(startSec + 0.1, segment.endSec)
    : startSec + 1
  return {
    segmentId: segment.id,
    startMs: Math.round(startSec * 1000),
    endMs: Math.round(endSec * 1000),
    text: segment.text.trim(),
  }
}

function stopPreview() {
  if (previewAudio) {
    previewAudio.pause()
    previewAudio.src = ''
    previewAudio = null
  }
  if (previewUrl) {
    URL.revokeObjectURL(previewUrl)
    previewUrl = ''
  }
}

async function previewSegment(segment: ScriptSegment) {
  if (!projectId.value || previewingId.value) return
  const text = segment.text.trim()
  if (!text) {
    previewError.value = '请先填写解说文案'
    return
  }
  stopPreview()
  previewError.value = ''
  previewingId.value = segment.id
  try {
    const blob = await previewNarrationSegment(
      projectId.value,
      segment.id,
      text,
      voice.value,
      speed.value,
    )
    previewUrl = URL.createObjectURL(blob)
    previewAudio = new Audio(previewUrl)
    previewAudio.onended = stopPreview
    previewAudio.onerror = () => {
      previewError.value = '试听播放失败'
      stopPreview()
    }
    await previewAudio.play()
  } catch (error) {
    previewError.value = error instanceof AuthApiError ? error.message : '试听失败'
  } finally {
    previewingId.value = ''
  }
}

function signature() {
  return JSON.stringify({
    voice: voice.value,
    speed: speed.value,
    duckingDb: duckingDb.value,
    segments: segments.value.map((segment) => [
      segment.id,
      Math.round(segment.startSec * 1000),
      Math.round(segment.endSec * 1000),
      segment.text,
    ]),
  })
}

function effectiveDuration() {
  if (duration.value > 0) return duration.value
  const ms = mediaList.value.find(
    (item) => item.mediaId === selectedMediaId.value,
  )?.durationMs
  return ms && ms > 0 ? ms / 1000 : 0
}

function addSegment() {
  if (generating.value) return
  const current = videoRef.value ? Math.floor(videoRef.value.currentTime) : 0
  const total = effectiveDuration()
  const startSec = segments.value.length > 0 && current === 0
    ? segments.value[segments.value.length - 1]!.endSec
    : current
  const endSec = total > 0
    ? Math.min(total, Math.max(startSec + 1, startSec + 15))
    : startSec + 15
  const seg: ScriptSegment = {
    id: `seg-${Date.now()}-${Math.random().toString(36).slice(2, 5)}`,
    startSec,
    endSec,
    text: '',
  }
  segments.value = [...segments.value, seg]
  activeSegmentId.value = seg.id
}

function onLoadedMetadata() {
  if (!videoRef.value) return
  duration.value = Number.isFinite(videoRef.value.duration)
    ? videoRef.value.duration
    : 0
  if (playbackResumeSec > 0) {
    videoRef.value.currentTime = playbackResumeSec
    playbackResumeSec = 0
    if (playbackShouldResume) {
      playbackShouldResume = false
      void videoRef.value.play()
    }
  }
}

function focusSegment(seg: ScriptSegment) {
  activeSegmentId.value = seg.id
  if (videoRef.value) {
    videoRef.value.currentTime = seg.startSec
  }
}

function removeSegment(id: string) {
  if (generating.value) return
  segments.value = segments.value.filter((item) => item.id !== id)
  if (activeSegmentId.value === id) {
    activeSegmentId.value = segments.value[0]?.id ?? ''
  }
}


onMounted(() => {
  window.addEventListener('beforeunload', warnUnsaved)
  void loadMedia()
})
onUnmounted(() => {
  window.removeEventListener('beforeunload', warnUnsaved)
  projectSequence += 1
  ticketSequence += 1
  cancelSaveTimer()
  resetRender()
  stopPreview()
})
</script>

<template>
  <section class="page">
    <header class="page-header">
      <h1>AI 解说</h1>
      <div v-if="mediaList.length > 0" class="nar-header-actions">
        <select
          :value="selectedMediaId"
          :disabled="switchingMedia"
          class="studio-select"
          aria-label="选择视频素材"
          @change="switchMedia"
        >
          <option v-for="item in mediaList" :key="item.mediaId" :value="item.mediaId">
            {{ item.displayName }}
          </option>
        </select>
        <button class="btn-ghost" type="button" :disabled="generating || !projectId" @click="addSegment">添加分段</button>
        <button
          class="btn-ghost"
          type="button"
          :disabled="generating || saving || !dirty"
          @click="saveProject"
        >
          {{ saving ? '保存中…' : dirty ? '保存' : '已保存' }}
        </button>
        <button
          class="btn-ghost"
          type="button"
          :disabled="generating || !projectId"
          @click="generateScript"
        >
          {{ generating ? '生成中…' : 'AI 生成脚本' }}
        </button>
        <button
          v-if="renderStatus === 'SUCCEEDED'"
          class="primary"
          type="button"
          @click="downloadRender"
        >
          下载解说成片
        </button>
        <button
          v-else
          class="primary"
          type="button"
          :disabled="generating || rendering || !approvedRevision"
          @click="renderNarration"
        >
          {{ rendering ? '合成中…' : '生成解说成片' }}
        </button>
      </div>
    </header>

    <p v-if="saveError || renderError || scriptError || previewError || revisionError" class="auth-message auth-field-error" role="alert">
      {{ saveError || renderError || scriptError || previewError || revisionError }}
    </p>
    <p v-else-if="notice" class="auth-message" role="status">{{ notice }}</p>
    <p v-else-if="scriptNote" class="auth-message" role="status">{{ scriptNote }}</p>

    <section v-if="listError" class="empty-box error" role="alert">
      <h2>加载失败</h2>
      <p>{{ listError }}</p>
      <button class="primary" type="button" @click="loadMedia">重试</button>
    </section>

    <section v-else-if="loadingList" class="empty-box">
      <p>正在加载素材…</p>
    </section>

    <section v-else-if="mediaList.length === 0" class="empty-box">
      <h2>暂无可配音的就绪素材</h2>
      <RouterLink class="primary" :to="{ name: 'media' }">前往素材库上传</RouterLink>
    </section>

    <div v-else class="nar-grid">
      <div class="card nar-preview-card">
        <div class="nar-viewport">
          <video
            v-if="playbackUrl"
            ref="videoRef"
            class="nar-video"
            :src="playbackUrl"
            controls
            playsinline
            @playing="onPlaybackStarted"
            @loadedmetadata="onLoadedMetadata"
            @error="handlePlaybackError"
          ></video>
          <div v-else class="nar-placeholder">
            <span>{{ playbackLoading ? '正在加载视频…' : playbackError || '选择素材开始编辑' }}</span>
          </div>

          <div v-if="activeSegment?.text.trim()" class="subtitle-overlay">
            <span>{{ activeSegment.text }}</span>
          </div>
        </div>

        <div class="nar-controls">
          <div>
            <span class="control-label">解说音色</span>
            <div class="voice-grid">
              <button
                v-for="preset in voicePresets"
                :key="preset.id"
                type="button"
                :class="['voice-card', { active: voice === preset.id }]"
                @click="voice = preset.id"
              >
                <strong>{{ preset.name }}</strong>
                <span>{{ preset.desc }}</span>
              </button>
            </div>
          </div>

          <div class="sliders-row">
            <label class="slider-field">
              <span class="slider-head">
                <span>口播语速</span>
                <span class="mono slider-val">{{ speed.toFixed(2) }}x</span>
              </span>
              <input v-model.number="speed" type="range" min="0.8" max="1.4" step="0.05">
            </label>

            <label class="slider-field">
              <span class="slider-head">
                <span>背景压低</span>
                <span class="mono">{{ duckingDb }} dB</span>
              </span>
              <input v-model.number="duckingDb" type="range" min="-24" max="-4" step="2">
            </label>
          </div>
        </div>
      </div>

      <section class="card script-card">
        <div class="script-head">
          <h2>时间码分镜脚本</h2>
          <span class="mono script-meta">
            {{ generating ? 'AI 生成中…' : `${segments.length} 段落 · ${totalChars} 字` }}
          </span>
        </div>

        <div class="revision-bar">
          <select
            v-model="selectedRevisionId"
            class="revision-select"
            aria-label="解说版本"
            :disabled="revisionLoading || revisions.length === 0"
          >
            <option v-if="revisions.length === 0" value="">暂无版本</option>
            <option
              v-for="rev in revisions"
              :key="rev.revisionId"
              :value="rev.revisionId"
            >
              v{{ rev.revisionNo }} · {{ revisionStatusLabel(rev) }} · {{ rev.segmentCount }} 段
            </option>
          </select>
          <button
            class="btn-ghost"
            type="button"
            :disabled="generating || creatingRevision"
            @click="saveRevision"
          >
            {{ creatingRevision ? '保存中…' : '保存版本' }}
          </button>
          <button
            class="btn-ghost"
            type="button"
            :disabled="!selectedRevisionId || approvingRevision"
            @click="approveSelectedRevision"
          >
            {{ approvingRevision ? '批准中…' : '批准选中' }}
          </button>
        </div>
        <p v-if="approvedRevision" class="revision-hint">
          成片绑定已批准 v{{ approvedRevision.revisionNo }}
        </p>
        <p v-else class="revision-hint warn">保存并批准版本后才能生成成片</p>

        <div v-if="segments.length === 0 && generating" class="script-empty">
          <p>正在生成解说脚本…</p>
        </div>

        <div v-else-if="segments.length === 0" class="script-empty">
          <p>暂无解说分段</p>
          <button class="btn-ghost" type="button" @click="addSegment">添加分段</button>
        </div>

        <div v-else class="script-list">
          <div
            v-for="seg in segments"
            :key="seg.id"
            :class="['script-item', { active: activeSegmentId === seg.id }]"
            @click="focusSegment(seg)"
          >
            <div class="script-item-head">
              <div class="script-time-edit">
                <input
                  v-model.number="seg.startSec"
                  class="script-time-input mono"
                  type="number"
                  min="0"
                  step="0.1"
                  aria-label="开始秒"
                  :disabled="generating"
                  @input="normalizeSegment(seg)"
                  @click.stop
                >
                <span>–</span>
                <input
                  v-model.number="seg.endSec"
                  class="script-time-input mono"
                  type="number"
                  min="0"
                  step="0.1"
                  aria-label="结束秒"
                  :disabled="generating"
                  @input="normalizeSegment(seg)"
                  @click.stop
                >
                <button
                  class="script-preview-btn"
                  type="button"
                  :disabled="generating || previewingId === seg.id || !seg.text.trim()"
                  @click.stop="previewSegment(seg)"
                >
                  {{ previewingId === seg.id ? '生成中…' : '试听' }}
                </button>
              </div>
              <button class="script-remove" type="button" :disabled="generating" aria-label="删除段落" @click.stop="removeSegment(seg.id)">×</button>
            </div>
            <textarea
              v-model="seg.text"
              rows="2"
              placeholder="输入该时间段的解说文案…"
              :disabled="generating"
              @focus="activeSegmentId = seg.id"
            ></textarea>
          </div>
        </div>
      </section>
    </div>
  </section>
</template>

<style scoped>
.nar-header-actions {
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
  font-size: var(--fs-ui);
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
  font-size: var(--fs-card-title);
}

.empty-box p {
  margin: 0;
  color: var(--text-secondary);
  font-size: var(--fs-ui);
}

.nar-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.35fr);
  gap: 18px;
  align-items: start;
}

.nar-preview-card {
  padding: 0;
  overflow: hidden;
}

.nar-viewport {
  position: relative;
  aspect-ratio: 16 / 9;
  background: #000;
}

.nar-video {
  display: block;
  width: 100%;
  height: 100%;
  object-fit: contain;
}

.nar-placeholder {
  display: grid;
  width: 100%;
  height: 100%;
  place-items: center;
  color: var(--muted);
  font-size: var(--fs-ui);
}

.subtitle-overlay {
  position: absolute;
  inset: auto 14px 44px;
  text-align: center;
  pointer-events: none;
}

.subtitle-overlay span {
  display: inline-block;
  padding: 5px 12px;
  border-radius: 7px;
  background: rgb(10 10 14 / 80%);
  color: #fff;
  font-size: var(--fs-ui);
  backdrop-filter: blur(8px);
}

.nar-controls {
  display: grid;
  gap: 16px;
  padding: 16px;
}

.control-label {
  display: block;
  margin-bottom: 8px;
  color: var(--text-secondary);
  font-size: var(--fs-meta);
  font-weight: 560;
}

.voice-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
}

.voice-card {
  display: grid;
  gap: 3px;
  padding: 10px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: var(--inset);
  color: var(--text);
  text-align: left;
  cursor: pointer;
  transition: border-color 140ms ease, background-color 140ms ease;
}

.voice-card strong {
  font-size: var(--fs-meta);
  font-weight: 600;
}

.voice-card span {
  color: var(--muted);
  font-size: var(--fs-micro);
}

.voice-card.active {
  border-color: var(--amber-line);
  background: var(--amber-soft);
}

.voice-card.active strong {
  color: var(--amber);
}

.sliders-row {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 14px;
  padding-top: 12px;
  border-top: 1px solid var(--line);
}

.slider-field {
  display: grid;
  gap: 6px;
  font-size: var(--fs-meta);
  color: var(--text-secondary);
}

.slider-head {
  display: flex;
  justify-content: space-between;
}

.slider-val {
  color: var(--amber);
}

.slider-field input[type='range'] {
  width: 100%;
  accent-color: var(--amber);
  cursor: pointer;
}

.script-card {
  display: grid;
  gap: 14px;
  padding: 16px;
}

.script-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding-bottom: 12px;
  border-bottom: 1px solid var(--line);
}

.script-head h2 {
  margin: 0;
  font-size: var(--fs-body);
}

.script-meta {
  padding: 2px 8px;
  border-radius: 6px;
  background: var(--inset);
  color: var(--text-secondary);
  font-size: var(--fs-meta);
}

.revision-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.revision-select {
  min-width: 180px;
  height: 32px;
  padding: 0 8px;
  border: 1px solid var(--line);
  border-radius: 7px;
  background: var(--panel);
  color: var(--text);
  font-size: var(--fs-meta);
}

.revision-hint {
  margin: -4px 0 0;
  color: var(--muted);
  font-size: var(--fs-micro);
}

.revision-hint.warn {
  color: var(--amber);
}

.script-empty {
  display: grid;
  justify-items: center;
  gap: 10px;
  padding: 40px 12px;
  text-align: center;
}

.script-empty p {
  margin: 0;
  color: var(--muted);
  font-size: var(--fs-ui);
}

.script-list {
  display: grid;
  gap: 10px;
}

.script-item {
  display: grid;
  gap: 8px;
  padding: 12px;
  border: 1px solid var(--line);
  border-radius: 10px;
  background: var(--inset);
  cursor: pointer;
  transition: border-color 150ms ease, background-color 150ms ease;
}

.script-item.active {
  border-color: var(--amber-line);
  background: var(--elevated);
}

.script-item-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.script-time-edit {
  display: flex;
  align-items: center;
  gap: 4px;
  color: var(--muted);
  font-size: var(--fs-micro);
}

.script-time-input {
  width: 58px;
  height: 24px;
  padding: 0 4px;
  border: 1px solid var(--line);
  border-radius: 5px;
  background: var(--panel);
  color: var(--amber);
  font-size: var(--fs-micro);
  text-align: right;
}

.script-time-input:focus {
  border-color: var(--line-strong);
  outline: none;
}

.script-preview-btn {
  height: 24px;
  padding: 0 8px;
  border: 1px solid var(--line);
  border-radius: 5px;
  background: transparent;
  color: var(--text-secondary);
  font-size: var(--fs-micro);
  cursor: pointer;
}

.script-preview-btn:hover:not(:disabled) {
  border-color: var(--line-strong);
  background: var(--hover);
  color: var(--text);
}

.script-preview-btn:disabled {
  cursor: not-allowed;
  opacity: 0.45;
}

.script-remove {
  border: 0;
  background: transparent;
  color: var(--muted);
  font-size: var(--fs-card-title);
  line-height: 1;
  cursor: pointer;
}

.script-remove:hover {
  color: var(--error);
}

.script-item textarea {
  width: 100%;
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--text);
  font-size: var(--fs-ui);
  line-height: 1.6;
  resize: vertical;
  outline: none;
}

.script-item textarea::placeholder {
  color: var(--muted);
}

@media (max-width: 960px) {
  .nar-grid {
    grid-template-columns: 1fr;
  }
}
</style>