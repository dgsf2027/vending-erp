<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import ProductSelect from './ProductSelect.vue'
import { productLinkCandidates, previewProductLink, linkExistingProduct, type Product, type ProductLinkPreview } from '@/api/basedata'

const props = defineProps<{ product: Product | null }>()
const visible = defineModel<boolean>('visible', { required: true })
const emit = defineEmits<{ (e: 'linked'): void }>()

const candidates = ref<Product[]>([])
const targetId = ref<number | null>(null)
const selected = ref<Product | null>(null)
const keepId = ref<number | null>(null)
const mergeHistory = ref(false)
const preview = ref<ProductLinkPreview | null>(null)
const loading = ref(false), saving = ref(false)
const error = ref(''), candidateError = ref('')
let version = 0, candidateVersion = 0

async function loadCandidates() {
  const current = ++candidateVersion, id = props.product?.id
  candidates.value = []; candidateError.value = ''
  if (!visible.value || !id) return
  try {
    const rows = await productLinkCandidates(id)
    if (current === candidateVersion) {
      candidates.value = rows
      if (rows.length === 1 && !targetId.value) choose(rows[0])
    }
  }
  catch { if (current === candidateVersion) candidateError.value = '相似商品读取失败，仍可按名称或编码搜索' }
}

watch([visible, () => props.product?.id], () => {
  ++version
  targetId.value = null
  selected.value = null
  keepId.value = null
  mergeHistory.value = false
  preview.value = null
  error.value = ''
  loading.value = false
  loadCandidates()
})

async function review() {
  const current = ++version, sourceId = props.product?.id, target = targetId.value
  preview.value = null; error.value = ''; loading.value = false
  if (!visible.value || !sourceId || !target) return
  if (sourceId === target) { error.value = '请选择另一个重复商品，不能关联自身'; return }
  loading.value = true
  try {
    const data = await previewProductLink(sourceId, target, {
      mergeHistory: mergeHistory.value,
      keepId: keepId.value,
    })
    if (current === version) {
      preview.value = data
      if (keepId.value == null) {
        keepId.value = data.target.id ?? null
      }
    }
  }
  catch (e) {
    if (current === version) error.value = e instanceof Error ? e.message : '读取关联影响失败，请重试'
  }
  finally {
    if (current === version) loading.value = false
  }
}

watch(targetId, () => {
  keepId.value = null
  mergeHistory.value = false
  void review()
})

function choose(product: Product) {
  selected.value = product
  targetId.value = product.id!
}

const keepOptions = computed(() => {
  const p = preview.value
  if (!p) return []
  return [p.target, p.source]
    .filter((x): x is Product => !!x?.id)
    .sort((a, b) => (a.id ?? 0) - (b.id ?? 0))
})

const canEnableHistoryMerge = computed(() => {
  const p = preview.value
  return !!p && (!!p.hasHistoryData || (p.historyItems?.length ?? 0) > 0)
})

