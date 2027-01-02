<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { AuthApiError } from '@/api/auth'
import { createIdempotencyKey, type StudyCitation, type StudyWorkspaceMember } from '@/api/study'
import {
  createQuizJob, fetchQuizAttempts, fetchQuizItems, fetchQuizJob, fetchQuizJobs, submitQuizAttempt,
  type QuizAttempt, type QuizItem, type QuizJob,
} from '@/api/study4b'
import { wikiCards, type WikiCard } from '@/api/wiki'

const props = defineProps<{ workspaceId: string; members: StudyWorkspaceMember[] }>()
const emit = defineEmits<{ seek: [citation: StudyCitation] }>()

const statusLabels: Record<QuizJob['status'], string> = {
  QUEUED: '排队中', RUNNING: '出题中', COMPLETED: '已完成', FAILED: '失败', UNKNOWN: '待核对',
}

const sourceMode = ref<'CARDS' | 'MEDIA'>('CARDS')
const cards = ref<WikiCard[]>([])
const selectedCardIds = ref<string[]>([])
const selectedMediaIds = ref<string[]>([])
const itemCount = ref(4)
const jobs = ref<QuizJob[]>([])
const items = ref<QuizItem[]>([])
const attempts = ref<QuizAttempt[]>([])
const wrongOnly = ref(false)
const selections = ref<Record<string, string>>({})
const pendingKeys = ref<Record<string, { option: string; key: string }>>({})
const latestResults = ref<Record<string, QuizAttempt>>({})
const loading = ref(true)
const busy = ref(false)
const error = ref('')
let pollTimer: ReturnType<typeof setTimeout> | undefined
let closed = false

const readyMembers = computed(() => props.members.filter(m => m.indexStatus === 'READY'))
const activeJob = computed(() => jobs.value.find(j => j.status === 'QUEUED' || j.status === 'RUNNING'))

function showError(cause: unknown) {
  error.value = cause instanceof AuthApiError ? cause.message : '请求失败，请重试'
}

async function refresh() {
  loading.value = true
  try {
    const [cardRes, jobRes, itemRes, attRes] = await Promise.all([
      wikiCards(props.workspaceId),
      fetchQuizJobs(props.workspaceId),
      fetchQuizItems(props.workspaceId, wrongOnly.value),
      fetchQuizAttempts(props.workspaceId, wrongOnly.value),
    ])
    cards.value = cardRes.items
    jobs.value = jobRes.items
    items.value = itemRes.items
    attempts.value = attRes.items
    if (cards.value.length === 0 && readyMembers.value.length > 0) sourceMode.value = 'MEDIA'
    schedulePoll()
  } catch (cause) {
    showError(cause)
  } finally {
    loading.value = false
  }
}

function schedulePoll() {
  clearTimeout(pollTimer)
  const pending = activeJob.value
  if (!pending || closed) return
  pollTimer = setTimeout(async () => {
    try {
      const fresh = await fetchQuizJob(pending.jobId)
      if (closed) return
      jobs.value = [fresh, ...jobs.value.filter(j => j.jobId !== fresh.jobId)]
      if (fresh.status === 'COMPLETED') {
        const [itemRes, attRes] = await Promise.all([
          fetchQuizItems(props.workspaceId, wrongOnly.value),
          fetchQuizAttempts(props.workspaceId, wrongOnly.value),
        ])
        items.value = itemRes.items
        attempts.value = attRes.items
      } else {
        schedulePoll()
      }
    } catch {
      if (!closed) schedulePoll()
    }
  }, 2200)
}

onMounted(() => { void refresh() })
onUnmounted(() => { closed = true; clearTimeout(pollTimer) })

async function toggleWrongFilter() {
  wrongOnly.value = !wrongOnly.value
  await refresh()
}

async function generateQuiz() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    const job = sourceMode.value === 'CARDS'
      ? await createQuizJob(props.workspaceId, {
        cards: cards.value.filter(c => selectedCardIds.value.includes(c.cardId))
          .map(({ cardId, version }) => ({ cardId, version })),
        count: itemCount.value,
      })
      : await createQuizJob(props.workspaceId, { mediaIds: selectedMediaIds.value, count: itemCount.value })
    jobs.value = [job, ...jobs.value.filter(j => j.jobId !== job.jobId)]
    schedulePoll()
  } catch (cause) {
    showError(cause)
  } finally {
    busy.value = false
  }
}

