<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import ProductSelect from '@/components/basedata/ProductSelect.vue'
import PurchasePhotoImportDialog from '@/components/purchase/PurchasePhotoImportDialog.vue'
import PurchaseWorkbookImportDialog from '@/components/purchase/PurchaseWorkbookImportDialog.vue'
import { previewPurchaseText, type PurchasePhotoDraft, type PurchasePhotoPreview } from '@/api/purchase'
import RedFlushDialog from '@/components/doc/RedFlushDialog.vue'
import CostAdjustDialog from '@/components/doc/CostAdjustDialog.vue'
import DocDetailDrawer from '@/components/doc/DocDetailDrawer.vue'
import { pageSuppliers, type Supplier } from '@/api/basedata'
import {
  confirmReceipt, createReceipt, getReceipt, listReceipts, priceCheck,
  updateReceipt, deleteReceiptDraft, exportReceiptXlsx, exportReceiptsBatchXlsx,
  restoreReceipt,
  type PriceCheckResult, type ReceiptDetail, type ReceiptListRow,
} from '@/api/purchase'
import { calcPurchaseGross, calcPurchaseTax } from '@/utils/tax'

/**
 * 采购入库页:
 * 按表格导入 / 拍照识别 / 直接录入库 → 核对数量与进价 → 确认入库(自动过账+更新价格本)。
 * 比价提示内嵌在录单行(涨幅>20% 黄灯)。
 */

const workbookVisible = ref(false)
const photoImportVisible = ref(false)
const photoInitialPreview = ref<PurchasePhotoPreview | null>(null)
const wechatText = ref('')
const textParsing = ref(false)
function openPhotoDialog() {
  photoInitialPreview.value = null
  photoImportVisible.value = true
}
async function parseWechatList() {
  if (!wechatText.value.trim()) {
    ElMessage.warning('请先粘贴微信拿货清单文本')
    return
  }
  textParsing.value = true
  try {
    photoInitialPreview.value = await previewPurchaseText(wechatText.value)
    photoImportVisible.value = true
  } finally {
    textParsing.value = false
  }
}

async function applyPhotoImport(draft: PurchasePhotoDraft) {
  quickReceive()
  receiveForm.supplierId = draft.supplierId
  receiveForm.bizDate = draft.bizDate
  receiveForm.remark = draft.documentNo ? `拿货单号：${draft.documentNo}` : '拍照识别拿货单，已人工核对'
  receiveForm.rows = draft.rows.map((line) => ({
    productId: line.productId, sourceName: line.sourceName || undefined,
    expectQty: null, qty: line.qty, unitPrice: line.unitPrice,
    amount: line.totalPrice != null ? roundTo(Number(line.totalPrice), 2) : roundTo(Number(line.qty) * Number(line.unitPrice), 2),
    poItemId: null, hint: null,
    boxSpec: line.boxSpec, boxCount: line.boxCount,
    boxPrice: line.boxPrice,
  }))
  receiveSaving.value = true
  try {
    const detail = await createReceipt(buildReceiptPayload())
    receiveDocId.value = detail.head.id
    receiveDocNo.value = detail.head.docNo
    ElMessage.success('已生成入库草稿；确认入库前库存不会变化')
    refreshReceipts()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '草稿保存失败，请在表单中重试')
  } finally {
    receiveSaving.value = false
  }
}

// ============================== 主数据 ==============================

const supplierMap = ref<Record<number, string>>({})
const suppliers = ref<Supplier[]>([])

async function loadSuppliers() {
  const page = await pageSuppliers({ current: 1, size: 200 })
  suppliers.value = page.records
  supplierMap.value = Object.fromEntries(page.records.map((s) => [s.id!, s.supplierName]))
}

// ---------- 通用单据详情抽屉(P2-3,七律#3:入库单号可点) ----------
const docDrawerVisible = ref(false)
const docDrawerId = ref<number | null>(null)
function openDocDrawer(docId: number) {
  docDrawerId.value = docId
  docDrawerVisible.value = true
}

// ============================== 比价提示(内嵌) ==============================

async function checkPrice(item: { productId: number | null; unitPrice: number | null; hint?: PriceCheckResult | null }, supplierId: number | null) {
  if (!item.productId) return
  item.hint = await priceCheck(item.productId, supplierId ?? undefined, item.unitPrice ?? undefined)
}

function hintText(hint?: PriceCheckResult | null): string {
  if (!hint) return ''
  if (hint.lastPrice == null) return '首次采购,无历史价'
  const base = `最近价 ¥${hint.lastPrice}(${hint.compareScope})`
  if (hint.diffPct == null) return base
  const pct = Number(hint.diffPct)
  return `${base} · ${pct > 0 ? '涨' : pct < 0 ? '降' : '持平'} ${Math.abs(pct)}%`
}

// ============================== 收货录入(应收/实收) ==============================

interface ReceiveRow {
  productId: number | null
  productName?: string
  skuCode?: string
  sourceName?: string
  remark?: string
  expectQty: number | null
  qty: number | null
  unitPrice: number | null
  amount: number | null
  poItemId: number | null
  hint?: PriceCheckResult | null
  boxSpec?: number | null
  boxCount?: number | null
  boxPrice?: number | null
}

const receiveVisible = ref(false)
const receiveSaving = ref(false)
/** 收货中的草稿单(直录模式确认时才建单) */
const receiveDocId = ref<number | null>(null)
const receiveDocNo = ref('')
const receiveForm = reactive({
  supplierId: null as number | null,
  purchaseOrderId: null as number | null,
  bizDate: new Date().toISOString().slice(0, 10),
  remark: '',
  rows: [] as ReceiveRow[],
})

