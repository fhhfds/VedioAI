<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'

import {
  askAnalysis,
  createAnalysis,
  fetchAnalysis,
  fetchAnalysisModels,
  fetchAnalysisRuns,
  type AnalysisEvidence,
  type AnalysisRun,
  type AnalysisRunSummary,
} from '@/api/analysis'
import { AuthApiError } from '@/api/auth'
import { fetchMediaList, fetchPlaybackTicket, type MediaSummary } from '@/api/media'
import StudioSelect, { type SelectOption } from '@/components/common/StudioSelect.vue'

interface MultiVideoAnswer {
  mediaId: string
  content: string
  evidence: AnalysisEvidence[]
  error?: string
}

interface MultiVideoTurn {
  id: string
  question: string
  targetMediaId: string
  createdAt: string
  answers: MultiVideoAnswer[]
}

interface AnalysisThread {
  id: string
  title: string
  goal: string
  model: string
  createdAt: string
  runIdsByMediaId: Record<string, string>
  multiTurns?: MultiVideoTurn[]
}

interface AnalysisWorkspace {
  id: string
  name: string
  mediaIds: string[]
  createdAt: string
  threads: AnalysisThread[]
}

const DEFAULT_MODEL = 'deepseek-ai/DeepSeek-V3.2'
const WORKSPACES_STORAGE_KEY = 'vedioai:analysis:workspaces:v1'
const QUICK_PROMPTS = [
  '总结核心内容，列出关键时间点',
  '梳理主要人物、事件脉络与关键转折',
  '提炼核心知识点并整理结构化笔记',
] as const

const route = useRoute()
const router = useRouter()

const mediaList = ref<MediaSummary[]>([])
const loadingMedia = ref(false)
const mediaError = ref('')

const models = ref<string[]>([])
const selectedModel = ref(DEFAULT_MODEL)

const workspaces = ref<AnalysisWorkspace[]>([])
const activeWorkspaceId = ref('')
const activeThreadId = ref('')
const loadingRuns = ref(false)

/** Live AnalysisRun details keyed by analysisId */
const runDetails = ref<Record<string, AnalysisRun>>({})
/** Live AnalysisRun summaries keyed by mediaId (for single-video history hydration) */
const backendRunsByMedia = ref<Record<string, AnalysisRunSummary[]>>({})

const composerText = ref('')
const askScope = ref<string>('ALL')
const submitting = ref(false)
const asking = ref(false)
const errorMessage = ref('')

const leftOpen = ref(true)
const rightOpen = ref(true)

const activePreviewMediaId = ref('')
const playbackUrl = ref('')
const playbackLoading = ref(false)
const playbackError = ref('')
const videoRef = ref<HTMLVideoElement | null>(null)
const chatScrollRef = ref<HTMLElement | null>(null)

/** Workspace create / edit modal state */
const modalOpen = ref(false)
const modalMode = ref<'create' | 'edit'>('create')
const modalName = ref('')
const modalSearch = ref('')
const modalPickedIds = ref<string[]>([])

const pollTimers = new Map<string, number>()
let playbackSequence = 0
let pendingSeek: { mediaId: string; seconds: number } | null = null

const mediaMap = computed(() => {
  const map = new Map<string, MediaSummary>()
  for (const item of mediaList.value) {
    map.set(item.mediaId, item)
  }
  return map
})

const activeWorkspace = computed(() =>
  workspaces.value.find((w) => w.id === activeWorkspaceId.value) ?? null,
)

const workspaceMedia = computed(() => {
  if (!activeWorkspace.value) return []
  return activeWorkspace.value.mediaIds
    .map((id) => mediaMap.value.get(id))
    .filter((item): item is MediaSummary => Boolean(item))
})

const activeThread = computed(() => {
  if (!activeWorkspace.value || !activeThreadId.value) return null
  return activeWorkspace.value.threads.find((t) => t.id === activeThreadId.value) ?? null
})

const isMultiVideoWorkspace = computed(() => workspaceMedia.value.length > 1)

const threadMediaEntries = computed(() => {
  const thread = activeThread.value
  if (!thread) return []
  const ids = Object.keys(thread.runIdsByMediaId)
  return ids.map((mediaId) => {
    const analysisId = thread.runIdsByMediaId[mediaId] ?? ''
    return {
      mediaId,
      media: mediaMap.value.get(mediaId) ?? null,
      analysisId,
      run: analysisId ? runDetails.value[analysisId] ?? null : null,
    }
  })
})

const singleEntry = computed(() =>
  threadMediaEntries.value.length === 1 ? threadMediaEntries.value[0] ?? null : null,
)

const succeededEntries = computed(() =>
  threadMediaEntries.value.filter((entry) => entry.run?.status === 'SUCCEEDED'),
)

const threadStatus = computed<'idle' | 'running' | 'succeeded' | 'partial' | 'failed'>(() => {
  const entries = threadMediaEntries.value
  if (entries.length === 0) return 'idle'
  const statuses = entries.map((e) => e.run?.status ?? 'QUEUED')
  if (statuses.some((s) => s === 'QUEUED' || s === 'RUNNING')) return 'running'
  const okCount = statuses.filter((s) => s === 'SUCCEEDED').length
  if (okCount === statuses.length) return 'succeeded'
  if (okCount > 0) return 'partial'
  return 'failed'
})

const canFollowUp = computed(() =>
  Boolean(activeThread.value) && succeededEntries.value.length > 0 && !asking.value && !submitting.value,
)

const modelOptions = computed<SelectOption[]>(() => {
  const list = models.value.length > 0 ? models.value : [selectedModel.value]
  return list.map((m) => ({
    value: m,
    label: shortModelName(m),
    hint: m.includes('/') ? m.split('/')[0] : undefined,
  }))
})

const scopeOptions = computed<SelectOption[]>(() => {
  const ready = succeededEntries.value
  return [
    { value: 'ALL', label: `全部 ${ready.length} 个视频` },
    ...ready.map((e) => ({
      value: e.mediaId,
      label: e.media?.displayName || e.mediaId,
    })),
  ]
})

const filteredModalMedia = computed(() => {
  const q = modalSearch.value.trim().toLowerCase()
  if (!q) return mediaList.value
  return mediaList.value.filter((item) => item.displayName.toLowerCase().includes(q))
})

const activePreviewMedia = computed(() =>
  mediaMap.value.get(activePreviewMediaId.value) ?? null,
)

onMounted(() => {
  if (window.innerWidth <= 960) {
    leftOpen.value = false
    rightOpen.value = false
  }
  void init()
})

onUnmounted(() => {
  stopAllPolling()
})

watch(activeWorkspaceId, () => {
  const ws = activeWorkspace.value
  if (!ws) return
  if (!ws.mediaIds.includes(activePreviewMediaId.value)) {
    activePreviewMediaId.value = ws.mediaIds[0] ?? ''
  }
  askScope.value = 'ALL'
  errorMessage.value = ''
  if (ws.mediaIds.length === 1 && ws.mediaIds[0]) {
    void hydrateSingleVideoRuns(ws)
  }
})

watch(activeThreadId, () => {
  errorMessage.value = ''
  askScope.value = 'ALL'
  const thread = activeThread.value
  if (!thread) return
  void ensureThreadRunsLoaded(thread)
  const firstMedia = Object.keys(thread.runIdsByMediaId)[0]
  if (firstMedia && !activePreviewMediaId.value) {
    activePreviewMediaId.value = firstMedia
  }
  if (thread.model && (models.value.length === 0 || models.value.includes(thread.model))) {
    selectedModel.value = thread.model
  }
  void scrollChatToBottom()
})

watch(activePreviewMediaId, (mediaId) => {
  void loadPlayback(mediaId)
})

async function init() {
  await Promise.all([loadMedia(), loadModels()])
}

async function loadMedia() {
  loadingMedia.value = true
  mediaError.value = ''
  try {
    const page = await fetchMediaList({
      status: 'READY',
      page: 1,
      pageSize: 50,
      sort: 'CREATED_DESC',
    })
    mediaList.value = page.items
    restoreWorkspaces()
  } catch (error) {
    mediaError.value = error instanceof AuthApiError ? error.message : '无法加载素材库'
  } finally {
    loadingMedia.value = false
  }
}

async function loadModels() {
  try {
    const result = await fetchAnalysisModels()
    models.value = result.models
    if (!result.models.includes(selectedModel.value) && result.models[0]) {
      selectedModel.value = result.models[0]
    }
  } catch {
    // Fall back to DEFAULT_MODEL; submission path surfaces server error if invalid.
  }
}

