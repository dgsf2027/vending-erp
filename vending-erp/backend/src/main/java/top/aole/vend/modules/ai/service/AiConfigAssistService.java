package top.aole.vend.modules.ai.service;

import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.digest.DigestUtil;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import top.aole.vend.common.exception.BizException;
import top.aole.vend.modules.ai.domain.AiScenes;
import top.aole.vend.modules.ai.domain.FactBundle;
import top.aole.vend.modules.ai.domain.FactBundle.EvidenceItem;
import top.aole.vend.modules.basedata.application.ReplenishConfigService;
import top.aole.vend.modules.basedata.domain.entity.Product;
import top.aole.vend.modules.basedata.domain.entity.ReplenishConfig;
import top.aole.vend.modules.basedata.infrastructure.mapper.ProductMapper;
import top.aole.vend.modules.replenish.domain.DemandStats;
import top.aole.vend.modules.replenish.domain.ReplenishCalc;
import top.aole.vend.modules.replenish.service.DemandStatsService;
import top.aole.vend.modules.report.service.ReportService;
import top.aole.vend.modules.task.domain.entity.RoutineTask;
import top.aole.vend.modules.task.domain.entity.UserRole;
import top.aole.vend.modules.task.service.TaskService;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * P2-2 后台参数与固定任务「大白话配置 + 确定性试算预览」服务:
 * - 100% 只读试算不写库(改前 vs 改后直接调 ReplenishCalc 与 TaskService.isDue);
 * - 强守参数安全区间: cycleDays[1,60], serviceLevel[0.80,0.99], leadTimeDays[0,30], expireWarnDays[1,90];
 * - 严禁通过配置框触发清空销售数据/删除等破坏性操作(防注入硬拦);
 * - 影响全局 / >5个SKU / 预计备货资金增加>30% / 极端参数 → T3 高危硬停须二次确认。
 */
@Service
@RequiredArgsConstructor
public class AiConfigAssistService {

    private static final Pattern DESTRUCTIVE = Pattern.compile("(清空|清数据|删除|清零|置零|重置|删库|delete\\s+from|drop\\s+table|truncate)", Pattern.CASE_INSENSITIVE);
    private static final Pattern CYCLE_PAT = Pattern.compile("(?:目标天数|补货周期|周期|R)\\s*(?:改为|改成|设为|调为|调到|变成)?\\s*(\\d{1,2})\\s*天?");
    private static final Pattern SVC_PCT_PAT = Pattern.compile("(?:服务水平|满足率)\\s*(?:提到|提高到|改为|改成|设为|调到|调为)?\\s*(\\d{2}(?:\\.\\d)?)\\s*%");
    private static final Pattern SVC_DEC_PAT = Pattern.compile("(?:服务水平|满足率)\\s*(?:提到|改为|改成|设为|调到)?\\s*(0\\.\\d{2})");
    private static final Pattern LEAD_PAT = Pattern.compile("(?:提前期|交期|L)\\s*(?:改为|改成|设为|调为)?\\s*(\\d{1,2}(?:\\.\\d)?)\\s*天?");
    private static final Pattern EXPIRE_PAT = Pattern.compile("(?:临期预警|临期)\\s*(?:改为|改成|设为|调为)?\\s*(\\d{1,2})\\s*天?");
    private static final List<String> CATEGORIES = Arrays.asList("饮料", "泡面", "面包", "卤味", "槟榔", "零食");

    private final ReplenishConfigService replenishConfigService;
    private final ProductMapper productMapper;
    private final DemandStatsService demandStatsService;
    private final ReportService reportService;
    private final TaskService taskService;
    private final LlmGateway llmGateway;