/** 打开已有草稿继续录 */
async function resumeReceive(receipt: ReceiptListRow) {
  const detail = await getReceipt(receipt.id)
  fillReceiveFromDetail(detail)
  receiveVisible.value = true
}

function fillReceiveFromDetail(detail: ReceiptDetail) {
  receiveDocId.value = detail.head.id
  receiveDocNo.value = detail.head.docNo
  receiveForm.supplierId = detail.head.supplierId ?? null
  receiveForm.purchaseOrderId = detail.head.purchaseOrderId ?? null
  receiveForm.bizDate = detail.head.bizDate
  receiveForm.remark = detail.head.remark || ''
  receiveForm.rows = detail.items.map((i) => ({
    productId: i.productId,
    productName: i.productName,
    skuCode: i.skuCode,
    expectQty: i.expectQty == null ? null : Number(i.expectQty),
    qty: Number(i.qty),
    unitPrice: Number(i.unitPrice),
    amount: Number(i.amount) > 0 ? roundTo(Number(i.amount), 2) : roundTo(Number(i.qty) * Number(i.unitPrice), 2),
    remark: i.remark || undefined,
    poItemId: i.poItemId ?? null,
    hint: null,
  }))
}

/** 直接录入采购入库单 */
function quickReceive() {
  receiveDocId.value = null
  receiveDocNo.value = ''
  receiveForm.supplierId = null
  receiveForm.purchaseOrderId = null
  receiveForm.bizDate = new Date().toISOString().slice(0, 10)
  receiveForm.remark = ''
  receiveForm.rows = [{ productId: null, expectQty: null, qty: null, unitPrice: null, amount: null, poItemId: null, hint: null }]
  receiveVisible.value = true
}

function addReceiveRow() {
  receiveForm.rows.push({ productId: null, expectQty: null, qty: null, unitPrice: null, amount: null, poItemId: null, hint: null })
}

function onReceiveProductChanged(row: ReceiveRow) {
  row.boxSpec = row.boxCount = row.boxPrice = null
  checkPrice(row, receiveForm.supplierId)
}

function diffOf(row: ReceiveRow): number | null {
  if (row.expectQty == null || row.qty == null) return null
  return Number(row.qty) - Number(row.expectQty)
}

function roundTo(v: number, digits: number) {
  return Number(v.toFixed(digits))
}

function isPos(v: number | null | undefined): v is number {
  return v != null && Number.isFinite(v) && v > 0
}

const receiveTotal = computed(() =>
  receiveForm.rows.reduce((sum, r) => sum + receiptRowAmount(r), 0))
const receiveTax = computed(() => calcPurchaseTax(receiveTotal.value))
const receiveGrossTotal = computed(() => calcPurchaseGross(receiveTotal.value))

function receiptRowAmount(row: ReceiveRow) {
  if (isPos(row.amount)) return row.amount
  return (Number(row.qty) || 0) * (Number(row.unitPrice) || 0)
}

/** 数量 / 单价 / 金额三列联动：任意填满两项自动反推第三项 */
function updateReceiptNumber(row: ReceiveRow, field: 'qty' | 'unitPrice' | 'amount', value: number | null | undefined) {
  const next = value != null && Number.isFinite(value) ? value : null
  if (row[field] === next) return
  row.boxSpec = row.boxCount = row.boxPrice = null
  row[field] = next

  if (field === 'qty') {
    if (isPos(row.qty)) {
      if (isPos(row.unitPrice)) {
        row.amount = roundTo(row.qty * row.unitPrice, 2)
      } else if (isPos(row.amount)) {
        row.unitPrice = roundTo(row.amount / row.qty, 4)
        checkPrice(row, receiveForm.supplierId)
      }
    }
  } else if (field === 'unitPrice') {
    if (isPos(row.unitPrice)) {
      if (isPos(row.qty)) {
        row.amount = roundTo(row.qty * row.unitPrice, 2)
      } else if (isPos(row.amount)) {
        row.qty = roundTo(row.amount / row.unitPrice, 3)
      }
      checkPrice(row, receiveForm.supplierId)
    }
  } else if (field === 'amount') {
    if (isPos(row.amount)) {
      if (isPos(row.qty)) {
        row.unitPrice = roundTo(row.amount / row.qty, 4)
        checkPrice(row, receiveForm.supplierId)
      } else if (isPos(row.unitPrice)) {
        row.qty = roundTo(row.amount / row.unitPrice, 3)
      }
    }
  }
}
function receiptRowsComplete() {
  return receiveForm.rows.length > 0 && receiveForm.rows.every(r => r.productId && Number.isFinite(Number(r.qty))
    && Number(r.qty) > 0 && Number.isFinite(Number(r.unitPrice)) && Number(r.unitPrice) > 0)
}

function buildReceiptPayload() {
  const rows = receiveForm.rows.filter((r) => r.productId && r.qty && r.unitPrice)
  return {
    supplierId: receiveForm.supplierId!,
    bizDate: receiveForm.bizDate,
    purchaseOrderId: receiveForm.purchaseOrderId,
    remark: receiveForm.remark || null,
    items: rows.map((r) => ({
      productId: r.productId!,
      qty: Number(r.qty),
      expectQty: r.expectQty,
      unitPrice: Number(r.unitPrice),
      amount: isPos(r.amount) ? roundTo(r.amount, 2) : null,
      poItemId: r.poItemId,
      remark: r.remark || null,
    })),
  }
}