function restoreWorkspaces() {
  const validIds = new Set(mediaList.value.map((m) => m.mediaId))
  let loaded: AnalysisWorkspace[] = []
  try {
    const raw = window.localStorage.getItem(WORKSPACES_STORAGE_KEY)
    if (raw) {
      const parsed = JSON.parse(raw) as AnalysisWorkspace[]
      if (Array.isArray(parsed)) {
        loaded = parsed
          .map((ws) => ({
            ...ws,
            mediaIds: (ws.mediaIds ?? []).filter((id) => validIds.has(id)),
            threads: Array.isArray(ws.threads) ? ws.threads : [],
          }))
          .filter((ws) => ws.mediaIds.length > 0)
      }
    }
  } catch {
    loaded = []
  }

  workspaces.value = loaded

  const queryMediaId = typeof route.query.mediaId === 'string' ? route.query.mediaId : ''
  const queryAnalysisId = typeof route.query.analysisId === 'string' ? route.query.analysisId : ''

  if (queryMediaId && validIds.has(queryMediaId)) {
    let target = workspaces.value.find(
      (ws) => ws.mediaIds.length === 1 && ws.mediaIds[0] === queryMediaId,
    )
    if (!target) {
      target = createWorkspaceRecord([queryMediaId])
    }
    activeWorkspaceId.value = target.id
    activePreviewMediaId.value = queryMediaId
    if (queryAnalysisId) {
      const existing = target.threads.find((t) =>
        Object.values(t.runIdsByMediaId).includes(queryAnalysisId),
      )
      if (existing) activeThreadId.value = existing.id
    }
    return
  }

  if (workspaces.value.length > 0) {
    const first = workspaces.value[0]!
    activeWorkspaceId.value = first.id
    activePreviewMediaId.value = first.mediaIds[0] ?? ''
    if (first.threads[0]) {
      activeThreadId.value = first.threads[0].id
    }
    return
  }

  if (mediaList.value.length > 0) {
    const initial = createWorkspaceRecord([mediaList.value[0]!.mediaId])
    activeWorkspaceId.value = initial.id
    activePreviewMediaId.value = initial.mediaIds[0] ?? ''
  }
}

function saveWorkspaces() {
  try {
    window.localStorage.setItem(WORKSPACES_STORAGE_KEY, JSON.stringify(workspaces.value))
  } catch {
    // Ignore storage quota or private-mode errors.
  }
}

function createWorkspaceRecord(mediaIds: string[], customName?: string): AnalysisWorkspace {
  const firstMedia = mediaMap.value.get(mediaIds[0] ?? '')
  const fallbackName = mediaIds.length > 1
    ? `${firstMedia?.displayName || '视频组'} 等 ${mediaIds.length} 个视频`
    : (firstMedia?.displayName || '未命名工作区')

  const ws: AnalysisWorkspace = {
    id: `ws_${Date.now()}_${Math.random().toString(36).slice(2, 6)}`,
    name: customName?.trim() || fallbackName,
    mediaIds: [...mediaIds],
    createdAt: new Date().toISOString(),
    threads: [],
  }
  workspaces.value.unshift(ws)
  saveWorkspaces()
  return ws
}

async function hydrateSingleVideoRuns(ws: AnalysisWorkspace) {
  const mediaId = ws.mediaIds[0]
  if (!mediaId) return
  loadingRuns.value = true
  try {
    const res = await fetchAnalysisRuns(mediaId, 20)
    backendRunsByMedia.value[mediaId] = res.items
    const knownRunIds = new Set(
      ws.threads.flatMap((t) => Object.values(t.runIdsByMediaId)),
    )
    let changed = false
    for (const summary of res.items) {
      if (!knownRunIds.has(summary.analysisId)) {
        ws.threads.push({
          id: `th_${summary.analysisId}`,
          title: summary.goal,
          goal: summary.goal,
          model: summary.model,
          createdAt: summary.createdAt,
          runIdsByMediaId: { [summary.mediaId]: summary.analysisId },
        })
        changed = true
      }
    }
    if (changed) {
      ws.threads.sort((a, b) => b.createdAt.localeCompare(a.createdAt))
      saveWorkspaces()
    }
    const queryAnalysisId = typeof route.query.analysisId === 'string' ? route.query.analysisId : ''
    if (!activeThreadId.value && ws.id === activeWorkspaceId.value) {
      const matched = queryAnalysisId
        ? ws.threads.find((t) => Object.values(t.runIdsByMediaId).includes(queryAnalysisId))
        : ws.threads[0]
      if (matched) {
        activeThreadId.value = matched.id
      }
    }
  } catch {
    // Keep local workspace intact even if history fetch fails transiently.
  } finally {
    loadingRuns.value = false
  }
}

async function ensureThreadRunsLoaded(thread: AnalysisThread) {
  const entries = Object.entries(thread.runIdsByMediaId)
  await Promise.all(
    entries.map(async ([, analysisId]) => {
      if (!analysisId) return
      try {
        const detail = await fetchAnalysis(analysisId)
        runDetails.value[analysisId] = detail
        if (detail.status === 'QUEUED' || detail.status === 'RUNNING') {
          startPolling(analysisId)
        }
      } catch (error) {
        errorMessage.value = error instanceof AuthApiError ? error.message : '无法加载分析详情'
      }
    }),
  )
}

function startPolling(analysisId: string) {
  if (pollTimers.has(analysisId)) return
  const tick = async () => {
    pollTimers.delete(analysisId)
    try {
      const current = await fetchAnalysis(analysisId)
      runDetails.value[analysisId] = current
      if (current.status === 'QUEUED' || current.status === 'RUNNING') {
        const timer = window.setTimeout(() => void tick(), 2000)
        pollTimers.set(analysisId, timer)
      }
    } catch {
      // Stop polling silently on error; user can retry or reopen thread.
    }
  }
  const timer = window.setTimeout(() => void tick(), 1800)
  pollTimers.set(analysisId, timer)
}

function stopAllPolling() {
  for (const timer of pollTimers.values()) {
    window.clearTimeout(timer)
  }
  pollTimers.clear()
}

function selectWorkspace(ws: AnalysisWorkspace) {
  activeWorkspaceId.value = ws.id
  activeThreadId.value = ws.threads[0]?.id ?? ''
  if (ws.mediaIds[0]) {
    activePreviewMediaId.value = ws.mediaIds[0]
    void router.replace({ name: 'analysis', query: { mediaId: ws.mediaIds[0] } })
  }
}

function selectThread(ws: AnalysisWorkspace, thread: AnalysisThread) {
  activeWorkspaceId.value = ws.id
  activeThreadId.value = thread.id
  const primaryMedia = Object.keys(thread.runIdsByMediaId)[0] ?? ws.mediaIds[0] ?? ''
  const primaryAnalysis = primaryMedia ? thread.runIdsByMediaId[primaryMedia] : ''
  if (primaryMedia) {
    activePreviewMediaId.value = primaryMedia
    void router.replace({
      name: 'analysis',
      query: primaryAnalysis
        ? { mediaId: primaryMedia, analysisId: primaryAnalysis }
        : { mediaId: primaryMedia },
    })
  }
}

function startNewThread(ws?: AnalysisWorkspace) {
  if (ws && ws.id !== activeWorkspaceId.value) {
    activeWorkspaceId.value = ws.id
  }
  activeThreadId.value = ''
  composerText.value = ''
  errorMessage.value = ''
}

function deleteWorkspace(wsId: string) {
  workspaces.value = workspaces.value.filter((w) => w.id !== wsId)
  saveWorkspaces()
  if (activeWorkspaceId.value === wsId) {
    const next = workspaces.value[0] ?? null
    activeWorkspaceId.value = next?.id ?? ''
    activeThreadId.value = next?.threads[0]?.id ?? ''
    activePreviewMediaId.value = next?.mediaIds[0] ?? ''
  }
}

function openCreateWorkspaceModal() {
  modalMode.value = 'create'
  modalName.value = ''
  modalSearch.value = ''
  modalPickedIds.value = mediaList.value[0] ? [mediaList.value[0].mediaId] : []
  modalOpen.value = true
}

function openEditWorkspaceModal(ws?: AnalysisWorkspace) {
  const target = ws ?? activeWorkspace.value
  if (!target) return
  if (target.id !== activeWorkspaceId.value) {
    activeWorkspaceId.value = target.id
  }
  modalMode.value = 'edit'
  modalName.value = target.name
  modalSearch.value = ''
  modalPickedIds.value = [...target.mediaIds]
  modalOpen.value = true
}

function togglePickedMedia(mediaId: string) {
  if (modalPickedIds.value.includes(mediaId)) {
    modalPickedIds.value = modalPickedIds.value.filter((id) => id !== mediaId)
  } else {
    modalPickedIds.value = [...modalPickedIds.value, mediaId]
  }
}

