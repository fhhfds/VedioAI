import { apiRequest, AuthApiError, fetchCsrf, type AuthErrorResponse } from './auth'

export type StudyMemberMediaStatus = 'PROBE_PENDING' | 'READY' | 'FAILED' | 'DELETED'
export type StudyIndexStatus = 'NONE' | 'QUEUED' | 'RUNNING' | 'READY' | 'FAILED'
export type StudyTranscriptGranularity = 'NONE' | 'SEGMENT' | 'COARSE'
export type StudyTurnStatus = 'RUNNING' | 'COMPLETED' | 'FAILED' | 'CANCELLED' | 'UNKNOWN'
export type StudyEvidenceStatus = 'PENDING' | 'VERIFIED' | 'INSUFFICIENT'
export type StudyCitationUnavailableReason =
  | 'REMOVED_FROM_WORKSPACE'
  | 'MEDIA_DELETED'
  | 'MEDIA_NOT_READY'
export type StudyUsageSource = 'ACTUAL' | 'ESTIMATED' | 'UNKNOWN'

export interface StudyWorkspaceSummary {
  workspaceId: string
  name: string
  category: string | null
  version: number
  mediaCount: number
  readyIndexCount: number
  indexingCount: number
  failedIndexCount: number
  threadCount: number
  createdAt: string
  updatedAt: string
}

export interface StudyWorkspaceMember {
  mediaId: string
  displayName: string
  durationMs: number | null
  sizeBytes: number
  mediaStatus: StudyMemberMediaStatus
  sortOrder: number
  indexJobId: string | null
  indexStatus: StudyIndexStatus
  indexStage: string | null
  transcriptPartsDone?: number | null
  transcriptPartsTotal?: number | null
  indexVersion: number | null
  chunkCount: number
  transcriptGranularity: StudyTranscriptGranularity
  failureCode: string | null
  failureMessage: string | null
  indexedAt: string | null
}

export interface StudyThreadSummary {
  threadId: string
  workspaceId: string
  title: string
  model: string
  activeTurnId: string | null
  turnCount: number
  createdAt: string
  updatedAt: string
}

export interface StudyLegacyLink {
  analysisId: string
  mediaId: string
  goal: string
  status: string
  createdAt: string
}

export interface StudyWorkspaceDetail {
  workspaceId: string
  name: string
  category: string | null
  version: number
  members: StudyWorkspaceMember[]
  threads: StudyThreadSummary[]
  legacyLinks: StudyLegacyLink[]
  createdAt: string
  updatedAt: string
}

export interface StudyIndexJob {
  indexJobId: string
  mediaId: string
  indexVersion: number
  status: StudyIndexStatus
  stage: string | null
  chunkCount: number
  transcriptGranularity: StudyTranscriptGranularity
  failureCode: string | null
  failureMessage: string | null
  createdAt: string
  updatedAt: string
}

export interface StudyCitation {
  citationId: string
  chunkUid: string
  mediaId: string
  mediaTitle: string
  indexVersion: number
  transcriptVersion: string
  startMs: number
  endMs: number
  quote: string
  sourceType: 'TRANSCRIPT'
  granularity: 'SEGMENT' | 'COARSE' | 'CHUNK'
  segmentSeq?: number | null
  focus?: { startMs: number; quote: string } | null
  clickable: boolean
  unavailableReason: StudyCitationUnavailableReason | null
}

export interface StudyToolStep {
  stepId: string
  tool: string
  status: string
  summary: string
  hitCount: number | null
  durationMs: number | null
}

export interface StudyUsage {
  model: string
  inputTokens: number | null
  outputTokens: number | null
  totalTokens: number | null
  usageSource: StudyUsageSource
}

export interface StudyTurn {
  turnId: string
  threadId: string
  workspaceId: string
  question: string
  model: string
  scopeMediaIds: string[]
  status: StudyTurnStatus
  evidenceStatus: StudyEvidenceStatus
  answer: string | null
  citations: StudyCitation[]
  toolSteps: StudyToolStep[]
  usage: StudyUsage | null
  failureCode: string | null
  failureMessage: string | null
  cancelRequested: boolean
  createdAt: string
  finishedAt: string | null
}

