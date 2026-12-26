import { taskRequest, apiRequest, fetchCsrf } from './auth'

export interface AnalysisEvidence {
  startMs: number
  endMs: number
  quote: string
}

export interface AnalysisReport {
  summary: string
  keyPoints: string[]
  evidence: AnalysisEvidence[]
  gaps: string[]
}

export interface AnalysisMessage {
  role: 'USER' | 'ASSISTANT'
  content: string
  evidence: AnalysisEvidence[]
  createdAt: string
}

export interface AnalysisRun {
  analysisId: string
  mediaId: string
  goal: string
  model: string
  status: 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED'
  stage: string
  report: AnalysisReport | null
  messages: AnalysisMessage[]
  failureCode: string | null
  failureMessage: string | null
  createdAt: string
  updatedAt: string
}

export interface AnalysisRunSummary {
  analysisId: string
  mediaId: string
  goal: string
  model: string
  status: AnalysisRun['status']
  stage: string
  messageCount: number
  createdAt: string
  updatedAt: string
}

export async function createAnalysis(
  mediaId: string,
  goal: string,
  model: string,
): Promise<AnalysisRun> {
  const csrf = await fetchCsrf()
  return taskRequest<AnalysisRun>('/api/analysis', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      [csrf.headerName]: csrf.token,
    },
    body: JSON.stringify({ mediaId, goal, model }),
  })
}

export function fetchAnalysisModels(): Promise<{ models: string[] }> {
  return apiRequest<{ models: string[] }>('/api/analysis/models')
}

export function fetchAnalysisRuns(
  mediaId: string,
  limit = 20,
): Promise<{ items: AnalysisRunSummary[] }> {
  const query = new URLSearchParams({
    mediaId,
    limit: String(limit),
  })
  return apiRequest<{ items: AnalysisRunSummary[] }>(`/api/analysis?${query.toString()}`)
}

export function fetchAnalysis(analysisId: string): Promise<AnalysisRun> {
  return apiRequest<AnalysisRun>(`/api/analysis/${encodeURIComponent(analysisId)}`)
}

export async function askAnalysis(
  analysisId: string,
  question: string,
): Promise<{ content: string; evidence: AnalysisEvidence[] }> {
  const csrf = await fetchCsrf()
  return apiRequest<{ content: string; evidence: AnalysisEvidence[] }>(
    `/api/analysis/${encodeURIComponent(analysisId)}/questions`,
    {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        [csrf.headerName]: csrf.token,
      },
      body: JSON.stringify({ question }),
    },
  )
}