function confirmWorkspaceModal() {
  if (modalPickedIds.value.length === 0) return
  if (modalMode.value === 'create') {
    const ws = createWorkspaceRecord(modalPickedIds.value, modalName.value)
    activeWorkspaceId.value = ws.id
    activeThreadId.value = ''
    activePreviewMediaId.value = ws.mediaIds[0] ?? ''
    composerText.value = ''
  } else if (activeWorkspace.value) {
    const ws = activeWorkspace.value
    ws.mediaIds = [...modalPickedIds.value]
    if (modalName.value.trim()) {
      ws.name = modalName.value.trim()
    }
    if (!ws.mediaIds.includes(activePreviewMediaId.value)) {
      activePreviewMediaId.value = ws.mediaIds[0] ?? ''
    }
    saveWorkspaces()
  }
  modalOpen.value = false
}

async function handleComposerSubmit(customPrompt?: string) {
  const text = (customPrompt ?? composerText.value).trim()
  if (!text || !activeWorkspace.value) return

  if (!activeThread.value) {
    await startThreadAnalysis(text)
  } else {
    await submitFollowUp(text)
  }
}

async function startThreadAnalysis(goalText: string) {
  const ws = activeWorkspace.value
  if (!ws || ws.mediaIds.length === 0 || submitting.value) return

  submitting.value = true
  errorMessage.value = ''
  composerText.value = ''

  const runIdsByMediaId: Record<string, string> = {}
  const errors: string[] = []

  try {
    const results = await Promise.allSettled(
      ws.mediaIds.map(async (mediaId) => {
        const created = await createAnalysis(mediaId, goalText, selectedModel.value)
        return { mediaId, created }
      }),
    )

    for (const item of results) {
      if (item.status === 'fulfilled') {
        const { mediaId, created } = item.value
        runIdsByMediaId[mediaId] = created.analysisId
        runDetails.value[created.analysisId] = created
        if (created.status === 'QUEUED' || created.status === 'RUNNING') {
          startPolling(created.analysisId)
        }
      } else {
        const err = item.reason
        errors.push(err instanceof AuthApiError ? err.message : '提交分析失败')
      }
    }

    if (Object.keys(runIdsByMediaId).length === 0) {
      errorMessage.value = errors[0] || '提交分析失败'
      composerText.value = goalText
      return
    }

    const thread: AnalysisThread = {
      id: `th_${Date.now()}_${Math.random().toString(36).slice(2, 6)}`,
      title: goalText,
      goal: goalText,
      model: selectedModel.value,
      createdAt: new Date().toISOString(),
      runIdsByMediaId,
      multiTurns: ws.mediaIds.length > 1 ? [] : undefined,
    }
    ws.threads.unshift(thread)
    saveWorkspaces()
    activeThreadId.value = thread.id
    if (errors.length > 0) {
      errorMessage.value = `部分视频提交失败：${errors[0]}`
    }
    await scrollChatToBottom()
  } finally {
    submitting.value = false
  }
}

async function retryVideoRun(mediaId: string) {
  const thread = activeThread.value
  if (!thread || submitting.value) return
  submitting.value = true
  errorMessage.value = ''
  try {
    const created = await createAnalysis(mediaId, thread.goal, selectedModel.value)
    thread.runIdsByMediaId[mediaId] = created.analysisId
    runDetails.value[created.analysisId] = created
    saveWorkspaces()
    if (created.status === 'QUEUED' || created.status === 'RUNNING') {
      startPolling(created.analysisId)
    }
  } catch (error) {
    errorMessage.value = error instanceof AuthApiError ? error.message : '重试分析失败'
  } finally {
    submitting.value = false
  }
}

async function submitFollowUp(questionText: string) {
  const thread = activeThread.value
  if (!thread || asking.value || succeededEntries.value.length === 0) return

  asking.value = true
  errorMessage.value = ''
  composerText.value = ''

  try {
    if (singleEntry.value && singleEntry.value.run) {
      const analysisId = singleEntry.value.analysisId
      await askAnalysis(analysisId, questionText)
      runDetails.value[analysisId] = await fetchAnalysis(analysisId)
      await scrollChatToBottom()
      return
    }

    const targets = askScope.value === 'ALL'
      ? succeededEntries.value
      : succeededEntries.value.filter((entry) => entry.mediaId === askScope.value)

    if (targets.length === 0) {
      errorMessage.value = '所选视频尚未完成分析'
      composerText.value = questionText
      return
    }

    const settled = await Promise.allSettled(
      targets.map(async (entry) => {
        const res = await askAnalysis(entry.analysisId, questionText)
        return { mediaId: entry.mediaId, res }
      }),
    )

    const answers: MultiVideoAnswer[] = settled.map((item, idx) => {
      const target = targets[idx]!
      if (item.status === 'fulfilled') {
        return {
          mediaId: item.value.mediaId,
          content: item.value.res.content,
          evidence: item.value.res.evidence ?? [],
        }
      }
      return {
        mediaId: target.mediaId,
        content: '',
        evidence: [],
        error: item.reason instanceof AuthApiError ? item.reason.message : '回答失败',
      }
    })

    const turn: MultiVideoTurn = {
      id: `turn_${Date.now()}`,
      question: questionText,
      targetMediaId: askScope.value,
      createdAt: new Date().toISOString(),
      answers,
    }
    thread.multiTurns = [...(thread.multiTurns ?? []), turn]
    saveWorkspaces()
    await scrollChatToBottom()
  } catch (error) {
    errorMessage.value = error instanceof AuthApiError ? error.message : '提问失败'
    composerText.value = questionText
  } finally {
    asking.value = false
  }
}

function onComposerKeydown(event: KeyboardEvent) {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault()
    void handleComposerSubmit()
  }
}

let playbackRetried = false

async function loadPlayback(mediaId: string, isRetry = false) {
  const seq = ++playbackSequence
  if (!isRetry) {
    playbackRetried = false
  }
  playbackUrl.value = ''
  playbackError.value = ''
  if (!mediaId) return

  playbackLoading.value = true
  try {
    const ticket = await fetchPlaybackTicket(mediaId)
    if (seq !== playbackSequence) return
    playbackUrl.value = ticket.url
  } catch (error) {
    if (seq !== playbackSequence) return
    playbackError.value = error instanceof AuthApiError ? error.message : '无法加载视频'
  } finally {
    if (seq === playbackSequence) playbackLoading.value = false
  }
}

function handlePlaybackError() {
  if (!playbackRetried && activePreviewMediaId.value) {
    playbackRetried = true
    if (videoRef.value && Number.isFinite(videoRef.value.currentTime) && videoRef.value.currentTime > 0) {
      pendingSeek = {
        mediaId: activePreviewMediaId.value,
        seconds: videoRef.value.currentTime,
      }
    }
    void loadPlayback(activePreviewMediaId.value, true)
    return
  }
  playbackUrl.value = ''
  pendingSeek = null
  playbackError.value = '视频加载失败'
}

function onPlaybackStarted() {
  playbackRetried = false
}

function onVideoMetadataLoaded() {
  if (pendingSeek && pendingSeek.mediaId === activePreviewMediaId.value && videoRef.value) {
    videoRef.value.currentTime = pendingSeek.seconds
    void videoRef.value.play()
    pendingSeek = null
  }
}

function seekEvidence(mediaId: string, evidence: AnalysisEvidence) {
  const seconds = Math.max(0, evidence.startMs / 1000)
  rightOpen.value = true
  if (activePreviewMediaId.value === mediaId && videoRef.value && playbackUrl.value) {
    videoRef.value.currentTime = seconds
    void videoRef.value.play()
    return
  }
  pendingSeek = { mediaId, seconds }
  activePreviewMediaId.value = mediaId
}

async function scrollChatToBottom() {
  await nextTick()
  if (chatScrollRef.value) {
    chatScrollRef.value.scrollTop = chatScrollRef.value.scrollHeight
  }
}

function threadStatusDot(thread: AnalysisThread): 'running' | 'done' | 'error' {
  const ids = Object.values(thread.runIdsByMediaId)
  if (ids.length === 0) return 'done'
  const states = ids.map((id) => runDetails.value[id]?.status).filter(Boolean)
  if (states.some((s) => s === 'QUEUED' || s === 'RUNNING')) return 'running'
  if (states.length > 0 && states.every((s) => s === 'FAILED')) return 'error'
  return 'done'
}

function shortModelName(model: string) {
  const parts = model.split('/')
  return parts[parts.length - 1] || model
}

function formatClock(ms: number | null) {
  if (ms === null || ms < 0) return '00:00'
  const total = Math.floor(ms / 1000)
  const hours = Math.floor(total / 3600)
  const minutes = Math.floor((total % 3600) / 60)
  const seconds = total % 60
  if (hours > 0) {
    return `${hours}:${String(minutes).padStart(2, '0')}:${String(seconds).padStart(2, '0')}`
  }
  return `${String(minutes).padStart(2, '0')}:${String(seconds).padStart(2, '0')}`
}

