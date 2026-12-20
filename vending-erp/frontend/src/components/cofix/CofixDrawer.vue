<script setup lang="ts">
import { ref, watch } from 'vue'
import { isMobile } from '@/utils/viewport'
import {
  canReopenWithinWindow,
  statusLabelOf,
  stepIndexOf,
  useCofixBridge,
  type CofixTicketItem,
} from '@/lib/cofix'

const bridge = useCofixBridge()
const expanded = ref<Record<string, boolean>>({})
const reasonTarget = ref<{ code: string; mode: 'reject' | 'reopen' } | null>(null)
const reasonText = ref('')

watch(
  () => bridge.state.drawerOpen,
  (open) => {
    if (!open) {
      reasonTarget.value = null
      reasonText.value = ''
    }
  },
)

function toggleDrill(code: string) {
  expanded.value = { ...expanded.value, [code]: !expanded.value[code] }
}

function startReason(code: string, mode: 'reject' | 'reopen') {
  reasonTarget.value = { code, mode }
  reasonText.value = ''
}

function cancelReason() {
  reasonTarget.value = null
  reasonText.value = ''
}

async function submitReason(code: string, mode: 'reject' | 'reopen') {
  const ok =
    mode === 'reject'
      ? await bridge.rejectTicket(code, reasonText.value)
      : await bridge.reopenTicket(code, reasonText.value)
  if (ok) cancelReason()
}

function openNewFeedback() {
  bridge.closeMine()
  void bridge.openSubmit()
}

function riskClass(risk: string) {
  return risk === 'R3' ? 'err' : risk === 'R2' ? 'warn' : 'ok'
}

function formatTs(ts?: number) {
  if (!ts || !Number.isFinite(ts)) return ''
  try {
    return new Date(ts).toLocaleString('zh-CN', { hour12: false })
  } catch {
    return ''
  }
}

function hasActions(t: CofixTicketItem) {
  return t.status === 'wait_reporter_confirm' || canReopenWithinWindow(t)
}
</script>

