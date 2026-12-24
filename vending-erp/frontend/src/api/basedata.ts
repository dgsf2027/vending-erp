import request from '@/utils/request'

/**
 * 基础档案 API(M1-2):商品 / SKU别名 / 供应商 / 机器与货道 / 补货参数 / 留痕查询。
 * 后端统一 R{code,message,data},request 已解包出 data。
 * 经手人:先用 header X-User-Name 占位(中文需 encodeURIComponent,后端会解码),SSO 后替换。
 */

// ---------- 类型 ----------

export interface PageResult<T> {
  records: T[]
  total: number
  size: number
  current: number
}

export interface Product {
  id?: number
  skuCode: string
  legacyCode?: string | null
  productName: string
  barcode?: string | null
  category?: string | null
  unit?: string
  boxSpec?: number | string | null
  shelfLifeDays?: number | null
  refCost?: number | string | null
  refPrice?: number | string | null
  productStatus?: string
  clearanceSince?: string | null
  minDisplayQty?: number | string | null
  remark?: string | null
  createTime?: string
}

export interface ProductLinkPreview {
  source: Product; target: Product; salesCount: number; aliasCount: number
  requestedSourceId: number; requestedTargetId: number; directionReason: string
  mergeHistory?: boolean; hasHistoryData?: boolean
  docItemCount?: number; ledgerCount?: number; machineSnapshotCount?: number
  poItemCount?: number; prekitCount?: number; slotCount?: number
  priceLogCount?: number; childCount?: number
  salesQty: number | string; salesAmount: number | string; salesNames: string[]
  blockers: string[]; autoClean: string[]; historyItems?: string[]
  executable: boolean; token: string
}
export function productLinkCandidates(id: number): Promise<Product[]> {
  return request.get(`/v1/basedata/products/${id}/link/candidates`)
}
export function previewProductLink(
  id: number,
  targetId: number,
  opts?: { mergeHistory?: boolean; keepId?: number | null },
): Promise<ProductLinkPreview> {
  return request.get(`/v1/basedata/products/${id}/link/preview`, {
    params: {
      targetId,
      mergeHistory: opts?.mergeHistory ?? false,
      keepId: opts?.keepId ?? undefined,
    },
  })
}
export function linkExistingProduct(
  id: number,
  targetId: number,
  token: string,
  opts?: { mergeHistory?: boolean; keepId?: number | null },
): Promise<void> {
  return request.post(
    `/v1/basedata/products/${id}/link`,
    {
      targetId,
      token,
      mergeHistory: opts?.mergeHistory ?? false,
      keepId: opts?.keepId ?? undefined,
    },
    opHeaders(),
  )
}

export interface SkuAlias {
  id?: number
  aliasCode: string
  aliasBarcode: string
  aliasName: string
  productId: number
  bindSource?: string
  aiConfidence?: number | null
  createTime?: string
}

export interface AliasPending {
  id: number
  aliasCode: string
  aliasBarcode: string
  aliasName: string
  hitCount: number
  suggestProductId?: number | null
  aiConfidence?: number | null
  llmCallId?: number | null
  pendingStatus: string
  createTime?: string
}

export interface Supplier {
  id?: number
  supplierCode: string
  supplierName: string
  contact?: string | null
  settleMethod?: string
  accountDays?: number
  openingPayable?: number | string
  coopStatus?: string
  remark?: string | null
}

export interface Machine {
  id?: number
  machineCode: string
  machineName: string
  deviceId: string
  location?: string | null
  model?: string | null
  slotCount?: number | null
  machineStatus?: string
  onlineDate?: string | null
  remark?: string | null
}

export interface Slot {
  id: number
  machineId: number
  slotNo: string
  productId?: number | null
  capacity: number | string
  currentQty: number | string
  slotStatus: string
}

export interface ReplenishConfig {
  id?: number
  scopeType?: string
  productId?: number
  machineId?: number
  cycleDays?: number | null
  serviceLevel?: number | string | null
  leadTimeDays?: number | string | null
  expireWarnDays?: number | null
  slowMinBoxes?: number | string | null
  slowMaxBoxes?: number | string | null
  llmModel?: string | null
}

export interface OpLog {
  id: number
  userName: string
  action: string
  targetType: string
  targetId: number
  beforeJson?: string | null
  afterJson?: string | null
  opTime: string
}

