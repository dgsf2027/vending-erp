package top.aole.vend.modules.stocktake.service;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import top.aole.vend.common.exception.BizException;
import top.aole.vend.modules.ai.domain.AiScenes;
import top.aole.vend.modules.ai.service.AiPiiSanitizer;
import top.aole.vend.modules.ai.service.AiPromptGuard;
import top.aole.vend.modules.ai.service.InsightService;
import top.aole.vend.modules.ai.service.LlmGateway;
import top.aole.vend.modules.stocktake.domain.entity.StocktakeItem;
import top.aole.vend.modules.stocktake.dto.StocktakeDtos;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * P1-3 盘点手机端口语报差异速录 + 五步向导 AI 归因推荐 + 损耗反哺补货参数预览:
 * - 全部严格只读/草稿预填,绝不自动提交或过账盘点单,绝不绕过 >¥50 老板确认硬停,绝不自动修改 replenish_config。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StocktakeAiAssistService {

    private final StocktakeService stocktakeService;
    private final InsightService insightService;
    private final LlmGateway llmGateway;
    private final JdbcTemplate jdbcTemplate;

    private static final Pattern DIFF_CLAUSE = Pattern.compile(
            "(?:([A-Za-z]\\d{1,3})\\s*)?([\\u4e00-\\u9fa5A-Za-z0-9]+?)\\s*(少了|少|亏|多出|多了|多|实盘)\\s*(\\d+(?:\\.\\d+)?)\\s*(?:瓶|罐|袋|盒|桶|包|件)?(.*)");

    /** 0ms 手机端一句话报差异速录解析(仅返回草稿预填,零写库) */
    public Map<String, Object> parseDiffText(Long stocktakeId, String rawText) {
        if (StrUtil.isBlank(rawText)) {
            throw new BizException("请先输入或语音录入盘点差异");
        }
        StocktakeDtos.DetailResp detail = stocktakeService.detail(stocktakeId);
        List<StocktakeDtos.ItemRow> items = detail.getItems();
        String clean = AiPiiSanitizer.sanitize(rawText.trim());
        String[] parts = clean.replace("，", ",").replace("；", ",").replace("。", ",").split("[,\\n]+");

        List<Map<String, Object>> parsed = new ArrayList<>();
        List<String> unmatched = new ArrayList<>();

        for (String p : parts) {
            String line = p.trim();
            if (line.isEmpty()) continue;
            Matcher m = DIFF_CLAUSE.matcher(line);
            if (!m.find()) {
                unmatched.add(line);
                continue;
            }
            String slotHint = StrUtil.trimToEmpty(m.group(1));
            String nameHint = StrUtil.trimToEmpty(m.group(2));
            String op = m.group(3);
            BigDecimal num = new BigDecimal(m.group(4));
            String tail = StrUtil.trimToEmpty(m.group(5));

            StocktakeDtos.ItemRow hit = findItem(items, slotHint, nameHint);
            if (hit == null) {
                unmatched.add(line + "(本盘点单未找到对应货道/商品)");
                continue;
            }
            BigDecimal book = hit.getBookQty() == null ? BigDecimal.ZERO : hit.getBookQty();
            BigDecimal actual;
            if ("实盘".equals(op)) {
                actual = num.max(BigDecimal.ZERO);
            } else if (op.startsWith("少") || op.startsWith("亏")) {
                actual = book.subtract(num).max(BigDecimal.ZERO);
            } else {
                actual = book.add(num);
            }
            String reason = inferReason(tail + " " + line, actual.compareTo(book) < 0);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("productId", hit.getProductId());
            row.put("productName", hit.getProductName());
            row.put("slotNo", hit.getSlotNo());
            row.put("bookQty", book);
            row.put("suggestedActual", actual);
            row.put("suggestedReason", reason);
            row.put("clause", line);
            parsed.add(row);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("stocktakeId", stocktakeId);
        out.put("parsed", parsed);
        out.put("unmatched", unmatched);
        out.put("sourceMode", "rule-0ms");
        return out;
    }

    /** 五步向导第 1-2 步 AI 辅助归因(同源绑定 precheck 事实,>¥50 严格标 T3 老板确认) */
    public Map<String, Object> attribution(Long stocktakeId, boolean force) {
        StocktakeDtos.DetailResp detail = stocktakeService.detail(stocktakeId);
        StocktakeDtos.PrecheckResp pre = stocktakeService.precheck(stocktakeId);

        Set<Long> offlineProductIds = new HashSet<>();
        if (pre.getOfflineSales() != null) {
            for (StocktakeDtos.OfflineSaleRow os : pre.getOfflineSales()) {
                if (os.getProductId() != null) offlineProductIds.add(os.getProductId());
            }
        }
        boolean hasUnimportedHint = pre.getHints() != null && pre.getHints().stream().anyMatch(h -> h != null && !h.contains("无漏导") && !h.contains("账没错") && (h.contains("漏导") || h.contains("未导") || h.contains("待确认")));

        List<Map<String, Object>> recommendations = new ArrayList<>();
        int bigDiffCount = 0;
        for (StocktakeDtos.ItemRow it : detail.getItems()) {
            BigDecimal book = it.getBookQty() == null ? BigDecimal.ZERO : it.getBookQty();
            BigDecimal act = it.getActualQty() == null ? book : it.getActualQty();
            BigDecimal diff = act.subtract(book);
            if (diff.signum() == 0) continue;

            BigDecimal diffAmt = it.getDiffAmount() == null ? BigDecimal.ZERO : it.getDiffAmount().abs();
            boolean over50 = diffAmt.compareTo(new BigDecimal("50")) > 0;
            if (over50) bigDiffCount++;

            String recReason;
            boolean recOfflineExempt = false;
            boolean recClaim = false;
            String evidence;
            BigDecimal conf;

            if (offlineProductIds.contains(it.getProductId())) {
                recReason = StocktakeItem.REASON_INPUT_ERROR;
                recOfflineExempt = true;
                evidence = "【未记线下】precheck 命中近7天该SKU线下直转补录记录，已映射为合法原因「录入错误」，建议勾选「线下豁免」不计入损耗";
                conf = new BigDecimal("0.92");
            } else if (book.signum() < 0) {
                recReason = StocktakeItem.REASON_INPUT_ERROR;
                evidence = "【错账】账面数为负(" + book + ")，属缺历史盘点锚点，已映射为「录入错误」，确认后将自动校准快照锚点";
                conf = new BigDecimal("0.88");
            } else if (hasUnimportedHint && diff.signum() < 0) {
                recReason = StocktakeItem.REASON_INPUT_ERROR;
                evidence = "【疑似漏导账】precheck 提示近期可能存在未导入出货批次，已映射为「录入错误」，请先核查导入中心再定损耗";
                conf = new BigDecimal("0.78");
            } else if (diff.signum() < 0) {
                String existing = StrUtil.trimToEmpty(it.getDiffReason());
                recReason = StocktakeItem.VALID_REASONS.contains(existing) ? existing : StocktakeItem.REASON_SWALLOW;
                recClaim = StocktakeItem.REASON_SWALLOW.equals(recReason) || StocktakeItem.REASON_THEFT.equals(recReason);
                evidence = recClaim ? "排除近7天线下补录与错账后仍盘亏，建议第4步同步发起索赔" : "请结合现场货道检查确认具体原因";
                conf = new BigDecimal("0.72");
            } else {
                recReason = StocktakeItem.REASON_COUNT_ERROR;
                evidence = "实盘多于账面(盘盈+" + diff + ")，多为前期漏录补货、赠品混放或复盘误差";
                conf = new BigDecimal("0.76");
            }

            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("productId", it.getProductId());
            rec.put("productName", it.getProductName());
            rec.put("diffQty", diff);
            rec.put("diffAmount", diffAmt);
            rec.put("over50BossHardStop", over50);
            rec.put("suggestedReason", recReason);
            rec.put("recommendOfflineExempt", recOfflineExempt);
            rec.put("recommendClaim", recClaim);
            rec.put("confidence", conf);
            rec.put("evidence", evidence);
            recommendations.add(rec);
        }

        String summaryDraft = recommendations.isEmpty()
                ? "本盘点单账实全符，无需归因。"
                : String.format("共 %d 行差异(其中 %d 行单笔>¥50 须老板确认)：已结合近7天导入、单据与线下补录记录给出逐行归因建议。",
                    recommendations.size(), bigDiffCount);

        Long callId = null;
        String model = "rule-0ms";
        if (llmGateway != null) {
            LlmGateway.GatewayResult gw = llmGateway.invoke(LlmGateway.LlmTask.builder()
                    .scene(AiScenes.EXPLAIN)
                    .sceneLabel("盘点差异归因建议")
                    .bizKey("st-attr:" + stocktakeId)
                    .prompt(AiPromptGuard.DEFENSE_PREAMBLE + "\n请将以下盘点差异预检汇总润色为一两句核对提示(绝不改动金额/行数):\n"
                            + AiPromptGuard.wrapUntrusted("st_summary", summaryDraft))
                    .reasoning("确定性结合 precheck(近7天导入/单据/线下补录)+账面负值检查生成归因建议")
                    .inputDigest(JSONUtil.toJsonStr(recommendations))
                    .confidence(new BigDecimal("0.85"))
                    .confidenceSource("computed")
                    .promptFingerprint("st-attr-v1")
                    .fallbackText(summaryDraft)
                    .build(), force);
            callId = gw.getCall().getId();
            model = gw.getCall().getModel();
            if (StrUtil.isNotBlank(gw.getCall().getOutputText()) && !gw.isDegraded() && !StrUtil.startWith(model, "mock")) {
                summaryDraft = gw.getCall().getOutputText();
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("stocktakeId", stocktakeId);
        out.put("summary", summaryDraft);
        out.put("bigDiffCount", bigDiffCount);
        out.put("recommendations", recommendations);
        out.put("llmCallId", callId);
        out.put("model", model);
        return out;
    }

    /** 损耗趋势解读 + 过期报损反哺补货参数只读预览(点亮 Stocktake.vue:925 灰占位,绝不自动写参数) */
    public Map<String, Object> lossFeedback(boolean force) {
        Map<String, Object> insight = insightService.generate(InsightService.SCENE_STOCKTAKE, force);
        List<Map<String, Object>> paramHints = new ArrayList<>();
        try {
            List<Map<String, Object>> expiredRows = jdbcTemplate.queryForList(
                    "SELECT p.id AS productId, p.product_name AS productName, p.min_display_qty AS curMinDisplay, "
                            + "SUM(-i.diff_qty) AS expiredQty, SUM(-COALESCE(i.diff_amount, 0)) AS expiredAmt "
                            + "FROM yc_vend_stocktake_item i "
                            + "JOIN yc_vend_stocktake s ON s.id=i.stocktake_id "
                            + "JOIN yc_vend_product p ON p.id=i.product_id "
                            + "WHERE i.is_deleted=0 AND s.is_deleted=0 AND s.st_status='已完成' "
                            + "AND i.diff_qty < 0 AND i.offline_exempt=0 AND i.diff_reason='过期报损' "
                            + "GROUP BY p.id, p.product_name, p.min_display_qty "
                            + "ORDER BY expiredAmt DESC LIMIT 5");
            for (Map<String, Object> r : expiredRows) {
                BigDecimal cur = r.get("curMinDisplay") == null ? new BigDecimal("10") : new BigDecimal(r.get("curMinDisplay").toString());
                BigDecimal suggested = cur.multiply(new BigDecimal("0.7")).setScale(0, RoundingMode.DOWN).max(new BigDecimal("2"));
                Map<String, Object> hint = new LinkedHashMap<>();
                hint.put("productId", r.get("productId"));
                hint.put("productName", r.get("productName"));
                hint.put("expiredQty", r.get("expiredQty"));
                hint.put("expiredAmt", r.get("expiredAmt"));
                hint.put("currentMinDisplay", cur);
                hint.put("suggestedMinDisplay", suggested);
                hint.put("note", "连续过期报损：建议把机内上限从 " + cur + " 预览下调至 " + suggested + "（仅预览，需人工确认生效）");
                paramHints.add(hint);
            }
        } catch (RuntimeException ex) { log.warn("[StocktakeAiAssist] 过期损耗回查降级跳过: {}", ex.getMessage()); }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("insight", insight);
        out.put("paramHints", paramHints);
        return out;
    }

    private StocktakeDtos.ItemRow findItem(List<StocktakeDtos.ItemRow> items, String slotHint, String nameHint) {
        if (items == null) return null;
        if (!slotHint.isEmpty()) {
            for (StocktakeDtos.ItemRow it : items) {
                if (slotHint.equalsIgnoreCase(StrUtil.trimToEmpty(it.getSlotNo()))) return it;
            }
        }
        if (!nameHint.isEmpty()) {
            for (StocktakeDtos.ItemRow it : items) {
                String pn = StrUtil.trimToEmpty(it.getProductName());
                if (!pn.isEmpty() && (pn.contains(nameHint) || nameHint.contains(pn))) return it;
            }
        }
        return null;
    }

    private String inferReason(String text, boolean isLoss) {
        if (text.contains("吞货") || text.contains("掉货") || text.contains("卡货")) return StocktakeItem.REASON_SWALLOW;
        if (text.contains("过期") || text.contains("变质") || text.contains("破损")) return StocktakeItem.REASON_EXPIRE;
        if (text.contains("被盗") || text.contains("偷")) return StocktakeItem.REASON_THEFT;
        if (text.contains("线下") || text.contains("直转") || text.contains("漏导") || text.contains("录入") || text.contains("错账")) return StocktakeItem.REASON_INPUT_ERROR;
        if (text.contains("盘错") || text.contains("数错") || text.contains("盘点")) return StocktakeItem.REASON_COUNT_ERROR;
        return isLoss ? StocktakeItem.REASON_SWALLOW : StocktakeItem.REASON_COUNT_ERROR;
    }
}
