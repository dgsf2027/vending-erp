<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  reportApi,
  type GrossMarginResp,
  type InventorySummaryResp,
} from '@/api/report'
import { finreportApi, type ProfitResp } from '@/api/finreport'
import NlQueryBox from '@/components/ai/NlQueryBox.vue'

export type ReportSubTab = 'sku' | 'machine' | 'inventory' | 'profit'

const props = defineProps<{
  initialMonth?: string
  initialTab?: ReportSubTab
}>()

const router = useRouter()

const month = ref<string>(props.initialMonth || '')
const months = ref<string[]>([])
const activeTab = ref<ReportSubTab>(props.initialTab || 'sku')
const showRuleNote = ref(false)

const gmLoading = ref(false)
const gmSku = ref<GrossMarginResp | null>(null)
const gmMachine = ref<GrossMarginResp | null>(null)
const invLoading = ref(false)
const inv = ref<InventorySummaryResp | null>(null)
const profitLoading = ref(false)
const profit = ref<ProfitResp | null>(null)

async function loadAll() {
  gmLoading.value = true
  invLoading.value = true
  profitLoading.value = true
  try {
    // 「累计」是毛利/进销存的伪月份(期初至今全量);利润表按入账月出表,累计视图下取最近月份
    const plPeriod = month.value && month.value !== '累计' ? month.value : undefined
    const [sku, machine, summary, pl] = await Promise.all([
      reportApi.grossMargin(month.value || undefined, 'sku'),
      reportApi.grossMargin(month.value || undefined, 'machine'),
      reportApi.inventorySummary(month.value || undefined),
      finreportApi.profit(plPeriod),
    ])
    gmSku.value = sku
    gmMachine.value = machine
    inv.value = summary
    profit.value = pl
    const real = Array.from(new Set([...sku.months, ...pl.months])).filter((m) => m !== '累计').sort()
    months.value = sku.months.includes('累计') ? [...real, '累计'] : real
    if (!month.value) month.value = sku.month || pl.period
  } finally {
    gmLoading.value = false
    invLoading.value = false
    profitLoading.value = false
  }
}

watch(
  () => props.initialTab,
  (next) => {
    if (next) activeTab.value = next
  },
)

watch(
  () => props.initialMonth,
  (next) => {
    if (next && next !== month.value) {
      month.value = next
      loadAll()
    }
  },
)

onMounted(loadAll)

function plRowClass(scope: { row: { subtotal: boolean } }) {
  return scope.row.subtotal ? 'pl-subtotal-row' : ''
}

const fmt = (v: number | null | undefined, dash = '—') =>
  v == null ? dash : Number(v).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
const fmtQty = (v: number | null | undefined) => (v == null ? '—' : Number(v).toLocaleString('zh-CN'))
</script>

