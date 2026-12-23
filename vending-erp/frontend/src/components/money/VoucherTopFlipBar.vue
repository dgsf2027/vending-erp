<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { aiApi, type VoucherPreviewResp } from '@/api/ai'
import { listAccounts, type AccountRow } from '@/api/money'
import { createExpense, EXPENSE_CATEGORIES } from '@/api/expense'
import { createPayment, listBills, type BillRow } from '@/api/settle'
import { pageSuppliers, type Supplier } from '@/api/basedata'
import LlmTransparencyBadge from '@/components/ai/LlmTransparencyBadge.vue'
import MockBadge from '@/components/ai/MockBadge.vue'

/**
 * P0-4 资金与供应商顶部翻转凭证工作台:
 * - 先丢一张凭证截图/电子发票PDF 或贴一句话 -> 识别分类/金额/对方/防重/大额硬停;
 * - 金额与真实账户强制 🟡 人工核对勾选;
 * - 重复凭证指纹或 >¥5,000 触发 🔴 T3 硬停(必须显式勾选二次确认);
 * - 建单时一步自动把暂存凭证挂进单据(绝不自动过账现金流水,保留人工确认边界)。
 */
const props = defineProps<{
  defaultKind?: 'expense' | 'payment'
}>()

const emit = defineEmits<{
  (e: 'created', kind: string): void
}>()

const realAccounts = ref<AccountRow[]>([])
const pendingBills = ref<BillRow[]>([])
const suppliers = ref<Supplier[]>([])
const rawText = ref('')
const selectedFile = ref<File | null>(null)
const previewUrl = ref<string | null>(null)
const parsing = ref(false)
const submitting = ref(false)
const preview = ref<VoucherPreviewResp | null>(null)

const touched = ref<Set<string>>(new Set())
const confirmedMoney = ref(false)
const confirmedT3 = ref(false)

const draft = reactive({
  docKind: (props.defaultKind || 'expense') as string,
  expenseCategory: '电费',
  amount: null as number | null,
  accountId: null as number | null,
  bizDate: new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(new Date()),
  supplierId: null as number | null,
  billId: null as number | null,
  summary: '',
  equipName: '',
})

async function loadRefs() {
  try {
    const [accts, bills, supPage] = await Promise.all([
      listAccounts(),
      listBills({ status: '待付款' }).catch(() => [] as BillRow[]),
      pageSuppliers({ current: 1, size: 200 }).catch(() => ({ records: [] as Supplier[] })),
    ])
    realAccounts.value = accts.filter((a) => !a.isVirtual && a.status === 1)
    pendingBills.value = bills
    suppliers.value = supPage.records ?? []
  } catch {
    // 静默兜底,避免影响主页面加载
  }
}
onMounted(loadRefs)

function onFileChange(e: Event) {
  const input = e.target as HTMLInputElement
  const f = input.files?.[0]
  if (!f) return
  selectedFile.value = f
  if (previewUrl.value) URL.revokeObjectURL(previewUrl.value)
  previewUrl.value = f.type.startsWith('image/') ? URL.createObjectURL(f) : null
  runPreview()
}

function setIfUntouched(key: keyof typeof draft, val: unknown) {
  if (val === null || val === undefined || val === '') return
  if (touched.value.has(String(key))) return
  ;(draft as Record<string, unknown>)[String(key)] = val
}

