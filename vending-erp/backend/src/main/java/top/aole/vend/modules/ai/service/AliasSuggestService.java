package top.aole.vend.modules.ai.service;

import cn.hutool.core.text.TextSimilarity;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import top.aole.vend.common.config.LlmProperties;
import top.aole.vend.modules.ai.domain.AiScenes;
import top.aole.vend.modules.ai.domain.entity.AiPolicy;
import top.aole.vend.modules.basedata.application.AliasService;
import top.aole.vend.modules.basedata.application.ProductNameNormalizer;
import top.aole.vend.modules.basedata.domain.entity.AliasPending;
import top.aole.vend.modules.basedata.domain.entity.Product;
import top.aole.vend.modules.basedata.infrastructure.mapper.AliasPendingMapper;
import top.aole.vend.modules.basedata.infrastructure.mapper.ProductMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class AliasSuggestService {

    public static final String POLICY_SCENE = "alias_auto_bind";

    private final AliasPendingMapper aliasPendingMapper;
    private final ProductMapper productMapper;
    private final LlmGateway llmGateway;
    private final LlmProperties llmProperties;
    private final AiGovernanceService aiGovernanceService;
    private final AliasService aliasService;

    @Data
    @AllArgsConstructor
    public static class Candidate {
        private Long productId;
        private String productName;
        private BigDecimal score;
        private String reason;
        private boolean exactBarcode;
    }

    public Map<String, Object> suggestAll(boolean force) {
        List<AliasPending> pendings = aliasPendingMapper.selectList(
                new LambdaQueryWrapper<AliasPending>().eq(AliasPending::getPendingStatus, "待绑定"));
        List<Product> products = productMapper.selectList(
                new LambdaQueryWrapper<Product>().ne(Product::getProductStatus, "停售"));

        Map<String, Integer> barcodeCount = new LinkedHashMap<>();
        Map<Long, Product> productMap = new LinkedHashMap<>();
        for (Product p : products) {
            productMap.put(p.getId(), p);
            String bc = StrUtil.trimToEmpty(p.getBarcode());
            if (!bc.isEmpty() && p.getStockOwnerId() == null) {
                barcodeCount.put(bc, barcodeCount.getOrDefault(bc, 0) + 1);
            }
        }

        String policyMode = aiGovernanceService == null
                ? AiPolicy.MODE_OFF
                : aiGovernanceService.effectiveMode(POLICY_SCENE);

        int suggested = 0;
        int noMatch = 0;
        int shadowEligible = 0;
        int autoBound = 0;

        for (AliasPending pending : pendings) {
            List<Candidate> candidates = recallCandidates(pending, products);
            if (candidates.isEmpty()) {
                noMatch++;
                continue;
            }
            Candidate best = candidates.get(0);
            StringBuilder reasoning = new StringBuilder("规则打分明细: ");
            for (int i = 0; i < candidates.size(); i++) {
                Candidate c = candidates.get(i);
                if (i > 0) reasoning.append("；");
                reasoning.append(String.format("#%d %s(置信%.2f,%s)",
                        i + 1, c.getProductName(), c.getScore(), c.getReason()));
            }
            String draft = String.format("建议把「%s」(编号:%s,条码:%s)绑定到「%s」——依据:%s。",
                    pending.getAliasName(),
                    StrUtil.blankToDefault(pending.getAliasCode(), "空"),
                    StrUtil.blankToDefault(pending.getAliasBarcode(), "空"),
                    best.getProductName(), best.getReason());

            JSONObject digest = new JSONObject();
            digest.set("pending", new JSONObject()
                    .set("id", pending.getId())
                    .set("aliasName", pending.getAliasName())
                    .set("aliasCode", pending.getAliasCode())
                    .set("aliasBarcode", pending.getAliasBarcode())
                    .set("hitCount", pending.getHitCount()));
            digest.set("candidates", JSONUtil.parseArray(candidates));

            String prompt = AiPromptGuard.DEFENSE_PREAMBLE + "\n"
                    + "你是售卖机 ERP 的 SKU 别名归集复核员。规则引擎已算好候选与相似度(数字和规格绝不许改),请用一句话复核是否同意绑定。\n"
                    + AiPromptGuard.wrapUntrusted("pending_alias", AiPiiSanitizer.sanitize(draft)) + "\n"
                    + AiPromptGuard.wrapUntrusted("candidates", reasoning.toString());

            LlmGateway.GatewayResult result = llmGateway.invoke(LlmGateway.LlmTask.builder()
                    .scene(AiScenes.ALIAS)
                    .bizKey("pending:" + pending.getId())
                    .prompt(prompt)
                    .reasoning(reasoning.toString())
                    .inputDigest(digest.toString())
                    .confidence(best.getScore())
                    .confidenceSource("computed")
                    .promptFingerprint("alias-suggest-v2")
                    .fallbackText(draft)
                    .build(), force);

            AliasPending patch = new AliasPending();
            patch.setId(pending.getId());
            patch.setSuggestProductId(best.getProductId());
            patch.setAiConfidence(best.getScore());
            patch.setLlmCallId(result.getCall().getId());
            aliasPendingMapper.updateById(patch);
            suggested++;

            Product matchedProd = productMap.get(best.getProductId());
            String pBc = StrUtil.trimToEmpty(pending.getAliasBarcode());
            boolean t0Eligible = best.isExactBarcode()
                    && !pBc.isEmpty()
                    && matchedProd != null
                    && "在售".equals(matchedProd.getProductStatus())
                    && matchedProd.getStockOwnerId() == null
                    && barcodeCount.getOrDefault(pBc, 0) == 1
                    && best.getScore().compareTo(new BigDecimal("0.99")) >= 0;

            if (t0Eligible) {
                if (AiPolicy.MODE_SHADOW.equals(policyMode)) {
                    shadowEligible++;
                } else if (AiPolicy.MODE_ENABLED.equals(policyMode) && aliasService != null) {
                    aliasService.confirmPendingWithSource(pending.getId(), best.getProductId(),
                            "AI-T0自动归集", "AI-T0");
                    if (aiGovernanceService != null) {
                        AiGovernanceService.FeedbackReq fb = new AiGovernanceService.FeedbackReq();
                        fb.setScene("alias_auto_bind");
                        fb.setLlmCallId(result.getCall().getId());
                        fb.setRefType("alias_pending");
                        fb.setRefId(String.valueOf(pending.getId()));
                        fb.setActionType("ACCEPT");
                        fb.setReasonCode("T0_AUTO_BIND");
                        fb.setReasonNote("T0条码唯一精确命中自动归集");
                        aiGovernanceService.recordFeedback(fb, "AI-T0");
                    }
                    autoBound++;
                }
            }
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("processed", pendings.size());
        summary.put("suggested", suggested);
        summary.put("noMatch", noMatch);
        summary.put("policyMode", policyMode);
        summary.put("shadowEligible", shadowEligible);
        summary.put("autoBound", autoBound);
        summary.put("mode", llmProperties.isConfigured() ? "规则打分+8200复核" : "规则建议(mock断路)");
        return summary;
    }

    public List<Candidate> recallCandidates(AliasPending pending, List<Product> products) {
        List<Candidate> list = new ArrayList<>();
        for (Product p : products) {
            Candidate c = score(pending, p);
            if (c != null) {
                list.add(c);
            }
        }
        list.sort(Comparator.comparing(Candidate::getScore).reversed());
        return list.size() > 3 ? list.subList(0, 3) : list;
    }

    public Candidate score(AliasPending pending, Product product) {
        String pBarcode = StrUtil.trimToEmpty(pending.getAliasBarcode());
        String prodBarcode = StrUtil.trimToEmpty(product.getBarcode());
        if (!pBarcode.isEmpty() && pBarcode.equals(prodBarcode)) {
            return new Candidate(product.getId(), product.getProductName(),
                    new BigDecimal("0.99"), "条码精确一致", true);
        }
        if (ProductNameNormalizer.hasConflictingSize(pending.getAliasName(), product.getProductName())) {
            return null;
        }
        String a = ProductNameNormalizer.compareKey(pending.getAliasName());
        String b = ProductNameNormalizer.compareKey(product.getProductName());
        if (a.isEmpty() || b.isEmpty()) {
            return null;
        }
        if (a.equals(b)) {
            return new Candidate(product.getId(), product.getProductName(),
                    new BigDecimal("0.95"), "规范名归一后完全相同", false);
        }
        if (a.contains(b) || b.contains(a)) {
            return new Candidate(product.getId(), product.getProductName(),
                    new BigDecimal("0.80"), "规范名包含关系", false);
        }
        double sim = TextSimilarity.similar(a, b);
        if (sim >= 0.6) {
            BigDecimal score = new BigDecimal(0.4 + 0.3 * sim).setScale(2, RoundingMode.HALF_UP);
            return new Candidate(product.getId(), product.getProductName(), score,
                    String.format("规范名相似度 %.2f", sim), false);
        }
        return null;
    }

    static String normalize(String name) {
        return ProductNameNormalizer.compareKey(name);
    }
}
