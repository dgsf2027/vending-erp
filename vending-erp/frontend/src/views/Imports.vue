<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import type { UploadRequestOptions } from 'element-plus'
import {
  importsApi,
  initialApi,
  type CommitResp,
  type ImportBatch,
  type ImportError,
  type ImportFileType,
  type InitialStatusResp,
  type PreviewResp,
  type FixSuggestResp,
  type PriceChange,
  type Step1PreviewResp,
  type Step2PreviewResp,
  type Step3PreviewResp,
  type ValidateResp,
} from '@/api/imports'
import AliasPendingDrawer from '@/components/basedata/AliasPendingDrawer.vue'
import ClearSalesDataDialog from '@/components/imports/ClearSalesDataDialog.vue'
import ImportFileDrawer from '@/components/imports/ImportFileDrawer.vue'
import SalesImportReview from '@/components/imports/SalesImportReview.vue'
import ProductPanel from '@/components/basedata/ProductPanel.vue'
import SmartProductImportDialog from '@/components/basedata/SmartProductImportDialog.vue'
import LlmTransparencyBadge from '@/components/ai/LlmTransparencyBadge.vue'
import { isMobile } from '@/utils/viewport'

/**
 * 导入首页仅展示入口；独立通道页面复用预览、归档与差异处理。
 * 通道隔离由 ImportChannelPage 的 key 保证，历史由服务端按 fileType 分页。
 */

interface Channel {
  key: string
  name: string
  path: string
  type: ImportFileType
  icon: string
  title: string
  desc: string
  purpose: string
  outcome: string
  columns: string[]
  tags: string[]
  relatedPath: string
  relatedLabel: string
}

const props = defineProps<{ channel?: string }>()
const route = useRoute()
const router = useRouter()
const productTab = ref<'analysis' | 'import'>(route.query.tab === 'import' ? 'import' : 'analysis')
const productPanel = ref<InstanceType<typeof ProductPanel>>()
watch(() => route.query.tab, (tab) => {
  if (tab === 'import' || tab === 'analysis') productTab.value = tab
})
function onProductImportSaved() {
  loadBatches()
  productPanel.value?.reload()
}
const channels: Channel[] = [
  {
    key: 'sales', name: '销售导入', path: '/import/sales',
    type: '出货明细',
    icon: '💰',
    title: '通道① · 销售导入',
    desc: '直接上传元气森林销售表，自动识别柜子、商品、数量和实收金额。',
    purpose: '上传现有销售表，无需改表头；也兼容原出货明细。',
    outcome: '已有商品沿用原码；首次出现的商品自动建档并分配 YQ 编码，身份冲突才需人工核对。',
    columns: ['点位名称', '柜子编码', '订单时间', '订单编号', '商品名称', '支付时间', '支付金额', '优惠券抵扣金额', '销售数量', '支付渠道（微信/支付宝）'],
    tags: ['新品自动编号', '重复自动跳过', '销售记录'],
    relatedPath: '/dashboard?tab=reports', relatedLabel: '查看经营报表',
  },
  {
    key: 'products', name: '商品导入 · 单品分析', path: '/import/products',
    type: '商品列表',
    icon: '🧃',
    title: '通道② · 商品导入 · 单品分析',
    desc: '查看商品售价、拿货价与单件利润分析，管理商品档案与关联归并，同时支持表格批量导入和手工录入。',
    purpose: '可下载模板、上传商品列表，也可直接手工添加商品。',
    outcome: '核对匹配结果、单位和箱规，确认后保存商品档案与编号。',
    columns: [], tags: ['单品利润分析', '商品档案', '商品导入', '关联归并'],
    relatedPath: '/dashboard?tab=reports', relatedLabel: '查看经营报表',
  },
]
const activeChannel = computed(() => channels.find(ch => ch.key === props.channel))
const showHistory = ref(false)
const historyAnchor = ref<HTMLElement>()
async function openAllHistory() {
  showHistory.value = !showHistory.value
  if (showHistory.value) {
    await nextTick()
    historyAnchor.value?.scrollIntoView({ behavior: 'smooth', block: 'start' })
  }
}

// ---------- 上传 → 预览 → 确认 ----------

const preview = ref<PreviewResp | null>(null)
const previewVisible = ref(false)
const uploading = ref<string | null>(null)
const confirming = ref(false)
const lastResult = ref<CommitResp | null>(null)
const productWorkspace = ref<InstanceType<typeof SmartProductImportDialog>>()
const uploadError = ref('')

function makeUploader(type: ImportFileType) {
  return async (options: UploadRequestOptions) => {
    if (uploading.value || confirming.value) return
    if (preview.value) {
      try { await ElMessageBox.confirm('选择新文件会替换当前尚未导入的预览。', '重新选择文件', { confirmButtonText: '替换预览', cancelButtonText: '保留当前' }) }
      catch { return }
    }
    uploading.value = type
    uploadError.value = ''
    try {
      preview.value = await importsApi.upload(type, options.file as File)
      fixResult.value = null // 每次新上传清掉上次的自愈建议
      fixMap.value = {}
      previewVisible.value = true
      if (preview.value && !preview.value.columnsOk) {
        runFixSuggest(false).catch(() => {})
      }
    } catch (error) {
      uploadError.value = (error as Error).message || '读取表格失败，请检查文件后重试'
    } finally {
      uploading.value = null
    }
  }
}

const previewColumns = computed(() => preview.value?.sourceHeaders?.length ? preview.value.sourceHeaders : preview.value?.headers ?? [])
const previewDataRows = computed(() => preview.value?.sourcePreviewRows !== undefined && preview.value?.sales ? preview.value.sourcePreviewRows : (preview.value?.sourcePreviewRows?.length ? preview.value.sourcePreviewRows : preview.value?.previewRows ?? []))
const salesHasNoNewRows = computed(() => !!preview.value?.sales && preview.value.sales.newRowCount !== undefined && preview.value.sales.newRowCount <= 0)
const canConfirm = computed(() => !!preview.value?.columnsOk && !preview.value.sales?.invalidRows && !preview.value.sales?.missingMachines.length && !salesHasNoNewRows.value)

// ---------- 导入自愈(接入点#9 IMPORT_FIX)----------
const fixSuggesting = ref(false)
const fixApplying = ref(false)
const fixResult = ref<FixSuggestResp | null>(null)
// 用户在下拉里确认后的映射:期望列 → 文件实际表头
const fixMap = ref<Record<string, string>>({})

async function runFixSuggest(force = false) {
  if (!preview.value) return
  fixSuggesting.value = true
  try {
    const r = await importsApi.fixSuggest(preview.value.token, force)
    fixResult.value = r
    // 预填下拉:用 AI/规则的建议值
    const m: Record<string, string> = {}
    r.mappings.forEach((mp) => {
      if (mp.suggested) m[mp.expected] = mp.suggested
    })
    fixMap.value = m
  } finally {
    fixSuggesting.value = false
  }
}

async function applyFix() {
  if (!preview.value) return
  // 校验:必填列都得选了才让应用
  const missingReq = (fixResult.value?.mappings ?? []).filter(
    (mp) => mp.required && !fixMap.value[mp.expected],
  )
  if (missingReq.length) {
    ElMessage.warning(`还有必填列没对上:${missingReq.map((m) => m.expected).join('、')}`)
    return
  }
  fixApplying.value = true
  try {
    const resp = await importsApi.fixApply(preview.value.token, fixMap.value)
    preview.value = resp
    if (resp.columnsOk && !resp.sales?.invalidRows && !resp.sales?.missingMachines.length) {
      ElMessage.success(resp.sales ? '核对完成，可以确认导入' : '列映射已应用,现在可以确认导入了')
      fixResult.value = null
    } else {
      ElMessage.warning(resp.columnsOk ? '仍有待解决的问题，请查看预览提示' : '还有必填列没对上,请继续调整')
    }
  } finally {
    fixApplying.value = false
  }
}

