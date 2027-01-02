<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'

import { fetchAnalysisModels } from '@/api/analysis'
import { AuthApiError } from '@/api/auth'
import { fetchMediaList, fetchPlaybackTicket, type MediaSummary } from '@/api/media'
import {
  askStudyThreadStream,
  cancelStudyTurn,
  createIdempotencyKey,
  createStudyThread,
  createStudyWorkspace,
  deleteStudyWorkspace,
  fetchStudyThread,
  fetchStudyTurn,
  fetchStudyUsageSummary,
  fetchStudyWorkspace,
  fetchStudyWorkspaces,
  importStudyWorkspaces,
  pollStudyTurnUntilTerminal,
  triggerStudyIndexJob,
  updateStudyWorkspace,
  type StudyCitation,
  type StudyCitationUnavailableReason,
  type StudyIndexStatus,
  type StudyMemberMediaStatus,
  type StudyThreadDetail,
  type StudyThreadSummary,
  type StudyToolStep,
  type StudyTurn,
  type StudyUsageSummary,
  type StudyWorkspaceDetail,
  type StudyWorkspaceImportItem,
  type StudyWorkspaceMember,
  type StudyWorkspaceSummary,
} from '@/api/study'
import ConfirmDialog from '@/components/common/ConfirmDialog.vue'
import StudioSelect, { type SelectOption } from '@/components/common/StudioSelect.vue'
import StudyNotesPanel, { type NoteSeed } from '@/components/study/StudyNotesPanel.vue'
import StudyQuizPanel from '@/components/study/StudyQuizPanel.vue'
import StudyWikiPanel from '@/components/study/StudyWikiPanel.vue'

const DEFAULT_MODEL = 'deepseek-ai/DeepSeek-V3.2'
const LEGACY_WORKSPACES_STORAGE_KEY = 'vedioai:analysis:workspaces:v1'
const QUICK_PROMPTS = [
  '总结本课程核心知识点并标出关键时间点',
  '对比不同视频中相关概念的联系与区别',
  '梳理重点例题与推导步骤并附上出处',
] as const

const route = useRoute()
const router = useRouter()

// Workspace & thread state
const workspaces = ref<StudyWorkspaceSummary[]>([])
const loadingWorkspaces = ref(false)
const workspacesError = ref('')

const activeWorkspaceId = ref('')
const activeWorkspaceDetail = ref<StudyWorkspaceDetail | null>(null)
const loadingWorkspaceDetail = ref(false)

const activeThreadId = ref('')
const activeThreadDetail = ref<StudyThreadDetail | null>(null)
const loadingThread = ref(false)
const activeTab = ref<'chat' | 'wiki' | 'notes' | 'quiz'>('chat')
const wikiOpen = computed({
  get: () => activeTab.value === 'wiki',
  set: (value: boolean) => { activeTab.value = value ? 'wiki' : 'chat' },
})
const wikiSeed = ref<{ turnId: string; question: string; answer: string; citations: StudyCitation[] }>()
const noteSeed = ref<NoteSeed>()
watch(activeWorkspaceId, id => {
  if (!id) activeTab.value = 'chat'
  wikiSeed.value = undefined
  noteSeed.value = undefined
})

function setTab(tab: 'chat' | 'wiki' | 'notes' | 'quiz') {
  activeTab.value = tab
  if (activeWorkspaceId.value) {
    void router.replace({
      name: 'study',
      query: { ...route.query, workspaceId: activeWorkspaceId.value, tab },
    })
  }
}

function saveAnswer(turn: { turnId: string; question: string; answer: string | null; citations: StudyCitation[] }) {
  if (!turn.answer) return
  wikiSeed.value = { turnId: turn.turnId, question: turn.question, answer: turn.answer, citations: turn.citations }
  setTab('wiki')
  void nextTick(() => { if (chatScrollRef.value) chatScrollRef.value.scrollTop = 0 })
}

function addAnswerToNotes(turn: { turnId: string; question: string; answer: string | null; citations: StudyCitation[] }) {
  if (!turn.answer) return
  noteSeed.value = {
    title: turn.question.slice(0, 120),
    excerpt: turn.answer,
    turnId: turn.turnId,
    citationIds: turn.citations.filter(c => c.clickable).map(c => c.citationId),
  }
  setTab('notes')
  void nextTick(() => { if (chatScrollRef.value) chatScrollRef.value.scrollTop = 0 })
}

function onWikiAddToNotes(seed: NoteSeed) {
  noteSeed.value = seed
  setTab('notes')
  void nextTick(() => { if (chatScrollRef.value) chatScrollRef.value.scrollTop = 0 })
}

// Live streaming / polling turn state
const liveTurn = ref<StudyTurn | null>(null)
const asking = ref(false)
const cancellingTurnId = ref('')
const refreshingTurnId = ref('')
const errorMessage = ref('')

// Composer & models
const models = ref<string[]>([])
const selectedModel = ref(DEFAULT_MODEL)
const askScope = ref('ALL')
const composerText = ref('')
const pendingAskDraft = ref<{ signature: string; key: string } | null>(null)

// Usage summary
const usageSummary = ref<StudyUsageSummary | null>(null)
const usageLoading = ref(false)

// Local workspace import
const localImportItems = ref<StudyWorkspaceImportItem[]>([])
const importingLocal = ref(false)
const importNotice = ref('')
const importError = ref('')

// Index trigger busy set
const indexingMediaIds = ref<string[]>([])

// Legacy links popover
const legacyPopoverOpen = ref(false)
const legacyPopoverRef = ref<HTMLElement | null>(null)

// Panes & scrolling
const SIDE_WIDTH_STORAGE_KEY = 'vedioai:study:sideWidth'
const leftOpen = ref(false)
const rightOpen = ref(true)
const sideWidth = ref(loadSavedSideWidth())
const resizingSide = ref(false)
const chatScrollRef = ref<HTMLElement | null>(null)
const composerInputRef = ref<HTMLTextAreaElement | null>(null)

// Center-stage video playback
const activePreviewMediaId = ref('')
const playbackUrl = ref('')
const playbackLoading = ref(false)
const playbackError = ref('')
const currentPlaybackMs = ref(0)
const videoRef = ref<HTMLVideoElement | null>(null)
const panesRef = ref<HTMLElement | null>(null)

// Create / Edit workspace modal
const modalOpen = ref(false)
const modalMode = ref<'create' | 'edit'>('create')
const modalWorkspaceId = ref('')
const modalExpectedVersion = ref(0)
const modalName = ref('')
const modalCategory = ref('')
const modalSearch = ref('')
const modalPickedIds = ref<string[]>([])
const modalSaving = ref(false)
const modalError = ref('')
const libraryMedia = ref<MediaSummary[]>([])
const loadingLibraryMedia = ref(false)
const libraryMediaError = ref('')

// Archive confirmation
const archiveTarget = ref<StudyWorkspaceSummary | null>(null)
const archiveDialogOpen = ref(false)
const archiveBusy = ref(false)
const archiveError = ref('')

let workspaceSeq = 0
let threadSeq = 0
let playbackSeq = 0
let playbackRetried = false
let pendingSeek: { mediaId: string; seconds: number } | null = null
let indexPollTimer: number | undefined
let activeAskController: AbortController | null = null

const activeWorkspaceSummary = computed(() =>
  workspaces.value.find((w) => w.workspaceId === activeWorkspaceId.value) ?? null,
)

const workspaceMembers = computed<StudyWorkspaceMember[]>(() => {
  const list = activeWorkspaceDetail.value?.members ?? []
  return [...list].sort((a, b) => a.sortOrder - b.sortOrder)
})

const workspaceMemberMap = computed(() => {
  const map = new Map<string, StudyWorkspaceMember>()
  for (const m of workspaceMembers.value) {
    map.set(m.mediaId, m)
  }
  return map
})

const libraryMediaMap = computed(() => {
  const map = new Map<string, MediaSummary>()
  for (const item of libraryMedia.value) {
    map.set(item.mediaId, item)
  }
  return map
})

const activeThreads = computed<StudyThreadSummary[]>(() =>
  activeWorkspaceDetail.value?.threads ?? [],
)

const legacyLinks = computed(() => activeWorkspaceDetail.value?.legacyLinks ?? [])

const readyIndexCount = computed(() =>
  workspaceMembers.value.filter((m) => m.indexStatus === 'READY').length,
)

const displayTurns = computed<StudyTurn[]>(() => {
  const detail = activeThreadDetail.value
  const list: StudyTurn[] = []
  const assistantMsgByTurn = new Map<string, StudyThreadDetail['messages'][number]>()

  if (detail) {
    for (const msg of detail.messages) {
      if (msg.role === 'ASSISTANT') {
        assistantMsgByTurn.set(msg.turnId, msg)
      }
    }

    if (detail.turns.length > 0) {
      for (const turn of detail.turns) {
        const msg = assistantMsgByTurn.get(turn.turnId)
        list.push({
          ...turn,
          answer: turn.answer ?? msg?.content ?? null,
          citations: turn.citations.length > 0 ? turn.citations : (msg?.citations ?? []),
          toolSteps: turn.toolSteps.length > 0 ? turn.toolSteps : (msg?.toolSteps ?? []),
          usage: turn.usage ?? msg?.usage ?? null,
        })
      }
    } else if (detail.messages.length > 0) {
      const byTurn = new Map<string, StudyTurn>()
      for (const msg of detail.messages) {
        let entry = byTurn.get(msg.turnId)
        if (!entry) {
          entry = {
            turnId: msg.turnId,
            threadId: detail.threadId,
            workspaceId: detail.workspaceId,
            question: '',
            model: detail.model,
            scopeMediaIds: [],
            status: 'COMPLETED',
            evidenceStatus: msg.citations.length > 0 ? 'VERIFIED' : 'PENDING',
            answer: null,
            citations: [],
            toolSteps: [],
            usage: null,
            failureCode: null,
            failureMessage: null,
            cancelRequested: false,
            createdAt: msg.createdAt,
            finishedAt: msg.createdAt,
          }
          byTurn.set(msg.turnId, entry)
          list.push(entry)
        }
        if (msg.role === 'USER') {
          entry.question = msg.content
        } else {
          entry.answer = msg.content
          entry.citations = msg.citations
          entry.toolSteps = msg.toolSteps
          entry.usage = msg.usage
          if (msg.citations.length > 0) entry.evidenceStatus = 'VERIFIED'
        }
      }
    }
  }

  const live = liveTurn.value
  if (live) {
    const idx = live.turnId ? list.findIndex((t) => t.turnId === live.turnId) : -1
    if (idx >= 0) {
      list[idx] = live
    } else {
      list.push(live)
    }
  }

  return list
})

const activeRunningTurn = computed<StudyTurn | null>(() => {
  if (liveTurn.value && liveTurn.value.status === 'RUNNING') return liveTurn.value
  return displayTurns.value.find((t) => t.status === 'RUNNING') ?? null
})

const isBusyAsking = computed(() => asking.value || Boolean(activeRunningTurn.value))

const modelOptions = computed<SelectOption[]>(() => {
  const list = models.value.length > 0 ? models.value : [selectedModel.value]
  return list.map((m) => ({
    value: m,
    label: shortModelName(m),
    hint: m.includes('/') ? m.split('/')[0] : undefined,
  }))
})

const scopeCandidates = computed(() =>
  workspaceMembers.value.filter((m) => m.mediaStatus !== 'DELETED'),
)

const scopeOptions = computed<SelectOption[]>(() => [
  { value: 'ALL', label: `全部 ${scopeCandidates.value.length} 个视频` },
  ...scopeCandidates.value.map((m) => ({
    value: m.mediaId,
    label: m.displayName,
  })),
])

const activePreviewMember = computed(() =>
  workspaceMemberMap.value.get(activePreviewMediaId.value) ?? null,
)

const sidePaneStyle = computed(() => ({
  '--side-width': `${sideWidth.value}px`,
}))

function loadSavedSideWidth(): number {
  try {
    const raw = Number(window.localStorage.getItem(SIDE_WIDTH_STORAGE_KEY))
    if (Number.isFinite(raw) && raw >= 360 && raw <= 680) return Math.round(raw)
  } catch {
    // ignore storage errors
  }
  return 460
}

function startSideResize(event: PointerEvent) {
  if (window.innerWidth <= 960) return
  event.preventDefault()
  resizingSide.value = true
  document.addEventListener('pointermove', onSideResizeMove)
  document.addEventListener('pointerup', stopSideResize)
}

function onSideResizeMove(event: PointerEvent) {
  if (!resizingSide.value || !panesRef.value) return
  const rect = panesRef.value.getBoundingClientRect()
  const maxWidth = Math.min(720, Math.max(420, Math.round(rect.width * 0.52)))
  const next = Math.round(rect.right - event.clientX)
  sideWidth.value = Math.min(maxWidth, Math.max(360, next))
}

