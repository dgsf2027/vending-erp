package top.aole.vend.modules.ai.service;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import top.aole.vend.common.config.LlmProperties;
import top.aole.vend.modules.ai.domain.AiScenes;
import top.aole.vend.modules.ai.domain.FactBundle;
import top.aole.vend.modules.ai.domain.FactBundle.ConclusionItem;
import top.aole.vend.modules.ai.domain.FactBundle.EvidenceItem;
import top.aole.vend.modules.bi.dto.BiDtos;
import top.aole.vend.modules.bi.service.BiService;
import top.aole.vend.modules.report.dto.DashboardDtos;
import top.aole.vend.modules.report.service.DashboardOverviewService;
import top.aole.vend.modules.report.service.MoneyLightsService;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P1-1 驾驶舱 & BI「2 分钟决策卡」同源聚合服务:
 * - 100% 确定性算死 facts + evidenceMap(复用 DashboardOverviewService / MoneyLightsService / AnomalyService / BiService);
 * - 每条结论严格经 FactRefValidator 校验 + 按用户角色过滤财务敏感证据(补货员不看毛利/利润);
 * - 8200 中台只做 2 分钟人话精修,离线/降级 0ms 返回确定性 rule_fallback,零白屏。
 */
@Service
@RequiredArgsConstructor
public class DashboardDecisionService {

    private final DashboardOverviewService dashboardOverviewService;
    private final MoneyLightsService moneyLightsService;
    private final AnomalyService anomalyService;
    private final BiService biService;
    private final LlmGateway llmGateway;
    private final LlmProperties llmProperties;

