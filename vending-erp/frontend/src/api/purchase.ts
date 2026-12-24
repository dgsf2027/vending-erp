import request from '@/utils/request'
import { currentUserName, type PageResult } from '@/api/basedata'

/** 写操作统一带经手人头(SSO 前占位,与 basedata 同一套) */
function opHeaders() {
  return { headers: { 'X-User-Name': encodeURIComponent(currentUserName()) } }
}

/**
 * 采购模块 API(M1-4):轻量订货单(P0-5)/ 收货入库(doc 承载)/ 在途 / 价格本比价。
 * 统一 R{code,message,data},request 已解包出 data。
 */

// ---------- 类型 ----------

export interface PurchaseOrder {
  id?: number
  poNo?: string
  supplierId: number
  expectDate?: string | null
  poStatus?: string
  totalAmount?: number | string
  remark?: string | null
  createTime?: string
}

/** 列表/详情 VO:订货单 + 汇总 + 超期黄灯 */
export interface PoVo {
  po: PurchaseOrder
  itemCount: number
  qtyOrdered: number | string
  qtyReceived: number | string
  inTransitQty: number | string
  overdue: boolean
}

export interface PoItemRow {
  id: number
  poId: number
  productId: number
  qtyOrdered: number | string
  qtyReceived: number | string
  unitPrice: number | string
  amount: number | string
  skuCode?: string
  productName?: string
  boxSpec?: number | string | null
  unit?: string
}

export interface PoCreateReq {
  supplierId: number
  expectDate?: string | null
  remark?: string | null
  items: { productId: number; qtyOrdered: number; unitPrice?: number | null }[]
}

export interface ReceiptItemReq {
  productId: number
  qty: number
  expectQty?: number | null
  unitPrice: number
  amount?: number | null
  poItemId?: number | null
  remark?: string | null
}

export interface ReceiptCreateReq {
  supplierId: number
  bizDate: string
  purchaseOrderId?: number | null
  remark?: string | null
  items: ReceiptItemReq[]
}

export interface ReceiptHead {
  id: number
  docNo: string
  docStatus: string
  bizDate: string
  supplierId?: number | null
  purchaseOrderId?: number | null
  totalQty?: number | string
  totalAmount?: number | string
  remark?: string | null
}

export interface ReceiptItemRow {
  id: number
  productId: number
  skuCode?: string
  productName?: string
  qty: number | string
  expectQty?: number | string | null
  unitPrice: number | string
  amount: number | string
  poItemId?: number | null
  remark?: string | null
}

export interface ReceiptDetail {
  head: ReceiptHead
  items: ReceiptItemRow[]
}

export interface ReceiptListRow {
  id: number
  docNo: string
  bizDate: string
  docStatus: string
  supplierId?: number | null
  supplierName?: string | null
  purchaseOrderId?: number | null
  totalQty: number | string
  totalAmount: number | string
  taxRate?: number | string
  taxAmount?: number | string
  taxIncludedAmount?: number | string
  itemCount: number
  diffCount: number
  remark?: string | null
}

export interface PriceHistoryRow {
  supplierId: number | null
  supplierName: string | null
  lastPrice: number | string
  lastDate: string
  minPrice: number | string
  buyCount: number
}

export interface PriceCheckResult {
  lastPrice: number | string | null
  compareScope: string
  diffPct: number | string | null
  warn: boolean
  history: PriceHistoryRow[]
}

export interface InTransitRow {
  productId: number
  skuCode?: string
  productName?: string
  inTransitQty: number | string
}

// ---------- 订货单 ----------

export function pagePurchaseOrders(params: {
  current?: number
  size?: number
  poStatus?: string
  supplierId?: number
}): Promise<PageResult<PoVo>> {
  return request.get('/v1/purchase/orders', { params })
}

export function getPurchaseOrder(id: number): Promise<PoVo> {
  return request.get(`/v1/purchase/orders/${id}`)
}

export function getPurchaseOrderItems(id: number): Promise<PoItemRow[]> {
  return request.get(`/v1/purchase/orders/${id}/items`)
}

export function createPurchaseOrder(data: PoCreateReq): Promise<number> {
  return request.post('/v1/purchase/orders', data, opHeaders())
}

export function updatePurchaseOrder(id: number, data: PoCreateReq): Promise<void> {
  return request.put(`/v1/purchase/orders/${id}`, data, opHeaders())
}

export function placePurchaseOrder(id: number): Promise<void> {
  return request.post(`/v1/purchase/orders/${id}/place`, null, opHeaders())
}

export function cancelPurchaseOrder(id: number): Promise<void> {
  return request.post(`/v1/purchase/orders/${id}/cancel`, null, opHeaders())
}

export function closePurchaseOrder(id: number): Promise<void> {
  return request.post(`/v1/purchase/orders/${id}/close`, null, opHeaders())
}

// ---------- 在途 ----------

export function listInTransit(): Promise<InTransitRow[]> {
  return request.get('/v1/purchase/in-transit')
}

