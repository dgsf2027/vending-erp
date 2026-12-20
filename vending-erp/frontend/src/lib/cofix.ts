import { computed, reactive } from 'vue'
import { ElMessage } from 'element-plus'
import { getToken } from '@/utils/session'

export interface CofixStatus {
  enabled: boolean
  projectKey: string
  publicTicketBaseUrl: string
}

export interface CofixAcItem {
  id: string
  tier?: string
  source?: string
  given: string
  when: string
  then: string
}

export interface CofixRunItem {
  id: string
  kind: string
  result: string
  commitSha?: string
  byBot?: string
  createdAt: number
}

export interface CofixEventItem {
  id: string
  ts: number
  actorKind: string
  actor: string
  type: string
  text: string
}

export interface CofixTicketItem {
  id: string
  code: string
  projectKey: string
  kind: string
  title: string
  content: string
  tier: string
  risk: string
  severity: string
  status: string
  clarityScore: number
  round: number
  commitRef?: string
  resolutionNote?: string
  requireHumanVerify?: boolean
  closedAt?: number | null
  verifiedAt?: number | null
  acceptanceSpec?: {
    tier?: string
    specHash?: string
    version?: number
    effectiveStatus?: string
    items?: CofixAcItem[]
  } | null
  runs?: CofixRunItem[]
  events?: CofixEventItem[]
  createdAt: number
  updatedAt: number
}

interface CofixSdkInstance {
  openModal(): void
  closeModal(): void
  destroy(): void
}

interface CofixSdkGlobal {
  mount(options: Record<string, unknown>): CofixSdkInstance
}

declare global {
  interface Window {
    CofixSDK?: CofixSdkGlobal
  }
}

const FOURTEEN_DAYS_MS = 14 * 24 * 60 * 60 * 1000

export function canReopenWithinWindow(ticket: CofixTicketItem, nowMs = Date.now()): boolean {
  if (ticket.status !== 'closed') return false
  const closedRef = ticket.verifiedAt || ticket.closedAt || ticket.updatedAt
  if (!closedRef || !Number.isFinite(closedRef)) return true
  return nowMs - closedRef <= FOURTEEN_DAYS_MS
}

export function statusLabelOf(status: string, ticket?: CofixTicketItem): string {
  switch (status) {
    case 'triage':
      return '待分诊'
    case 'pending':
      return '已入队等待修复'
    case 'fixing':
      return '修复处理中'
    case 'gating':
      return '门禁验收中'
    case 'awaiting_approval':
      return '待管理员批上线'
    case 'canary':
      return '灰度发布中'
    case 'wait_reporter_confirm':
      return '待你确认（48h 公示）'
    case 'closed':
      return ticket && !canReopenWithinWindow(ticket) ? '已结案' : '已结案（14 天内可重开）'
    case 'need_human':
      return '人工研发接手'
    case 'withdrawn':
      return '已撤回'
    case 'void':
      return '已作废'
    case 'merged':
      return '已并单'
    default:
      return status
  }
}

export function stepIndexOf(status: string): number {
  switch (status) {
    case 'triage':
    case 'pending':
      return 1
    case 'fixing':
    case 'need_human':
      return 2
    case 'gating':
    case 'awaiting_approval':
    case 'canary':
      return 3
    case 'wait_reporter_confirm':
      return 4
    case 'closed':
      return 6
    default:
      return 0
  }
}

class CofixHttpError extends Error {
  constructor(
    message: string,
    public readonly status: number,
  ) {
    super(message)
  }
}

async function cofixFetchJson<T>(url: string, init: { method?: 'GET' | 'POST'; body?: unknown } = {}): Promise<T> {
  const token = getToken()
  if (!token) throw new CofixHttpError('登录态已失效，请重新登录', 401)
  const ctrl = new AbortController()
  const timer = window.setTimeout(() => ctrl.abort(), 10_000)
  let resp: Response
  try {
    resp = await fetch(url, {
      method: init.method ?? 'GET',
      headers: {
        Accept: 'application/json',
        Authorization: `Bearer ${token}`,
        ...(init.body !== undefined ? { 'Content-Type': 'application/json' } : {}),
      },
      body: init.body !== undefined ? JSON.stringify(init.body) : undefined,
      signal: ctrl.signal,
    })
  } catch {
    throw new CofixHttpError('共修服务暂时连不上，请稍后再试', 0)
  } finally {
    window.clearTimeout(timer)
  }

  const raw = await resp.text()
  let data: Record<string, unknown> | null = null
  try {
    data = raw ? (JSON.parse(raw) as Record<string, unknown>) : null
  } catch {
    data = null
  }
  if (!resp.ok) {
    const msg =
      (data && typeof data.message === 'string' && data.message) ||
      (data && typeof data.error === 'string' && data.error) ||
      `请求失败（HTTP ${resp.status}）`
    throw new CofixHttpError(msg, resp.status)
  }
  if (!data) throw new CofixHttpError('共修服务返回了非预期响应', 502)
  return data as unknown as T
}

