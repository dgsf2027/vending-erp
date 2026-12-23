<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  confirmAliasPending,
  ignoreAliasPending,
  pageAliasPending,
  revokeAutoAliasPending,
  type AliasPending,
} from '@/api/basedata'
import ProductSelect from './ProductSelect.vue'
import LlmTransparencyBadge from '@/components/ai/LlmTransparencyBadge.vue'
import MockBadge from '@/components/ai/MockBadge.vue'
import { aiApi, type AiPolicyRow } from '@/api/ai'

const props = defineProps<{ visible: boolean }>()

const emit = defineEmits<{
  (e: 'update:visible', value: boolean): void
  (e: 'changed'): void
}>()

const rows = ref<AliasPending[]>([])
const loading = ref(false)
const suggesting = ref(false)
const batching = ref(false)
const chosen = ref<Record<number, number | null>>({})
const suggestMode = ref<string | null>(null)
const aliasPolicy = ref<AiPolicyRow | null>(null)
const statusFilter = ref<'待绑定' | '已绑定'>('待绑定')
const drawerSize = computed(() => (typeof window !== 'undefined' && window.innerWidth < 768 ? '95%' : '720px'))

const highConfBarcodeRows = computed(() =>
  rows.value.filter(
    (r) => !!r.aliasBarcode && r.aiConfidence != null && Number(r.aiConfidence) >= 0.9 && chosen.value[r.id],
  ),
)

async function load() {
  loading.value = true
  try {
    const [page, policies] = await Promise.all([
      pageAliasPending({ current: 1, size: 50, pendingStatus: statusFilter.value }),
      aiApi.policies().catch(() => [] as AiPolicyRow[]),
    ])
    rows.value = page.records
    const map: Record<number, number | null> = {}
    for (const r of page.records) map[r.id] = r.suggestProductId ?? null
    chosen.value = map
    aliasPolicy.value = policies.find((p) => p.scene === 'alias_auto_bind') ?? null
  } finally {
    loading.value = false
  }
}

async function genSuggest() {
  suggesting.value = true
  try {
    const s = await aiApi.aliasSuggest()
    suggestMode.value = s.mode != null ? String(s.mode) : null
    const extra = s.autoBound ? ` · T0自动归集 ${s.autoBound} 条` : s.shadowEligible ? ` · 试运行候选 ${s.shadowEligible} 条` : ''
    ElMessage.success(`已生成建议:命中 ${s.suggested ?? 0} 条 · 无匹配 ${s.noMatch ?? 0} 条${extra}`)
    await load()
    if (s.autoBound) emit('changed')
  } finally {
    suggesting.value = false
  }
}

watch(
  () => props.visible,
  (show) => {
    if (show) load()
  },
)

async function confirm(row: AliasPending) {
  const productId = chosen.value[row.id]
  if (!productId) {
    ElMessage.warning('先选要绑到哪个商品')
    return
  }
  await confirmAliasPending(row.id, productId)
  if (row.suggestProductId != null) {
    const overridden = row.suggestProductId !== productId
    aiApi.feedback({
      scene: 'alias_auto_bind',
      llmCallId: row.llmCallId ?? null,
      refType: 'alias_pending',
      refId: String(row.id),
      actionType: overridden ? 'OVERRIDE' : 'ACCEPT',
      beforeValue: String(row.suggestProductId),
      afterValue: String(productId),
      reasonNote: overridden ? `人工改绑 ${row.aliasName}` : undefined,
    }).catch(() => {})
  }
  ElMessage.success(`「${row.aliasName}」已绑定`)
  await load()
  emit('changed')
}

async function confirmHighConfidenceBatch() {
  const targets = highConfBarcodeRows.value
  if (!targets.length) return
  await ElMessageBox.confirm(
    `一键确认 ${targets.length} 条「条码精确且置信 ≥90%」的高置信别名？（无条码项不包含在批量中，保持人工复核）`,
    '批量确认高置信别名',
    { type: 'info' },
  )
  batching.value = true
  try {
    for (const r of targets) {
      const pid = chosen.value[r.id]
      if (pid) await confirmAliasPending(r.id, pid)
    }
    ElMessage.success(`已批量绑定 ${targets.length} 条高置信别名`)
    await load()
    emit('changed')
  } finally {
    batching.value = false
  }
}

