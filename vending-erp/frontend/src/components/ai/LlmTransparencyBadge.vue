<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { aiApi, type LlmTransparency } from '@/api/ai'

/**
 * 全系统唯一 AI 过程标签(全局 §4.7 + ai-first-design 铁律5/6):
 * 🔬 AI过程 → 四件套(推理过程 / 完整输出 / 确信分构成 / 原始数据) + 人工反馈反哺飞轮。
 */
const props = defineProps<{
  callId: number | null | undefined
  size?: 'small' | 'mini'
  scene?: string
}>()

const visible = ref(false)
const loading = ref(false)
const data = ref<LlmTransparency | null>(null)
const tab = ref('reasoning')
const feedbackSent = ref<string | null>(null)

function normalizeSceneKey(raw?: string | null): string {
  const s = (raw || '').trim()
  if (!s) return 'general'
  if (/^[a-z0-9_]+$/.test(s)) return s
  if (s.includes('别名')) return 'alias_auto_bind'
  if (s.includes('采购') || s.includes('拿货')) return 'purchase_ocr'
  if (s.includes('凭证') || s.includes('财务')) return 'ocr'
  if (s.includes('导入')) return 'import_fix'
  if (s.includes('查数') || s.includes('NL')) return 'nlquery'
  if (s.includes('PDCA') || s.includes('改进')) return 'pdca'
  if (s.includes('配置') || s.includes('参数') || s.includes('任务')) return 'config_assist'
  return 'explain'
}

async function open() {
  if (props.callId == null) return
  visible.value = true
  loading.value = true
  feedbackSent.value = null
  try {
    data.value = await aiApi.transparency(props.callId)
  } catch (e: unknown) {
    ElMessage.error((e as Error)?.message || '读取 AI 过程四件套失败')
  } finally {
    loading.value = false
  }
}

async function sendFeedback(actionType: 'ACCEPT' | 'OVERRIDE') {
  if (!data.value) return
  try {
    await aiApi.feedback({
      scene: normalizeSceneKey(props.scene || data.value.scene),
      llmCallId: data.value.id,
      actionType,
      reasonNote: actionType === 'ACCEPT' ? '用户确认AI过程准确' : '用户标记AI结论需纠偏',
    })
    feedbackSent.value = actionType
    ElMessage.success(actionType === 'ACCEPT' ? '已记录正向反馈' : '已记录纠偏反馈（纳入 30 天熔断观测）')
  } catch (e: unknown) {
    ElMessage.error((e as Error)?.message || '反馈记录失败')
  }
}

function pretty(json: string | null): string {
  if (!json) return '—'
  try {
    return JSON.stringify(JSON.parse(json), null, 2)
  } catch {
    return json
  }
}

const confPct = computed(() =>
  data.value?.confidence != null ? Math.round(Number(data.value.confidence) * 100) + '%' : '—',
)

const execModeBadge = computed(() => {
  const m = (data.value?.model ?? '').toLowerCase()
  const st = data.value?.callStatus ?? ''
  if (st === '降级' || m.startsWith('degraded')) return { cls: 'c-amber', text: '降级 · 规则兜底' }
  if (m === 'rule-0ms') return { cls: 'c-blue', text: '0ms 本地规则直出' }
  if (m.startsWith('mock')) return { cls: 'c-amber', text: 'Mock 占位' }
  return { cls: 'c-green', text: '本地 8200 中台' }
})

const confSource = computed(() => (data.value?.confidenceSource ?? '').toLowerCase())
const confBreakdown = computed(() => {
  if (data.value?.confidence == null) {
    return {
      tag: '暂无',
      tagType: 'info' as const,
      desc: '本次调用未产生置信分(如纯规则侦测/降级兜底),故不展示构成。',
    }
  }
  if (confSource.value === 'computed') {
    return {
      tag: '真算 · 按数据完备度/相似度',
      tagType: 'success' as const,
      desc: '本场景置信分为规则真算:= 命中/有值维度 ÷ 应有维度(或最佳候选相似度)。数据越全、匹配越准,分越高。原始取值见 ④ 原始数据。',
    }
  }
  return {
    tag: '基准置信 · 固定档',
    tagType: 'warning' as const,
    desc: '本场景置信分为基准置信(固定档):按结论类型给定保守基准,不随本次数据逐次真算。原始输入取值见 ④ 原始数据。',
  }
})
</script>