export interface StudyMessage {
  turnId: string
  role: 'USER' | 'ASSISTANT'
  content: string
  citations: StudyCitation[]
  toolSteps: StudyToolStep[]
  usage: StudyUsage | null
  createdAt: string
}

export interface StudyThreadDetail {
  threadId: string
  workspaceId: string
  title: string
  model: string
  activeTurn: StudyTurn | null
  turns: StudyTurn[]
  messages: StudyMessage[]
  createdAt: string
  updatedAt: string
}

export interface StudyUsageScenarioSummary {
  scenario: string
  callCount: number
  actualTokens: number
  estimatedTokens: number
  unknownCalls: number
}

export interface StudyUsageSummary {
  dailyTokenLimit: number
  todayUsedTokens: number
  todayRemainingTokens: number
  todayActualTokens: number
  todayEstimatedTokens: number
  todayUnknownCalls: number
  inFlightCalls: number
  maxConcurrentCalls: number
  scenarios: StudyUsageScenarioSummary[]
}

export interface CreateStudyWorkspaceInput {
  name: string
  category?: string
  mediaIds: string[]
}

export interface UpdateStudyWorkspaceInput {
  name: string
  category?: string
  mediaIds: string[]
  expectedVersion: number
}

export interface StudyWorkspaceImportItem {
  localWorkspaceId: string
  name: string
  category?: string
  mediaIds: string[]
  legacyAnalysisIds?: string[]
}

export interface StudyWorkspaceImportResult {
  imported: StudyWorkspaceSummary[]
  skippedCount: number
  filteredMediaCount: number
}

export interface CreateStudyThreadInput {
  title?: string
  model?: string
}

export interface AskStudyThreadInput {
  question: string
  model?: string
  scopeMediaIds?: string[]
}

export interface StudySseTurnEvent {
  turnId: string
  threadId: string
  status: StudyTurnStatus
  reused: boolean
}

export interface StudySseToolStartEvent {
  stepId: string
  tool: string
  summary: string
}

export interface StudySseToolDoneEvent {
  stepId: string
  tool: string
  status: string
  summary: string
  hitCount: number | null
  durationMs: number | null
}

export interface StudySseTokenEvent {
  text: string
}

export interface StudySseCitationsEvent {
  evidenceStatus: StudyEvidenceStatus
  citations: StudyCitation[]
}

export interface StudySseErrorEvent {
  turnId?: string | null
  code: string
  message: string
  status?: StudyTurnStatus | null
}

export interface StudyAskCallbacks {
  onTurn?: (event: StudySseTurnEvent) => void
  onToolStart?: (event: StudySseToolStartEvent) => void
  onToolDone?: (event: StudySseToolDoneEvent) => void
  onToken?: (event: StudySseTokenEvent) => void
  onCitations?: (event: StudySseCitationsEvent) => void
  onDone?: (turn: StudyTurn) => void
  onError?: (event: StudySseErrorEvent) => void
  onPollUpdate?: (turn: StudyTurn) => void
}

export interface StudyAskOptions {
  idempotencyKey?: string
  signal?: AbortSignal
  callbacks?: StudyAskCallbacks
}

export interface SseFrame {
  event: string
  data: string
}

export function createIdempotencyKey(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  const bytes = new Uint8Array(16)
  if (typeof crypto !== 'undefined' && typeof crypto.getRandomValues === 'function') {
    crypto.getRandomValues(bytes)
  } else {
    for (let i = 0; i < bytes.length; i += 1) {
      bytes[i] = Math.floor(Math.random() * 256)
    }
  }
  return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('')
}

/**
 * Incremental WHATWG-compliant SSE parser handling arbitrary chunk boundaries,
 * CRLF/LF endings, multi-line `data:` payloads, and comment keepalives.
 */
