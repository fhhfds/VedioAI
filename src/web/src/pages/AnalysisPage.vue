<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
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

const DEFAULT_GOAL = '总结视频核心内容，列出关键时间点'
const DEFAULT_MODEL = 'deepseek-ai/DeepSeek-V3.2'
const DRAFT_PREFIX = 'vedioai:analysis:draft:'
const LAST_SESSION_KEY = 'vedioai:analysis:last'

const route = useRoute()
const router = useRouter()

const mediaList = ref<MediaSummary[]>([])
const selectedMediaId = ref('')
const goal = ref(DEFAULT_GOAL)
const models = ref<string[]>([])
const selectedModel = ref(DEFAULT_MODEL)
const loadingMedia = ref(false)
const mediaError = ref('')
const submitting = ref(false)
const errorMessage = ref('')
const run = ref<AnalysisRun | null>(null)
const runs = ref<AnalysisRunSummary[]>([])
const loadingRuns = ref(false)
const question = ref('')
const asking = ref(false)
const playbackUrl = ref('')
const playbackError = ref('')
const videoRef = ref<HTMLVideoElement | null>(null)

let pollTimer: number | undefined
let pollSequence = 0
let sessionSequence = 0

const selectedMedia = computed(() =>
  mediaList.value.find((item) => item.mediaId === selectedMediaId.value) ?? null,
)
const canAsk = computed(() => run.value?.status === 'SUCCEEDED' && !asking.value)

onMounted(() => {
  void loadMedia()
  void loadModels()
})
onUnmounted(stopPolling)

watch(selectedMediaId, () => {
  stopPolling()
  run.value = null
  runs.value = []
  question.value = ''
  errorMessage.value = ''
  applyDraft()
  void loadPlayback()
  void loadRuns()
})

watch([goal, selectedModel], () => {
  if (!selectedMediaId.value) return
  try {
    localStorage.setItem(
      DRAFT_PREFIX + selectedMediaId.value,
      JSON.stringify({ goal: goal.value, model: selectedModel.value }),
    )
  } catch {
    // Private browsing can disable storage; the current session still works.
  }
})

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
    const queryId = typeof route.query.mediaId === 'string' ? route.query.mediaId : ''
    const lastId = readLastSession()?.mediaId ?? ''
    if (queryId && page.items.some((item) => item.mediaId === queryId)) {
      selectedMediaId.value = queryId
    } else if (lastId && page.items.some((item) => item.mediaId === lastId)) {
      selectedMediaId.value = lastId
    } else if (page.items[0]) {
      selectedMediaId.value = page.items[0].mediaId
    }
  } catch (error) {
    mediaError.value = error instanceof AuthApiError ? error.message : '无法加载素材'
  } finally {
    loadingMedia.value = false
  }
}

function applyDraft() {
  if (!selectedMediaId.value) return
  let draft: { goal?: string; model?: string } | null = null
  try {
    const raw = localStorage.getItem(DRAFT_PREFIX + selectedMediaId.value)
    draft = raw ? JSON.parse(raw) : null
  } catch {
    draft = null
  }
  goal.value = typeof draft?.goal === 'string' && draft.goal ? draft.goal : DEFAULT_GOAL
  if (typeof draft?.model === 'string'
    && (models.value.length === 0 || models.value.includes(draft.model))) {
    selectedModel.value = draft.model
  } else if (models.value.length > 0 && !models.value.includes(selectedModel.value)) {
    selectedModel.value = models.value[0] ?? DEFAULT_MODEL
  } else if (models.value.length === 0) {
    selectedModel.value = DEFAULT_MODEL
  }
}

async function loadRuns() {
  if (!selectedMediaId.value) {
    runs.value = []
    run.value = null
    return
  }
  const mediaId = selectedMediaId.value
  const sequence = ++sessionSequence
  loadingRuns.value = true
  errorMessage.value = ''
  try {
    const result = await fetchAnalysisRuns(mediaId)
    if (sequence !== sessionSequence || mediaId !== selectedMediaId.value) return
    runs.value = result.items
    const last = readLastSession()
    const queryId = typeof route.query.analysisId === 'string'
      ? route.query.analysisId
      : last?.mediaId === mediaId ? last.analysisId ?? '' : ''
    const target = result.items.find((item) => item.analysisId === queryId) ?? result.items[0]
    if (target) {
      await openRun(target.analysisId, sequence)
    } else {
      run.value = null
      syncUrl()
    }
  } catch (error) {
    if (sequence !== sessionSequence) return
    runs.value = []
    errorMessage.value = error instanceof AuthApiError ? error.message : '无法加载历史会话'
  } finally {
    if (sequence === sessionSequence) loadingRuns.value = false
  }
}