function formatShortTime(value: string) {
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return ''
  const now = new Date()
  const sameDay = d.getFullYear() === now.getFullYear()
    && d.getMonth() === now.getMonth()
    && d.getDate() === now.getDate()
  return new Intl.DateTimeFormat('zh-CN', sameDay
    ? { hour: '2-digit', minute: '2-digit', hour12: false }
    : { month: '2-digit', day: '2-digit' }).format(d)
}

function formatFullTime(value: string) {
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return ''
  return new Intl.DateTimeFormat('zh-CN', {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  }).format(d)
}

function formatBytes(value: number) {
  if (value < 1024 * 1024) return `${(value / 1024).toFixed(1)} KB`
  if (value < 1024 * 1024 * 1024) return `${(value / 1024 / 1024).toFixed(1)} MB`
  return `${(value / 1024 / 1024 / 1024).toFixed(2)} GB`
}
</script>

<template>
  <div class="agent-shell">
    <!-- Loading / Empty Media Gate -->
    <section v-if="mediaError" class="gate-state error" role="alert">
      <h2>加载失败</h2>
      <p>{{ mediaError }}</p>
      <button class="primary" type="button" @click="loadMedia">重试</button>
    </section>

    <section v-else-if="loadingMedia && mediaList.length === 0" class="gate-state">
      <p>正在加载素材库…</p>
    </section>

    <section v-else-if="mediaList.length === 0" class="gate-state">
      <h2>素材库中暂无就绪视频</h2>
      <RouterLink class="primary" :to="{ name: 'media' }">前往素材库上传</RouterLink>
    </section>

    <!-- 3-Pane Codex-Style Agent Workspace -->
    <div v-else class="agent-panes">
      <!-- LEFT PANE: Workspaces & Threads -->
      <aside v-if="leftOpen" class="pane-left">
        <div class="pane-left-head">
          <button class="new-ws-btn" type="button" @click="openCreateWorkspaceModal">
            <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" aria-hidden="true">
              <path d="M12 5v14M5 12h14" />
            </svg>
            新建工作区
          </button>
        </div>

        <div class="ws-scroll">
          <div v-if="workspaces.length === 0" class="ws-empty">
            选择素材库视频创建工作区
          </div>

          <div
            v-for="ws in workspaces"
            :key="ws.id"
            :class="['ws-group', { active: ws.id === activeWorkspaceId }]"
          >
            <div class="ws-row" @click="selectWorkspace(ws)">
              <div class="ws-row-main">
                <svg class="ws-folder-icon" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V7Z" />
                </svg>
                <span class="ws-name" :title="ws.name">{{ ws.name }}</span>
              </div>
              <div class="ws-row-meta">
                <span class="ws-count mono">{{ ws.mediaIds.length }}</span>
                <button
                  class="ws-icon-btn"
                  type="button"
                  title="新建对话"
                  aria-label="新建对话"
                  @click.stop="startNewThread(ws)"
                >
                  <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
                    <path d="M12 5v14M5 12h14" />
                  </svg>
                </button>
                <button
                  class="ws-icon-btn"
                  type="button"
                  title="管理工作区视频"
                  aria-label="管理工作区视频"
                  @click.stop="openEditWorkspaceModal(ws)"
                >
                  <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
                    <path d="M12 20h9M16.5 3.5a2.12 2.12 0 0 1 3 3L7 19l-4 1 1-4Z" />
                  </svg>
                </button>
                <button
                  v-if="workspaces.length > 1"
                  class="ws-icon-btn danger"
                  type="button"
                  title="移除工作区"
                  aria-label="移除工作区"
                  @click.stop="deleteWorkspace(ws.id)"
                >
                  <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
                    <path d="M18 6 6 18M6 6l12 12" />
                  </svg>
                </button>
              </div>
            </div>

            <div v-if="ws.id === activeWorkspaceId" class="thread-list">
              <button
                type="button"
                class="thread-item new-thread-row"
                :class="{ active: !activeThreadId }"
                @click="startNewThread(ws)"
              >
                <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" aria-hidden="true">
                  <path d="M12 5v14M5 12h14" />
                </svg>
                <span>新对话</span>
              </button>

              <p v-if="loadingRuns && ws.threads.length === 0" class="thread-loading">同步历史中…</p>

              <button
                v-for="th in ws.threads"
                :key="th.id"
                type="button"
                class="thread-item"
                :class="{ active: th.id === activeThreadId }"
                @click="selectThread(ws, th)"
              >
                <span :class="['thread-dot', threadStatusDot(th)]" aria-hidden="true"></span>
                <span class="thread-title" :title="th.title">{{ th.title }}</span>
                <span class="thread-time mono" :title="formatFullTime(th.createdAt)">{{ formatShortTime(th.createdAt) }}</span>
              </button>
            </div>
          </div>
        </div>
      </aside>

      <!-- CENTER PANE: Agent Conversation -->
      <section class="pane-center">
        <!-- Workspace Context Bar -->
        <header class="center-bar">
          <div class="center-bar-left">
            <button
              class="bar-icon-btn"
              type="button"
              :title="leftOpen ? '收起工作区栏' : '展开工作区栏'"
              aria-label="切换工作区栏"
              @click="leftOpen = !leftOpen"
            >
              <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true">
                <rect x="3" y="4" width="18" height="16" rx="2" />
                <path d="M9 4v16" />
              </svg>
            </button>

            <div v-if="activeWorkspace" class="mounted-strip">
              <button
                v-for="m in workspaceMedia"
                :key="m.mediaId"
                type="button"
                :class="['media-chip', { active: m.mediaId === activePreviewMediaId }]"
                @click="activePreviewMediaId = m.mediaId; rightOpen = true"
              >
                <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
                  <polygon points="5 3 19 12 5 21 5 3" />
                </svg>
                <span>{{ m.displayName }}</span>
                <span class="mono chip-dur">{{ formatClock(m.durationMs) }}</span>
              </button>
              <button
                type="button"
                class="media-chip add-chip"
                title="调整工作区视频"
                @click="openEditWorkspaceModal()"
              >
                + 素材
              </button>
            </div>
          </div>

          <div class="center-bar-right">
            <button
              v-if="activeThread"
              class="bar-text-btn"
              type="button"
              @click="startNewThread()"
            >
              + 新对话
            </button>
            <button
              class="bar-icon-btn"
              :class="{ active: rightOpen }"
              type="button"
              :title="rightOpen ? '收起视频预览' : '展开视频预览'"
              aria-label="切换视频预览"
              @click="rightOpen = !rightOpen"
            >
              <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true">
                <rect x="2.5" y="4.5" width="19" height="15" rx="2.5" />
                <path d="M10 9.5L15 12l-5 2.5V9.5Z" fill="currentColor" stroke="none" />
              </svg>
            </button>
          </div>
        </header>

        <!-- Scrollable Conversation Feed -->
        <div ref="chatScrollRef" class="chat-feed">
          <div class="chat-column">
            <p v-if="errorMessage" class="auth-message auth-field-error" role="alert">{{ errorMessage }}</p>

            <!-- Draft Empty Thread (Codex-style Start Screen) -->
            <div v-if="!activeThread" class="chat-welcome">
              <div class="welcome-mark" aria-hidden="true">
                <svg width="20" height="20" viewBox="0 0 20 20" fill="none">
                  <rect x="2.2" y="3.5" width="15.6" height="13" rx="2.4" stroke="currentColor" stroke-width="1.6" />
                  <path d="M8.5 7.2L13.2 10L8.5 12.8V7.2Z" fill="var(--amber)" />
                </svg>
              </div>
              <h2>{{ activeWorkspace?.name || '视频分析工作区' }}</h2>
              <div class="welcome-chips">
                <span class="mono">{{ workspaceMedia.length }} 个视频已挂载</span>
              </div>

              <div class="prompt-grid">
                <button
                  v-for="prompt in QUICK_PROMPTS"
                  :key="prompt"
                  type="button"
                  class="prompt-card"
                  :disabled="submitting"
                  @click="handleComposerSubmit(prompt)"
                >
                  <span>{{ prompt }}</span>
                  <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
                    <path d="M5 12h14M13 5l7 7-7 7" />
                  </svg>
                </button>
              </div>
            </div>

            <!-- Active Thread Conversation -->
            <template v-else>
              <!-- Turn 1: User Goal -->
              <div class="turn-user">
                <div class="user-bubble">{{ activeThread.goal }}</div>
              </div>

              <!-- Turn 1: Agent Analysis Response -->
              <div class="turn-agent">
                <div class="agent-head">
                  <span class="agent-badge mono">{{ shortModelName(activeThread.model) }}</span>
                  <span :class="['status-pill', threadStatus]">
                    <i class="dot" aria-hidden="true"></i>
                    {{
                      threadStatus === 'running'
                        ? '分析中'
                        : threadStatus === 'succeeded'
                          ? '已完成'
                          : threadStatus === 'partial'
                            ? '部分完成'
                            : '失败'
                    }}
                  </span>
                </div>

                <!-- Multi-video status bar -->
                <div v-if="threadMediaEntries.length > 1" class="multi-status-strip">
                  <button
                    v-for="entry in threadMediaEntries"
                    :key="entry.mediaId"
                    type="button"
                    class="multi-chip"
                    :class="entry.run?.status.toLowerCase() ?? 'queued'"
                    @click="activePreviewMediaId = entry.mediaId; rightOpen = true"
                  >
                    <i class="dot" aria-hidden="true"></i>
                    <span>{{ entry.media?.displayName || entry.mediaId }}</span>
                  </button>
                </div>

                <!-- Per-video Report Cards -->
                <div class="report-stack">
                  <article
                    v-for="entry in threadMediaEntries"
                    :key="entry.mediaId"
                    class="report-card"
                  >
                    <header v-if="threadMediaEntries.length > 1" class="report-video-head">
                      <button
                        type="button"
                        class="report-video-link"
                        @click="activePreviewMediaId = entry.mediaId; rightOpen = true"
                      >
                        <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
                          <polygon points="5 3 19 12 5 21 5 3" />
                        </svg>
                        <span>{{ entry.media?.displayName || entry.mediaId }}</span>
                      </button>
                      <span class="mono report-video-state">
                        {{
                          !entry.run || entry.run.status === 'QUEUED' || entry.run.status === 'RUNNING'
                            ? (entry.run?.stage || '分析中…')
                            : entry.run.status === 'SUCCEEDED'
                              ? '已完成'
                              : '失败'
                        }}
                      </span>
                    </header>

                    <!-- Running state -->
                    <div
                      v-if="!entry.run || entry.run.status === 'QUEUED' || entry.run.status === 'RUNNING'"
                      class="report-running"
                    >
                      <span class="spinner" aria-hidden="true"></span>
                      <span>{{ entry.run?.stage || '正在提取音视频并生成分析报告…' }}</span>
                    </div>

                    <!-- Failed state -->
                    <div v-else-if="entry.run.status === 'FAILED'" class="report-failed" role="alert">
                      <p>{{ entry.run.failureMessage || '分析任务失败' }}</p>
                      <button class="btn-ghost retry-btn" type="button" :disabled="submitting" @click="retryVideoRun(entry.mediaId)">
                        重试
                      </button>
                    </div>

                    <!-- Succeeded Report -->
                    <template v-else-if="entry.run.report">
                      <p class="report-summary">{{ entry.run.report.summary }}</p>

                      <section v-if="entry.run.report.keyPoints.length > 0" class="report-section">
                        <h3>要点</h3>
                        <ul class="report-bullets">
                          <li v-for="point in entry.run.report.keyPoints" :key="point">{{ point }}</li>
                        </ul>
                      </section>

                      <section v-if="entry.run.report.evidence.length > 0" class="report-section">
                        <h3>证据</h3>
                        <div class="evidence-list">
                          <button
                            v-for="(ev, idx) in entry.run.report.evidence"
                            :key="idx"
                            type="button"
                            class="evidence-item"
                            @click="seekEvidence(entry.mediaId, ev)"
                          >
                            <span class="evidence-time mono">{{ formatClock(ev.startMs) }}</span>
                            <span class="evidence-quote">{{ ev.quote }}</span>
                          </button>
                        </div>
                      </section>

                      <section v-if="entry.run.report.gaps.length > 0" class="report-gaps">
                        <h3>缺失</h3>
                        <ul>
                          <li v-for="gap in entry.run.report.gaps" :key="gap">{{ gap }}</li>
                        </ul>
                      </section>
                    </template>
                  </article>
                </div>
              </div>

              <!-- Single-video Real Follow-up Messages -->
              <template v-if="singleEntry && singleEntry.run && singleEntry.run.messages.length > 0">
                <template v-for="(msg, idx) in singleEntry.run.messages" :key="idx">
                  <div v-if="msg.role === 'USER'" class="turn-user">
                    <div class="user-bubble">{{ msg.content }}</div>
                  </div>
                  <div v-else class="turn-agent">
                    <div class="answer-card">
                      <p class="answer-text">{{ msg.content }}</p>
                      <div v-if="msg.evidence && msg.evidence.length > 0" class="evidence-list">
                        <button
                          v-for="(ev, eIdx) in msg.evidence"
                          :key="eIdx"
                          type="button"
                          class="evidence-item"
                          @click="seekEvidence(singleEntry.mediaId, ev)"
                        >
                          <span class="evidence-time mono">{{ formatClock(ev.startMs) }}</span>
                          <span class="evidence-quote">{{ ev.quote }}</span>
                        </button>
                      </div>
                    </div>
                  </div>
                </template>
              </template>

              <!-- Multi-video Follow-up Turns -->
              <template v-if="activeThread.multiTurns && activeThread.multiTurns.length > 0">
                <template v-for="turn in activeThread.multiTurns" :key="turn.id">
                  <div class="turn-user">
                    <div class="user-bubble">
                      <span v-if="turn.targetMediaId !== 'ALL'" class="scope-tag">
                        @{{ mediaMap.get(turn.targetMediaId)?.displayName || turn.targetMediaId }}
                      </span>
                      {{ turn.question }}
                    </div>
                  </div>

                  <div class="turn-agent">
                    <div class="report-stack">
                      <div
                        v-for="ans in turn.answers"
                        :key="ans.mediaId"
                        class="answer-card"
                      >
                        <div class="answer-video-label">
                          <button
                            type="button"
                            class="report-video-link"
                            @click="activePreviewMediaId = ans.mediaId; rightOpen = true"
                          >
                            {{ mediaMap.get(ans.mediaId)?.displayName || ans.mediaId }}
                          </button>
                        </div>
                        <p v-if="ans.error" class="auth-field-error">{{ ans.error }}</p>
                        <template v-else>
                          <p class="answer-text">{{ ans.content }}</p>
                          <div v-if="ans.evidence.length > 0" class="evidence-list">
                            <button
                              v-for="(ev, eIdx) in ans.evidence"
                              :key="eIdx"
                              type="button"
                              class="evidence-item"
                              @click="seekEvidence(ans.mediaId, ev)"
                            >
                              <span class="evidence-time mono">{{ formatClock(ev.startMs) }}</span>
                              <span class="evidence-quote">{{ ev.quote }}</span>
                            </button>
                          </div>
                        </template>
                      </div>
                    </div>
                  </div>
                </template>
              </template>

              <!-- Asking pending indicator -->
              <div v-if="asking" class="turn-agent">
                <div class="report-running">
                  <span class="spinner" aria-hidden="true"></span>
                  <span>正在思考回答…</span>
                </div>
              </div>
            </template>
          </div>
        </div>

        <!-- Bottom Codex-style Composer Dock -->
        <div class="composer-dock">
          <div class="composer-box">
            <textarea
              v-model="composerText"
              class="composer-input"
              rows="2"
              :maxlength="activeThread ? 1000 : 500"
              :disabled="submitting || asking || (Boolean(activeThread) && !canFollowUp)"
              :placeholder="
                !activeThread
                  ? `向「${activeWorkspace?.name || '工作区'}」发起视频分析…`
                  : threadStatus === 'running'
                    ? '分析进行中，完成后可继续追问…'
                    : '继续追问工作区内的视频内容…'
              "
              @keydown="onComposerKeydown"
            ></textarea>

            <div class="composer-bar">
              <div class="composer-left">
                <StudioSelect
                  v-model="selectedModel"
                  :options="modelOptions"
                  aria-label="选择分析模型"
                  placement="up"
                  size="sm"
                  :disabled="submitting || asking"
                />

                <StudioSelect
                  v-if="activeThread && isMultiVideoWorkspace && succeededEntries.length > 1"
                  v-model="askScope"
                  :options="scopeOptions"
                  aria-label="选择追问范围"
                  placement="up"
                  size="sm"
                  :disabled="asking"
                />
              </div>

              <button
                class="primary send-btn"
                type="button"
                :disabled="
                  !composerText.trim()
                  || submitting
                  || asking
                  || (Boolean(activeThread) && !canFollowUp)
                "
                @click="handleComposerSubmit()"
              >
                {{
                  submitting
                    ? '提交中…'
                    : asking
                      ? '回答中…'
                      : activeThread
                        ? '发送'
                        : '开始分析'
                }}
              </button>
            </div>
          </div>
        </div>
      </section>

      <!-- RIGHT PANE: Linked Video Monitor & Workspace Media List -->
      <aside v-if="rightOpen" class="pane-right">
        <header class="right-head">
          <span class="right-title" :title="activePreviewMedia?.displayName">
            {{ activePreviewMedia?.displayName || '视频预览' }}
          </span>
          <span v-if="activePreviewMedia" class="mono right-dur">
            {{ formatClock(activePreviewMedia.durationMs) }}
          </span>
        </header>

        <div class="right-body">
          <div class="player-wrap">
            <video
              v-if="playbackUrl"
              ref="videoRef"
              class="preview-video"
              :src="playbackUrl"
              controls
              playsinline
              @playing="onPlaybackStarted"
              @loadedmetadata="onVideoMetadataLoaded"
              @error="handlePlaybackError"
            ></video>
            <div v-else class="preview-empty">
              {{ playbackLoading ? '视频加载中…' : playbackError || '选择工作区视频预览' }}
            </div>
          </div>

          <div class="right-media-section">
            <div class="right-section-head">
              <span>工作区视频 ({{ workspaceMedia.length }})</span>
              <button class="text-link-btn" type="button" @click="openEditWorkspaceModal()">管理</button>
            </div>

            <ul class="right-media-list">
              <li v-for="m in workspaceMedia" :key="m.mediaId">
                <button
                  type="button"
                  :class="['right-media-item', { active: m.mediaId === activePreviewMediaId }]"
                  @click="activePreviewMediaId = m.mediaId"
                >
                  <span class="right-media-name" :title="m.displayName">{{ m.displayName }}</span>
                  <span class="mono right-media-meta">{{ formatClock(m.durationMs) }}</span>
                </button>
              </li>
            </ul>
          </div>
        </div>
      </aside>
    </div>

    <!-- Workspace Create / Edit Modal (Multi-select from Media Library) -->
    <Teleport to="body">
      <Transition name="ws-modal">
        <div v-if="modalOpen" class="ws-modal-backdrop" @click.self="modalOpen = false">
          <section class="ws-modal" role="dialog" aria-modal="true" aria-labelledby="ws-modal-title">
            <header class="ws-modal-head">
              <h2 id="ws-modal-title">{{ modalMode === 'create' ? '新建分析工作区' : '管理工作区视频' }}</h2>
              <button class="btn-ghost modal-close" type="button" aria-label="关闭" @click="modalOpen = false">
                <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
                  <path d="M18 6 6 18M6 6l12 12" />
                </svg>
              </button>
            </header>

            <div class="ws-modal-field">
              <label for="ws-name-input">工作区名称（留空自动生成）</label>
              <input
                id="ws-name-input"
                v-model="modalName"
                type="text"
                maxlength="60"
                placeholder="例如：福尔摩斯第一季 / 机器学习课程"
              >
            </div>

            <div class="ws-modal-picker">
              <div class="picker-top">
                <input
                  v-model="modalSearch"
                  type="search"
                  class="picker-search"
                  placeholder="搜索素材库视频…"
                  aria-label="搜索素材库视频"
                >
                <span class="mono picker-count">已选 {{ modalPickedIds.length }} 项</span>
              </div>

              <ul class="picker-list">
                <li v-for="m in filteredModalMedia" :key="m.mediaId">
                  <button
                    type="button"
                    :class="['picker-row', { selected: modalPickedIds.includes(m.mediaId) }]"
                    @click="togglePickedMedia(m.mediaId)"
                  >
                    <span class="picker-check" aria-hidden="true">
                      <svg v-if="modalPickedIds.includes(m.mediaId)" width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="3">
                        <polyline points="20 6 9 17 4 12" />
                      </svg>
                    </span>
                    <span class="picker-row-name">{{ m.displayName }}</span>
                    <span class="mono picker-row-meta">{{ formatClock(m.durationMs) }} · {{ formatBytes(m.sizeBytes) }}</span>
                  </button>
                </li>
                <li v-if="filteredModalMedia.length === 0" class="picker-empty">没有匹配的素材</li>
              </ul>
            </div>

            <footer class="ws-modal-foot">
              <button class="btn-ghost" type="button" @click="modalOpen = false">取消</button>
              <button
                class="primary"
                type="button"
                :disabled="modalPickedIds.length === 0"
                @click="confirmWorkspaceModal"
              >{{ modalMode === 'create' ? '创建工作区' : '保存变更' }}</button>
            </footer>
          </section>
        </div>
      </Transition>
    </Teleport>
  </div>