async function confirmImport() {
  if (!preview.value || !canConfirm.value || confirming.value) return
  confirming.value = true
  try {
    const resp = await importsApi.confirm(preview.value.token)
    lastResult.value = resp
    previewVisible.value = false
    preview.value = null
    ElMessage.success(`批次 ${resp.batchNo} 导入完成:成功 ${resp.rowOk} · 重复跳过 ${resp.rowDup} · 失败 ${resp.rowFail}`)
    await loadBatches()
    if (resp.priceChangeCount > 0) openPriceDialog(resp.batchId)
  } finally {
    confirming.value = false
  }
}

// ---------- 批次历史 ----------

const batches = ref<ImportBatch[]>([])
const batchTotal = ref(0)
const batchPage = ref(1)
const batchLoading = ref(false)
const deletingBatchId = ref<number | null>(null)
const batchActionBusy = ref<number | null>(null)
const fileVisible = ref(false)
const fileBatch = ref<ImportBatch | null>(null)

function openFile(row: ImportBatch) {
  fileBatch.value = row
  fileVisible.value = true
}

type BatchAction = 'errors' | 'fix' | 'prices' | 'reprocess' | 'rollback' | 'delete'

function canRollback(row: ImportBatch) {
  return row.batchStatus === '已导入' && row.fileType !== '商品列表'
}

async function handleBatchAction(action: BatchAction, row: ImportBatch) {
  if (batchActionBusy.value !== null || row.batchStatus === '处理中') return
  batchActionBusy.value = row.id
  try {
    switch (action) {
      case 'errors': await openErrors(row); break
      case 'fix': await openFixRows(row); break
      case 'prices': await openPriceDialog(row.id); break
      case 'reprocess': await doReprocess(row); break
      case 'rollback': await doRollback(row); break
      case 'delete': await doDeleteBatch(row); break
    }
  } catch (error) {
    // 取消确认无需报错；接口错误已由统一拦截器提示。
    if (error !== 'cancel' && error !== 'close') console.error('批次操作失败', error)
  } finally {
    batchActionBusy.value = null
  }
}

async function loadBatches() {
  batchLoading.value = true
  try {
    let page = await importsApi.batches(batchPage.value, 10, activeChannel.value?.type)
    const lastPage = Math.max(1, Math.ceil(page.total / 10))
    if (batchPage.value > lastPage) {
      batchPage.value = lastPage
      page = await importsApi.batches(lastPage, 10, activeChannel.value?.type)
    }
    batches.value = page.records
    batchTotal.value = page.total
  } finally {
    batchLoading.value = false
  }
}

const clearSalesVisible = ref(false)
function onSalesCleared() {
  lastResult.value = null
  preview.value = null
  previewVisible.value = false
  loadBatches()
}

async function doDeleteBatch(row: ImportBatch) {
  if (deletingBatchId.value !== null || row.batchStatus === '处理中') return
  deletingBatchId.value = row.id
  const willCascade =
    row.batchStatus === '已导入' &&
    ['出货明细', '期初-历史销售', '系统补货记录', '期初-历史采购'].includes(row.fileType)
  try {
    await ElMessageBox.confirm(
      willCascade
        ? `删除批次「${row.batchNo}」？系统将自动同步删除该批导入的全部关联业务数据（销售记录 / 补货单 / 库存流水等），经营驾驶舱与报表数据也将相应减少。`
        : `删除批次「${row.batchNo}」的历史记录？（商品档案与别名或已回滚批次不会受影响）`,
      willCascade ? '确认删除批次及关联数据' : '确认删除历史记录',
      { type: 'warning', confirmButtonText: willCascade ? '删除并清理数据' : '删除历史', cancelButtonText: '取消' },
    )
    const resp = await importsApi.deleteBatch(row.id)
    if (lastResult.value?.batchId === row.id) lastResult.value = null
    if (willCascade && resp) {
      const parts: string[] = []
      if (resp.saleRemoved) parts.push(`销售记录 -${resp.saleRemoved} 条`)
      if (resp.docsVoided) parts.push(`单据作废 ${resp.docsVoided} 张`)
      if (resp.ledgerRemoved) parts.push(`库存流水 -${resp.ledgerRemoved} 条`)
      if (resp.snapshotRemoved) parts.push(`快照 -${resp.snapshotRemoved} 条`)
      ElMessage.success(
        parts.length
          ? `已删除批次并同步清除：${parts.join(' · ')}，经营驾驶舱与报表已更新`
          : '已删除批次并同步清除关联数据',
      )
    } else {
      ElMessage.success('批次历史记录已删除')
    }
    await loadBatches()
  } catch (error) {
    // 取消/关闭确认框无需提示;接口错误由统一请求拦截器展示。
    if (error !== 'cancel' && error !== 'close') console.error('删除批次失败', error)
  } finally {
    deletingBatchId.value = null
  }
}

async function doRollback(row: ImportBatch) {
  await ElMessageBox.confirm(
    `整批回滚「${row.batchNo}」?将撤销该批产生的销售记录/转移单/库存流水/机器快照。已被下游引用会拒绝。`,
    '确认回滚',
    { type: 'warning', confirmButtonText: '回滚', cancelButtonText: '再想想' },
  )
  const resp = await importsApi.rollback(row.id)
  if (resp.success) {
    ElMessage.success(
      `已回滚:销售记录 -${resp.saleRemoved} · 单据作废 ${resp.docsVoided} · 流水 -${resp.ledgerRemoved} · 快照 -${resp.snapshotRemoved}`,
    )
  } else {
    await ElMessageBox.alert(resp.blockers.join('\n'), '已被下游引用,拒绝回滚', { type: 'error' })
  }
  await loadBatches()
}

async function doReprocess(row: ImportBatch) {
  const resp = await importsApi.reprocess(row.id)
  if (resp.scanned === 0) ElMessage.info('该批没有待绑定行')
  else if (resp.rebound > 0)
    ElMessage.success(`回补完成:扫描 ${resp.scanned} 行,回补 ${resp.rebound} 行,仍待绑定 ${resp.stillPending} 行`)
  else ElMessage.warning(`扫描 ${resp.scanned} 行,还没有可回补的绑定——先去「待绑定队列」绑定`)
}

// ---------- 行级错误 ----------

const errorsVisible = ref(false)
const errorRows = ref<ImportError[]>([])
const errorBatch = ref<ImportBatch | null>(null)

async function openErrors(row: ImportBatch) {
  errorBatch.value = row
  errorRows.value = (await importsApi.errors(row.id, 1, 200)).records
  errorsVisible.value = true
}

// ---------- 修改失败行 → 重导 ----------
const fixRowsVisible = ref(false)
const fixRowsBatch = ref<ImportBatch | null>(null)
const fixColumns = ref<[string, string][]>([]) // [列名, "1"必填/"0"选填]
const fixRowsData = ref<Record<string, string>[]>([]) // 可编辑单元格
const fixErrors = ref<string[]>([]) // 每行原始错误原因
const fixLoading = ref(false)
const fixSubmitting = ref(false)

async function openFixRows(row: ImportBatch) {
  fixRowsBatch.value = row
  fixLoading.value = true
  try {
    const resp = await importsApi.failedRows(row.id)
    fixColumns.value = resp.columnSpec
    fixRowsData.value = resp.rows.map((r) => ({ ...r.cells }))
    fixErrors.value = resp.rows.map((r) => r.errorMsg)
    fixRowsVisible.value = true
  } finally {
    fixLoading.value = false
  }
}

