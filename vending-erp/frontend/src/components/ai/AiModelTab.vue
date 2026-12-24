<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { aiApi, type AiHealthStatus, type AiModelRow, type AiPolicyRow } from '@/api/ai'

/**
 * 设置中心「AI 中台与治理」Tab(ai-hub §4.28 + 铁律4/6):
 * ① 本地 8200 中台实时探活与安全护栏状态(脱敏/防注入/降级);
 * ② 场景放权策略(OFF/SHADOW/ENABLED)与 30 天自动熔断观测;
 * ③ 各接入点模型路由配置。
 */
const rows = ref<AiModelRow[]>([])
const health = ref<AiHealthStatus | null>(null)
const policies = ref<AiPolicyRow[]>([])
const loading = ref(false)
const probing = ref(false)
const editing = ref<Record<string, string>>({})

async function load(forceProbe = false) {
  loading.value = true
  try {
    const [m, h, p] = await Promise.all([
      aiApi.models(),
      aiApi.health(forceProbe),
      aiApi.policies(),
    ])
    rows.value = m
    health.value = h
    policies.value = p
    const map: Record<string, string> = {}
    for (const r of rows.value) map[r.key] = r.configuredModel ?? ''
    editing.value = map
  } finally {
    loading.value = false
  }
}

async function reprobe() {
  probing.value = true
  try {
    health.value = await aiApi.health(true)
    ElMessage.success('已刷新本地 8200 AI 中台状态')
  } finally {
    probing.value = false
  }
}

async function save(row: AiModelRow) {
  await aiApi.setModel(row.key, editing.value[row.key] ?? '')
  ElMessage.success(`「${row.label}」模型已更新`)
  await load(false)
}

async function changePolicy(p: AiPolicyRow, mode: 'OFF' | 'SHADOW' | 'ENABLED') {
  await aiApi.updatePolicy(p.scene, mode)
  ElMessage.success(`场景「${p.scene}」放权档位已更新为 ${mode}`)
  await load(false)
}

const phaseLabel = (p: number) => (p === 1 ? '一期' : p === 2 ? '二期' : '三期')

onMounted(() => load(false))
</script>