function stopSideResize() {
  if (!resizingSide.value) return
  resizingSide.value = false
  document.removeEventListener('pointermove', onSideResizeMove)
  document.removeEventListener('pointerup', stopSideResize)
  try {
    window.localStorage.setItem(SIDE_WIDTH_STORAGE_KEY, String(sideWidth.value))
  } catch {
    // ignore storage errors
  }
}

const filteredModalMedia = computed(() => {
  const q = modalSearch.value.trim().toLowerCase()
  if (!q) return libraryMedia.value
  return libraryMedia.value.filter((item) => item.displayName.toLowerCase().includes(q))
})

const usagePercent = computed(() => {
  const u = usageSummary.value
  if (!u || u.dailyTokenLimit <= 0) return 0
  return Math.min(100, Math.round((u.todayUsedTokens / u.dailyTokenLimit) * 100))
})

onMounted(() => {
  if (window.innerWidth <= 960) {
    leftOpen.value = false
  }
  document.addEventListener('pointerdown', onDocumentPointerDown)
  document.addEventListener('keydown', onDocumentKeydown)
  localImportItems.value = readLocalAnalysisWorkspaces()
  const queryTab = typeof route.query.tab === 'string' ? route.query.tab : ''
  if (queryTab === 'wiki' || queryTab === 'notes' || queryTab === 'quiz' || queryTab === 'chat') {
    activeTab.value = queryTab
  }
  void init()
})

watch(() => [route.query.workspaceId, route.query.tab, route.query.mediaId, route.query.t], async ([ws, tab, mediaId, t]) => {
  if (tab === 'wiki' || tab === 'notes' || tab === 'quiz' || tab === 'chat') {
    activeTab.value = tab
  }
  if (typeof ws === 'string' && ws && ws !== activeWorkspaceId.value && workspaces.value.some(w => w.workspaceId === ws)) {
    await selectWorkspace(ws)
  }
  if (typeof mediaId === 'string' && mediaId) {
    const sec = Number(t)
    if (Number.isFinite(sec) && sec >= 0) {
      pendingSeek = { mediaId, seconds: sec }
    }
    activePreviewMediaId.value = mediaId
  }
})

onUnmounted(() => {
  document.removeEventListener('pointerdown', onDocumentPointerDown)
  document.removeEventListener('keydown', onDocumentKeydown)
  stopSideResize()
  stopIndexPolling()
  abortActiveAsk()
})

watch(activePreviewMediaId, (mediaId) => {
  void loadPlayback(mediaId)
})

function onDocumentPointerDown(event: PointerEvent) {
  if (
    legacyPopoverOpen.value
    && event.target instanceof Node
    && !legacyPopoverRef.value?.contains(event.target)
  ) {
    legacyPopoverOpen.value = false
  }
}

function onDocumentKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape') {
    if (legacyPopoverOpen.value) legacyPopoverOpen.value = false
    if (modalOpen.value && !modalSaving.value) modalOpen.value = false
  }
}

function readLocalAnalysisWorkspaces(): StudyWorkspaceImportItem[] {
  try {
    const raw = window.localStorage.getItem(LEGACY_WORKSPACES_STORAGE_KEY)
    if (!raw) return []
    const parsed = JSON.parse(raw)
    if (!Array.isArray(parsed)) return []

    const result: StudyWorkspaceImportItem[] = []
    for (const entry of parsed) {
      if (!entry || typeof entry !== 'object') continue
      const id = typeof entry.id === 'string' ? entry.id.trim() : ''
      const name = typeof entry.name === 'string' ? entry.name.trim() : ''
      if (!id || !name) continue
      const mediaIds = Array.isArray(entry.mediaIds)
        ? Array.from(
            new Set<string>(
              (entry.mediaIds as unknown[]).filter(
                (v): v is string => typeof v === 'string' && v.trim().length > 0,
              ),
            ),
          )
        : []
      const legacyIds = new Set<string>()
      if (Array.isArray(entry.threads)) {
        for (const th of entry.threads) {
          const map = th?.runIdsByMediaId
          if (map && typeof map === 'object') {
            for (const aid of Object.values(map)) {
              if (typeof aid === 'string' && aid.trim()) legacyIds.add(aid.trim())
            }
          }
        }
      }
      result.push({
        localWorkspaceId: id,
        name,
        mediaIds,
        legacyAnalysisIds: legacyIds.size > 0 ? Array.from(legacyIds) : undefined,
      })
    }
    return result
  } catch {
    return []
  }
}

async function init() {
  await Promise.all([loadWorkspaces(), loadModels(), loadUsageSummary()])
}

async function loadModels() {
  try {
    const result = await fetchAnalysisModels()
    models.value = result.models
    if (!result.models.includes(selectedModel.value) && result.models[0]) {
      selectedModel.value = result.models[0]
    }
  } catch {
    // Keep DEFAULT_MODEL fallback.
  }
}

async function loadUsageSummary() {
  usageLoading.value = true
  try {
    usageSummary.value = await fetchStudyUsageSummary()
  } catch {
    // Non-blocking supplementary metric.
  } finally {
    usageLoading.value = false
  }
}

async function loadWorkspaces(preferredWorkspaceId?: string, preferredThreadId?: string) {
  loadingWorkspaces.value = true
  workspacesError.value = ''
  try {
    const res = await fetchStudyWorkspaces()
    workspaces.value = res.items

    const queryWsId = typeof route.query.workspaceId === 'string' ? route.query.workspaceId : ''
    const queryThId = typeof route.query.threadId === 'string' ? route.query.threadId : ''
    const targetWsId = preferredWorkspaceId
      || (activeWorkspaceId.value && res.items.some((w) => w.workspaceId === activeWorkspaceId.value)
        ? activeWorkspaceId.value
        : '')
      || (queryWsId && res.items.some((w) => w.workspaceId === queryWsId) ? queryWsId : '')
      || res.items[0]?.workspaceId
      || ''

    if (targetWsId) {
      const targetThId = preferredThreadId || (targetWsId === queryWsId ? queryThId : undefined)
      await selectWorkspace(targetWsId, targetThId)
    } else {
      activeWorkspaceId.value = ''
      activeWorkspaceDetail.value = null
      activeThreadId.value = ''
      activeThreadDetail.value = null
      activePreviewMediaId.value = ''
      stopIndexPolling()
    }
  } catch (error) {
    workspacesError.value = error instanceof AuthApiError ? error.message : '无法加载课程列表'
  } finally {
    loadingWorkspaces.value = false
  }
}

function syncWorkspaceSummaryFromDetail(detail: StudyWorkspaceDetail) {
  const ready = detail.members.filter((m) => m.indexStatus === 'READY').length
  const indexing = detail.members.filter(
    (m) => m.indexStatus === 'QUEUED' || m.indexStatus === 'RUNNING',
  ).length
  const failed = detail.members.filter((m) => m.indexStatus === 'FAILED').length

  const summary: StudyWorkspaceSummary = {
    workspaceId: detail.workspaceId,
    name: detail.name,
    category: detail.category,
    version: detail.version,
    mediaCount: detail.members.length,
    readyIndexCount: ready,
    indexingCount: indexing,
    failedIndexCount: failed,
    threadCount: detail.threads.length,
    createdAt: detail.createdAt,
    updatedAt: detail.updatedAt,
  }
  const idx = workspaces.value.findIndex((w) => w.workspaceId === detail.workspaceId)
  if (idx >= 0) {
    workspaces.value[idx] = summary
  } else {
    workspaces.value.unshift(summary)
  }
}

async function selectWorkspace(workspaceId: string, preferredThreadId?: string) {
  const switchedWorkspace = activeWorkspaceId.value !== workspaceId
  if (switchedWorkspace) {
    abortActiveAsk()
    liveTurn.value = null
    activeThreadDetail.value = null
    askScope.value = 'ALL'
    errorMessage.value = ''
    legacyPopoverOpen.value = false
  }

  activeWorkspaceId.value = workspaceId
  stopIndexPolling()

  const seq = ++workspaceSeq
  loadingWorkspaceDetail.value = true
  try {
    const detail = await fetchStudyWorkspace(workspaceId)
    if (seq !== workspaceSeq) return
    activeWorkspaceDetail.value = detail
    syncWorkspaceSummaryFromDetail(detail)
    ensureValidPreviewMedia(detail.members)
    const qMedia = typeof route.query.mediaId === 'string' ? route.query.mediaId : ''
    const qTime = Number(route.query.t)
    if (qMedia && detail.members.some(m => m.mediaId === qMedia)) {
      if (Number.isFinite(qTime) && qTime >= 0) {
        pendingSeek = { mediaId: qMedia, seconds: qTime }
      }
      rightOpen.value = true
      activePreviewMediaId.value = qMedia
    }
    scheduleIndexPolling(detail)

    const targetThread = preferredThreadId
      ? detail.threads.find((t) => t.threadId === preferredThreadId)
      : (!switchedWorkspace && activeThreadId.value
          ? detail.threads.find((t) => t.threadId === activeThreadId.value)
          : detail.threads[0])

    if (targetThread) {
      await selectThread(targetThread.threadId)
    } else {
      activeThreadId.value = ''
      activeThreadDetail.value = null
      void router.replace({ name: 'study', query: { workspaceId, tab: activeTab.value } })
    }
  } catch (error) {
    if (seq !== workspaceSeq) return
    errorMessage.value = error instanceof AuthApiError ? error.message : '无法加载课程详情'
  } finally {
    if (seq === workspaceSeq) loadingWorkspaceDetail.value = false
  }
}

function ensureValidPreviewMedia(members: StudyWorkspaceMember[]) {
  const current = members.find((m) => m.mediaId === activePreviewMediaId.value)
  if (current) return
  const sorted = [...members].sort((a, b) => a.sortOrder - b.sortOrder)
  const firstReady = sorted.find((m) => m.mediaStatus === 'READY') ?? sorted[0]
  activePreviewMediaId.value = firstReady?.mediaId ?? ''
}

function needsIndexPolling(detail: StudyWorkspaceDetail): boolean {
  return detail.members.some(
    (m) =>
      m.mediaStatus === 'PROBE_PENDING'
      || m.indexStatus === 'QUEUED'
      || m.indexStatus === 'RUNNING',
  )
}

function stopIndexPolling() {
  if (indexPollTimer !== undefined) {
    window.clearTimeout(indexPollTimer)
    indexPollTimer = undefined
  }
}

function scheduleIndexPolling(detail: StudyWorkspaceDetail) {
  stopIndexPolling()
  if (!needsIndexPolling(detail)) return

  const targetId = detail.workspaceId
  indexPollTimer = window.setTimeout(async () => {
    indexPollTimer = undefined
    if (activeWorkspaceId.value !== targetId) return
    try {
      const fresh = await fetchStudyWorkspace(targetId)
      if (activeWorkspaceId.value !== targetId) return
      const prevPreview = activeWorkspaceDetail.value?.members.find(
        (m) => m.mediaId === activePreviewMediaId.value,
      )
      activeWorkspaceDetail.value = fresh
      syncWorkspaceSummaryFromDetail(fresh)
      const nextPreview = fresh.members.find((m) => m.mediaId === activePreviewMediaId.value)
      if (prevPreview && prevPreview.mediaStatus !== 'READY' && nextPreview?.mediaStatus === 'READY') {
        void loadPlayback(nextPreview.mediaId)
      }
      scheduleIndexPolling(fresh)
    } catch {
      // Retry quietly while workspace stays active.
      if (activeWorkspaceId.value === targetId) {
        indexPollTimer = window.setTimeout(() => {
          if (activeWorkspaceDetail.value?.workspaceId === targetId) {
            scheduleIndexPolling(activeWorkspaceDetail.value)
          }
        }, 4000)
      }
    }
  }, 2500)
}

async function selectThread(threadId: string) {
  abortActiveAsk()
  liveTurn.value = null
  errorMessage.value = ''
  activeThreadId.value = threadId

  if (activeWorkspaceId.value) {
    void router.replace({
      name: 'study',
      query: { workspaceId: activeWorkspaceId.value, threadId },
    })
  }

  const seq = ++threadSeq
  loadingThread.value = true
  try {
    const detail = await fetchStudyThread(threadId)
    if (seq !== threadSeq) return
    activeThreadDetail.value = detail
    if (detail.model && (models.value.length === 0 || models.value.includes(detail.model))) {
      selectedModel.value = detail.model
    }
    await scrollChatToBottom()

    if (detail.activeTurn && detail.activeTurn.status === 'RUNNING') {
      resumePollingActiveTurn(detail.activeTurn)
    }
  } catch (error) {
    if (seq !== threadSeq) return
    errorMessage.value = error instanceof AuthApiError ? error.message : '无法加载对话'
  } finally {
    if (seq === threadSeq) loadingThread.value = false
  }
}