<template>
  <div class="report-center">
    <!-- 顶部月份筛选与口径栏 -->
    <div class="ledger-card report-toolbar">
      <div class="toolbar-left">
        <b>报表月份</b>
        <el-select v-model="month" size="small" style="width: 136px" @change="loadAll">
          <el-option v-for="m in months" :key="m" :label="m" :value="m" />
        </el-select>
        <el-button size="small" :loading="gmLoading" @click="loadAll">刷新</el-button>
        <el-button link size="small" type="info" @click="showRuleNote = !showRuleNote">
          {{ showRuleNote ? '收起口径说明' : '查看计算口径' }}
        </el-button>
      </div>
      <span class="chip c-green num">数据截至 {{ gmSku?.dataAsOf ?? '——(尚未导入)' }}</span>
    </div>

    <el-alert v-if="showRuleNote" type="info" :closable="false" class="mb-12px">
      <template #title>
        毛利 = <b>实收金额 − 加权成本</b>（加权单价 = (期初金额 + 入库金额) ÷ (期初数量 + 入库数量)，无入库史用档案参考成本兜底）·
        销售额 = 正常 + 退款(负) · 兑换收入 0 但计成本 · 测试不计 · 仍无成本的 SKU 毛利显「—(成本待补)」不进合计 · 月份选「累计」看期初至今全量
      </template>
    </el-alert>

    <!-- 4 项核心汇总卡 -->
    <div v-if="gmSku" class="report-kpi-grid">
      <div class="ledger-card kpi-card">
        <div class="kpi-label">{{ month === '累计' ? '累计销售额' : '本月销售额' }}</div>
        <div class="kpi-val num">¥{{ fmt(gmSku.totalSalesAmt, '0.00') }}</div>
      </div>
      <div class="ledger-card kpi-card">
        <div class="kpi-label">加权成本（已计部分）</div>
        <div class="kpi-val num">¥{{ fmt(gmSku.totalCostAmt, '0.00') }}</div>
      </div>
      <div class="ledger-card kpi-card">
        <div class="kpi-label">销售毛利</div>
        <div class="kpi-val num" style="color: var(--green)">¥{{ fmt(gmSku.totalGrossProfit, '0.00') }}</div>
      </div>
      <div class="ledger-card kpi-card">
        <div class="kpi-label">毛利率（有成本口径）</div>
        <div class="kpi-val num">{{ gmSku.totalMarginPct == null ? '—' : `${gmSku.totalMarginPct}%` }}</div>
        <div v-if="gmSku.noCostCount" class="kpi-warn">⚠️ {{ gmSku.noCostCount }} 个无成本 SKU 未计入</div>
      </div>
    </div>

    <!-- 明细报表 4 维度 -->
    <div class="ledger-card report-table-card">
      <el-tabs v-model="activeTab">
        <!-- 毛利 × SKU -->
        <el-tab-pane label="毛利报表 · 按商品" name="sku">
          <el-table :data="gmSku?.rows ?? []" v-loading="gmLoading" size="small" max-height="560">
            <el-table-column label="商品" min-width="190">
              <template #default="{ row }">
                <b v-if="row.key != null" class="name-link" @click="router.push(`/products/${row.key}`)">{{ row.name }} ↗</b>
                <b v-else>{{ row.name }}</b>
                <span class="code-muted">{{ row.code }}</span>
              </template>
            </el-table-column>
            <el-table-column label="销量" align="right" width="80">
              <template #default="{ row }"><span class="num">{{ fmtQty(row.salesQty) }}</span></template>
            </el-table-column>
            <el-table-column label="销售额" align="right" width="110">
              <template #default="{ row }"><span class="num">¥{{ fmt(row.salesAmt) }}</span></template>
            </el-table-column>
            <el-table-column label="加权成本" align="right" width="115">
              <template #default="{ row }">
                <span v-if="row.hasCost" class="num">¥{{ fmt(row.costAmt) }}</span>
                <el-tooltip v-else content="无入库史且档案没填参考成本:补录采购入库,或在商品档案填「参考成本」">
                  <span style="color: var(--amber)">—(成本待补)</span>
                </el-tooltip>
              </template>
            </el-table-column>
            <el-table-column label="毛利" align="right" width="110">
              <template #default="{ row }">
                <b v-if="row.hasCost" class="num" :style="{ color: Number(row.grossProfit) < 0 ? 'var(--red)' : 'var(--green)' }">
                  ¥{{ fmt(row.grossProfit) }}
                </b>
                <span v-else style="color: var(--amber)">—</span>
              </template>
            </el-table-column>
            <el-table-column label="毛利率" align="right" width="90">
              <template #default="{ row }">
                <span class="num">{{ row.hasCost && row.marginPct != null ? `${row.marginPct}%` : '—' }}</span>
              </template>
            </el-table-column>
            <template #empty>
              <el-empty description="本月没有销售数据" :image-size="60" />
            </template>
          </el-table>
          <div class="report-summary-foot">
            合计：销售额 <b class="num">¥{{ fmt(gmSku?.totalSalesAmt) }}</b> · 成本 <b class="num">¥{{ fmt(gmSku?.totalCostAmt) }}</b> ·
            毛利 <b class="num" style="color: var(--green)">¥{{ fmt(gmSku?.totalGrossProfit) }}</b> ·
            毛利率 <b class="num">{{ gmSku?.totalMarginPct == null ? '—' : `${gmSku?.totalMarginPct}%` }}</b>
            <span v-if="gmSku?.noCostCount" style="color: var(--amber)">
              （另有 {{ gmSku?.noCostCount }} 个无成本 SKU，销售额 ¥{{
                fmt((gmSku?.totalSalesAmt ?? 0) - (gmSku?.costedSalesAmt ?? 0))
              }} 未计毛利）
            </span>
          </div>
        </el-tab-pane>

        <!-- 毛利 × 机器 -->
        <el-tab-pane label="毛利报表 · 按机器" name="machine">
          <el-table :data="gmMachine?.rows ?? []" v-loading="gmLoading" size="small" max-height="560">
            <el-table-column label="机器" min-width="160">
              <template #default="{ row }">
                <b v-if="row.key != null" class="name-link" @click="router.push(`/machines/${row.key}`)">{{ row.name }} ↗</b>
                <b v-else>{{ row.name }}</b>
                <span class="code-muted">{{ row.code }}</span>
              </template>
            </el-table-column>
            <el-table-column label="销量" align="right" width="90">
              <template #default="{ row }"><span class="num">{{ fmtQty(row.salesQty) }}</span></template>
            </el-table-column>
            <el-table-column label="销售额" align="right" width="120">
              <template #default="{ row }"><span class="num">¥{{ fmt(row.salesAmt) }}</span></template>
            </el-table-column>
            <el-table-column label="加权成本" align="right" width="120">
              <template #default="{ row }"><span class="num">¥{{ fmt(row.costAmt) }}</span></template>
            </el-table-column>
            <el-table-column label="毛利" align="right" width="120">
              <template #default="{ row }">
                <b class="num" :style="{ color: Number(row.grossProfit) < 0 ? 'var(--red)' : 'var(--green)' }">¥{{ fmt(row.grossProfit) }}</b>
              </template>
            </el-table-column>
            <el-table-column label="毛利率" align="right" width="90">
              <template #default="{ row }"><span class="num">{{ row.marginPct != null ? `${row.marginPct}%` : '—' }}</span></template>
            </el-table-column>
            <el-table-column label="" min-width="140">
              <template #default="{ row }">
                <el-tag v-if="row.noCostSkuCount" type="warning" size="small">
                  ⚠️ {{ row.noCostSkuCount }} 笔无成本销售未计
                </el-tag>
              </template>
            </el-table-column>
            <template #empty>
              <el-empty description="本月没有销售数据" :image-size="60" />
            </template>
          </el-table>
        </el-tab-pane>

        <!-- 进销存汇总 -->
        <el-tab-pane label="进销存汇总" name="inventory">
          <p class="mini" style="margin: 0 0 10px">
            一本账口径（仓库+机器合计，销售即出库）；加权单价 = (期初金额 + 入库金额) ÷ (期初数量 + 入库数量)；期末上月 = 期初下月，连续结转；月份选「累计」为期初至今全量。
          </p>
          <el-table :data="inv?.rows ?? []" v-loading="invLoading" size="small" max-height="520">
            <el-table-column label="商品" min-width="180" fixed>
              <template #default="{ row }">
                <b v-if="row.productId != null" class="name-link" @click="router.push(`/products/${row.productId}`)">{{ row.name }} ↗</b>
                <b v-else>{{ row.name }}</b>
                <span class="code-muted">{{ row.code }}</span>
              </template>
            </el-table-column>
            <el-table-column label="期初数量" align="right" width="90">
              <template #default="{ row }"><span class="num">{{ fmtQty(row.openingQty) }}</span></template>
            </el-table-column>
            <el-table-column label="期初金额" align="right" width="100">
              <template #default="{ row }"><span class="num">{{ row.hasCost ? `¥${fmt(row.openingAmt)}` : '—' }}</span></template>
            </el-table-column>
            <el-table-column label="入库数量" align="right" width="90">
              <template #default="{ row }"><span class="num">{{ fmtQty(row.inQty) }}</span></template>
            </el-table-column>
            <el-table-column label="入库金额" align="right" width="100">
              <template #default="{ row }"><span class="num">{{ row.hasCost ? `¥${fmt(row.inAmt)}` : '—' }}</span></template>
            </el-table-column>
            <el-table-column label="出库数量" align="right" width="90">
              <template #default="{ row }"><span class="num">{{ fmtQty(row.outQty) }}</span></template>
            </el-table-column>
            <el-table-column label="出库金额" align="right" width="100">
              <template #default="{ row }"><span class="num">{{ row.hasCost ? `¥${fmt(row.outAmt)}` : '—' }}</span></template>
            </el-table-column>
            <el-table-column label="期末数量" align="right" width="90">
              <template #default="{ row }">
                <b class="num" :style="{ color: Number(row.closingQty) < 0 ? 'var(--red)' : '' }">{{ fmtQty(row.closingQty) }}</b>
              </template>
            </el-table-column>
            <el-table-column label="期末金额" align="right" width="100">
              <template #default="{ row }"><span class="num">{{ row.hasCost ? `¥${fmt(row.closingAmt)}` : '—' }}</span></template>
            </el-table-column>
            <template #empty>
              <el-empty description="本月没有进销存数据" :image-size="60" />
            </template>
          </el-table>
          <div v-if="inv?.total" class="report-summary-foot">
            合计：期初 {{ fmtQty(inv.total.openingQty) }} 件 / ¥{{ fmt(inv.total.openingAmt) }} ·
            入库 {{ fmtQty(inv.total.inQty) }} 件 / ¥{{ fmt(inv.total.inAmt) }} ·
            出库 {{ fmtQty(inv.total.outQty) }} 件 / ¥{{ fmt(inv.total.outAmt) }} ·
            期末 {{ fmtQty(inv.total.closingQty) }} 件 / <b class="num">¥{{ fmt(inv.total.closingAmt) }}</b>
          </div>
        </el-tab-pane>

        <!-- 简版利润表 -->
        <el-tab-pane label="利润表" name="profit">
          <p class="mini" style="margin: 0 0 10px">
            口径 §13.1：毛利 − 平台手续费 − 杂费 − 损耗 ± 成本调整 + 其他收入 ± 上期调整 = <b>经营利润</b>；按<b>入账月</b>聚合，每类资金流水在利润表有且只有一个去处。
          </p>
          <el-alert v-if="profit?.settleBanner" type="warning" :closable="false" class="mb-8px">
            <template #title>{{ profit.settleBanner }}</template>
          </el-alert>
          <el-alert v-if="profit?.locked" type="info" :closable="false" class="mb-8px">
            <template #title>🔒 {{ profit.lockedNote }}</template>
          </el-alert>
          <el-alert v-for="d in profit?.lockDiffNotes ?? []" :key="d.settlementId" type="warning" :closable="false" class="mb-8px">
            <template #title>
              ⚠️ 结算单 {{ d.stmtNo }}({{ d.periodStart }} ~ {{ d.periodEnd }} · {{ d.stlStatus }}):{{ d.note }}
            </template>
          </el-alert>

          <el-table :data="profit?.rows ?? []" v-loading="profitLoading" size="small" :row-class-name="plRowClass" :show-header="true">
            <el-table-column label="项目" min-width="140">
              <template #default="{ row }">
                <b v-if="row.subtotal">{{ row.label }}</b>
                <span v-else>{{ row.label }}</span>
              </template>
            </el-table-column>
            <el-table-column label="金额(+增利 / −减利)" align="right" width="160">
              <template #default="{ row }">
                <b class="num" :style="{ color: Number(row.amount) < 0 ? 'var(--red)' : 'var(--green)' }">
                  {{ Number(row.amount) < 0 ? '−' : '' }}¥{{ fmt(Math.abs(Number(row.amount))) }}
                </b>
              </template>
            </el-table-column>
            <el-table-column label="说明" min-width="280">
              <template #default="{ row }">
                <span class="mini">{{ row.note }}</span>
              </template>
            </el-table-column>
            <template #empty>
              <el-empty description="本月还没有可入表的销售或资金流水" :image-size="60" />
            </template>
          </el-table>
          <div v-if="profit" class="report-summary-foot">
            {{ profit.period }} 经营利润
            <b class="num" :style="{ color: Number(profit.operatingProfit) < 0 ? 'var(--red)' : 'var(--green)' }">
              ¥{{ fmt(profit.operatingProfit) }}
            </b>
            <span class="mini">
              · 另有本金往来（付货款/结算划转/互转/资金调整）净额 ¥{{ fmt(profit.nonPlNet) }}，只动家底不动损益
            </span>
          </div>
        </el-tab-pane>
      </el-tabs>
    </div>

    <!-- 自然语言问数(实验性) -->
    <NlQueryBox style="margin-top: 14px" />
  </div>
</template>

<style scoped>
.report-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 12px 16px;
  margin-bottom: 14px;
}
.toolbar-left {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.report-kpi-grid {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 14px;
  margin-bottom: 14px;
}
.kpi-card {
  margin-bottom: 0;
  padding: 14px 16px;
}
.kpi-label {
  font-size: 12px;
  color: var(--ink2);
}
.kpi-val {
  font-size: 24px;
  font-weight: 700;
  margin-top: 6px;
  line-height: 1.2;
}
.kpi-warn {
  font-size: 11.5px;
  color: var(--amber);
  margin-top: 4px;
}
.report-table-card {
  margin-bottom: 0;
}
.code-muted {
  font-size: 11px;
  color: #8f8673;
  margin-left: 6px;
}
.report-summary-foot {
  font-size: 12.5px;
  color: var(--ink2);
  margin-top: 10px;
}
:deep(.pl-subtotal-row) {
  background: var(--green-soft);
  font-weight: 600;
}
@media (max-width: 960px) {
  .report-kpi-grid {
    grid-template-columns: repeat(2, 1fr);
  }
}
@media (max-width: 560px) {
  .report-kpi-grid {
    grid-template-columns: 1fr;
  }
}
</style>