async function confirm() {
  const p = preview.value
  if (saving.value || loading.value || !p?.executable || p.requestedSourceId !== props.product?.id || p.requestedTargetId !== targetId.value) return
  saving.value = true; error.value = ''
  try {
    await linkExistingProduct(p.requestedSourceId, p.requestedTargetId, p.token, {
      mergeHistory: mergeHistory.value,
      keepId: keepId.value,
    })
    ElMessage.success(
      mergeHistory.value
        ? `已完成有账合并并重算加权成本，统一使用 ${p.target.skuCode}`
        : `已同步关联，统一使用 ${p.target.skuCode}`,
    )
    visible.value = false; emit('linked')
  } catch (e) {
    error.value = e instanceof Error ? e.message : '关联未完成，请重新核对'
    preview.value = null
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <el-dialog v-model="visible" title="相同商品 · 统一编码" width="min(760px, 94vw)" :close-on-click-modal="false" :close-on-press-escape="!saving" :show-close="!saving">
    <div class="source"><span class="mini">当前商品</span><b>{{ product?.skuCode }} · {{ product?.productName }}</b></div>
    <p>选择另一个相同商品，你可以自由选择要保留哪一个主编码；如果两个商品都已有采购入库或库存流水，可勾选「有账商品合并」一并迁移并自动重算成本。</p>
    <p v-if="candidateError" class="mini">{{ candidateError }}</p>
    <div v-if="candidates.length" class="candidates">
      <span class="mini">可能是同一商品</span>
      <el-button v-for="item in candidates" :key="item.id" :type="targetId === item.id ? 'primary' : 'default'" plain :disabled="saving" @click="choose(item)">{{ item.skuCode }} · {{ item.productName }}</el-button>
    </div>
    <label class="target-label">需要一起统一编码的商品</label>
    <div :inert="saving || undefined"><ProductSelect v-if="visible" v-model="targetId" :initial-product="selected" lazy placeholder="搜索另一个商品名称、编码或条码" /></div>

    <div v-if="keepOptions.length === 2" class="keep-picker">
      <span class="keep-label">保留哪个主编码？</span>
      <el-radio-group v-model="keepId" :disabled="saving || loading" size="small" @change="review">
        <el-radio-button v-for="opt in keepOptions" :key="opt.id" :value="opt.id">
          保留 {{ opt.skuCode }} · {{ opt.productName }}
        </el-radio-button>
      </el-radio-group>
    </div>

    <div v-loading="loading" class="impact">
      <el-alert v-if="error" :title="error" type="error" :closable="false" />
      <el-button v-if="error && targetId" :disabled="saving" style="margin-top: 8px" @click="review">重新核对</el-button>

      <template v-if="preview">
        <div v-if="canEnableHistoryMerge" class="merge-toggle-box">
          <el-checkbox v-model="mergeHistory" :disabled="saving || loading" @change="review">
            <b>有账商品合并</b>：连同历史单据、库存流水与已关联子口味一并迁移到保留商品（合并后自动重算加权成本）
          </el-checkbox>
          <ul v-if="preview.historyItems?.length" class="history-list">
            <li v-for="line in preview.historyItems" :key="line">{{ line }}</li>
          </ul>
        </div>

        <el-alert v-if="!preview.executable" type="warning" title="这两份档案仍需核对" :closable="false" show-icon>
          <p v-for="reason in preview.blockers" :key="reason">{{ reason }}</p>
        </el-alert>

        <el-alert v-if="preview.autoClean?.length" type="info" title="归并时会自动处理这些记录" :closable="false" show-icon style="margin-top: 8px">
          <p v-for="item in preview.autoClean" :key="item">{{ item }}</p>
        </el-alert>

        <template v-if="preview.executable">
          <div class="summary" style="margin-top: 8px">
            <strong>统一使用 {{ preview.target.skuCode }} · {{ preview.target.productName }}</strong>
            <p>{{ preview.directionReason }}</p>
            <p><b>{{ preview.source.skuCode }} · {{ preview.source.productName }}</b> → {{ preview.target.skuCode }}</p>
            <p>同步关联 {{ preview.salesCount }} 笔销售、{{ Number(preview.salesQty) }} 件，金额 ¥{{ Number(preview.salesAmount).toFixed(2) }}。原销售名称、数量和金额保留。</p>
            <p v-if="mergeHistory && preview.historyItems?.length">
              将同步迁移以上历史单据/流水/子口味到 <b>{{ preview.target.skuCode }}</b>，重算流水结存与移动加权成本，总库存金额与总销售额保持一致。
            </p>
            <p v-else>单位、箱规和价格沿用保留的原商品，原库存不重复增加。以后销售和采购导入这两个名称或编码，都对应同一个商品。</p>
          </div>
        </template>
      </template>
    </div>

    <template #footer>
      <el-button :disabled="saving" @click="visible = false">取消</el-button>
      <el-button type="primary" :loading="saving" :disabled="loading || !preview?.executable" @click="confirm">
        {{ mergeHistory ? '确认合并并重算成本' : '确认同一商品并统一编码' }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.source,.summary { background: #edf5f1; border-radius: 8px; padding: 12px 14px; }
.source { display: flex; flex-direction: column; gap: 6px; }
.candidates { display: flex; flex-direction: column; align-items: flex-start; gap: 8px; margin: 14px 0; }
.candidates .el-button { margin-left: 0; max-width: 100%; height: auto; white-space: normal; padding: 9px 12px; text-align: left; }
.target-label { display: block; margin: 16px 0 8px; font-weight: 600; }
.keep-picker { margin-top: 14px; display: flex; flex-direction: column; gap: 8px; }
.keep-label { font-size: 13px; font-weight: 600; color: var(--ink); }
.keep-picker :deep(.el-radio-group) { display: flex; flex-wrap: wrap; gap: 8px; }
.keep-picker :deep(.el-radio-button__inner) { border-radius: 6px !important; border-left: 1px solid var(--el-border-color); }
.merge-toggle-box {
  margin-bottom: 10px;
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid #f0d5a3;
  background: #fdf6e7;
}
.history-list {
  margin: 6px 0 0 22px;
  padding: 0;
  font-size: 12.5px;
  color: #7c5816;
  line-height: 1.7;
}
.impact { margin-top: 16px; min-height: 32px; }
.summary p { margin: 10px 0 0; line-height: 1.65; }
</style>