export function getInTransit(productId: number): Promise<{
  productId: number
  inTransitQty: number | string
  lines: { poNo: string; expectDate?: string; qtyOrdered: number; qtyReceived: number; overdue: boolean }[]
}> {
  return request.get(`/v1/purchase/in-transit/${productId}`)
}

// ---------- 收货入库 ----------

export function createReceiptFromPo(poId: number, bizDate?: string): Promise<ReceiptDetail> {
  return request.post(`/v1/purchase/orders/${poId}/receipts`, null, { params: { bizDate } })
}

export function createReceipt(data: ReceiptCreateReq): Promise<ReceiptDetail> {
  return request.post('/v1/purchase/receipts', data)
}

export function updateReceipt(docId: number, data: ReceiptCreateReq): Promise<ReceiptDetail> {
  return request.put(`/v1/purchase/receipts/${docId}`, data)
}

export function confirmReceipt(docId: number): Promise<ReceiptDetail> {
  return request.post(`/v1/purchase/receipts/${docId}/confirm`)
}

/** 未入库单据转作废；已入库单据必须走红冲预览及确认。 */
export function deleteReceiptDraft(docId: number): Promise<void> {
  return request.delete(`/v1/purchase/receipts/${docId}`, opHeaders())
}

export function listReceipts(): Promise<ReceiptListRow[]> {
  return request.get('/v1/purchase/receipts')
}

export function getReceipt(docId: number): Promise<ReceiptDetail> {
  return request.get(`/v1/purchase/receipts/${docId}`)
}

// ---------- 价格本 / 比价 ----------

export function getPriceHistory(productId: number, supplierId?: number): Promise<PriceHistoryRow[]> {
  return request.get('/v1/purchase/price-history', { params: { productId, supplierId } })
}

export function priceCheck(productId: number, supplierId?: number, price?: number): Promise<PriceCheckResult> {
  return request.get('/v1/purchase/price-check', { params: { productId, supplierId, price } })
}

// ---------- Excel 列表导入（校验后带入录单窗口） ----------
export type PurchaseImportKind = 'receipt' | 'order'
export interface PurchaseImportLine {
  rowNo: number
  productId: number
  skuCode: string
  productName: string
  sourceName?: string | null
  qty: number
  unitPrice: number | null
  boxSpec?: number | null
  boxCount?: number | null
  boxPrice?: number | null
  totalPrice?: number | null
}
export interface PurchaseImportPreview {
  rows: PurchaseImportLine[]
  errors: string[]
}
export function previewPurchaseImport(kind: PurchaseImportKind, file: File): Promise<PurchaseImportPreview> {
  const data = new FormData()
  data.append('file', file)
  return request.post(`/v1/purchase/import/${kind}/preview`, data)
}

export interface PurchaseSalesCandidate {
  productId: number
  skuCode: string
  productName: string
  unit: string
  boxSpec: number | null
  salesQty: number
  firstSale?: string
  lastSale?: string
  salesNames: string[]
  reason: string
}
export interface PurchaseWorkbookRow {
  rowNo: number
  bizDate: string
  sectionKey?: string | null
  sectionTitle?: string | null
  sourceName: string
  skuCode: string
  hint: string
  boxSpec: number | null
  boxCount: number | null
  boxPrice: number | null
  qty: number
  totalPrice: number
  unitPrice: number
  confirmed: boolean
  needsConfirmation: boolean
  suggestedProductId?: number
  matchedProductId?: number | null
  matchedSkuCode?: string | null
  matchedProductName?: string | null
  matchStatus?: 'matched' | 'unmatched'
  matchMessage: string
  allocations: { productId: number | null; qty: number | null }[]
  candidates: PurchaseSalesCandidate[]
  errors: string[]
}
export interface PurchaseWorkbookSection {
  key: string
  title: string
  bizDate: string
  note?: string | null
  totalBoxCount?: number | null
  totalQty: number
  totalAmount: number
  rowNos: number[]
}
export interface PurchaseWorkbookGroup {
  productId: number
  skuCode: string
  productName: string
  unit: string
  qty: number
  totalPrice: number
  unitPrice: number
  sourceRows: number[]
  sourceNames: string[]
}
export interface PurchaseWorkbookDay {
  bizDate: string
  sourceCount: number
  totalQty: number
  totalAmount: number
  lines: PurchaseWorkbookGroup[]
  errors: string[]
}
export interface PurchaseWorkbookPreview {
  fileName?: string
  sheetTitle?: string | null
  skippedSubtotals?: number
  sections?: PurchaseWorkbookSection[]
  rows: PurchaseWorkbookRow[]
  days: PurchaseWorkbookDay[]
  errors: string[]
  warnings: string[]
}
export interface PurchaseWorkbookDraft {
  kind: PurchaseImportKind
  day: PurchaseWorkbookDay
  fileName: string
  sourceKey: string
}
export function previewPurchaseWorkbook(file: File): Promise<PurchaseWorkbookPreview> {
  const data = new FormData(); data.append('file', file)
  return request.post('/v1/purchase/import/receipt/workbook/preview', data, { timeout: 120000 })
}
export function reviewPurchaseWorkbook(rows: PurchaseWorkbookRow[], defaultDate?: string): Promise<PurchaseWorkbookPreview> {
  return request.post('/v1/purchase/import/receipt/workbook/review', { rows, defaultDate }, { timeout: 120000 })
}
export function purchaseWorkbookTemplate(): Promise<Blob> {
  return request.get('/v1/purchase/import/receipt/workbook/template', { responseType: 'blob' })
}