function resumePollingActiveTurn(turn: StudyTurn) {
  abortActiveAsk()
  const controller = new AbortController()
  activeAskController = controller
  liveTurn.value = { ...turn }

  void pollStudyTurnUntilTerminal(turn.turnId, {
    signal: controller.signal,
    onUpdate: (updated) => {
      if (controller.signal.aborted) return
      liveTurn.value = { ...updated }
    },
    onDone: () => {
      if (controller.signal.aborted) return
      void finalizeTurnRefresh(turn.threadId, turn.workspaceId)
    },
  })
    .catch((error) => {
      if (controller.signal.aborted) return
      errorMessage.value = error instanceof AuthApiError ? error.message : '恢复对话状态失败'
    })
    .finally(() => {
      if (activeAskController === controller) {
        activeAskController = null
      }
    })
}

async function finalizeTurnRefresh(threadId: string, workspaceId: string) {
  if (activeThreadId.value === threadId) {
    try {
      const freshThread = await fetchStudyThread(threadId)
      if (activeThreadId.value === threadId) {
        activeThreadDetail.value = freshThread
        liveTurn.value = freshThread.activeTurn?.status === 'RUNNING' ? freshThread.activeTurn : null
      }
    } catch {
      // Keep last received turn state.
    }
  }
  if (activeWorkspaceId.value === workspaceId) {
    try {
      const freshWs = await fetchStudyWorkspace(workspaceId)
      if (activeWorkspaceId.value === workspaceId) {
        activeWorkspaceDetail.value = freshWs
        syncWorkspaceSummaryFromDetail(freshWs)
      }
    } catch {
      // Ignore sidebar refresh failure.
    }
  }
  void loadUsageSummary()
  await scrollChatToBottom()
}

function startNewThread(ws?: StudyWorkspaceSummary) {
  if (ws && ws.workspaceId !== activeWorkspaceId.value) {
    void selectWorkspace(ws.workspaceId).then(() => {
      abortActiveAsk()
      liveTurn.value = null
      activeThreadId.value = ''
      activeThreadDetail.value = null
      composerText.value = ''
      errorMessage.value = ''
    })
    return
  }
  abortActiveAsk()
  liveTurn.value = null
  activeThreadId.value = ''
  activeThreadDetail.value = null
  composerText.value = ''
  errorMessage.value = ''
  if (activeWorkspaceId.value) {
    void router.replace({ name: 'study', query: { workspaceId: activeWorkspaceId.value } })
  }
}

function abortActiveAsk() {
  if (activeAskController) {
    activeAskController.abort()
    activeAskController = null
  }
}

async function handleSubmitQuestion(customPrompt?: string) {
  const question = (customPrompt ?? composerText.value).trim()
  const ws = activeWorkspaceDetail.value
  if (!question || !ws || isBusyAsking.value) return

  asking.value = true
  errorMessage.value = ''

  const model = selectedModel.value
  const scopeMediaIds = askScope.value !== 'ALL' ? [askScope.value] : undefined
  let threadId = activeThreadId.value

  try {
    if (!threadId) {
      const created = await createStudyThread(ws.workspaceId, { model })
      threadId = created.threadId
      activeThreadId.value = threadId
      activeThreadDetail.value = created
      void router.replace({
        name: 'study',
        query: { workspaceId: ws.workspaceId, threadId },
      })
    }
  } catch (error) {
    asking.value = false
    errorMessage.value = error instanceof AuthApiError ? error.message : '无法创建对话'
    return
  }

  const signature = JSON.stringify([threadId, question, model, scopeMediaIds ?? []])
  const idempotencyKey = pendingAskDraft.value?.signature === signature
    ? pendingAskDraft.value.key
    : createIdempotencyKey()
  pendingAskDraft.value = { signature, key: idempotencyKey }

  composerText.value = ''

  const controller = new AbortController()
  activeAskController = controller
  let acceptedByServer = false

  liveTurn.value = {
    turnId: '',
    threadId,
    workspaceId: ws.workspaceId,
    question,
    model,
    scopeMediaIds: scopeMediaIds ?? [],
    status: 'RUNNING',
    evidenceStatus: 'PENDING',
    answer: '',
    citations: [],
    toolSteps: [],
    usage: null,
    failureCode: null,
    failureMessage: null,
    cancelRequested: false,
    createdAt: new Date().toISOString(),
    finishedAt: null,
  }
  await scrollChatToBottom()

  try {
    await askStudyThreadStream(
      threadId,
      { question, model, scopeMediaIds },
      {
        idempotencyKey,
        signal: controller.signal,
        callbacks: {
          onTurn: (evt) => {
            acceptedByServer = true
            pendingAskDraft.value = null
            if (!liveTurn.value) return
            liveTurn.value = {
              ...liveTurn.value,
              turnId: evt.turnId,
              status: evt.status,
            }
          },
          onToolStart: (evt) => {
            if (!liveTurn.value) return
            const nextSteps = [...liveTurn.value.toolSteps]
            const idx = nextSteps.findIndex((s) => s.stepId === evt.stepId)
            const step: StudyToolStep = {
              stepId: evt.stepId,
              tool: evt.tool,
              status: 'RUNNING',
              summary: evt.summary,
              hitCount: null,
              durationMs: null,
            }
            if (idx >= 0) nextSteps[idx] = step
            else nextSteps.push(step)
            liveTurn.value = { ...liveTurn.value, toolSteps: nextSteps }
            void scrollChatToBottom()
          },
          onToolDone: (evt) => {
            if (!liveTurn.value) return
            const nextSteps = [...liveTurn.value.toolSteps]
            const idx = nextSteps.findIndex((s) => s.stepId === evt.stepId)
            const step: StudyToolStep = {
              stepId: evt.stepId,
              tool: evt.tool,
              status: evt.status,
              summary: evt.summary,
              hitCount: evt.hitCount,
              durationMs: evt.durationMs,
            }
            if (idx >= 0) nextSteps[idx] = step
            else nextSteps.push(step)
            liveTurn.value = { ...liveTurn.value, toolSteps: nextSteps }
          },
          onToken: (evt) => {
            if (!liveTurn.value) return
            liveTurn.value = {
              ...liveTurn.value,
              answer: `${liveTurn.value.answer ?? ''}${evt.text}`,
            }
            void scrollChatToBottom()
          },
          onCitations: (evt) => {
            if (!liveTurn.value) return
            liveTurn.value = {
              ...liveTurn.value,
              evidenceStatus: evt.evidenceStatus,
              citations: evt.citations,
            }
            void scrollChatToBottom()
          },
          onPollUpdate: (turn) => {
            acceptedByServer = true
            pendingAskDraft.value = null
            liveTurn.value = { ...turn }
          },
          onDone: (turn) => {
            acceptedByServer = true
            pendingAskDraft.value = null
            liveTurn.value = { ...turn }
          },
          onError: (evt) => {
            if (evt.turnId) {
              acceptedByServer = true
              pendingAskDraft.value = null
            }
            if (!liveTurn.value) return
            liveTurn.value = {
              ...liveTurn.value,
              turnId: evt.turnId || liveTurn.value.turnId,
              status: evt.status || 'FAILED',
              failureCode: evt.code,
              failureMessage: evt.message,
            }
          },
        },
      },
    )

    if (!controller.signal.aborted) {
      await finalizeTurnRefresh(threadId, ws.workspaceId)
    }
  } catch (error) {
    if (controller.signal.aborted) return
    errorMessage.value = error instanceof AuthApiError ? error.message : '提问失败，请重试'

    if (acceptedByServer) {
      await finalizeTurnRefresh(threadId, ws.workspaceId)
    } else {
      liveTurn.value = null
      composerText.value = question
      if (
        error instanceof AuthApiError
        && error.status >= 400
        && error.status < 500
        && error.status !== 408
        && error.status !== 429
        && error.code !== 'REQUEST_IN_PROGRESS'
      ) {
        pendingAskDraft.value = null
      }
    }
  } finally {
    if (activeAskController === controller) {
      activeAskController = null
    }
    asking.value = false
  }
}

async function handleCancelTurn(turnId: string) {
  if (!turnId || cancellingTurnId.value) return
  cancellingTurnId.value = turnId
  errorMessage.value = ''
  try {
    const updated = await cancelStudyTurn(turnId)
    if (liveTurn.value && liveTurn.value.turnId === turnId) {
      liveTurn.value = { ...liveTurn.value, ...updated }
    }
    if (updated.status !== 'RUNNING') {
      await finalizeTurnRefresh(updated.threadId, updated.workspaceId)
    }
  } catch (error) {
    errorMessage.value = error instanceof AuthApiError ? error.message : '取消失败'
  } finally {
    cancellingTurnId.value = ''
  }
}

async function handleRefreshTurn(turnId: string) {
  if (!turnId || refreshingTurnId.value) return
  refreshingTurnId.value = turnId
  errorMessage.value = ''
  try {
    const fresh = await fetchStudyTurn(turnId)
    await finalizeTurnRefresh(fresh.threadId, fresh.workspaceId)
  } catch (error) {
    errorMessage.value = error instanceof AuthApiError ? error.message : '刷新状态失败'
  } finally {
    refreshingTurnId.value = ''
  }
}

async function handleIndexAction(member: StudyWorkspaceMember, forceRebuild: boolean) {
  const ws = activeWorkspaceDetail.value
  if (!ws || member.mediaStatus !== 'READY') return
  if (indexingMediaIds.value.includes(member.mediaId)) return

  indexingMediaIds.value = [...indexingMediaIds.value, member.mediaId]
  errorMessage.value = ''
  try {
    const job = await triggerStudyIndexJob(ws.workspaceId, member.mediaId, forceRebuild)
    if (activeWorkspaceDetail.value?.workspaceId === ws.workspaceId) {
      activeWorkspaceDetail.value = {
        ...activeWorkspaceDetail.value,
        members: activeWorkspaceDetail.value.members.map((m) =>
          m.mediaId === member.mediaId
            ? {
                ...m,
                indexJobId: job.indexJobId,
                indexStatus: job.status,
                indexStage: job.stage,
                indexVersion: job.indexVersion,
                chunkCount: job.chunkCount,
                transcriptGranularity: job.transcriptGranularity,
                failureCode: job.failureCode,
                failureMessage: job.failureMessage,
              }
            : m,
        ),
      }
      syncWorkspaceSummaryFromDetail(activeWorkspaceDetail.value)
      scheduleIndexPolling(activeWorkspaceDetail.value)
    }
  } catch (error) {
    errorMessage.value = error instanceof AuthApiError ? error.message : '触发索引失败'
  } finally {
    indexingMediaIds.value = indexingMediaIds.value.filter((id) => id !== member.mediaId)
  }
}

async function handleImportLocalWorkspaces() {
  if (importingLocal.value || localImportItems.value.length === 0) return
  importingLocal.value = true
  importNotice.value = ''
  importError.value = ''
  try {
    const res = await importStudyWorkspaces(localImportItems.value)
    const parts = [`已导入 ${res.imported.length} 个课程`]
    if (res.skippedCount > 0) parts.push(`跳过 ${res.skippedCount} 个`)
    if (res.filteredMediaCount > 0) parts.push(`过滤 ${res.filteredMediaCount} 个无效素材`)
    importNotice.value = parts.join('，')
    const nextWsId = res.imported[0]?.workspaceId || activeWorkspaceId.value || undefined
    await loadWorkspaces(nextWsId)
  } catch (error) {
    importError.value = error instanceof AuthApiError ? error.message : '导入失败'
  } finally {
    importingLocal.value = false
  }
}

// Create / Edit Course Modal
async function loadLibraryMedia() {
  loadingLibraryMedia.value = true
  libraryMediaError.value = ''
  try {
    const res = await fetchMediaList({
      page: 1,
      pageSize: 100,
      sort: 'CREATED_DESC',
    })
    libraryMedia.value = res.items
  } catch (error) {
    libraryMediaError.value = error instanceof AuthApiError ? error.message : '无法加载素材库'
  } finally {
    loadingLibraryMedia.value = false
  }
}

function openCreateWorkspaceModal() {
  modalMode.value = 'create'
  modalWorkspaceId.value = ''
  modalExpectedVersion.value = 0
  modalName.value = ''
  modalCategory.value = ''
  modalSearch.value = ''
  modalPickedIds.value = []
  modalError.value = ''
  modalOpen.value = true
  void loadLibraryMedia()
}

async function openEditWorkspaceModal(ws?: StudyWorkspaceSummary) {
  const targetId = ws?.workspaceId ?? activeWorkspaceId.value
  if (!targetId) return

  modalMode.value = 'edit'
  modalWorkspaceId.value = targetId
  modalSearch.value = ''
  modalError.value = ''
  modalOpen.value = true
  void loadLibraryMedia()

  try {
    const detail = activeWorkspaceDetail.value?.workspaceId === targetId
      ? activeWorkspaceDetail.value
      : await fetchStudyWorkspace(targetId)
    modalExpectedVersion.value = detail.version
    modalName.value = detail.name
    modalCategory.value = detail.category ?? ''
    modalPickedIds.value = [...detail.members]
      .sort((a, b) => a.sortOrder - b.sortOrder)
      .map((m) => m.mediaId)
  } catch (error) {
    modalError.value = error instanceof AuthApiError ? error.message : '无法读取课程信息'
  }
}