export interface PriceLog {
  id: number
  productId: number
  oldPrice?: number | null
  newPrice: number
  changeSource: string
  effectDate?: string | null
  createTime?: string
}

// ---------- 经手人占位 ----------

/** 取当前经手人姓名(SSO 前占位,可在 localStorage 里改 vend_user_name) */
export function currentUserName(): string {
  return localStorage.getItem('vend_user_name') || '演示用户'
}

function opHeaders() {
  return { headers: { 'X-User-Name': encodeURIComponent(currentUserName()) } }
}

// ---------- 商品 ----------

export function pageProducts(params: {
  current?: number
  size?: number
  keyword?: string
  category?: string
  productStatus?: string
  sortBy?: 'skuCode' | 'refPrice' | 'refCost' | 'profit'
  sortOrder?: 'asc' | 'desc'
}): Promise<PageResult<Product>> {
  return request.get('/v1/basedata/products', { params })
}

/** 只允许删除没有业务记录/配置引用的商品,服务端验证并留痕。 */
export function deleteProduct(id: number, silentError = false): Promise<void> {
  return request.delete(`/v1/basedata/products/${id}`, { ...opHeaders(), silentError })
}

export function getProduct(id: number): Promise<Product> {
  return request.get(`/v1/basedata/products/${id}`)
}

export function createProduct(data: Product): Promise<Product> {
  return request.post('/v1/basedata/products', data, opHeaders())
}

export function updateProduct(id: number, data: Product): Promise<Product> {
  return request.put(`/v1/basedata/products/${id}`, data, opHeaders())
}

export function changeProductStatus(id: number, targetStatus: string): Promise<Product> {
  return request.put(`/v1/basedata/products/${id}/status`, { targetStatus }, opHeaders())
}

// ---------- 商品建档导入(附件上传 → 自动解析 → 确认入档) ----------

/** 解析出来的一行,前端可就地编辑后原样回传;数字列一律 string,校验在服务端 */
export interface ProductImportRow {
  rowNo?: number
  skuCode: string
  requestedSkuCode?: string | null
  productName: string
  barcode?: string | null
  category?: string | null
  unit?: string | null
  boxSpec?: string | null
  shelfLifeDays?: string | null
  refCost?: string | null
  refPrice?: string | null
  caseCost?: string | null
  minDisplayQty?: string | null
  /** 在售/清仓中/停售;留空 = 新建按「在售」建档、更新保持原状态不动 */
  productStatus?: string | null
  remark?: string | null
  action?: string
  sourceCode?: string | null
  sourceName?: string | null
  sourceSpec?: string | null
  selectedProductId?: number | null
  confirmNew?: boolean
  updateExisting?: boolean
  matchReason?: string | null
  matchedProductName?: string | null
  candidates?: Product[]
  errorMsg?: string | null
  existingProductId?: number | null
}

export interface ProductImportParseResp {
  token?: string
  fileName: string
  rowTotal: number
  createCount: number
  updateCount: number
  errorCount: number
  /** 建完档能顺带消掉的待绑别名条数 */
  pendingHitCount: number
  headers: string[]
  warnings: string[]
  rows: ProductImportRow[]
}

export interface ProductImportCommitResp {
  batchId?: number
  matched?: number
  savedRows?: ProductImportRow[]
  failedRows?: ProductImportRow[]
  created: number
  updated: number
  failed: number
  aliasBound: number
  pendingCleared: number
  errors: { rowNo: number | null; skuCode: string | null; message: string }[]
}

/** 上传附件,立刻解析成商品行(不落库) */
export function parseProductImport(file: File): Promise<ProductImportParseResp> {
  const form = new FormData()
  form.append('file', file)
  return request.post('/v1/basedata/products/import/parse', form, {
    headers: { 'Content-Type': 'multipart/form-data' },
    timeout: 120000,
  })
}

/** 按列表内容入档(新建/更新 + 绑后台别名 + 消待绑队列) */
export function commitProductImport(rows: ProductImportRow[]): Promise<ProductImportCommitResp> {
  return request.post('/v1/basedata/products/import/commit', { rows }, { ...opHeaders(), timeout: 300000 })
}

