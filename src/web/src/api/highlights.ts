import { AuthApiError, apiRequest, fetchCsrf } from './auth'

export type HighlightStatus = 'ACCEPTED' | 'PENDING' | 'REJECTED'

export interface HighlightItem {
  itemId: string
  startMs: number
  endMs: number
  title: string
  status: HighlightStatus
}

export interface HighlightSet {
  mediaId: string
  revision: number
  items: HighlightItem[]
}

export interface HighlightCandidate {
  candidateId: string
  startMs: number
  endMs: number
  title: string
  reason: string
  keywords: string[]
}

export interface HighlightCandidateJob {
  jobId: string
  mediaId: string
  status: 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED'
  stage: string
  requestedCount: number
  actualCount: number
  source: string | null
  candidates: HighlightCandidate[]
  failureCode: string | null
  failureMessage: string | null
  createdAt: string
  updatedAt: string
}

export interface HighlightRevision {
  revisionId: string
  revisionNo: number
  itemCount: number
  items: HighlightItem[]
  createdAt: string
}

export interface HighlightCandidateApply {
  set: HighlightSet
  added: number
  skipped: number
}

export interface HighlightExport {
  exportId: string
  mediaId: string
  revision: number
  status: 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED'
  stage: string
  itemCount: number
  fileName: string | null
  sizeBytes: number | null
  failureCode: string | null
  failureMessage: string | null
  downloadable: boolean
  createdAt: string
  updatedAt: string
}

export function fetchHighlightSet(mediaId: string): Promise<HighlightSet> {
  return apiRequest<HighlightSet>(
    `/api/highlights?mediaId=${encodeURIComponent(mediaId)}`,
  )
}

export async function saveHighlightSet(
  mediaId: string,
  expectedRevision: number,
  items: HighlightItem[],
): Promise<HighlightSet> {
  const csrf = await fetchCsrf()
  return apiRequest<HighlightSet>(
    `/api/highlights?mediaId=${encodeURIComponent(mediaId)}`,
    {
      method: 'PUT',
      headers: {
        'Content-Type': 'application/json',
        [csrf.headerName]: csrf.token,
      },
      body: JSON.stringify({ expectedRevision, items }),
    },
  )
}

export function fetchHighlightRevisions(mediaId: string): Promise<HighlightRevision[]> {
  return apiRequest<HighlightRevision[]>(
    `/api/highlights/revisions?mediaId=${encodeURIComponent(mediaId)}`,
  )
}

export async function createHighlightRevision(
  mediaId: string,
): Promise<HighlightRevision> {
  const csrf = await fetchCsrf()
  return apiRequest<HighlightRevision>('/api/highlights/revisions', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      [csrf.headerName]: csrf.token,
    },
    body: JSON.stringify({ mediaId }),
  })
}

export async function restoreHighlightRevision(
  revisionId: string,
  expectedRevision: number,
): Promise<{ set: HighlightSet }> {
  const csrf = await fetchCsrf()
  return apiRequest<{ set: HighlightSet }>(
    `/api/highlights/revisions/${encodeURIComponent(revisionId)}/restore`,
    {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        [csrf.headerName]: csrf.token,
      },
      body: JSON.stringify({ expectedRevision }),
    },
  )
}

export async function createHighlightCandidates(
  mediaId: string,
  count: number,
): Promise<HighlightCandidateJob> {
  const csrf = await fetchCsrf()
  return apiRequest<HighlightCandidateJob>('/api/highlights/candidate-jobs', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      [csrf.headerName]: csrf.token,
    },
    body: JSON.stringify({ mediaId, count }),
  })
}

export function fetchHighlightCandidateJob(
  jobId: string,
): Promise<HighlightCandidateJob> {
  return apiRequest<HighlightCandidateJob>(
    `/api/highlights/candidate-jobs/${encodeURIComponent(jobId)}`,
  )
}

export async function applyHighlightCandidates(
  jobId: string,
  expectedRevision: number,
  itemIds: string[],
): Promise<HighlightCandidateApply> {
  const csrf = await fetchCsrf()
  return apiRequest<HighlightCandidateApply>(
    `/api/highlights/candidate-jobs/${encodeURIComponent(jobId)}/apply`,
    {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        [csrf.headerName]: csrf.token,
      },
      body: JSON.stringify({ expectedRevision, itemIds }),
    },
  )
}

export async function createHighlightExport(
  mediaId: string,
  expectedRevision: number,
): Promise<HighlightExport> {
  const csrf = await fetchCsrf()
  return apiRequest<HighlightExport>('/api/highlights/exports', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      [csrf.headerName]: csrf.token,
    },
    body: JSON.stringify({ mediaId, expectedRevision }),
  })
}

export function fetchHighlightExport(exportId: string): Promise<HighlightExport> {
  return apiRequest<HighlightExport>(
    `/api/highlights/exports/${encodeURIComponent(exportId)}`,
  )
}

export async function downloadHighlightExport(
  exportId: string,
  fileName: string,
): Promise<void> {
  let response: Response
  try {
    response = await fetch(
      `/api/highlights/exports/${encodeURIComponent(exportId)}/download`,
      { credentials: 'same-origin' },
    )
  } catch {
    throw new AuthApiError(0, 'NETWORK_ERROR', '无法连接后端服务')
  }
  if (!response.ok) {
    if (response.status === 401 && typeof window !== 'undefined') {
      window.dispatchEvent(new Event('vedioai:auth-expired'))
    }
    let message = '下载失败'
    try {
      const payload = await response.json()
      message = payload?.error?.message || message
    } catch {
      // Keep the generic message when the response is not JSON.
    }
    throw new AuthApiError(response.status, 'DOWNLOAD_FAILED', message)
  }
  const blob = await response.blob()
  const url = URL.createObjectURL(blob)
  const anchor = document.createElement('a')
  anchor.href = url
  anchor.download = fileName || 'highlights.zip'
  document.body.appendChild(anchor)
  anchor.click()
  anchor.remove()
  URL.revokeObjectURL(url)
}