</template>

<style scoped>
.agent-shell {
  display: flex;
  flex: 1;
  min-height: 0;
  width: 100%;
  background: var(--bg);
}

.gate-state {
  display: grid;
  flex: 1;
  place-content: center;
  justify-items: center;
  gap: 12px;
  padding: 40px 20px;
  text-align: center;
}

.gate-state h2 {
  margin: 0;
  font-size: var(--fs-card-title);
}

.gate-state p {
  margin: 0;
  color: var(--text-secondary);
  font-size: var(--fs-ui);
}

.gate-state.error p {
  color: var(--error);
}

/* ======================== 3-Pane Full-Bleed Layout ======================== */
.agent-panes {
  display: flex;
  flex: 1;
  min-width: 0;
  min-height: 0;
  width: 100%;
}

/* Left Workspace & Thread Sidebar */
.pane-left {
  display: flex;
  width: 268px;
  flex: 0 0 268px;
  flex-direction: column;
  min-height: 0;
  border-right: 1px solid var(--line);
  background: var(--rail);
}

.pane-left-head {
  padding: 12px;
  border-bottom: 1px solid var(--line);
}

.new-ws-btn {
  display: flex;
  width: 100%;
  height: 34px;
  align-items: center;
  justify-content: center;
  gap: 7px;
  border: 1px solid var(--line-strong);
  border-radius: 9px;
  background: var(--panel);
  color: var(--text);
  font-size: var(--fs-meta);
  font-weight: 580;
  cursor: pointer;
  transition: background-color 140ms ease, border-color 140ms ease;
}