/** 下载导入模板(走 axios 带令牌,再本地存盘) */
export async function downloadProductImportTemplate(): Promise<void> {
  const blob = (await request.get('/v1/basedata/products/import/template', {
    responseType: 'blob',
  })) as unknown as Blob
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = '商品导入模板.xlsx'
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
  URL.revokeObjectURL(url)
}

export function parseSmartProductImport(file: File): Promise<ProductImportParseResp> {
  const form = new FormData()
  form.append('file', file)
  return request.post('/v1/basedata/products/smart-import/parse', form, { timeout: 120000, silentError: true })
}

export function reviewSmartProductImport(rows: ProductImportRow[]): Promise<ProductImportParseResp> {
  return request.post('/v1/basedata/products/smart-import/review', { rows }, { timeout: 120000, silentError: true })
}

export function commitSmartProductImport(token: string, rows: ProductImportRow[], manualEntry = false): Promise<ProductImportCommitResp> {
  return request.post('/v1/basedata/products/smart-import/commit', { token, rows, manualEntry }, { ...opHeaders(), timeout: 300000, silentError: true })
}

export async function downloadSmartProductTemplate(): Promise<void> {
  const blob = await request.get('/v1/basedata/products/smart-import/template', { responseType: 'blob' }) as unknown as Blob
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = '商品导入模板.xlsx'
  link.click()
  URL.revokeObjectURL(url)
}

// ---------- SKU 别名 ----------

export function pageAliases(params: {
  current?: number
  size?: number
  productId?: number
  keyword?: string
}): Promise<PageResult<SkuAlias>> {
  return request.get('/v1/basedata/aliases', { params })
}

export function bindAlias(data: {
  aliasCode?: string
  aliasBarcode?: string
  aliasName: string
  productId: number
}): Promise<SkuAlias> {
  return request.post('/v1/basedata/aliases/bind', data, opHeaders())
}

export function unbindAlias(id: number): Promise<void> {
  return request.delete(`/v1/basedata/aliases/${id}`, opHeaders())
}

export function pageAliasPending(params: {
  current?: number
  size?: number
  pendingStatus?: string
}): Promise<PageResult<AliasPending>> {
  return request.get('/v1/basedata/alias-pending', { params })
}

export function confirmAliasPending(id: number, productId: number): Promise<SkuAlias> {
  return request.post(`/v1/basedata/alias-pending/${id}/confirm`, { productId }, opHeaders())
}

export function ignoreAliasPending(id: number): Promise<void> {
  return request.post(`/v1/basedata/alias-pending/${id}/ignore`, {}, opHeaders())
}

// ---------- 供应商 ----------

export function pageSuppliers(params: {
  current?: number
  size?: number
  keyword?: string
  coopStatus?: string
}): Promise<PageResult<Supplier>> {
  return request.get('/v1/basedata/suppliers', { params })
}

export function createSupplier(data: Supplier): Promise<Supplier> {
  return request.post('/v1/basedata/suppliers', data, opHeaders())
}

export function updateSupplier(id: number, data: Supplier): Promise<Supplier> {
  return request.put(`/v1/basedata/suppliers/${id}`, data, opHeaders())
}

export function changeSupplierStatus(id: number, targetStatus: string): Promise<Supplier> {
  return request.put(`/v1/basedata/suppliers/${id}/status`, { targetStatus }, opHeaders())
}

// ---------- 机器与货道 ----------

export interface MachineImportRow {
  rowNo: number
  deviceId: string
  machineName: string
  location: string
  machineCode: string
  action: string
  message: string
  warning?: string
  sourceRowCount?: number
}
export interface MachineImportPreview {
  fileName?: string
  headerRowNo: number
  sourceRows: number
  createCount: number
  existingCount: number
  errorCount: number
  rows: MachineImportRow[]
}
export interface MachineImportResult {
  created: number
  skipped: number
  rows: MachineImportRow[]
}
export function parseMachineList(file: File): Promise<MachineImportPreview> {
  const data = new FormData(); data.append('file', file)
  return request.post('/v1/basedata/machines/import/parse', data, { timeout: 120000 })
}
export function reviewMachineList(rows: MachineImportRow[]): Promise<MachineImportPreview> {
  return request.post('/v1/basedata/machines/import/review', { rows }, { timeout: 120000 })
}
export function commitMachineList(rows: MachineImportRow[]): Promise<MachineImportResult> {
  return request.post('/v1/basedata/machines/import/commit', { rows }, { ...opHeaders(), timeout: 120000 })
}
export function downloadMachineTemplate(): Promise<Blob> {
  return request.get('/v1/basedata/machines/import/template', { responseType: 'blob' })
}

