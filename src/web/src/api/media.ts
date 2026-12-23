import { apiRequest, fetchCsrf } from './auth'

export type MediaStatus = 'PROBE_PENDING' | 'READY' | 'FAILED'
export type MediaSort = 'CREATED_DESC' | 'NAME_ASC'

export interface MediaPolicy {
  policyVersion: string
  maxFileBytes: number
  maxVideoDurationMs: number
  chunkSizeBytes: number
  maxConcurrentParts: number
  maxActiveUploads: number
  sessionTtlSeconds: number
  allowedExtensions: string[]
  allowedVideoCodecs: string[]
  allowedAudioCodecs: string[]
  playbackTicketTtlSeconds: number
}

export interface MediaFailure {
  code: string
  message: string
}

export interface DeletionImpact {
  canDelete: boolean
  blockers: string[]
}

export interface MediaSummary {
  mediaId: string
  displayName: string
  sizeBytes: number
  durationMs: number | null
  status: MediaStatus
  version: number
  createdAt: string
  folderId: string | null
  folderName: string | null
  allowedActions: string[]
}

export interface MediaFolder {
  folderId: string
  name: string
  mediaCount: number
  createdAt: string
}

export interface MediaFolderList {
  items: MediaFolder[]
  unfiledCount: number
  totalCount: number
}

export interface MediaFolderAssignment {
  mediaId: string
  folderId: string | null
  folderName: string | null
}

export interface MediaDetail extends MediaSummary {
  originalName: string
  container: string | null
  videoCodec: string | null
  audioCodec: string | null
  width: number | null
  height: number | null
  failure: MediaFailure | null
  processingJobId: string | null
  deletion: DeletionImpact
}

export interface MediaPage {
  items: MediaSummary[]
  page: number
  pageSize: number
  total: number
}

export interface ReceivedPart {
  partNo: number
  sizeBytes: number
  sha256: string
}

export interface UploadSession {
  uploadId: string
  status: string
  sizeBytes: number
  chunkSizeBytes: number
  totalParts: number
  maxConcurrentParts: number
  expiresAt: string
  receivedParts: ReceivedPart[]
  result: { mediaId: string; jobId: string } | null
}

export interface CreateUploadInput {
  filename: string
  sizeBytes: number
  contentType: string
}

export interface UploadCompletion {
  uploadId: string
  status: string
  mediaId: string
  jobId: string
}

export interface PlaybackTicket {
  mediaId: string
  delivery: 'TICKET_PROXY' | 'PRESIGNED_DIRECT'
  url: string
  expiresAt: string
  supportsRange: boolean
}

export interface JobView {
  jobId: string
  mediaId: string
  status: 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED'
  stage: string
  progressPercent: number | null
  failureCode: string | null
  failureMessage: string | null
  updatedAt: string
}

export function fetchMediaPolicy(): Promise<MediaPolicy> {
  return apiRequest<MediaPolicy>('/api/media/policy')
}

export function fetchMediaList(input: {
  q?: string
  status?: MediaStatus
  folderId?: string
  page: number
  pageSize: number
  sort: MediaSort
}): Promise<MediaPage> {
  const query = new URLSearchParams({
    page: String(input.page),
    pageSize: String(input.pageSize),
    sort: input.sort,
  })
  if (input.q) query.set('q', input.q)
  if (input.status) query.set('status', input.status)
  if (input.folderId) query.set('folderId', input.folderId)
  return apiRequest<MediaPage>(`/api/media?${query.toString()}`)
}

export function fetchMediaFolders(): Promise<MediaFolderList> {
  return apiRequest<MediaFolderList>('/api/media/folders')
}

export async function createMediaFolder(name: string): Promise<MediaFolder> {
  const csrf = await fetchCsrf()
  return apiRequest<MediaFolder>('/api/media/folders', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      [csrf.headerName]: csrf.token,
    },
    body: JSON.stringify({ name }),
  })
}

