<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { AuthApiError } from '@/api/auth'
import type { StudyCitation } from '@/api/study'
import {
  appendNote, createNote, deleteNote, editNote, exportNoteMarkdown, fetchNote, fetchNotes,
  type StudyNote, type StudyNoteExport,
} from '@/api/study4b'
import ConfirmDialog from '@/components/common/ConfirmDialog.vue'

export interface NoteSeed {
  title: string
  excerpt: string
  turnId?: string
  citationIds?: string[]
  cardId?: string
}

const props = defineProps<{ workspaceId: string; seed?: NoteSeed }>()
const emit = defineEmits<{ seek: [citation: StudyCitation]; seedUsed: [] }>()

const notes = ref<StudyNote[]>([])
const loading = ref(true)
const busy = ref(false)
const error = ref('')
const notice = ref('')
const conflictVersion = ref<number>()
const activeNote = ref<StudyNote | null>(null)
const draftTitle = ref('')
const draftBody = ref('')
const lastExport = ref<StudyNoteExport | null>(null)
const deleteTarget = ref<StudyNote | null>(null)
const pendingSeed = ref<NoteSeed | null>(null)

function showError(cause: unknown) {
  error.value = cause instanceof AuthApiError ? cause.message : '操作失败，请重试'
  const version = cause instanceof AuthApiError ? cause.details?.latestVersion : undefined
  if (typeof version === 'number') conflictVersion.value = version
}

function selectNote(note: StudyNote) {
  activeNote.value = note
  draftTitle.value = note.title
  draftBody.value = note.body
  conflictVersion.value = undefined
  error.value = ''
  notice.value = ''
  lastExport.value = null
}

function startNew() {
  activeNote.value = null
  draftTitle.value = pendingSeed.value?.title ?? ''
  draftBody.value = pendingSeed.value?.excerpt ?? ''
  conflictVersion.value = undefined
  error.value = ''
  notice.value = ''
  lastExport.value = null
}

async function refresh() {
  loading.value = true
  error.value = ''
  try {
    const res = await fetchNotes(props.workspaceId)
    notes.value = res.items
    if (activeNote.value) {
      const updated = res.items.find(n => n.noteId === activeNote.value!.noteId)
      if (updated && !conflictVersion.value) selectNote(updated)
    } else if (!pendingSeed.value && res.items[0]) {
      selectNote(res.items[0])
    }
  } catch (cause) {
    showError(cause)
  } finally {
    loading.value = false
  }
}

watch(() => props.seed, (seed) => {
  if (!seed) return
  pendingSeed.value = seed
  emit('seedUsed')
  if (!activeNote.value) {
    draftTitle.value = seed.title
    draftBody.value = seed.excerpt
  }
}, { immediate: true })

onMounted(() => { void refresh() })

async function run(fn: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  notice.value = ''
  conflictVersion.value = undefined
  try { await fn() } catch (cause) { showError(cause) } finally { busy.value = false }
}

async function save() {
  if (!draftTitle.value.trim()) return
  await run(async () => {
    if (activeNote.value) {
      const saved = await editNote(activeNote.value.noteId, activeNote.value.version, {
        title: draftTitle.value.trim(),
        body: draftBody.value,
      })
      notes.value = [saved, ...notes.value.filter(n => n.noteId !== saved.noteId)]
      selectNote(saved)
      notice.value = '已保存'
    } else {
      const seed = pendingSeed.value
      const created = await createNote(props.workspaceId, {
        title: draftTitle.value.trim(),
        body: draftBody.value,
        turnId: seed?.turnId,
        citationIds: seed?.citationIds,
        cardId: seed?.cardId,
      })
      pendingSeed.value = null
      notes.value = [created, ...notes.value]
      selectNote(created)
      notice.value = '已创建笔记'
    }
  })
}