async function runPreview() {
  if (!selectedFile.value && !rawText.value.trim()) {
    ElMessage.warning('请先选一张凭证截图/PDF，或粘贴一句话财务说明')
    return
  }
  parsing.value = true
  confirmedMoney.value = false
  confirmedT3.value = false
  try {
    const r = await aiApi.ocrPreview(selectedFile.value, rawText.value.trim())
    preview.value = r
    setIfUntouched('docKind', props.defaultKind && r.docKind === 'expense' && r.matchedSupplierId ? 'payment' : r.docKind)
    if (r.expenseCategory) setIfUntouched('expenseCategory', r.expenseCategory)
    if (r.amount != null) setIfUntouched('amount', Number(r.amount))
    if (r.suggestedAccountId != null) setIfUntouched('accountId', r.suggestedAccountId)
    if (r.bizDate) setIfUntouched('bizDate', r.bizDate)
    if (r.matchedSupplierId != null) setIfUntouched('supplierId', r.matchedSupplierId)
    if (r.matchedSettleBillId != null) setIfUntouched('billId', r.matchedSettleBillId)
    if (r.summary) setIfUntouched('summary', r.summary)
    if (r.degraded) {
      ElMessage.warning(r.degradedReason || 'AI 识单暂不可用，请对照原图核填金额与账户')
    } else if (r.t3HardStop) {
      ElMessage.warning('触发资金高危预警(重复凭证或大额 >¥5,000)，请仔细核对')
    } else {
      ElMessage.success(`已起草「${r.docKindLabel}」草稿，请核对 🟡 金额与账户后提交`)
    }
  } catch (e: unknown) {
    ElMessage.error((e as Error)?.message || '凭证识别失败，请对照原图手填')
  } finally {
    parsing.value = false
  }
}

const canCreate = computed(() => {
  if (!draft.amount || Number(draft.amount) <= 0) return false
  if (!draft.accountId) return false
  if (!confirmedMoney.value) return false
  if (preview.value?.t3HardStop && !confirmedT3.value) return false
  if (draft.docKind === 'payment' && !draft.supplierId) return false
  if (draft.docKind === 'expense' && draft.expenseCategory === '设备购置' && !draft.equipName.trim()) return false
  return true
})

async function createDraftWithVoucher() {
  if (!canCreate.value) return
  submitting.value = true
  try {
    if (draft.docKind === 'expense') {
      const id = await createExpense({
        category: draft.expenseCategory,
        amount: Number(draft.amount),
        accountId: draft.accountId!,
        bizDate: draft.bizDate || undefined,
        equipName: draft.expenseCategory === '设备购置' ? draft.equipName.trim() : undefined,
        remark: draft.summary || undefined,
      })
      if (preview.value?.tempToken) {
        await aiApi.bindTempVoucher({
          tempToken: preview.value.tempToken,
          refType: 'expense',
          refId: id,
          attType: '发票',
        })
      }
      if (preview.value && preview.value.docKind !== draft.docKind) {
        aiApi.feedback({
          scene: 'ocr',
          llmCallId: preview.value.llmCallId ?? null,
          refType: 'expense',
          refId: String(id),
          actionType: 'OVERRIDE',
          beforeValue: preview.value.docKind,
          afterValue: draft.docKind,
        }).catch(() => {})
      }
      ElMessage.success('支出草稿已创建' + (preview.value?.tempToken ? '并自动挂载凭证' : '') + '，请在下方支出列表人工确认过账')
      resetBar()
      emit('created', 'expense')
    } else if (draft.docKind === 'payment') {
      const payId = await createPayment({
        supplierId: draft.supplierId!,
        amount: Number(draft.amount),
        accountId: draft.accountId!,
        settleBillId: draft.billId || null,
        remark: draft.summary || undefined,
      })
      if (preview.value?.tempToken && payId) {
        await aiApi.bindTempVoucher({
          tempToken: preview.value.tempToken,
          refType: 'payment',
          refId: payId,
          attType: '转账截图',
        })
      }
      ElMessage.success('供应商付款草稿已创建' + (preview.value?.tempToken ? '并自动挂好转账截图' : '') + '，请在付款明细人工确认核销')
      resetBar()
      emit('created', 'payment')
    } else {
      ElMessage.info(`已识别为「${preview.value?.docKindLabel || draft.docKind}」（金额 ¥${draft.amount}），请使用下方对应专项面板完成核销`)
    }
  } finally {
    submitting.value = false
  }
}

function resetBar() {
  rawText.value = ''
  selectedFile.value = null
  if (previewUrl.value) {
    URL.revokeObjectURL(previewUrl.value)
    previewUrl.value = null
  }
  preview.value = null
  touched.value = new Set()
  confirmedMoney.value = false
  confirmedT3.value = false
}
</script>