.new-ws-btn:hover {
  border-color: var(--amber-line);
  background: var(--hover);
}

.ws-scroll {
  flex: 1;
  overflow-y: auto;
  padding: 10px 8px 16px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.ws-empty {
  padding: 28px 12px;
  color: var(--muted);
  font-size: var(--fs-meta);
  text-align: center;
}

.ws-group {
  border-radius: 10px;
  padding: 2px;
}

.ws-group.active {
  background: var(--panel);
  box-shadow: inset 0 0 0 1px var(--line);
}

.ws-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 7px 8px;
  border-radius: 8px;
  cursor: pointer;
  transition: background-color 140ms ease;
}

.ws-row:hover {
  background: var(--hover);
}

.ws-row-main {
  display: flex;
  min-width: 0;
  align-items: center;
  gap: 7px;
}

.ws-folder-icon {
  flex: 0 0 auto;
  color: var(--amber);
}

.ws-name {
  overflow: hidden;
  font-size: var(--fs-ui);
  font-weight: 580;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ws-row-meta {
  display: flex;
  flex: 0 0 auto;
  align-items: center;
  gap: 2px;
}

.ws-count {
  padding: 1px 5px;
  border-radius: 5px;
  background: var(--inset);
  color: var(--muted);
  font-size: var(--fs-micro);
}

.ws-icon-btn {
  display: grid;
  width: 22px;
  height: 22px;
  place-items: center;
  padding: 0;
  border: 0;
  border-radius: 5px;
  background: transparent;
  color: var(--muted);
  cursor: pointer;
  opacity: 0;
  transition: opacity 130ms ease, background-color 130ms ease, color 130ms ease;
}

.ws-row:hover .ws-icon-btn,
.ws-group.active .ws-icon-btn {
  opacity: 1;
}

.ws-icon-btn:hover {
  background: var(--hover);
  color: var(--text);
}

.ws-icon-btn.danger:hover {
  background: var(--error-soft);
  color: var(--error);
}

.thread-list {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 2px;
  padding: 4px 6px 6px 14px;
}

.thread-loading {
  margin: 6px 8px;
  color: var(--muted);
  font-size: var(--fs-micro);
}

.thread-item {
  display: flex;
  width: 100%;
  min-width: 0;
  align-items: center;
  gap: 7px;
  padding: 6.5px 8px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--text-secondary);
  font-size: var(--fs-meta);
  text-align: left;
  cursor: pointer;
  transition: background-color 130ms ease, color 130ms ease;
}

.thread-item:hover {
  background: var(--hover);
  color: var(--text);
}

.thread-item.active {
  background: var(--elevated);
  color: var(--text);
  font-weight: 560;
  box-shadow: inset 0 0 0 1px var(--line);
}