<template>
  <div>
    <!-- 本地 8200 中台连通状态与安全护栏条 -->
    <div class="hub-card" data-block="ai-hub-health">
      <div class="hub-top">
        <div>
          <b>⚡ 本地 8200 AI 中台（统一入口 · 禁止直连模型厂）</b>
          <span
            v-if="health"
            class="chip"
            :class="health.status === 'online' ? 'c-green' : health.status === 'degraded' ? 'c-amber' : 'c-gray'"
            style="margin-left: 8px"
          >
            {{ health.status === 'online' ? '🟢 8200 在线' : health.status === 'degraded' ? '🟠 已降级(规则兜底)' : '⚪ 未配置(Mock/规则)' }}
          </span>
        </div>
        <el-button size="small" :loading="probing" @click="reprobe">刷新探活</el-button>
      </div>
      <p v-if="health" class="mini" style="margin: 6px 0 0">
        {{ health.message }}
        <template v-if="health.hubUrl"> · 中台地址 <code class="num">{{ health.hubUrl }}</code></template>
        · 探活时间 <span class="num">{{ health.checkedAt }}</span>
        · 已接线 <b class="num">{{ health.wiredSceneCount }}/{{ health.totalSceneCount }}</b> 个接入点
      </p>
      <div class="guard-chips">
        <span class="chip c-green">✓ 出站 PII 脱敏开启</span>
        <span class="chip c-green">✓ 防提示词注入隔离开启</span>
        <span class="chip c-green">✓ 0ms 规则双轨优雅降级</span>
        <span class="chip c-blue">ENV 标准：AI_HUB_URL / AI_HUB_KEY</span>
      </div>
    </div>

    <!-- 分级放权与 30 天熔断策略 -->
    <div v-if="policies.length" class="policy-box" data-block="ai-policy-table">
      <h4 style="margin: 0 0 8px">🛡️ T0 分级放权与 30 天自动熔断（默认关闭 · 仅老板可切换）</h4>
      <el-table :data="policies" size="small">
        <el-table-column label="受控场景" prop="scene" width="160" />
        <el-table-column label="当前档位" width="120">
          <template #default="{ row }">
            <span
              class="chip"
              :class="row.rolloutMode === 'ENABLED' ? 'c-green' : row.rolloutMode === 'SHADOW' ? 'c-blue' : 'c-gray'"
            >
              {{ row.rolloutMode }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="30天样本 / 推翻撤销率" min-width="180">
          <template #default="{ row }">
            <span class="num">
              {{ row.stats30d?.total ?? 0 }} 条 ·
              {{ ((Number(row.stats30d?.overrideOrRevokeRate ?? 0)) * 100).toFixed(1) }}%
            </span>
            <span class="mini">（阈值 &gt;{{ (Number(row.circuitBreakerRate) * 100).toFixed(0) }}% 且 ≥{{ row.minSamples }} 条自动熔断）</span>
            <div v-if="row.tripReason" class="mini" style="color: #b42318">{{ row.tripReason }}</div>
          </template>
        </el-table-column>
        <el-table-column label="切档（仅老板）" width="230">
          <template #default="{ row }">
            <el-button-group size="small">
              <el-button :type="row.rolloutMode === 'OFF' ? 'primary' : 'default'" @click="changePolicy(row, 'OFF')">OFF</el-button>
              <el-button :type="row.rolloutMode === 'SHADOW' ? 'primary' : 'default'" @click="changePolicy(row, 'SHADOW')">SHADOW</el-button>
              <el-button :type="row.rolloutMode === 'ENABLED' ? 'success' : 'default'" @click="changePolicy(row, 'ENABLED')">ENABLED</el-button>
            </el-button-group>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <p class="ledger-note" style="margin-top: 12px">
      每个 AI 接入点可在本地 8200 中台内独立选路（留空 = 用默认）。统一使用 <span class="num">AI_HUB_URL / AI_HUB_KEY</span>，严禁业务系统直连模型厂或存模型厂 Key。
    </p>
    <el-table :data="rows" v-loading="loading" size="small" data-block="ai-model-table">
      <el-table-column label="接入点" min-width="230">
        <template #default="{ row }">
          <b>{{ row.label }}</b>
          <span class="chip c-gray" style="margin-left: 6px">{{ phaseLabel(row.phase) }}</span>
          <span v-if="row.wired" class="chip c-green" style="margin-left: 4px">已挂接</span>
          <span v-else class="chip c-gray" style="margin-left: 4px">待接</span>
          <div class="mini">{{ row.description }}</div>
        </template>
      </el-table-column>
      <el-table-column label="默认路由" width="150">
        <template #default="{ row }">
          <span class="num mini">{{ row.defaultModel }}</span>
        </template>
      </el-table-column>
      <el-table-column label="生效模型" width="170">
        <template #default="{ row }">
          <span class="num">{{ row.effectiveModel }}</span>
          <div v-if="!row.wired" class="mini">(挂接后生效)</div>
        </template>
      </el-table-column>
      <el-table-column label="改用模型(空=默认)" min-width="220">
        <template #default="{ row }">
          <div style="display: flex; gap: 6px">
            <el-input
              v-model="editing[row.key]"
              size="small"
              :placeholder="row.defaultModel"
              clearable
            />
            <el-button size="small" type="primary" @click="save(row)">保存</el-button>
          </div>
        </template>
      </el-table-column>
    </el-table>
    <p class="ledger-foot-note">
      — 改动记 op_log；每次 AI 调用落 llm_call_log(🔬 四件套 + 24h 幂等)；断网自动 0ms 规则降级 —
    </p>
  </div>
</template>

<style scoped>
.hub-card {
  border: 1px solid #cfe3d7;
  background: #f6fbf8;
  border-radius: 10px;
  padding: 12px 14px;
  margin-bottom: 12px;
}
.hub-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.guard-chips {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
  margin-top: 8px;
}
.policy-box {
  border: 1px solid var(--border, #e5dcc6);
  border-radius: 10px;
  padding: 12px 14px;
  margin-bottom: 12px;
  background: #fffdf8;
}
</style>