async function appendSeedToActive() {
  if (!activeNote.value || !pendingSeed.value) return
  const seed = pendingSeed.value
  await run(async () => {
    const updated = await appendNote(activeNote.value!.noteId, {
      version: activeNote.value!.version,
      excerpt: seed.excerpt,
      turnId: seed.turnId,
      citationIds: seed.citationIds,
      cardId: seed.cardId,
    })
    pendingSeed.value = null
    notes.value = [updated, ...notes.value.filter(n => n.noteId !== updated.noteId)]
    selectNote(updated)
    notice.value = '已追加摘录'
  })
}

async function handleExport() {
  if (!activeNote.value) return
  await run(async () => {
    lastExport.value = await exportNoteMarkdown(activeNote.value!.noteId)
    notice.value = `已导出 ${lastExport.value.fileName}`
  })
}

async function confirmDelete() {
  const target = deleteTarget.value
  if (!target) return
  await run(async () => {
    await deleteNote(target.noteId, target.version)
    notes.value = notes.value.filter(n => n.noteId !== target.noteId)
    deleteTarget.value = null
    if (activeNote.value?.noteId === target.noteId) {
      activeNote.value = null
      if (notes.value[0]) selectNote(notes.value[0])
      else startNew()
    }
  })
}

async function openAnchor(citationId: string) {
  if (!activeNote.value) return
  await run(async () => {
    const fresh = await fetchNote(activeNote.value!.noteId)
    notes.value = notes.value.map(n => n.noteId === fresh.noteId ? fresh : n)
    activeNote.value = fresh
    const target = fresh.anchors.find(a => a.citationId === citationId)
    if (target?.clickable) emit('seek', target)
    else error.value = '这条来源已不可回看'
  })
}

function useLatestVersion() {
  if (!activeNote.value || !conflictVersion.value) return
  activeNote.value = { ...activeNote.value, version: conflictVersion.value }
  conflictVersion.value = undefined
  error.value = ''
}

function formatClock(ms: number) {
  const total = Math.max(0, Math.floor(ms / 1000))
  return `${Math.floor(total / 60)}:${String(total % 60).padStart(2, '0')}`
}
</script>

<template>
  <div class="notes-panel">
    <p v-if="error" class="notice" role="alert">{{ error }}</p>
    <p v-if="notice" class="ok" role="status">{{ notice }}</p>
    <button v-if="conflictVersion && activeNote" class="note-btn" type="button" @click="useLatestVersion">
      保留草稿并采用 v{{ conflictVersion }}
    </button>

    <section v-if="pendingSeed" class="note-card seed-card">
      <header>
        <strong>待追加摘录：{{ pendingSeed.title }}</strong>
        <button class="note-btn" type="button" @click="pendingSeed = null">忽略</button>
      </header>
      <div class="actions">
        <button v-if="activeNote" class="primary" type="button" :disabled="busy" @click="appendSeedToActive">
          追加到「{{ activeNote.title }}」
        </button>
        <button class="note-btn" type="button" :disabled="busy" @click="startNew">新建笔记并填入</button>
      </div>
    </section>

    <section class="note-card">
      <header class="card-head">
        <h3>课程笔记</h3>
        <button class="note-btn" type="button" :disabled="busy" @click="startNew">+ 新建笔记</button>
      </header>
      <p v-if="loading">正在加载…</p>
      <p v-else-if="!notes.length" class="muted">暂无笔记</p>
      <div v-else class="note-tabs">
        <button
          v-for="item in notes"
          :key="item.noteId"
          type="button"
          class="note-chip"
          :class="{ active: activeNote?.noteId === item.noteId }"
          @click="selectNote(item)"
        >{{ item.title }}</button>
      </div>

      <form class="editor" @submit.prevent="save">
        <label>标题
          <input v-model="draftTitle" maxlength="255" placeholder="输入笔记标题" required>
        </label>
        <label>正文（Markdown）
          <textarea v-model="draftBody" maxlength="60000" rows="10" placeholder="记录要点与跨集梳理…"></textarea>
        </label>
        <div class="actions">
          <button class="primary" type="submit" :disabled="busy || !draftTitle.trim()">
            {{ activeNote ? `保存（v${activeNote.version}）` : '创建笔记' }}
          </button>
          <button v-if="activeNote" class="note-btn" type="button" :disabled="busy" @click="handleExport">
            导出 Markdown
          </button>
          <button v-if="activeNote" class="note-btn danger" type="button" :disabled="busy" @click="deleteTarget = activeNote">
            删除
          </button>
          <RouterLink v-if="lastExport" class="note-link" :to="{ name: 'artifacts', query: { workspaceId } }">
            前往成果库下载
          </RouterLink>
        </div>
      </form>
    </section>

    <section v-if="activeNote && activeNote.anchors.length" class="note-card">
      <h3>来源锚点（{{ activeNote.anchors.length }}）</h3>
      <ul class="anchor-list">
        <li v-for="anchor in activeNote.anchors" :key="anchor.citationId + ':' + anchor.startMs">
          <button
            class="note-btn anchor-btn"
            type="button"
            :disabled="busy || !anchor.clickable"
            @click="openAnchor(anchor.citationId)"
          >
            <span class="mono">{{ formatClock(anchor.focus?.startMs ?? anchor.startMs) }}</span>
            <span>{{ anchor.mediaTitle }}</span>
            <span v-if="!anchor.clickable" class="muted">来源不可用</span>
          </button>
          <small>{{ anchor.focus?.quote ?? anchor.quote }}</small>
        </li>
      </ul>
    </section>

    <ConfirmDialog
      :open="deleteTarget !== null"
      title="删除笔记"
      :message="deleteTarget?.title || ''"
      confirm-label="删除"
      danger
      :loading="busy"
      :error="error"
      @cancel="deleteTarget = null"
      @confirm="confirmDelete"
    />
  </div>
