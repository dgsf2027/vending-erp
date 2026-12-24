<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { aiApi, type EntityCheckupResp, type EvidenceItem } from '@/api/ai'
import LlmTransparencyBadge from './LlmTransparencyBadge.vue'
import MockBadge from './MockBadge.vue'
import VendDrillDownDrawer from './VendDrillDownDrawer.vue'

/**
 * P2-1 通用实体 AI 体检/参谋卡(货/机+选品#8/人/供应商议价#10):
 * - 统一 L1 -> L2 -> L3 下钻抽屉 + 🔬 透明四件套 + 样本不足橙标 + 24h幂等 + 0ms兜底;
 * - 议价参谋支持一键复制微信沟通话术。
 */
const props = defineProps<{
  kind: 'product' | 'machine' | 'staff' | 'supplier'
  entityId: number | string
}>()

const router = useRouter()
const loading = ref(false)
const forbiddenMsg = ref<string | null>(null)
const data = ref<EntityCheckupResp | null>(null)
const drillVisible = ref(false)

const evidenceList = computed<EvidenceItem[]>(() =>
  data.value ? Object.values(data.value.evidenceMap ?? {}) : [],
)

async function load(force = false) {
  if (!props.entityId) return
  loading.value = true
  forbiddenMsg.value = null
  try {
    if (props.kind === 'product') data.value = await aiApi.checkupProduct(Number(props.entityId), force)
    else if (props.kind === 'machine') data.value = await aiApi.checkupMachine(Number(props.entityId), force)
    else if (props.kind === 'staff') data.value = await aiApi.checkupStaff(String(props.entityId), force)
    else data.value = await aiApi.bargainSupplier(Number(props.entityId), force)
  } catch (e: unknown) {
    data.value = null
    const msg = e instanceof Error ? e.message : ''
    if (msg.includes('无权') || msg.includes('仅限')) {
      forbiddenMsg.value = msg
    }
  } finally {
    loading.value = false
  }
}

watch(() => [props.kind, props.entityId], () => load(false), { immediate: true })

async function copyWechat() {
  if (!data.value?.wechatScript) return
  try {
    await navigator.clipboard.writeText(data.value.wechatScript)
    ElMessage.success('议价话术已复制到剪贴板，可直接粘贴发微信')
  } catch {
    ElMessage.info(data.value.wechatScript)
  }
}

function feedback(good: boolean) {
  if (!data.value) return
  aiApi.feedback({
    scene: props.kind === 'supplier' ? 'bargain' : props.kind === 'machine' ? 'pick' : 'checkup',
    llmCallId: data.value.llmCallId ?? null,
    refType: props.kind,
    refId: String(props.entityId),
    actionType: good ? 'ACCEPT' : 'OVERRIDE',
  }).catch(() => {})
  ElMessage.success(good ? '已记录反馈：有帮助' : '已记录反馈，将用于持续优化')
}
</script>

<template>
  <div class="ledger-card checkup-card" :data-block="`ai-checkup-${props.kind}`" v-loading="loading">
    <div class="flex items-center justify-between flex-wrap gap-6px" style="margin-bottom: 8px">
      <div class="flex items-center gap-6px flex-wrap">
        <b>{{ data?.title || (props.kind === 'supplier' ? '🤝 #10 供应商议价参谋' : '🩺 30 秒 AI 体检') }}</b>
        <span v-if="data?.sampleLow" class="chip c-amber">⚠️ 样本偏少</span>
        <MockBadge v-if="data" :mode="data.model" />
        <LlmTransparencyBadge v-if="data?.llmCallId" :call-id="data.llmCallId" size="mini" />
      </div>
      <div v-if="data" class="flex items-center gap-6px">
        <el-button link size="small" @click="feedback(true)">👍 采纳</el-button>
        <el-button link size="small" @click="feedback(false)">👎 不合适</el-button>
        <el-button link type="primary" size="small" @click="drillVisible = true">下钻证据 ›</el-button>
        <el-button link size="small" @click="load(true)">刷新</el-button>
      </div>
    </div>

    <el-alert
      v-if="forbiddenMsg"
      type="info"
      :closable="false"
      :title="forbiddenMsg"
    />

    <template v-else-if="data">
      <div v-if="data.sampleWarning" class="mini" style="color: #b45309; margin-bottom: 6px">
        🟡 {{ data.sampleWarning }}
      </div>
      <div v-if="data.conclusions?.length" class="flex flex-col gap-6px">
        <div v-for="(c, i) in data.conclusions" :key="i" class="flex items-center justify-between flex-wrap gap-6px text-13px">
          <span>{{ c.kind === 'blocker' ? '🔴' : c.kind === 'action' ? '🟡' : '🟢' }} <b>{{ c.title }}</b>：{{ c.summary }}</span>
          <el-button v-if="c.actionLink" link type="primary" size="small" @click="router.push(c.actionLink)">
            {{ c.actionLabel || '前往 →' }}
          </el-button>
        </div>
      </div>
      <div v-if="data.wechatScript" class="wechat-box">
        <div class="mini" style="margin-bottom: 4px; color: #166534"><b>💬 微信议价参考话术</b></div>
        <div class="text-13px" style="line-height: 1.6">{{ data.wechatScript }}</div>
        <el-button size="small" type="success" plain style="margin-top: 6px" @click="copyWechat">
          📋 一键复制发微信
        </el-button>
      </div>
    </template>

    <VendDrillDownDrawer
      v-model:visible="drillVisible"
      :title="data?.title || 'AI 体检证据'"
      :question="data?.summary"
      :data-as-of="data?.dataAsOf"
      logic-note="全部指标与本页主数据同源，严格按当前角色过滤财务敏感证据，绝不自动改货道或商品状态。"
      :evidence-list="evidenceList"
      :llm-call-id="data?.llmCallId"
      :model="data?.model"
    />
  </div>
</template>

<style scoped>
.checkup-card {
  margin-bottom: 14px;
}
.wechat-box {
  margin-top: 10px;
  padding: 8px 10px;
  background: #f0fdf4;
  border: 1px dashed #86efac;
  border-radius: 8px;
}
</style>