/** 确认入库:草稿保存 → 确认(自动过账库存) */
async function saveAndConfirm() {
  if (receiveSaving.value) return
  if (!receiveForm.supplierId) return ElMessage.warning('请选择供应商')
  if (!receiptRowsComplete()) return ElMessage.warning('请补齐每一行的商品、实收数量和单价，或移除空行')
  const payload = buildReceiptPayload()
  if (!payload.items.length) return ElMessage.warning('至少一行完整的 商品+实收数+单价')
  const diffRows = receiveForm.rows.filter((r) => diffOf(r) != null && diffOf(r) !== 0)
  if (diffRows.length) {
    await ElMessageBox.confirm(
      `有 ${diffRows.length} 行实收≠应收(按实收入账,差异自动标注在单据上),确认继续?`,
      '收货差异确认', { type: 'warning' },
    )
  }
  receiveSaving.value = true
  try {
    let docId = receiveDocId.value
    if (docId) {
      await updateReceipt(docId, payload)
    } else {
      const detail = await createReceipt(payload)
      docId = detail.head.id
      receiveDocId.value = docId
      receiveDocNo.value = detail.head.docNo
    }
    const confirmed = await confirmReceipt(docId!)
    ElMessage.success(`已确认入库 ${confirmed.head.docNo}:库存已过账`)
    receiveVisible.value = false
    refreshReceipts()
  } catch {
    // 请求层已展示错误；保留已生成的草稿编号，重试时更新原草稿。
  } finally {
    receiveSaving.value = false
  }
}

/** 只存草稿不确认 */
async function saveDraftOnly() {
  if (receiveSaving.value) return
  if (!receiveForm.supplierId) return ElMessage.warning('请选择供应商')
  if (!receiptRowsComplete()) return ElMessage.warning('请补齐每一行的商品、实收数量和单价，或移除空行')
  const payload = buildReceiptPayload()
  if (!payload.items.length) return ElMessage.warning('至少一行完整的 商品+实收数+单价')
  receiveSaving.value = true
  try {
    if (receiveDocId.value) {
      await updateReceipt(receiveDocId.value, payload)
    } else {
      const detail = await createReceipt(payload)
      receiveDocId.value = detail.head.id
      receiveDocNo.value = detail.head.docNo
    }
    ElMessage.success('草稿已保存,可稍后确认入库')
    receiveVisible.value = false
    refreshReceipts()
  } catch {
    // 请求层已展示错误，保留表单供修正或重试。
  } finally { receiveSaving.value = false }
}

// ============================== 入库单历史 ==============================

const receipts = ref<ReceiptListRow[]>([])
const receiptDetailVisible = ref(false)
const receiptDetail = ref<ReceiptDetail | null>(null)
const showRemovedReceipts = ref(false)
const deletingReceiptId = ref<number | null>(null)
const restoringReceiptId = ref<number | null>(null)
const exportingReceiptId = ref<number | null>(null)
const batchExporting = ref(false)
const selectedReceiptIds = ref<number[]>([])
const removedReceiptStatuses = ['已作废', '已红冲']
const removableReceiptStatuses = ['草稿', '待确认', '已确认', '待结算', '已结算']
const removedReceiptCount = computed(() => receipts.value.filter(row => removedReceiptStatuses.includes(row.docStatus)).length)
const visibleReceipts = computed(() => receipts.value.filter(row => showRemovedReceipts.value || !removedReceiptStatuses.includes(row.docStatus)))
const confirmedReceiptStatuses = ['已确认', '待结算', '已结算', '已完成']

function receiptTaxAmount(row: Pick<ReceiptListRow, 'totalAmount' | 'taxAmount'>) {
  return row.taxAmount != null ? Number(row.taxAmount) : calcPurchaseTax(row.totalAmount)
}

function receiptGrossAmount(row: Pick<ReceiptListRow, 'totalAmount' | 'taxIncludedAmount'>) {
  return row.taxIncludedAmount != null ? Number(row.taxIncludedAmount) : calcPurchaseGross(row.totalAmount)
}

const activeReceiptTotals = computed(() => {
  const confirmed = receipts.value.filter((row) => confirmedReceiptStatuses.includes(row.docStatus))
  const base = confirmed.reduce((sum, row) => sum + Number(row.totalAmount || 0), 0)
  const tax = confirmed.reduce((sum, row) => sum + receiptTaxAmount(row), 0)
  const gross = confirmed.reduce((sum, row) => sum + receiptGrossAmount(row), 0)
  return { count: confirmed.length, base, tax, gross }
})