    public Map<String, Object> dashboardCard(String month, String userRole, boolean force) {
        String role = AiRoleGuard.resolve(userRole);
        DashboardDtos.DashboardResp dash = dashboardOverviewService.overview(DashboardOverviewService.SCOPE_MONTH, month);
        MoneyLightsService.MoneyLightsResp lights = moneyLightsService.lights();
        List<AnomalyService.Anomaly> anomalies = anomalyService.detect();

        String asOfStr = dash.getDataAsOf() != null ? dash.getDataAsOf().toLocalDate().toString() : null;
        String asOf = asOfStr != null ? asOfStr : LocalDate.now().toString();
        long staleDays = calcStaleDays(asOfStr);
        boolean isStale = staleDays > 3;

        BigDecimal sales = nz(dash.getSalesAmt());
        BigDecimal gross = nz(dash.getGrossProfit());
        BigDecimal grossRate = dash.getMarginPct() == null ? BigDecimal.ZERO : dash.getMarginPct();
        int orderCount = dash.getOrderCount();

        FactBundle bundle = FactBundle.builder().dataAsOf(asOf).build();
        bundle.getFacts().put("period", dash.getPeriod());
        bundle.getFacts().put("salesAmt", sales);
        bundle.getFacts().put("grossProfit", gross);
        bundle.getFacts().put("grossRate", grossRate);
        bundle.getFacts().put("orderCount", orderCount);
        bundle.getFacts().put("moneyRedTotal", lights.getRedTotal());
        bundle.getFacts().put("anomalyCount", anomalies.size());

        bundle.putEvidence(EvidenceItem.builder()
                .key("monthSales").label("当月实收销售额")
                .value("¥" + fmt(sales)).verdict("共 " + orderCount + " 笔成交")
                .source("DashboardOverviewService(" + dash.getPeriod() + ")").asOf(asOf)
                .formula("Σ 正常+退款实收金额").deepLink("/dashboard?tab=reports").minRole("FINANCE").build());
        bundle.putEvidence(EvidenceItem.builder()
                .key("monthGross").label("当月毛利与毛利率")
                .value("¥" + fmt(gross) + " (" + grossRate.setScale(1, RoundingMode.HALF_UP) + "%)")
                .verdict(gross.signum() > 0 ? "正向盈利" : "待核查成本或销量")
                .source("CostEngine 移动加权成本回放").asOf(asOf)
                .formula("毛利 = 实收销售额 ¥" + fmt(sales) + " − 移动加权成本").deepLink("/monthly-report").minRole("FINANCE").build());
        bundle.putEvidence(EvidenceItem.builder()
                .key("orderVolume").label("当月成交订单数")
                .value(orderCount + " 单").verdict("运营活跃度指标")
                .source("yc_vend_sale_record(" + dash.getPeriod() + ")").asOf(asOf)
                .formula("COUNT(正常+兑换有效出货单)").deepLink("/replenish").minRole("ALL").build());
        bundle.putEvidence(EvidenceItem.builder()
                .key("moneyLights").label("钱账四灯红灯数")
                .value(lights.getRedTotal() + " 项")
                .verdict(lights.getRedTotal() == 0 ? "钱账健康" : "需优先处理逾期/差异")
                .source("MoneyLightsService.lights()").asOf(asOf)
                .formula("逾期应付(" + lights.getOverduePayableCount() + ") + 差异挂起(" + lights.getDiffTotal() + ") + 超期索赔(" + lights.getClaimOverdueCount() + ")")
                .deepLink("/money").minRole("FINANCE").build());
        bundle.putEvidence(EvidenceItem.builder()
                .key("anomalyList").label("规则侦测异常雷达")
                .value(anomalies.size() + " 条异常")
                .verdict(anomalies.isEmpty() ? "无显著异动" : anomalies.get(0).getTitle())
                .source("AnomalyService.detect()").asOf(asOf)
                .formula("销量骤变 / 盘差>¥50 / 结算差 / 清仓>30天 / 涨价>20% / 24h售罄")
                .deepLink("/bi").minRole("ALL").build());

        boolean canSeeFinance = FactRefValidator.canView("FINANCE", role);
        // 亮点 Top 机器(非财务角色严禁透出实收与毛利金额)
        String topMachineName = "暂无";
        if (dash.getMachines() != null && !dash.getMachines().isEmpty()) {
            DashboardDtos.DashboardMachineRow top = dash.getMachines().get(0);
            topMachineName = top.getName();
            bundle.putEvidence(EvidenceItem.builder()
                    .key("topMachine").label("本月销冠点位")
                    .value(canSeeFinance ? (top.getName() + " (¥" + fmt(nz(top.getSalesAmt())) + ")") : top.getName())
                    .verdict(canSeeFinance ? ("毛利 ¥" + fmt(nz(top.getGrossProfit()))) : "动销排行第 1 名")
                    .source("DashboardOverviewService.machines").asOf(asOf)
                    .formula(canSeeFinance ? "按当月实收降序第 1 名" : "按当月动销排行第 1 名")
                    .deepLink(top.getMachineId() != null ? "/machines/" + top.getMachineId() : "/dashboard")
                    .minRole("ALL").build());
        }

        List<ConclusionItem> rawConclusions = new ArrayList<>();
        if (canSeeFinance) {
            rawConclusions.add(ConclusionItem.builder()
                    .kind("overview").title("整体状态")
                    .summary(String.format("%s 实收 ¥%s、毛利 ¥%s（毛利率 %s%%），成交 %d 单。",
                            dash.getPeriod(), fmt(sales), fmt(gross), grossRate.setScale(1, RoundingMode.HALF_UP), orderCount))
                    .factRefs(Arrays.asList("monthSales", "monthGross"))
                    .actionLink("/monthly-report").actionLabel("看月报 →").build());
        } else {
            rawConclusions.add(ConclusionItem.builder()
                    .kind("overview").title("运营状态")
                    .summary(String.format("%s 全园区累计成交 %d 单，当前系统侦测到 %d 条运营异常待关注。",
                            dash.getPeriod(), orderCount, anomalies.size()))
                    .factRefs(Arrays.asList("orderVolume", "anomalyList"))
                    .actionLink("/replenish").actionLabel("看补货 →").build());
        }

        if (bundle.getEvidenceMap().containsKey("topMachine")) {
            rawConclusions.add(ConclusionItem.builder()
                    .kind("highlight").title("亮点点位")
                    .summary("本月领跑点位「" + topMachineName + "」，建议优先保障该机高周转货道不断货。")
                    .factRefs(Collections.singletonList("topMachine"))
                    .actionLink(bundle.getEvidenceMap().get("topMachine").getDeepLink()).actionLabel("看点位 →").build());
        }

        if (canSeeFinance && lights.getRedTotal() > 0) {
            rawConclusions.add(ConclusionItem.builder()
                    .kind("blocker").title("钱账红灯")
                    .summary(String.format("钱账四灯共亮 %d 盏（逾期应付 %d、差异挂起 %d、超期索赔 %d），建议先去资金与供应商页收口。",
                            lights.getRedTotal(), lights.getOverduePayableCount(), lights.getDiffTotal(), lights.getClaimOverdueCount()))
                    .factRefs(Collections.singletonList("moneyLights"))
                    .actionLink("/money").actionLabel("去处理钱账 →").build());
        } else if (!anomalies.isEmpty()) {
            rawConclusions.add(ConclusionItem.builder()
                    .kind("blocker").title("运营异动")
                    .summary("首条预警：" + anomalies.get(0).getTitle())
                    .factRefs(Collections.singletonList("anomalyList"))
                    .actionLink("/replenish").actionLabel("去排查补货 →").build());
        }

        rawConclusions.add(ConclusionItem.builder()
                .kind("action").title("今日建议动作")
                .summary(isStale
                        ? "销售数据已超过 " + staleDays + " 天未更新，请先去导入中心补导最新出货明细再做补货决策。"
                        : (anomalies.isEmpty()
                            ? "系统整体运行平稳，按今日补货建议清单例行补货即可。"
                            : "优先处理 " + Math.min(3, anomalies.size()) + " 条高优预警（先保 24h 即将售罄货道，再核对异常损耗）。"))
                .factRefs(Collections.singletonList("anomalyList"))
                .actionLink(isStale ? "/import" : "/replenish")
                .actionLabel(isStale ? "先导销售 →" : "去今日补货 →").build());

        return finalizeCard("dashboard", "今日 2 分钟经营决策卡", role, bundle, rawConclusions, staleDays, isStale, force);
    }