<template>
  <el-drawer
    v-model="bridge.state.drawerOpen"
    title="我的反馈"
    direction="rtl"
    :size="isMobile ? '100%' : '460px'"
    append-to-body
    class="vend-cofix-drawer"
  >
    <div class="cfx-subbar">
      <p class="cfx-sub">仅展示你本人提报的工单，支持本人确认与 14 天重开</p>
      <div class="cfx-subbar-actions">
        <button
          type="button"
          class="cfx-btn pri"
          data-testid="cofix-drawer-new"
          @click="openNewFeedback"
        >
          + 新提报
        </button>
        <button
          type="button"
          class="cfx-btn"
          :disabled="bridge.state.loading"
          data-testid="cofix-drawer-refresh"
          @click="bridge.loadMine()"
        >
          刷新
        </button>
      </div>
    </div>

    <div class="cfx-list" data-testid="cofix-mine-list">
      <div v-if="bridge.state.loading && !bridge.state.items.length" class="cfx-empty">
        <span>正在拉取你的反馈记录…</span>
      </div>

      <div v-else-if="bridge.state.error && !bridge.state.items.length" class="cfx-empty">
        <strong>拉取我的反馈失败</strong>
        <span>{{ bridge.state.error }}（售卖机业务不受影响）</span>
        <button type="button" class="cfx-btn pri" @click="bridge.loadMine()">重试</button>
      </div>

      <div v-if="bridge.state.error && bridge.state.items.length" class="cfx-err-banner" role="alert">
        <span>刷新失败：{{ bridge.state.error }}（当前仍展示上次结果）</span>
        <button type="button" class="cfx-btn" @click="bridge.loadMine()">重试</button>
      </div>

      <div v-if="!bridge.state.loading && !bridge.state.error && !bridge.state.items.length" class="cfx-empty">
        <strong>你还没有提报过问题反馈</strong>
        <span>遇到报错、数字异常或体验卡点，点击下方按钮可附截图快速提报</span>
        <button type="button" class="cfx-btn pri" @click="openNewFeedback">立即提报</button>
      </div>

      <article
        v-for="t in bridge.state.items"
        :key="t.code"
        :class="['cfx-card', { 'confirm-due': t.status === 'wait_reporter_confirm' }]"
        :data-testid="`cofix-ticket-${t.code}`"
      >
        <div class="cfx-card-top">
          <div class="cfx-tags">
            <span class="cfx-code">{{ t.code }}</span>
            <span :class="['cfx-pill', riskClass(t.risk)]">{{ t.risk }}</span>
            <span :class="['cfx-pill', t.tier === 'T4' ? 'warn' : 'ok']">{{ t.tier }}</span>
            <span class="cfx-pill">{{ statusLabelOf(t.status, t) }}</span>
          </div>
          <button
            type="button"
            class="cfx-drill-btn"
            :data-testid="`cofix-drill-${t.code}`"
            @click="toggleDrill(t.code)"
          >
            {{ expanded[t.code] ? '收起证据 ▴' : 'L2/L3 下钻 ›' }}
          </button>
        </div>

        <div class="cfx-title">{{ t.title }}</div>

        <div class="cfx-steps" aria-label="工单进度">
          <span
            v-for="i in 5"
            :key="i"
            :class="[
              'cfx-step',
              {
                done: i < stepIndexOf(t.status),
                curr: i === stepIndexOf(t.status),
              },
            ]"
          />
        </div>

        <div v-if="hasActions(t) && reasonTarget?.code !== t.code" class="cfx-actions">
          <button
            v-if="t.status === 'wait_reporter_confirm'"
            type="button"
            class="cfx-btn pri"
            :disabled="bridge.state.busy"
            :data-testid="`cofix-confirm-${t.code}`"
            @click="bridge.confirmTicket(t.code)"
          >
            确认已解决
          </button>
          <button
            v-if="t.status === 'wait_reporter_confirm'"
            type="button"
            class="cfx-btn danger"
            :disabled="bridge.state.busy"
            :data-testid="`cofix-reject-${t.code}`"
            @click="startReason(t.code, 'reject')"
          >
            打回重修
          </button>
          <button
            v-if="canReopenWithinWindow(t)"
            type="button"
            class="cfx-btn danger"
            :disabled="bridge.state.busy"
            :data-testid="`cofix-reopen-${t.code}`"
            @click="startReason(t.code, 'reopen')"
          >
            14 天内一键重开
          </button>
        </div>

        <div v-if="reasonTarget?.code === t.code" class="cfx-reason-box">
          <textarea
            v-model="reasonText"
            rows="2"
            maxlength="800"
            class="cfx-textarea"
            data-testid="cofix-reason-input"
            :placeholder="
              reasonTarget.mode === 'reject'
                ? '请写明未通过验收的原因（至少 4 字，将退回重修）'
                : '请写明复测仍存在的问题（至少 4 字，将追加为新验收条目）'
            "
          />
          <div class="cfx-actions">
            <button
              type="button"
              class="cfx-btn danger"
              :disabled="bridge.state.busy"
              data-testid="cofix-reason-submit"
              @click="submitReason(t.code, reasonTarget.mode)"
            >
              {{ reasonTarget.mode === 'reject' ? '确认打回' : '确认重开' }}
            </button>
            <button type="button" class="cfx-btn" :disabled="bridge.state.busy" @click="cancelReason">
              取消
            </button>
          </div>
        </div>

        <div v-if="expanded[t.code]" class="cfx-drill-box" :data-testid="`cofix-drill-box-${t.code}`">
          <section class="cfx-drill-sec">
            <h4>L1 提报正文与交付记录</h4>
            <p class="cfx-drill-p">{{ t.content }}</p>
            <p v-if="t.resolutionNote" class="cfx-drill-p">交付说明：{{ t.resolutionNote }}</p>
            <p v-if="t.commitRef" class="cfx-drill-meta">关联提交：{{ t.commitRef }}</p>
          </section>

          <section v-if="t.acceptanceSpec?.items?.length" class="cfx-drill-sec">
            <h4>L2 验收契约（AC）</h4>
            <ul>
              <li v-for="ac in t.acceptanceSpec.items" :key="ac.id">
                <strong>{{ ac.id }}</strong>：当 {{ ac.given }} → {{ ac.when }} → 应 {{ ac.then }}
              </li>
            </ul>
          </section>

          <section v-if="t.runs?.length || t.events?.length" class="cfx-drill-sec">
            <h4>L3 执行物证与流转留痕</h4>
            <ul v-if="t.runs?.length">
              <li v-for="r in t.runs" :key="r.id">
                [{{ r.kind }}] {{ r.result }}
                <span v-if="r.byBot"> · {{ r.byBot }}</span>
                <span v-if="r.commitSha"> · {{ r.commitSha.slice(0, 7) }}</span>
              </li>
            </ul>
            <ul v-if="t.events?.length">
              <li v-for="ev in t.events.slice(-6)" :key="ev.id">
                {{ formatTs(ev.ts) }} · {{ ev.actor }}：{{ ev.text }}
              </li>
            </ul>
          </section>
        </div>
      </article>
    </div>
  </el-drawer>
</template>