async function openRun(analysisId: string, sequence?: number) {
  const mediaId = selectedMediaId.value
  const version = sequence ?? ++sessionSequence
  loadingRuns.value = true
  try {
    const detail = await fetchAnalysis(analysisId)
    if (version !== sessionSequence || mediaId !== selectedMediaId.value) return
    stopPolling()
    run.value = detail
    errorMessage.value = ''
    syncUrl(analysisId)
    updateSummary(detail)
    if (detail.status === 'QUEUED' || detail.status === 'RUNNING') {
      pollRun(analysisId)
    }
  } catch (error) {
    if (version !== sessionSequence) return
    errorMessage.value = error instanceof AuthApiError ? error.message : '无法加载分析会话'
  } finally {
    if (version === sessionSequence) loadingRuns.value = false
  }
}

function selectRun(event: Event) {
  const analysisId = (event.target as HTMLSelectElement).value
  if (analysisId && analysisId !== run.value?.analysisId) {
    void openRun(analysisId)
  }
}

function startNew() {
  sessionSequence += 1
  stopPolling()
  run.value = null
  question.value = ''
  errorMessage.value = ''
  syncUrl()
}

function syncUrl(analysisId?: string) {
  const query: Record<string, string> = {}
  if (selectedMediaId.value) query.mediaId = selectedMediaId.value
  if (analysisId) query.analysisId = analysisId
  try {
    localStorage.setItem(LAST_SESSION_KEY, JSON.stringify({
      mediaId: selectedMediaId.value,
      analysisId: analysisId ?? '',
    }))
  } catch {
    // Private browsing can disable storage; URL query still restores this tab.
  }
  void router.replace({ name: 'analysis', query })
}

function readLastSession(): { mediaId?: string; analysisId?: string } | null {
  try {
    const raw = localStorage.getItem(LAST_SESSION_KEY)
    return raw ? JSON.parse(raw) : null
  } catch {
    return null
  }
}

function updateSummary(value: AnalysisRun) {
  const summary: AnalysisRunSummary = {
    analysisId: value.analysisId,
    mediaId: value.mediaId,
    goal: value.goal,
    model: value.model,
    status: value.status,
    stage: value.stage,
    messageCount: value.messages.length,
    createdAt: value.createdAt,
    updatedAt: value.updatedAt,
  }
  const index = runs.value.findIndex((item) => item.analysisId === value.analysisId)
  if (index >= 0) {
    runs.value.splice(index, 1, summary)
  } else {
    runs.value.unshift(summary)
  }
}