    public Map<String, Object> biCard(String month, String userRole, boolean force) {
        String role = AiRoleGuard.resolve(userRole);
        BiDtos.QuadrantResp quad = biService.quadrant(month);
        BiDtos.StockoutLossResp loss = biService.stockoutLoss(month);

        String period = quad != null && quad.getMonth() != null ? quad.getMonth() : LocalDate.now().toString().substring(0, 7);
        String asOfStr = quad != null && quad.getDataAsOf() != null ? quad.getDataAsOf().toLocalDate().toString() : null;
        String asOf = asOfStr != null ? asOfStr : LocalDate.now().toString();
        long staleDays = calcStaleDays(asOfStr);
        boolean isStale = staleDays > 3;

        int starCount = 0, dogCount = 0;
        if (quad != null && quad.getPoints() != null) {
            for (BiDtos.QuadrantPoint it : quad.getPoints()) {
                if ("明星".equals(it.getQuadrant())) starCount++;
                else if ("淘汰".equals(it.getQuadrant()) || "瘦狗".equals(it.getQuadrant())) dogCount++;
            }
        }
        BigDecimal lossAmt = loss == null ? BigDecimal.ZERO : nz(loss.getTotalEstLoss());
        int stockoutSlots = loss == null || loss.getRows() == null ? 0 : loss.getRows().size();

        FactBundle bundle = FactBundle.builder().dataAsOf(asOf).build();
        bundle.getFacts().put("month", period);
        bundle.getFacts().put("starCount", starCount);
        bundle.getFacts().put("dogCount", dogCount);
        bundle.getFacts().put("stockoutSlots", stockoutSlots);
        bundle.getFacts().put("stockoutLossGross", lossAmt);

        bundle.putEvidence(EvidenceItem.builder()
                .key("quadrantSummary").label("单品四象限分布")
                .value("明星品 " + starCount + " 个 · 瘦狗品 " + dogCount + " 个")
                .verdict(dogCount > 0 ? "存在可淘汰换品空间" : "品项结构健康")
                .source("BiService.quadrant(" + period + ")").asOf(asOf)
                .formula("按销量×毛利率中位数切分明星/金牛/问题/瘦狗")
                .deepLink("/bi").minRole("ALL").build());
        bundle.putEvidence(EvidenceItem.builder()
                .key("stockoutLoss").label("缺货毛利损失估算")
                .value(stockoutSlots + " 个货道缺货 · 估算少赚 ¥" + fmt(lossAmt))
                .verdict(lossAmt.compareTo(new BigDecimal("50")) > 0 ? "需优先补货或扩货道" : "断货损失可控")
                .source("BiService.stockoutLoss(" + period + ")").asOf(asOf)
                .formula("缺货天数 × 正常日均销量 × 单件毛利")
                .deepLink("/replenish").minRole("FINANCE").build());

        List<ConclusionItem> raw = new ArrayList<>();
        raw.add(ConclusionItem.builder()
                .kind("overview").title("商品结构")
                .summary(String.format("%s 共有 %d 个明星品拉动增长，%d 个瘦狗品占用货道，可优先做货道腾挪。", period, starCount, dogCount))
                .factRefs(Collections.singletonList("quadrantSummary"))
                .actionLink("/bi").actionLabel("看四象限 →").build());
        if (FactRefValidator.canView("FINANCE", role)) {
            raw.add(ConclusionItem.builder()
                    .kind(lossAmt.compareTo(new BigDecimal("50")) > 0 ? "blocker" : "action")
                    .title("缺货损失")
                    .summary(String.format("本月 %d 个货道出现缺货，估算少赚毛利 ¥%s，建议高频断货品适当调高机内上限或加货道。", stockoutSlots, fmt(lossAmt)))
                    .factRefs(Collections.singletonList("stockoutLoss"))
                    .actionLink("/replenish").actionLabel("去调补货 →").build());
        }

        return finalizeCard("bi:" + period, "本月 BI 2 分钟洞察卡", role, bundle, raw, staleDays, isStale, force);
    }

