<script setup lang="ts">
import { computed } from 'vue'

/**
 * 全站统一 AI 执行态诚实徽标(铁律6 降级态透明):
 * 区分四种真实状态:
 * - degraded: 8200 中台不可达/超时/校验回退 → 橙色「降级 · 本地规则兜底」
 * - rule: 0ms 纯确定性规则直出 → 蓝色「规则直出 · 0ms」
 * - mock: 开发未配中台占位 → 警告色「🧪 MOCK · 未接真AI」
 * - online: 本地 8200 真中台成功 → 自动隐藏(不制造视觉噪音)
 */
const props = defineProps<{
  mock?: boolean | null
  degraded?: boolean | null
  source?: string | null
  model?: string | null
  mode?: string | null
  text?: string | null
}>()

const badge = computed(() => {
  const m = (props.model ?? '').toLowerCase()
  const md = (props.mode ?? '').toLowerCase()
  const src = (props.source ?? '').toLowerCase()

  if (props.degraded === true || m.startsWith('degraded') || md.startsWith('degraded') || src.startsWith('degraded') || md.includes('fallback') || md.includes('降级') || src === 'rule_fallback') {
    return {
      type: 'warning' as const,
      effect: 'plain' as const,
      label: '🟠 降级 · 规则兜底',
      tip: '本地 8200 AI 中台暂不可达或输出未过校验，已自动切回 0ms 确定性规则版，数字 100% 同源可用。',
    }
  }
  if (m === 'rule-0ms' || src === 'rule-0ms' || md === 'rule-0ms') {
    return {
      type: 'info' as const,
      effect: 'plain' as const,
      label: '🔵 规则直出 · 0ms',
      tip: '由本地确定性规则引擎 0ms 直出，不触发外部模型调用。',
    }
  }
  if (
    props.mock === true
    || src === 'mock'
    || m.startsWith('mock')
    || md.includes('mock')
    || (props.text != null && props.text.includes('[MOCK]'))
  ) {
    return {
      type: 'warning' as const,
      effect: 'dark' as const,
      label: '🧪 MOCK · 未接真AI',
      tip: '尚未配置本地 8200 中台(AI_HUB_URL/AI_HUB_KEY)，当前为开发期规则占位话术；配好中台后自动切真模型。',
    }
  }
  return null
})
</script>

<template>
  <el-tag
    v-if="badge"
    :type="badge.type"
    size="small"
    :effect="badge.effect"
    class="mock-badge"
    round
    :title="badge.tip"
  >
    {{ badge.label }}
  </el-tag>
</template>

<style scoped>
.mock-badge {
  font-weight: 700;
  letter-spacing: 0.2px;
  cursor: help;
  vertical-align: middle;
}
</style>
