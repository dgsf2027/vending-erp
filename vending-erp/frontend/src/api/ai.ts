import request from '@/utils/request'

/**
 * AI 接入点全家桶 API(统一经本地 8200 AI 中台,支持 0ms 本地规则兜底与优雅降级)。
 */

export interface AiModelRow {
  key: string
  label: string
  description: string
  defaultModel: string
  configuredModel: string | null
  effectiveModel: string
  phase: number
  wired: boolean
}

export interface AiHealthStatus {
  status: 'online' | 'degraded' | 'mock'
  configured: boolean
  hubUrl: string
  message: string
  checkedAt: string
  wiredSceneCount: number
  totalSceneCount: number
  piiSanitizerEnabled: boolean
  promptGuardEnabled: boolean
}

export interface AiPolicyRow {
  scene: string
  rolloutMode: 'OFF' | 'SHADOW' | 'ENABLED'
  revokeWindowHours: number
  circuitBreakerRate: number
  minSamples: number
  trippedAt: string | null
  tripReason: string | null
  updatedBy: string | null
  stats30d: {
    total: number
    accept: number
    edit: number
    override: number
    revoke: number
    overrideOrRevokeRate: number
  }
}

export interface AiFeedbackReq {
  scene: string
  llmCallId?: number | null
  refType?: string
  refId?: string
  actionType: 'ACCEPT' | 'EDIT' | 'OVERRIDE' | 'REVOKE'
  reasonCode?: string
  reasonNote?: string
  beforeValue?: string
  afterValue?: string
}

export interface EvidenceItem {
  key: string
  label: string
  value: string
  verdict?: string
  source?: string
  asOf?: string
  formula?: string
  deepLink?: string
  minRole?: string
  rawRows?: Array<Record<string, unknown>>
}

export interface ConclusionItem {
  kind: 'overview' | 'highlight' | 'blocker' | 'action' | string
  title: string
  summary: string
  actionLink?: string
  actionLabel?: string
  factRefs: string[]
}

/** 透明四件套(🔬 弹窗) */
export interface LlmTransparency {
  id: number
  scene: string
  model: string
  promptFingerprint: string | null
  callStatus: string
  cacheHit: boolean
  createTime: string
  reasoning: string | null
  outputText: string | null
  confidence: number | null
  confidenceSource?: string | null
  inputDigest: string | null
  cost: {
    tokensIn: number | null
    tokensOut: number | null
    costAmount: number | null
    durationMs: number | null
  }
}

export interface Anomaly {
  key: string
  type: string
  title: string
  severity: string
  confidence?: number
  metrics: Record<string, unknown>
}

export interface NlQueryResult {
  question: string
  matchedTemplate: string
  sql: string
  rows: Array<Record<string, unknown>>
  llmCallId: number
  cacheHit: boolean
  mode: string
  degraded?: boolean
}

export const aiApi = {
  // 中台健康探活与治理策略
  health: (force = false): Promise<AiHealthStatus> =>
    request.get('/v1/ai/health', { params: { force } }),
  policies: (): Promise<AiPolicyRow[]> => request.get('/v1/ai/policies'),
  updatePolicy: (scene: string, rolloutMode: 'OFF' | 'SHADOW' | 'ENABLED'): Promise<unknown> =>
    request.put(`/v1/ai/policies/${scene}`, { rolloutMode }),
  feedback: (req: AiFeedbackReq): Promise<Record<string, unknown>> =>
    request.post('/v1/ai/feedback', req),

  // 设置中心:模型配置
  models: (): Promise<AiModelRow[]> => request.get('/v1/ai/models'),
  setModel: (scene: string, model: string): Promise<void> =>
    request.put('/v1/ai/models', { scene, model }),

  // #1 别名建议
  aliasSuggest: (force = false): Promise<Record<string, unknown>> =>
    request.post('/v1/ai/alias/suggest', null, { params: { force } }),

  // #2 凭证识别
  ocr: (attachmentId: number, force = false): Promise<Record<string, unknown>> =>
    request.post(`/v1/ai/ocr/${attachmentId}`, null, { params: { force } }),

  // #3 解释层
  insight: (subScene: string, force = false): Promise<Record<string, unknown>> =>
    request.get(`/v1/ai/insight/${subScene}`, { params: { force } }),

  // #4 异常侦探
  anomalies: (): Promise<Anomaly[]> => request.get('/v1/ai/anomalies'),
  anomalyExplain: (anomaly: Anomaly, force = false): Promise<Record<string, unknown>> =>
    request.post('/v1/ai/anomalies/explain', { key: anomaly.key }, { params: { force } }),

  // #6 NL 查数
  nlQuery: (q: string, force = false): Promise<NlQueryResult> =>
    request.get('/v1/ai/nl-query', { params: { q, force } }),
  nlSuggestions: (): Promise<string[]> => request.get('/v1/ai/nl-query/suggestions'),

  // #7 PDCA 起草
  pdcaDraft: (req: {
    bizKey?: string
    metricName: string
    actualValue?: number | null
    targetValue?: number | null
    scope?: string
    context?: string
    force?: boolean
  }): Promise<Record<string, unknown>> => request.post('/v1/ai/pdca/draft', req),

  // 🔬 透明四件套
  transparency: (llmCallId: number): Promise<LlmTransparency> =>
    request.get(`/v1/ai/transparency/${llmCallId}`),
}