async function submit(item: QuizItem) {
  const chosen = selections.value[item.itemId]
  if (!chosen || busy.value) return
  busy.value = true
  error.value = ''
  try {
    const existing = pendingKeys.value[item.itemId]
    const key = existing && existing.option === chosen ? existing.key : createIdempotencyKey()
    pendingKeys.value[item.itemId] = { option: chosen, key }
    const attempt = await submitQuizAttempt(item.itemId, chosen, key)
    delete pendingKeys.value[item.itemId]
    latestResults.value[item.itemId] = attempt
    attempts.value = [attempt, ...attempts.value]
    items.value = items.value.map(current => current.itemId === item.itemId
      ? { ...current, attempted: true, lastCorrect: attempt.correct,
        wrongCount: current.wrongCount + (attempt.correct ? 0 : 1) }
      : current)
  } catch (cause) {
    showError(cause)
  } finally {
    busy.value = false
  }
}

function redo(itemId: string) {
  delete latestResults.value[itemId]
  delete pendingKeys.value[itemId]
  selections.value[itemId] = ''
}

function formatClock(ms: number) {
  const total = Math.max(0, Math.floor(ms / 1000))
  return `${Math.floor(total / 60)}:${String(total % 60).padStart(2, '0')}`
}
</script>

<template>
  <div class="quiz-panel">
    <p v-if="error" class="notice" role="alert">{{ error }}</p>

    <section class="quiz-card">
      <h3>生成自测</h3>
      <div class="row">
        <label><input v-model="sourceMode" type="radio" value="CARDS"> 从知识卡片</label>
        <label><input v-model="sourceMode" type="radio" value="MEDIA"> 从已索引视频</label>
        <label class="count-label">题数
          <select v-model.number="itemCount">
            <option :value="2">2</option>
            <option :value="4">4</option>
            <option :value="6">6</option>
            <option :value="8">8</option>
          </select>
        </label>
      </div>

      <div v-if="sourceMode === 'CARDS'" class="pick-list">
        <p v-if="!cards.length" class="muted">暂无卡片</p>
        <label v-for="card in cards" :key="card.cardId" class="pick-item">
          <input v-model="selectedCardIds" type="checkbox" :value="card.cardId"
            :disabled="selectedCardIds.length >= 12 && !selectedCardIds.includes(card.cardId)">
          <span>{{ card.title }}</span>
        </label>
      </div>
      <div v-else class="pick-list">
        <p v-if="!readyMembers.length" class="muted">暂无已索引视频</p>
        <label v-for="member in readyMembers" :key="member.mediaId" class="pick-item">
          <input v-model="selectedMediaIds" type="checkbox" :value="member.mediaId"
            :disabled="selectedMediaIds.length >= 4 && !selectedMediaIds.includes(member.mediaId)">
          <span>{{ member.displayName }}</span>
        </label>
      </div>

      <div class="row">
        <button class="primary" type="button"
          :disabled="busy || (sourceMode === 'CARDS' ? !selectedCardIds.length : !selectedMediaIds.length)"
          @click="generateQuiz">开始出题</button>
        <span v-if="jobs[0]" class="muted" role="status">
          {{ statusLabels[jobs[0].status] }}<template v-if="jobs[0].failureCode"> · {{ jobs[0].failureCode }}</template>
        </span>
      </div>
    </section>

    <section class="quiz-card">
      <header class="card-head">
        <h3>试题（{{ items.length }}）</h3>
        <button class="quiz-btn" type="button" @click="toggleWrongFilter">
          {{ wrongOnly ? '显示全部' : '仅看错题' }}
        </button>
      </header>
      <p v-if="loading">正在加载…</p>
      <p v-else-if="!items.length" class="muted">{{ wrongOnly ? '暂无错题' : '暂无试题' }}</p>

      <article v-for="item in items" :key="item.itemId" class="question">
        <div class="q-head">
          <span class="tag">{{ item.kind === 'TRUE_FALSE' ? '判断' : '单选' }}</span>
          <span v-if="item.wrongCount > 0" class="tag wrong">错 {{ item.wrongCount }} 次</span>
          <span v-else-if="item.lastCorrect" class="tag ok">已答对</span>
        </div>
        <p class="stem">{{ item.stem }}</p>
        <div class="options">
          <label v-for="opt in item.options" :key="opt.key" class="opt">
            <input v-model="selections[item.itemId]" type="radio" :name="item.itemId" :value="opt.key"
              :disabled="Boolean(latestResults[item.itemId])">
            <span>{{ opt.key }}. {{ opt.text }}</span>
          </label>
        </div>
        <div class="row">
          <button v-if="!latestResults[item.itemId]" class="primary" type="button"
            :disabled="busy || !selections[item.itemId]" @click="submit(item)">提交答案</button>
          <button v-else class="quiz-btn" type="button" @click="redo(item.itemId)">重做</button>
        </div>

        <div v-if="latestResults[item.itemId]" class="result" :class="latestResults[item.itemId]!.correct ? 'ok' : 'wrong'">
          <strong>{{ latestResults[item.itemId]!.correct ? '回答正确' : `回答错误，正确答案：${latestResults[item.itemId]!.correctOption}` }}</strong>
          <p>{{ latestResults[item.itemId]!.explanation }}</p>
          <div class="row">
            <button
              v-for="anchor in latestResults[item.itemId]!.anchors"
              :key="anchor.citationId + ':' + anchor.startMs"
              class="quiz-btn"
              type="button"
              :disabled="!anchor.clickable"
              @click="emit('seek', anchor)"
            >
              {{ formatClock(anchor.focus?.startMs ?? anchor.startMs) }} · {{ anchor.mediaTitle }}{{ anchor.clickable ? '' : ' · 来源不可用' }}
            </button>
          </div>
        </div>
      </article>
    </section>

    <section v-if="attempts.length" class="quiz-card">
      <h3>作答记录（{{ attempts.length }}）</h3>
      <ul class="history">
        <li v-for="att in attempts.slice(0, 20)" :key="att.attemptId">
          <span :class="['tag', att.correct ? 'ok' : 'wrong']">{{ att.correct ? '正确' : '错误' }}</span>
          <span class="mono">选 {{ att.selectedOption }} / 答 {{ att.correctOption }}</span>
          <span class="muted">{{ att.itemId.slice(-6) }}</span>
        </li>
      </ul>
    </section>
  </div>