async function submitFixRows() {
  if (!fixRowsBatch.value || !fixRowsData.value.length) return
  fixSubmitting.value = true
  try {
    const resp = await importsApi.refix(fixRowsBatch.value.id, fixRowsData.value)
    if (resp.rowFail > 0) {
      ElMessage.warning(
        `修正重导:成功 ${resp.rowOk} · 仍失败 ${resp.rowFail}——失败的可在新批次「${resp.batchNo}」继续「修改重导」`,
      )
    } else {
      ElMessage.success(`修正重导全部成功:${resp.rowOk} 行已入账(新批次 ${resp.batchNo})`)
    }
    fixRowsVisible.value = false
    await loadBatches()
  } finally {
    fixSubmitting.value = false
  }
}

// ---------- 改价待确认 ----------

const priceVisible = ref(false)
const priceRows = ref<PriceChange[]>([])
const priceBatchId = ref<number | null>(null)
const priceChecked = ref<PriceChange[]>([])

async function openPriceDialog(batchId: number) {
  priceBatchId.value = batchId
  priceRows.value = await importsApi.priceChanges(batchId)
  priceChecked.value = []
  priceVisible.value = true
}

async function confirmPrices() {
  if (!priceBatchId.value || priceChecked.value.length === 0) {
    ElMessage.warning('先勾选要更新档案的改价项')
    return
  }
  const n = await importsApi.confirmPriceChanges(
    priceBatchId.value,
    priceChecked.value.map((r) => ({ productId: r.productId, newPrice: r.newPrice })),
  )
  ElMessage.success(`已更新 ${n} 个商品参考价并写入 price_log`)
  priceVisible.value = false
}

// ---------- 待绑定队列 ----------

const pendingVisible = ref(false)

// ---------- 期初导入向导(M1-6) ----------

const wizardVisible = ref(false)
const wizardStatus = ref<InitialStatusResp | null>(null)
const wizardStep = ref(0) // 0/1/2 = 三步,3 = 对平校验
const wizardUploading = ref(false)
const wizardConfirming = ref(false)
const step1Preview = ref<Step1PreviewResp | null>(null)
const step2Preview = ref<Step2PreviewResp | null>(null)
const step3Preview = ref<Step3PreviewResp | null>(null)
/** 一码多品冲突处理方案:code → split/first */
const resolutions = ref<Record<string, 'split' | 'first'>>({})
const expectedPurchase = ref<number>(27838.54)
const expectedSale = ref<number>(25113.5)
const validateResult = ref<ValidateResp | null>(null)

async function openWizard() {
  wizardVisible.value = true
  await refreshWizardStatus()
}

async function refreshWizardStatus() {
  wizardStatus.value = await initialApi.status()
  const s = wizardStatus.value
  wizardStep.value = !s.step1.done ? 0 : !s.step2.done ? 1 : !s.step3.done ? 2 : 3
}

function wizardUploader(step: 1 | 2 | 3) {
  return async (options: UploadRequestOptions) => {
    wizardUploading.value = true
    try {
      const resp = await initialApi.stepUpload(step, options.file as File)
      if (step === 1) {
        step1Preview.value = resp
        resolutions.value = {}
        for (const g of resp.conflicts) resolutions.value[g.code] = 'split'
      } else if (step === 2) {
        step2Preview.value = resp
      } else {
        step3Preview.value = resp
      }
    } finally {
      wizardUploading.value = false
    }
  }
}

async function confirmStep1() {
  if (!step1Preview.value) return
  wizardConfirming.value = true
  try {
    const r = await initialApi.step1Confirm(
      step1Preview.value.token,
      Object.entries(resolutions.value).map(([code, mode]) => ({ code, mode })),
    )
    ElMessage.success(
      `第①步完成:商品 +${r.productCreated}(拆分 ${r.splitProducts})· 机器 +${r.machineCreated} · 别名 ${r.aliasCreated}`,
    )
    step1Preview.value = null
    await refreshWizardStatus()
    await loadBatches()
  } finally {
    wizardConfirming.value = false
  }
}

async function confirmStep2() {
  if (!step2Preview.value) return
  wizardConfirming.value = true
  try {
    const r = await initialApi.step2Confirm(step2Preview.value.token)
    ElMessage.success(`第②步完成:期初单 ${r.docsCreated} 张 · 明细 ${r.itemCount} 行 · 金额 ¥${r.totalAmt}`)
    step2Preview.value = null
    await refreshWizardStatus()
    await loadBatches()
  } finally {
    wizardConfirming.value = false
  }
}

async function confirmStep3() {
  if (!step3Preview.value) return
  wizardConfirming.value = true
  try {
    const r = await initialApi.step3Confirm(step3Preview.value.token)
    ElMessage.success(`第③步完成:成功 ${r.rowOk} · 重复跳过 ${r.rowDup} · 失败 ${r.rowFail} · 待绑定 ${r.pendingBind}`)
    step3Preview.value = null
    await refreshWizardStatus()
    await loadBatches()
  } finally {
    wizardConfirming.value = false
  }
}

async function doValidate() {
  wizardConfirming.value = true
  try {
    validateResult.value = await initialApi.validate(expectedPurchase.value, expectedSale.value)
    if (validateResult.value.pass) {
      ElMessage.success('✅ 对平通过,期初完成!(op_log 已留痕)')
    } else {
      ElMessage.warning('对平未过,请核对差异')
    }
  } finally {
    wizardConfirming.value = false
  }
}

const fmtMoney = (v: number | null | undefined) =>
  v == null ? '—' : Number(v).toLocaleString(undefined, { minimumFractionDigits: 2, maximumFractionDigits: 2 })

onMounted(loadBatches)

onBeforeRouteLeave(async () => {
  if (uploading.value || confirming.value || fixApplying.value || fixSubmitting.value || wizardUploading.value
      || wizardConfirming.value || productWorkspace.value?.busy || batchActionBusy.value !== null) {
    ElMessage.warning('正在处理导入，请完成后再切换页面')
    return false
  }
  if (preview.value || productWorkspace.value?.hasPendingRows || fixRowsVisible.value
      || (wizardVisible.value && (step1Preview.value || step2Preview.value || step3Preview.value))) {
    try {
      await ElMessageBox.confirm('还有未提交的录入或预览，离开后需要重新填写或上传。已保存的数据会保留。', '离开导入页面？',
        { confirmButtonText: '离开页面', cancelButtonText: '继续填写', type: 'warning' })
    } catch { return false }
  }
  return true
})

const statusChip = (s: string) => (s === '已导入' ? 'success' : s === '已回滚' ? 'info' : 'warning')
const newProductsVisible = ref(false)
const newProducts = ref<import('@/api/imports').AutoCreatedProduct[]>([])
function batchNewProducts(batch: ImportBatch): import('@/api/imports').AutoCreatedProduct[] {
  try {
    const data = JSON.parse(batch.columnMapJson || '{}').autoCreatedProducts
    return Array.isArray(data) ? data.filter(p => p && typeof p.skuCode === 'string' && typeof p.productName === 'string') : []
  } catch { return [] }
}
function showNewProducts(products: import('@/api/imports').AutoCreatedProduct[]) {
  newProducts.value = products
  newProductsVisible.value = true
}
function newProductStatusText(p: import('@/api/imports').AutoCreatedProduct): string {
  const missing: string[] = []
  if (!p.hasBoxSpec) missing.push('箱规')
  if (!p.hasRefCost) missing.push('进货价')
  if (!missing.length) return '资料齐全'
  return `待补${missing.join('/')}`
}
function batchAllConfigured(batch: ImportBatch): boolean {
  const list = batchNewProducts(batch)
  return list.length > 0 && list.every((p) => p.configured)
}
</script>

