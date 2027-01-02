import { AuthApiError, apiRequest, fetchCsrf } from './auth'

export type ArtifactKind = 'HIGHLIGHT_ZIP' | 'NARRATION_MP4' | 'SUBTITLE' | 'EDL' | 'AUDIO_MP3' | 'STUDY_NOTE_MD'

export interface Artifact {
  artifactId: string
  mediaId: string | null
  mediaName: string | null
  workspaceId: string | null
  workspaceName: string | null
  kind: ArtifactKind
  sourceType: string
  sourceUid: string
  fileName: string
  sizeBytes: number
  contentType: string
  status: 'READY' | 'DELETED'
  version: number
  downloadable: boolean
  createdAt: string
}

export interface ArtifactPage {
  items: Artifact[]
  page: number
  pageSize: number
  total: number
}

export function fetchArtifacts(input: {
  kind?: ArtifactKind
  mediaId?: string
  workspaceId?: string
  page: number
  pageSize: number
}): Promise<ArtifactPage> {
  const query = new URLSearchParams({
    page: String(input.page),
    pageSize: String(input.pageSize),
  })
  if (input.kind) query.set('kind', input.kind)
  if (input.mediaId) query.set('mediaId', input.mediaId)
  if (input.workspaceId) query.set('workspaceId', input.workspaceId)
  return apiRequest<ArtifactPage>(`/api/artifacts?${query.toString()}`)
}

export async function deleteArtifact(
  artifactId: string,
  expectedVersion: number,
): Promise<void> {
  const csrf = await fetchCsrf()
  await apiRequest<void>(
    `/api/artifacts/${encodeURIComponent(artifactId)}?expectedVersion=${expectedVersion}`,
    {
      method: 'DELETE',
      headers: { [csrf.headerName]: csrf.token },
    },
  )
}

export async function downloadArtifact(
  artifactId: string,
  fileName: string,
): Promise<void> {
  let response: Response
  try {
    response = await fetch(
      `/api/artifacts/${encodeURIComponent(artifactId)}/download`,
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
  anchor.download = fileName || 'artifact'
  document.body.appendChild(anchor)
  anchor.click()
  anchor.remove()
  URL.revokeObjectURL(url)
}
