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


export interface VoucherPreviewResp {
  tempToken?: string | null
  fileName?: string | null
  fileSha256?: string | null
  docKind: 'expense' | 'payment' | 'claim' | 'settlement' | 'offline_sale' | string
  docKindLabel: string
  expenseCategory?: string | null
  amount?: number | null
  feeAmount?: number | null
  bizDate?: string | null
  counterparty?: string | null
  accountHint?: string | null
  summary?: string | null
  suggestedAccountId?: number | null
  suggestedAccountName?: string | null
  matchedSupplierId?: number | null
  matchedSupplierName?: string | null
  matchedSettleBillId?: number | null
  matchedSettleBillNo?: string | null
  matchedClaimId?: number | null
  matchedClaimNo?: string | null
  duplicateWarning: boolean
  duplicateReason?: string | null
  largeAmountWarning: boolean
  t3HardStop: boolean
  hardStopReasons: string[]
  fieldStates: Record<string, string>
  llmCallId?: number | null
  sourceMode?: string | null
  degraded: boolean
  degradedReason?: string | null
}

export interface InsightResp {
  subScene: string
  title: string
  text: string
  llmCallId?: number | null
  cacheHit?: boolean
  model?: string | null
  facts?: Record<string, unknown>
  evidenceMap?: Record<string, EvidenceItem>
  conclusions?: ConclusionItem[]
}




export interface ReplenishSimDraft {
  machineId: number
  productId: number
  productName: string
  cycleDays: number
  serviceLevel: number
  leadTimeDays: number
  expireWarnDays: number
}

export interface ReplenishSimResp {
  scopeLabel: string
  isGlobal: boolean
  affectedSkuCount: number
  beforeQtyTotal: number
  afterQtyTotal: number
  beforeCapital: number
  afterCapital: number
  capitalDelta: number
  capitalDeltaPct: number
  t3HardStop: boolean
  hardStopReasons: string[]
  draftsToSave: ReplenishSimDraft[]
  skuDiffs: Array<Record<string, unknown>>
  explain: string
  evidenceMap: Record<string, EvidenceItem>
  llmCallId?: number | null
  model?: string | null
  bossAllowed: boolean
}

export interface TaskNlDraftResp {
  taskName: string
  cycleType: string
  cycleValue: number
  cycleRule: string
  assigneeRole: string
  checkType: string | null
  autoCheckRule: string
  manualOnlyWarning: boolean
  previewDates14d: string[]
  summary: string
  llmCallId?: number | null
  model?: string | null
}

export interface EntityCheckupResp {
  title: string
  dataAsOf?: string | null
  sampleLow: boolean
  sampleWarning?: string | null
  summary: string
  conclusions: ConclusionItem[]
  evidenceMap: Record<string, EvidenceItem>
  wechatScript?: string | null
  llmCallId?: number | null
  model?: string | null
}

export interface DecisionCardResp {
  title: string
  role: string
  dataAsOf?: string | null
  staleDays: number
  isStale: boolean
  summary: string
  conclusions: ConclusionItem[]
  evidenceMap: Record<string, EvidenceItem>
  llmCallId?: number | null
  model?: string | null
  degraded?: boolean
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
  ocrPreview: (file?: File | null, rawText?: string): Promise<VoucherPreviewResp> => {
    const fd = new FormData()
    if (file) fd.append('file', file)
    if (rawText) fd.append('rawText', rawText)
    return request.post('/v1/ai/ocr/preview', fd)
  },
  bindTempVoucher: (payload: {
    tempToken: string
    refType: string
    refId: number
    attType: string
  }): Promise<number> => request.post('/v1/ai/ocr/bind-temp', payload),
  ocr: (attachmentId: number, force = false): Promise<Record<string, unknown>> =>
    request.post(`/v1/ai/ocr/${attachmentId}`, null, { params: { force } }),

  // #3 解释层
  insight: (subScene: string, force = false): Promise<InsightResp> =>
    request.get(`/v1/ai/insight/${subScene}`, { params: { force } }),

  // #4 异常侦探
  anomalies: (): Promise<Anomaly[]> => request.get('/v1/ai/anomalies'),
  anomalyExplain: (anomaly: Anomaly, force = false): Promise<Record<string, unknown>> =>
    request.post('/v1/ai/anomalies/explain', { key: anomaly.key }, { params: { force } }),

  // P1-1 2 分钟决策卡
  decisionCard: (scope: 'dashboard' | 'bi', month?: string, force = false): Promise<DecisionCardResp> =>
    request.get(`/v1/ai/decision-card/${scope}`, { params: { month: month || undefined, force } }),

  // P2-1 实体 AI 体检 + #8 选品 + #10 议价
  checkupProduct: (id: number, force = false): Promise<EntityCheckupResp> =>
    request.get(`/v1/ai/checkup/product/${id}`, { params: { force } }),
  checkupMachine: (id: number, force = false): Promise<EntityCheckupResp> =>
    request.get(`/v1/ai/checkup/machine/${id}`, { params: { force } }),
  checkupStaff: (name: string, force = false): Promise<EntityCheckupResp> =>
    request.get(`/v1/ai/checkup/staff/${encodeURIComponent(name)}`, { params: { force } }),
  bargainSupplier: (id: number, force = false): Promise<EntityCheckupResp> =>
    request.get(`/v1/ai/bargain/supplier/${id}`, { params: { force } }),

  // P2-2 大白话参数试算 + 固定任务起草
  simulateReplenishConfig: (rawText: string, force = false): Promise<ReplenishSimResp> =>
    request.post('/v1/ai/config-assist/replenish-simulate', { rawText, force }),
  draftRoutineTask: (rawText: string, force = false): Promise<TaskNlDraftResp> =>
    request.post('/v1/ai/config-assist/task-draft', { rawText, force }),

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