<template>
  <div class="ledger-page">
    <el-dialog v-model="newProductsVisible" title="本批新增商品与编码" width="min(780px, 94vw)">
      <p>以下商品已在后台<b>自动建档（已新增）</b>，后续导入会直接沿用原编码。</p>
      <el-table :data="newProducts" max-height="440" size="small" border>
        <el-table-column prop="skuCode" label="商品编码" width="130" />
        <el-table-column prop="productName" label="商品名称" min-width="230" />
        <el-table-column label="后台状态" width="105" align="center">
          <template #default>
            <el-tag type="success" size="small" effect="light">✓ 已新增</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="档案资料" min-width="190">
          <template #default="{ row }">
            <div class="mini" style="line-height: 1.6">
              <el-tag :type="row.configured ? 'success' : 'warning'" size="small" effect="plain">
                {{ newProductStatusText(row) }}
              </el-tag>
              <span v-if="row.hasBoxSpec" style="margin-left: 6px">箱规 {{ Number(row.boxSpec) }}</span>
              <span v-if="row.hasRefCost" style="margin-left: 6px">成本 ¥{{ Number(row.refCost).toFixed(2) }}</span>
              <span v-if="row.hasRefPrice" style="margin-left: 6px">售价 ¥{{ Number(row.refPrice).toFixed(2) }}</span>
            </div>
          </template>
        </el-table-column>
      </el-table>
      <template #footer><el-button @click="newProductsVisible = false">关闭</el-button><el-button type="primary" @click="newProductsVisible = false; router.push('/import/products')">查看商品档案</el-button></template>
    </el-dialog>
    <div class="ledger-crumb">园区小卖 ERP / 日常台账 /
      <router-link v-if="activeChannel" to="/import">导入中心</router-link><span v-else>导入中心</span>
      <span v-if="activeChannel"> / {{ activeChannel.name }}</span>
    </div>
    <div class="page-heading">
      <div class="ledger-title">
        <h2>{{ activeChannel?.title || '导入中心' }}</h2>
        <span class="sub">{{ activeChannel?.desc || '选择需要处理的资料，进入对应页面完成导入' }}</span>
      </div>
      <div v-if="activeChannel" class="page-links">
        <el-button @click="router.push('/import')">返回导入中心</el-button>
        <el-button
          v-if="activeChannel.key === 'sales'"
          type="danger"
          plain
          @click="clearSalesVisible = true"
        >
          🗑️ 清空已导入销售数据
        </el-button>
        <el-button type="primary" plain @click="router.push(activeChannel.relatedPath)">{{ activeChannel.relatedLabel }}</el-button>
      </div>
      <div v-else class="page-links">
        <el-button type="danger" plain @click="clearSalesVisible = true">🗑️ 清空已导入销售数据</el-button>
        <el-button @click="openAllHistory">{{ showHistory ? '收起全部导入记录' : '查看全部导入记录' }}</el-button>
      </div>
    </div>

    <div v-if="!activeChannel" class="import-channels">
      <router-link v-for="(ch, index) in channels" :key="ch.key" :to="ch.path" class="channel-entry" :aria-label="'进入' + ch.name">
        <div class="channel-top"><span class="channel-icon">{{ ch.icon }}</span><span class="channel-number">通道 0{{ index + 1 }}</span></div>
        <h3>{{ ch.name }}</h3>
        <p>{{ ch.desc }}</p>
        <div class="channel-tags"><span v-for="tag in ch.tags" :key="tag">{{ tag }}</span></div>
        <div class="channel-open">进入{{ ch.name }} <span aria-hidden="true">→</span></div>
      </router-link>
    </div>

    <template v-if="activeChannel">
      <ol v-if="activeChannel.key !== 'products'" class="channel-flow" aria-label="导入步骤">
        <li><span>1</span><div><b>{{ activeChannel.key === 'products' ? '准备商品资料' : '选择对应表格' }}</b><p>{{ activeChannel.purpose }}</p></div></li>
        <li><span>2</span><div><b>预览核对</b><p>{{ activeChannel.key === 'products' ? '检查商品匹配、基本单位和每箱数量。' : '核对表头和明细，有问题先调整再继续。' }}</p></div></li>
        <li><span>3</span><div><b>{{ activeChannel.key === 'products' ? '确认入档' : '确认导入' }}</b><p>提交后查看本通道的处理结果和历史记录。</p></div></li>
      </ol>

      <div v-if="activeChannel.key === 'products'" id="product-import-workspace">
        <el-tabs v-model="productTab" class="product-center-tabs">
          <el-tab-pane label="🧃 商品档案 · 单品分析" name="analysis">
            <p class="ledger-note">
              按商品售价、拿货价和单件利润查看商品（点击商品名称进入单品分析详情）；相同商品可点<b>关联已有商品</b>自动保留原编码，或点<b>导入商品列表</b>切到批量导入。
            </p>
            <ProductPanel ref="productPanel" custom-import @open-import="productTab = 'import'" />
          </el-tab-pane>
          <el-tab-pane label="🏷️ 批量商品导入" name="import">
            <SmartProductImportDialog ref="productWorkspace" embedded @saved="onProductImportSaved" />
          </el-tab-pane>
        </el-tabs>
      </div>
      <el-card v-else shadow="never" class="channel-workbench mb-12px">
        <el-alert v-if="activeChannel.key === 'sales'" type="success" :closable="false" class="mb-12px"
          title="销售新品自动编号已开启"
          description="确认导入时，首次出现的商品自动分配 YQ 编码。重复销售沿用原码；箱规和进货成本可在商品档案补充。" />
        <div class="workbench-heading">
          <div><h3>{{ activeChannel.key === 'sales' ? '销售表录入区' : activeChannel.type + '录入区' }}</h3><p>{{ activeChannel.outcome }}</p></div>
          <el-button v-if="preview" type="primary" :disabled="!!uploading" @click="previewVisible = true">继续核对并导入</el-button>
        </div>
        <el-alert v-if="uploadError" type="error" :closable="false" :title="uploadError" class="mb-12px" />
        <el-upload class="channel-upload" :show-file-list="false" accept=".xls,.xlsx" :disabled="!!uploading || confirming"
          :http-request="makeUploader(activeChannel.type)" drag>
          <div class="upload-label">{{ uploading ? '正在解析表格…' : activeChannel.key === 'sales' ? '点击上传销售表，或拖拽到这里' : '点击选择' + activeChannel.type + '表格，或拖拽到这里' }}</div>
          <div class="upload-note">支持 .xls / .xlsx · 上传后先预览核对 · 原始文件自动归档</div>
        </el-upload>
        <el-alert v-if="activeChannel.key === 'sales' && !preview" type="info" :closable="false" class="mt-12px"
          title="直接使用你的销售表，下面10列无需改名，也不必另外填写商品编码。"
          description="柜子编码对应机器，销售数量按瓶/罐等基本单位；支付金额是该行商品实收，不是单价。上传后可查看整表合计和商品编码匹配结果。" />
        <div class="preview-caption">
          <b>{{ preview ? preview.fileName + ' · 共 ' + preview.rowTotal + ' 行' + (preview.sales && (preview.sales.duplicateRowCount ?? 0) > 0 ? `（已清重复 ${preview.sales.duplicateRowCount} 行 · 待导入 ${preview.sales.newRowCount} 行）` : '') : '待导入明细' }}</b>
          <span>{{ preview ? '以下显示待导入的前 20 行，点击“继续核对并导入”确认' : '上传前可先对照下方字段准备资料' }}</span>
        </div>
        <el-table :data="previewDataRows" border size="small" max-height="330">
          <el-table-column v-for="column in preview ? previewColumns : activeChannel.columns" :key="column" :prop="column" :label="column" min-width="125" show-overflow-tooltip />
          <template #empty><div class="channel-empty">{{ activeChannel.key === 'sales' ? '选择元气森林销售表后，自动识别以上字段并显示预览。' : '尚未选择' + activeChannel.type + '表格，上传后在这里显示明细。' }}</div></template>
        </el-table>
      </el-card>
    </template>

    <!-- 期初导入向导入口(M1-6) -->
    <el-card v-if="!activeChannel" shadow="never" class="mb-12px initial-entry">
      <div class="flex items-center gap-12px flex-wrap">
        <div class="text-24px">🧭</div>
        <div style="flex: 1; min-width: 240px">
          <b>期初导入向导(上线一次性)</b>
          <div class="text-12px text-gray-500">
            老 Excel 进销存套表三步搬家:①商品档案+别名(一码多品清洗)→ ②历史采购(建加权成本历史)→
            ③历史销售 → 与老账对平才算「期初完成」
          </div>
        </div>
        <el-button type="primary" @click="openWizard">进入向导</el-button>
      </div>
    </el-card>

    <!-- 上次导入摘要 -->
    <el-card v-if="lastResult" shadow="never" class="mb-12px">
      <div class="flex items-center gap-16px flex-wrap text-13px">
        <b>上次导入 · {{ lastResult.batchNo }}({{ lastResult.fileType }})</b>
        <span>总 {{ lastResult.rowTotal }} 行</span>
        <el-tag type="success" size="small">成功 {{ lastResult.rowOk }}</el-tag>
        <el-tag type="info" size="small">重复跳过 {{ lastResult.rowDup }}</el-tag>
        <el-button v-if="lastResult.autoCreatedProducts?.length" type="primary" plain size="small" @click="showNewProducts(lastResult.autoCreatedProducts)">
          新增商品 {{ lastResult.autoCreatedProducts.length }} · 查看编码
        </el-button>
        <el-tag v-if="lastResult.rowFail" type="danger" size="small">失败 {{ lastResult.rowFail }}</el-tag>
        <el-tag v-if="lastResult.pendingBind" type="warning" size="small">
          待绑定 {{ lastResult.pendingBind }}
        </el-tag>
        <el-button v-if="lastResult.priceChangeCount" size="small" type="warning" plain @click="openPriceDialog(lastResult.batchId)">
          💲 改价待确认 {{ lastResult.priceChangeCount }} 条
        </el-button>
        <el-button v-if="lastResult.pendingBind" size="small" type="warning" plain @click="pendingVisible = true">
          ⚠️ 去绑定
        </el-button>
      </div>
      <el-alert
        v-for="ns in lastResult.negativeStock"
        :key="ns.productId"
        type="warning"
        :closable="false"
        class="mt-8px"
        :title="`⚠️ 「${ns.productName}(${ns.skuCode})」仓库账已负 ${ns.balance}——后台先卖了没录采购?去补录采购入库 →`"
      />
    </el-card>

    <!-- 批次历史 + 待绑定入口 -->
    <div v-if="(activeChannel && (activeChannel.key !== 'products' || productTab === 'import')) || showHistory" ref="historyAnchor" class="channel-history">
    <el-card shadow="never">
      <div class="flex items-center justify-between mb-8px">
        <b>{{ activeChannel ? activeChannel.name + '记录' : '全部导入记录' }}</b>
        <div>
          <el-button size="small" @click="pendingVisible = true">⚠️ 待绑定队列</el-button>
          <el-button size="small" @click="loadBatches">刷新</el-button>
        </div>
      </div>
      <el-table :data="batches" v-loading="batchLoading" size="small">
        <el-table-column prop="batchNo" label="批次号" width="200">
          <template #default="{ row }">
            <span class="font-mono text-12px">{{ row.batchNo }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="fileType" label="类型" width="110" />
        <el-table-column prop="fileName" label="文件（点击查看）" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">
            <el-button
              link
              type="primary"
              class="import-file-link"
              :disabled="row.batchStatus === '处理中'"
              :aria-label="`查看表格：${row.fileName}`"
              @click="openFile(row)"
            >
              <span class="import-file-name">{{ row.fileName }}</span>
            </el-button>
          </template>
        </el-table-column>
        <el-table-column prop="periodRange" label="数据区间" width="130" />
        <el-table-column label="新增商品" width="145">
          <template #default="{ row }">
            <el-button
              v-if="batchNewProducts(row).length"
              link
              :aria-label="'查看新增商品：' + row.batchNo"
              @click="showNewProducts(batchNewProducts(row))"
              style="padding: 0"
            >
              <el-tag
                :type="batchAllConfigured(row) ? 'success' : 'success'"
                :effect="batchAllConfigured(row) ? 'light' : 'plain'"
                size="small"
                style="cursor: pointer"
              >
                ✓ 已新增 {{ batchNewProducts(row).length }} 个
              </el-tag>
            </el-button>
            <span v-else>—</span>
          </template>
        </el-table-column>
        <el-table-column label="行数(总/成/败/重)" width="150">
          <template #default="{ row }">
            <span class="text-12px">
              {{ row.rowTotal }} /
              <b class="text-green-700">{{ row.rowOk }}</b> /
              <b :class="row.rowFail ? 'text-red-600' : ''">{{ row.rowFail }}</b> /
              {{ row.rowDup }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="80">
          <template #default="{ row }">
            <el-tag :type="statusChip(row.batchStatus)" size="small">{{ row.batchStatus }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="createTime" label="导入时间" width="150" />
        <el-table-column label="操作" :width="isMobile ? 112 : 210" fixed="right">
          <template #default="{ row }">
            <div class="batch-actions">
              <el-button
                link
                type="primary"
                size="small"
                class="batch-view-button"
                :disabled="row.batchStatus === '处理中'"
                :aria-label="`查看表格，批次 ${row.batchNo}`"
                @click="openFile(row)"
              >查看表格</el-button>
              <el-dropdown
                trigger="click"
                placement="bottom-end"
                popper-class="batch-actions-menu"
                :disabled="row.batchStatus === '处理中' || batchActionBusy !== null"
                @command="handleBatchAction($event, row)"
              >
                <el-button
                  size="small"
                  class="batch-more-button"
                  :aria-label="`更多操作，批次 ${row.batchNo}`"
                  :loading="batchActionBusy === row.id"
                  :disabled="row.batchStatus === '处理中' || batchActionBusy !== null"
                >
                  {{ row.batchStatus === '处理中' ? '处理中' : '更多操作' }}
                  <svg v-if="batchActionBusy !== row.id" class="batch-action-chevron" viewBox="0 0 16 16" aria-hidden="true">
                    <path d="m4 6 4 4 4-4" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round" />
                  </svg>
                </el-button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item command="errors">错误明细</el-dropdown-item>
                    <el-dropdown-item v-if="row.rowFail > 0 && !row.columnMapJson?.includes('smart-product')" command="fix">修改失败行并重导</el-dropdown-item>
                    <el-dropdown-item command="prices">改价清单</el-dropdown-item>
                    <el-dropdown-item
                      v-if="row.fileType === '出货明细' && row.batchStatus === '已导入'"
                      command="reprocess"
                    >重处理待绑定</el-dropdown-item>
                    <el-dropdown-item v-if="canRollback(row)" command="rollback" divided class="batch-danger-action">
                      回滚导入数据
                    </el-dropdown-item>
                    <el-dropdown-item command="delete" :divided="!canRollback(row)" class="batch-danger-action">
                      {{ canRollback(row) ? '删除批次及导入数据' : '删除历史记录' }}
                    </el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </div>
          </template>
        </el-table-column>
      </el-table>
      <el-pagination
        v-model:current-page="batchPage"
        :total="batchTotal"
        :page-size="10"
        layout="prev, pager, next, total"
        class="mt-8px"
        @current-change="loadBatches"
      />
    </el-card>
    </div>

    <ImportFileDrawer v-model="fileVisible" :batch="fileBatch" />
    <ClearSalesDataDialog v-model="clearSalesVisible" @cleared="onSalesCleared" />

    <!-- 预览确认对话框(两步式第②步) -->
    <el-dialog v-model="previewVisible" class="import-preview-dialog" :title="`预览核对 · ${preview?.fileName ?? ''}`" width="min(1120px, 96vw)" top="4vh"
      :close-on-click-modal="!confirming" :close-on-press-escape="!confirming" :show-close="!confirming">
      <template v-if="preview">
        <div class="mb-8px text-13px">
          共 <b>{{ preview.rowTotal }}</b> 行
          <template v-if="preview.sales && (preview.sales.duplicateRowCount ?? 0) > 0">
            · 已清除重复 <b style="color: #d97706">{{ preview.sales.duplicateRowCount }}</b> 行 · 待导入 <b style="color: #24563e">{{ preview.sales.newRowCount }}</b> 行
          </template>
          (下方仅预览前 20 行)· 类型:{{ preview.fileType }}
        </div>
        <el-alert
          v-for="w in preview.warnings"
          :key="w"
          :type="preview.columnsOk ? 'info' : 'error'"
          :title="w"
          :closable="false"
          class="mb-6px"
        />
        <el-collapse v-if="preview.sales && preview.columnsOk" class="mb-8px"><el-collapse-item title="查看字段识别结果" name="columns">
          <el-tag v-for="c in preview.columnChecks" :key="c.expected" :type="c.found ? 'success' : 'info'" size="small" class="mr-4px mb-4px">{{ c.found ? '✓' : '—' }} {{ c.expected }}{{ c.required ? '' : '(选填)' }}</el-tag>
        </el-collapse-item></el-collapse>
        <div v-else class="mb-8px">
          <el-tag
            v-for="c in preview.columnChecks"
            :key="c.expected"
            :type="c.found ? 'success' : c.required ? 'danger' : 'info'"
            size="small"
            class="mr-4px mb-4px"
          >
            {{ c.found ? '✓' : '✗' }} {{ c.expected }}{{ c.required ? '' : '(选填)' }}
          </el-tag>
        </div>

        <!-- 导入自愈(接入点#9):缺必填列时,AI 把文件表头对到系统期望列 -->
        <div v-if="!preview.columnsOk" class="fix-panel mb-10px">
          <div class="flex items-center gap-8px flex-wrap mb-6px">
            <span class="text-13px" style="color: var(--amber, #c97e2c)">
              🩹 厂家像是改了模板?让 AI 把你表里的列对到系统需要的列,不用改 Excel。
            </span>
            <el-button size="small" type="warning" plain :loading="fixSuggesting" @click="runFixSuggest(false)">
              {{ fixResult ? '重新猜' : 'AI 猜列映射' }}
            </el-button>
          </div>
          <template v-if="fixResult && fixResult.mappings.length">
            <div class="text-12px text-gray-500 mb-8px flex items-center gap-6px flex-wrap">
              <span v-if="fixResult.memoryHit" class="chip c-green">🧠 0ms命中历史模板记忆</span>
              {{ fixResult.mode }} · 置信 {{ Math.round((fixResult.confidence ?? 0) * 100) }}%
              <LlmTransparencyBadge v-if="fixResult.llmCallId != null" :call-id="fixResult.llmCallId" size="mini" />
            </div>
            <div
              v-for="mp in fixResult.mappings"
              :key="mp.expected"
              class="flex items-center gap-8px mb-6px flex-wrap"
            >
              <span class="text-13px" style="width: 130px">
                {{ mp.expected }}<span v-if="mp.required" style="color: var(--red, #c0392b)">*</span>
              </span>
              <span class="text-gray-400">←</span>
              <el-select
                v-model="fixMap[mp.expected]"
                size="small"
                clearable
                filterable
                placeholder="选文件里的表头"
                style="width: 210px"
              >
                <el-option v-for="h in preview.headers" :key="h" :label="h" :value="h" />
              </el-select>
              <span class="text-12px text-gray-400">{{ mp.reason }}</span>
            </div>
            <el-button size="small" type="primary" :loading="fixApplying" @click="applyFix">
              按此映射重新校验 →
            </el-button>
          </template>
        </div>

        <SalesImportReview v-if="preview.sales" :preview="preview" />
        <div v-else style="max-height: 46vh; overflow: auto">
          <el-table :data="previewDataRows" size="small" border>
            <el-table-column
              v-for="h in previewColumns"
              :key="h"
              :prop="h"
              :label="h"
              min-width="110"
              show-overflow-tooltip
            />
          </el-table>
        </div>
      </template>
      <template #footer>
        <el-button v-if="preview?.sales" :disabled="confirming" :loading="fixApplying" @click="applyFix">重新核对档案</el-button>
        <el-button :disabled="confirming" @click="previewVisible = false">取消(不入账)</el-button>
        <el-button type="primary" :disabled="!canConfirm || fixApplying" :loading="confirming" @click="confirmImport">
          确认导入 → 入账
        </el-button>
      </template>
    </el-dialog>

    <!-- 行级错误 -->
    <el-dialog v-model="errorsVisible" :title="`行级错误 · ${errorBatch?.batchNo ?? ''}`" width="760px">
      <el-table :data="errorRows" size="small" max-height="500">
        <el-table-column prop="rowNo" label="行号" width="70" />
        <el-table-column prop="errorType" label="类型" width="110" />
        <el-table-column prop="errorMsg" label="原因" min-width="240" show-overflow-tooltip />
        <el-table-column prop="rawContent" label="原始内容" min-width="200" show-overflow-tooltip />
        <template #empty>
          <el-empty description="本批没有失败行 ✓" :image-size="60" />
        </template>
      </el-table>
    </el-dialog>

    <!-- 修改失败行 → 重导 -->
    <el-dialog
      v-model="fixRowsVisible"
      :title="`修改失败行重导 · ${fixRowsBatch?.batchNo ?? ''}`"
      width="90%"
      top="4vh"
    >
      <el-alert type="info" :closable="false" class="mb-10px">
        改正下面这些行(如把设备ID「仓库」改成真实机器名),点「保存并重导」——系统会建一个修正批次重新入账;
        仍失败的行可再次修改重导。<b>带 * 的是必填列。</b>
      </el-alert>
      <div style="max-height: 60vh; overflow: auto">
        <el-table :data="fixRowsData" size="small" border v-loading="fixLoading">
          <el-table-column label="#" type="index" width="48" />
          <el-table-column
            v-for="col in fixColumns"
            :key="col[0]"
            min-width="130"
          >
            <template #header>
              {{ col[0] }}<span v-if="col[1] === '1'" style="color: var(--red, #c0392b)">*</span>
            </template>
            <template #default="{ row }">
              <el-input v-model="row[col[0]]" size="small" />
            </template>
          </el-table-column>
          <el-table-column label="原失败原因" min-width="180">
            <template #default="{ $index }">
              <span class="text-12px" style="color: var(--amber, #c97e2c)">{{ fixErrors[$index] }}</span>
            </template>
          </el-table-column>
          <template #empty>
            <el-empty description="没有失败行" :image-size="60" />
          </template>
        </el-table>
      </div>
      <template #footer>
        <span class="text-12px text-gray-400" style="margin-right: auto">
          共 {{ fixRowsData.length }} 行待修正重导
        </span>
        <el-button @click="fixRowsVisible = false">取消</el-button>
        <el-button type="primary" :loading="fixSubmitting" @click="submitFixRows">保存并重导 →</el-button>
      </template>
    </el-dialog>

    <!-- 改价待确认清单(P2-9:确认后更新档案+写 price_log) -->
    <el-dialog v-model="priceVisible" title="💲 改价待确认(成交价 ≠ 档案参考价)" width="640px">
      <p class="text-12px text-gray-500 mt-0">
        勾选后「确认更新」会改商品档案参考价并写 price_log(喂定价 PDCA);不勾 = 保持档案价不变。
      </p>
      <el-table :data="priceRows" size="small" @selection-change="(v: PriceChange[]) => (priceChecked = v)">
        <el-table-column type="selection" width="40" />
        <el-table-column prop="skuCode" label="编码" width="90" />
        <el-table-column prop="productName" label="商品" min-width="150" />
        <el-table-column label="档案价" width="90">
          <template #default="{ row }">¥{{ row.refPrice }}</template>
        </el-table-column>
        <el-table-column label="侦测到" width="90">
          <template #default="{ row }">
            <b class="text-amber-600">¥{{ row.newPrice }}</b>
          </template>
        </el-table-column>
        <el-table-column prop="rowCount" label="依据行数" width="90" />
        <template #empty>
          <el-empty description="本批没有改价差异 ✓" :image-size="60" />
        </template>
      </el-table>
      <template #footer>
        <el-button @click="priceVisible = false">先不改</el-button>
        <el-button type="primary" @click="confirmPrices">确认更新档案 + 写 price_log</el-button>
      </template>
    </el-dialog>

    <!-- 待绑定队列(复用 basedata 组件;绑定后回来点该批"重处理待绑定") -->
    <AliasPendingDrawer v-model:visible="pendingVisible" @changed="loadBatches" />

    <!-- 期初导入向导 -->
    <el-dialog v-model="wizardVisible" title="🧭 期初导入向导(三步 + 对平)" width="900px" top="4vh">
      <el-steps :active="wizardStep" finish-status="success" align-center class="mb-16px">
        <el-step title="① 商品档案+别名" description="一码多品清洗" />
        <el-step title="② 历史采购" description="建加权成本历史" />
        <el-step title="③ 历史销售" description="复用通道1去重" />
        <el-step title="④ 对平校验" description="与老账数字相符" />
      </el-steps>

      <el-alert type="info" :closable="false" class="mb-12px">
        <template #title>
          三步都上传<b>同一个老 Excel 套表原文件</b>(自动按 sheet 名取「商品档案 / 配比底稿 / 采购入库表 / 销售明细」),不用改造文件。
          已完成的步骤要重做:先到批次历史整批回滚,再回向导重导。
        </template>
      </el-alert>

      <!-- 第①步 -->
      <template v-if="wizardStep === 0">
        <div v-if="wizardStatus?.step1.done" class="text-13px mb-8px">
          ✅ 已完成(批次 {{ wizardStatus.step1.batchNo }})
        </div>
        <el-upload v-if="!step1Preview" :show-file-list="false" accept=".xls,.xlsx" :http-request="wizardUploader(1)" drag>
          <div class="py-16px text-13px">
            {{ wizardUploading ? '解析中…' : '拖老 Excel 套表到这里(读「商品档案」+「配比底稿」+「销售明细」)' }}
          </div>
        </el-upload>
        <template v-else>
          <div class="text-13px mb-8px">
            解析结果:商品 <b>{{ step1Preview.productCount }}</b> · 别名映射 <b>{{ step1Preview.aliasCount }}</b> ·
            机器 <b>{{ step1Preview.machineCount }}</b>
            <span v-if="step1Preview.autoCreateCodes.length" class="text-amber-600">
              · 档案缺失自动补建:{{ step1Preview.autoCreateCodes.join('、') }}
            </span>
          </div>
          <el-alert v-for="w in step1Preview.warnings" :key="w" type="warning" :title="w" :closable="false" class="mb-6px" />
          <template v-if="step1Preview.conflicts.length">
            <el-alert type="error" :closable="false" class="mb-8px"
              :title="`⚠️ 检出 ${step1Preview.conflicts.length} 组一码多品(老账硬伤)——每组选处理方案,不处理整批不放行`" />
            <el-table :data="step1Preview.conflicts" size="small" class="mb-8px">
              <el-table-column prop="code" label="原编码" width="90" />
              <el-table-column label="同码挂了多个商品" min-width="240">
                <template #default="{ row }">
                  <div v-for="(n, i) in row.names" :key="n" class="text-12px">
                    {{ n }} <span v-if="resolutions[row.code] === 'split'" class="text-green-700">→ {{ row.splitCodes[i] }}</span>
                  </div>
                </template>
              </el-table-column>
              <el-table-column label="处理方案" width="280">
                <template #default="{ row }">
                  <el-radio-group v-model="resolutions[row.code]" size="small">
                    <el-radio-button value="split">拆分为新码(推荐)</el-radio-button>
                    <el-radio-button value="first">取首行</el-radio-button>
                  </el-radio-group>
                </template>
              </el-table-column>
            </el-table>
          </template>
          <div class="text-right">
            <el-button @click="step1Preview = null">重新上传</el-button>
            <el-button type="primary" :loading="wizardConfirming" @click="confirmStep1">
              确认第①步 → 建档
            </el-button>
          </div>
        </template>
      </template>

      <!-- 第②步 -->
      <template v-else-if="wizardStep === 1">
        <el-upload v-if="!step2Preview" :show-file-list="false" accept=".xls,.xlsx" :http-request="wizardUploader(2)" drag>
          <div class="py-16px text-13px">
            {{ wizardUploading ? '解析中…' : '再拖同一个套表文件(读「采购入库表」→ 生成期初采购单据并过账)' }}
          </div>
        </el-upload>
        <template v-else>
          <div class="text-13px mb-8px">
            解析结果:<b>{{ step2Preview.rowCount }}</b> 行 · 总数量 <b>{{ step2Preview.totalQty }}</b> ·
            总金额 <b class="text-green-700">¥{{ fmtMoney(step2Preview.totalAmt) }}</b> ·
            入库日 {{ step2Preview.dates.join(' / ') }} · 供应商 {{ step2Preview.supplierNames.join('、') }}
          </div>
          <el-alert v-for="w in step2Preview.warnings" :key="w" type="error" :title="w" :closable="false" class="mb-6px" />
          <div v-if="step2Preview.missingProducts.length" class="text-12px text-red-600 mb-8px">
            档案缺失:{{ step2Preview.missingProducts.slice(0, 8).join('、') }}
            <span v-if="step2Preview.missingProducts.length > 8">…共 {{ step2Preview.missingProducts.length }} 个</span>
          </div>
          <div class="text-right">
            <el-button @click="step2Preview = null">重新上传</el-button>
            <el-button type="primary" :disabled="step2Preview.missingProducts.length > 0"
              :loading="wizardConfirming" @click="confirmStep2">
              确认第②步 → 期初单过账
            </el-button>
          </div>
        </template>
      </template>

      <!-- 第③步 -->
      <template v-else-if="wizardStep === 2">
        <el-upload v-if="!step3Preview" :show-file-list="false" accept=".xls,.xlsx" :http-request="wizardUploader(3)" drag>
          <div class="py-16px text-13px">
            {{ wizardUploading ? '解析中…' : '再拖同一个套表文件(读「销售明细」→ 复用通道1入销售记录,订单号去重)' }}
          </div>
        </el-upload>
        <template v-else>
          <div class="text-13px mb-8px">
            解析结果:<b>{{ step3Preview.rowCount }}</b> 行 ·
            总实收 <b class="text-green-700">¥{{ fmtMoney(step3Preview.totalAmt) }}</b>
          </div>
          <div class="text-right">
            <el-button @click="step3Preview = null">重新上传</el-button>
            <el-button type="primary" :loading="wizardConfirming" @click="confirmStep3">
              确认第③步 → 入销售记录
            </el-button>
          </div>
        </template>
      </template>

      <!-- 第④步:对平校验 -->
      <template v-else>
        <div class="text-13px mb-12px">
          三步已完成 ✅ 系统当前:总采购额
          <b>¥{{ fmtMoney(wizardStatus?.systemPurchaseTotal) }}</b> · 总销售额
          <b>¥{{ fmtMoney(wizardStatus?.systemSaleTotal) }}</b> —— 与老账数字对平(±0.5 元)才算期初完成。
        </div>
        <div class="flex items-center gap-12px flex-wrap mb-12px">
          <span class="text-13px">老账采购总额</span>
          <el-input-number v-model="expectedPurchase" :precision="2" :controls="false" style="width: 140px" />
          <span class="text-13px">老账销售总额</span>
          <el-input-number v-model="expectedSale" :precision="2" :controls="false" style="width: 140px" />
          <el-button type="primary" :loading="wizardConfirming" @click="doValidate">对平校验</el-button>
        </div>
        <template v-if="validateResult">
          <el-table :data="[
            { item: '采购总额', sys: validateResult.systemPurchase, exp: validateResult.expectedPurchase, diff: validateResult.purchaseDiff, pass: validateResult.purchasePass },
            { item: '销售总额', sys: validateResult.systemSale, exp: validateResult.expectedSale, diff: validateResult.saleDiff, pass: validateResult.salePass },
          ]" size="small" class="mb-8px">
            <el-table-column prop="item" label="口径" width="100" />
            <el-table-column label="系统数" align="right" width="130">
              <template #default="{ row }">¥{{ fmtMoney(row.sys) }}</template>
            </el-table-column>
            <el-table-column label="老账数" align="right" width="130">
              <template #default="{ row }">¥{{ fmtMoney(row.exp) }}</template>
            </el-table-column>
            <el-table-column label="差异" align="right" width="110">
              <template #default="{ row }">
                <b :class="row.pass ? 'text-green-700' : 'text-red-600'">{{ fmtMoney(row.diff) }}</b>
              </template>
            </el-table-column>
            <el-table-column label="判定" width="100">
              <template #default="{ row }">
                <el-tag :type="row.pass ? 'success' : 'danger'" size="small">{{ row.pass ? '✓ 相符' : '✗ 不符' }}</el-tag>
              </template>
            </el-table-column>
          </el-table>
          <el-alert v-if="validateResult.pass" type="success" :closable="false"
            title="🎉 期初完成!加权成本历史已建立,去「报表」页看毛利、去「库存」页看两级库存。" />
          <el-alert v-else type="warning" :closable="false"
            title="对不平:逐 SKU 与老账毛利对照表比对找原因(常见:漏行/一码多品选错/供应商行遗漏),必要时回滚该步重导。" />
        </template>
      </template>

      <template #footer>
        <span class="text-12px text-gray-400 mr-12px" v-if="wizardStatus">
          进度:① {{ wizardStatus.step1.done ? '✅' : '待做' }} · ② {{ wizardStatus.step2.done ? '✅' : '待做' }} ·
          ③ {{ wizardStatus.step3.done ? '✅' : '待做' }}
        </span>
        <el-button @click="wizardVisible = false">关闭</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
:global(.import-preview-dialog) { display: flex; flex-direction: column; max-height: 92vh; margin-bottom: 0; }
:global(.import-preview-dialog .el-dialog__body) { flex: 1 1 auto; min-height: 0; overflow-y: auto; }
:global(.import-preview-dialog .el-dialog__header) { flex-shrink: 0; }
:global(.import-preview-dialog .el-dialog__footer) { flex-shrink: 0; display: flex; flex-wrap: wrap; justify-content: flex-end; gap: 8px; }
:global(.import-preview-dialog .el-dialog__footer .el-button) { margin-left: 0; }
.page-heading { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; flex-wrap: wrap; margin-bottom: 18px; }
.page-heading .ledger-title { margin-bottom: 0; }
.page-links { display: flex; gap: 8px; flex-wrap: wrap; }
.page-links .el-button { margin-left: 0; }
.import-channels { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 18px; margin-bottom: 24px; }
.channel-entry { display: flex; flex-direction: column; background: white; border: 1px solid #dce6df; border-radius: 10px; padding: 24px; color: inherit; text-decoration: none; transition: border-color .15s, box-shadow .15s; }
.channel-entry:hover, .channel-entry:focus-visible { border-color: #2c7456; box-shadow: 0 4px 18px #214e3414; outline: 2px solid transparent; }
.channel-top { display: flex; justify-content: space-between; align-items: center; }
.channel-icon { font-size: 32px; }
.channel-number { color: #708176; font-size: 12px; letter-spacing: 2px; }
.channel-entry h3 { font-size: 23px; color: #214b38; margin: 20px 0 10px; }
.channel-entry p { color: #67756d; line-height: 1.8; font-size: 14px; min-height: 76px; margin: 0; }
.channel-tags { display: flex; flex-wrap: wrap; gap: 6px; margin: 18px 0 24px; }
.channel-tags span { border-radius: 4px; padding: 4px 8px; background: #f1f6f2; color: #4d715c; font-size: 12px; }
.channel-open { display: flex; justify-content: space-between; align-items: center; padding-top: 18px; margin-top: auto; border-top: 1px solid #edf0ee; color: #286b4d; font-size: 15px; font-weight: 600; }
.channel-flow { list-style: none; padding: 0; display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 16px; margin: 0 0 18px; }
.channel-flow li { display: flex; align-items: flex-start; gap: 10px; background: #edf4ef; padding: 15px; border-radius: 7px; }
.channel-flow li > span { border-radius: 50%; background: #2c7456; color: white; min-width: 24px; height: 24px; text-align: center; line-height: 24px; }
.channel-flow b { font-size: 14px; color: #2b523e; }
.channel-flow p { color: #617367; font-size: 12px; line-height: 1.7; margin: 5px 0 0; }
.workbench-heading { display: flex; justify-content: space-between; gap: 12px; align-items: center; flex-wrap: wrap; }
.workbench-heading h3 { margin: 0; font-size: 19px; }
.workbench-heading p { color: #68786f; font-size: 13px; margin: 8px 0 16px; }
.channel-upload :deep(.el-upload-dragger) { padding: 22px 15px; }
.upload-label { font-size: 15px; color: #286b4d; font-weight: 600; }
.upload-note { font-size: 12px; color: #718077; margin-top: 8px; }
.preview-caption { display: flex; flex-wrap: wrap; gap: 14px; margin: 18px 0 10px; font-size: 13px; }
.preview-caption span { color: #708176; }
.channel-empty { padding: 18px 10px; font-size: 13px; }
.channel-history { scroll-margin-top: 16px; }
.product-center-tabs :deep(.el-tabs__item) { font-size: 15px; font-weight: 600; }
@media (max-width: 900px) {
  .import-channels, .channel-flow { grid-template-columns: 1fr; }
  .channel-entry p { min-height: 0; }
  .channel-entry { padding: 20px; }
}
.batch-actions {
  display: flex;
  align-items: center;
  gap: 12px;
}

.batch-view-button, .batch-more-button { min-height: 32px; }
.batch-action-chevron { width: 14px; height: 14px; margin-left: 4px; }
:global(.batch-actions-menu .el-dropdown-menu__item) { min-height: 40px; font-size: 14px; }
:global(.batch-actions-menu .batch-danger-action) { color: var(--red); }
:global(.batch-actions-menu .batch-danger-action:not(.is-disabled):focus),
:global(.batch-actions-menu .batch-danger-action:not(.is-disabled):hover) {
  color: var(--red);
  background-color: var(--red-soft);
}

@media (max-width: 768px) {
  .batch-actions { flex-direction: column; align-items: stretch; gap: 0; }
  .batch-view-button, .batch-more-button { min-height: 40px; width: 100%; }
  :global(.batch-actions-menu .el-dropdown-menu__item) { min-height: 44px; }
}

.import-file-link {
  max-width: 100%;
  min-height: 28px;
  text-align: left;
}

.import-file-link :deep(> span) {
  min-width: 0;
}

.import-file-name {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  text-decoration: underline;
  text-underline-offset: 3px;
}
</style>