export interface PurchaseStockGroup {
  key: string; name: string; targetId: number; members: PurchaseWorkbookRow['candidates']; sourceRows: number[]
}
export interface PurchaseStockChoice { key: string; targetId: number; memberIds: number[]; confirmed: boolean }
export interface PurchaseSimplePreview {
  batchKey: string; preview: PurchaseWorkbookPreview; groups: PurchaseStockGroup[]; receiptIds: number[]
}
export function previewSimplePurchase(file: File): Promise<PurchaseSimplePreview> {
  const data = new FormData(); data.append('file', file)
  return request.post('/v1/purchase/import/receipt/workbook/simple-preview', data, { timeout: 120000 })
}
export function commitSimplePurchase(data: {
  batchKey: string; supplierId: number; defaultDate?: string; rememberBindings?: boolean; groups: PurchaseStockChoice[]; rows: { rowNo: number; productId: number }[]
}): Promise<{ receiptIds: number[]; alreadyImported: boolean }> {
  return request.post('/v1/purchase/import/receipt/workbook/commit', data, { timeout: 120000 })
}

export interface PurchasePhotoCandidate {
  productId: number
  productName: string
  skuCode: string
  boxSpec: number | null
  unit: string | null
  score: number
}
export interface PurchasePhotoLine {
  rowNo: number
  sourceName: string | null
  sourceUnit: string | null
  sourceSpec: string | null
  unitMode: 'base' | 'box' | null
  productId: number | null
  productName: string | null
  skuCode: string | null
  matchKind?: 'exact' | 'suggested' | 'none' | 'manual'
  candidates?: PurchasePhotoCandidate[]
  boxSpec: number | null
  unit: string | null
  qty: number | null
  unitPrice: number | null
  sourceAmount: number | null
  calculatedAmount: number | null
  lastUnitPrice?: number | null
  priceChangePct?: number | null
  priceAlert?: boolean
  fieldState?: 'green' | 'yellow' | 'excluded'
  crossedOut: boolean
  uncertain: boolean
  warnings: string[]
}
export interface PurchaseSupplierCandidate {
  supplierId: number
  supplierName: string
  score: number
}
export interface PurchasePhotoPreview {
  documentNo: string | null
  bizDate: string | null
  supplierName: string | null
  supplierId: number | null
  supplierMatchKind?: 'exact' | 'suggested' | 'none'
  supplierCandidates?: PurchaseSupplierCandidate[]
  declaredTotal: number | null
  calculatedTotal: number
  taxAmount?: number
  taxIncludedTotal?: number
  rows: PurchasePhotoLine[]
  warnings: string[]
  duplicateWarnings?: string[]
  hardStopReasons?: string[]
  llmCallId?: number | null
  degraded?: boolean
  degradedReason?: string | null
  sourceMode?: string
}
export interface PurchasePhotoDraft {
  documentNo: string | null
  bizDate: string
  supplierId: number
  declaredTotal: number | null
  rows: Array<{
    productId: number; sourceName: string | null; qty: number; unitPrice: number
    boxSpec: number | null; boxCount: number | null; boxPrice: number | null; totalPrice: number
  }>
}
export function previewPurchasePhoto(file: File, signal?: AbortSignal, graceful = true): Promise<PurchasePhotoPreview> {
  const data = new FormData()
  data.append('file', file)
  return request.post('/v1/purchase/import/receipt/photo-preview', data, {
    params: { graceful },
    timeout: 150000,
    signal,
    silentError: true,
  })
}
export function previewPurchaseText(text: string): Promise<PurchasePhotoPreview> {
  return request.post('/v1/purchase/import/receipt/text-preview', { text }, { timeout: 60000 })
}
export function purchaseImportTemplate(kind: PurchaseImportKind): Promise<Blob> {
  return request.get(`/v1/purchase/import/${kind}/template`, { responseType: 'blob' })
}

export function exportReceiptXlsx(docId: number): Promise<Blob> {
  return request.get(`/v1/purchase/receipts/${docId}/export`, { responseType: 'blob', timeout: 60000 })
}

export function exportReceiptsBatchXlsx(ids: number[]): Promise<Blob> {
  return request.post('/v1/purchase/receipts/export', { ids }, { responseType: 'blob', timeout: 60000 })
}

export interface ReceiptRestoreResult {
  docId: number
  docNo: string
  fromStatus: string
  toStatus: string
  removedRedDocs: string[]
  adjustedProducts: number
  settleNote: string
  totalQty: number | string
  totalAmount: number | string
  taxAmount: number | string
  taxIncludedAmount: number | string
}

export function restoreReceipt(docId: number): Promise<ReceiptRestoreResult> {
  return request.post(`/v1/purchase/receipts/${docId}/restore`, null, opHeaders())
}