let sdkLoadPromise: Promise<CofixSdkGlobal | null> | null = null

function loadSameOriginCofixSdk(): Promise<CofixSdkGlobal | null> {
  if (typeof window === 'undefined') return Promise.resolve(null)
  if (window.CofixSDK) return Promise.resolve(window.CofixSDK)
  if (sdkLoadPromise) return sdkLoadPromise
  sdkLoadPromise = new Promise((resolve) => {
    const script = document.createElement('script')
    script.src = '/vendor/cofix-sdk.js'
    script.async = true
    script.onload = () => {
      if (window.CofixSDK) {
        resolve(window.CofixSDK)
      } else {
        sdkLoadPromise = null
        script.remove()
        resolve(null)
      }
    }
    script.onerror = () => {
      sdkLoadPromise = null
      script.remove()
      resolve(null)
    }
    document.head.appendChild(script)
  })
  return sdkLoadPromise
}

interface CofixBridgeState {
  enabled: boolean
  drawerOpen: boolean
  loading: boolean
  busy: boolean
  error: string
  items: CofixTicketItem[]
  total: number
  activeToken: string | null
}

const state = reactive<CofixBridgeState>({
  enabled: false,
  drawerOpen: false,
  loading: false,
  busy: false,
  error: '',
  items: [],
  total: 0,
  activeToken: null,
})

let sdkInstance: CofixSdkInstance | null = null
let sdkMountedToken: string | null = null
let resolvedToken: string | null = null
let inFlightToken: string | null = null
let mountSeq = 0
let loadSeq = 0
let currentGetActorName: () => string = () => ''
let currentGetLocationLabel: () => string = () => (typeof window !== 'undefined' ? window.location.pathname : '/')

function destroySdk() {
  if (sdkInstance) {
    try {
      sdkInstance.destroy()
    } catch {
      /* ignore */
    }
    sdkInstance = null
  }
  sdkMountedToken = null
}

