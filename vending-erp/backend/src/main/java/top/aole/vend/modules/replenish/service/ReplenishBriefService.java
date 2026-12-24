package top.aole.vend.modules.replenish.service;

import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.digest.DigestUtil;
import cn.hutool.json.JSONUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import top.aole.vend.modules.ai.domain.AiScenes;
import top.aole.vend.modules.ai.domain.FactBundle;
import top.aole.vend.modules.ai.domain.FactBundle.ConclusionItem;
import top.aole.vend.modules.ai.domain.FactBundle.EvidenceItem;
import top.aole.vend.modules.ai.service.AiPromptGuard;
import top.aole.vend.modules.ai.service.FactRefValidator;
import top.aole.vend.modules.ai.service.LlmGateway;
import top.aole.vend.modules.report.service.ReportService;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P1-2 补货页级 3 句行动简报与仓库够不够发确定性统筹校验:
 * - 1 次页级 LlmGateway 调用(24h 幂等)替代事务内 N 次逐行调用;
 * - 确定性底座汇总: ① 急缺机器排序 ② 仓库现货 vs 机器补货总需求缺口校验 ③ 清仓超30天压货提示;
 * - 全结论过 FactRefValidator 校验, 8200 离线 0ms 退回规则简报。
 */
@Service
@RequiredArgsConstructor
public class ReplenishBriefService {

    private final ReplenishEngine replenishEngine;
    private final ReportService reportService;
    private final LlmGateway llmGateway;