async function ignore(row: AliasPending) {
  await ElMessageBox.confirm(`忽略「${row.aliasName}」?之后不再提醒。`, '确认忽略', {
    type: 'warning',
  })
  await ignoreAliasPending(row.id)
  await load()
  emit('changed')
}

async function revokeAuto(row: AliasPending) {
  try {
    await ElMessageBox.confirm(
      `确认在 24h 窗口内撤销「${row.aliasName}」的 AI-T0 自动归集并记入推翻反哺？`,
      '撤销 24h AI 自动归集',
      { type: 'warning' },
    )
    await revokeAutoAliasPending(row.id)
    ElMessage.success(`已撤销「${row.aliasName}」的自动归集并恢复待绑定队列`)
    await load()
    emit('changed')
  } catch (e: unknown) {
    if (e !== 'cancel' && (e as { message?: string })?.message) {
      ElMessage.error((e as Error).message)
    }
  }
}
</script>

<template>
  <el-drawer
    :model-value="props.visible"
    title="⚠️ 待绑别名队列(不绑毛利算不准)"
    :size="drawerSize"
    @update:model-value="(v: boolean) => emit('update:visible', v)"
  >
    <p class="mini" style="margin-top: 0">
      导入出货明细遇到不认识的「后台编号+条码」会进这里;<b>系统给建议,你只点确认</b>。无条码项强制人工核对（T3 硬停），严禁按纯名称自动归集。
    </p>
    <div class="flex items-center gap-8px flex-wrap" style="margin-bottom: 8px">
      <el-radio-group v-model="statusFilter" size="small" @change="load">
        <el-radio-button value="待绑定">待绑定</el-radio-button>
        <el-radio-button value="已绑定">已绑定(24h撤销)</el-radio-button>
      </el-radio-group>
      <el-button v-if="statusFilter === '待绑定'" size="small" type="primary" plain :loading="suggesting" @click="genSuggest">
        🤖 生成归集建议
      </el-button>
      <el-button
        v-if="statusFilter === '待绑定' && highConfBarcodeRows.length"
        size="small"
        type="success"
        plain
        :loading="batching"
        @click="confirmHighConfidenceBatch"
      >
        🟢 批量确认高置信条码项 ({{ highConfBarcodeRows.length }})
      </el-button>
      <span v-if="aliasPolicy" class="chip c-gray">
        T0自动归集: {{ aliasPolicy.rolloutMode }}
      </span>
      <MockBadge :mode="suggestMode" />
    </div>
    <el-table :data="rows" v-loading="loading" size="small">
      <el-table-column label="后台商品" min-width="200">
        <template #default="{ row }">
          <b>{{ row.aliasName }}</b>
          <div class="mini num">{{ row.aliasCode || '—' }} · {{ row.aliasBarcode || '无条码' }}</div>
          <span class="chip c-gray">出现 {{ row.hitCount }} 次</span>
          <span v-if="!row.aliasBarcode" class="chip c-amber" style="margin-left: 4px">
            🔒 无条码·需人工核对
          </span>
          <span
            v-if="row.aiConfidence != null"
            class="chip"
            :class="Number(row.aiConfidence) >= 0.9 ? 'c-green' : 'c-amber'"
            style="margin-left: 4px"
          >
            {{ Number(row.aiConfidence) >= 0.9 ? '🟢高置信' : '🟡待核对' }} {{ Math.round(Number(row.aiConfidence) * 100) }}%
          </span>
          <LlmTransparencyBadge v-if="row.llmCallId != null" :call-id="row.llmCallId" scene="alias_auto_bind" size="mini" />
        </template>
      </el-table-column>
      <el-table-column label="绑到商品" min-width="200">
        <template #default="{ row }">
          <ProductSelect v-model="chosen[row.id]" />
        </template>
      </el-table-column>
      <el-table-column label="操作" width="150">
        <template #default="{ row }">
          <template v-if="statusFilter === '待绑定'">
            <el-button type="primary" size="small" @click="confirm(row)">绑定 →</el-button>
            <el-button link size="small" @click="ignore(row)">忽略</el-button>
          </template>
          <template v-else>
            <el-button type="warning" plain size="small" @click="revokeAuto(row)">↩ 24h撤销</el-button>
          </template>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty description="队列空了,别名都归集好了 ✓" :image-size="60" />
      </template>
    </el-table>
  </el-drawer>
</template>
