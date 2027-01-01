<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { AuthApiError } from '@/api/auth'
import type { StudyCitation } from '@/api/study'
import { audioJob, audioJobs, audioPlayback, createAudioJob, createWikiCard, deleteWikiCard,
  editAudioScript, editWikiCard, renderAudioJob, wikiCard, wikiCards,
  type AudioJob, type WikiCard, type WikiKind, type WikiText } from '@/api/wiki'
import ConfirmDialog from '@/components/common/ConfirmDialog.vue'

const props = defineProps<{ workspaceId: string; seed?: { turnId: string; question: string; answer: string; citations: StudyCitation[] } }>()
const emit = defineEmits<{ seek: [citation: StudyCitation]; seedUsed: [] }>()
const kinds: Record<WikiKind, string> = { CONCEPT: '概念', FORMULA: '公式', PITFALL: '易错点', EXAMPLE: '例题' }
const jobLabels: Record<AudioJob['status'], string> = { SCRIPT_QUEUED: '脚本排队', SCRIPT_RUNNING: '正在写脚本',
  DRAFT: '待确认脚本', RENDER_QUEUED: '音频排队', RENDER_RUNNING: '正在合成', COMPLETED: '可以播放',
  FAILED: '生成失败', UNKNOWN: '调用结果待核对' }
const failureLabels: Record<string, string> = { AI_NOT_CONFIGURED: '脚本模型未配置', TTS_NOT_CONFIGURED: '语音合成未启用',
  TTS_MODEL_CHANGED: '语音模型已切换，请重新创建听背作业', BUDGET_EXCEEDED: '今日模型额度已用完',
  CONCURRENCY_LIMIT_EXCEEDED: '模型当前忙，请稍后重试', SCRIPT_OUTCOME_UNKNOWN: '脚本调用结果待核对',
  MODEL_TIMEOUT: '模型响应超时', SCRIPT_FAILED: '脚本生成失败', RENDER_FAILED: '语音合成失败',
  WORKSPACE_ARCHIVED: '课程已归档', RETRY_LIMIT: '已达到重试上限' }
const cards = ref<WikiCard[]>([])
const jobs = ref<AudioJob[]>([])
const selected = ref<string[]>([])
const activeJob = ref<AudioJob>()
const script = ref('')
const voice = ref('default')
const speed = ref(1)
const fetching = ref(true)
const busy = ref(false)
const error = ref('')
const deleteTarget = ref<WikiCard>()
const conflictVersion = ref<number>()
const draft = ref<{ text: WikiText; turnId?: string; cardId?: string; version?: number; anchors: StudyCitation[]; selected: string[] }>()
const working = computed(() => !!activeJob.value && activeJob.value.status.endsWith('_QUEUED')
  || !!activeJob.value && activeJob.value.status.endsWith('_RUNNING'))
let timer: ReturnType<typeof setTimeout> | undefined
let closed = false

function showError(cause: unknown) {
  error.value = cause instanceof AuthApiError ? cause.message : '请求失败，请重试'
  const version = cause instanceof AuthApiError ? cause.details?.latestVersion : undefined
  if (typeof version === 'number') conflictVersion.value = version
}

async function refresh() {
  fetching.value = true
  try {
    const [cardList, jobList] = await Promise.all([wikiCards(props.workspaceId), audioJobs(props.workspaceId)])
    cards.value = cardList.items
    jobs.value = jobList.items
    if (!activeJob.value && jobs.value[0]) pickJob(jobs.value[0])
  } catch (cause) {
    showError(cause)
  } finally {
    fetching.value = false
  }
}

onMounted(() => {
  if (props.seed) {
    const seed = props.seed
    const anchors = seed.citations.filter(item => item.clickable).slice(0, 20)
    draft.value = { turnId: seed.turnId, anchors, selected: anchors.map(item => item.citationId),
      text: { kind: 'CONCEPT', title: seed.question.slice(0, 255), body: seed.answer.slice(0, 6000) } }
    emit('seedUsed')
  }
  void refresh()
})
onUnmounted(() => { closed = true; clearTimeout(timer) })

async function action(fn: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  conflictVersion.value = undefined
  try { await fn() } catch (cause) { showError(cause) } finally { busy.value = false }
}

function beginEdit(card: WikiCard) {
  error.value = ''
  conflictVersion.value = undefined
  draft.value = { cardId: card.cardId, version: card.version, anchors: card.anchors, selected: [],
    text: { kind: card.kind, title: card.title, body: card.body } }
}

async function save() {
  const input = draft.value
  if (!input) return
  await action(async () => {
    const saved = input.cardId && input.version
      ? await editWikiCard(input.cardId, input.version, input.text)
      : await createWikiCard(props.workspaceId, { ...input.text, turnId: input.turnId!, citationIds: input.selected })
    cards.value = [saved, ...cards.value.filter(card => card.cardId !== saved.cardId)]
    draft.value = undefined
  })
}

