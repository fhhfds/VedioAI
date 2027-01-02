import { apiRequest, fetchCsrf, taskRequest } from './auth'
import type { StudyCitation } from './study'
import type { WikiCard, WikiKind } from './wiki'

export interface StudyNote {
  noteId: string
  workspaceId: string
  title: string
  body: string
  version: number
  anchors: StudyCitation[]
  createdAt: string
  updatedAt: string
}

export interface StudyNoteExport {
  artifactId: string
  fileName: string
  sizeBytes: number
  version: number
}

export interface QuizOption {
  key: string
  text: string
}

export interface QuizJob {
  jobId: string
  workspaceId: string
  sourceType: 'CARDS' | 'MEDIA'
  itemCount: number
  status: 'QUEUED' | 'RUNNING' | 'COMPLETED' | 'FAILED' | 'UNKNOWN'
  failureCode: string | null
  createdAt: string
  updatedAt: string
}

export interface QuizItem {
  itemId: string
  jobId: string
  kind: 'SINGLE_CHOICE' | 'TRUE_FALSE'
  stem: string
  options: QuizOption[]
  attempted: boolean
  lastCorrect: boolean | null
  wrongCount: number
  createdAt: string
}

export interface QuizAttempt {
  attemptId: string
  itemId: string
  selectedOption: string
  correct: boolean
  correctOption: string
  explanation: string
  anchors: StudyCitation[]
  createdAt: string
}

export interface ExtractJob {
  jobId: string
  workspaceId: string
  mediaId: string
  mediaTitle: string
  indexVersion: number
  status: 'QUEUED' | 'RUNNING' | 'COMPLETED' | 'FAILED' | 'UNKNOWN'
  failureCode: string | null
  candidateCount: number
  pendingCount: number
  createdAt: string
  updatedAt: string
}

export interface ExtractCandidate {
  candidateId: string
  jobId: string
  workspaceId: string
  mediaId: string
  mediaTitle: string
  kind: WikiKind
  title: string
  body: string
  anchors: StudyCitation[]
  status: 'PENDING' | 'SAVED' | 'MERGED' | 'IGNORED'
  targetCardId: string | null
}

export type CardRelationType = 'RELATED' | 'PREREQUISITE' | 'CONTRASTS'

export interface CardRelation {
  direction: 'OUT' | 'IN'
  relationType: CardRelationType
  cardId: string
  kind: WikiKind
  title: string
}

export interface StudyTaskItem {
  taskId: string
  kind: 'INDEX' | 'AUDIO' | 'EXTRACT' | 'QUIZ'
  title: string
  status: string
  stage: string
  failureCode: string | null
  workspaceId: string | null
  workspaceName: string | null
  mediaId: string | null
  tab: 'chat' | 'wiki' | 'notes' | 'quiz'
  progress: number | null
  updatedAt: string
}

function ws(workspaceId: string) { return `/api/study/workspaces/${encodeURIComponent(workspaceId)}` }

async function mutate<T>(path: string, method: string, body?: unknown, idempotent = false): Promise<T> {
  const csrf = await fetchCsrf()
  const init: RequestInit = {
    method,
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: body === undefined ? undefined : JSON.stringify(body),
  }
  return idempotent ? taskRequest<T>(path, init) : apiRequest<T>(path, init)
}

// Notes
export function fetchNotes(workspaceId: string) {
  return apiRequest<{ items: StudyNote[] }>(`${ws(workspaceId)}/notes`)
}
export function fetchNote(noteId: string) {
  return apiRequest<StudyNote>(`/api/study/notes/${encodeURIComponent(noteId)}`)
}
export function createNote(workspaceId: string, input: {
  title: string; body: string; turnId?: string; citationIds?: string[]; cardId?: string
}) {
  return mutate<StudyNote>(`${ws(workspaceId)}/notes`, 'POST', input, true)
}
export function editNote(noteId: string, version: number, input: { title: string; body: string }) {
  return mutate<StudyNote>(`/api/study/notes/${encodeURIComponent(noteId)}`, 'PATCH', { ...input, version })
}
export function appendNote(noteId: string, input: {
  version: number; excerpt?: string; turnId?: string; citationIds?: string[]; cardId?: string
}) {
  return mutate<StudyNote>(`/api/study/notes/${encodeURIComponent(noteId)}/append`, 'POST', input)
}
export function deleteNote(noteId: string, version: number) {
  return mutate<void>(`/api/study/notes/${encodeURIComponent(noteId)}?expectedVersion=${version}`, 'DELETE')
}
export function exportNoteMarkdown(noteId: string) {
  return mutate<StudyNoteExport>(`/api/study/notes/${encodeURIComponent(noteId)}/export`, 'POST', undefined, true)
}