export function createSseParser(onFrame: (frame: SseFrame) => void) {
  let buffer = ''
  let eventName = ''
  let dataLines: string[] = []

  function dispatch() {
    if (dataLines.length === 0) {
      eventName = ''
      return
    }
    const frame: SseFrame = {
      event: eventName || 'message',
      data: dataLines.join('\n'),
    }
    eventName = ''
    dataLines = []
    onFrame(frame)
  }

  function processLine(line: string) {
    if (line === '') {
      dispatch()
      return
    }
    if (line.startsWith(':')) return
    const colon = line.indexOf(':')
    const field = colon === -1 ? line : line.slice(0, colon)
    let value = colon === -1 ? '' : line.slice(colon + 1)
    if (value.startsWith(' ')) value = value.slice(1)

    if (field === 'event') {
      eventName = value
    } else if (field === 'data') {
      dataLines.push(value)
    }
  }

  function feed(chunk: string) {
    buffer += chunk
    let lineEnd = buffer.indexOf('\n')
    while (lineEnd !== -1) {
      let line = buffer.slice(0, lineEnd)
      buffer = buffer.slice(lineEnd + 1)
      if (line.endsWith('\r')) line = line.slice(0, -1)
      processLine(line)
      lineEnd = buffer.indexOf('\n')
    }
  }

  function flush() {
    if (buffer.length > 0) {
      const line = buffer.endsWith('\r') ? buffer.slice(0, -1) : buffer
      buffer = ''
      processLine(line)
    }
    dispatch()
  }

  return { feed, flush }
}

async function csrfJsonHeaders(extra: Record<string, string> = {}): Promise<Record<string, string>> {
  const csrf = await fetchCsrf()
  return {
    'Content-Type': 'application/json',
    [csrf.headerName]: csrf.token,
    ...extra,
  }
}

export function fetchStudyWorkspaces(): Promise<{ items: StudyWorkspaceSummary[] }> {
  return apiRequest<{ items: StudyWorkspaceSummary[] }>('/api/study/workspaces')
}

export async function createStudyWorkspace(
  input: CreateStudyWorkspaceInput,
): Promise<StudyWorkspaceDetail> {
  return apiRequest<StudyWorkspaceDetail>('/api/study/workspaces', {
    method: 'POST',
    headers: await csrfJsonHeaders(),
    body: JSON.stringify(input),
  })
}

export async function importStudyWorkspaces(
  items: StudyWorkspaceImportItem[],
): Promise<StudyWorkspaceImportResult> {
  return apiRequest<StudyWorkspaceImportResult>('/api/study/workspaces/imports', {
    method: 'POST',
    headers: await csrfJsonHeaders(),
    body: JSON.stringify({ items }),
  })
}

export function fetchStudyWorkspace(workspaceId: string): Promise<StudyWorkspaceDetail> {
  return apiRequest<StudyWorkspaceDetail>(
    `/api/study/workspaces/${encodeURIComponent(workspaceId)}`,
  )
}

export async function updateStudyWorkspace(
  workspaceId: string,
  input: UpdateStudyWorkspaceInput,
): Promise<StudyWorkspaceDetail> {
  return apiRequest<StudyWorkspaceDetail>(
    `/api/study/workspaces/${encodeURIComponent(workspaceId)}`,
    {
      method: 'PUT',
      headers: await csrfJsonHeaders(),
      body: JSON.stringify(input),
    },
  )
}

export async function deleteStudyWorkspace(workspaceId: string): Promise<void> {
  const csrf = await fetchCsrf()
  await apiRequest<void>(`/api/study/workspaces/${encodeURIComponent(workspaceId)}`, {
    method: 'DELETE',
    headers: { [csrf.headerName]: csrf.token },
  })
}

export async function triggerStudyIndexJob(
  workspaceId: string,
  mediaId: string,
  forceRebuild = false,
): Promise<StudyIndexJob> {
  return apiRequest<StudyIndexJob>(
    `/api/study/workspaces/${encodeURIComponent(workspaceId)}/media/${encodeURIComponent(mediaId)}/index-jobs`,
    {
      method: 'POST',
      headers: await csrfJsonHeaders(),
      body: JSON.stringify({ forceRebuild }),
    },
  )
}