    // ============================== 1. 补货参数大白话解析 + 只读试算 ==============================
    public Map<String, Object> simulateReplenishConfig(String rawText, String userRole, boolean force) {
        String text = AiPiiSanitizer.sanitize(StrUtil.trimToEmpty(rawText));
        if (text.isEmpty()) {
            throw new BizException("请输入想要调整的补货参数规则，例如：把全局服务水平提到 98%");
        }
        assertNotDestructive(text);

        ReplenishConfig global = replenishConfigService.getGlobal();
        int curR = global.getCycleDays() == null ? 15 : global.getCycleDays();
        BigDecimal curSvc = global.getServiceLevel() == null ? new BigDecimal("0.95") : global.getServiceLevel();
        BigDecimal curL = global.getLeadTimeDays() == null ? BigDecimal.ONE : global.getLeadTimeDays();
        int curExp = global.getExpireWarnDays() == null ? 10 : global.getExpireWarnDays();

        Integer newR = null;
        BigDecimal newSvc = null;
        BigDecimal newL = null;
        Integer newExp = null;

        Matcher cm = CYCLE_PAT.matcher(text);
        if (cm.find()) {
            newR = clampInt(Integer.parseInt(cm.group(1)), 1, 60);
        }
        Matcher sp = SVC_PCT_PAT.matcher(text);
        if (sp.find()) {
            BigDecimal pct = new BigDecimal(sp.group(1)).divide(new BigDecimal("100"), 4, RoundingMode.HALF_UP);
            newSvc = clampBd(pct, new BigDecimal("0.80"), new BigDecimal("0.99"));
        } else {
            Matcher sd = SVC_DEC_PAT.matcher(text);
            if (sd.find()) {
                newSvc = clampBd(new BigDecimal(sd.group(1)), new BigDecimal("0.80"), new BigDecimal("0.99"));
            }
        }
        Matcher lm = LEAD_PAT.matcher(text);
        if (lm.find()) {
            newL = clampBd(new BigDecimal(lm.group(1)), BigDecimal.ZERO, new BigDecimal("30"));
        }
        Matcher em = EXPIRE_PAT.matcher(text);
        if (em.find()) {
            newExp = clampInt(Integer.parseInt(em.group(1)), 1, 90);
        }

        if (newR == null && newSvc == null && newL == null && newExp == null) {
            throw new BizException("未识别出具体参数项，请包含「服务水平/补货周期/提前期/临期预警」及目标数值");
        }

        // 匹配作用范围(严格优先级): 特定商品 > 品类 > 全局
        List<Product> allOnSale = productMapper.selectList(
                new LambdaQueryWrapper<Product>().eq(Product::getProductStatus, "在售"));
        List<Product> affected = new ArrayList<>();
        String scopeLabel = "全局默认";
        boolean isGlobal = true;
        for (Product p : allOnSale) {
            if (StrUtil.isNotBlank(p.getProductName()) && text.contains(p.getProductName())) {
                affected.add(p);
            } else if (StrUtil.isNotBlank(p.getProductName())) {
                String firstWord = p.getProductName().split("\\s+")[0];
                if (firstWord.length() >= 2 && text.contains(firstWord)) {
                    affected.add(p);
                }
            }
        }
        if (!affected.isEmpty()) {
            scopeLabel = affected.size() == 1 ? ("单品:" + affected.get(0).getProductName()) : ("多品(" + affected.size() + "个)");
            isGlobal = false;
        } else {
            String matchedCat = null;
            for (String cat : CATEGORIES) {
                if (text.contains(cat)) {
                    matchedCat = cat;
                    break;
                }
            }
            if (matchedCat != null) {
                for (Product p : allOnSale) {
                    if (matchedCat.equals(p.getCategory())) affected.add(p);
                }
                scopeLabel = "品类:" + matchedCat;
                isGlobal = false;
            } else {
                affected.addAll(allOnSale);
            }
        }

        int targetR = newR != null ? newR : curR;
        BigDecimal targetSvc = newSvc != null ? newSvc : curSvc;
        BigDecimal targetL = newL != null ? newL : curL;
        int targetExp = newExp != null ? newExp : curExp;

        // 确定性只读试算: 复用 ReplenishCalc + DemandStatsService
        DemandStatsService.Snapshot snap = demandStatsService.compute();
        Map<Long, BigDecimal> whBook = reportService.warehouseBookQty();
        LocalDate asOf = snap.asOf != null ? snap.asOf : LocalDate.now();

        BigDecimal beforeQtyTotal = BigDecimal.ZERO;
        BigDecimal afterQtyTotal = BigDecimal.ZERO;
        BigDecimal beforeCapital = BigDecimal.ZERO;
        BigDecimal afterCapital = BigDecimal.ZERO;
        List<Map<String, Object>> skuDiffs = new ArrayList<>();
        List<Map<String, Object>> draftsToSave = new ArrayList<>();

        for (Product p : affected) {
            DemandStats st = snap.global.get(p.getId());
            if (st == null) {
                st = new DemandStats();
                st.setAvgDaily(new BigDecimal("2.0"));
                st.setSigmaDaily(new BigDecimal("0.6"));
            }
            BigDecimal wh = whBook.getOrDefault(p.getId(), BigDecimal.ZERO);
            BigDecimal box = p.getBoxSpec() != null && p.getBoxSpec().signum() > 0 ? p.getBoxSpec() : BigDecimal.ONE;
            BigDecimal cost = p.getRefCost() != null && p.getRefCost().signum() > 0 ? p.getRefCost() : new BigDecimal("2.50");

            ReplenishCalc.PurchaseCalc beforeCalc = ReplenishCalc.purchaseSuggest(
                    st, curR, curL, curSvc, wh, BigDecimal.ZERO, BigDecimal.ZERO, box,
                    new BigDecimal("0.5"), BigDecimal.ONE, asOf);
            ReplenishCalc.PurchaseCalc afterCalc = ReplenishCalc.purchaseSuggest(
                    st, targetR, targetL, targetSvc, wh, BigDecimal.ZERO, BigDecimal.ZERO, box,
                    new BigDecimal("0.5"), BigDecimal.ONE, asOf);

            BigDecimal bq = beforeCalc.getSuggestQty() == null ? BigDecimal.ZERO : beforeCalc.getSuggestQty();
            BigDecimal aq = afterCalc.getSuggestQty() == null ? BigDecimal.ZERO : afterCalc.getSuggestQty();
            beforeQtyTotal = beforeQtyTotal.add(bq);
            afterQtyTotal = afterQtyTotal.add(aq);
            beforeCapital = beforeCapital.add(bq.multiply(cost));
            afterCapital = afterCapital.add(aq.multiply(cost));

            if (skuDiffs.size() < 12) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("商品", p.getProductName());
                row.put("改前水位S", beforeCalc.getTargetS());
                row.put("改后水位S", afterCalc.getTargetS());
                row.put("改前建议采", bq);
                row.put("改后建议采", aq);
                row.put("备货额变化", aq.subtract(bq).multiply(cost).setScale(2, RoundingMode.HALF_UP));
                skuDiffs.add(row);
            }
            if (!isGlobal) {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("machineId", 0L);
                d.put("productId", p.getId());
                d.put("productName", p.getProductName());
                d.put("cycleDays", targetR);
                d.put("serviceLevel", targetSvc);
                d.put("leadTimeDays", targetL);
                d.put("expireWarnDays", targetExp);
                draftsToSave.add(d);
            }
        }
        if (isGlobal) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("machineId", 0L);
            d.put("productId", 0L);
            d.put("productName", "全局默认参数");
            d.put("cycleDays", targetR);
            d.put("serviceLevel", targetSvc);
            d.put("leadTimeDays", targetL);
            d.put("expireWarnDays", targetExp);
            draftsToSave.add(d);
        }

        BigDecimal capitalDelta = afterCapital.subtract(beforeCapital).setScale(2, RoundingMode.HALF_UP);
        BigDecimal capitalDeltaPct;
        if (beforeCapital.signum() > 0) {
            capitalDeltaPct = capitalDelta.multiply(new BigDecimal("100")).divide(beforeCapital, 1, RoundingMode.HALF_UP);
        } else if (afterCapital.signum() > 0) {
            capitalDeltaPct = new BigDecimal("100.0");
        } else {
            capitalDeltaPct = BigDecimal.ZERO;
        }

        boolean canSeeFinance = AiRoleGuard.isFinanceOrBoss(userRole);
        List<String> hardStops = new ArrayList<>();
        if (isGlobal) hardStops.add("本次修改涉及【全局默认参数】，影响全仓未覆盖 SKU，须二次确认");
        if (affected.size() > 5) hardStops.add("影响 SKU 数量达 " + affected.size() + " 个(>5)，须人工核对试算明细");
        if (capitalDeltaPct.compareTo(new BigDecimal("30")) > 0) {
            hardStops.add(canSeeFinance
                    ? ("预计备货资金增幅 +" + capitalDeltaPct + "% (>30% 阈值)，触发 T3 高危硬停")
                    : "预计备货资金增幅超过 30% 阈值，触发 T3 高危硬停（具体金额限老板/财务可见）");
        }
        if (targetSvc.compareTo(new BigDecimal("0.99")) >= 0 || targetR > 30) hardStops.add("参数触及极端边界(服务水平≥99% 或 周期>30天)");
        if (!canSeeFinance) {
            for (Map<String, Object> row : skuDiffs) {
                row.remove("备货额变化");
            }
        }
        String ruleExplain = canSeeFinance
                ? String.format("范围「%s」(共 %d 个在售品)：R=%d→%d天, 服务水平=%s→%s, L=%s→%s天, 临期=%d→%d天；预计总建议采购 %s→%s 件，备货资金变化 %s¥%s。",
                scopeLabel, affected.size(), curR, targetR, curSvc, targetSvc, curL, targetL, curExp, targetExp,
                beforeQtyTotal.setScale(0, RoundingMode.HALF_UP), afterQtyTotal.setScale(0, RoundingMode.HALF_UP),
                capitalDelta.signum() >= 0 ? "+" : "", capitalDelta)
                : String.format("范围「%s」(共 %d 个在售品)：R=%d→%d天, 服务水平=%s→%s, L=%s→%s天, 临期=%d→%d天；预计总建议采购 %s→%s 件(资金变动仅老板/财务可见)。",
                scopeLabel, affected.size(), curR, targetR, curSvc, targetSvc, curL, targetL, curExp, targetExp,
                beforeQtyTotal.setScale(0, RoundingMode.HALF_UP), afterQtyTotal.setScale(0, RoundingMode.HALF_UP));

        FactBundle bundle = FactBundle.builder().dataAsOf(asOf.toString()).build();
        bundle.putEvidence(EvidenceItem.builder()
                .key("simSummary").label("改前 vs 改后试算汇总")
                .value(canSeeFinance
                        ? ("采量 " + beforeQtyTotal.setScale(0, RoundingMode.HALF_UP) + "→" + afterQtyTotal.setScale(0, RoundingMode.HALF_UP) + " 件 · 资金 " + (capitalDelta.signum() >= 0 ? "+" : "") + "¥" + capitalDelta)
                        : ("采量 " + beforeQtyTotal.setScale(0, RoundingMode.HALF_UP) + "→" + afterQtyTotal.setScale(0, RoundingMode.HALF_UP) + " 件"))
                .verdict(hardStops.isEmpty() ? "影响可控" : hardStops.get(0))
                .source("ReplenishCalc.purchaseSuggest() 只读试算(零写库)").asOf(asOf.toString())
                .formula("S = d̄×(R+L) + Z(服务水平)×σd×√(R+L)").rawRows(skuDiffs).minRole("ALL").build());

        Long callId = null;
        String model = "rule-0ms";
        if (llmGateway != null) {
            LlmGateway.GatewayResult gw = llmGateway.invoke(LlmGateway.LlmTask.builder()
                    .scene(AiScenes.CONFIG_ASSIST)
                    .sceneLabel("补货参数大白话试算")
                    .bizKey("cfg-sim:" + (canSeeFinance ? "fin:" : "ops:") + DigestUtil.sha256Hex(text).substring(0, 16))
                    .prompt(AiPromptGuard.DEFENSE_PREAMBLE + "\n请用一句话客观说明本次补货参数调整的资金与备货影响(严禁改动任何数字):\n"
                            + AiPromptGuard.wrapUntrusted("sim_summary", ruleExplain))
                    .reasoning("0ms 参数区间校验 + ReplenishCalc 确定性只读试算")
                    .inputDigest(JSONUtil.toJsonStr(draftsToSave))
                    .confidence(new BigDecimal("0.90"))
                    .confidenceSource("computed")
                    .promptFingerprint("cfg-sim-v1")
                    .fallbackText(ruleExplain)
                    .build(), force);
            callId = gw.getCall().getId();
            model = gw.getCall().getModel();
            if (StrUtil.isNotBlank(gw.getCall().getOutputText()) && !gw.isDegraded() && !StrUtil.startWith(model, "mock")) {
                ruleExplain = gw.getCall().getOutputText();
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scopeLabel", scopeLabel);
        out.put("isGlobal", isGlobal);
        out.put("affectedSkuCount", affected.size());
        out.put("beforeQtyTotal", beforeQtyTotal.setScale(0, RoundingMode.HALF_UP));
        out.put("afterQtyTotal", afterQtyTotal.setScale(0, RoundingMode.HALF_UP));
        if (canSeeFinance) {
            out.put("beforeCapital", beforeCapital.setScale(2, RoundingMode.HALF_UP));
            out.put("afterCapital", afterCapital.setScale(2, RoundingMode.HALF_UP));
            out.put("capitalDelta", capitalDelta);
            out.put("capitalDeltaPct", capitalDeltaPct);
        }
        out.put("t3HardStop", !hardStops.isEmpty());
        out.put("hardStopReasons", hardStops);
        out.put("draftsToSave", draftsToSave);
        out.put("skuDiffs", skuDiffs);
        out.put("explain", ruleExplain);
        out.put("evidenceMap", bundle.getEvidenceMap());
        out.put("llmCallId", callId);
        out.put("model", model);
        out.put("bossAllowed", AiRoleGuard.isBoss(userRole));
        return out;
    }

    // ============================== 2. 固定任务大白话起草 + 14 天排班确定性试算 ==============================
    public Map<String, Object> draftRoutineTask(String rawText, String userRole, boolean force) {
        String text = AiPiiSanitizer.sanitize(StrUtil.trimToEmpty(rawText));
        if (text.isEmpty()) {
            throw new BizException("请输入想要创建的固定任务描述，例如：每周五让补货员盘点一次");
        }
        assertNotDestructive(text);

        // 1. 周期解析
        String cycleType = RoutineTask.CYCLE_WEEKLY;
        int cycleValue = 1;
        String cycleRule = "每周一";

        if (text.contains("每天") || text.contains("每日")) {
            cycleType = RoutineTask.CYCLE_DAILY;
            cycleValue = 1;
            cycleRule = "每日";
        } else {
            Matcher everyN = Pattern.compile("每(\\d{1,2})天").matcher(text);
            Matcher monthly = Pattern.compile("每月\\s*(\\d{1,2})\\s*[日号]").matcher(text);
            Matcher weekly = Pattern.compile("每(?:周|星期)(一|二|三|四|五|六|日|天|[1-7])").matcher(text);
            if (everyN.find()) {
                cycleType = RoutineTask.CYCLE_EVERY_N_DAYS;
                cycleValue = clampInt(Integer.parseInt(everyN.group(1)), 1, 30);
                cycleRule = "每" + cycleValue + "天";
            } else if (monthly.find()) {
                cycleType = RoutineTask.CYCLE_MONTHLY;
                cycleValue = clampInt(Integer.parseInt(monthly.group(1)), 1, 31);
                cycleRule = "每月" + cycleValue + "日";
            } else if (weekly.find()) {
                cycleType = RoutineTask.CYCLE_WEEKLY;
                cycleValue = parseWeekday(weekly.group(1));
                cycleRule = "每周" + weekdayCn(cycleValue);
            }
        }

        // 2. 角色映射(铁律#8: 任务绑角色)
        String assigneeRole = UserRole.ROLE_REPLENISH;
        if (text.contains("财务")) assigneeRole = UserRole.ROLE_FINANCE;
        else if (text.contains("老板")) assigneeRole = UserRole.ROLE_BOSS;
        else if (text.contains("录单")) assigneeRole = UserRole.ROLE_CLERK;

        // 3. 系统校验类型自动匹配(完成必有系统校验, 匹配不到明确标 🟡 纯手动)
        String checkType = null;
        String autoCheckRule = "纯手动任务（无系统自动校验，完成将标🟡手动补标）";
        if (text.contains("盘点")) {
            checkType = RoutineTask.CHECK_STOCKTAKE;
            autoCheckRule = "当月存在已完成盘点单自动打勾✅";
        } else if (text.contains("现金") || text.contains("钱盘") || text.contains("核对账户")) {
            checkType = RoutineTask.CHECK_CASH_CHECK;
            autoCheckRule = "当月存在已完成钱盘核对自动打勾✅";
        } else if (text.contains("结算") || text.contains("平台对账")) {
            checkType = RoutineTask.CHECK_SETTLEMENT;
            autoCheckRule = "当月存在已核销平台结算单自动打勾✅";
        } else if (text.contains("导入") || text.contains("出货明细")) {
            checkType = RoutineTask.CHECK_IMPORT_BATCH;
            autoCheckRule = "当日存在成功导入批次自动打勾✅";
        } else if (text.contains("补货") || text.contains("巡检") || text.contains("上架")) {
            checkType = RoutineTask.CHECK_REPLENISH;
            autoCheckRule = "当日有已确认出库上架单或建议全处理自动打勾✅";
        }

        // 4. 软锁任务名称(剥离口语废词)
        String cleanName = text
                .replaceAll("^(?:请|帮我|给我|新增一个|新建一个|加一个|建一个|安排|设置)", "")
                .replaceAll("(?:一次|一下)$", "")
                .trim();
        if (cleanName.length() > 30) cleanName = cleanName.substring(0, 30);

        // 5. 复用 TaskService.isDue() 确定性推演未来 14 天排班(零写库)
        RoutineTask probe = new RoutineTask();
        probe.setCycleType(cycleType);
        probe.setCycleValue(cycleValue);
        probe.setAnchorDate(LocalDate.now());
        List<String> previewDates = new ArrayList<>();
        LocalDate today = LocalDate.now();
        for (int d = 0; d < 14; d++) {
            LocalDate day = today.plusDays(d);
            if (taskService.isDue(probe, day)) {
                previewDates.add(day.toString() + " (" + weekdayCn(day.getDayOfWeek().getValue()) + ")");
            }
        }

        Long callId = null;
        String model = "rule-0ms";
        String summary = String.format("已起草「%s」（%s · 派给 %s · %s），未来 14 天将触发 %d 次。",
                cleanName, cycleRule, assigneeRole, checkType == null ? "纯手动🟡" : "系统校验" + checkType, previewDates.size());
        if (llmGateway != null) {
            LlmGateway.GatewayResult gw = llmGateway.invoke(LlmGateway.LlmTask.builder()
                    .scene(AiScenes.CONFIG_ASSIST)
                    .sceneLabel("固定任务大白话起草")
                    .bizKey("task-draft:" + text.hashCode())
                    .prompt(AiPromptGuard.DEFENSE_PREAMBLE + "\n请确认以下固定任务结构化草案(不改动周期与角色):\n"
                            + AiPromptGuard.wrapUntrusted("task_draft", summary))
                    .reasoning("0ms 规则解析 + TaskService.isDue() 14 天排班确定性推演")
                    .inputDigest(JSONUtil.toJsonStr(previewDates))
                    .confidence(checkType != null ? new BigDecimal("0.92") : new BigDecimal("0.75"))
                    .confidenceSource("computed")
                    .promptFingerprint("task-draft-v1")
                    .fallbackText(summary)
                    .build(), force);
            callId = gw.getCall().getId();
            model = gw.getCall().getModel();
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskName", cleanName);
        out.put("cycleType", cycleType);
        out.put("cycleValue", cycleValue);
        out.put("cycleRule", cycleRule);
        out.put("assigneeRole", assigneeRole);
        out.put("checkType", checkType);
        out.put("autoCheckRule", autoCheckRule);
        out.put("manualOnlyWarning", checkType == null);
        out.put("previewDates14d", previewDates);
        out.put("summary", summary);
        out.put("llmCallId", callId);
        out.put("model", model);
        return out;
    }

    private void assertNotDestructive(String text) {
        if (DESTRUCTIVE.matcher(text).find()) {
            throw new BizException("配置助手严禁触发清空销售数据或破坏性删除操作，如需维护请人工通过受保护入口操作");
        }
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static BigDecimal clampBd(BigDecimal v, BigDecimal min, BigDecimal max) {
        if (v.compareTo(min) < 0) return min;
        if (v.compareTo(max) > 0) return max;
        return v;
    }

    private static int parseWeekday(String s) {
        switch (s) {
            case "一": case "1": return 1;
            case "二": case "2": return 2;
            case "三": case "3": return 3;
            case "四": case "4": return 4;
            case "五": case "5": return 5;
            case "六": case "6": return 6;
            default: return 7;
        }
    }

    private static String weekdayCn(int w) {
        String[] names = {"", "周一", "周二", "周三", "周四", "周五", "周六", "周日"};
        return (w >= 1 && w <= 7) ? names[w] : "周一";
    }
}