.new-thread-row {
  color: var(--amber);
}

.thread-dot {
  width: 6px;
  height: 6px;
  flex: 0 0 6px;
  border-radius: 50%;
  background: var(--ok);
}

.thread-dot.running {
  background: var(--amber);
  animation: studioPulse 1.4s ease-in-out infinite;
}

.thread-dot.error {
  background: var(--error);
}

.thread-title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.thread-time {
  flex: 0 0 auto;
  color: var(--muted);
  font-size: var(--fs-micro);
  white-space: nowrap;
}

/* ======================== Center Conversation Pane ======================== */
.pane-center {
  display: flex;
  flex: 1;
  min-width: 0;
  min-height: 0;
  flex-direction: column;
  background: var(--bg);
}

.center-bar {
  display: flex;
  min-height: 48px;
  flex-shrink: 0;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 6px 14px;
  border-bottom: 1px solid var(--line);
  background: var(--bg);
}

.center-bar-left,
.center-bar-right {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.center-bar-left {
  flex: 1;
}

.bar-icon-btn {
  display: grid;
  width: 30px;
  height: 30px;
  flex: 0 0 30px;
  place-items: center;
  padding: 0;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: transparent;
  color: var(--text-secondary);
  cursor: pointer;
  transition: all 140ms ease;
}

.bar-icon-btn:hover,
.bar-icon-btn.active {
  border-color: var(--line-strong);
  background: var(--hover);
  color: var(--text);
}

.bar-text-btn {
  height: 30px;
  padding: 0 10px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: transparent;
  color: var(--text-secondary);
  font-size: var(--fs-meta);
  font-weight: 550;
  white-space: nowrap;
  cursor: pointer;
  transition: all 140ms ease;
}

.bar-text-btn:hover {
  border-color: var(--line-strong);
  background: var(--hover);
  color: var(--text);
}

.mounted-strip {
  display: flex;
  min-width: 0;
  align-items: center;
  gap: 6px;
  overflow-x: auto;
  scrollbar-width: none;
}

.mounted-strip::-webkit-scrollbar {
  display: none;
}

.media-chip {
  display: inline-flex;
  height: 28px;
  max-width: 220px;
  flex: 0 0 auto;
  align-items: center;
  gap: 6px;
  padding: 0 9px;
  border: 1px solid var(--line);
  border-radius: 7px;
  background: var(--panel);
  color: var(--text-secondary);
  font-size: var(--fs-meta);
  cursor: pointer;
  transition: all 140ms ease;
}

.media-chip span {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.media-chip .chip-dur {
  flex: 0 0 auto;
  color: var(--muted);
  font-size: var(--fs-micro);
}

.media-chip:hover {
  border-color: var(--line-strong);
  color: var(--text);
}

.media-chip.active {
  border-color: var(--amber-line);
  background: var(--amber-soft);
  color: var(--text);
}

.media-chip.add-chip {
  border-style: dashed;
  background: transparent;
  color: var(--muted);
}

.media-chip.add-chip:hover {
  color: var(--amber);
  border-color: var(--amber-line);
}

/* Conversation Scroll Feed */
.chat-feed {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 24px 24px 16px;
}

.chat-column {
  display: flex;
  flex-direction: column;
  gap: 18px;
  width: min(900px, 100%);
  margin: 0 auto;
}

.chat-welcome {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding: clamp(32px, 8vh, 84px) 0 24px;
  text-align: center;
}

.welcome-mark {
  display: grid;
  width: 44px;
  height: 44px;
  place-items: center;
  margin-bottom: 14px;
  border: 1px solid var(--line-strong);
  border-radius: 12px;
  background: var(--panel);
  color: var(--text);
}

.chat-welcome h2 {
  margin: 0;
  font-size: var(--fs-title);
  font-weight: 630;
  letter-spacing: -0.025em;
}

.welcome-chips {
  margin-top: 8px;
  color: var(--muted);
  font-size: var(--fs-meta);
}

.prompt-grid {
  display: grid;
  width: 100%;
  max-width: 680px;
  grid-template-columns: repeat(auto-fit, minmax(200px, 1fr));
  gap: 10px;
  margin-top: 26px;
}

.prompt-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 13px 14px;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: var(--panel);
  color: var(--text-secondary);
  font-size: var(--fs-ui);
  line-height: 1.45;
  text-align: left;
  cursor: pointer;
  transition: border-color 150ms ease, background-color 150ms ease, color 150ms ease, transform 150ms ease;
}

.prompt-card:hover:not(:disabled) {
  border-color: var(--amber-line);
  background: var(--elevated);
  color: var(--text);
  transform: translateY(-1px);
}

.prompt-card svg {
  flex: 0 0 auto;
  color: var(--muted);
}

/* Conversation Turns */
.turn-user {
  display: flex;
  justify-content: flex-end;
}

.user-bubble {
  max-width: 78%;
  padding: 10px 14px;
  border: 1px solid var(--amber-line);
  border-radius: 13px 13px 4px 13px;
  background: var(--amber-soft);
  color: var(--text);
  font-size: var(--fs-ui);
  line-height: 1.6;
  white-space: pre-wrap;
}

.scope-tag {
  display: inline-block;
  margin-right: 6px;
  padding: 1px 6px;
  border-radius: 5px;
  background: var(--panel);
  color: var(--amber);
  font-size: var(--fs-micro);
  font-weight: 580;
}

.turn-agent {
  display: grid;
  gap: 10px;
}

.agent-head {
  display: flex;
  align-items: center;
  gap: 8px;
}

.agent-badge {
  padding: 2px 8px;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: var(--panel);
  color: var(--text-secondary);
  font-size: var(--fs-micro);
}

.status-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--amber-soft);
  color: var(--amber);
  font-size: var(--fs-micro);
  font-weight: 580;
}

.status-pill .dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: currentColor;
}

.status-pill.running .dot {
  animation: studioPulse 1.3s ease-in-out infinite;
}

.status-pill.succeeded {
  background: var(--ok-soft);
  color: var(--ok);
}

.status-pill.failed {
  background: var(--error-soft);
  color: var(--error);
}

.multi-status-strip {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.multi-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px 9px;
  border: 1px solid var(--line);
  border-radius: 7px;
  background: var(--panel);
  color: var(--text-secondary);
  font-size: var(--fs-meta);
  cursor: pointer;
}

.multi-chip .dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--amber);
}

.multi-chip.succeeded .dot {
  background: var(--ok);
}

.multi-chip.failed .dot {
  background: var(--error);
}

.report-stack {
  display: grid;
  gap: 12px;
}

.report-card,
.answer-card {
  display: grid;
  gap: 14px;
  padding: 16px 18px;
  border: 1px solid var(--line);
  border-radius: 13px;
  background: var(--panel);
  box-shadow: var(--shadow-card);
}

.report-video-head,
.answer-video-label {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding-bottom: 10px;
  border-bottom: 1px solid var(--line);
}

.report-video-link {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--amber);
  font-size: var(--fs-ui);
  font-weight: 600;
  cursor: pointer;
}

.report-video-link:hover {
  text-decoration: underline;
}

.report-video-state {
  color: var(--muted);
  font-size: var(--fs-micro);
}

.report-running {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 6px 2px;
  color: var(--text-secondary);
  font-size: var(--fs-ui);
}

.spinner {
  width: 14px;
  height: 14px;
  border: 2px solid var(--line-strong);
  border-top-color: var(--amber);
  border-radius: 50%;
  animation: spin 0.8s linear infinite;
}

@keyframes spin {
  to {
    transform: rotate(360deg);
  }
}

.report-failed {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 12px;
  border: 1px solid var(--error-line);
  border-radius: 9px;
  background: var(--error-soft);
  color: var(--error);
  font-size: var(--fs-ui);
}

.report-failed p {
  margin: 0;
}

.retry-btn {
  min-height: 30px;
  padding: 0 11px;
  font-size: var(--fs-meta);
}

.report-summary,
.answer-text {
  margin: 0;
  color: var(--text);
  font-size: var(--fs-body);
  line-height: 1.72;
  white-space: pre-wrap;
}

.report-section {
  display: grid;
  gap: 8px;
}

.report-section h3,
.report-gaps h3 {
  margin: 0;
  color: var(--text-secondary);
  font-size: var(--fs-meta);
  font-weight: 620;
}

.report-bullets,
.report-gaps ul {
  margin: 0;
  padding-left: 18px;
  color: var(--text-secondary);
  font-size: var(--fs-ui);
  line-height: 1.7;
}

.evidence-list {
  display: grid;
  gap: 6px;
}

.evidence-item {
  display: flex;
  width: 100%;
  align-items: flex-start;
  gap: 10px;
  padding: 9px 11px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: var(--inset);
  color: var(--text-secondary);
  font-size: var(--fs-meta);
  line-height: 1.6;
  text-align: left;
  cursor: pointer;
  transition: border-color 140ms ease, background-color 140ms ease, color 140ms ease;
}