export function fetchStudyThreads(
  workspaceId: string,
): Promise<{ items: StudyThreadSummary[] }> {
  return apiRequest<{ items: StudyThreadSummary[] }>(
    `/api/study/workspaces/${encodeURIComponent(workspaceId)}/threads`,
  )
}

export async function createStudyThread(
  workspaceId: string,
  input: CreateStudyThreadInput = {},
): Promise<StudyThreadDetail> {
  return apiRequest<StudyThreadDetail>(
    `/api/study/workspaces/${encodeURIComponent(workspaceId)}/threads`,
    {
      method: 'POST',
      headers: await csrfJsonHeaders(),
      body: JSON.stringify(input),
    },
  )
}

export function fetchStudyThread(threadId: string): Promise<StudyThreadDetail> {
  return apiRequest<StudyThreadDetail>(
    `/api/study/threads/${encodeURIComponent(threadId)}`,
  )
}

export function fetchStudyTurn(turnId: string): Promise<StudyTurn> {
  return apiRequest<StudyTurn>(`/api/study/turns/${encodeURIComponent(turnId)}`)
}

export async function cancelStudyTurn(turnId: string): Promise<StudyTurn> {
  const csrf = await fetchCsrf()
  return apiRequest<StudyTurn>(`/api/study/turns/${encodeURIComponent(turnId)}/cancel`, {
    method: 'POST',
    headers: { [csrf.headerName]: csrf.token },
  })
}

export function fetchStudyUsageSummary(): Promise<StudyUsageSummary> {
  return apiRequest<StudyUsageSummary>('/api/study/usage/summary')
}

function waitDelay(ms: number, signal?: AbortSignal): Promise<boolean> {
  if (signal?.aborted) return Promise.resolve(false)
  return new Promise((resolve) => {
    const timer = window.setTimeout(() => {
      signal?.removeEventListener('abort', onAbort)
      resolve(true)
    }, ms)
    function onAbort() {
      window.clearTimeout(timer)
      resolve(false)
    }
    signal?.addEventListener('abort', onAbort, { once: true })
  })
}

export async function pollStudyTurnUntilTerminal(
  turnId: string,
  options: {
    signal?: AbortSignal
    intervalMs?: number
    onUpdate?: (turn: StudyTurn) => void
    onDone?: (turn: StudyTurn) => void
  } = {},
): Promise<StudyTurn | null> {
  const intervalMs = options.intervalMs ?? 1200
  let consecutiveErrors = 0

  while (!options.signal?.aborted) {
    try {
      const turn = await fetchStudyTurn(turnId)
      if (options.signal?.aborted) return null
      consecutiveErrors = 0
      options.onUpdate?.(turn)
      if (turn.status !== 'RUNNING') {
        options.onDone?.(turn)
        return turn
      }
    } catch (error) {
      if (options.signal?.aborted) return null
      if (error instanceof AuthApiError && error.status >= 400 && error.status < 500 && error.status !== 408 && error.status !== 429) {
        throw error
      }
      consecutiveErrors += 1
      if (consecutiveErrors >= 5) {
        throw error
      }
    }

    const ok = await waitDelay(consecutiveErrors > 0 ? intervalMs * 2 : intervalMs, options.signal)
    if (!ok) return null
  }

  return null
}

function parseJsonSafe<T>(raw: string): T | null {
  try {
    return JSON.parse(raw) as T
  } catch {
    return null
  }
}

