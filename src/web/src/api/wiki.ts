import { apiRequest, fetchCsrf, taskRequest } from './auth'
import type { StudyCitation } from './study'

export type WikiKind = 'CONCEPT' | 'FORMULA' | 'PITFALL' | 'EXAMPLE'
export interface WikiText { kind: WikiKind; title: string; body: string }
export interface WikiCard extends WikiText {
  cardId: string
  workspaceId: string
  turnId: string
  version: number
  manuallyEdited: boolean
  updatedAt: string
  anchors: StudyCitation[]
}
export interface AudioJob {
  jobId: string
  workspaceId: string
  status: 'SCRIPT_QUEUED' | 'SCRIPT_RUNNING' | 'DRAFT' | 'RENDER_QUEUED' | 'RENDER_RUNNING' | 'COMPLETED' | 'FAILED' | 'UNKNOWN'
  version: number
  script: string | null
  voice: string
  speed: number
  artifactId: string | null
  failureCode: string | null
}

function base(workspace: string) { return `/api/study/workspaces/${encodeURIComponent(workspace)}` }
function cardPath(id: string) { return `/api/study/cards/${encodeURIComponent(id)}` }
function jobPath(id: string) { return `/api/study/audio-jobs/${encodeURIComponent(id)}` }

async function mutate<T>(path: string, method: string, payload?: unknown, idempotent = false): Promise<T> {
  const csrf = await fetchCsrf()
  const init = {
    method,
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: payload === undefined ? undefined : JSON.stringify(payload),
  }
  return idempotent ? taskRequest<T>(path, init) : apiRequest<T>(path, init)
}

export function wikiCards(workspace: string) { return apiRequest<{ items: WikiCard[] }>(`${base(workspace)}/cards`) }
export function wikiCard(id: string) { return apiRequest<WikiCard>(cardPath(id)) }
export function createWikiCard(workspace: string, input: WikiText & { turnId: string; citationIds: string[] }) {
  return mutate<WikiCard>(`${base(workspace)}/cards`, 'POST', input, true)
}
export function editWikiCard(id: string, version: number, input: WikiText) {
  return mutate<WikiCard>(cardPath(id), 'PATCH', { ...input, version })
}
export function deleteWikiCard(id: string, version: number) {
  return mutate<void>(`${cardPath(id)}?expectedVersion=${version}`, 'DELETE')
}
export function audioJobs(workspace: string) { return apiRequest<{ items: AudioJob[] }>(`${base(workspace)}/audio-jobs`) }
export function audioJob(id: string) { return apiRequest<AudioJob>(jobPath(id)) }
export function createAudioJob(workspace: string, cards: Pick<WikiCard, 'cardId' | 'version'>[], voice: string, speed: number) {
  return mutate<AudioJob>(`${base(workspace)}/audio-jobs`, 'POST', { cards, voice, speed }, true)
}
export function editAudioScript(id: string, version: number, script: string) {
  return mutate<AudioJob>(`${jobPath(id)}/script`, 'PUT', { version, script })
}
export function renderAudioJob(id: string, version: number) {
  return mutate<AudioJob>(`${jobPath(id)}/render`, 'POST', { version }, true)
}
export function audioPlayback(id: string) { return `/api/artifacts/${encodeURIComponent(id)}/audio` }