export async function renameMediaFolder(folderId: string, name: string): Promise<MediaFolder> {
  const csrf = await fetchCsrf()
  return apiRequest<MediaFolder>(`/api/media/folders/${encodeURIComponent(folderId)}`, {
    method: 'PATCH',
    headers: {
      'Content-Type': 'application/json',
      [csrf.headerName]: csrf.token,
    },
    body: JSON.stringify({ name }),
  })
}

export async function deleteMediaFolder(folderId: string): Promise<void> {
  const csrf = await fetchCsrf()
  await apiRequest<void>(`/api/media/folders/${encodeURIComponent(folderId)}`, {
    method: 'DELETE',
    headers: {
      [csrf.headerName]: csrf.token,
    },
  })
}

export async function updateMediaFolder(
  mediaId: string,
  folderId: string | null,
): Promise<MediaFolderAssignment> {
  const csrf = await fetchCsrf()
  return apiRequest<MediaFolderAssignment>(`/api/media/${encodeURIComponent(mediaId)}/folder`, {
    method: 'PUT',
    headers: {
      'Content-Type': 'application/json',
      [csrf.headerName]: csrf.token,
    },
    body: JSON.stringify({ folderId }),
  })
}

export function fetchMediaDetail(mediaId: string): Promise<MediaDetail> {
  return apiRequest<MediaDetail>(`/api/media/${encodeURIComponent(mediaId)}`)
}

export async function createUploadSession(
  input: CreateUploadInput,
  idempotencyKey: string,
): Promise<UploadSession> {
  const csrf = await fetchCsrf()
  return apiRequest<UploadSession>('/api/uploads', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'Idempotency-Key': idempotencyKey,
      [csrf.headerName]: csrf.token,
    },
    body: JSON.stringify(input),
  })
}

export function fetchUploadSession(uploadId: string): Promise<UploadSession> {
  return apiRequest<UploadSession>(`/api/uploads/${encodeURIComponent(uploadId)}`)
}

export async function putUploadPart(
  uploadId: string,
  partNo: number,
  bytes: Blob,
  sha256: string,
): Promise<ReceivedPart> {
  const csrf = await fetchCsrf()
  return apiRequest<ReceivedPart>(
    `/api/uploads/${encodeURIComponent(uploadId)}/parts/${partNo}`,
    {
      method: 'PUT',
      headers: {
        'Content-Type': 'application/octet-stream',
        'X-Part-SHA256': sha256,
        [csrf.headerName]: csrf.token,
      },
      body: bytes,
    },
  )
}

export async function cancelUploadSession(uploadId: string): Promise<void> {
  const csrf = await fetchCsrf()
  await apiRequest<void>(`/api/uploads/${encodeURIComponent(uploadId)}`, {
    method: 'DELETE',
    headers: {
      [csrf.headerName]: csrf.token,
    },
  })
}

export async function completeUpload(uploadId: string): Promise<UploadCompletion> {
  const csrf = await fetchCsrf()
  return apiRequest<UploadCompletion>(
    `/api/uploads/${encodeURIComponent(uploadId)}/complete`,
    {
      method: 'POST',
      headers: {
        [csrf.headerName]: csrf.token,
      },
    },
  )
}

export function fetchJob(jobId: string): Promise<JobView> {
  return apiRequest<JobView>(`/api/jobs/${encodeURIComponent(jobId)}`)
}

export function fetchPlaybackTicket(mediaId: string): Promise<PlaybackTicket> {
  return apiRequest<PlaybackTicket>(`/api/media/${encodeURIComponent(mediaId)}/playback`)
}

export async function deleteMedia(mediaId: string, expectedVersion: number): Promise<void> {
  const csrf = await fetchCsrf()
  await apiRequest<void>(
    `/api/media/${encodeURIComponent(mediaId)}?expectedVersion=${expectedVersion}`,
    {
      method: 'DELETE',
      headers: {
        [csrf.headerName]: csrf.token,
      },
    },
  )
}