export function pageMachines(params: {
  current?: number
  size?: number
  keyword?: string
  machineStatus?: string
}): Promise<PageResult<Machine>> {
  return request.get('/v1/basedata/machines', { params })
}

export function createMachine(data: Machine): Promise<Machine> {
  return request.post('/v1/basedata/machines', data, opHeaders())
}

export function updateMachine(id: number, data: Machine): Promise<Machine> {
  return request.put(`/v1/basedata/machines/${id}`, data, opHeaders())
}

export function changeMachineStatus(id: number, targetStatus: string): Promise<Machine> {
  return request.put(`/v1/basedata/machines/${id}/status`, { targetStatus }, opHeaders())
}

export function listSlots(machineId: number): Promise<Slot[]> {
  return request.get(`/v1/basedata/machines/${machineId}/slots`)
}

export function initSlots(
  machineId: number,
  data: { slotNos?: string[]; slotCount?: number; capacity?: number },
): Promise<Slot[]> {
  return request.post(`/v1/basedata/machines/${machineId}/slots/init`, data, opHeaders())
}

export function updateSlot(
  slotId: number,
  data: { productId?: number; capacity?: number; slotStatus?: string },
): Promise<Slot> {
  return request.put(`/v1/basedata/slots/${slotId}`, data, opHeaders())
}

// ---------- 补货参数 ----------

export function listReplenishConfigs(): Promise<ReplenishConfig[]> {
  return request.get('/v1/basedata/replenish-configs')
}

export function getGlobalReplenishConfig(): Promise<ReplenishConfig> {
  return request.get('/v1/basedata/replenish-configs/global')
}

export function saveReplenishConfig(data: ReplenishConfig): Promise<ReplenishConfig> {
  return request.put('/v1/basedata/replenish-configs', data, opHeaders())
}

export function deleteReplenishConfig(id: number): Promise<void> {
  return request.delete(`/v1/basedata/replenish-configs/${id}`, opHeaders())
}

// ---------- 留痕查询 ----------

export function pageOpLogs(params: {
  current?: number
  size?: number
  targetType?: string
  targetId?: number
}): Promise<PageResult<OpLog>> {
  return request.get('/v1/basedata/op-logs', { params })
}

export function pagePriceLogs(params: {
  current?: number
  size?: number
  productId?: number
}): Promise<PageResult<PriceLog>> {
  return request.get('/v1/basedata/price-logs', { params })
}


// ---------- P0-3 AI-First SKU 极速建档、规范名预览与 T0 自动归集撤销 ----------

export interface DuplicateCandidate {
  productId: number
  skuCode: string
  productName: string
  barcode?: string | null
  productStatus?: string | null
  matchType: 'EXACT_BARCODE' | 'EXACT_CANONICAL' | 'SIMILAR_CANDIDATE' | string
  score: number
  reason: string
}

export interface ProductSmartDraftResp {
  brand: string
  coreName: string
  flavor: string
  spec: string
  canonicalName: string
  originalRawName: string
  barcode: string
  category: string
  unit: string
  boxSpec: number | null
  shelfLifeDays: number | null
  refCost: number | null
  refPrice: number | null
  remark: string | null
  fieldStates: Record<string, 'green' | 'amber' | 'blue' | string>
  duplicateCandidates: DuplicateCandidate[]
  llmCallId?: number | null
  sourceMode?: string | null
  degraded?: boolean
  degradedReason?: string | null
}

export function smartDraftProduct(payload: { rawText?: string; barcode?: string }): Promise<ProductSmartDraftResp> {
  return request.post('/v1/basedata/products/smart-draft', payload)
}

export function normalizeProductName(payload: {
  productName: string
  brand?: string
  flavor?: string
  spec?: string
}): Promise<{ originalName: string; canonicalName: string; changed: boolean; brand: string; sizeSignatures: string[] }> {
  return request.post('/v1/basedata/products/normalize-name', payload)
}

export function revokeAutoAliasPending(id: number): Promise<void> {
  return request.post(`/v1/basedata/alias-pending/${id}/revoke-auto`)
}
