<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import type { EvidenceItem } from '@/api/ai'
import LlmTransparencyBadge from './LlmTransparencyBadge.vue'
import MockBadge from './MockBadge.vue'

/**
 * 统一三层下钻抽屉 (drilldown-protocol):
 * - L1 结论头 + 数据截至时间水印;
 * - L2 判据行列表(全部直读同源 evidenceMap, 零前端重算);
 * - L3 每行展开五联物证(原始数据表 / 来源与截至时间 / 实参公式 / 站内深链 / 🔬 AI 透明四件套)。
 */
const props = defineProps<{
  visible: boolean
  title: string
  question?: string
  dataAsOf?: string | null
  logicNote?: string | null
  evidenceList: EvidenceItem[]
  llmCallId?: number | null
  model?: string | null
}>()

const emit = defineEmits<{
  (e: 'update:visible', val: boolean): void
}>()

const router = useRouter()
const expandedKeys = ref<string[]>([])

const drawerSize = computed(() => (typeof window !== 'undefined' && window.innerWidth < 640 ? '94%' : '540px'))

function toggleKey(key: string) {
  const idx = expandedKeys.value.indexOf(key)
  if (idx >= 0) expandedKeys.value.splice(idx, 1)
  else expandedKeys.value.push(key)
}

function goLink(link?: string) {
  if (!link) return
  emit('update:visible', false)
  router.push(link)
}

function rawCols(rows?: Array<Record<string, unknown>>): string[] {
  if (!rows || !rows.length) return []
  return Object.keys(rows[0])
}
</script>

<template>
  <el-drawer
    :model-value="props.visible"
    :title="`🔍 ${props.title} · 论证与物证下钻`"
    :size="drawerSize"
    append-to-body
    @update:model-value="(v: boolean) => emit('update:visible', v)"
  >
    <div class="dd-head">
      <div v-if="props.question" class="dd-q">{{ props.question }}</div>
      <div class="dd-meta">
        <span class="chip c-gray">数据截至: {{ props.dataAsOf || '时间未记录' }}</span>
        <MockBadge v-if="props.model" :mode="props.model" />
        <LlmTransparencyBadge v-if="props.llmCallId" :call-id="props.llmCallId" size="mini" />
      </div>
      <p v-if="props.logicNote" class="mini" style="margin: 6px 0 0">{{ props.logicNote }}</p>
    </div>

    <!-- L2 论证列表 -->
    <div v-if="props.evidenceList.length" class="dd-list">
      <div v-for="ev in props.evidenceList" :key="ev.key" class="dd-item">
        <div class="dd-row" @click="toggleKey(ev.key)">
          <div class="dd-row-main">
            <b>{{ ev.label }}</b>
            <span v-if="ev.verdict" class="mini" style="margin-left: 6px">· {{ ev.verdict }}</span>
          </div>
          <div class="dd-row-right">
            <b class="num">{{ ev.value }}</b>
            <span class="dd-arrow">{{ expandedKeys.includes(ev.key) ? '▾' : '▸' }}</span>
          </div>
        </div>

        <!-- L3 五联物证 -->
        <div v-if="expandedKeys.includes(ev.key)" class="dd-l3">
          <div class="dd-l3-line">
            <span class="dd-tag">来源与时间</span>
            <span>{{ ev.source || '系统确定性口径' }} · 截至 {{ ev.asOf || props.dataAsOf || '时间未记录' }}</span>
          </div>
          <div v-if="ev.formula" class="dd-l3-line">
            <span class="dd-tag">实参公式</span>
            <code class="dd-code">{{ ev.formula }}</code>
          </div>
          <div v-if="ev.rawRows && ev.rawRows.length" class="dd-l3-table">
            <el-table :data="ev.rawRows" size="small" border max-height="180">
              <el-table-column
                v-for="col in rawCols(ev.rawRows)"
                :key="col"
                :prop="col"
                :label="col"
                min-width="90"
                show-overflow-tooltip
              />
            </el-table>
          </div>
          <div v-if="ev.deepLink" class="dd-l3-line">
            <span class="dd-tag">站内直达</span>
            <el-button link type="primary" size="small" @click="goLink(ev.deepLink)">
              打开对应台账 / 明细页 →
            </el-button>
          </div>
        </div>
      </div>
    </div>
    <el-empty v-else description="当前角色或周期暂无可展示证据项" :image-size="60" />
  </el-drawer>
</template>

<style scoped>
.dd-head {
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 8px;
  padding: 10px 12px;
  margin-bottom: 12px;
}
.dd-q {
  font-size: 13.5px;
  font-weight: 600;
  margin-bottom: 6px;
}
.dd-meta {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.dd-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.dd-item {
  border: 1px solid #e2e8f0;
  border-radius: 8px;
  overflow: hidden;
}
.dd-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  padding: 10px 12px;
  cursor: pointer;
  background: #fff;
}
.dd-row:hover {
  background: #f8fafc;
}
.dd-row-main {
  font-size: 13px;
}
.dd-row-right {
  display: flex;
  align-items: center;
  gap: 8px;
  white-space: nowrap;
}
.dd-arrow {
  color: #64748b;
  font-size: 12px;
}
.dd-l3 {
  border-top: 1px dashed #e2e8f0;
  background: #fcfcfd;
  padding: 8px 12px;
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: 12px;
}
.dd-l3-line {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
}
.dd-tag {
  background: #eef2ff;
  color: #3730a3;
  padding: 1px 6px;
  border-radius: 4px;
  font-size: 11px;
  flex-shrink: 0;
}
.dd-code {
  background: #f1f5f9;
  padding: 2px 6px;
  border-radius: 4px;
  font-family: ui-monospace, SFMono-Regular, monospace;
  font-size: 11.5px;
}
.dd-l3-table {
  margin-top: 4px;
}
</style>