<style scoped>
.cfx-subbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  padding-bottom: 12px;
  margin-bottom: 12px;
  border-bottom: 1px solid #e2e8e4;
}
.cfx-sub {
  margin: 0;
  font-size: 12px;
  color: #5b6963;
}
.cfx-subbar-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}
.cfx-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.cfx-btn {
  border: 1px solid #cfd9d3;
  background: #fff;
  color: #1c3d2f;
  font: inherit;
  font-size: 12px;
  padding: 5px 10px;
  border-radius: 7px;
  cursor: pointer;
  white-space: nowrap;
}
.cfx-btn:hover:not(:disabled) {
  background: #f1f6f3;
}
.cfx-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
.cfx-btn.pri {
  border-color: var(--green, #1c6b4b);
  background: var(--green, #1c6b4b);
  color: #fff;
  font-weight: 600;
}
.cfx-btn.pri:hover:not(:disabled) {
  filter: brightness(0.94);
}
.cfx-btn.danger {
  border-color: rgba(180, 35, 24, 0.4);
  color: #b42318;
}
.cfx-btn.danger:hover:not(:disabled) {
  background: rgba(180, 35, 24, 0.08);
}
.cfx-card {
  border: 1px solid #dce4df;
  border-radius: 10px;
  padding: 12px;
  background: #fff;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.cfx-card.confirm-due {
  border-color: var(--green, #1c6b4b);
  box-shadow: inset 3px 0 0 var(--green, #1c6b4b);
  background: #f8fcfa;
}
.cfx-card-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  flex-wrap: wrap;
}
.cfx-tags {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
}
.cfx-code {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 11.5px;
  font-weight: 700;
  color: #5b6963;
}
.cfx-pill {
  display: inline-flex;
  align-items: center;
  padding: 1px 7px;
  border-radius: 999px;
  font-size: 11px;
  background: #eef3f0;
  color: #5b6963;
}
.cfx-pill.ok {
  background: rgba(28, 107, 75, 0.12);
  color: #1c6b4b;
  font-weight: 600;
}
.cfx-pill.warn {
  background: rgba(180, 83, 9, 0.14);
  color: #b45309;
  font-weight: 600;
}
.cfx-pill.err {
  background: rgba(180, 35, 24, 0.12);
  color: #b42318;
  font-weight: 600;
}
.cfx-title {
  font-size: 13.5px;
  font-weight: 600;
  color: #15201c;
  line-height: 1.45;
  overflow-wrap: anywhere;
}
.cfx-steps {
  display: grid;
  grid-template-columns: repeat(5, 1fr);
  gap: 4px;
}
.cfx-step {
  height: 4px;
  border-radius: 99px;
  background: #e4ebe7;
}
.cfx-step.done {
  background: #1c6b4b;
}
.cfx-step.curr {
  background: #d97706;
}
.cfx-actions {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}
.cfx-drill-btn {
  border: 0;
  background: transparent;
  color: #1c6b4b;
  font: inherit;
  font-size: 11.5px;
  font-weight: 600;
  cursor: pointer;
  padding: 2px 4px;
}
.cfx-drill-box {
  border-top: 1px dashed #d5dfd9;
  padding-top: 8px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.cfx-drill-sec {
  background: #f7faf8;
  border: 1px solid #e3ebe6;
  border-radius: 7px;
  padding: 8px 10px;
  font-size: 12px;
}
.cfx-drill-sec h4 {
  margin: 0 0 4px;
  font-size: 12px;
  color: #1c3d2f;
}
.cfx-drill-sec ul {
  margin: 0;
  padding-left: 16px;
}
.cfx-drill-sec li {
  overflow-wrap: anywhere;
}
.cfx-drill-p {
  margin: 0 0 4px;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.cfx-drill-meta {
  margin: 0;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 11px;
  color: #5b6963;
}
.cfx-reason-box {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.cfx-textarea {
  width: 100%;
  box-sizing: border-box;
  padding: 8px 10px;
  border: 1px solid #cfd9d3;
  border-radius: 6px;
  background: #fff;
  color: #15201c;
  font: inherit;
  font-size: 12.5px;
  resize: vertical;
}
.cfx-err-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 10px;
  border: 1px solid rgba(180, 35, 24, 0.35);
  border-radius: 6px;
  background: rgba(180, 35, 24, 0.08);
  color: #b42318;
  font-size: 12px;
}
.cfx-empty {
  border: 1px dashed #cfd9d3;
  border-radius: 10px;
  background: #f7faf8;
  padding: 24px 16px;
  text-align: center;
  color: #5b6963;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  font-size: 13px;
}
</style>