async function remove() {
  const target = deleteTarget.value
  if (!target) return
  await action(async () => {
    await deleteWikiCard(target.cardId, target.version)
    cards.value = cards.value.filter(card => card.cardId !== target.cardId)
    selected.value = selected.value.filter(id => id !== target.cardId)
    deleteTarget.value = undefined
  })
}

async function openSource(cardId: string, citationId: string) {
  await action(async () => {
    const current = await wikiCard(cardId)
    cards.value = cards.value.map(card => card.cardId === cardId ? current : card)
    const citation = current.anchors.find(anchor => anchor.citationId === citationId)
    if (citation?.clickable) emit('seek', citation)
    else error.value = '这条来源已不可回看'
  })
}

function pickJob(job: AudioJob) {
  activeJob.value = job
  script.value = job.script || ''
  schedule()
}

function schedule() {
  clearTimeout(timer)
  if (!working.value || closed) return
  timer = setTimeout(async () => {
    const id = activeJob.value?.jobId
    if (!id) return
    try {
      const fresh = await audioJob(id)
      if (closed || activeJob.value?.jobId !== id) return
      updateJob(fresh)
    } catch (cause) {
      showError(cause)
      if (!closed && activeJob.value?.jobId === id) schedule()
    }
  }, 2200)
}

function updateJob(job: AudioJob) {
  jobs.value = [job, ...jobs.value.filter(item => item.jobId !== job.jobId)]
  pickJob(job)
}

async function createAudio() {
  await action(async () => {
    const selection = selected.value.map(id => cards.value.find(card => card.cardId === id))
      .filter((card): card is WikiCard => !!card).map(({ cardId, version }) => ({ cardId, version }))
    updateJob(await createAudioJob(props.workspaceId, selection, voice.value, speed.value))
  })
}

async function saveScript(render = false) {
  const job = activeJob.value
  if (!job || job.status !== 'DRAFT') return
  await action(async () => {
    const saved = script.value.trim() !== (job.script || '')
      ? await editAudioScript(job.jobId, job.version, script.value) : job
    if (!render) { updateJob(saved); return }
    updateJob(saved)
    updateJob(await renderAudioJob(saved.jobId, saved.version))
  })
}

function useLatestVersion() {
  if (!conflictVersion.value) return
  if (draft.value?.cardId) draft.value.version = conflictVersion.value
  else if (activeJob.value?.status === 'DRAFT') activeJob.value = { ...activeJob.value, version: conflictVersion.value }
  conflictVersion.value = undefined
  error.value = ''
}