    private Map<String, Object> finalizeCard(String cardKey, String title, String role,
                                             FactBundle bundle, List<ConclusionItem> rawConclusions,
                                             long staleDays, boolean isStale, boolean force) {
        FactRefValidator.Result vr = FactRefValidator.validate(bundle, rawConclusions, role);
        List<ConclusionItem> safeConclusions = vr.isValid() ? vr.getConclusions() : new ArrayList<>();
        Map<String, EvidenceItem> allowedEvidence = vr.getAllowedEvidence();

        StringBuilder draft = new StringBuilder();
        for (ConclusionItem c : safeConclusions) {
            if (draft.length() > 0) draft.append(" ");
            draft.append("【").append(c.getTitle()).append("】").append(c.getSummary());
        }
        String ruleSummary = draft.toString();

        String finalSummary = ruleSummary;
        Long callId = null;
        String model = "rule-0ms";
        boolean degraded = false;

        if (llmGateway != null) {
            LlmGateway.GatewayResult gw = llmGateway.invoke(LlmGateway.LlmTask.builder()
                    .scene(AiScenes.EXPLAIN)
                    .sceneLabel(title)
                    .bizKey("decision:" + cardKey + ":" + role)
                    .prompt(AiPromptGuard.DEFENSE_PREAMBLE + "\n你是售卖机老板的经营简报助理。请把下方已算死的规则摘要润色为 2-3 句简练人话(严禁改动任何数字):\n"
                            + AiPromptGuard.wrapUntrusted("facts_summary", ruleSummary))
                    .reasoning("确定性底座聚合 facts+evidenceMap 并经 FactRefValidator(角色:" + role + ")校验,LLM 只润色人话")
                    .inputDigest(JSONUtil.toJsonStr(allowedEvidence.keySet()))
                    .confidence(isStale ? new BigDecimal("0.60") : new BigDecimal("0.92"))
                    .confidenceSource("computed")
                    .promptFingerprint("decision-card-v1")
                    .fallbackText(ruleSummary)
                    .build(), force);
            callId = gw.getCall().getId();
            model = gw.getCall().getModel();
            if (gw.isDegraded()) {
                degraded = true;
            } else if (StrUtil.isNotBlank(gw.getCall().getOutputText()) && !StrUtil.startWith(model, "mock")) {
                finalSummary = gw.getCall().getOutputText();
            }
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("title", title);
        resp.put("role", role);
        resp.put("dataAsOf", bundle.getDataAsOf());
        resp.put("staleDays", staleDays);
        resp.put("isStale", isStale);
        resp.put("summary", finalSummary);
        resp.put("conclusions", safeConclusions);
        resp.put("evidenceMap", allowedEvidence);
        resp.put("llmCallId", callId);
        resp.put("model", model);
        resp.put("degraded", degraded);
        return resp;
    }

    private long calcStaleDays(String asOf) {
        if (StrUtil.isBlank(asOf) || asOf.length() < 10) return 0;
        try {
            LocalDate d = LocalDate.parse(asOf.substring(0, 10));
            return Math.max(0, ChronoUnit.DAYS.between(d, LocalDate.now()));
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static String fmt(BigDecimal v) {
        return nz(v).setScale(2, RoundingMode.HALF_UP).toPlainString();
    }
}
