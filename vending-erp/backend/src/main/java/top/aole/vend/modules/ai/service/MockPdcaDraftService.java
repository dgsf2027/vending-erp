package top.aole.vend.modules.ai.service;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import top.aole.vend.common.config.LlmProperties;
import top.aole.vend.modules.ai.domain.AiScenes;
import top.aole.vend.modules.ai.domain.IPdcaDraftService;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 接入点#7 · PDCA 改进任务起草 (P1-3 升级):
 * - 确定性规则按大白话/红灯指标推荐合法 PdcaMetricService metricKey 与来源环节;
 * - 8200 在线时走 LlmGateway 精修(去掉 [MOCK] 前缀,防提示词注入+脱敏), 离线 0ms 退回规则模板。
 */
@Service
@RequiredArgsConstructor
public class MockPdcaDraftService implements IPdcaDraftService {

    private final LlmGateway llmGateway;
    private final LlmProperties llmProperties;

    @Override
    public PdcaDraftResult draft(PdcaDraftReq req) {
        String rawMetric = StrUtil.blankToDefault(req.getMetricName(), "该指标");
        String ctx = AiPiiSanitizer.sanitize(StrUtil.trimToEmpty(req.getContext()));
        String scope = AiPiiSanitizer.sanitize(StrUtil.trimToEmpty(req.getScope()));
        BigDecimal target = req.getTargetValue();

        String combined = rawMetric + " " + scope + " " + ctx;
        String metricKey = inferMetricKey(combined);
        String scene = inferScene(combined, scope);

        boolean configured = llmProperties != null && llmProperties.isConfigured();
        String prefix = configured ? "" : "[MOCK] ";
        String measureTitle = String.format("%s【%s】改进「%s」%s",
                prefix, scene, rawMetric, scope.isEmpty() ? "" : (" · " + scope));
        String measureDetail = String.format(
                "%s 当前 %s，目标 %s。建议动作：①先查账与原始流水排除漏导入/错录；②针对「%s」落地具体整改（调整机内上限/优化货道/催办差异）；③14 天后到期自动回查指标是否收敛。",
                rawMetric,
                req.getActualValue() == null ? "待核实" : req.getActualValue(),
                target == null ? "按行业健康线" : target,
                scene);

        List<VerifyMetric> metrics = new ArrayList<>();
        metrics.add(VerifyMetric.builder()
                .name(rawMetric)
                .target(target)
                .note("到期自动回查：应达到或优于目标值").build());

        String draft = measureTitle + " —— " + measureDetail;
        JSONObject digest = new JSONObject()
                .set("metricName", rawMetric)
                .set("metricKey", metricKey)
                .set("scene", scene)
                .set("actualValue", req.getActualValue())
                .set("targetValue", target)
                .set("scope", scope)
                .set("context", ctx);

        LlmGateway.GatewayResult result = llmGateway.invoke(LlmGateway.LlmTask.builder()
                .scene(AiScenes.PDCA)
                .sceneLabel("PDCA起草:" + rawMetric)
                .bizKey(req.getBizKey() == null ? "adhoc:" + rawMetric + ":" + ctx.hashCode() : req.getBizKey())
                .prompt(AiPromptGuard.DEFENSE_PREAMBLE + "\n你是精益改进顾问。以下 C 指标红灯由规则引擎判定(数字不许改),"
                        + "请起草 2-3 条可执行的整改措施(不要编造新指标值)。\n"
                        + AiPromptGuard.wrapUntrusted("pdca_draft", draft) + "\n"
                        + AiPromptGuard.wrapUntrusted("pdca_context", digest.toString()))
                .reasoning("pdca 规则引擎判红灯(LLM 未参与判定):" + rawMetric + " 实际 "
                        + req.getActualValue() + " vs 目标 " + target + " -> 推荐指标键=" + metricKey)
                .inputDigest(digest.toString())
                .confidence(new BigDecimal("0.82"))
                .confidenceSource("fixed")
                .promptFingerprint("pdca-draft-v2")
                .fallbackText(draft)
                .build(), req.isForce());

        return PdcaDraftResult.builder()
                .measureTitle(measureTitle)
                .measureDetail((result.isDegraded() || StrUtil.startWith(result.getCall().getModel(), "mock")
                        || StrUtil.isBlank(result.getCall().getOutputText()))
                        ? draft : result.getCall().getOutputText())
                .verifyMetrics(metrics)
                .suggestDueDays(14)
                .llmCallId(result.getCall().getId())
                .cacheHit(result.isCacheHit())
                .model(result.getCall().getModel())
                .suggestedMetricKey(metricKey)
                .suggestedScene(scene)
                .build();
    }

    private String inferMetricKey(String text) {
        if (text.contains("吞货") || text.contains("损耗") || text.contains("过期") || text.contains("被盗")) return "stocktake.loss_amount";
        if (text.contains("账实") || text.contains("符合率")) return "stocktake.match_rate";
        if (text.contains("售罄") || text.contains("缺货")) return "replenish.stockout_rate";
        if (text.contains("带回")) return "replenish.takeback_rate";
        if (text.contains("进价") || text.contains("涨价")) return "purchase.price_mom";
        if (text.contains("采购") || text.contains("实收差")) return "purchase.receipt_diff_rate";
        if (text.contains("结算") || text.contains("对账")) return "settle.diff_rate";
        if (text.contains("毛利")) return "profit.gross_rate";
        return "stocktake.loss_amount";
    }

    private String inferScene(String text, String scope) {
        if (StrUtil.isNotBlank(scope) && (scope.equals("补货") || scope.equals("采购") || scope.equals("盘点")
                || scope.equals("资金") || scope.equals("销售") || scope.equals("任务"))) {
            return scope;
        }
        if (text.contains("补货") || text.contains("带回") || text.contains("售罄") || text.contains("缺货")) return "补货";
        if (text.contains("采购") || text.contains("进价") || text.contains("供应商")) return "采购";
        if (text.contains("结算") || text.contains("资金") || text.contains("电费") || text.contains("索赔")) return "资金";
        if (text.contains("毛利") || text.contains("销量")) return "销售";
        return "盘点";
    }
}