.evidence-item:hover {
  border-color: var(--amber-line);
  background: var(--hover);
  color: var(--text);
}

.evidence-time {
  flex: 0 0 auto;
  padding: 1px 6px;
  border-radius: 5px;
  background: var(--amber-soft);
  color: var(--amber);
  font-size: var(--fs-micro);
  font-weight: 600;
}

.evidence-quote {
  min-width: 0;
  overflow-wrap: anywhere;
}

.report-gaps {
  display: grid;
  gap: 6px;
  padding: 12px 14px;
  border: 1px solid var(--line);
  border-radius: 10px;
  background: var(--inset);
}

/* Bottom Docked Composer */
.composer-dock {
  flex-shrink: 0;
  padding: 12px 24px 18px;
  background: var(--bg);
}

.composer-box {
  width: min(900px, 100%);
  margin: 0 auto;
  padding: 10px 12px;
  border: 1px solid var(--line-strong);
  border-radius: 14px;
  background: var(--panel);
  box-shadow: var(--shadow-card);
  transition: border-color 150ms ease, box-shadow 150ms ease;
}

.composer-box:focus-within {
  border-color: var(--amber);
  box-shadow: 0 0 0 3px var(--amber-soft);
}

.composer-input {
  display: block;
  width: 100%;
  min-height: 44px;
  max-height: 160px;
  padding: 2px 2px 8px;
  border: 0;
  background: transparent;
  color: var(--text);
  font-size: var(--fs-body);
  line-height: 1.55;
  resize: none;
  outline: none;
}

.composer-input::placeholder {
  color: var(--muted);
}

.composer-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--line);
}

.composer-left {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.send-btn {
  min-height: 32px;
  padding: 0 15px;
  font-size: var(--fs-meta);
}

/* ======================== Right Video Monitor Pane ======================== */
.pane-right {
  display: flex;
  width: clamp(320px, 27vw, 440px);
  flex: 0 0 clamp(320px, 27vw, 440px);
  flex-direction: column;
  min-height: 0;
  border-left: 1px solid var(--line);
  background: var(--rail);
}

.right-head {
  display: flex;
  height: 48px;
  flex-shrink: 0;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 0 14px;
  border-bottom: 1px solid var(--line);
}

.right-title {
  overflow: hidden;
  font-size: var(--fs-ui);
  font-weight: 600;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.right-dur {
  flex: 0 0 auto;
  color: var(--muted);
  font-size: var(--fs-micro);
}

.right-body {
  display: flex;
  flex: 1;
  min-height: 0;
  flex-direction: column;
  gap: 14px;
  overflow-y: auto;
  padding: 14px;
}

.player-wrap {
  overflow: hidden;
  border: 1px solid var(--line);
  border-radius: 11px;
  background: #000;
}

.preview-video {
  display: block;
  width: 100%;
  aspect-ratio: 16 / 9;
  background: #000;
}

.preview-empty {
  display: grid;
  aspect-ratio: 16 / 9;
  place-items: center;
  color: var(--muted);
  font-size: var(--fs-meta);
}

.right-media-section {
  display: grid;
  gap: 8px;
}

.right-section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  color: var(--text-secondary);
  font-size: var(--fs-meta);
  font-weight: 600;
}

.text-link-btn {
  padding: 2px 6px;
  border: 0;
  border-radius: 5px;
  background: transparent;
  color: var(--amber);
  font-size: var(--fs-meta);
  cursor: pointer;
}

.text-link-btn:hover {
  background: var(--amber-soft);
}

.right-media-list {
  display: grid;
  gap: 4px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.right-media-item {
  display: flex;
  width: 100%;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 10px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: var(--panel);
  color: var(--text-secondary);
  font-size: var(--fs-meta);
  text-align: left;
  cursor: pointer;
  transition: all 140ms ease;
}

.right-media-item:hover {
  border-color: var(--line-strong);
  color: var(--text);
}

.right-media-item.active {
  border-color: var(--amber-line);
  background: var(--amber-soft);
  color: var(--text);
  font-weight: 560;
}

.right-media-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.right-media-meta {
  flex: 0 0 auto;
  color: var(--muted);
  font-size: var(--fs-micro);
}

/* ======================== Workspace Create/Edit Modal ======================== */
.ws-modal-backdrop {
  position: fixed;
  z-index: 95;
  inset: 0;
  display: grid;
  place-items: center;
  padding: 16px;
  background: var(--backdrop);
  backdrop-filter: blur(4px);
}

.ws-modal {
  display: grid;
  gap: 14px;
  width: min(100%, 520px);
  max-height: min(84dvh, 640px);
  padding: 20px;
  border: 1px solid var(--line-strong);
  border-radius: 16px;
  background: var(--elevated);
  box-shadow: var(--shadow-popover);
}

.ws-modal-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.ws-modal-head h2 {
  margin: 0;
  font-size: var(--fs-card-title);
  font-weight: 620;
}

.modal-close {
  width: 32px;
  min-height: 32px;
  padding: 0;
}

.ws-modal-field {
  display: grid;
  gap: 6px;
}

.ws-modal-field label {
  color: var(--text-secondary);
  font-size: var(--fs-meta);
  font-weight: 550;
}

.ws-modal-field input,
.picker-search {
  height: 36px;
  padding: 0 11px;
  border: 1px solid var(--line-strong);
  border-radius: 9px;
  background: var(--inset);
  color: var(--text);
  font-size: var(--fs-ui);
}

.ws-modal-field input:focus,
.picker-search:focus {
  border-color: var(--amber);
  outline: none;
}

.ws-modal-picker {
  display: grid;
  gap: 8px;
  min-height: 0;
}

.picker-top {
  display: flex;
  align-items: center;
  gap: 10px;
}

.picker-search {
  flex: 1;
  min-width: 0;
}

.picker-count {
  flex: 0 0 auto;
  color: var(--amber);
  font-size: var(--fs-meta);
  font-weight: 600;
}

.picker-list {
  display: grid;
  gap: 5px;
  max-height: 280px;
  overflow-y: auto;
  margin: 0;
  padding: 4px;
  list-style: none;
  border: 1px solid var(--line);
  border-radius: 10px;
  background: var(--inset);
}

.picker-row {
  display: flex;
  width: 100%;
  align-items: center;
  gap: 10px;
  padding: 9px 10px;
  border: 1px solid transparent;
  border-radius: 8px;
  background: var(--panel);
  color: var(--text);
  font-size: var(--fs-ui);
  text-align: left;
  cursor: pointer;
  transition: all 130ms ease;
}

.picker-row:hover {
  border-color: var(--line-strong);
}

.picker-row.selected {
  border-color: var(--amber-line);
  background: var(--amber-soft);
}

.picker-check {
  display: grid;
  width: 18px;
  height: 18px;
  flex: 0 0 18px;
  place-items: center;
  border: 1px solid var(--line-strong);
  border-radius: 5px;
  background: var(--inset);
  color: #140e04;
}

.picker-row.selected .picker-check {
  border-color: var(--amber);
  background: var(--amber);
}

.picker-row-name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.picker-row-meta {
  flex: 0 0 auto;
  color: var(--muted);
  font-size: var(--fs-micro);
}

.picker-empty {
  padding: 20px;
  color: var(--muted);
  font-size: var(--fs-meta);
  text-align: center;
}

.ws-modal-foot {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.ws-modal-enter-active,
.ws-modal-leave-active {
  transition: opacity 180ms ease;
}

.ws-modal-enter-active .ws-modal,
.ws-modal-leave-active .ws-modal {
  transition: transform 220ms var(--ease-spring), opacity 180ms ease;
}

.ws-modal-enter-from,
.ws-modal-leave-to {
  opacity: 0;
}

.ws-modal-enter-from .ws-modal,
.ws-modal-leave-to .ws-modal {
  opacity: 0;
  transform: translateY(8px) scale(0.98);
}

@media (max-width: 1180px) {
  .pane-right {
    width: 300px;
    flex-basis: 300px;
  }
}

@media (max-width: 960px) {
  .agent-panes {
    position: relative;
  }

  .pane-left {
    position: absolute;
    z-index: 25;
    inset: 0 auto 0 0;
    box-shadow: var(--shadow-popover);
  }

  .pane-right {
    position: absolute;
    z-index: 25;
    inset: 0 0 0 auto;
    width: min(360px, 92vw);
    flex-basis: auto;
    box-shadow: var(--shadow-popover);
  }

  .chat-feed {
    padding: 16px 14px 12px;
  }

  .composer-dock {
    padding: 10px 14px 14px;
  }
}
</style>