export async function askStudyThreadStream(
  threadId: string,
  input: AskStudyThreadInput,
  options: StudyAskOptions = {},
): Promise<StudyTurn | null> {
  const csrf = await fetchCsrf()
  const key = options.idempotencyKey || createIdempotencyKey()
  const callbacks = options.callbacks ?? {}

  let response: Response
  try {
    response = await fetch(`/api/study/threads/${encodeURIComponent(threadId)}/ask`, {
      method: 'POST',
      credentials: 'same-origin',
      signal: options.signal,
      headers: {
        Accept: 'text/event-stream, application/json',
        'Content-Type': 'application/json',
        [csrf.headerName]: csrf.token,
        'Idempotency-Key': key,
      },
      body: JSON.stringify(input),
    })
  } catch (error) {
    if (options.signal?.aborted) return null
    throw new AuthApiError(0, 'NETWORK_ERROR', '无法连接后端服务，请确认后端已启动')
  }

  if (!response.ok) {
    const text = await response.text().catch(() => '')
    const payload = parseJsonSafe<AuthErrorResponse>(text)
    if (response.status === 401 && typeof window !== 'undefined') {
      window.dispatchEvent(new Event('vedioai:auth-expired'))
    }

    const error = payload?.error
    if (response.status === 409 && error?.code === 'REQUEST_IN_PROGRESS') {
      const turnId = typeof error.details?.turnId === 'string' ? error.details.turnId : ''
      if (turnId) {
        callbacks.onTurn?.({
          turnId,
          threadId,
          status: 'RUNNING',
          reused: true,
        })
        return pollStudyTurnUntilTerminal(turnId, {
          signal: options.signal,
          onUpdate: callbacks.onPollUpdate,
          onDone: callbacks.onDone,
        })
      }
    }

    throw new AuthApiError(
      response.status,
      error?.code || 'REQUEST_FAILED',
      error?.message || `请求失败（HTTP ${response.status}）`,
      error?.details || null,
    )
  }

  if (!response.body) {
    throw new AuthApiError(0, 'NETWORK_ERROR', '流式连接不可用，请重试')
  }

  let receivedTurnId: string | null = null
  let terminalTurn: StudyTurn | null = null
  let terminalError: StudySseErrorEvent | null = null

  const parser = createSseParser((frame) => {
    const payload = parseJsonSafe<unknown>(frame.data)
    if (payload === null) return

    switch (frame.event) {
      case 'turn': {
        const evt = payload as StudySseTurnEvent
        if (evt.turnId) receivedTurnId = evt.turnId
        callbacks.onTurn?.(evt)
        break
      }
      case 'tool_start':
        callbacks.onToolStart?.(payload as StudySseToolStartEvent)
        break
      case 'tool_done':
        callbacks.onToolDone?.(payload as StudySseToolDoneEvent)
        break
      case 'token':
        callbacks.onToken?.(payload as StudySseTokenEvent)
        break
      case 'citations':
        callbacks.onCitations?.(payload as StudySseCitationsEvent)
        break
      case 'done': {
        const turn = payload as StudyTurn
        if (turn.turnId) receivedTurnId = turn.turnId
        terminalTurn = turn
        callbacks.onDone?.(turn)
        break
      }
      case 'error': {
        const evt = payload as StudySseErrorEvent
        if (evt.turnId) receivedTurnId = evt.turnId
        terminalError = evt
        callbacks.onError?.(evt)
        break
      }
      default:
        break
    }
  })

  const reader = response.body.getReader()
  const decoder = new TextDecoder('utf-8')
  let streamDisconnected = false

  try {
    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      if (value) {
        parser.feed(decoder.decode(value, { stream: true }))
      }
    }
    parser.feed(decoder.decode())
    parser.flush()
  } catch {
    if (options.signal?.aborted) return null
    streamDisconnected = true
  } finally {
    reader.releaseLock()
  }

  if (options.signal?.aborted) return null
  if (terminalTurn) return terminalTurn
  if (terminalError) {
    const err = terminalError as StudySseErrorEvent
    throw new AuthApiError(
      0,
      err.code || 'STREAM_ERROR',
      err.message || '回答生成失败',
      err.turnId ? { turnId: err.turnId, status: err.status ?? null } : null,
    )
  }

  // Stream ended or dropped before terminal event; recover via polling if turnId is known.
  if (receivedTurnId) {
    return pollStudyTurnUntilTerminal(receivedTurnId, {
      signal: options.signal,
      onUpdate: callbacks.onPollUpdate,
      onDone: callbacks.onDone,
    })
  }

  throw new AuthApiError(
    0,
    'NETWORK_ERROR',
    streamDisconnected ? '连接已中断，请重试' : '响应提前结束，请重试',
  )
}
