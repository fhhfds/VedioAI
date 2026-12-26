import { taskRequest, apiRequest, fetchCsrf } from './auth'

export interface PublishTarget {
  targetId: string
  name: string
  type: string
  enabled: boolean
  createdAt: string
}

export interface PublishItem {
  rowKey: string
  artifactId: string
  fileName: string
  status: 'PENDING' | 'SENT' | 'FAILED' | 'UNKNOWN'
  remoteId: string | null
  receipt: string | null
  lastError: string | null
  attemptNo: number
}

export interface PublishBatch {
  batchId: string
  targetId: string
  targetName: string
  status: 'QUEUED' | 'RUNNING' | 'PARTIAL' | 'SUCCEEDED' | 'FAILED' | 'UNKNOWN'
  itemCount: number
  failureMessage: string | null
  items: PublishItem[]
  createdAt: string
  updatedAt: string
  finishedAt: string | null
}

export function fetchPublishTargets(): Promise<PublishTarget[]> {
  return apiRequest<PublishTarget[]>('/api/publish-targets')
}

export async function createPublishTarget(name: string): Promise<PublishTarget> {
  const csrf = await fetchCsrf()
  return apiRequest<PublishTarget>('/api/publish-targets', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      [csrf.headerName]: csrf.token,
    },
    body: JSON.stringify({ name }),
  })
}

export async function createPublishBatch(
  targetId: string,
  artifactIds: string[],
): Promise<PublishBatch> {
  const csrf = await fetchCsrf()
  return taskRequest<PublishBatch>('/api/publish-batches', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      [csrf.headerName]: csrf.token,
    },
    body: JSON.stringify({ targetId, artifactIds }),
  })
}

export function fetchPublishBatch(batchId: string): Promise<PublishBatch> {
  return apiRequest<PublishBatch>(
    `/api/publish-batches/${encodeURIComponent(batchId)}`,
  )
}

export async function retryPublishBatch(batchId: string): Promise<PublishBatch> {
  const csrf = await fetchCsrf()
  return taskRequest<PublishBatch>(
    `/api/publish-batches/${encodeURIComponent(batchId)}/retry`,
    {
      method: 'POST',
      headers: { [csrf.headerName]: csrf.token },
    },
  )
}

export async function reconcilePublishBatch(batchId: string): Promise<PublishBatch> {
  const csrf = await fetchCsrf()
  return apiRequest<PublishBatch>(
    `/api/publish-batches/${encodeURIComponent(batchId)}/reconcile`,
    {
      method: 'POST',
      headers: { [csrf.headerName]: csrf.token },
    },
  )
}