</template>

<style scoped>
.notes-panel { display: grid; gap: 14px; padding: 16px; color: var(--text); font-size: var(--fs-body); line-height: 1.72; }
.note-card { display: grid; gap: 12px; padding: 16px; border: 1px solid var(--line); border-radius: 10px; background: var(--surface); }
.seed-card { border-color: var(--amber); }
.card-head, .seed-card header { display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; }
h3, p { margin: 0; }
h3 { font-size: var(--fs-card-title); }
.note-tabs { display: flex; gap: 8px; flex-wrap: wrap; }
.note-chip { padding: 6px 12px; border: 1px solid var(--line); border-radius: 7px; background: transparent; color: inherit; cursor: pointer; font-size: var(--fs-meta); }
.note-chip.active { border-color: var(--amber); font-weight: 600; }
.editor { display: grid; gap: 10px; }
label { display: grid; gap: 6px; font-size: var(--fs-meta); }
input, textarea { width: 100%; padding: 9px 10px; border: 1px solid var(--line); border-radius: 7px; color: inherit; background: var(--bg); font: inherit; font-size: var(--fs-body); line-height: 1.65; }
textarea { resize: vertical; }
.actions { display: flex; gap: 8px; flex-wrap: wrap; align-items: center; }
.note-btn { padding: 6px 12px; border: 1px solid var(--line); border-radius: 7px; background: transparent; color: inherit; cursor: pointer; font-size: var(--fs-meta); }
.note-btn.danger { color: var(--danger, #b32323); }
.note-btn:disabled { opacity: 0.5; cursor: default; }
.note-link { color: var(--amber); font-size: var(--fs-meta); }
.anchor-list { margin: 0; padding: 0; list-style: none; display: grid; gap: 10px; }
.anchor-list li { display: grid; gap: 4px; }
.anchor-btn { display: inline-flex; gap: 8px; align-items: center; justify-self: start; flex-wrap: wrap; }
small, .muted { color: var(--text-secondary); font-size: var(--fs-meta); }
.notice { color: var(--danger, #b32323); }
.ok { color: var(--ok, #16794f); }
</style>