    @SuppressWarnings("unchecked")
    public Map<String, Object> brief(LocalDate planDate, boolean force) {
        Map<String, Object> machResp = replenishEngine.suggestions(ReplenishEngine.TYPE_MACHINE, planDate);
        Map<String, Object> purResp = replenishEngine.suggestions(ReplenishEngine.TYPE_PURCHASE, planDate);
        List<Map<String, Object>> clearAlerts = replenishEngine.clearanceAlerts();
        Map<Long, BigDecimal> whBook = reportService.warehouseBookQty();

        String effectiveDate = machResp.get("planDate") != null ? String.valueOf(machResp.get("planDate")) : LocalDate.now().toString();
        String dataAsOf = machResp.get("dataAsOf") != null ? String.valueOf(machResp.get("dataAsOf")) : effectiveDate;
        Object staleObj = machResp.get("staleDays");
        long staleDays = staleObj instanceof Number ? ((Number) staleObj).longValue() : 0L;

        List<Map<String, Object>> mRows = (List<Map<String, Object>>) machResp.get("rows");
        List<Map<String, Object>> pRows = (List<Map<String, Object>>) purResp.get("rows");
        if (mRows == null) mRows = Collections.emptyList();
        if (pRows == null) pRows = Collections.emptyList();

        // 1. 按机器汇总补货总量与紧急 SKU 数; 按 SKU 汇总机器补货总需求(校验仓库是否够发)
        Map<Long, MachineAgg> byMachine = new LinkedHashMap<>();
        Map<Long, SkuDemandAgg> bySku = new LinkedHashMap<>();
        BigDecimal totalMachineQty = BigDecimal.ZERO;
        int urgentRowCount = 0;

        for (Map<String, Object> r : mRows) {
            if ("已忽略".equals(r.get("planStatus"))) continue;
            BigDecimal sq = bd(r.get("suggestQty"));
            if (sq.signum() <= 0) continue;
            totalMachineQty = totalMachineQty.add(sq);

            Long mid = r.get("machineId") instanceof Number ? ((Number) r.get("machineId")).longValue() : 0L;
            String mName = StrUtil.blankToDefault(str(r.get("machineName")), "机器#" + mid);
            MachineAgg ma = byMachine.computeIfAbsent(mid, k -> new MachineAgg(mid, mName));
            ma.skuCount++;
            ma.totalQty = ma.totalQty.add(sq);

            BigDecimal cur = bd(r.get("currentQty"));
            BigDecimal avg = bd(r.get("avgDaily"));
            if (cur.signum() <= 0 || (avg.signum() > 0 && cur.compareTo(avg.multiply(new BigDecimal("2"))) <= 0)) {
                ma.urgentCount++;
                urgentRowCount++;
            }

            Long pid = r.get("productId") instanceof Number ? ((Number) r.get("productId")).longValue() : null;
            if (pid != null) {
                String pName = StrUtil.blankToDefault(str(r.get("productName")), "SKU#" + pid);
                SkuDemandAgg sa = bySku.computeIfAbsent(pid, k -> new SkuDemandAgg(pid, pName));
                sa.demandQty = sa.demandQty.add(sq);
            }
        }

        List<MachineAgg> rankedMachines = new ArrayList<>(byMachine.values());
        rankedMachines.sort(Comparator.comparingInt((MachineAgg a) -> a.urgentCount).reversed()
                .thenComparing(Comparator.comparing((MachineAgg a) -> a.totalQty).reversed()));

        // 2. 确定性仓库够不够发校验
        List<Map<String, Object>> shortfalls = new ArrayList<>();
        for (SkuDemandAgg sa : bySku.values()) {
            BigDecimal wh = whBook.getOrDefault(sa.productId, BigDecimal.ZERO);
            if (wh.compareTo(sa.demandQty) < 0) {
                Map<String, Object> sf = new LinkedHashMap<>();
                sf.put("productId", sa.productId);
                sf.put("productName", sa.productName);
                sf.put("demandQty", sa.demandQty.setScale(0, RoundingMode.HALF_UP));
                sf.put("warehouseQty", wh.setScale(0, RoundingMode.HALF_UP));
                sf.put("shortfallQty", sa.demandQty.subtract(wh).setScale(0, RoundingMode.HALF_UP));
                shortfalls.add(sf);
            }
        }
        shortfalls.sort((a, b) -> bd(b.get("shortfallQty")).compareTo(bd(a.get("shortfallQty"))));

        // 3. 采购建议汇总
        int purchaseSkuCount = 0;
        for (Map<String, Object> r : pRows) {
            if (!"已忽略".equals(r.get("planStatus")) && bd(r.get("suggestQty")).signum() > 0) {
                purchaseSkuCount++;
            }
        }

        // 4. 组装同源 FactBundle + 3 句行动结论
        FactBundle bundle = FactBundle.builder().dataAsOf(dataAsOf).build();
        bundle.getFacts().put("planDate", effectiveDate);
        bundle.getFacts().put("machineCount", rankedMachines.size());
        bundle.getFacts().put("totalMachineQty", totalMachineQty);
        bundle.getFacts().put("urgentRowCount", urgentRowCount);
        bundle.getFacts().put("shortfallCount", shortfalls.size());
        bundle.getFacts().put("purchaseSkuCount", purchaseSkuCount);
        bundle.getFacts().put("clearanceAlertCount", clearAlerts.size());

        List<Map<String, Object>> topMachineRows = new ArrayList<>();
        for (int i = 0; i < Math.min(5, rankedMachines.size()); i++) {
            MachineAgg m = rankedMachines.get(i);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("机器", m.machineName);
            row.put("急缺SKU", m.urgentCount);
            row.put("需补件数", m.totalQty.setScale(0, RoundingMode.HALF_UP));
            topMachineRows.add(row);
        }

        bundle.putEvidence(EvidenceItem.builder()
                .key("urgentMachines").label("今日机器补货优先排序")
                .value(rankedMachines.size() + " 台机 · 共需补 " + totalMachineQty.setScale(0, RoundingMode.HALF_UP) + " 件(" + urgentRowCount + " 行急缺)")
                .verdict(rankedMachines.isEmpty() ? "所有货道充裕" : "优先跑 " + rankedMachines.get(0).machineName)
                .source("yc_vend_replenish_plan(" + effectiveDate + ")").asOf(dataAsOf)
                .formula("按缺货/急缺SKU数降序, 再按需补总件数降序")
                .rawRows(topMachineRows).deepLink("/outbound").minRole("ALL").build());

        bundle.putEvidence(EvidenceItem.builder()
                .key("warehouseShortfalls").label("大仓现货够不够发校验")
                .value(shortfalls.isEmpty() ? "大仓现货充足" : shortfalls.size() + " 个品仓库不够发")
                .verdict(shortfalls.isEmpty() ? "可直接按建议装箱" : "需先补采或缩减带出量")
                .source("ReportService.warehouseBookQty() vs 机器侧补货需求之和").asOf(dataAsOf)
                .formula("缺口 = Σ机侧建议补货量 − 仓库现存量 (>0 即告警)")
                .rawRows(shortfalls.size() > 5 ? shortfalls.subList(0, 5) : shortfalls)
                .deepLink("/purchase").minRole("ALL").build());

        bundle.putEvidence(EvidenceItem.builder()
                .key("clearanceStagnant").label("清仓超 30 天仓库压货")
                .value(clearAlerts.size() + " 个清仓品滞留")
                .verdict(clearAlerts.isEmpty() ? "无清仓压货" : "建议退供/报损/换机促销三选一")
                .source("ReplenishEngine.clearanceAlerts()").asOf(dataAsOf)
                .formula("状态=清仓中 AND 仓库现存>0 AND 已清仓>30天")
                .deepLink("/inventory").minRole("ALL").build());

        List<ConclusionItem> conclusions = new ArrayList<>();
        if (rankedMachines.isEmpty()) {
            conclusions.add(ConclusionItem.builder()
                    .kind("overview").title("① 今日跑机")
                    .summary("今日所有机器货道均在安全水位以上，无需紧急出车补货。")
                    .factRefs(Collections.singletonList("urgentMachines"))
                    .actionLink("/outbound").actionLabel("看出库单 →").build());
        } else {
            StringBuilder topNames = new StringBuilder();
            for (int i = 0; i < Math.min(3, rankedMachines.size()); i++) {
                if (i > 0) topNames.append("、");
                topNames.append(rankedMachines.get(i).machineName);
            }
            conclusions.add(ConclusionItem.builder()
                    .kind(urgentRowCount > 0 ? "blocker" : "overview").title("① 先跑哪几台")
                    .summary(String.format("共 %d 台机需补 %s 件（其中 %d 行急缺），建议优先跑：%s。",
                            rankedMachines.size(), totalMachineQty.setScale(0, RoundingMode.HALF_UP), urgentRowCount, topNames))
                    .factRefs(Collections.singletonList("urgentMachines"))
                    .actionLink("/outbound").actionLabel("去装箱 →").build());
        }

        if (!shortfalls.isEmpty()) {
            Map<String, Object> first = shortfalls.get(0);
            conclusions.add(ConclusionItem.builder()
                    .kind("blocker").title("② 仓库缺口警报")
                    .summary(String.format("有 %d 个商品大仓现货不足以覆盖今日补货（如「%s」需 %s 件但仓仅 %s 件），同时仓库侧有 %d 个 SKU 建议补采。",
                            shortfalls.size(), first.get("productName"), first.get("demandQty"), first.get("warehouseQty"), purchaseSkuCount))
                    .factRefs(Collections.singletonList("warehouseShortfalls"))
                    .actionLink("/purchase").actionLabel("去进货 →").build());
        } else {
            conclusions.add(ConclusionItem.builder()
                    .kind("highlight").title("② 仓库备货状态")
                    .summary(String.format("大仓现货充足可覆盖今日全部配货需求；仓库侧另有 %d 个 SKU 达 (R,S) 补采线。", purchaseSkuCount))
                    .factRefs(Collections.singletonList("warehouseShortfalls"))
                    .actionLink("/purchase").actionLabel("看采购 →").build());
        }

        conclusions.add(ConclusionItem.builder()
                .kind(clearAlerts.isEmpty() ? "overview" : "action").title("③ 清仓滞留处置")
                .summary(clearAlerts.isEmpty()
                        ? "当前无超 30 天清仓滞留品，库存周转健康。"
                        : String.format("有 %d 个清仓品在仓库滞留超 30 天，请尽快在下方清仓卡片做退供/报损/换机促销决策。", clearAlerts.size()))
                .factRefs(Collections.singletonList("clearanceStagnant"))
                .actionLink("/inventory").actionLabel("看库存 →").build());

        FactRefValidator.Result vr = FactRefValidator.validate(bundle, conclusions, "老板");
        StringBuilder ruleText = new StringBuilder();
        for (ConclusionItem c : vr.getConclusions()) {
            if (ruleText.length() > 0) ruleText.append(" ");
            ruleText.append(c.getTitle()).append("：").append(c.getSummary());
        }

        String text = ruleText.toString();
        Long callId = null;
        String model = "rule-0ms";
        if (llmGateway != null) {
            LlmGateway.GatewayResult gw = llmGateway.invoke(LlmGateway.LlmTask.builder()
                    .scene(AiScenes.EXPLAIN)
                    .sceneLabel("补货3句行动简报")
                    .bizKey("replenish:brief:" + effectiveDate + ":" + DigestUtil.sha256Hex(text).substring(0, 12))
                    .prompt(AiPromptGuard.DEFENSE_PREAMBLE + "\n请把以下补货规则简报润色为 3 句极简行动口令(严禁改动任何件数/台数):\n"
                            + AiPromptGuard.wrapUntrusted("replenish_brief", text))
                    .reasoning("单次页级汇总(24h幂等): 机器侧紧急排序 + 仓库现存缺口核验 + 清仓超30天提醒")
                    .inputDigest(JSONUtil.toJsonStr(bundle.getFacts()))
                    .confidence(staleDays > 3 ? new BigDecimal("0.60") : new BigDecimal("0.92"))
                    .confidenceSource("computed")
                    .promptFingerprint("replenish-brief-v1")
                    .fallbackText(text)
                    .build(), force);
            callId = gw.getCall().getId();
            model = gw.getCall().getModel();
            if (StrUtil.isNotBlank(gw.getCall().getOutputText()) && !gw.isDegraded() && !StrUtil.startWith(model, "mock")) {
                text = gw.getCall().getOutputText();
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("planDate", effectiveDate);
        out.put("dataAsOf", dataAsOf);
        out.put("staleDays", staleDays);
        out.put("summary", text);
        out.put("conclusions", vr.getConclusions());
        out.put("evidenceMap", vr.getAllowedEvidence());
        out.put("warehouseShortfalls", shortfalls);
        out.put("urgentRowCount", urgentRowCount);
        out.put("llmCallId", callId);
        out.put("model", model);
        return out;
    }

    private static class MachineAgg {
        final Long machineId;
        final String machineName;
        int skuCount;
        int urgentCount;
        BigDecimal totalQty = BigDecimal.ZERO;
        MachineAgg(Long id, String name) { this.machineId = id; this.machineName = name; }
    }

    private static class SkuDemandAgg {
        final Long productId;
        final String productName;
        BigDecimal demandQty = BigDecimal.ZERO;
        SkuDemandAgg(Long id, String name) { this.productId = id; this.productName = name; }
    }

    private static BigDecimal bd(Object v) {
        if (v == null) return BigDecimal.ZERO;
        try { return new BigDecimal(v.toString()); } catch (RuntimeException e) { return BigDecimal.ZERO; }
    }

    private static String str(Object v) {
        return v == null ? "" : v.toString();
    }
}
