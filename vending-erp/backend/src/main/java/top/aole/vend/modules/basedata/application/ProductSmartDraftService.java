package top.aole.vend.modules.basedata.application;

import cn.hutool.core.text.TextSimilarity;
import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.digest.DigestUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import top.aole.vend.common.config.LlmProperties;
import top.aole.vend.common.exception.BizException;
import top.aole.vend.modules.ai.domain.AiScenes;
import top.aole.vend.modules.ai.service.AiPiiSanitizer;
import top.aole.vend.modules.ai.service.AiPromptGuard;
import top.aole.vend.modules.ai.service.LlmGateway;
import top.aole.vend.modules.basedata.domain.entity.Product;
import top.aole.vend.modules.basedata.domain.entity.SkuAlias;
import top.aole.vend.modules.basedata.infrastructure.mapper.ProductMapper;
import top.aole.vend.modules.basedata.infrastructure.mapper.SkuAliasMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class ProductSmartDraftService {

    private final ProductMapper productMapper;
    private final SkuAliasMapper skuAliasMapper;
    private final LlmGateway llmGateway;
    private final LlmProperties llmProperties;

    private static final Pattern BARCODE_PAT = Pattern.compile("(?<!\\d)(\\d{8,14})(?!\\d)");
    private static final Pattern BOX_SPEC_PAT = Pattern.compile("(?:[*×xX]\\s*(\\d{1,3})\\s*(?:瓶|罐|袋|盒|桶|包|支|听)?(?:/箱|箱)?|每箱\\s*(\\d{1,3})|(\\d{1,3})\\s*(?:瓶|罐|袋|盒|桶|包|支|听)/箱)");
    private static final Pattern SHELF_MONTH_PAT = Pattern.compile("保质期\\s*[:：]?\\s*(\\d{1,2})\\s*个?月");
    private static final Pattern SHELF_DAY_PAT = Pattern.compile("保质期\\s*[:：]?\\s*(\\d{1,4})\\s*天");
    private static final Pattern COST_PAT = Pattern.compile("(?:拿货价?|进价|成本价?|批发价?)\\s*[:：]?\\s*[¥￥]?\\s*(\\d+(?:\\.\\d{1,2})?)\\s*(?:元)?\\s*(/箱|每箱|箱)?");
    private static final Pattern PRICE_PAT = Pattern.compile("(?:售价|零售价?|卖价?|卖)\\s*[:：]?\\s*[¥￥]?\\s*(\\d+(?:\\.\\d{1,2})?)");
    private static final Pattern SIZE_PAT = Pattern.compile("(\\d+(?:\\.\\d+)?\\s*(?:毫升|ml|ML|mL|升|L|l|千克|公斤|kg|KG|克|g|G))");

    @Data
    public static class SmartDraftReq {
        private String rawText;
        private String barcode;
    }

    @Data
    public static class NormalizeReq {
        private String productName;
        private String brand;
        private String flavor;
        private String spec;
    }

    @Data
    public static class DuplicateCandidate {
        private Long productId;
        private String skuCode;
        private String productName;
        private String barcode;
        private String productStatus;
        private String matchType;
        private BigDecimal score;
        private String reason;
    }

    @Data
    public static class SmartDraftResp {
        private String brand;
        private String coreName;
        private String flavor;
        private String spec;
        private String canonicalName;
        private String originalRawName;
        private String barcode;
        private String category;
        private String unit;
        private Integer boxSpec;
        private Integer shelfLifeDays;
        private BigDecimal refCost;
        private BigDecimal refPrice;
        private String remark;
        private Map<String, String> fieldStates = new LinkedHashMap<>();
        private List<DuplicateCandidate> duplicateCandidates = new ArrayList<>();
        private Long llmCallId;
        private String sourceMode;
        private boolean degraded;
        private String degradedReason;
    }

    public Map<String, Object> normalizePreview(NormalizeReq req) {
        String raw = req == null ? "" : StrUtil.trimToEmpty(req.getProductName());
        String canonical;
        if (req != null && (StrUtil.isNotBlank(req.getBrand()) || StrUtil.isNotBlank(req.getFlavor()) || StrUtil.isNotBlank(req.getSpec()))) {
            canonical = ProductNameNormalizer.buildCanonicalName(req.getBrand(), raw, req.getFlavor(), req.getSpec());
        } else {
            canonical = ProductNameNormalizer.normalizeSingle(raw);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("originalName", raw);
        out.put("canonicalName", canonical);
        out.put("changed", !raw.equals(canonical));
        out.put("brand", ProductNameNormalizer.detectBrand(canonical));
        out.put("sizeSignatures", new ArrayList<>(ProductNameNormalizer.extractSizeSignatures(canonical)));
        return out;
    }

    public SmartDraftResp draft(SmartDraftReq req) {
        String rawText = req == null ? "" : StrUtil.trimToEmpty(req.getRawText());
        String barcodeIn = req == null ? "" : StrUtil.trimToEmpty(req.getBarcode());
        if (rawText.isEmpty() && barcodeIn.isEmpty()) {
            throw new BizException("请粘贴商品说明文本或输入商品条码");
        }
        String sanitized = AiPiiSanitizer.sanitize(rawText);
        SmartDraftResp resp = parseLocal0ms(sanitized, barcodeIn);
        resp.setSourceMode("rule-0ms");

        if (!sanitized.isEmpty() && llmGateway != null && llmProperties != null && llmProperties.isConfigured()) {
            String hash = DigestUtil.sha256Hex(sanitized).substring(0, 16);
            String fallbackJson = JSONUtil.toJsonStr(new JSONObject()
                    .set("brand", resp.getBrand())
                    .set("coreName", resp.getCoreName())
                    .set("flavor", resp.getFlavor())
                    .set("category", resp.getCategory())
                    .set("unit", resp.getUnit()));
            LlmGateway.GatewayResult gw = llmGateway.invoke(LlmGateway.LlmTask.builder()
                    .scene(AiScenes.ALIAS)
                    .sceneLabel("商品建档语义抽取")
                    .bizKey("sku-draft:" + hash)
                    .prompt(AiPromptGuard.DEFENSE_PREAMBLE + "\n"
                            + "请从下方商品描述抽取 JSON(严禁修改条码/价格数字): "
                            + "{\"brand\":\"\",\"coreName\":\"\",\"flavor\":\"\",\"category\":\"饮料|泡面|面包|卤味|槟榔|零食|其他\",\"unit\":\"瓶|罐|袋|盒|桶|包\"}\n"
                            + AiPromptGuard.wrapUntrusted("product_text", sanitized))
                    .reasoning("0ms 规则抽取 + 8200 语义精修(规范名公式由确定性 ProductNameNormalizer 锁定)")
                    .inputDigest(new JSONObject().set("rawLen", sanitized.length()).set("barcode", resp.getBarcode()).toString())
                    .confidence(new BigDecimal("0.88"))
                    .confidenceSource("fixed")
                    .promptFingerprint("sku-smart-draft-v1")
                    .fallbackText(fallbackJson)
                    .build(), false);
            resp.setLlmCallId(gw.getCall().getId());
            if ("degraded".equals(gw.getCall().getModel())) {
                resp.setDegraded(true);
                resp.setDegradedReason("AI 中台暂不可用，已用本地规则 0ms 完成解析");
                resp.setSourceMode("degraded");
            } else if (!StrUtil.startWith(gw.getCall().getModel(), "mock") && !"rule-0ms".equals(gw.getCall().getModel())) {
                applyLlmRefine(resp, gw.getCall().getOutputText());
                resp.setSourceMode("ai-hub");
            }
        }

        String locked = ProductNameNormalizer.buildCanonicalName(
                resp.getBrand(), resp.getCoreName(), resp.getFlavor(), resp.getSpec());
        if (StrUtil.isBlank(locked)) {
            locked = ProductNameNormalizer.normalizeSingle(resp.getOriginalRawName());
        }
        resp.setCanonicalName(locked);

        resp.setDuplicateCandidates(findDuplicates(resp.getBarcode(), resp.getCanonicalName()));
        computeFieldStates(resp);
        return resp;
    }

    private SmartDraftResp parseLocal0ms(String text, String barcodeIn) {
        SmartDraftResp resp = new SmartDraftResp();
        String work = text;

        String barcode = barcodeIn;
        if (barcode.isEmpty()) {
            Matcher bm = BARCODE_PAT.matcher(work);
            if (bm.find()) {
                barcode = bm.group(1);
                work = work.replace(barcode, " ");
            }
        }
        resp.setBarcode(barcode);

        Integer boxSpec = null;
        Matcher boxM = BOX_SPEC_PAT.matcher(work);
        if (boxM.find()) {
            String n = boxM.group(1) != null ? boxM.group(1) : (boxM.group(2) != null ? boxM.group(2) : boxM.group(3));
            try {
                boxSpec = Integer.parseInt(n);
            } catch (NumberFormatException ignore) {}
            work = work.substring(0, boxM.start()) + " " + work.substring(boxM.end());
        }
        resp.setBoxSpec(boxSpec);

        Integer shelfDays = null;
        Matcher sm = SHELF_MONTH_PAT.matcher(work);
        if (sm.find()) {
            shelfDays = Integer.parseInt(sm.group(1)) * 30;
            work = work.substring(0, sm.start()) + " " + work.substring(sm.end());
        } else {
            Matcher sd = SHELF_DAY_PAT.matcher(work);
            if (sd.find()) {
                shelfDays = Integer.parseInt(sd.group(1));
                work = work.substring(0, sd.start()) + " " + work.substring(sd.end());
            }
        }
        resp.setShelfLifeDays(shelfDays);

        BigDecimal refCost = null;
        Matcher cm = COST_PAT.matcher(work);
        if (cm.find()) {
            BigDecimal val = new BigDecimal(cm.group(1));
            boolean explicitBox = cm.group(2) != null;
            if (boxSpec != null && boxSpec > 1 && (explicitBox || val.compareTo(new BigDecimal("18")) >= 0)) {
                refCost = val.divide(BigDecimal.valueOf(boxSpec), 2, RoundingMode.HALF_UP);
            } else {
                refCost = val.setScale(2, RoundingMode.HALF_UP);
            }
            work = work.substring(0, cm.start()) + " " + work.substring(cm.end());
        }
        resp.setRefCost(refCost);

        BigDecimal refPrice = null;
        Matcher pm = PRICE_PAT.matcher(work);
        if (pm.find()) {
            refPrice = new BigDecimal(pm.group(1)).setScale(2, RoundingMode.HALF_UP);
            work = work.substring(0, pm.start()) + " " + work.substring(pm.end());
        }
        resp.setRefPrice(refPrice);

        String spec = "";
        Matcher sz = SIZE_PAT.matcher(work);
        if (sz.find()) {
            spec = ProductNameNormalizer.normalizeSpec(sz.group(1));
            work = work.substring(0, sz.start()) + " " + work.substring(sz.end());
        }
        resp.setSpec(spec);

        String cleanedName = work.replaceAll("(?:条码[:：]?|元/箱|元/瓶|(?<=\\d)元|(?<=\\d)块|人民币)", " ").replaceAll("\\s+", " ").trim();
        resp.setOriginalRawName(cleanedName.isEmpty() ? text : cleanedName);

        String normalized = ProductNameNormalizer.normalizeSingle(cleanedName + (spec.isEmpty() ? "" : " " + spec));
        String brand = ProductNameNormalizer.detectBrand(normalized);
        String core = normalized;
        if (!brand.isEmpty() && core.startsWith(brand)) {
            core = core.substring(brand.length()).trim();
        }
        if (!spec.isEmpty() && core.endsWith(spec)) {
            core = core.substring(0, core.length() - spec.length()).trim();
        }
        resp.setBrand(brand);
        resp.setCoreName(core);
        resp.setFlavor("");
        resp.setCategory(inferCategory(text));
        resp.setUnit(inferUnit(text, resp.getCategory()));
        resp.setCanonicalName(ProductNameNormalizer.buildCanonicalName(brand, core, "", spec));
        return resp;
    }

    private void applyLlmRefine(SmartDraftResp resp, String output) {
        if (StrUtil.isBlank(output)) return;
        int s = output.indexOf('{');
        int e = output.lastIndexOf('}');
        if (s < 0 || e <= s) return;
        try {
            JSONObject obj = JSONUtil.parseObj(output.substring(s, e + 1));
            AiPromptGuard.assertNoDecisionKeys(obj);
            if (StrUtil.isNotBlank(obj.getStr("brand"))) {
                resp.setBrand(ProductNameNormalizer.canonicalBrand(obj.getStr("brand")));
            }
            if (StrUtil.isNotBlank(obj.getStr("coreName"))) {
                resp.setCoreName(obj.getStr("coreName").trim());
            }
            if (StrUtil.isNotBlank(obj.getStr("flavor"))) {
                resp.setFlavor(obj.getStr("flavor").trim());
            }
            String cat = obj.getStr("category");
            if (StrUtil.isNotBlank(cat)) {
                resp.setCategory(cat.trim());
            }
            String unit = obj.getStr("unit");
            if (StrUtil.isNotBlank(unit)) {
                resp.setUnit(unit.trim());
            }
        } catch (RuntimeException ex) {
            log.warn("商品建档 AI JSON 精修忽略(落回 0ms 规则): {}", ex.getMessage());
        }
    }

    public List<DuplicateCandidate> findDuplicates(String barcode, String canonicalName) {
        List<Product> all = productMapper.selectList(new LambdaQueryWrapper<Product>());
        List<SkuAlias> aliases = skuAliasMapper.selectList(new LambdaQueryWrapper<SkuAlias>());
        Map<Long, Product> byId = new LinkedHashMap<>();
        for (Product p : all) {
            byId.put(p.getId(), p);
        }

        Map<Long, DuplicateCandidate> hits = new LinkedHashMap<>();
        String bc = StrUtil.trimToEmpty(barcode);
        if (!bc.isEmpty()) {
            for (Product p : all) {
                if (bc.equals(StrUtil.trimToEmpty(p.getBarcode()))) {
                    hits.put(p.getId(), buildDup(p, "EXACT_BARCODE", BigDecimal.ONE, "条码完全一致"));
                }
            }
            for (SkuAlias a : aliases) {
                if (bc.equals(StrUtil.trimToEmpty(a.getAliasBarcode())) && byId.containsKey(a.getProductId())) {
                    Product p = byId.get(a.getProductId());
                    hits.putIfAbsent(p.getId(), buildDup(p, "EXACT_BARCODE", new BigDecimal("0.99"), "已绑定同条码别名"));
                }
            }
        }

        String cmpTarget = ProductNameNormalizer.compareKey(canonicalName);
        if (!cmpTarget.isEmpty()) {
            for (Product p : all) {
                if (hits.containsKey(p.getId())) continue;
                if (ProductNameNormalizer.hasConflictingSize(canonicalName, p.getProductName())) {
                    continue;
                }
                String cmpP = ProductNameNormalizer.compareKey(p.getProductName());
                if (cmpP.isEmpty()) continue;
                if (cmpTarget.equals(cmpP)) {
                    hits.put(p.getId(), buildDup(p, "EXACT_CANONICAL", new BigDecimal("0.96"), "规范名完全一致"));
                } else {
                    double sim = TextSimilarity.similar(cmpTarget, cmpP);
                    if (sim >= 0.72) {
                        BigDecimal sc = BigDecimal.valueOf(sim).setScale(2, RoundingMode.HALF_UP);
                        hits.put(p.getId(), buildDup(p, "SIMILAR_CANDIDATE", sc,
                                String.format("名称相似度 %.0f%%", sim * 100)));
                    }
                }
            }
        }

        List<DuplicateCandidate> list = new ArrayList<>(hits.values());
        list.sort(Comparator.comparing(DuplicateCandidate::getScore).reversed());
        return list.size() > 5 ? list.subList(0, 5) : list;
    }

    private DuplicateCandidate buildDup(Product p, String type, BigDecimal score, String reason) {
        DuplicateCandidate d = new DuplicateCandidate();
        d.setProductId(p.getId());
        d.setSkuCode(p.getSkuCode());
        d.setProductName(p.getProductName());
        d.setBarcode(p.getBarcode());
        d.setProductStatus(p.getProductStatus());
        d.setMatchType(type);
        d.setScore(score);
        d.setReason(reason);
        return d;
    }

    private void computeFieldStates(SmartDraftResp r) {
        Map<String, String> fs = r.getFieldStates();
        fs.put("productName", StrUtil.isNotBlank(r.getCanonicalName()) ? "green" : "amber");
        fs.put("barcode", StrUtil.isNotBlank(r.getBarcode()) ? "green" : "blue");
        fs.put("category", StrUtil.isNotBlank(r.getCategory()) ? "green" : "blue");
        fs.put("unit", StrUtil.isNotBlank(r.getUnit()) ? "blue" : "amber");
        fs.put("boxSpec", (r.getBoxSpec() != null && r.getBoxSpec() > 0) ? "green" : "amber");
        fs.put("shelfLifeDays", r.getShelfLifeDays() != null ? "green" : "blue");
        fs.put("refCost", "amber");
        fs.put("refPrice", "amber");
    }

    private String inferCategory(String text) {
        if (text == null) return "其他";
        if (text.matches(".*(水|气泡|可乐|雪碧|芬达|茶|咖啡|饮料|东鹏|红牛|脉动|王老吉|加多宝|果汁|奶|乳|椰汁).*")) return "饮料";
        if (text.matches(".*(泡面|方便面|桶面|拉面|粉丝|酸辣粉).*")) return "泡面";
        if (text.matches(".*(面包|蛋糕|吐司|欧包|饼|华夫|蛋黄派).*")) return "面包";
        if (text.matches(".*(卤蛋|凤爪|鸭脖|鸡爪|卤味|豆干|鸡腿|火腿肠).*")) return "卤味";
        if (text.matches(".*(槟榔|口味王|和成天下|张新发).*")) return "槟榔";
        if (text.matches(".*(薯片|饼干|辣条|瓜子|花生|巧克力|糖|果冻|零食|卫龙|乐事|奥利奥).*")) return "零食";
        return "其他";
    }

    private String inferUnit(String text, String category) {
        if (text != null) {
            if (text.contains("罐") || text.contains("听")) return "罐";
            if (text.contains("桶")) return "桶";
            if (text.contains("袋")) return "袋";
            if (text.contains("盒")) return "盒";
            if (text.contains("瓶")) return "瓶";
            if (text.contains("包")) return "包";
        }
        if ("饮料".equals(category)) return "瓶";
        if ("泡面".equals(category)) return "桶";
        return "袋";
    }
}