async function removeReceipt(row: Pick<ReceiptListRow, 'id' | 'docNo' | 'docStatus' | 'totalAmount'>) {
  if (deletingReceiptId.value !== null || !removableReceiptStatuses.includes(row.docStatus)) return
  if (!['草稿', '待确认'].includes(row.docStatus)) {
    reverseDocId.value = row.id
    redFlushVisible.value = true
    return
  }
  deletingReceiptId.value = row.id
  try {
    await ElMessageBox.confirm(
      `删除 ${row.docNo}（¥${Number(row.totalAmount || 0).toFixed(2)}）？这张单据尚未入库，删除不会改变库存，记录会保留在“显示已删除/撤销”中。`,
      '删除采购入库单', { type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消' },
    )
    await deleteReceiptDraft(row.id)
    if (receiptDetail.value?.head.id === row.id) receiptDetailVisible.value = false
    ElMessage.success('已删除，库存未变动')
    await refreshReceipts()
  } catch {
    // 取消不作处理；接口失败由统一请求层提示，原记录仍留在列表中。
  } finally {
    deletingReceiptId.value = null
  }
}

async function refreshReceipts() {
  receipts.value = await listReceipts()
  selectedReceiptIds.value = []
}

function onReceiptSelectionChange(rows: ReceiptListRow[]) {
  selectedReceiptIds.value = rows.map((r) => r.id)
}

function triggerBlobDownload(blob: Blob, filename: string) {
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  document.body.appendChild(a)
  a.click()
  a.remove()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}

async function exportSingleReceipt(row: Pick<ReceiptListRow, 'id' | 'docNo'>) {
  if (exportingReceiptId.value !== null) return
  exportingReceiptId.value = row.id
  try {
    const blob = await exportReceiptXlsx(row.id)
    triggerBlobDownload(blob, `采购入库单-${row.docNo}.xlsx`)
    ElMessage.success(`已导出 ${row.docNo}.xlsx`)
  } catch {
    // 错误已由统一请求层提示
  } finally {
    exportingReceiptId.value = null
  }
}

function findConfirmedDuplicates(target: Pick<ReceiptListRow, 'id' | 'bizDate' | 'supplierId' | 'totalQty' | 'totalAmount'>) {
  return receipts.value.filter((row) =>
    row.id !== target.id
    && confirmedReceiptStatuses.includes(row.docStatus)
    && row.bizDate === target.bizDate
    && (row.supplierId ?? null) === (target.supplierId ?? null)
    && Number(row.totalQty || 0) === Number(target.totalQty || 0)
    && Number(Number(row.totalAmount || 0).toFixed(2)) === Number(Number(target.totalAmount || 0).toFixed(2)),
  )
}

async function restoreRemovedReceipt(row: Pick<ReceiptListRow, 'id' | 'docNo' | 'docStatus' | 'bizDate' | 'supplierId' | 'totalQty' | 'totalAmount'>) {
  if (restoringReceiptId.value !== null || !removedReceiptStatuses.includes(row.docStatus)) return
  const tax = calcPurchaseTax(row.totalAmount)
  const gross = calcPurchaseGross(row.totalAmount)
  const dups = findConfirmedDuplicates(row)
  const actionDesc = row.docStatus === '已红冲'
    ? '将自动撤销对应的红冲单，把本单恢复为「已确认」并恢复应付结算单，同时重算受影响商品的库存流水结存与加权成本（消除跨月负入库）。'
    : '将把本单恢复为「已确认」，自动过账库存、生成应付结算单并重算加权成本。'
  const dupWarn = dups.length
    ? `\n\n⚠️ 注意：当前已存在同日期、同数量、同金额的已确认单据（${dups.map((d) => d.docNo).join('、')}），请确认不是重复恢复！`
    : ''
  try {
    await ElMessageBox.confirm(
      `确认恢复 ${row.docNo}（${row.bizDate}，数量 ${Number(row.totalQty || 0)}，货款 ¥${Number(row.totalAmount || 0).toFixed(2)}，税费 ¥${tax.toFixed(2)}，含税 ¥${gross.toFixed(2)}）？\n\n${actionDesc}${dupWarn}`,
      '恢复入库并自动调整库存',
      {
        type: dups.length ? 'warning' : 'info',
        confirmButtonText: dups.length ? '确认仍要恢复' : '确认恢复并调整库存',
        cancelButtonText: '取消',
      },
    )
  } catch {
    return
  }
  restoringReceiptId.value = row.id
  try {
    const res = await restoreReceipt(row.id)
    if (receiptDetail.value?.head.id === row.id) receiptDetailVisible.value = false
    const redPart = res.removedRedDocs?.length ? `已撤销红冲单 ${res.removedRedDocs.join('、')}，` : ''
    ElMessage.success(`已恢复 ${res.docNo}：${redPart}自动重算 ${res.adjustedProducts} 个商品库存与加权成本`)
    await refreshReceipts()
  } catch {
    // 错误已由统一请求层提示
  } finally {
    restoringReceiptId.value = null
  }
}

async function exportBatchReceipts() {
  if (batchExporting.value) return
  const targetIds = selectedReceiptIds.value.length > 0
    ? selectedReceiptIds.value
    : visibleReceipts.value.map((r) => r.id)
  if (!targetIds.length) {
    ElMessage.warning('当前没有可导出的采购入库单')
    return
  }
  batchExporting.value = true
  try {
    const blob = await exportReceiptsBatchXlsx(targetIds)
    const today = new Date().toISOString().slice(0, 10)
    triggerBlobDownload(blob, `采购入库批量导出-${today}.xlsx`)
    ElMessage.success(`已批量导出 ${targetIds.length} 张采购入库单（含汇总与商品明细）`)
  } catch {
    // 错误已由统一请求层提示
  } finally {
    batchExporting.value = false
  }
}

async function openReceiptDetail(row: ReceiptListRow) {
  receiptDetail.value = await getReceipt(row.id)
  receiptDetailVisible.value = true
}

async function confirmFromList(row: ReceiptListRow) {
  await ElMessageBox.confirm(`确认入库 ${row.docNo}?确认后库存自动过账,单据不可再改(只能红冲)。`, '确认入库', { type: 'warning' })
  await confirmReceipt(row.id)
  ElMessage.success('已确认入库')
  refreshReceipts()
}

function docStatusChip(status: string) {
  return { 草稿: 'c-gray', 待确认: 'c-blue', 已确认: 'c-green', 待结算: 'c-amber', 已结算: 'c-green', 已完成: 'c-green', 已红冲: 'c-red', 已作废: 'c-gray' }[status] || 'c-gray'
}

// ============================== 红冲 / 成本调整(M1-7) ==============================

const redFlushVisible = ref(false)
const costAdjustVisible = ref(false)
const reverseDocId = ref<number | null>(null)
/** 成本调整对话框的商品名映射(从入库单详情行带出) */
const reverseProductNames = computed<Record<number, string>>(() =>
  Object.fromEntries((receiptDetail.value?.items || [])
    .map((i: any) => [i.productId, `${i.skuCode ?? ''} · ${i.productName ?? i.productId}`])))

function openCostAdjust() {
  if (!receiptDetail.value) return
  reverseDocId.value = receiptDetail.value.head.id
  costAdjustVisible.value = true
}

function afterReverse() {
  receiptDetailVisible.value = false
  refreshReceipts()
}

onMounted(() => {
  loadSuppliers()
  refreshReceipts()
})
</script>

<template>
  <div class="ledger-page">
    <div class="ledger-crumb">园区小卖 ERP / 采购入库</div>
    <div class="ledger-title">
      <h2>采购入库</h2>
      <span class="sub">上传送货单/拿货表，按原表样式核对：绿色自动匹配，红色手动绑定后直接入库</span>
    </div>
    <p class="ledger-note">
      采购表格点<b>「按表格导入」</b>，按送货单明细表集中核对（绿色自动匹配、红色手动绑定修改）后整表入库；手写单可用<b>「拍照识别」</b>，也可<b>「直接录入库」</b>手填。
    </p>

    <!-- 编号流程条(设计七律#2) -->
    <div class="flow-strip">
      <div class="flow-step on">① 导入 / 录单<span class="mini">按表格导入、拍照识别或直接录入库</span></div>
      <div class="flow-arrow">→</div>
      <div class="flow-step on">② 核对明细<span class="mini">核对商品、实收数量与进货单价</span></div>
      <div class="flow-arrow">→</div>
      <div class="flow-step on">③ 确认入库<span class="mini">自动过账库存+更新采购价格本</span></div>
    </div>

    <!-- AI-First 顶部翻转主投喂区(P0-2: 拍图/贴微信清单/传Excel → 三态核对 → ≤3步确认入库) -->
    <div class="ledger-card ai-topflip-card" data-block="purchase-ai-topflip">
      <div class="ai-topflip-head">
        <div>
          <h3 style="margin: 0">⚡ 智能投喂入库 <span class="chip c-green">AI-First 顶部翻转 · ≤3步入库</span></h3>
          <p class="mini" style="margin: 4px 0 0">
            先丢原始材料（拍送货单照片 / 粘贴微信拿货文字 / 传 Excel 表），系统 0ms 规则+8200 中台自动拆单匹品、查重、比对涨价并重算 3% 税额；你只核对 🟡 标橙项。
          </p>
        </div>
        <div class="ai-topflip-btns">
          <el-button type="primary" @click="openPhotoDialog">📷 拍照 / 传单据图</el-button>
          <el-button @click="workbookVisible = true">📊 传 Excel 拿货表</el-button>
          <el-button link @click="quickReceive">纯手工录单 →</el-button>
        </div>
      </div>
      <div class="ai-text-bar">
        <el-input
          v-model="wechatText"
          type="textarea"
          :rows="2"
          placeholder="或直接粘贴微信拿货清单，例如：红太阳饮料 2026-12-20&#10;东鹏特饮500ml 5箱 48元"
        />
        <div class="ai-text-actions">
          <el-button type="success" :loading="textParsing" @click="parseWechatList">
            ✨ 智能拆单核对
          </el-button>
          <el-button
            size="small"
            link
            @click="wechatText = '供应商：日常饮料批发\n2026-12-22\n康师傅绿茶1L 5箱 38元\n东鹏特饮500ml 3箱 48元'"
          >
            填入示例
          </el-button>
        </div>
      </div>
    </div>

    <!-- 入库单历史 -->
    <div class="ledger-card">
      <h3>
        📥 采购入库单 <span class="hint">删除已入库单据时，会先核对库存和金额，再撤销入库</span>
        <span style="margin-left: auto; display: flex; gap: 8px">
          <el-button size="small" @click="openPhotoDialog">📷 拍照识别</el-button>
          <el-button size="small" @click="workbookVisible = true">按表格导入</el-button>
          <el-button type="primary" size="small" @click="quickReceive">⚡ 直接录入库</el-button>
        </span>
      </h3>
      <div class="receipt-list-tools">
        <span class="mini">
          共 {{ visibleReceipts.length }} 张
          <template v-if="activeReceiptTotals.count > 0">
            · 已确认 {{ activeReceiptTotals.count }} 张合计：货款 <b class="num">¥{{ activeReceiptTotals.base.toFixed(2) }}</b>
            + 税费(3%) <b class="num tax-num">¥{{ activeReceiptTotals.tax.toFixed(2) }}</b>
            = 含税总额 <b class="num" style="color: var(--green)">¥{{ activeReceiptTotals.gross.toFixed(2) }}</b>
          </template>
        </span>
        <div class="receipt-list-right">
          <el-button
            size="small"
            :loading="batchExporting"
            :disabled="!visibleReceipts.length"
            @click="exportBatchReceipts"
          >
            📥 {{ selectedReceiptIds.length ? `批量导出（已选 ${selectedReceiptIds.length} 张）` : '批量导出' }}
          </el-button>
          <el-checkbox v-model="showRemovedReceipts" size="small">显示已删除/撤销（{{ removedReceiptCount }}）</el-checkbox>
        </div>
      </div>
      <el-table
        :data="visibleReceipts"
        size="small"
        row-key="id"
        data-testid="purchase-receipts"
        @selection-change="onReceiptSelectionChange"
      >
        <el-table-column type="selection" width="42" />
        <el-table-column label="单号" width="150">
          <template #default="{ row }">
            <a class="num name-link" @click="openDocDrawer(row.id)">{{ row.docNo }} ▸</a>
          </template>
        </el-table-column>
        <el-table-column label="日期" width="100">
          <template #default="{ row }"><span class="num">{{ row.bizDate }}</span></template>
        </el-table-column>
        <el-table-column label="供应商" min-width="92">
          <template #default="{ row }">{{ row.supplierName || '—' }}</template>
        </el-table-column>
        <el-table-column label="品项" width="56" align="right">
          <template #default="{ row }"><span class="num">{{ row.itemCount }}</span></template>
        </el-table-column>
        <el-table-column label="数量" width="74" align="right">
          <template #default="{ row }"><span class="num">{{ Number(row.totalQty) }}</span></template>
        </el-table-column>
        <el-table-column label="货款金额" width="100" align="right">
          <template #default="{ row }"><span class="num">¥{{ Number(row.totalAmount).toFixed(2) }}</span></template>
        </el-table-column>
        <el-table-column label="税费(3%)" width="94" align="right">
          <template #default="{ row }"><span class="num tax-num">¥{{ receiptTaxAmount(row).toFixed(2) }}</span></template>
        </el-table-column>
        <el-table-column label="含税总额" width="108" align="right">
          <template #default="{ row }"><b class="num" style="color: var(--green)">¥{{ receiptGrossAmount(row).toFixed(2) }}</b></template>
        </el-table-column>
        <el-table-column label="状态" width="140">
          <template #default="{ row }">
            <span class="chip" :class="docStatusChip(row.docStatus)">{{ row.docStatus }}</span>
            <span v-if="row.diffCount > 0" class="chip c-amber" style="margin-left: 4px">实收差异 {{ row.diffCount }} 行</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="290" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openReceiptDetail(row)">详情</el-button>
            <el-button
              link
              type="primary"
              size="small"
              :loading="exportingReceiptId === row.id"
              :disabled="exportingReceiptId !== null && exportingReceiptId !== row.id"
              @click="exportSingleReceipt(row)"
            >导出表格</el-button>
            <el-button v-if="row.docStatus === '草稿'" link type="success" size="small" @click="resumeReceive(row)">继续录入</el-button>
            <el-button v-if="['草稿', '待确认'].includes(row.docStatus)" link type="success" size="small" @click="confirmFromList(row)">确认入库</el-button>
            <el-button
              v-if="removedReceiptStatuses.includes(row.docStatus)"
              link
              type="success"
              size="small"
              :loading="restoringReceiptId === row.id"
              :disabled="restoringReceiptId !== null && restoringReceiptId !== row.id"
              @click="restoreRemovedReceipt(row)"
            >恢复入库</el-button>
            <el-button v-if="removableReceiptStatuses.includes(row.docStatus)" link type="danger" size="small"
              :loading="deletingReceiptId === row.id" :disabled="deletingReceiptId !== null && deletingReceiptId !== row.id"
              @click="removeReceipt(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <p class="ledger-foot-note">— 采购价历史自动从入库单聚合成「价格本」,录单时同品比价、涨幅超 20% 亮黄灯 —</p>

    <!-- 采购入库录入 -->
    <el-dialog v-model="receiveVisible" width="min(1080px, 96vw)" :close-on-click-modal="false">
      <template #header>
        <b>📥 采购入库录入</b>
        <span class="mini" style="margin-left: 10px">
          {{ receiveDocNo ? `单号 ${receiveDocNo}` : '确认时自动生成单号' }}
        </span>
      </template>
      <el-alert v-if="receiveForm.rows.some((row) => row.boxSpec != null)" type="info" :closable="false" show-icon style="margin-bottom: 12px">
        已带入整件明细。库存按采购数量（基本单位）入账，保留原表总金额，避免箱价折算尾差；修改数量或单价后会重新计算。确认后才会入库。
      </el-alert>
      <div style="display: flex; gap: 14px; margin-bottom: 12px">
        <div style="flex: 1">
          <div class="mini" style="margin-bottom: 4px">供应商</div>
          <el-select v-model="receiveForm.supplierId" :disabled="!!receiveForm.purchaseOrderId" placeholder="选供应商" style="width: 100%">
            <el-option v-for="s in suppliers" :key="s.id" :value="s.id!" :label="s.supplierName" />
          </el-select>
        </div>
        <div>
          <div class="mini" style="margin-bottom: 4px">入库日期</div>
          <el-date-picker v-model="receiveForm.bizDate" type="date" value-format="YYYY-MM-DD" :clearable="false" />
        </div>
      </div>
      <table class="entry-table">
        <thead>
          <tr>
            <th style="width: 38%">商品</th>
            <th v-if="receiveForm.purchaseOrderId">应收</th><th>实收数量</th><th v-if="receiveForm.purchaseOrderId">差异</th><th>进货单价 ¥/基本单位</th><th>金额 ¥</th>
            <th style="width: 22%">比价提示</th><th />
          </tr>
        </thead>
        <tbody>
          <tr v-for="(row, idx) in receiveForm.rows" :key="idx">
            <td>
              <span v-if="row.poItemId">{{ row.skuCode }} · {{ row.productName }}</span>
              <ProductSelect v-else v-model="row.productId" @update:model-value="onReceiveProductChanged(row)" />
              <div v-if="row.sourceName" class="mini">票面：{{ row.sourceName }}</div>
              <div v-if="row.boxSpec != null" class="mini" style="margin-top: 4px">
                整件：{{ row.boxSpec }}/件 × {{ row.boxCount }} 件 · ¥{{ row.boxPrice }}/件 = ¥{{ Number(row.amount || 0).toFixed(2) }}
              </div>
            </td>
            <td v-if="receiveForm.purchaseOrderId"><span class="num">{{ row.expectQty ?? '—' }}</span></td>
            <td><el-input-number :model-value="row.qty" :min="0.001" :controls="false" placeholder="数量" style="width: 84px" @update:model-value="(value: number | undefined) => updateReceiptNumber(row, 'qty', value)" /></td>
            <td v-if="receiveForm.purchaseOrderId">
              <span v-if="diffOf(row) === null" class="mini">—</span>
              <span v-else-if="diffOf(row) === 0" class="chip c-green">✓ 一致</span>
              <span v-else class="chip c-amber">{{ diffOf(row)! > 0 ? '+' : '' }}{{ diffOf(row) }} 按实收</span>
            </td>
            <td><el-input-number :model-value="row.unitPrice" :min="0.0001" :precision="4" :controls="false" placeholder="单价" style="width: 88px" @update:model-value="(value: number | undefined) => updateReceiptNumber(row, 'unitPrice', value)" /></td>
            <td><el-input-number :model-value="row.amount" :min="0.01" :precision="2" :controls="false" placeholder="金额" style="width: 96px" @update:model-value="(value: number | undefined) => updateReceiptNumber(row, 'amount', value)" /></td>
            <td>
              <span v-if="row.hint" class="mini" :class="{ 'price-warn': row.hint.warn }">
                {{ row.hint.warn ? '⚠️ ' : '' }}{{ hintText(row.hint) }}
              </span>
            </td>
            <td><el-button v-if="!row.poItemId" link type="danger" @click="receiveForm.rows.splice(idx, 1)">✕</el-button></td>
          </tr>
        </tbody>
      </table>
      <el-button v-if="!receiveForm.purchaseOrderId" link type="primary" @click="addReceiveRow">＋ 添加一行</el-button>
      <div style="margin-top: 10px; display: flex; align-items: center; gap: 16px; flex-wrap: wrap">
        <el-input v-model="receiveForm.remark" placeholder="备注(如:少2瓶已电话供应商)" style="flex: 1; min-width: 240px" />
        <div class="tax-summary">
          <span class="mini">货款 <b class="num">¥{{ receiveTotal.toFixed(2) }}</b></span>
          <span class="mini">+ 税费(3%) <b class="num tax-num">¥{{ receiveTax.toFixed(2) }}</b></span>
          <b class="num" style="color: var(--green)">= 含税总额 ¥{{ receiveGrossTotal.toFixed(2) }}</b>
        </div>
      </div>
      <p class="mini" style="margin-top: 8px">
        💡 实收数量、进货单价、金额任填两项自动反推第三项；确认入库后：仓库账自动增加、进价变动自动写入采购价格本。
      </p>
      <template #footer>
        <el-button :disabled="receiveSaving" @click="receiveVisible = false">关闭</el-button>
        <el-button :loading="receiveSaving" @click="saveDraftOnly">仅存草稿</el-button>
        <el-button type="primary" :loading="receiveSaving" @click="saveAndConfirm">✓ 确认入库</el-button>
      </template>
    </el-dialog>

    <!-- 入库单详情 -->
    <el-dialog v-model="receiptDetailVisible" :title="`📄 ${receiptDetail?.head.docNo || ''} · ${receiptDetail?.head.docStatus || ''}`" width="680px">
      <p class="mini" style="margin-top: 0">
        日期:{{ receiptDetail?.head.bizDate }} · 供应商:{{ supplierMap[receiptDetail?.head.supplierId || 0] || '—' }}
        · 货款 <b class="num">¥{{ Number(receiptDetail?.head.totalAmount || 0).toFixed(2) }}</b>
        · 税费(3%) <b class="num tax-num">¥{{ calcPurchaseTax(receiptDetail?.head.totalAmount).toFixed(2) }}</b>
        · 含税总额 <b class="num" style="color: var(--green)">¥{{ calcPurchaseGross(receiptDetail?.head.totalAmount).toFixed(2) }}</b>
      </p>
      <el-table :data="receiptDetail?.items || []" size="small">
        <el-table-column label="商品" min-width="180">
          <template #default="{ row }">{{ row.skuCode }} · {{ row.productName }}</template>
        </el-table-column>
        <el-table-column label="数量" width="90" align="right">
          <template #default="{ row }">
            <span class="num">{{ Number(row.qty) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="单价" width="90" align="right">
          <template #default="{ row }"><span class="num">¥{{ Number(row.unitPrice).toFixed(2) }}</span></template>
        </el-table-column>
        <el-table-column label="金额" width="100" align="right">
          <template #default="{ row }"><span class="num">¥{{ Number(row.amount).toFixed(2) }}</span></template>
        </el-table-column>
      </el-table>
      <p class="mini" style="margin-top: 10px">
        重复导入或整单录错可点<b>删除</b>，核对影响后撤销入库，保留历史记录；仅单价录错可用<b>成本调整</b>。
      </p>
      <template #footer>
        <el-button @click="receiptDetailVisible = false">关闭</el-button>
        <el-button
          v-if="receiptDetail"
          plain
          :loading="exportingReceiptId === receiptDetail.head.id"
          @click="exportSingleReceipt(receiptDetail.head)"
        >📥 导出表格</el-button>
        <template v-if="receiptDetail?.head.docStatus === '已确认'">
          <el-button type="warning" plain @click="openCostAdjust">🧮 成本调整(单价错)</el-button>
        </template>
        <el-button
          v-if="receiptDetail && removedReceiptStatuses.includes(receiptDetail.head.docStatus)"
          type="success"
          plain
          :loading="restoringReceiptId === receiptDetail.head.id"
          @click="restoreRemovedReceipt({ ...receiptDetail.head, totalQty: receiptDetail.head.totalQty || 0, totalAmount: receiptDetail.head.totalAmount || 0 })"
        >↩ 恢复入库并调整库存</el-button>
        <el-button v-if="receiptDetail && removableReceiptStatuses.includes(receiptDetail.head.docStatus)" type="danger" plain
          :loading="deletingReceiptId === receiptDetail.head.id"
          @click="removeReceipt({ ...receiptDetail.head, totalAmount: receiptDetail.head.totalAmount || 0 })">删除</el-button>
      </template>
    </el-dialog>

    <!-- 红冲影响清单确认对话框 / 成本调整对话框(M1-7,components/doc) -->
    <RedFlushDialog v-model="redFlushVisible" :doc-id="reverseDocId" delete-receipt @done="afterReverse" />
    <CostAdjustDialog
      v-model="costAdjustVisible" :doc-id="reverseDocId"
      :product-names="reverseProductNames" @done="afterReverse"
    />

    <PurchaseWorkbookImportDialog v-model="workbookVisible" :suppliers="suppliers" @completed="refreshReceipts" />
    <PurchasePhotoImportDialog v-model="photoImportVisible" :suppliers="suppliers" :initial-preview="photoInitialPreview" @import="applyPhotoImport" />

    <!-- 通用单据详情抽屉(P2-3:入库单号点开即达) -->
    <DocDetailDrawer v-model="docDrawerVisible" :doc-id="docDrawerId" />
  </div>
</template>

<style scoped>
.receipt-list-tools {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  margin: 4px 0 8px;
}

.receipt-list-right {
  display: flex;
  align-items: center;
  gap: 12px;
}

.flow-strip {
  display: flex;
  align-items: stretch;
  gap: 8px;
  margin-bottom: 16px;
}

.flow-step {
  flex: 1;
  padding: 9px 13px;
  border-radius: 9px;
  font-size: 12.5px;
  font-weight: 700;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.flow-step .mini {
  font-weight: 400;
}

.flow-step.on {
  background: var(--green);
  color: #fff;
}

.flow-step.on .mini {
  color: #d5e6db;
}

.flow-step.off {
  background: #ece6d8;
  color: var(--ink2);
}

.flow-arrow {
  align-self: center;
  color: var(--ink2);
  font-weight: 700;
}

.entry-table {
  width: 100%;
  border-collapse: collapse;
}

.entry-table th {
  text-align: left;
  font-size: 11.5px;
  color: var(--ink2);
  font-weight: 400;
  padding: 4px 6px;
  border-bottom: 1px solid var(--line);
}

.entry-table td {
  padding: 6px;
  border-bottom: 1px dashed var(--line);
  font-size: 13px;
}

.price-warn {
  color: var(--amber);
  font-weight: 700;
}

.tax-num {
  color: var(--amber);
}

.tax-summary {
  display: flex;
  align-items: baseline;
  gap: 10px;
  flex-wrap: wrap;
}

.ai-topflip-card {
  border: 1.5px solid #9ec7b0;
  background: linear-gradient(180deg, #f4fbf7 0%, #fffdf8 100%);
  margin-bottom: 14px;
}
.ai-topflip-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
  flex-wrap: wrap;
}
.ai-topflip-btns {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  align-items: center;
}
.ai-text-bar {
  display: flex;
  gap: 10px;
  margin-top: 10px;
  align-items: flex-start;
}
.ai-text-actions {
  display: flex;
  flex-direction: column;
  gap: 4px;
  flex-shrink: 0;
}
@media (max-width: 768px) {
  .flow-strip {
    flex-direction: column;
    gap: 6px;
  }
  .flow-arrow {
    display: none;
  }
  .ai-text-bar {
    flex-direction: column;
  }
  .ai-text-actions {
    flex-direction: row;
    width: 100%;
  }
  .receipt-list-tools,
  .receipt-list-right {
    flex-wrap: wrap;
    max-width: 100%;
  }
}


@media (max-width: 768px) {
  .ledger-page {
    max-width: 100%;
    overflow-x: hidden;
  }
  .ledger-title {
    flex-wrap: wrap;
    row-gap: 6px;
  }
  .ledger-title > span {
    flex-wrap: wrap;
    max-width: 100%;
  }
  .ledger-card,
  .ledger-note,
  .el-card {
    max-width: 100%;
    min-width: 0;
    overflow-x: auto;
  }
}
</style>