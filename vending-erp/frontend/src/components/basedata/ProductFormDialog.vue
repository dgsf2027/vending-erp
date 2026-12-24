<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { productProfit } from '@/utils/product-profit'
import {
  createProduct,
  normalizeProductName,
  smartDraftProduct,
  updateProduct,
  type DuplicateCandidate,
  type Product,
  type ProductSmartDraftResp,
} from '@/api/basedata'
import LlmTransparencyBadge from '@/components/ai/LlmTransparencyBadge.vue'
import MockBadge from '@/components/ai/MockBadge.vue'

const props = defineProps<{
  visible: boolean
  product?: Product | null
  submitText?: string
}>()

const emit = defineEmits<{
  (e: 'update:visible', value: boolean): void
  (e: 'saved', product?: Product): void
}>()

const router = useRouter()
const CATEGORIES = ['饮料', '泡面', '面包', '卤味', '槟榔', '零食', '其他']

const blank = (): Product => ({
  skuCode: '',
  productName: '',
  barcode: '',
  category: '',
  unit: '瓶',
  boxSpec: 1,
  shelfLifeDays: null,
  refCost: null,
  refPrice: null,
  minDisplayQty: null,
  remark: '',
})

const form = reactive<Product>(blank())
const profit = computed(() => productProfit(form.refPrice, form.refCost))
const saving = ref(false)
const isEdit = ref(false)

const quickText = ref('')
const parsing = ref(false)
const draftResp = ref<ProductSmartDraftResp | null>(null)
const duplicates = ref<DuplicateCandidate[]>([])
const canonicalHint = ref<{ canonicalName: string; changed: boolean } | null>(null)
const touchedFields = ref<Set<string>>(new Set())
const pendingSuggestions = ref<Record<string, string | number>>({})

function markTouched(field: string) {
  touchedFields.value.add(field)
}

watch(
  () => props.visible,
  (show) => {
    if (!show) return
    isEdit.value = !!props.product?.id
    Object.assign(form, blank(), props.product ?? {})
    quickText.value = ''
    draftResp.value = null
    duplicates.value = []
    canonicalHint.value = null
    touchedFields.value = new Set()
    pendingSuggestions.value = {}
  },
)

function applyField(field: keyof Product, val: unknown) {
  if (val === null || val === undefined || val === '') return
  const key = String(field)
  if (touchedFields.value.has(key)) {
    pendingSuggestions.value[key] = val as string | number
    return
  }
  ;(form as Record<string, unknown>)[key] = val
}

function acceptPending(field: keyof Product) {
  const key = String(field)
  if (pendingSuggestions.value[key] !== undefined) {
    ;(form as Record<string, unknown>)[key] = pendingSuggestions.value[key]
    delete pendingSuggestions.value[key]
  }
}

async function runSmartDraft() {
  if (!quickText.value.trim() && !form.barcode?.trim()) {
    ElMessage.warning('请先粘贴厂家商品说明，或先填条码')
    return
  }
  parsing.value = true
  try {
    const r = await smartDraftProduct({
      rawText: quickText.value.trim(),
      barcode: form.barcode?.trim() || undefined,
    })
    draftResp.value = r
    duplicates.value = r.duplicateCandidates ?? []
    applyField('productName', r.canonicalName)
    applyField('barcode', r.barcode)
    applyField('category', r.category)
    applyField('unit', r.unit)
    if (r.boxSpec != null && r.boxSpec > 0) applyField('boxSpec', r.boxSpec)
    if (r.shelfLifeDays != null) applyField('shelfLifeDays', r.shelfLifeDays)
    if (r.refCost != null) applyField('refCost', r.refCost)
    if (r.refPrice != null) applyField('refPrice', r.refPrice)
    if (r.originalRawName && r.originalRawName !== r.canonicalName && !form.remark) {
      applyField('remark', `原厂名: ${r.originalRawName}`)
    }
    if (r.degraded) {
      ElMessage.warning(r.degradedReason || 'AI 中台暂不可用，已用本地规则 0ms 完成解析')
    } else if (duplicates.value.length) {
      ElMessage.warning(`发现 ${duplicates.value.length} 个疑似同款商品，请先确认是否需要新建`)
    } else {
      ElMessage.success('已按 SKU 规范名拆齐字段，请核对标橙金额与箱规')
    }
  } finally {
    parsing.value = false
  }
}

async function checkCanonical() {
  if (!form.productName.trim()) return
  const r = await normalizeProductName({ productName: form.productName })
  canonicalHint.value = r.changed ? { canonicalName: r.canonicalName, changed: true } : null
}