function togglePickedMedia(mediaId: string) {
  if (modalPickedIds.value.includes(mediaId)) {
    modalPickedIds.value = modalPickedIds.value.filter((id) => id !== mediaId)
  } else {
    modalPickedIds.value = [...modalPickedIds.value, mediaId]
  }
}

function movePickedMedia(index: number, delta: -1 | 1) {
  const nextIndex = index + delta
  if (nextIndex < 0 || nextIndex >= modalPickedIds.value.length) return
  const next = [...modalPickedIds.value]
  const [moved] = next.splice(index, 1)
  if (moved !== undefined) {
    next.splice(nextIndex, 0, moved)
    modalPickedIds.value = next
  }
}

function pickedMediaLabel(mediaId: string): string {
  return (
    libraryMediaMap.value.get(mediaId)?.displayName
    ?? workspaceMemberMap.value.get(mediaId)?.displayName
    ?? mediaId
  )
}

async function confirmWorkspaceModal() {
  if (modalSaving.value) return
  if (modalPickedIds.value.length === 0) {
    modalError.value = '请至少选择一个视频'
    return
  }

  let name = modalName.value.trim()
  if (!name && modalMode.value === 'create') {
    const firstTitle = pickedMediaLabel(modalPickedIds.value[0] ?? '')
    name = modalPickedIds.value.length > 1
      ? `${firstTitle} 等 ${modalPickedIds.value.length} 节`
      : firstTitle
  }
  if (!name) {
    modalError.value = '请输入课程名称'
    return
  }

  const category = modalCategory.value.trim() || undefined
  modalSaving.value = true
  modalError.value = ''

  try {
    if (modalMode.value === 'create') {
      const created = await createStudyWorkspace({
        name,
        category,
        mediaIds: [...modalPickedIds.value],
      })
      modalOpen.value = false
      syncWorkspaceSummaryFromDetail(created)
      await selectWorkspace(created.workspaceId)
    } else {
      const updated = await updateStudyWorkspace(modalWorkspaceId.value, {
        name,
        category,
        mediaIds: [...modalPickedIds.value],
        expectedVersion: modalExpectedVersion.value,
      })
      modalOpen.value = false
      syncWorkspaceSummaryFromDetail(updated)
      if (activeWorkspaceId.value === updated.workspaceId) {
        activeWorkspaceDetail.value = updated
        ensureValidPreviewMedia(updated.members)
        if (askScope.value !== 'ALL' && !updated.members.some((m) => m.mediaId === askScope.value && m.mediaStatus !== 'DELETED')) {
          askScope.value = 'ALL'
        }
        scheduleIndexPolling(updated)
      }
    }
  } catch (error) {
    if (
      modalMode.value === 'edit'
      && error instanceof AuthApiError
      && (error.status === 409 || error.code === 'VERSION_CONFLICT')
    ) {
      try {
        const latest = await fetchStudyWorkspace(modalWorkspaceId.value)
        modalExpectedVersion.value = latest.version
        modalName.value = latest.name
        modalCategory.value = latest.category ?? ''
        modalPickedIds.value = [...latest.members]
          .sort((a, b) => a.sortOrder - b.sortOrder)
          .map((m) => m.mediaId)
        syncWorkspaceSummaryFromDetail(latest)
        if (activeWorkspaceId.value === latest.workspaceId) {
          activeWorkspaceDetail.value = latest
        }
      } catch {
        // Ignore follow-up fetch error.
      }
      modalError.value = '课程已被更新，已刷新最新内容，请重新保存'
    } else {
      modalError.value = error instanceof AuthApiError ? error.message : '保存失败'
    }
  } finally {
    modalSaving.value = false
  }
}

function requestArchiveWorkspace(ws: StudyWorkspaceSummary) {
  archiveTarget.value = ws
  archiveError.value = ''
  archiveDialogOpen.value = true
}

function cancelArchiveWorkspace() {
  if (archiveBusy.value) return
  archiveDialogOpen.value = false
  archiveTarget.value = null
  archiveError.value = ''
}

async function confirmArchiveWorkspace() {
  const target = archiveTarget.value
  if (!target || archiveBusy.value) return

  archiveBusy.value = true
  archiveError.value = ''
  try {
    await deleteStudyWorkspace(target.workspaceId)
    archiveDialogOpen.value = false
    archiveTarget.value = null
    if (activeWorkspaceId.value === target.workspaceId) {
      activeWorkspaceId.value = ''
      activeWorkspaceDetail.value = null
      activeThreadId.value = ''
      activeThreadDetail.value = null
    }
    await loadWorkspaces()
  } catch (error) {
    archiveError.value = error instanceof AuthApiError ? error.message : '归档失败'
  } finally {
    archiveBusy.value = false
  }
}

// Playback & Citation Seeking
async function loadPlayback(mediaId: string, isRetry = false) {
  const seq = ++playbackSeq
  if (!isRetry) {
    playbackRetried = false
    currentPlaybackMs.value = 0
  }
  playbackUrl.value = ''
  playbackError.value = ''
  if (!mediaId) return

  const member = workspaceMemberMap.value.get(mediaId)
  if (member && member.mediaStatus !== 'READY') {
    playbackError.value = mediaStatusLabel(member.mediaStatus)
    return
  }

  playbackLoading.value = true
  try {
    const ticket = await fetchPlaybackTicket(mediaId)
    if (seq !== playbackSeq) return
    playbackUrl.value = ticket.url
  } catch (error) {
    if (seq !== playbackSeq) return
    playbackError.value = error instanceof AuthApiError ? error.message : '无法加载视频'
  } finally {
    if (seq === playbackSeq) playbackLoading.value = false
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
    currentPlaybackMs.value = Math.round(pendingSeek.seconds * 1000)
    void videoRef.value.play()
    pendingSeek = null
  }
}

function onVideoTimeUpdate() {
  if (videoRef.value && Number.isFinite(videoRef.value.currentTime)) {
    currentPlaybackMs.value = Math.max(0, Math.round(videoRef.value.currentTime * 1000))
  }
}

function askCurrentFrame() {
  if (!activeWorkspaceDetail.value) return
  rightOpen.value = true
  setTab('chat')
  const member = activePreviewMember.value
  if (member) {
    if (scopeCandidates.value.some((c) => c.mediaId === member.mediaId)) {
      askScope.value = member.mediaId
    }
    const clock = formatClock(currentPlaybackMs.value)
    const prefix = `关于「${member.displayName}」${clock} 处：`
    const existing = composerText.value.trim()
    if (!existing) {
      composerText.value = prefix
    } else if (!existing.includes(clock)) {
      composerText.value = `${prefix}${composerText.value}`
    }
  }
  void nextTick(() => {
    const el = composerInputRef.value
    if (!el) return
    el.focus()
    const end = el.value.length
    el.setSelectionRange(end, end)
  })
}

function selectPreviewMedia(mediaId: string) {
  if (activePreviewMediaId.value === mediaId) {
    if (!playbackUrl.value) void loadPlayback(mediaId)
    return
  }
  activePreviewMediaId.value = mediaId
}

function seekCitation(citation: StudyCitation) {
  if (!citation.clickable) return
  const seconds = Math.max(0, (citation.focus?.startMs ?? citation.startMs) / 1000)
  if (activePreviewMediaId.value === citation.mediaId && videoRef.value && playbackUrl.value) {
    videoRef.value.currentTime = seconds
    currentPlaybackMs.value = Math.round(seconds * 1000)
    void videoRef.value.play()
    return
  }
  pendingSeek = { mediaId: citation.mediaId, seconds }
  if (activePreviewMediaId.value !== citation.mediaId) {
    activePreviewMediaId.value = citation.mediaId
  } else if (!playbackUrl.value && !playbackLoading.value) {
    void loadPlayback(citation.mediaId)
  }
}

function onComposerKeydown(event: KeyboardEvent) {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault()
    void handleSubmitQuestion()
  }
}

async function scrollChatToBottom() {
  await nextTick()
  if (chatScrollRef.value) {
    chatScrollRef.value.scrollTop = chatScrollRef.value.scrollHeight
  }
}

// Concise UI-01 labels & formatters
function mediaStatusLabel(status: StudyMemberMediaStatus): string {
  if (status === 'READY') return '可播放'
  if (status === 'PROBE_PENDING') return '处理中'
  if (status === 'DELETED') return '已删除'
  return '媒体失败'
}

function indexStatusLabel(status: StudyIndexStatus): string {
  if (status === 'READY') return '已索引'
  if (status === 'RUNNING') return '索引中'
  if (status === 'QUEUED') return '排队中'
  if (status === 'FAILED') return '索引失败'
  return '待索引'
}

function memberIndexLabel(member: StudyWorkspaceMember): string {
  if (member.indexStage === 'WAITING_TRANSCRIPT') {
    return member.transcriptPartsTotal
      ? `字幕转写 ${member.transcriptPartsDone ?? 0}/${member.transcriptPartsTotal}`
      : '等待字幕'
  }
  if (member.indexStage === 'TRANSCRIBING') return '正在转写字幕'
  if (member.indexStage === 'CHUNKING') return '正在整理字幕'
  if (member.indexStage === 'EMBEDDING' || member.indexStage === 'VERIFYING') return '正在建立索引'
  return indexStatusLabel(member.indexStatus)
}

function turnStatusLabel(turn: StudyTurn): string {
  if (turn.status === 'RUNNING') return turn.cancelRequested ? '取消中…' : '回答中'
  if (turn.status === 'COMPLETED') return '已完成'
  if (turn.status === 'CANCELLED') return '已取消'
  if (turn.status === 'UNKNOWN') return '状态待核对'
  return '失败'
}

function toolDisplayName(tool: string): string {
  if (tool === 'searchCourseSegments') return '检索课程字幕'
  if (tool === 'fetchNeighborContext') return '读取相邻字幕'
  return tool
}

function unavailableReasonLabel(reason: StudyCitationUnavailableReason | null): string {
  if (reason === 'REMOVED_FROM_WORKSPACE') return '已移出课程'
  if (reason === 'MEDIA_DELETED') return '原视频已删除'
  if (reason === 'MEDIA_NOT_READY') return '原视频不可播'
  return '不可跳转'
}

function shortModelName(model: string): string {
  const parts = model.split('/')
  return parts[parts.length - 1] || model
}