<template>
  <span v-if="props.callId != null">
    <button class="llm-badge" :class="{ mini: props.size === 'mini' }" @click.stop="open">
      🔬 AI过程
    </button>
    <el-dialog v-model="visible" title="🔬 AI 过程透明(四件套)" width="min(660px, 94vw)" append-to-body>
      <div v-loading="loading">
        <div v-if="data" class="llm-head">
          <span class="chip" :class="execModeBadge.cls">{{ execModeBadge.text }}</span>
          <span class="chip c-blue">模型 {{ data.model }}</span>
          <span class="chip c-gray">{{ data.scene }}</span>
          <span class="chip" :class="data.callStatus === '降级' ? 'c-amber' : 'c-green'">
            {{ data.callStatus }}
          </span>
          <span v-if="data.cacheHit" class="chip c-gray">当日缓存命中</span>
          <span v-if="data.confidence != null" class="chip c-blue">
            确信 {{ Math.round(Number(data.confidence) * 100) }}%
          </span>
        </div>
        <el-tabs v-if="data" v-model="tab">
          <el-tab-pane label="① 推理过程" name="reasoning">
            <pre class="llm-pre">{{ data.reasoning || '—' }}</pre>
          </el-tab-pane>
          <el-tab-pane label="② 完整输出" name="output">
            <pre class="llm-pre">{{ data.outputText || '—' }}</pre>
          </el-tab-pane>
          <el-tab-pane label="③ 确信分构成" name="conf">
            <div class="conf-head">
              <span class="conf-num">{{ confPct }}</span>
              <el-tag :type="confBreakdown.tagType" size="small" effect="plain">{{ confBreakdown.tag }}</el-tag>
            </div>
            <p class="conf-desc">{{ confBreakdown.desc }}</p>
            <p class="mini" style="color: var(--ink-2, #7a6a48)">
              说明:数字全部由确定性后端规则引擎算出,本地 8200 AI 中台只负责识单与人话解读,绝不参与算账与过账。
            </p>
          </el-tab-pane>
          <el-tab-pane label="④ 原始数据" name="raw">
            <pre class="llm-pre">{{ pretty(data.inputDigest) }}</pre>
            <p class="mini num" style="margin-top: 8px">
              tokens {{ data.cost.tokensIn ?? 0 }}/{{ data.cost.tokensOut ?? 0 }} ·
              {{ data.cost.durationMs ?? 0 }}ms · 指纹 {{ data.promptFingerprint || '—' }}
            </p>
          </el-tab-pane>
        </el-tabs>
        <div v-if="data" class="fb-bar">
          <span class="mini">反哺校准：</span>
          <el-button
            size="small"
            :type="feedbackSent === 'ACCEPT' ? 'success' : 'default'"
            :disabled="!!feedbackSent"
            @click="sendFeedback('ACCEPT')"
          >
            👍 准确有用
          </el-button>
          <el-button
            size="small"
            :type="feedbackSent === 'OVERRIDE' ? 'warning' : 'default'"
            :disabled="!!feedbackSent"
            @click="sendFeedback('OVERRIDE')"
          >
            👎 需纠偏(记推翻)
          </el-button>
        </div>
      </div>
    </el-dialog>
  </span>
</template>

<style scoped>
.llm-badge {
  border: 1px solid var(--border, #d9c8a8);
  background: transparent;
  color: var(--ink-2, #7a6a48);
  border-radius: 10px;
  padding: 1px 8px;
  font-size: 12px;
  cursor: pointer;
  line-height: 1.6;
}
.llm-badge:hover {
  background: rgba(0, 0, 0, 0.03);
}
.llm-badge.mini {
  font-size: 11px;
  padding: 0 6px;
}
.llm-head {
  margin-bottom: 10px;
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}
.conf-head {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 8px;
}
.conf-num {
  font-size: 26px;
  font-weight: 700;
  font-family: var(--num);
  color: var(--green, #2f6f4f);
}
.conf-desc {
  font-size: 13px;
  line-height: 1.7;
  color: var(--ink, #2c3e50);
  margin: 0 0 8px;
}
.llm-pre {
  white-space: pre-wrap;
  word-break: break-word;
  font-size: 12px;
  line-height: 1.6;
  background: rgba(0, 0, 0, 0.03);
  padding: 10px;
  border-radius: 6px;
  max-height: 340px;
  overflow: auto;
  margin: 0;
}
.fb-bar {
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px dashed var(--border, #e5dcc6);
  display: flex;
  align-items: center;
  gap: 8px;
}
</style>