<template>
  <div class="vch-topflip" data-block="voucher-ai-topflip">
    <div class="vch-hd">
      <div>
        <b>📎 丢一张凭证 / 发票 / 转账截图，或贴一句话，AI 帮你起草财务单</b>
        <span class="mini" style="margin-left: 8px">先传凭证→核对金额账户→建草稿一步自动挂附件（严禁自动过账）</span>
      </div>
      <div class="flex items-center gap-6px">
        <MockBadge v-if="preview" :mode="preview.sourceMode" />
        <LlmTransparencyBadge v-if="preview?.llmCallId" :call-id="preview.llmCallId" size="mini" />
      </div>
    </div>

    <div class="vch-input-row">
      <label class="vch-upload-btn">
        📷 上传截图 / PDF
        <input type="file" accept="image/*,.pdf" style="display: none" @change="onFileChange" />
      </label>
      <el-input
        v-model="rawText"
        size="small"
        clearable
        placeholder="例：微信给电业局交3号机本月电费185元 / 付给张三食品货款1280元"
        @keyup.enter="runPreview"
      />
      <el-button size="small" type="primary" :loading="parsing" @click="runPreview">
        ✨ 识别并起草
      </el-button>
      <el-button v-if="preview" size="small" @click="resetBar">清空</el-button>
    </div>

    <!-- 识别核对工作区 -->
    <div v-if="preview" class="vch-body">
      <el-alert
        v-if="preview.degraded"
        type="warning"
        :closable="false"
        show-icon
        :title="preview.degradedReason || 'AI 识单暂不可用，已切换原图对照手填模式'"
        style="margin-bottom: 8px"
      />

      <el-alert
        v-if="preview.t3HardStop"
        type="error"
        :closable="false"
        show-icon
        style="margin-bottom: 8px"
      >
        <template #title>🔴 资金高危硬停（T3）— 请逐项核实后再继续</template>
        <ul style="margin: 4px 0 0; padding-left: 18px; font-size: 12px">
          <li v-for="(hr, i) in preview.hardStopReasons" :key="i">{{ hr }}</li>
        </ul>
      </el-alert>

      <div class="vch-split">
        <div v-if="previewUrl" class="vch-img-pane">
          <img :src="previewUrl" alt="凭证原图" />
          <div class="mini">{{ preview.fileName }}</div>
        </div>
        <div class="vch-form-pane">
          <div class="vch-grid">
            <div class="vch-field">
              <label>单据类型 <span class="st-g">🟢</span></label>
              <el-select v-model="draft.docKind" size="small" @change="touched.add('docKind')">
                <el-option label="日常支出（电费/维修/杂支）" value="expense" />
                <el-option label="供应商付款" value="payment" />
                <el-option label="平台结算（引导至下方）" value="settlement" />
                <el-option label="索赔到账（引导至下方）" value="claim" />
                <el-option label="线下直转收款（引导至复合单）" value="offline_sale" />
              </el-select>
            </div>

            <div v-if="draft.docKind === 'expense'" class="vch-field">
              <label>支出类别 <span class="st-g">🟢</span></label>
              <el-select v-model="draft.expenseCategory" size="small" @change="touched.add('expenseCategory')">
                <el-option v-for="c in EXPENSE_CATEGORIES" :key="c" :label="c" :value="c" />
              </el-select>
            </div>

            <div v-if="draft.docKind === 'payment'" class="vch-field amber-box">
              <label>付款供应商 <span class="st-a">🟡必选</span></label>
              <el-select v-model="draft.supplierId" size="small" filterable placeholder="选择供应商(支持直接预付)" @change="touched.add('supplierId')">
                <el-option v-for="s in suppliers" :key="s.id" :label="s.supplierName" :value="s.id!" />
              </el-select>
            </div>

            <div v-if="draft.docKind === 'payment'" class="vch-field">
              <label>待付结算单 <span class="st-b">🔵自动匹配</span></label>
              <el-select v-model="draft.billId" size="small" clearable placeholder="可选关联待付款结算单" @change="(val: number | null) => { touched.add('billId'); const b = pendingBills.find(x => x.id === val); if (b) draft.supplierId = b.supplierId }">
                <el-option v-for="b in pendingBills" :key="b.id" :label="`${b.billNo} · ¥${b.amountActual}`" :value="b.id" />
              </el-select>
            </div>

            <div class="vch-field amber-box">
              <label>金额（元） <span class="st-a">🟡必核对</span></label>
              <el-input v-model="draft.amount" size="small" type="number" step="0.01" min="0" @input="touched.add('amount')" />
            </div>

            <div class="vch-field amber-box">
              <label>真实账户 <span class="st-a">🟡必核对</span></label>
              <el-select v-model="draft.accountId" size="small" placeholder="仅限真实启用账户" @change="touched.add('accountId')">
                <el-option v-for="a in realAccounts" :key="a.id" :label="`${a.accountName} (¥${a.balance})`" :value="a.id" />
              </el-select>
            </div>

            <div class="vch-field">
              <label>业务日期 <span class="st-b">🔵</span></label>
              <el-date-picker v-model="draft.bizDate" type="date" value-format="YYYY-MM-DD" size="small" style="width: 100%" @change="touched.add('bizDate')" />
            </div>

            <div v-if="draft.docKind === 'expense' && draft.expenseCategory === '设备购置'" class="vch-field amber-box">
              <label>设备名称 <span class="st-a">🟡必填</span></label>
              <el-input v-model="draft.equipName" size="small" placeholder="确认后同步进设备台账" />
            </div>

            <div class="vch-field" style="grid-column: 1 / -1">
              <label>事由摘要（软锁可改） <span class="st-b">🔵</span></label>
              <el-input v-model="draft.summary" size="small" @input="touched.add('summary')" />
            </div>
          </div>

          <div class="vch-confirm-bar">
            <el-checkbox v-model="confirmedMoney">
              我已核对 🟡 金额（¥{{ draft.amount ?? '—' }}）与真实收付款账户无误
            </el-checkbox>
            <el-checkbox v-if="preview.t3HardStop" v-model="confirmedT3" style="color: #b91c1c">
              我已复核上方 🔴 高危预警，确认并非重复记账且金额属实
            </el-checkbox>
            <el-button
              type="primary"
              size="small"
              :disabled="!canCreate"
              :loading="submitting"
              @click="createDraftWithVoucher"
            >
              {{ draft.docKind === 'expense' || draft.docKind === 'payment' ? '建草稿并自动挂凭证 →' : '查看引导 →' }}
            </el-button>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.vch-topflip {
  background: #f8fafc;
  border: 1px dashed #8cb5e8;
  border-radius: 10px;
  padding: 12px 14px;
  margin-bottom: 14px;
}
.vch-hd {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 8px;
  font-size: 13.5px;
}
.vch-input-row {
  display: flex;
  gap: 8px;
  align-items: center;
  flex-wrap: wrap;
}
.vch-input-row :deep(.el-input) {
  flex: 1;
  min-width: 220px;
}
.vch-upload-btn {
  display: inline-flex;
  align-items: center;
  padding: 5px 11px;
  font-size: 12px;
  background: #fff;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  cursor: pointer;
  white-space: nowrap;
}
.vch-upload-btn:hover {
  border-color: #3b82f6;
  color: #2563eb;
}
.vch-body {
  margin-top: 10px;
  padding-top: 10px;
  border-top: 1px solid #e2e8f0;
}
.vch-split {
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
}
.vch-img-pane {
  width: 210px;
  flex-shrink: 0;
  text-align: center;
}
.vch-img-pane img {
  max-width: 100%;
  max-height: 220px;
  border-radius: 6px;
  border: 1px solid #e2e8f0;
  object-fit: contain;
}
.vch-form-pane {
  flex: 1;
  min-width: 260px;
}
.vch-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(175px, 1fr));
  gap: 8px;
}
.vch-field {
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.vch-field label {
  font-size: 11.5px;
  color: #475569;
}
.amber-box {
  background: #fffbeb;
  border: 1px solid #f5c969;
  border-radius: 6px;
  padding: 4px 6px;
}
.vch-confirm-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 10px;
}
.st-g { color: #16a34a; }
.st-a { color: #d97706; font-weight: 600; }
.st-b { color: #2563eb; }
</style>