function formatClock(ms: number | null): string {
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

function formatTokens(value: number | null): string {
  if (value === null) return '—'
  if (value >= 1_000_000) return `${(value / 1_000_000).toFixed(2)}M`
  if (value >= 10_000) return `${(value / 1_000).toFixed(1)}k`
  return value.toLocaleString('zh-CN')
}

function formatShortTime(value: string): string {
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

function formatBytes(value: number): string {
  if (value < 1024 * 1024) return `${(value / 1024).toFixed(1)} KB`
  if (value < 1024 * 1024 * 1024) return `${(value / 1024 / 1024).toFixed(1)} MB`
  return `${(value / 1024 / 1024 / 1024).toFixed(2)} GB`
}
</script>

<template>
  <div class="agent-shell">
    <section v-if="workspacesError && workspaces.length === 0" class="gate-state error" role="alert">
      <h2>加载失败</h2>
      <p>{{ workspacesError }}</p>
      <button class="primary" type="button" @click="loadWorkspaces()">重试</button>
    </section>

    <section v-else-if="loadingWorkspaces && workspaces.length === 0" class="gate-state">
      <p>正在加载课程工作区…</p>
    </section>

    <div v-else ref="panesRef" :class="['agent-panes', { resizing: resizingSide }]">
      <!-- LEFT PANE: Course Workspaces, Threads & Usage -->
      <aside v-if="leftOpen" class="pane-left">
        <div class="pane-left-head">
          <button class="new-ws-btn" type="button" @click="openCreateWorkspaceModal">
            <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" aria-hidden="true">
              <path d="M12 5v14M5 12h14" />
            </svg>
            新建课程
          </button>

          <button
            v-if="localImportItems.length > 0"
            class="import-btn"
            type="button"
            :disabled="importingLocal"
            @click="handleImportLocalWorkspaces"
          >
            {{ importingLocal ? '导入中…' : `导入本地工作区 (${localImportItems.length})` }}
          </button>

          <p v-if="importNotice" class="import-feedback ok">{{ importNotice }}</p>
          <p v-if="importError" class="import-feedback error" role="alert">{{ importError }}</p>
        </div>

        <div class="ws-scroll">
          <div v-if="workspaces.length === 0" class="ws-empty">
            暂无课程
          </div>

          <div
            v-for="ws in workspaces"
            :key="ws.workspaceId"
            :class="['ws-group', { active: ws.workspaceId === activeWorkspaceId }]"
          >
            <div class="ws-row" @click="selectWorkspace(ws.workspaceId)">
              <div class="ws-row-main">
                <svg class="ws-folder-icon" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <path d="M2 5.5A2.5 2.5 0 0 1 4.5 3H9a3 3 0 0 1 3 3v14a2 2 0 0 0-2-2H4.5A2.5 2.5 0 0 1 2 15.5Z" />
                  <path d="M22 5.5A2.5 2.5 0 0 0 19.5 3H15a3 3 0 0 0-3 3v14a2 2 0 0 1 2-2h5.5a2.5 2.5 0 0 0 2.5-2.5Z" />
                </svg>
                <div class="ws-title-stack">
                  <span class="ws-name" :title="ws.name">{{ ws.name }}</span>
                  <span v-if="ws.category" class="ws-category">{{ ws.category }}</span>
                </div>
              </div>

              <div class="ws-row-meta">
                <span
                  class="ws-count mono"
                  :class="{
                    indexing: ws.indexingCount > 0,
                    failed: ws.failedIndexCount > 0 && ws.indexingCount === 0,
                  }"
                  :title="`已索引 ${ws.readyIndexCount} / ${ws.mediaCount}`"
                >{{ ws.readyIndexCount }}/{{ ws.mediaCount }}</span>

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
                  title="编辑课程"
                  aria-label="编辑课程"
                  @click.stop="openEditWorkspaceModal(ws)"
                >
                  <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
                    <path d="M12 20h9M16.5 3.5a2.12 2.12 0 0 1 3 3L7 19l-4 1 1-4Z" />
                  </svg>
                </button>
                <button
                  class="ws-icon-btn danger"
                  type="button"
                  title="归档课程"
                  aria-label="归档课程"
                  @click.stop="requestArchiveWorkspace(ws)"
                >
                  <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
                    <path d="M3 6h18M8 6V4h8v2M6 6l1 14h10l1-14" />
                  </svg>
                </button>
              </div>
            </div>

            <div v-if="ws.workspaceId === activeWorkspaceId" class="thread-list">
              <button
                type="button"
                class="thread-item new-thread-row"
                :class="{ active: !activeThreadId }"
                @click="startNewThread()"
              >
                <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" aria-hidden="true">
                  <path d="M12 5v14M5 12h14" />
                </svg>
                <span>新对话</span>
              </button>

              <p v-if="loadingWorkspaceDetail && activeThreads.length === 0" class="thread-loading">加载中…</p>

              <button
                v-for="th in activeThreads"
                :key="th.threadId"
                type="button"
                class="thread-item"
                :class="{ active: th.threadId === activeThreadId }"
                @click="wikiOpen = false; selectThread(th.threadId)"
              >
                <span :class="['thread-dot', { running: Boolean(th.activeTurnId) }]" aria-hidden="true"></span>
                <span class="thread-title" :title="th.title || '新对话'">{{ th.title || '新对话' }}</span>
                <span class="thread-time mono">{{ formatShortTime(th.updatedAt) }}</span>
              </button>
            </div>
          </div>
        </div>

        <!-- Compact Usage Summary -->
        <footer class="usage-card" aria-label="今日用量">
          <div class="usage-head">
            <span>今日用量</span>
            <button
              class="usage-refresh"
              type="button"
              :disabled="usageLoading"
              title="刷新用量"
              aria-label="刷新用量"
              @click="loadUsageSummary"
            >
              <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
                <path d="M21 12a9 9 0 1 1-2.64-6.36" />
                <polyline points="21 3 21 9 15 9" />
              </svg>
            </button>
          </div>

          <template v-if="usageSummary">
            <div class="usage-nums mono">
              <span>已用 {{ formatTokens(usageSummary.todayUsedTokens) }}</span>
              <span>剩余 {{ formatTokens(usageSummary.todayRemainingTokens) }}</span>
            </div>
            <div v-if="usageSummary.dailyTokenLimit > 0" class="usage-bar" aria-hidden="true">
              <span :style="{ width: `${usagePercent}%` }"></span>
            </div>
            <div
              v-if="usageSummary.todayEstimatedTokens > 0 || usageSummary.todayUnknownCalls > 0 || usageSummary.inFlightCalls > 0"
              class="usage-tags mono"
            >
              <span v-if="usageSummary.todayEstimatedTokens > 0">估算 {{ formatTokens(usageSummary.todayEstimatedTokens) }}</span>
              <span v-if="usageSummary.todayUnknownCalls > 0">待核对 {{ usageSummary.todayUnknownCalls }}</span>
              <span v-if="usageSummary.inFlightCalls > 0">进行中 {{ usageSummary.inFlightCalls }}/{{ usageSummary.maxConcurrentCalls }}</span>
            </div>
          </template>
          <p v-else class="usage-empty">{{ usageLoading ? '加载中…' : '暂无用量' }}</p>
        </footer>
      </aside>

      <!-- CENTER PANE: Dominant Video Stage & Course Strip -->
      <main class="pane-video-stage">
        <header class="center-bar">
          <div class="center-bar-left">
            <button
              class="bar-text-btn bar-toggle-btn"
              :class="{ active: leftOpen }"
              type="button"
              :title="leftOpen ? '收起课程栏' : '展开课程栏'"
              aria-label="切换课程栏"
              @click="leftOpen = !leftOpen"
            >
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true">
                <rect x="3" y="4" width="18" height="16" rx="2" />
                <path d="M9 4v16" />
              </svg>
              <span>课程栏</span>
            </button>

            <span v-if="activeWorkspaceDetail" class="stage-ws-name" :title="activeWorkspaceDetail.name">
              {{ activeWorkspaceDetail.name }}
            </span>
            <span v-if="activeWorkspaceDetail" class="stage-ws-count mono">
              {{ readyIndexCount }}/{{ workspaceMembers.length }} 已索引
            </span>
          </div>

          <div class="center-bar-right">
            <div v-if="legacyLinks.length > 0" ref="legacyPopoverRef" class="legacy-wrap">
              <button
                class="bar-text-btn"
                type="button"
                :aria-expanded="legacyPopoverOpen"
                @click="legacyPopoverOpen = !legacyPopoverOpen"
              >
                历史报告 ({{ legacyLinks.length }})
              </button>
              <div v-if="legacyPopoverOpen" class="legacy-popover">
                <RouterLink
                  v-for="link in legacyLinks"
                  :key="link.analysisId"
                  class="legacy-item"
                  :to="{ name: 'analysis', query: { analysisId: link.analysisId, mediaId: link.mediaId } }"
                  @click="legacyPopoverOpen = false"
                >
                  <span class="legacy-goal" :title="link.goal">{{ link.goal }}</span>
                  <span class="legacy-meta mono">{{ formatShortTime(link.createdAt) }}</span>
                </RouterLink>
              </div>
            </div>

            <button
              class="bar-text-btn bar-toggle-btn"
              :class="{ active: rightOpen }"
              type="button"
              :title="rightOpen ? '收起问答侧栏' : '展开问答侧栏'"
              aria-label="切换问答侧栏"
              @click="rightOpen = !rightOpen"
            >
              <span>{{ rightOpen ? '收起侧栏' : '问答 / 笔记' }}</span>
            </button>
          </div>
        </header>

        <div class="stage-body">
          <div v-if="!activeWorkspaceDetail && !loadingWorkspaceDetail" class="stage-empty-card">
            <div class="welcome-mark" aria-hidden="true">
              <svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8">
                <path d="M2 5.5A2.5 2.5 0 0 1 4.5 3H9a3 3 0 0 1 3 3v14a2 2 0 0 0-2-2H4.5A2.5 2.5 0 0 1 2 15.5Z" />
                <path d="M22 5.5A2.5 2.5 0 0 0 19.5 3H15a3 3 0 0 0-3 3v14a2 2 0 0 1 2-2h5.5a2.5 2.5 0 0 0 2.5-2.5Z" />
              </svg>
            </div>
            <h2>暂无课程工作区</h2>
            <div class="empty-actions">
              <button class="primary" type="button" @click="openCreateWorkspaceModal">新建课程</button>
              <button
                v-if="localImportItems.length > 0"
                class="btn-ghost"
                type="button"
                :disabled="importingLocal"
                @click="handleImportLocalWorkspaces"
              >导入本地工作区</button>
            </div>
          </div>

          <template v-else>
            <div class="stage-video-head">
              <div class="stage-video-title-wrap">
                <h1 class="stage-video-title" :title="activePreviewMember?.displayName">
                  {{ activePreviewMember?.displayName || '选择课程视频' }}
                </h1>
                <span v-if="activePreviewMember" class="mono stage-video-clock">
                  {{ formatClock(currentPlaybackMs) }} / {{ formatClock(activePreviewMember.durationMs) }}
                </span>
              </div>

              <button
                type="button"
                class="ask-frame-btn"
                :disabled="!activeWorkspaceDetail || !activePreviewMember"
                @click="askCurrentFrame"
              >
                <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z" />
                </svg>
                <span>就当前画面提问</span>
              </button>
            </div>

            <div class="player-wrap stage-player">
              <video
                v-if="playbackUrl"
                ref="videoRef"
                class="preview-video"
                :src="playbackUrl"
                controls
                playsinline
                @playing="onPlaybackStarted"
                @loadedmetadata="onVideoMetadataLoaded"
                @timeupdate="onVideoTimeUpdate"
                @error="handlePlaybackError"
              ></video>
              <div v-else class="preview-empty">
                {{ playbackLoading ? '视频加载中…' : playbackError || '选择课程视频预览' }}
              </div>
            </div>

            <section v-if="activeWorkspaceDetail" class="stage-media-section">
              <div class="right-section-head">
                <span>课程视频 ({{ workspaceMembers.length }})</span>
                <button
                  class="text-link-btn"
                  type="button"
                  @click="openEditWorkspaceModal()"
                >+ 管理视频</button>
              </div>

              <p v-if="workspaceMembers.length === 0" class="right-empty">暂无视频</p>

              <ul v-else class="stage-media-grid">
                <li
                  v-for="m in workspaceMembers"
                  :key="m.mediaId"
                  :class="['right-media-card', { active: m.mediaId === activePreviewMediaId }]"
                >
                  <button
                    type="button"
                    class="right-media-main"
                    @click="selectPreviewMedia(m.mediaId)"
                  >
                    <div class="right-media-top">
                      <span class="right-media-name" :title="m.displayName">{{ m.displayName }}</span>
                      <span class="mono right-media-meta">{{ formatClock(m.durationMs) }}</span>
                    </div>
                    <div class="right-media-badges">
                      <span :class="['mini-tag', 'media', m.mediaStatus.toLowerCase()]">
                        {{ mediaStatusLabel(m.mediaStatus) }}
                      </span>
                      <span :class="['mini-tag', 'idx', m.indexStatus.toLowerCase()]">
                        {{ memberIndexLabel(m) }}
                      </span>
                      <span
                        v-if="m.indexStatus === 'READY' && m.chunkCount > 0"
                        class="right-chunk-count mono"
                      >{{ m.chunkCount }} 片段</span>
                      <span
                        v-if="m.indexStatus === 'READY' && m.transcriptGranularity === 'COARSE'"
                        class="mini-tag coarse"
                      >粗粒度字幕</span>
                    </div>
                  </button>

                  <p v-if="m.indexStatus === 'FAILED' && m.failureMessage" class="right-media-err">
                    {{ m.failureMessage }}
                  </p>

                  <div v-if="m.mediaStatus === 'READY'" class="right-media-ops">
                    <button
                      v-if="m.indexStatus === 'FAILED' || m.indexStatus === 'NONE'"
                      type="button"
                      class="right-op-btn"
                      :disabled="indexingMediaIds.includes(m.mediaId)"
                      @click="handleIndexAction(m, false)"
                    >{{ indexingMediaIds.includes(m.mediaId) ? '提交中…' : m.indexStatus === 'FAILED' ? '重试索引' : '开始索引' }}</button>
                    <button
                      v-else-if="m.indexStatus === 'READY'"
                      type="button"
                      class="right-op-btn"
                      :disabled="indexingMediaIds.includes(m.mediaId)"
                      @click="handleIndexAction(m, true)"
                    >{{ indexingMediaIds.includes(m.mediaId) ? '提交中…' : '重建索引' }}</button>
                  </div>
                </li>
              </ul>
            </section>
          </template>
        </div>
      </main>

      <div
        v-if="rightOpen"
        class="pane-divider"
        role="separator"
        aria-orientation="vertical"
        aria-label="调整侧边栏宽度"
        title="左右拖动调整宽度"
        @pointerdown="startSideResize"
      ></div>

      <!-- RIGHT PANE: Study Side Panel (Q&A / Wiki / Notes / Quiz) -->
      <aside v-if="rightOpen" class="pane-study-side" :style="sidePaneStyle">
        <header class="side-bar-head">
          <div v-if="activeWorkspaceDetail" class="workspace-tabs" role="tablist" aria-label="课程视图">
            <button type="button" role="tab" class="bar-text-btn" :aria-selected="activeTab === 'chat'"
              :class="{ active: activeTab === 'chat' }" @click="setTab('chat')">问答</button>
            <button type="button" role="tab" class="bar-text-btn" :aria-selected="activeTab === 'wiki'"
              :class="{ active: activeTab === 'wiki' }" @click="setTab('wiki')">Wiki</button>
            <button type="button" role="tab" class="bar-text-btn" :aria-selected="activeTab === 'notes'"
              :class="{ active: activeTab === 'notes' }" @click="setTab('notes')">笔记</button>
            <button type="button" role="tab" class="bar-text-btn" :aria-selected="activeTab === 'quiz'"
              :class="{ active: activeTab === 'quiz' }" @click="setTab('quiz')">自测</button>
          </div>
          <span v-else class="right-title">学习助手</span>

          <button
            v-if="activeWorkspaceDetail && activeThreadId && activeTab === 'chat'"
            class="bar-text-btn"
            type="button"
            @click="startNewThread()"
          >
            + 新对话
          </button>
        </header>

        <!-- Conversation Feed -->
        <div ref="chatScrollRef" class="chat-feed">
          <div class="chat-column">
            <p v-if="errorMessage" class="auth-message auth-field-error" role="alert">{{ errorMessage }}</p>

            <!-- No Workspace Empty State -->
            <StudyWikiPanel v-if="activeTab === 'wiki' && activeWorkspaceDetail" :key="`wiki-${activeWorkspaceDetail.workspaceId}`"
              :workspace-id="activeWorkspaceDetail.workspaceId" :members="activeWorkspaceDetail.members" :seed="wikiSeed"
              @seed-used="wikiSeed = undefined" @seek="seekCitation" @add-to-notes="onWikiAddToNotes" />
            <StudyNotesPanel v-else-if="activeTab === 'notes' && activeWorkspaceDetail" :key="`notes-${activeWorkspaceDetail.workspaceId}`"
              :workspace-id="activeWorkspaceDetail.workspaceId" :seed="noteSeed"
              @seed-used="noteSeed = undefined" @seek="seekCitation" />
            <StudyQuizPanel v-else-if="activeTab === 'quiz' && activeWorkspaceDetail" :key="`quiz-${activeWorkspaceDetail.workspaceId}`"
              :workspace-id="activeWorkspaceDetail.workspaceId" :members="activeWorkspaceDetail.members"
              @seek="seekCitation" />
            <div v-else-if="!activeWorkspaceDetail && !loadingWorkspaceDetail" class="chat-welcome">
              <div class="welcome-mark" aria-hidden="true">
                <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8">
                  <path d="M2 5.5A2.5 2.5 0 0 1 4.5 3H9a3 3 0 0 1 3 3v14a2 2 0 0 0-2-2H4.5A2.5 2.5 0 0 1 2 15.5Z" />
                  <path d="M22 5.5A2.5 2.5 0 0 0 19.5 3H15a3 3 0 0 0-3 3v14a2 2 0 0 1 2-2h5.5a2.5 2.5 0 0 0 2.5-2.5Z" />
                </svg>
              </div>
              <h2>暂无课程工作区</h2>
              <div class="empty-actions">
                <button class="primary" type="button" @click="openCreateWorkspaceModal">新建课程</button>
                <button
                  v-if="localImportItems.length > 0"
                  class="btn-ghost"
                  type="button"
                  :disabled="importingLocal"
                  @click="handleImportLocalWorkspaces"
                >导入本地工作区</button>
              </div>
            </div>

            <!-- Loading Thread -->
            <div v-else-if="loadingThread && displayTurns.length === 0" class="chat-welcome">
              <span class="spinner" aria-hidden="true"></span>
              <p class="welcome-sub">正在加载对话…</p>
            </div>

            <!-- Empty Draft Thread Welcome -->
            <div v-else-if="displayTurns.length === 0" class="chat-welcome">
              <div class="welcome-mark" aria-hidden="true">
                <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8">
                  <path d="M2 5.5A2.5 2.5 0 0 1 4.5 3H9a3 3 0 0 1 3 3v14a2 2 0 0 0-2-2H4.5A2.5 2.5 0 0 1 2 15.5Z" />
                  <path d="M22 5.5A2.5 2.5 0 0 0 19.5 3H15a3 3 0 0 0-3 3v14a2 2 0 0 1 2-2h5.5a2.5 2.5 0 0 0 2.5-2.5Z" />
                </svg>
              </div>
              <h2>{{ activeWorkspaceDetail?.name || activeWorkspaceSummary?.name || '学习工作台' }}</h2>
              <div class="welcome-chips mono">
                <span v-if="activeWorkspaceDetail?.category">{{ activeWorkspaceDetail.category }} · </span>
                <span>{{ workspaceMembers.length }} 个视频 · 已索引 {{ readyIndexCount }}</span>
              </div>

              <div class="prompt-grid">
                <button
                  v-for="prompt in QUICK_PROMPTS"
                  :key="prompt"
                  type="button"
                  class="prompt-card"
                  :disabled="isBusyAsking"
                  @click="handleSubmitQuestion(prompt)"
                >
                  <span>{{ prompt }}</span>
                  <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
                    <path d="M5 12h14M13 5l7 7-7 7" />
                  </svg>
                </button>
              </div>
            </div>

            <!-- Conversation Turns -->
            <template v-else>
              <template v-for="(turn, tIdx) in displayTurns" :key="turn.turnId || `draft-${tIdx}`">
                <div class="turn-user">
                  <div class="user-bubble">
                    <span
                      v-if="turn.scopeMediaIds.length === 1"
                      class="scope-tag"
                    >@{{ workspaceMemberMap.get(turn.scopeMediaIds[0] || '')?.displayName || turn.scopeMediaIds[0] }}</span>
                    {{ turn.question }}
                  </div>
                </div>

                <div class="turn-agent">
                  <div class="agent-head">
                    <span class="agent-badge mono">{{ shortModelName(turn.model) }}</span>
                    <span :class="['status-pill', turn.status.toLowerCase()]">
                      <i class="dot" aria-hidden="true"></i>
                      {{ turnStatusLabel(turn) }}
                    </span>
                    <span
                      v-if="turn.evidenceStatus === 'INSUFFICIENT' && turn.status === 'COMPLETED'"
                      class="evidence-warn-pill"
                    >证据不足</span>
                    <button v-if="turn.status === 'COMPLETED' && turn.turnId && turn.answer && turn.citations.some(c => c.clickable)"
                      type="button" class="turn-action-btn" @click="saveAnswer(turn)">保存为卡片</button>
                    <button v-if="turn.status === 'COMPLETED' && turn.turnId && turn.answer"
                      type="button" class="turn-action-btn" @click="addAnswerToNotes(turn)">加入笔记</button>

                    <button
                      v-if="turn.status === 'RUNNING' && turn.turnId"
                      type="button"
                      class="turn-action-btn danger"
                      :disabled="turn.cancelRequested || cancellingTurnId === turn.turnId"
                      @click="handleCancelTurn(turn.turnId)"
                    >{{ turn.cancelRequested ? '取消中…' : '取消' }}</button>

                    <button
                      v-if="turn.status === 'UNKNOWN' && turn.turnId"
                      type="button"
                      class="turn-action-btn"
                      :disabled="refreshingTurnId === turn.turnId"
                      @click="handleRefreshTurn(turn.turnId)"
                    >{{ refreshingTurnId === turn.turnId ? '刷新中…' : '刷新状态' }}</button>
                  </div>

                  <article class="answer-card">
                    <!-- Collapsible Tool Steps -->
                    <details
                      v-if="turn.toolSteps.length > 0"
                      class="tool-steps"
                      :open="turn.status === 'RUNNING'"
                    >
                      <summary class="tool-steps-summary">
                        <span>检索步骤 ({{ turn.toolSteps.length }})</span>
                      </summary>
                      <ul class="tool-steps-list">
                        <li v-for="step in turn.toolSteps" :key="step.stepId" class="tool-step-row">
                          <span :class="['step-dot', step.status.toLowerCase()]" aria-hidden="true"></span>
                          <span class="step-name">{{ toolDisplayName(step.tool) }}</span>
                          <span v-if="step.summary" class="step-summary">{{ step.summary }}</span>
                          <span class="step-meta mono">
                            <template v-if="step.hitCount !== null">{{ step.hitCount }} 条命中</template>
                            <template v-if="step.hitCount !== null && step.durationMs !== null"> · </template>
                            <template v-if="step.durationMs !== null">{{ step.durationMs }}ms</template>
                          </span>
                        </li>
                      </ul>
                    </details>

                    <!-- Running placeholder before first token -->
                    <div
                      v-if="turn.status === 'RUNNING' && !turn.answer"
                      class="report-running"
                    >
                      <span class="spinner" aria-hidden="true"></span>
                      <span>{{ turn.cancelRequested ? '正在取消…' : '正在检索课程内容并生成回答…' }}</span>
                    </div>

                    <!-- Streaming or Completed Answer Text -->
                    <p v-if="turn.answer" class="answer-text">{{ turn.answer }}</p>

                    <!-- Failure Message -->
                    <div
                      v-if="(turn.status === 'FAILED' || turn.status === 'UNKNOWN') && turn.failureMessage"
                      class="report-failed"
                      role="alert"
                    >
                      <p>{{ turn.failureMessage }}</p>
                    </div>

                    <!-- Citations -->
                    <section v-if="turn.citations.length > 0" class="citations-section">
                      <h3>引用 ({{ turn.citations.length }})</h3>
                      <div class="evidence-list">
                        <button
                          v-for="cit in turn.citations"
                          :key="cit.citationId"
                          type="button"
                          :class="['evidence-item', { disabled: !cit.clickable }]"
                          :disabled="!cit.clickable"
                          @click="seekCitation(cit)"
                        >
                          <div class="citation-top">
                            <span class="evidence-time mono">
                              {{ formatClock(cit.focus?.startMs ?? cit.startMs) }}<template v-if="!cit.focus && cit.endMs > cit.startMs">–{{ formatClock(cit.endMs) }}</template>
                            </span>
                            <span class="citation-media" :title="cit.mediaTitle">{{ cit.mediaTitle }}</span>
                            <span v-if="cit.granularity === 'COARSE'" class="citation-tag coarse">粗粒度</span>
                            <span v-else-if="cit.granularity === 'CHUNK'" class="citation-tag coarse">原分块</span>
                            <span v-else-if="!cit.focus && cit.endMs - cit.startMs >= 6000" class="citation-tag coarse" title="播放字幕段开头">字幕段</span>
                            <span v-if="!cit.clickable" class="citation-tag unavailable">
                              {{ unavailableReasonLabel(cit.unavailableReason) }}
                            </span>
                          </div>
                          <span class="evidence-quote">{{ cit.focus?.quote ?? cit.quote }}</span>
                        </button>
                      </div>
                    </section>

                    <!-- Turn Usage Footer -->
                    <footer v-if="turn.usage" class="turn-usage mono">
                      <template v-if="turn.usage.totalTokens !== null">
                        {{ formatTokens(turn.usage.totalTokens) }} tokens
                        <template v-if="turn.usage.usageSource === 'ESTIMATED'">（估算）</template>
                        <template v-else-if="turn.usage.usageSource === 'UNKNOWN'">（待核对）</template>
                      </template>
                      <template v-else-if="turn.usage.usageSource === 'UNKNOWN'">用量待核对</template>
                    </footer>
                  </article>
                </div>
              </template>
            </template>
          </div>
        </div>

        <!-- Bottom Composer Dock -->
        <div v-if="activeTab === 'chat'" class="composer-dock">
          <div class="composer-box">
            <textarea
              ref="composerInputRef"
              v-model="composerText"
              class="composer-input"
              rows="2"
              maxlength="2000"
              :disabled="!activeWorkspaceDetail || isBusyAsking"
              :placeholder="
                !activeWorkspaceDetail
                  ? '请先新建或选择一个课程'
                  : isBusyAsking
                    ? '回答生成中…'
                    : `向「${activeWorkspaceDetail.name}」提问…`
              "
              @keydown="onComposerKeydown"
            ></textarea>

            <div class="composer-bar">
              <div class="composer-left">
                <StudioSelect
                  v-model="selectedModel"
                  :options="modelOptions"
                  aria-label="选择模型"
                  placement="up"
                  size="sm"
                  :disabled="!activeWorkspaceDetail || isBusyAsking"
                />

                <StudioSelect
                  v-if="scopeCandidates.length > 1"
                  v-model="askScope"
                  :options="scopeOptions"
                  aria-label="选择视频范围"
                  placement="up"
                  size="sm"
                  :disabled="!activeWorkspaceDetail || isBusyAsking"
                />
              </div>

              <div class="composer-right">
                <button
                  v-if="activeRunningTurn && activeRunningTurn.turnId"
                  class="btn-danger send-btn"
                  type="button"
                  :disabled="activeRunningTurn.cancelRequested || cancellingTurnId === activeRunningTurn.turnId"
                  @click="handleCancelTurn(activeRunningTurn.turnId)"
                >
                  {{ activeRunningTurn.cancelRequested ? '取消中…' : '取消' }}
                </button>

                <button
                  class="primary send-btn"
                  type="button"
                  :disabled="!activeWorkspaceDetail || !composerText.trim() || isBusyAsking"
                  @click="handleSubmitQuestion()"
                >
                  {{ isBusyAsking ? '回答中…' : '发送' }}
                </button>
              </div>
            </div>
          </div>
        </div>
      </aside>
    </div>

    <!-- Create / Edit Course Workspace Modal -->
    <Teleport to="body">
      <Transition name="ws-modal">
        <div
          v-if="modalOpen"
          class="ws-modal-backdrop"
          @click.self="!modalSaving && (modalOpen = false)"
        >
          <section class="ws-modal" role="dialog" aria-modal="true" aria-labelledby="study-ws-modal-title">
            <header class="ws-modal-head">
              <h2 id="study-ws-modal-title">{{ modalMode === 'create' ? '新建课程' : '编辑课程' }}</h2>
              <button
                class="btn-ghost modal-close"
                type="button"
                aria-label="关闭"
                :disabled="modalSaving"
                @click="modalOpen = false"
              >
                <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
                  <path d="M18 6 6 18M6 6l12 12" />
                </svg>
              </button>
            </header>

            <div class="ws-modal-row">
              <div class="ws-modal-field">
                <label for="study-ws-name">课程名称</label>
                <input
                  id="study-ws-name"
                  v-model="modalName"
                  type="text"
                  maxlength="80"
                  :disabled="modalSaving"
                  placeholder="例如：数据结构与算法"
                >
              </div>
              <div class="ws-modal-field">
                <label for="study-ws-category">分类（可选）</label>
                <input
                  id="study-ws-category"
                  v-model="modalCategory"
                  type="text"
                  maxlength="40"
                  :disabled="modalSaving"
                  placeholder="例如：计算机"
                >
              </div>
            </div>

            <!-- Selected Order List -->
            <div v-if="modalPickedIds.length > 0" class="selected-order-box">
              <div class="selected-order-head">
                <span>已选顺序</span>
                <span class="mono picker-count">{{ modalPickedIds.length }} 项</span>
              </div>
              <ol class="selected-order-list">
                <li v-for="(id, idx) in modalPickedIds" :key="id" class="order-row">
                  <span class="order-num mono">{{ idx + 1 }}</span>
                  <span class="order-name" :title="pickedMediaLabel(id)">{{ pickedMediaLabel(id) }}</span>
                  <div class="order-btns">
                    <button
                      type="button"
                      class="order-btn"
                      title="上移"
                      aria-label="上移"
                      :disabled="idx === 0 || modalSaving"
                      @click="movePickedMedia(idx, -1)"
                    >↑</button>
                    <button
                      type="button"
                      class="order-btn"
                      title="下移"
                      aria-label="下移"
                      :disabled="idx === modalPickedIds.length - 1 || modalSaving"
                      @click="movePickedMedia(idx, 1)"
                    >↓</button>
                    <button
                      type="button"
                      class="order-btn danger"
                      title="移除"
                      aria-label="移除"
                      :disabled="modalSaving"
                      @click="togglePickedMedia(id)"
                    >×</button>
                  </div>
                </li>
              </ol>
            </div>

            <!-- Media Library Picker -->
            <div class="ws-modal-picker">
              <div class="picker-top">
                <input
                  v-model="modalSearch"
                  type="search"
                  class="picker-search"
                  placeholder="搜索素材库视频…"
                  aria-label="搜索素材库视频"
                >
              </div>

              <p v-if="libraryMediaError" class="auth-field-error" role="alert">{{ libraryMediaError }}</p>
              <p v-else-if="loadingLibraryMedia && libraryMedia.length === 0" class="picker-empty">加载素材中…</p>

              <ul v-else class="picker-list">
                <li v-for="m in filteredModalMedia" :key="m.mediaId">
                  <button
                    type="button"
                    :class="['picker-row', { selected: modalPickedIds.includes(m.mediaId) }]"
                    :disabled="modalSaving"
                    @click="togglePickedMedia(m.mediaId)"
                  >
                    <span class="picker-check" aria-hidden="true">
                      <svg v-if="modalPickedIds.includes(m.mediaId)" width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="3">
                        <polyline points="20 6 9 17 4 12" />
                      </svg>
                    </span>
                    <span class="picker-row-name">{{ m.displayName }}</span>
                    <span :class="['mini-tag', 'media', m.status.toLowerCase()]">
                      {{ m.status === 'READY' ? '可播放' : m.status === 'PROBE_PENDING' ? '处理中' : '失败' }}
                    </span>
                    <span class="mono picker-row-meta">{{ formatClock(m.durationMs) }} · {{ formatBytes(m.sizeBytes) }}</span>
                  </button>
                </li>
                <li v-if="filteredModalMedia.length === 0" class="picker-empty">没有匹配的素材</li>
              </ul>
            </div>

            <p v-if="modalError" class="auth-field-error" role="alert">{{ modalError }}</p>

            <footer class="ws-modal-foot">
              <button class="btn-ghost" type="button" :disabled="modalSaving" @click="modalOpen = false">取消</button>
              <button
                class="primary"
                type="button"
                :disabled="modalSaving || modalPickedIds.length === 0"
                @click="confirmWorkspaceModal"
              >{{ modalSaving ? '保存中…' : modalMode === 'create' ? '创建课程' : '保存' }}</button>
            </footer>
          </section>
        </div>
      </Transition>
    </Teleport>

    <!-- Archive Confirmation -->
    <ConfirmDialog
      :open="archiveDialogOpen"
      title="归档课程"
      :message="`确定归档「${archiveTarget?.name || ''}」？源素材仍保留在素材库。`"
      confirm-label="归档"
      danger
      :loading="archiveBusy"
      :error="archiveError"
      @cancel="cancelArchiveWorkspace"
      @confirm="confirmArchiveWorkspace"
    />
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

.agent-panes {
  display: flex;
  flex: 1;
  min-width: 0;
  min-height: 0;
  width: 100%;
}

.agent-panes.resizing {
  cursor: col-resize;
  user-select: none;
}

/* ======================== Left Pane ======================== */
.pane-left {
  display: flex;
  width: 288px;
  flex: 0 0 288px;
  flex-direction: column;
  min-height: 0;
  border-right: 1px solid var(--line);
  background: var(--rail);
}

.pane-left-head {
  display: grid;
  gap: 8px;
  padding: 12px;
  border-bottom: 1px solid var(--line);
}

.new-ws-btn {
  display: flex;
  width: 100%;
  height: 38px;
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

.import-btn {
  width: 100%;
  height: 36px;
  padding: 0 10px;
  border: 1px dashed var(--amber-line);
  border-radius: 8px;
  background: var(--amber-soft);
  color: var(--amber);
  font-size: var(--fs-meta);
  font-weight: 560;
  cursor: pointer;
  transition: filter 140ms ease;
}

.import-btn:hover:not(:disabled) {
  filter: brightness(1.08);
}

.import-btn:disabled {
  opacity: 0.6;
  cursor: wait;
}

.import-feedback {
  margin: 0;
  font-size: var(--fs-micro);
  line-height: 1.45;
}

.import-feedback.ok {
  color: var(--ok);
}

.import-feedback.error {
  color: var(--error);
}

.ws-scroll {
  flex: 1;
  overflow-y: auto;
  padding: 10px 8px 12px;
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

.ws-title-stack {
  display: grid;
  min-width: 0;
  gap: 1px;
}

.ws-name {
  overflow: hidden;
  font-size: var(--fs-ui);
  font-weight: 580;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ws-category {
  overflow: hidden;
  color: var(--muted);
  font-size: var(--fs-micro);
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

.ws-count.indexing {
  background: var(--amber-soft);
  color: var(--amber);
}

.ws-count.failed {
  background: var(--error-soft);
  color: var(--error);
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

/* Usage Footer */
.usage-card {
  display: grid;
  gap: 6px;
  padding: 10px 12px;
  border-top: 1px solid var(--line);
  background: var(--panel);
}

.usage-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  color: var(--text-secondary);
  font-size: var(--fs-micro);
  font-weight: 600;
}

.usage-refresh {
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

.usage-refresh:hover:not(:disabled) {
  background: var(--hover);
  color: var(--text);
}

.usage-nums {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  color: var(--text);
  font-size: var(--fs-micro);
}

.usage-bar {
  height: 4px;
  overflow: hidden;
  border-radius: 999px;
  background: var(--inset);
}

.usage-bar span {
  display: block;
  height: 100%;
  border-radius: inherit;
  background: var(--amber);
  transition: width 200ms ease;
}

.usage-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  color: var(--muted);
  font-size: var(--fs-micro);
}

.usage-empty {
  margin: 0;
  color: var(--muted);
  font-size: var(--fs-micro);
}

/* ======================== Center Video Stage ======================== */
.pane-video-stage {
  display: flex;
  flex: 1;
  min-width: 0;
  min-height: 0;
  flex-direction: column;
  background: var(--bg);
}

.center-bar {
  display: flex;
  min-height: 52px;
  flex-shrink: 0;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 6px 16px;
  border-bottom: 1px solid var(--line);
  background: var(--bg);
}

.bar-toggle-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.stage-ws-name {
  overflow: hidden;
  font-size: var(--fs-ui);
  font-weight: 620;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.stage-ws-count {
  flex: 0 0 auto;
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--inset);
  color: var(--text-secondary);
  font-size: var(--fs-micro);
}

.stage-body {
  display: flex;
  flex: 1;
  min-height: 0;
  flex-direction: column;
  gap: 16px;
  overflow-y: auto;
  padding: 18px 22px 24px;
}

.stage-empty-card {
  display: flex;
  flex: 1;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  text-align: center;
  padding: 40px 20px;
}

.stage-empty-card h2 {
  margin: 0;
  font-size: var(--fs-title);
  font-weight: 630;
}

.stage-video-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.stage-video-title-wrap {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 10px;
  min-width: 0;
}

.stage-video-title {
  margin: 0;
  overflow: hidden;
  font-size: var(--fs-title);
  font-weight: 640;
  letter-spacing: -0.02em;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.stage-video-clock {
  color: var(--text-secondary);
  font-size: var(--fs-meta);
}

.ask-frame-btn {
  display: inline-flex;
  height: 40px;
  flex: 0 0 auto;
  align-items: center;
  gap: 7px;
  padding: 0 15px;
  border: 1px solid var(--amber-line);
  border-radius: 9px;
  background: var(--amber);
  color: #140e04;
  font-size: var(--fs-meta);
  font-weight: 650;
  cursor: pointer;
  transition: filter 140ms ease, transform 120ms ease;
}

.ask-frame-btn:hover:not(:disabled) {
  filter: brightness(1.06);
}

.ask-frame-btn:active:not(:disabled) {
  transform: scale(0.98);
}

.ask-frame-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.stage-player {
  flex-shrink: 0;
  width: 100%;
  box-shadow: var(--shadow-card);
}

.stage-player .preview-video,
.stage-player .preview-empty {
  max-height: calc(100dvh - 280px);
}

.stage-media-section {
  display: grid;
  gap: 10px;
}

.stage-media-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(230px, 1fr));
  gap: 10px;
  margin: 0;
  padding: 0;
  list-style: none;
}

/* ======================== Resizable Divider ======================== */
.pane-divider {
  position: relative;
  width: 8px;
  flex: 0 0 8px;
  cursor: col-resize;
  background: transparent;
  transition: background-color 140ms ease;
}

.pane-divider::before {
  content: '';
  position: absolute;
  top: 50%;
  left: 50%;
  width: 2px;
  height: 40px;
  transform: translate(-50%, -50%);
  border-radius: 999px;
  background: var(--line-strong);
  transition: background-color 140ms ease, height 140ms ease;
}

.pane-divider:hover::before,
.agent-panes.resizing .pane-divider::before {
  height: 72px;
  background: var(--amber);
}

/* ======================== Right Study Side Panel ======================== */
.pane-study-side {
  display: flex;
  width: var(--side-width, 460px);
  flex: 0 0 var(--side-width, 460px);
  min-width: 340px;
  max-width: 680px;
  min-height: 0;
  flex-direction: column;
  border-left: 1px solid var(--line);
  background: var(--rail);
}

.side-bar-head {
  display: flex;
  min-height: 52px;
  flex-shrink: 0;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 6px 12px;
  border-bottom: 1px solid var(--line);
  background: var(--rail);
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
  height: 36px;
  padding: 0 11px;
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

.workspace-tabs {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.bar-text-btn.active {
  border-color: var(--amber);
  background: var(--hover);
  color: var(--text);
  font-weight: 620;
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

.course-chip {
  display: inline-flex;
  height: 30px;
  flex: 0 0 auto;
  align-items: center;
  gap: 4px;
  padding: 0 6px 0 8px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--panel);
  transition: border-color 140ms ease, background-color 140ms ease;
}

.course-chip:hover {
  border-color: var(--line-strong);
}

.course-chip.active {
  border-color: var(--amber-line);
  background: var(--amber-soft);
}

.course-chip-main {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--text);
  font-size: var(--fs-meta);
  cursor: pointer;
}

.course-chip-name {
  max-width: 140px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mini-tag {
  display: inline-flex;
  align-items: center;
  padding: 1px 5px;
  border-radius: 4px;
  font-size: var(--fs-micro);
  font-weight: 560;
  white-space: nowrap;
}

.mini-tag.media.ready {
  background: var(--ok-soft);
  color: var(--ok);
}

.mini-tag.media.probe_pending {
  background: var(--amber-soft);
  color: var(--amber);
}

.mini-tag.media.failed,
.mini-tag.media.deleted {
  background: var(--error-soft);
  color: var(--error);
}

.mini-tag.idx.ready {
  background: var(--ok-soft);
  color: var(--ok);
}

.mini-tag.idx.queued,
.mini-tag.idx.running {
  background: var(--amber-soft);
  color: var(--amber);
}

.mini-tag.idx.failed {
  background: var(--error-soft);
  color: var(--error);
}

.mini-tag.idx.none {
  background: var(--inset);
  color: var(--muted);
}

.mini-tag.coarse {
  background: var(--amber-soft);
  color: var(--amber);
}

.chip-action {
  height: 26px;
  padding: 0 8px;
  border: 1px solid var(--amber-line);
  border-radius: 5px;
  background: var(--amber-soft);
  color: var(--amber);
  font-size: var(--fs-micro);
  font-weight: 600;
  white-space: nowrap;
  cursor: pointer;
}

.chip-action.subtle {
  border-color: var(--line);
  background: transparent;
  color: var(--muted);
}

.chip-action.subtle:hover:not(:disabled) {
  border-color: var(--line-strong);
  color: var(--text);
}

.chip-action:disabled {
  opacity: 0.5;
  cursor: wait;
}

.media-chip.add-chip {
  display: inline-flex;
  height: 30px;
  flex: 0 0 auto;
  align-items: center;
  padding: 0 9px;
  border: 1px dashed var(--line);
  border-radius: 8px;
  background: transparent;
  color: var(--muted);
  font-size: var(--fs-meta);
  cursor: pointer;
}

.media-chip.add-chip:hover {
  border-color: var(--amber-line);
  color: var(--amber);
}

/* Legacy Reports Popover */
.legacy-wrap {
  position: relative;
}

.legacy-popover {
  position: absolute;
  top: calc(100% + 6px);
  right: 0;
  z-index: 45;
  display: grid;
  gap: 4px;
  width: 280px;
  max-height: 280px;
  overflow-y: auto;
  padding: 6px;
  border: 1px solid var(--line-strong);
  border-radius: 11px;
  background: var(--elevated);
  box-shadow: var(--shadow-popover);
}

.legacy-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 7px 9px;
  border-radius: 7px;
  color: var(--text-secondary);
  font-size: var(--fs-meta);
  transition: background-color 130ms ease, color 130ms ease;
}

.legacy-item:hover {
  background: var(--hover);
  color: var(--text);
}

.legacy-goal {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.legacy-meta {
  flex: 0 0 auto;
  color: var(--muted);
  font-size: var(--fs-micro);
}

/* Chat Feed */
.chat-feed {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 16px 16px 12px;
}

.chat-column {
  display: flex;
  flex-direction: column;
  gap: 16px;
  width: 100%;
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
  color: var(--amber);
}

.chat-welcome h2 {
  margin: 0;
  font-size: var(--fs-title);
  font-weight: 630;
  letter-spacing: -0.025em;
}

.welcome-chips,
.welcome-sub {
  margin-top: 8px;
  color: var(--muted);
  font-size: var(--fs-meta);
}

.empty-actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: 10px;
  margin-top: 18px;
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
  flex-wrap: wrap;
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

.status-pill.completed {
  background: var(--ok-soft);
  color: var(--ok);
}

.status-pill.failed {
  background: var(--error-soft);
  color: var(--error);
}

.status-pill.cancelled {
  background: var(--inset);
  color: var(--muted);
}

.evidence-warn-pill {
  padding: 2px 8px;
  border: 1px solid var(--amber-line);
  border-radius: 999px;
  background: var(--amber-soft);
  color: var(--amber);
  font-size: var(--fs-micro);
  font-weight: 600;
}

.turn-action-btn {
  height: 30px;
  padding: 0 10px;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: transparent;
  color: var(--text-secondary);
  font-size: var(--fs-micro);
  cursor: pointer;
}

.turn-action-btn:hover:not(:disabled) {
  border-color: var(--line-strong);
  background: var(--hover);
  color: var(--text);
}

.turn-action-btn.danger {
  border-color: var(--error-line);
  color: var(--error);
}

.turn-action-btn.danger:hover:not(:disabled) {
  background: var(--error-soft);
}

.turn-action-btn:disabled {
  opacity: 0.5;
  cursor: wait;
}

.answer-card {
  display: grid;
  gap: 14px;
  padding: 16px 18px;
  border: 1px solid var(--line);
  border-radius: 13px;
  background: var(--panel);
  box-shadow: var(--shadow-card);
}

/* Collapsible Tool Steps */
.tool-steps {
  border: 1px solid var(--line);
  border-radius: 9px;
  background: var(--inset);
  padding: 8px 11px;
}

.tool-steps-summary {
  color: var(--text-secondary);
  font-size: var(--fs-meta);
  font-weight: 560;
  cursor: pointer;
  user-select: none;
}

.tool-steps-list {
  display: grid;
  gap: 6px;
  margin: 8px 0 0;
  padding: 8px 0 0;
  list-style: none;
  border-top: 1px solid var(--line);
}

.tool-step-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 7px;
  font-size: var(--fs-meta);
  color: var(--text-secondary);
}

.step-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--ok);
}

.step-dot.running {
  background: var(--amber);
  animation: studioPulse 1.2s ease-in-out infinite;
}

.step-dot.failed,
.step-dot.error {
  background: var(--error);
}

.step-name {
  color: var(--text);
  font-weight: 560;
}

.step-summary {
  color: var(--text-secondary);
}

.step-meta {
  margin-left: auto;
  color: var(--muted);
  font-size: var(--fs-micro);
}

.report-running {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 4px 2px;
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

.answer-text {
  margin: 0;
  color: var(--text);
  font-size: var(--fs-body);
  line-height: 1.72;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.report-failed {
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

/* Citations */
.citations-section {
  display: grid;
  gap: 8px;
}

.citations-section h3 {
  margin: 0;
  color: var(--text-secondary);
  font-size: var(--fs-meta);
  font-weight: 620;
}

.evidence-list {
  display: grid;
  gap: 6px;
}

.evidence-item {
  display: grid;
  gap: 5px;
  width: 100%;
  padding: 9px 11px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: var(--inset);
  color: var(--text-secondary);
  font-size: var(--fs-meta);
  line-height: 1.55;
  text-align: left;
  cursor: pointer;
  transition: border-color 140ms ease, background-color 140ms ease, color 140ms ease;
}

.evidence-item:hover:not(:disabled) {
  border-color: var(--amber-line);
  background: var(--hover);
  color: var(--text);
}

.evidence-item.disabled,
.evidence-item:disabled {
  cursor: not-allowed;
  opacity: 0.62;
}

.citation-top {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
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

.evidence-item.disabled .evidence-time {
  background: var(--hover);
  color: var(--muted);
}

.citation-media {
  overflow: hidden;
  color: var(--text);
  font-size: var(--fs-meta);
  font-weight: 560;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.citation-tag {
  padding: 1px 6px;
  border-radius: 4px;
  font-size: var(--fs-micro);
  font-weight: 560;
}

.citation-tag.coarse {
  background: var(--amber-soft);
  color: var(--amber);
}

.citation-tag.unavailable {
  background: var(--error-soft);
  color: var(--error);
}

.evidence-quote {
  min-width: 0;
  overflow-wrap: anywhere;
}

.turn-usage {
  color: var(--muted);
  font-size: var(--fs-micro);
}

/* Composer */
.composer-dock {
  flex-shrink: 0;
  padding: 10px 14px 14px;
  background: var(--rail);
  border-top: 1px solid var(--line);
}

.composer-box {
  width: 100%;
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

.composer-left,
.composer-right {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.send-btn {
  min-height: 38px;
  padding: 0 16px;
  font-size: var(--fs-meta);
}

/* ======================== Right Pane ======================== */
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
  padding: 12px;
  color: var(--muted);
  font-size: var(--fs-meta);
  text-align: center;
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

.right-empty {
  margin: 8px 0;
  color: var(--muted);
  font-size: var(--fs-meta);
}

.right-media-list {
  display: grid;
  gap: 6px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.right-media-card {
  display: grid;
  gap: 6px;
  padding: 8px 10px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: var(--panel);
  transition: border-color 140ms ease, background-color 140ms ease;
}

.right-media-card:hover {
  border-color: var(--line-strong);
}

.right-media-card.active {
  border-color: var(--amber-line);
  background: var(--amber-soft);
}

.right-media-main {
  display: grid;
  gap: 6px;
  width: 100%;
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--text);
  text-align: left;
  cursor: pointer;
}

.right-media-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.right-media-name {
  overflow: hidden;
  font-size: var(--fs-meta);
  font-weight: 560;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.right-media-meta {
  flex: 0 0 auto;
  color: var(--muted);
  font-size: var(--fs-micro);
}

.right-media-badges {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 5px;
}

.right-chunk-count {
  color: var(--muted);
  font-size: var(--fs-micro);
}

.right-media-err {
  margin: 0;
  color: var(--error);
  font-size: var(--fs-micro);
  line-height: 1.4;
}

.right-media-ops {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 6px;
}

.right-op-btn {
  height: 30px;
  padding: 0 10px;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: transparent;
  color: var(--text-secondary);
  font-size: var(--fs-micro);
  cursor: pointer;
}

.right-op-btn:hover:not(:disabled) {
  border-color: var(--amber-line);
  color: var(--amber);
}

.right-op-btn:disabled {
  opacity: 0.5;
  cursor: wait;
}

.right-op-status {
  color: var(--muted);
  font-size: var(--fs-micro);
}

/* ======================== Modal ======================== */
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
  gap: 12px;
  width: min(100%, 560px);
  max-height: min(88dvh, 720px);
  overflow-y: auto;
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

.ws-modal-row {
  display: grid;
  grid-template-columns: 1.4fr 1fr;
  gap: 10px;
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
  width: 100%;
  height: 40px;
  padding: 0 12px;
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

.selected-order-box {
  display: grid;
  gap: 6px;
}

.selected-order-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  color: var(--text-secondary);
  font-size: var(--fs-meta);
  font-weight: 560;
}

.selected-order-list {
  display: grid;
  gap: 4px;
  max-height: 150px;
  overflow-y: auto;
  margin: 0;
  padding: 4px;
  list-style: none;
  border: 1px solid var(--line);
  border-radius: 10px;
  background: var(--inset);
}

.order-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 5px 8px;
  border-radius: 7px;
  background: var(--panel);
  font-size: var(--fs-meta);
}

.order-num {
  width: 18px;
  color: var(--muted);
  font-size: var(--fs-micro);
}

.order-name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.order-btns {
  display: flex;
  gap: 3px;
}

.order-btn {
  width: 28px;
  height: 28px;
  padding: 0;
  border: 1px solid var(--line);
  border-radius: 5px;
  background: transparent;
  color: var(--text-secondary);
  font-size: var(--fs-micro);
  cursor: pointer;
}

.order-btn:hover:not(:disabled) {
  border-color: var(--line-strong);
  background: var(--hover);
  color: var(--text);
}

.order-btn.danger:hover:not(:disabled) {
  border-color: var(--error-line);
  color: var(--error);
}

.order-btn:disabled {
  opacity: 0.35;
  cursor: not-allowed;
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
  max-height: 220px;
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
  gap: 8px;
  padding: 8px 10px;
  border: 1px solid transparent;
  border-radius: 8px;
  background: var(--panel);
  color: var(--text);
  font-size: var(--fs-ui);
  text-align: left;
  cursor: pointer;
  transition: all 130ms ease;
}

.picker-row:hover:not(:disabled) {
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
  padding: 18px;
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
  .pane-study-side {
    min-width: 320px;
  }
}

@media (max-width: 960px) {
  .agent-panes {
    position: relative;
    flex-direction: column;
    overflow-y: auto;
  }

  .pane-left {
    position: absolute;
    z-index: 25;
    inset: 0 auto 0 0;
    box-shadow: var(--shadow-popover);
  }

  .pane-video-stage {
    flex: 0 0 auto;
  }

  .stage-body {
    overflow-y: visible;
    padding: 14px;
  }

  .stage-player .preview-video,
  .stage-player .preview-empty {
    max-height: 55vh;
  }

  .pane-divider {
    display: none;
  }

  .pane-study-side {
    width: 100%;
    max-width: none;
    min-width: 0;
    flex: 1 0 auto;
    border-left: none;
    border-top: 1px solid var(--line);
  }

  .chat-feed {
    padding: 14px;
    overflow-y: visible;
  }

  .composer-dock {
    padding: 10px 14px 14px;
  }

  .ws-modal-row {
    grid-template-columns: 1fr;
  }
}
</style>