function time(ms: number) {
  const seconds = Math.floor(ms / 1000)
  return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`
}
</script>

<template>
  <div class="wiki-panel">
    <p v-if="error" class="notice" role="alert">{{ error }}</p>
    <button v-if="conflictVersion && (draft?.cardId || activeJob?.status === 'DRAFT')" class="wiki-btn" type="button" @click="useLatestVersion">
      保留草稿并采用最新版本
    </button>
    <form v-if="draft" class="wiki-section" @submit.prevent="save">
      <h3>{{ draft.cardId ? '编辑卡片' : '从回答保存卡片' }}</h3>
      <div class="fields">
        <label>标题<input v-model.trim="draft.text.title" maxlength="255" required></label>
        <label>类型<select v-model="draft.text.kind"><option v-for="(label, value) in kinds" :key="value" :value="value">{{ label }}</option></select></label>
      </div>
      <label>正文（Markdown）<textarea v-model="draft.text.body" maxlength="6000" rows="6" required></textarea></label>
      <fieldset v-if="!draft.cardId" class="anchors">
        <legend>来源字幕</legend>
        <label v-for="anchor in draft.anchors" :key="anchor.citationId">
          <input v-model="draft.selected" type="checkbox" :value="anchor.citationId">
          <span>{{ time(anchor.focus?.startMs ?? anchor.startMs) }} · {{ anchor.mediaTitle }}<small>{{ anchor.focus?.quote ?? anchor.quote }}</small></span>
        </label>
      </fieldset>
      <div class="actions">
        <button class="primary" :disabled="busy || (!draft.cardId && !draft.selected.length)">保存卡片</button>
        <button class="wiki-btn" type="button" :disabled="busy" @click="draft = undefined">取消</button>
      </div>
    </form>

    <section class="wiki-section">
      <h3>知识卡片</h3>
      <p v-if="fetching">正在加载…</p>
      <p v-else-if="!cards.length">从带引用的回答保存第一张卡片。</p>
      <ul v-else class="cards">
        <li v-for="card in cards" :key="card.cardId">
          <header>
            <label><input v-model="selected" :value="card.cardId" type="checkbox" :disabled="selected.length >= 12 && !selected.includes(card.cardId)"> {{ card.title }}</label>
            <span>{{ kinds[card.kind] }}</span>
          </header>
          <details>
            <summary>正文与来源</summary>
            <p class="body-text">{{ card.body }}</p>
            <div class="actions">
              <button v-for="anchor in card.anchors" :key="anchor.citationId" type="button" class="wiki-btn"
                :disabled="busy || !anchor.clickable" :title="anchor.focus?.quote ?? anchor.quote" @click="openSource(card.cardId, anchor.citationId)">
                {{ time(anchor.focus?.startMs ?? anchor.startMs) }} · {{ anchor.mediaTitle }}{{ anchor.clickable ? '' : ' · 来源不可用' }}
              </button>
            </div>
          </details>
          <div class="actions">
            <button class="wiki-btn" type="button" :disabled="busy" @click="beginEdit(card)">编辑</button>
            <button class="wiki-btn" type="button" :disabled="busy" @click="deleteTarget = card">删除</button>
          </div>
        </li>
      </ul>
    </section>

    <section class="wiki-section">
      <h3>通勤听背</h3>
      <div class="fields">
        <label>音色<select v-model="voice"><option value="default">自然</option><option value="tech">清晰</option><option value="film">沉稳</option></select></label>
        <label>语速<select v-model.number="speed"><option :value="0.85">0.85×</option><option :value="1">1×</option><option :value="1.15">1.15×</option></select></label>
      </div>
      <button class="primary" type="button" :disabled="busy || !selected.length" @click="createAudio">生成听背脚本（{{ selected.length }} 张）</button>
      <label v-if="jobs.length">听背作业
        <select :value="activeJob?.jobId" @change="pickJob(jobs.find(job => job.jobId === ($event.target as HTMLSelectElement).value)!)">
          <option v-for="job in jobs" :key="job.jobId" :value="job.jobId">{{ jobLabels[job.status] }} · {{ job.jobId.slice(-6) }}</option>
        </select>
      </label>
      <p v-if="activeJob" role="status">{{ jobLabels[activeJob.status] }}<template v-if="activeJob.failureCode"> · {{ failureLabels[activeJob.failureCode] || activeJob.failureCode }}</template></p>
      <template v-if="activeJob?.status === 'DRAFT'">
        <label>听背脚本<textarea v-model="script" maxlength="3500" rows="8"></textarea></label>
        <div class="actions">
          <button type="button" class="wiki-btn" :disabled="busy || !script.trim()" @click="saveScript()">保存脚本</button>
          <button type="button" class="primary" :disabled="busy || !script.trim()" @click="saveScript(true)">确认并生成 MP3</button>
        </div>
      </template>
      <template v-if="activeJob?.artifactId">
        <audio controls preload="none" :src="audioPlayback(activeJob.artifactId)"></audio>
        <RouterLink :to="{ name: 'artifacts', query: { workspaceId } }">在成果库查看</RouterLink>
      </template>
    </section>
    <ConfirmDialog :open="!!deleteTarget" title="删除卡片" :message="deleteTarget?.title || ''" confirm-label="删除"
      danger :loading="busy" :error="error" @cancel="deleteTarget = undefined" @confirm="remove" />
  </div>
</template>

<style scoped>
.wiki-panel { display: grid; gap: 14px; padding: 20px; color: var(--text); }
.wiki-section { display: grid; gap: 12px; padding: 16px; border: 1px solid var(--line); border-radius: 10px; background: var(--surface); }
h3, p { margin: 0; }
.fields, .actions, .cards header { display: flex; gap: 8px; flex-wrap: wrap; }
.fields > label { flex: 1 1 150px; }
label { display: grid; gap: 4px; }
label > input:not([type=checkbox]), textarea, select { width: 100%; padding: 7px; border: 1px solid var(--line); border-radius: 5px; color: inherit; background: var(--surface); }
textarea { resize: vertical; }
.anchors { display: grid; gap: 6px; border: 1px solid var(--line); border-radius: 6px; }
.anchors label { display: flex; gap: 6px; }
small { display: block; color: var(--text-secondary); }
.cards { margin: 0; padding: 0; list-style: none; }
.cards li { display: grid; gap: 8px; padding: 12px 0; border-top: 1px solid var(--line); }
.cards header { justify-content: space-between; }
.cards header label { display: inline-flex; align-items: center; font-weight: 600; }
.body-text { white-space: pre-wrap; overflow-wrap: anywhere; margin: 8px 0; }
.wiki-btn { padding: 5px 9px; border: 1px solid var(--line); border-radius: 5px; color: inherit; background: transparent; cursor: pointer; }
.wiki-btn:disabled { opacity: .55; cursor: default; }
.notice { color: var(--danger, #b32323); }
audio { max-width: 100%; }
</style>
