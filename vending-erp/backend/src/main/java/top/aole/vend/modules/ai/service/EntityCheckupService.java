package top.aole.vend.modules.ai.service;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import top.aole.vend.common.exception.BizException;
import top.aole.vend.modules.ai.domain.AiScenes;
import top.aole.vend.modules.ai.domain.FactBundle;
import top.aole.vend.modules.ai.domain.FactBundle.ConclusionItem;
import top.aole.vend.modules.ai.domain.FactBundle.EvidenceItem;
import top.aole.vend.modules.basedata.domain.entity.Supplier;
import top.aole.vend.modules.basedata.infrastructure.mapper.SupplierMapper;
import top.aole.vend.modules.purchase.mapper.PurchasePriceMapper;
import top.aole.vend.modules.report.dto.ReportDtos;
import top.aole.vend.modules.report.service.ReportService;
import top.aole.vend.modules.task.dto.TaskDtos;
import top.aole.vend.modules.task.service.StaffService;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P2-1 三大实体(货/机/人)AI 体检 + #8 货道选品腾挪 + #10 供应商议价参谋:
 * - 100% 只读参谋,严禁自动改货道绑定/商品状态/对外发消息;
 * - 强权限围栏: 员工工作画像限老板或本人(他人403); 非老板/财务自动隐藏成本与毛利证据;
 *   供应商议价参谋限老板/财务(非财务403);
 * - 员工画像严禁绩效打分、惩罚或辞退措辞,仅做工作负荷与流程减负建议;
 * - 全量经 FactRefValidator 校验 + 24h 幂等 LlmGateway + 0ms 规则兜底。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EntityCheckupService {

    private final ReportService reportService;
    private final StaffService staffService;
    private final PurchasePriceMapper purchasePriceMapper;
    private final SupplierMapper supplierMapper;
    private final JdbcTemplate jdbcTemplate;
    private final LlmGateway llmGateway;

    // ============================== 1. 单品 AI 体检 ==============================
    public Map<String, Object> productCheckup(Long productId, String userRole, boolean force) {
        String role = normRole(userRole);
        ReportDtos.ProductOverviewResp ov = reportService.productOverview(productId);
        List<Map<String, Object>> priceHist = purchasePriceMapper.priceHistory(productId, null);

        String asOf = LocalDate.now().toString();
        BigDecimal sales30 = nz(ov.getSalesQty30());
        BigDecimal totalStock = nz(ov.getTotalQty());
        BigDecimal daily = nz(ov.getDailyAvg30());
        BigDecimal marginPct = ov.getMarginPct30();
        BigDecimal daysCover = daily.signum() > 0
                ? totalStock.divide(daily, 1, RoundingMode.HALF_UP) : null;
        boolean sampleLow = sales30.compareTo(new BigDecimal("5")) < 0;

        FactBundle bundle = FactBundle.builder().dataAsOf(asOf).build();
        bundle.putEvidence(EvidenceItem.builder()
                .key("sales30").label("近30天销量与日均")
                .value(sales30.setScale(0, RoundingMode.HALF_UP) + " 件 (日均 " + daily.setScale(2, RoundingMode.HALF_UP) + ")")
                .verdict(sampleLow ? "样本偏少(<5件)" : "动销样本充足")
                .source("ReportService.productOverview(" + productId + ")").asOf(asOf)
                .formula("近30天正常+兑换出货总件数").deepLink("/products/" + productId).minRole("ALL").build());
        bundle.putEvidence(EvidenceItem.builder()
                .key("stockCover").label("两级现存与够卖天数")
                .value("合计 " + totalStock.setScale(0, RoundingMode.HALF_UP) + " 件 · " + (daysCover == null ? "无销量推算" : "够卖 " + daysCover + " 天"))
                .verdict(daysCover != null && daysCover.compareTo(new BigDecimal("45")) > 0 ? "周转偏慢" : "周转正常")
                .source("yc_vend_stock_ledger(仓库+机器)").asOf(asOf)
                .formula("够卖天数 = 合计现存 ÷ 30天日均销量").deepLink("/inventory").minRole("ALL").build());
        bundle.putEvidence(EvidenceItem.builder()
                .key("profit30").label("近30天毛利与毛利率")
                .value(marginPct == null ? "—(待补成本)" : "¥" + fmt(nz(ov.getGrossProfit30())) + " (" + marginPct.setScale(1, RoundingMode.HALF_UP) + "%)")
                .verdict(marginPct != null && marginPct.compareTo(new BigDecimal("35")) >= 0 ? "高毛利品" : "常规或待核成本")
                .source("CostEngine 移动加权成本").asOf(asOf)
                .formula("毛利率 = (实收 − 加权成本) ÷ 实收").deepLink("/bi").minRole("FINANCE").build());
        bundle.putEvidence(EvidenceItem.builder()
                .key("priceCompare").label("历史供应商进价对比")
                .value(priceHist.isEmpty() ? "暂无已确认进货价" : priceHist.size() + " 家供货记录")
                .verdict(priceHist.size() > 1 ? "可做多供应商比价" : "单一供应商")
                .source("PurchasePriceMapper.priceHistory").asOf(asOf)
                .rawRows(priceHist.size() > 4 ? priceHist.subList(0, 4) : priceHist)
                .deepLink("/purchase").minRole("FINANCE").build());

        List<ConclusionItem> conclusions = new ArrayList<>();
        String strategy;
        if (sampleLow) {
            strategy = "新品或低频样本（近30天销量不足 5 件），建议继续观察满 14 天后再决定留存或调整货道。";
        } else if (daysCover != null && daysCover.compareTo(new BigDecimal("45")) > 0) {
            strategy = "库存够卖 " + daysCover + " 天周转偏慢，建议暂缓补采并评估换至热销机器促销或转清仓。";
        } else if (sales30.compareTo(new BigDecimal("30")) >= 0) {
            strategy = "近30天动销强劲（" + sales30.setScale(0, RoundingMode.HALF_UP) + " 件），属于主力拉动品，建议保供不断货或评估扩货道。";
        } else {
            strategy = "动销与库存周转整体平稳，按当前补货参数常规维护即可。";
        }
        conclusions.add(ConclusionItem.builder()
                .kind(sampleLow ? "action" : "overview").title("单品策略建议").summary(strategy)
                .factRefs(Arrays.asList("sales30", "stockCover"))
                .actionLink("/replenish").actionLabel("看补货建议 →").build());

        if (FactRefValidator.canView("FINANCE", role)) {
            conclusions.add(ConclusionItem.builder()
                    .kind(marginPct != null && marginPct.compareTo(new BigDecimal("20")) < 0 ? "blocker" : "highlight")
                    .title("毛利与进价健康")
                    .summary(marginPct == null
                            ? "暂无完整采购成本记录，请先核对采购入库单价再评估真实毛利率。"
                            : String.format("近30天毛利率 %s%%（毛利 ¥%s），历史记录 %d 家供应商供货。",
                                marginPct.setScale(1, RoundingMode.HALF_UP), fmt(nz(ov.getGrossProfit30())), priceHist.size()))
                    .factRefs(Arrays.asList("profit30", "priceCompare"))
                    .actionLink("/purchase").actionLabel("看采购价 →").build());
        }

        return finalizeCheckup(AiScenes.CHECKUP, "product:" + productId,
                "🩺 AI 单品体检 · " + ov.getProductName(), role, sampleLow,
                sampleLow ? "样本偏少（近30天销量<5件），仅供参考，建议满14天后复查" : null,
                bundle, conclusions, null, force);
    }

    // ============================== 2. 机器 AI 体检 + #8 货道选品腾挪 ==============================
    public Map<String, Object> machineCheckup(Long machineId, String userRole, boolean force) {
        String role = normRole(userRole);
        ReportDtos.MachineOverviewResp ov = reportService.machineOverview(machineId);
        String asOf = LocalDate.now().toString();
        BigDecimal monthQty = nz(ov.getMonthSalesQty());
        boolean sampleLow = monthQty.compareTo(new BigDecimal("10")) < 0;

        // 确定性查本机 28 天零动销“死货道”
        List<Map<String, Object>> deadSlots = new ArrayList<>();
        try {
            deadSlots = jdbcTemplate.queryForList(
                    "SELECT sl.slot_no AS 货道, p.product_name AS 商品, sl.capacity AS 容量 "
                            + "FROM yc_vend_slot sl JOIN yc_vend_product p ON p.id=sl.product_id "
                            + "WHERE sl.is_deleted=0 AND sl.machine_id=? AND sl.product_id IS NOT NULL "
                            + "AND NOT EXISTS (SELECT 1 FROM yc_vend_sale_record sr WHERE sr.is_deleted=0 "
                            + "  AND sr.machine_id=? AND sr.product_id=sl.product_id "
                            + "  AND sr.biz_time >= DATE_SUB(NOW(), INTERVAL 28 DAY)) "
                            + "ORDER BY sl.slot_no LIMIT 8",
                    machineId, machineId);
        } catch (RuntimeException ex) { log.warn("[EntityCheckup] 辅助查询降级跳过: {}", ex.getMessage()); }

        // #8 选品腾挪: 同园区他机近 30 天热销但本机未绑定的高动销品 TOP-5(明确标“推算参考”)
        List<Map<String, Object>> pickCandidates = new ArrayList<>();
        try {
            pickCandidates = jdbcTemplate.queryForList(
                    "SELECT p.id AS productId, p.product_name AS 候选新品, "
                            + "ROUND(SUM(sr.qty)/30, 2) AS 园区他机参考日销 "
                            + "FROM yc_vend_sale_record sr JOIN yc_vend_product p ON p.id=sr.product_id "
                            + "WHERE sr.is_deleted=0 AND p.is_deleted=0 AND p.product_status='在售' "
                            + "AND sr.order_type IN ('正常','兑换') "
                            + "AND sr.biz_time >= DATE_SUB(NOW(), INTERVAL 30 DAY) "
                            + "AND sr.machine_id <> ? "
                            + "AND NOT EXISTS (SELECT 1 FROM yc_vend_slot sl WHERE sl.is_deleted=0 "
                            + "  AND sl.machine_id=? AND sl.product_id=p.id) "
                            + "GROUP BY p.id, p.product_name ORDER BY SUM(sr.qty) DESC LIMIT 5",
                    machineId, machineId);
        } catch (RuntimeException ex) { log.warn("[EntityCheckup] 辅助查询降级跳过: {}", ex.getMessage()); }

        FactBundle bundle = FactBundle.builder().dataAsOf(asOf).build();
        bundle.putEvidence(EvidenceItem.builder()
                .key("machinePerf").label("本机当月动销与货道填充")
                .value(monthQty.setScale(0, RoundingMode.HALF_UP) + " 件 · 机内 " + nz(ov.getMachineStockQty()).setScale(0, RoundingMode.HALF_UP) + "/" + nz(ov.getCapacityTotal()).setScale(0, RoundingMode.HALF_UP))
                .verdict(sampleLow ? "新机或样本偏少" : "动销稳定")
                .source("ReportService.machineOverview(" + machineId + ")").asOf(asOf)
                .deepLink("/machines/" + machineId).minRole("ALL").build());
        bundle.putEvidence(EvidenceItem.builder()
                .key("machineProfit").label("本机当月销售额与毛利")
                .value("销 ¥" + fmt(nz(ov.getMonthSalesAmt())) + " · 毛利 ¥" + fmt(nz(ov.getMonthGrossProfit())))
                .verdict(ov.getMonthMarginPct() == null ? "成本待补" : "毛利率 " + ov.getMonthMarginPct() + "%")
                .source("CostEngine(" + ov.getMonth() + ")").asOf(asOf)
                .deepLink("/bi").minRole("FINANCE").build());
        bundle.putEvidence(EvidenceItem.builder()
                .key("deadSlots").label("近28天零动销死货道")
                .value(deadSlots.size() + " 个货道零动销")
                .verdict(deadSlots.isEmpty() ? "无死货道" : "建议腾挪换品(纯参谋不自动改货道)")
                .source("yc_vend_slot × yc_vend_sale_record(28天)").asOf(asOf)
                .rawRows(deadSlots).deepLink("/settings").minRole("ALL").build());
        bundle.putEvidence(EvidenceItem.builder()
                .key("pickCandidates").label("#8 同园区热销换品候选(推算参考)")
                .value(pickCandidates.size() + " 个候选新品")
                .verdict("🔵 同园区他机日销均值推算参考，非本机实测保证值")
                .source("全园区他机近30天热销榜 − 本机已绑货道").asOf(asOf)
                .rawRows(pickCandidates).deepLink("/bi").minRole("ALL").build());

        List<ConclusionItem> conclusions = new ArrayList<>();
        conclusions.add(ConclusionItem.builder()
                .kind("overview").title("点位健康度")
                .summary(String.format("「%s」当月销量 %s 件，机内库存 %s / 容量 %s。",
                        ov.getMachineName(), monthQty.setScale(0, RoundingMode.HALF_UP),
                        nz(ov.getMachineStockQty()).setScale(0, RoundingMode.HALF_UP),
                        nz(ov.getCapacityTotal()).setScale(0, RoundingMode.HALF_UP)))
                .factRefs(Collections.singletonList("machinePerf"))
                .actionLink("/replenish").actionLabel("看本机补货 →").build());

        if (!deadSlots.isEmpty()) {
            String firstPick = pickCandidates.isEmpty() ? "参考园区热销水饮" : String.valueOf(pickCandidates.get(0).get("候选新品"));
            conclusions.add(ConclusionItem.builder()
                    .kind("action").title("#8 货道选品腾挪建议")
                    .summary(String.format("发现 %d 个近 28 天零动销货道（如 %s 道「%s」），建议评估替换为园区他机热销品（如「%s」，🔵 推算参考）。",
                            deadSlots.size(), deadSlots.get(0).get("货道"), deadSlots.get(0).get("商品"), firstPick))
                    .factRefs(Arrays.asList("deadSlots", "pickCandidates"))
                    .actionLink("/settings").actionLabel("去调货道 →").build());
        } else {
            conclusions.add(ConclusionItem.builder()
                    .kind("highlight").title("#8 货道动销状态")
                    .summary("近 28 天本机全部在绑货道均有动销，暂无零动销死货道；如扩充可参考同园区热销候选。")
                    .factRefs(Arrays.asList("deadSlots", "pickCandidates"))
                    .actionLink("/bi").actionLabel("看四象限 →").build());
        }

        return finalizeCheckup(AiScenes.PICK, "machine:" + machineId,
                "🩺 AI 机器体检与选品腾挪 · " + ov.getMachineName(), role, sampleLow,
                sampleLow ? "本月销量样本不足 10 件，换品建议仅供参考" : null,
                bundle, conclusions, null, force);
    }

    // ============================== 3. 员工工作画像(强权限围栏:仅老板或本人,零惩罚打分) ==============================
    public Map<String, Object> staffCheckup(String staffName, String currentUserName, String userRole, boolean force) {
        String role = normRole(userRole);
        boolean isBoss = "老板".equals(role) || "boss".equalsIgnoreCase(role) || "admin".equalsIgnoreCase(role);
        boolean isSelf = StrUtil.isNotBlank(currentUserName) && currentUserName.trim().equals(StrUtil.trimToEmpty(staffName));
        if (!isBoss && !isSelf) {
            throw new BizException(403, "仅限老板或员工本人查看工作画像，无权查看他人工作负荷信息");
        }

        TaskDtos.StaffOverviewResp ov = staffService.overview(staffName);
        String asOf = LocalDate.now().toString();
        boolean sampleLow = ov.getTaskTotal30d() < 5;

        FactBundle bundle = FactBundle.builder().dataAsOf(asOf).build();
        bundle.putEvidence(EvidenceItem.builder()
                .key("taskLoad").label("近30天任务负荷与按时情况")
                .value("共 " + ov.getTaskTotal30d() + " 项 · 已完成 " + ov.getTaskDone30d() + " 项 · 逾期 " + ov.getTaskOverdue30d() + " 项")
                .verdict(ov.getCompletionRate() == null ? "近期无派发任务" : String.format("按时完成率 %.0f%%", ov.getCompletionRate()))
                .source("StaffService.overview(" + staffName + ")").asOf(asOf)
                .deepLink("/tasks").minRole("ALL").build());
        bundle.putEvidence(EvidenceItem.builder()
                .key("opsActivity").label("今日待办与经手留痕")
                .value("今日待办 " + ov.getTodayTodo() + " 项 · 累计留痕 " + ov.getOpLogTotal() + " 条")
                .verdict("用于工作交接与减负排班")
                .source("yc_vend_op_log + yc_vend_task_instance").asOf(asOf)
                .deepLink("/tasks").minRole("ALL").build());

        List<ConclusionItem> conclusions = new ArrayList<>();
        String loadAdvice;
        if (sampleLow) {
            loadAdvice = "近 30 天派发任务不足 5 项，暂不作负荷判断；日常可直接使用今日工作台跟进待办。";
        } else if (ov.getTaskOverdue30d() >= 3) {
            loadAdvice = String.format("近 30 天共有 %d 项任务出现逾期，建议复盘对应环节的排班频次或借助任务转派功能合理分担工作负荷。", ov.getTaskOverdue30d());
        } else {
            loadAdvice = String.format("近 30 天任务节奏顺畅（已完成 %d / %d 项），当前排班频次与工作负荷匹配良好。", ov.getTaskDone30d(), ov.getTaskTotal30d());
        }
        conclusions.add(ConclusionItem.builder()
                .kind(ov.getTaskOverdue30d() >= 3 ? "action" : "overview")
                .title("工作负荷与减负建议").summary(loadAdvice)
                .factRefs(Arrays.asList("taskLoad", "opsActivity"))
                .actionLink("/tasks").actionLabel("看任务排班 →").build());

        return finalizeCheckup(AiScenes.CHECKUP, "staff:" + staffName,
                "🩺 AI 工作负荷画像 · " + staffName, role, sampleLow,
                sampleLow ? "近30天任务样本少于 5 条，仅供参考" : null,
                bundle, conclusions, null, force);
    }

    // ============================== 4. #10 供应商议价参谋(限老板/财务) ==============================
    public Map<String, Object> supplierBargain(Long supplierId, String userRole, boolean force) {
        String role = normRole(userRole);
        if (!FactRefValidator.canView("FINANCE", role)) {
            throw new BizException(403, "供应商议价参谋涉及采购进价与应付金额，仅限老板或财务查看");
        }
        Supplier sp = supplierMapper.selectById(supplierId);
        if (sp == null) {
            throw new BizException("供应商不存在:id=" + supplierId);
        }
        String asOf = LocalDate.now().toString();

        List<Map<String, Object>> skuPrices = new ArrayList<>();
        try {
            skuPrices = jdbcTemplate.queryForList(
                    "SELECT p.id AS productId, p.product_name AS 商品, "
                            + "ROUND(AVG(i.unit_price), 2) AS 均价, MIN(i.unit_price) AS 历史最低价, "
                            + "MAX(i.unit_price) AS 历史最高价, COUNT(*) AS 采购次数, "
                            + "ROUND(SUM(i.amount), 2) AS 近90天采购额 "
                            + "FROM yc_vend_doc_item i JOIN yc_vend_doc_head h ON h.id=i.doc_id "
                            + "JOIN yc_vend_product p ON p.id=i.product_id "
                            + "WHERE h.is_deleted=0 AND i.is_deleted=0 AND h.supplier_id=? "
                            + "AND h.doc_type='采购入库' AND h.doc_status IN ('已确认','待结算','已结算','已完成') "
                            + "AND h.biz_date >= DATE_SUB(CURDATE(), INTERVAL 90 DAY) "
                            + "GROUP BY p.id, p.product_name ORDER BY SUM(i.amount) DESC LIMIT 8",
                    supplierId);
        } catch (RuntimeException ex) { log.warn("[EntityCheckup] 辅助查询降级跳过: {}", ex.getMessage()); }

        boolean sampleLow = skuPrices.isEmpty();
        BigDecimal total90d = BigDecimal.ZERO;
        List<String> talkingPoints = new ArrayList<>();
        for (Map<String, Object> r : skuPrices) {
            total90d = total90d.add(bd(r.get("近90天采购额")));
            BigDecimal hi = bd(r.get("历史最高价"));
            BigDecimal lo = bd(r.get("历史最低价"));
            if (lo.signum() > 0 && hi.subtract(lo).divide(lo, 4, RoundingMode.HALF_UP).compareTo(new BigDecimal("0.08")) > 0) {
                talkingPoints.add(String.format("「%s」近90天进价在 ¥%s~¥%s 间波动，建议锁定按历史低价 ¥%s 供货", r.get("商品"), lo, hi, lo));
            }
        }
        if (talkingPoints.isEmpty() && !skuPrices.isEmpty()) {
            talkingPoints.add(String.format("近90天稳定采购 ¥%s（%d 个常供 SKU），可沟通整箱满额返点或延长月结账期", fmt(total90d), skuPrices.size()));
        }

        String wechatScript = sampleLow
                ? String.format("%s老板您好，咱们后续打算长期稳定拿货，麻烦发一份最新整箱批发报价单对比下～", sp.getSupplierName())
                : String.format("%s老板您好！咱们近三个月在您这拿了约 ¥%s 的货，合作一直很顺畅。核对台账看「%s」之前最低拿到过 ¥%s，接下来这批想稳定多拿些，看能不能按老低价或者给点整箱优惠？",
                    sp.getSupplierName(), fmt(total90d), skuPrices.get(0).get("商品"), skuPrices.get(0).get("历史最低价"));

        FactBundle bundle = FactBundle.builder().dataAsOf(asOf).build();
        bundle.putEvidence(EvidenceItem.builder()
                .key("supplierVolume").label("近90天采购规模与结算方式")
                .value("¥" + fmt(total90d) + " · " + skuPrices.size() + " 个品 · " + StrUtil.blankToDefault(sp.getSettleMethod(), "现结"))
                .verdict(sampleLow ? "近90天无已确认入库样本" : "具备议价筹码")
                .source("yc_vend_doc_head + yc_vend_doc_item(近90天已确认)").asOf(asOf)
                .rawRows(skuPrices).deepLink("/suppliers").minRole("FINANCE").build());

        List<ConclusionItem> conclusions = new ArrayList<>();
        conclusions.add(ConclusionItem.builder()
                .kind("overview").title("#10 议价要点")
                .summary(talkingPoints.isEmpty() ? "暂无足够进货记录，建议先积累 2 批以上入库单价后再议价。" : String.join("；", talkingPoints))
                .factRefs(Collections.singletonList("supplierVolume"))
                .actionLink("/purchase").actionLabel("核采购历史 →").build());

        return finalizeCheckup(AiScenes.BARGAIN, "supplier:" + supplierId,
                "🤝 #10 供应商议价参谋 · " + sp.getSupplierName(), role, sampleLow,
                sampleLow ? "近90天已确认采购批次不足，话术为通用模版" : null,
                bundle, conclusions, wechatScript, force);
    }

    private Map<String, Object> finalizeCheckup(AiScenes scene, String key, String title, String role,
                                                boolean sampleLow, String sampleWarning,
                                                FactBundle bundle, List<ConclusionItem> rawConclusions,
                                                String wechatScript, boolean force) {
        FactRefValidator.Result vr = FactRefValidator.validate(bundle, rawConclusions, role);
        StringBuilder ruleBuf = new StringBuilder();
        for (ConclusionItem c : vr.getConclusions()) {
            if (ruleBuf.length() > 0) ruleBuf.append(" ");
            ruleBuf.append("【").append(c.getTitle()).append("】").append(c.getSummary());
        }
        String summary = ruleBuf.toString();
        Long callId = null;
        String model = "rule-0ms";

        if (llmGateway != null) {
            String extraGuard = scene == AiScenes.CHECKUP && key.startsWith("staff:")
                    ? "严禁使用绩效打分、惩罚、警告或辞退等措辞，仅做工作负荷与流程减负建议。"
                    : "严禁改动任何数字与比率，只做务实经营建议润色。";
            LlmGateway.GatewayResult gw = llmGateway.invoke(LlmGateway.LlmTask.builder()
                    .scene(scene)
                    .sceneLabel(title)
                    .bizKey("checkup:" + key + ":" + role)
                    .prompt(AiPromptGuard.DEFENSE_PREAMBLE + "\n" + extraGuard + "\n"
                            + AiPromptGuard.wrapUntrusted("entity_facts", summary))
                    .reasoning("确定性事实包聚合 + 角色围栏(" + role + ") + FactRefValidator 校验")
                    .inputDigest(JSONUtil.toJsonStr(vr.getAllowedEvidence().keySet()))
                    .confidence(sampleLow ? new BigDecimal("0.55") : new BigDecimal("0.88"))
                    .confidenceSource("computed")
                    .promptFingerprint("entity-checkup-v1")
                    .fallbackText(summary)
                    .build(), force);
            callId = gw.getCall().getId();
            model = gw.getCall().getModel();
            if (StrUtil.isNotBlank(gw.getCall().getOutputText()) && !gw.isDegraded() && !StrUtil.startWith(model, "mock")) {
                summary = gw.getCall().getOutputText();
            }
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("title", title);
        resp.put("dataAsOf", bundle.getDataAsOf());
        resp.put("sampleLow", sampleLow);
        resp.put("sampleWarning", sampleWarning);
        resp.put("summary", summary);
        resp.put("conclusions", vr.getConclusions());
        resp.put("evidenceMap", vr.getAllowedEvidence());
        if (wechatScript != null) resp.put("wechatScript", wechatScript);
        resp.put("llmCallId", callId);
        resp.put("model", model);
        return resp;
    }

    private static String normRole(String r) {
        return AiRoleGuard.resolve(r);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal bd(Object v) {
        if (v == null) return BigDecimal.ZERO;
        try { return new BigDecimal(v.toString()); } catch (RuntimeException e) { return BigDecimal.ZERO; }
    }

    private static String fmt(BigDecimal v) {
        return nz(v).setScale(2, RoundingMode.HALF_UP).toPlainString();
    }
}
