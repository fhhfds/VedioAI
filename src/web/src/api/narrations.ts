import { AuthApiError, apiRequest, fetchCsrf } from './auth'

export interface NarrationSegment {
  segmentId: string
  startMs: number
  endMs: number
  text: string
}

export interface NarrationProject {
  projectId: string
  mediaId: string
  status: 'DRAFT' | 'QUEUED' | 'GENERATING' | 'READY' | 'FAILED'
  revision: number
  voice: string
  speed: number
  duckingDb: number
  scriptSource: string | null
  scriptNote: string | null
  scriptError: string | null
  segments: NarrationSegment[]
  createdAt: string
  updatedAt: string
}

export interface NarrationRender {
  renderId: string
  projectId: string
  mediaId: string
  revision: number
  status: 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED'
  stage: string
  segmentCount: number
  fileName: string | null
  sizeBytes: number | null
  failureCode: string | null
  failureMessage: string | null
  downloadable: boolean
  createdAt: string
  updatedAt: string
}

export function fetchNarration(mediaId: string): Promise<NarrationProject | null> {
  return apiRequest<NarrationProject | null>(
    `/api/narrations?mediaId=${encodeURIComponent(mediaId)}`,
  )
}

export async function createNarration(mediaId: string): Promise<NarrationProject> {
  const csrf = await fetchCsrf()
  return apiRequest<NarrationProject>('/api/narrations', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      [csrf.headerName]: csrf.token,
    },
    body: JSON.stringify({ mediaId }),
  })
}

export function fetchNarrationById(projectId: string): Promise<NarrationProject> {
  return apiRequest<NarrationProject>(
    `/api/narrations/${encodeURIComponent(projectId)}`,
  )
}

export async function saveNarration(
  projectId: string,
  expectedRevision: number,
  voice: string,
  speed: number,
  duckingDb: number,
  segments: NarrationSegment[],
): Promise<NarrationProject> {
  const csrf = await fetchCsrf()
  return apiRequest<NarrationProject>(
    `/api/narrations/${encodeURIComponent(projectId)}`,
    {
      method: 'PUT',
      headers: {
        'Content-Type': 'application/json',
        [csrf.headerName]: csrf.token,
      },
      body: JSON.stringify({
        expectedRevision,
        voice,
        speed,
        duckingDb,
        segments,
      }),
    },
  )
}

export async function generateNarration(projectId: string): Promise<NarrationProject> {
  const csrf = await fetchCsrf()
  return apiRequest<NarrationProject>(
    `/api/narrations/${encodeURIComponent(projectId)}/generate`,
    {
      method: 'POST',
      headers: { [csrf.headerName]: csrf.token },
    },
  )
}

export async function createNarrationRender(
  projectId: string,
  expectedRevision: number,
): Promise<NarrationRender> {
  const csrf = await fetchCsrf()
  return apiRequest<NarrationRender>(
    `/api/narrations/${encodeURIComponent(projectId)}/renders`,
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

export function fetchNarrationRender(renderId: string): Promise<NarrationRender> {
  return apiRequest<NarrationRender>(
    `/api/narrations/renders/${encodeURIComponent(renderId)}`,
  )
}

export async function downloadNarrationRender(
  renderId: string,
  fileName: string,
): Promise<void> {
  let response: Response
  try {
    response = await fetch(
      `/api/narrations/renders/${encodeURIComponent(renderId)}/download`,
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
  anchor.download = fileName || 'narration.mp4'
  document.body.appendChild(anchor)
  anchor.click()
  anchor.remove()
  URL.revokeObjectURL(url)
}