function applyCanonicalName() {
  if (!canonicalHint.value) return
  const old = form.productName
  form.productName = canonicalHint.value.canonicalName
  if (old && old !== form.productName && !form.remark?.includes(old)) {
    form.remark = form.remark ? `${form.remark}；原名:${old}` : `原名:${old}`
  }
  canonicalHint.value = null
  ElMessage.success('已切换为标准 SKU 规范名')
}

function openProduct(id: number) {
  emit('update:visible', false)
  router.push(`/products/${id}`)
}

function stateBadge(field: string): { text: string; cls: string } | null {
  const st = draftResp.value?.fieldStates?.[field]
  if (!st) return null
  if (st === 'green') return { text: '🟢已抽', cls: 'st-green' }
  if (st === 'amber') return { text: '🟡需核对', cls: 'st-amber' }
  return { text: '🔵默认', cls: 'st-blue' }
}

async function save() {
  if (!form.productName.trim()) {
    ElMessage.warning('请填写商品名称')
    return
  }
  saving.value = true
  try {
    const num = (v: unknown): number | null =>
      v === '' || v === null || v === undefined || Number.isNaN(Number(v)) ? null : Number(v)
    const payload: Product = {
      ...form,
      boxSpec: num(form.boxSpec) ?? 1,
      shelfLifeDays: num(form.shelfLifeDays),
      refCost: num(form.refCost),
      refPrice: num(form.refPrice),
      minDisplayQty: num(form.minDisplayQty),
    }
    let saved: Product
    if (isEdit.value && props.product?.id) {
      saved = await updateProduct(props.product.id, payload)
      ElMessage.success('已保存(改动已记操作日志;售价变化另记改价留痕)')
    } else {
      saved = await createProduct(payload)
      ElMessage.success('商品已建档，编码：' + saved.skuCode)
    }
    emit('update:visible', false)
    emit('saved', saved)
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <el-dialog
    :model-value="props.visible"
    :title="isEdit ? `编辑商品 · ${form.skuCode}` : '新建商品'"
    width="min(680px, 94vw)"
    append-to-body
    :close-on-click-modal="false"
    @update:model-value="(v: boolean) => emit('update:visible', v)"
  >
    <div v-if="!isEdit" class="sku-topflip">
      <div class="sku-topflip-hd">
        <b>✨ 极速建档：粘贴厂家商品一行说明或扫条码</b>
        <div class="flex items-center gap-6px">
          <MockBadge v-if="draftResp" :mode="draftResp.sourceMode" />
          <LlmTransparencyBadge v-if="draftResp?.llmCallId" :call-id="draftResp.llmCallId" size="mini" />
        </div>
      </div>
      <div class="sku-topflip-row">
        <el-input
          v-model="quickText"
          size="small"
          clearable
          placeholder="例：元气森林白桃气泡水480ml*15瓶/箱 保质期9个月 拿货39元 卖5.5"
          @keyup.enter="runSmartDraft"
        />
        <el-button size="small" type="primary" :loading="parsing" @click="runSmartDraft">
          一键拆齐并查重
        </el-button>
      </div>
      <div class="sku-topflip-tips">
        <span class="mini">自动剥离「特价/促销/机号」废词并统一 ml/g 单位；已手改字段绝不被覆写。</span>
      </div>
    </div>

    <el-alert
      v-if="duplicates.length"
      type="warning"
      :closable="false"
      show-icon
      style="margin-bottom: 10px"
    >
      <template #title>
        发现 {{ duplicates.length }} 个疑似同款在售商品，建议优先绑定别名或共用库存，避免重复造 SKU
      </template>
      <div v-for="d in duplicates" :key="d.productId" class="dup-row">
        <span>
          <b>{{ d.skuCode }}</b> · {{ d.productName }}
          <span class="mini">({{ d.reason }}{{ d.barcode ? ` · 条码 ${d.barcode}` : '' }})</span>
        </span>
        <el-button link type="primary" size="small" @click="openProduct(d.productId)">查看档案 →</el-button>
      </div>
    </el-alert>

    <div v-if="canonicalHint?.changed" class="canon-bar">
      <span>📐 建议规范名：<b>{{ canonicalHint.canonicalName }}</b>（已统一单位并去除促销/机号废词）</span>
      <el-button size="small" type="primary" plain @click="applyCanonicalName">一键采用规范名</el-button>
    </div>

    <el-form label-width="110px">
      <el-row :gutter="12">
        <el-col :span="12">
          <el-form-item label="ERP 编码">
            <el-input v-model="form.skuCode" :disabled="isEdit" placeholder="留空，保存时自动编号" />
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="商品名称" required>
            <el-input
              v-model="form.productName"
              placeholder="品牌 品名 规格 (如 元气森林 白桃气泡水 480ml)"
              @input="markTouched('productName')"
              @blur="checkCanonical"
            />
            <span v-if="stateBadge('productName')" :class="stateBadge('productName')?.cls">{{ stateBadge('productName')?.text }}</span>
            <el-button v-if="pendingSuggestions.productName" link size="small" type="warning" @click="acceptPending('productName')">
              AI建议: {{ pendingSuggestions.productName }} · 应用
            </el-button>
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="条码">
            <el-input v-model="form.barcode" placeholder="条形码,可空" @input="markTouched('barcode')" />
            <span v-if="stateBadge('barcode')" :class="stateBadge('barcode')?.cls">{{ stateBadge('barcode')?.text }}</span>
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="分类">
            <el-select v-model="form.category" filterable allow-create clearable style="width: 100%" @change="markTouched('category')">
              <el-option v-for="c in CATEGORIES" :key="c" :label="c" :value="c" />
            </el-select>
          </el-form-item>
        </el-col>
        <el-col :span="8">
          <el-form-item label="基本单位">
            <el-input v-model="form.unit" placeholder="瓶/袋/盒" @input="markTouched('unit')" />
          </el-form-item>
        </el-col>
        <el-col :span="8">
          <el-form-item label="箱规">
            <el-input v-model="form.boxSpec" type="number" min="0" step="1" placeholder="每箱数量" style="width: 100%" @input="markTouched('boxSpec')" />
            <span v-if="Number(form.boxSpec) === 0" style="color: #a56609; font-size: 12px">待补充，每箱数量需大于 0</span>
            <span v-else-if="stateBadge('boxSpec')" :class="stateBadge('boxSpec')?.cls">{{ stateBadge('boxSpec')?.text }}</span>
          </el-form-item>
        </el-col>
        <el-col :span="8">
          <el-form-item label="保质期(天)">
            <el-input v-model="form.shelfLifeDays" type="number" min="0" step="1" placeholder="天数" style="width: 100%" @input="markTouched('shelfLifeDays')" />
          </el-form-item>
        </el-col>
        <el-col :span="8">
          <el-form-item label="商品售价(元)">
            <el-input v-model="form.refPrice" type="number" min="0" step="0.01" placeholder="0.00" @input="markTouched('refPrice')" />
            <span v-if="stateBadge('refPrice')" :class="stateBadge('refPrice')?.cls">{{ stateBadge('refPrice')?.text }}</span>
          </el-form-item>
        </el-col>
        <el-col :span="8">
          <el-form-item label="拿货价(元)">
            <el-input v-model="form.refCost" type="number" min="0" step="0.01" placeholder="0.00" @input="markTouched('refCost')" />
            <span v-if="stateBadge('refCost')" :class="stateBadge('refCost')?.cls">{{ stateBadge('refCost')?.text }}</span>
          </el-form-item>
        </el-col>
        <el-col :span="8">
          <el-form-item label="利润(元/件)">
            <el-input :model-value="profit?.toFixed(2) ?? '—'" readonly />
          </el-form-item>
        </el-col>
        <el-col :span="8">
          <el-form-item label="机内上限">
            <el-input v-model="form.minDisplayQty" type="number" min="0" step="1" placeholder="上限" style="width: 100%" />
          </el-form-item>
        </el-col>
        <el-col :span="24">
          <el-form-item label="备注">
            <el-input v-model="form.remark" type="textarea" :rows="2" @input="markTouched('remark')" />
          </el-form-item>
        </el-col>
      </el-row>
      <p class="mini" style="margin: 0 0 0 110px">
        利润自动按售价减拿货价计算,填齐两个价格后显示。档案价格用于参考,真实销售毛利按后台实收与加权成本计算。
      </p>
    </el-form>
    <template #footer>
      <el-button @click="emit('update:visible', false)">取消</el-button>
      <el-button type="primary" :loading="saving" @click="save">{{ props.submitText || '保存' }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.sku-topflip {
  background: #f6f9fe;
  border: 1px dashed #9cc0f2;
  border-radius: 8px;
  padding: 10px 12px;
  margin-bottom: 12px;
}
.sku-topflip-hd {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  margin-bottom: 6px;
  font-size: 13px;
}
.sku-topflip-row {
  display: flex;
  gap: 8px;
  align-items: center;
}
.sku-topflip-tips {
  margin-top: 4px;
  color: #6b7280;
}
.dup-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  margin-top: 4px;
  font-size: 12px;
}
.canon-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  background: #fffbeb;
  border: 1px solid #f5c969;
  border-radius: 6px;
  padding: 6px 10px;
  margin-bottom: 10px;
  font-size: 12px;
}
.st-green { font-size: 11px; color: #16a34a; margin-top: 2px; display: inline-block; }
.st-amber { font-size: 11px; color: #d97706; margin-top: 2px; display: inline-block; }
.st-blue { font-size: 11px; color: #2563eb; margin-top: 2px; display: inline-block; }
</style>