function historyLabel(item: AnalysisRunSummary) {
  const status = item.status === 'SUCCEEDED'
    ? '已完成'
    : item.status === 'FAILED' ? '失败' : '分析中'
  const text = item.goal.length > 16 ? `${item.goal.slice(0, 16)}…` : item.goal
  const time = new Date(item.createdAt).toLocaleString('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  })
  return `${text} · ${status} · ${time}`
}

async function loadModels() {
  try {
    const result = await fetchAnalysisModels()
    models.value = result.models
    if (!result.models.includes(selectedModel.value) && result.models[0]) {
      selectedModel.value = result.models[0]
    }
  } catch {
    // Keep the default model; the submit path shows a request error if unavailable.
  }
}

async function loadPlayback() {
  playbackUrl.value = ''
  playbackError.value = ''
  if (!selectedMediaId.value) return
  try {
    const ticket = await fetchPlaybackTicket(selectedMediaId.value)
    playbackUrl.value = ticket.url
  } catch (error) {
    playbackError.value = error instanceof AuthApiError ? error.message : '无法加载视频'
  }
}

async function startAnalysis() {
  if (!selectedMediaId.value || submitting.value) return
  submitting.value = true
  errorMessage.value = ''
  sessionSequence += 1
  stopPolling()
  try {
    run.value = await createAnalysis(
      selectedMediaId.value,
      goal.value.trim(),
      selectedModel.value,
    )
    updateSummary(run.value)
    syncUrl(run.value.analysisId)
    pollRun(run.value.analysisId)
  } catch (error) {
    errorMessage.value = error instanceof AuthApiError ? error.message : '提交分析失败'
  } finally {
    submitting.value = false
  }
}

function pollRun(analysisId: string) {
  const sequence = ++pollSequence
  const tick = async () => {
    if (sequence !== pollSequence) return
    try {
      const current = await fetchAnalysis(analysisId)
      run.value = current
      updateSummary(current)
      if (current.status === 'QUEUED' || current.status === 'RUNNING') {
        pollTimer = window.setTimeout(tick, 2000)
      }
    } catch (error) {
      if (sequence !== pollSequence) return
      errorMessage.value = error instanceof AuthApiError ? error.message : '无法读取分析进度'
    }
  }
  void tick()
}

function stopPolling() {
  pollSequence += 1
  if (pollTimer !== undefined) {
    window.clearTimeout(pollTimer)
    pollTimer = undefined
  }
}

async function ask() {
  if (!run.value || !question.value.trim() || asking.value) return
  asking.value = true
  errorMessage.value = ''
  try {
    await askAnalysis(run.value.analysisId, question.value.trim())
    question.value = ''
    run.value = await fetchAnalysis(run.value.analysisId)
    updateSummary(run.value)
  } catch (error) {
    errorMessage.value = error instanceof AuthApiError ? error.message : '提问失败'
  } finally {
    asking.value = false
  }
}

function seek(evidence: AnalysisEvidence) {
  const video = videoRef.value
  if (!video) return
  video.currentTime = Math.max(0, evidence.startMs / 1000)
  void video.play()
}

function formatClock(ms: number) {
  const total = Math.max(0, Math.floor(ms / 1000))
  const minutes = Math.floor(total / 60)
  const seconds = total % 60
  return `${String(minutes).padStart(2, '0')}:${String(seconds).padStart(2, '0')}`
}
</script>

<template>
  <section class="page analysis-page">
    <header class="page-header analysis-header">
      <h1>视频分析</h1>
      <div v-if="mediaList.length > 0" class="analysis-controls">
        <select v-model="selectedMediaId" class="studio-select" aria-label="选择分析素材">
          <option v-for="item in mediaList" :key="item.mediaId" :value="item.mediaId">
            {{ item.displayName }}
          </option>
        </select>
        <select v-model="selectedModel" class="studio-select analysis-model" aria-label="分析模型">
          <option v-for="model in models" :key="model" :value="model">{{ model }}</option>
        </select>
        <select
          v-if="runs.length > 0"
          class="studio-select analysis-history"
          :value="run?.analysisId ?? ''"
          aria-label="历史分析"
          @change="selectRun"
        >
          <option value="" disabled>历史分析</option>
          <option v-for="item in runs" :key="item.analysisId" :value="item.analysisId">
            {{ historyLabel(item) }}
          </option>
        </select>
        <button v-if="run" class="btn-ghost" type="button" @click="startNew">新分析</button>
        <input v-model="goal" class="analysis-goal" maxlength="500" aria-label="分析目标">
        <button class="primary" type="button" :disabled="submitting || !goal.trim()" @click="startAnalysis">
          {{ submitting ? '提交中…' : '开始分析' }}
        </button>
      </div>
    </header>

    <p v-if="errorMessage" class="auth-message auth-field-error" role="alert">{{ errorMessage }}</p>

    <section v-if="mediaError" class="empty-box error" role="alert">
      <h2>加载失败</h2>
      <p>{{ mediaError }}</p>
      <button class="primary" type="button" @click="loadMedia">重试</button>
    </section>

    <section v-else-if="loadingMedia" class="empty-box">
      <p>正在加载素材…</p>
    </section>

    <section v-else-if="mediaList.length === 0" class="empty-box">
      <h2>暂无可分析的就绪素材</h2>
      <RouterLink class="primary" :to="{ name: 'media' }">前往素材库</RouterLink>
    </section>

    <div v-else class="analysis-layout">
      <div class="card analysis-preview">
        <video
          v-if="playbackUrl"
          ref="videoRef"
          class="analysis-video"
          :src="playbackUrl"
          controls
          playsinline
          @error="playbackError = '视频加载失败'"
        ></video>
        <div v-else class="analysis-placeholder">{{ playbackError || '视频加载中…' }}</div>
        <p class="analysis-meta">
          {{ selectedMedia?.displayName }} · {{ selectedMedia ? formatClock(selectedMedia.durationMs ?? 0) : '' }}
        </p>
      </div>

      <section class="card analysis-report">
        <template v-if="run">
          <div class="analysis-report-head">
            <h2>{{ run.goal }}</h2>
            <span class="analysis-stage">{{ run.status === 'SUCCEEDED' ? '已完成' : run.status === 'FAILED' ? '失败' : '分析中' }}</span>
          </div>
          <p v-if="run.failureMessage" class="auth-field-error" role="alert">{{ run.failureMessage }}</p>

          <template v-if="run.report">
            <p class="analysis-summary">{{ run.report.summary }}</p>

            <section v-if="run.report.keyPoints.length > 0" class="analysis-block">
              <h3>要点</h3>
              <ul>
                <li v-for="point in run.report.keyPoints" :key="point">{{ point }}</li>
              </ul>
            </section>

            <section v-if="run.report.evidence.length > 0" class="analysis-block">
              <h3>证据</h3>
              <button
                v-for="(item, index) in run.report.evidence"
                :key="index"
                class="analysis-evidence"
                type="button"
                @click="seek(item)"
              >
                <span class="mono">{{ formatClock(item.startMs) }}</span>
                <span>{{ item.quote }}</span>
              </button>
            </section>

            <section v-if="run.report.gaps.length > 0" class="analysis-block analysis-gaps">
              <h3>缺失</h3>
              <ul>
                <li v-for="gap in run.report.gaps" :key="gap">{{ gap }}</li>
              </ul>
            </section>
          </template>

          <section v-if="run.messages.length > 0" class="analysis-chat">
            <div
              v-for="(message, index) in run.messages"
              :key="index"
              :class="['analysis-message', message.role.toLowerCase()]"
            >
              <p>{{ message.content }}</p>
            </div>
          </section>

          <form v-if="run.status === 'SUCCEEDED'" class="analysis-ask" @submit.prevent="ask">
            <input v-model="question" :disabled="asking" maxlength="1000" placeholder="继续提问" aria-label="继续提问">
            <button class="primary" type="submit" :disabled="!canAsk || !question.trim()">
              {{ asking ? '回答中…' : '提问' }}
            </button>
          </form>
        </template>

        <div v-else class="analysis-placeholder">
          {{ loadingRuns ? '正在加载会话…' : '选择素材并开始分析' }}
        </div>
      </section>
    </div>
  </section>
</template>

<style scoped>
.analysis-header {
  display: flex;
  max-width: none;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
}

.analysis-controls {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 8px;
}

.analysis-model {
  max-width: 260px;
}

.analysis-history {
  max-width: 240px;
}

.analysis-goal {
  min-width: min(320px, 42vw);
  height: 34px;
  padding: 0 10px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--panel);
  color: var(--text);
  font: inherit;
  font-size: 13px;
}