// Quiz
export function fetchQuizJobs(workspaceId: string) {
  return apiRequest<{ items: QuizJob[] }>(`${ws(workspaceId)}/quiz-jobs`)
}
export function fetchQuizJob(jobId: string) {
  return apiRequest<QuizJob>(`/api/study/quiz-jobs/${encodeURIComponent(jobId)}`)
}
export function createQuizJob(workspaceId: string, input: {
  cards?: Pick<WikiCard, 'cardId' | 'version'>[]; mediaIds?: string[]; count?: number
}) {
  return mutate<QuizJob>(`${ws(workspaceId)}/quiz-jobs`, 'POST', input, true)
}
export function fetchQuizItems(workspaceId: string, wrongOnly = false) {
  return apiRequest<{ items: QuizItem[] }>(`${ws(workspaceId)}/quiz-items?wrongOnly=${wrongOnly}`)
}
export function submitQuizAttempt(itemId: string, selectedOption: string, idempotencyKey?: string) {
  return mutateWithKey<QuizAttempt>(`/api/study/quiz-items/${encodeURIComponent(itemId)}/attempts`,
    { selectedOption }, idempotencyKey)
}
async function mutateWithKey<T>(path: string, body: unknown, key?: string): Promise<T> {
  if (!key) return mutate<T>(path, 'POST', body, true)
  const csrf = await fetchCsrf()
  return apiRequest<T>(path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token, 'Idempotency-Key': key },
    body: JSON.stringify(body),
  })
}
export function fetchQuizAttempts(workspaceId: string, wrongOnly = false) {
  return apiRequest<{ items: QuizAttempt[] }>(`${ws(workspaceId)}/quiz-attempts?wrongOnly=${wrongOnly}`)
}

// Wiki extraction & candidates
export function fetchExtractJobs(workspaceId: string) {
  return apiRequest<{ items: ExtractJob[] }>(`${ws(workspaceId)}/wiki-extract-jobs`)
}
export function createExtractJob(workspaceId: string, mediaId: string) {
  return mutate<ExtractJob>(`${ws(workspaceId)}/wiki-extract-jobs`, 'POST', { mediaId }, true)
}
export function fetchExtractDetail(jobId: string) {
  return apiRequest<{ job: ExtractJob; candidates: ExtractCandidate[] }>(
    `/api/study/wiki-extract-jobs/${encodeURIComponent(jobId)}`,
  )
}
export function acceptExtractCandidate(candidateId: string, input?: { kind?: WikiKind; title?: string; body?: string }) {
  return mutate<WikiCard>(`/api/study/extract-candidates/${encodeURIComponent(candidateId)}/accept`, 'POST', input ?? {}, true)
}
export function mergeExtractCandidate(candidateId: string, input: {
  targetCardId: string; expectedVersion: number; appendBody?: string
}) {
  return mutate<WikiCard>(`/api/study/extract-candidates/${encodeURIComponent(candidateId)}/merge`, 'POST', input, true)
}
export function ignoreExtractCandidate(candidateId: string) {
  return mutate<void>(`/api/study/extract-candidates/${encodeURIComponent(candidateId)}/ignore`, 'POST')
}

// Card relations
export function fetchCardRelations(cardId: string) {
  return apiRequest<{ items: CardRelation[] }>(`/api/study/cards/${encodeURIComponent(cardId)}/relations`)
}
export function addCardRelation(cardId: string, targetCardId: string, relationType: CardRelationType) {
  return mutate<{ items: CardRelation[] }>(
    `/api/study/cards/${encodeURIComponent(cardId)}/relations`, 'POST', { targetCardId, relationType },
  )
}
export function deleteCardRelation(sourceCardId: string, targetCardId: string, relationType: CardRelationType) {
  const q = new URLSearchParams({ targetCardId, relationType })
  return mutate<{ items: CardRelation[] }>(
    `/api/study/cards/${encodeURIComponent(sourceCardId)}/relations?${q.toString()}`, 'DELETE',
  )
}

// Task popover summary
export function fetchStudyTaskSummary() {
  return apiRequest<{ items: StudyTaskItem[] }>('/api/study/tasks/summary')
}