</template>

<style scoped>
.quiz-panel { display: grid; gap: 14px; padding: 16px; color: var(--text); font-size: var(--fs-body); line-height: 1.7; }
.quiz-card { display: grid; gap: 12px; padding: 16px; border: 1px solid var(--line); border-radius: 10px; background: var(--surface); }
.card-head, .row, .q-head { display: flex; gap: 8px; flex-wrap: wrap; align-items: center; }
.card-head { justify-content: space-between; }
h3, p { margin: 0; }
h3 { font-size: var(--fs-card-title); }
.count-label { display: inline-flex; align-items: center; gap: 6px; font-size: var(--fs-meta); }
select { padding: 6px 9px; border: 1px solid var(--line); border-radius: 6px; background: var(--bg); color: inherit; font-size: var(--fs-meta); }
.pick-list { display: grid; gap: 6px; max-height: 160px; overflow: auto; font-size: var(--fs-ui); }
.pick-item { display: flex; gap: 6px; align-items: center; }
.question { display: grid; gap: 10px; padding-top: 12px; border-top: 1px solid var(--line); }
.stem { font-weight: 550; font-size: var(--fs-body); line-height: 1.65; }
.options { display: grid; gap: 8px; font-size: var(--fs-ui); }
.opt { display: flex; gap: 8px; align-items: center; }
.quiz-btn { padding: 6px 12px; border: 1px solid var(--line); border-radius: 7px; background: transparent; color: inherit; cursor: pointer; font-size: var(--fs-meta); }
.quiz-btn:disabled { opacity: 0.5; cursor: default; }
.result { display: grid; gap: 6px; padding: 11px; border-radius: 7px; border: 1px solid var(--line); font-size: var(--fs-ui); }
.result.ok { border-color: var(--ok, #16794f); }
.result.wrong { border-color: var(--danger, #b32323); }
.tag { padding: 2px 7px; border-radius: 4px; font-size: var(--fs-micro); border: 1px solid var(--line); }
.tag.ok { color: var(--ok, #16794f); }
.tag.wrong { color: var(--danger, #b32323); }
.history { margin: 0; padding: 0; list-style: none; display: grid; gap: 6px; }
.history li { display: flex; gap: 8px; align-items: center; font-size: var(--fs-meta); }
.muted { color: var(--text-secondary); font-size: var(--fs-meta); }
.notice { color: var(--danger, #b32323); }
</style>