export function useCofixBridge() {
  const pendingConfirmCount = computed(
    () => state.items.filter((t) => t.status === 'wait_reporter_confirm').length,
  )

  function teardown() {
    mountSeq += 1
    loadSeq += 1
    destroySdk()
    resolvedToken = null
    inFlightToken = null
    state.enabled = false
    state.drawerOpen = false
    state.loading = false
    state.busy = false
    state.error = ''
    state.items = []
    state.total = 0
    state.activeToken = null
  }

  async function loadMine(): Promise<void> {
    if (!state.enabled) return
    const liveToken = getToken()
    if (!liveToken) {
      teardown()
      return
    }
    const mSeq = mountSeq
    const lSeq = ++loadSeq
    state.loading = true
    state.error = ''
    try {
      const res = await cofixFetchJson<{ items: CofixTicketItem[]; total: number }>(
        '/api/v1/cofix/api/tickets/mine?status=all&limit=50',
      )
      if (mSeq !== mountSeq || lSeq !== loadSeq) return
      state.items = Array.isArray(res.items) ? res.items : []
      state.total = typeof res.total === 'number' ? res.total : state.items.length
    } catch (err) {
      if (err instanceof CofixHttpError && err.status === 401) {
        teardown()
        return
      }
      if (mSeq !== mountSeq || lSeq !== loadSeq) return
      state.error = err instanceof Error ? err.message : '拉取我的反馈失败'
    } finally {
      if (mSeq === mountSeq && lSeq === loadSeq) state.loading = false
    }
  }

  function ensureSdkMounted(sdk: CofixSdkGlobal, token: string): CofixSdkInstance {
    if (sdkInstance && sdkMountedToken === token) return sdkInstance
    destroySdk()
    const inst = sdk.mount({
      apiBase: '/api/v1/cofix',
      projectKey: 'vend',
      authToken: token,
      hideFab: true,
      hideVoiceButton: true,
      scrubPii: true,
      getActorName: () => currentGetActorName(),
      getLocationLabel: () => currentGetLocationLabel(),
      onSubmitted: (ticket: unknown) => {
        const code =
          ticket && typeof ticket === 'object' && 'code' in ticket
            ? String((ticket as { code: unknown }).code)
            : ''
        ElMessage.success(code ? `已提报 ${code}，可在「我的反馈」查看进度` : '问题反馈已提交')
        void loadMine()
      },
    })
    sdkInstance = inst
    sdkMountedToken = token
    return inst
  }

  async function initForSession(opts: {
    token: string
    getActorName: () => string
    getLocationLabel: () => string
  }): Promise<void> {
    currentGetActorName = opts.getActorName
    currentGetLocationLabel = opts.getLocationLabel
    if (!opts.token) {
      teardown()
      return
    }
    if (opts.token === inFlightToken || opts.token === resolvedToken) return

    const seq = ++mountSeq
    loadSeq += 1
    inFlightToken = opts.token
    resolvedToken = null
    destroySdk()
    state.activeToken = opts.token
    state.items = []
    state.total = 0
    state.error = ''
    state.enabled = false

    let st: CofixStatus
    try {
      st = await cofixFetchJson<CofixStatus>('/api/v1/cofix/status')
    } catch (err) {
      if (seq !== mountSeq) return
      inFlightToken = null
      if (err instanceof CofixHttpError && err.status === 401) {
        teardown()
      }
      return
    }
    if (seq !== mountSeq) return
    inFlightToken = null
    resolvedToken = opts.token
    if (!st.enabled) {
      state.enabled = false
      return
    }
    state.enabled = true
    void loadMine()
    const sdk = await loadSameOriginCofixSdk()
    if (seq !== mountSeq || !state.enabled || !sdk || getToken() !== opts.token) return
    ensureSdkMounted(sdk, opts.token)
  }

  async function openSubmit(): Promise<void> {
    if (!state.enabled) return
    const liveToken = getToken()
    if (!liveToken) {
      teardown()
      ElMessage.warning('登录态已失效，请重新登录')
      return
    }
    if (liveToken !== state.activeToken) {
      state.activeToken = liveToken
      resolvedToken = liveToken
      destroySdk()
    }
    if (sdkInstance && sdkMountedToken === liveToken) {
      sdkInstance.openModal()
      return
    }
    const seq = mountSeq
    const sdk = await loadSameOriginCofixSdk()
    if (seq !== mountSeq || !state.enabled || getToken() !== liveToken) return
    if (!sdk) {
      ElMessage.error('反馈弹窗脚本加载失败，请刷新页面后重试')
      return
    }
    const inst = ensureSdkMounted(sdk, liveToken)
    inst.openModal()
  }

  function openMine() {
    if (!state.enabled) return
    const liveToken = getToken()
    if (!liveToken) {
      teardown()
      ElMessage.warning('登录态已失效，请重新登录')
      return
    }
    if (liveToken !== state.activeToken) {
      state.items = []
      state.activeToken = liveToken
      resolvedToken = liveToken
      destroySdk()
    }
    state.drawerOpen = true
    void loadMine()
  }

  function closeMine() {
    state.drawerOpen = false
  }

  async function confirmTicket(code: string): Promise<boolean> {
    const seq = mountSeq
    state.busy = true
    try {
      const res = await cofixFetchJson<{ ticket: CofixTicketItem }>(
        `/api/v1/cofix/api/tickets/${encodeURIComponent(code)}/confirm`,
        { method: 'POST', body: { note: '售卖机 ERP 站内本人确认已解决' } },
      )
      if (seq !== mountSeq) return false
      ElMessage.success(`${res.ticket?.code || code} 已确认结案`)
      await loadMine()
      return true
    } catch (err) {
      if (err instanceof CofixHttpError && err.status === 401) {
        teardown()
        return false
      }
      if (seq !== mountSeq) return false
      ElMessage.error(err instanceof Error ? err.message : '确认结案失败')
      return false
    } finally {
      if (seq === mountSeq) state.busy = false
    }
  }

  async function rejectTicket(code: string, reason: string): Promise<boolean> {
    const clean = reason.trim()
    if (clean.length < 4) {
      ElMessage.error('请至少写明 4 个字的打回原因')
      return false
    }
    const seq = mountSeq
    state.busy = true
    try {
      const res = await cofixFetchJson<{ ticket: CofixTicketItem }>(
        `/api/v1/cofix/api/tickets/${encodeURIComponent(code)}/reject`,
        { method: 'POST', body: { reason: clean } },
      )
      if (seq !== mountSeq) return false
      ElMessage.success(`${res.ticket?.code || code} 已打回重修`)
      await loadMine()
      return true
    } catch (err) {
      if (err instanceof CofixHttpError && err.status === 401) {
        teardown()
        return false
      }
      if (seq !== mountSeq) return false
      ElMessage.error(err instanceof Error ? err.message : '打回重修失败')
      return false
    } finally {
      if (seq === mountSeq) state.busy = false
    }
  }

  async function reopenTicket(code: string, reason: string): Promise<boolean> {
    const clean = reason.trim()
    if (clean.length < 4) {
      ElMessage.error('请至少写明 4 个字的重开原因')
      return false
    }
    const seq = mountSeq
    state.busy = true
    try {
      const res = await cofixFetchJson<{ ticket: CofixTicketItem }>(
        `/api/v1/cofix/api/tickets/${encodeURIComponent(code)}/reopen`,
        { method: 'POST', body: { reason: clean } },
      )
      if (seq !== mountSeq) return false
      ElMessage.success(`${res.ticket?.code || code} 已重开并锁定人工终验`)
      await loadMine()
      return true
    } catch (err) {
      if (err instanceof CofixHttpError && err.status === 401) {
        teardown()
        return false
      }
      if (seq !== mountSeq) return false
      ElMessage.error(err instanceof Error ? err.message : '重开工单失败')
      return false
    } finally {
      if (seq === mountSeq) state.busy = false
    }
  }

  return {
    state,
    pendingConfirmCount,
    initForSession,
    teardown,
    loadMine,
    openSubmit,
    openMine,
    closeMine,
    confirmTicket,
    rejectTicket,
    reopenTicket,
  }
}