.analysis-layout {
  display: grid;
  grid-template-columns: minmax(0, 1.1fr) minmax(0, 0.9fr);
  gap: 16px;
  align-items: start;
}

.analysis-preview,
.analysis-report {
  padding: 14px;
}

.analysis-video,
.analysis-placeholder {
  width: 100%;
  aspect-ratio: 16 / 9;
  border-radius: 10px;
  background: #000;
}

.analysis-placeholder {
  display: grid;
  place-items: center;
  color: var(--muted);
  font-size: 13px;
}

.analysis-meta {
  margin: 9px 0 0;
  color: var(--muted);
  font-size: 12px;
}

.analysis-report-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}

.analysis-report-head h2 {
  margin: 0;
  font-size: 16px;
}

.analysis-stage {
  flex: 0 0 auto;
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 12px;
  font-weight: 650;
}

.analysis-summary {
  color: var(--text-secondary);
  line-height: 1.7;
  font-size: 13.5px;
}

.analysis-block {
  margin-top: 16px;
}

.analysis-block h3 {
  margin: 0 0 7px;
  font-size: 13px;
}

.analysis-block ul {
  margin: 0;
  padding-left: 18px;
  color: var(--text-secondary);
  font-size: 13px;
  line-height: 1.7;
}

.analysis-evidence {
  display: flex;
  width: 100%;
  align-items: flex-start;
  gap: 9px;
  margin-bottom: 6px;
  padding: 8px 10px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--panel);
  color: var(--text-secondary);
  cursor: pointer;
  font: inherit;
  font-size: 12.5px;
  text-align: left;
}

.analysis-evidence:hover {
  border-color: var(--line-strong);
  background: var(--hover);
}

.analysis-gaps {
  padding: 10px;
  border-radius: 9px;
  background: var(--inset);
}

.analysis-chat {
  display: grid;
  gap: 8px;
  max-height: 260px;
  overflow: auto;
  margin-top: 16px;
  padding-top: 12px;
  border-top: 1px solid var(--line);
}

.analysis-message {
  max-width: 90%;
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--inset);
  font-size: 13px;
  line-height: 1.6;
}

.analysis-message.user {
  justify-self: end;
  background: var(--accent-soft);
}

.analysis-message p {
  margin: 0;
}

.analysis-ask {
  display: flex;
  gap: 8px;
  margin-top: 12px;
}

.analysis-ask input {
  min-width: 0;
  flex: 1;
  height: 36px;
  padding: 0 10px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--panel);
  color: var(--text);
  font: inherit;
  font-size: 13px;
}

.analysis-placeholder {
  min-height: 140px;
  display: grid;
  place-items: center;
}

@media (max-width: 900px) {
  .analysis-header,
  .analysis-layout {
    display: grid;
    grid-template-columns: 1fr;
  }

  .analysis-controls {
    justify-content: flex-start;
  }

  .analysis-goal {
    min-width: 0;
    width: 100%;
  }
}
</style>