package top.aole.vend.modules.purchase.service;

import cn.hutool.crypto.digest.DigestUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.Data;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import top.aole.vend.common.config.LlmProperties;
import top.aole.vend.common.exception.BizException;
import top.aole.vend.common.util.PurchaseTax;
import top.aole.vend.modules.ai.domain.AiScenes;
import top.aole.vend.modules.ai.domain.LlmReply;
import top.aole.vend.modules.ai.infrastructure.OpenAiCompatLlmService;
import top.aole.vend.modules.ai.service.AiModelRouteService;
import top.aole.vend.modules.ai.service.AiPiiSanitizer;
import top.aole.vend.modules.ai.service.AiPromptGuard;
import top.aole.vend.modules.ai.service.LlmGateway;
import top.aole.vend.modules.basedata.domain.entity.Product;
import top.aole.vend.modules.basedata.domain.entity.SkuAlias;
import top.aole.vend.modules.basedata.domain.entity.Supplier;
import top.aole.vend.modules.basedata.infrastructure.mapper.ProductMapper;
import top.aole.vend.modules.basedata.infrastructure.mapper.SkuAliasMapper;
import top.aole.vend.modules.basedata.infrastructure.mapper.SupplierMapper;
import top.aole.vend.modules.doc.domain.entity.DocHead;
import top.aole.vend.modules.doc.domain.enums.DocStatus;
import top.aole.vend.modules.doc.domain.enums.DocType;
import top.aole.vend.modules.doc.mapper.DocHeadMapper;
import top.aole.vend.modules.purchase.mapper.PurchasePriceMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 采购送货单/微信拿货清单 AI-First 识单预览(P0-2):
 * - 统一收编 LlmGateway(8200 中台 + 24h 幂等 + 四件套落库);
 * - 支持照片识单与 0ms 本地规则微信文本拆单;
 * - 确定性后端做全部算账:小计、合计平账、3% 采购税、供应商模糊候选、近14天跨单查重、进价异动(>20%黄灯/>30%T3硬停);
 * - 只生成可人工核对预览,绝不自动过账库存或应付。
 */
@Service
public class PurchasePhotoPreviewService {
    private static final long MAX_BYTES = 10L * 1024 * 1024;
    private static final BigDecimal CENT = new BigDecimal("0.01");
    private static final BigDecimal HARD_TOTAL_DIFF = new BigDecimal("5.00");
    private static final BigDecimal DUP_TOLERANCE = new BigDecimal("0.50");
    private static final BigDecimal PRICE_WARN_PCT = new BigDecimal("20");
    private static final BigDecimal PRICE_HARD_PCT = new BigDecimal("30");
    private static final Pattern VOLUME = Pattern.compile("(\\d+(?:\\.\\d+)?)(毫升|ml|升|l)(?![a-z])");
    private static final Pattern DATE_YMD = Pattern.compile("(20\\d{2})[-./年](\\d{1,2})[-./月](\\d{1,2})日?");
    private static final Pattern DATE_MD = Pattern.compile("(?<!\\d)(\\d{1,2})[月./-](\\d{1,2})日?(?!\\d)");
    private static final Pattern TEXT_LINE = Pattern.compile(
            "^\\s*(?:\\d+[.、)）]\\s*)?(.+?)\\s*[×xX*]?\\s*(\\d+(?:\\.\\d+)?)\\s*(整箱|整件|箱|件|瓶|袋|盒|包|桶|罐|提|组)?(?:\\s*[×xX*@单价¥￥/]*\\s*(\\d+(?:\\.\\d+)?)(?:\\s*元?(?:/(?:箱|件|瓶|袋|盒|包|桶|罐))?)?)?(?:\\s*(?:=|共|合计|小计)?\\s*[¥￥]?\\s*(\\d+(?:\\.\\d+)?)\\s*元?)?\\s*$");

    static final String PROMPT = "识别这张印刷或手写的送货单/拿货单，只输出 JSON 对象，不要解释或代码围栏。"
            + "格式:{\"documentNo\":null,\"bizDate\":null,\"supplierName\":null,\"total\":null,"
            + "\"items\":[{\"name\":null,\"sourceUnit\":null,\"sourceSpec\":null,\"qty\":null,\"unitPrice\":null,\"amount\":null,"
            + "\"crossedOut\":false,\"uncertain\":false}]}。"
            + "日期用 yyyy-MM-dd，金额和数量只写数字；看不清填 null 并把 uncertain 设为 true。"
            + "按图片从上到下逐行保留商品，划掉/作废的行也保留并标 crossedOut=true。"
            + "sourceUnit 只抄录票面明确标注的数量单位（如箱、件、瓶、袋），没有或看不清填 null。"
            + "sourceSpec 只抄录票面规格或商品名中明确写出的容量/规格（如 1L、500毫升），没有或看不清填 null。"
            + "名称、规格、单位分列时分别抄录，name 保留原始商品名，不能省略已有的口味、容量。"
            + "数量和单价保持票面单位口径，不要自动把箱换成瓶，不得根据价格高低或常识猜测单位或箱规。"
            + "不要把左侧打勾当作数量或单位，不要把‘收货单位’当作供应商，不能臆造箱规或商品编码。"
            + "只抄写票面值，不自行补全或修改单价、金额与合计。";

    private final LlmProperties llmProperties;
    private final AiModelRouteService routeService;
    private final OpenAiCompatLlmService vision;
    private final ProductMapper productMapper;
    private final SkuAliasMapper aliasMapper;
    private final SupplierMapper supplierMapper;
    private final LlmGateway llmGateway;
    private final PurchasePriceMapper purchasePriceMapper;
    private final DocHeadMapper docHeadMapper;

    public PurchasePhotoPreviewService(LlmProperties llmProperties, AiModelRouteService routeService,
                                       OpenAiCompatLlmService vision, ProductMapper productMapper,
                                       SkuAliasMapper aliasMapper, SupplierMapper supplierMapper) {
        this(llmProperties, routeService, vision, productMapper, aliasMapper, supplierMapper, null, null, null);
    }

    @Autowired
    public PurchasePhotoPreviewService(LlmProperties llmProperties, AiModelRouteService routeService,
                                       OpenAiCompatLlmService vision, ProductMapper productMapper,
                                       SkuAliasMapper aliasMapper, SupplierMapper supplierMapper,
                                       @Autowired(required = false) LlmGateway llmGateway,
                                       @Autowired(required = false) PurchasePriceMapper purchasePriceMapper,
                                       @Autowired(required = false) DocHeadMapper docHeadMapper) {
        this.llmProperties = llmProperties;
        this.routeService = routeService;
        this.vision = vision;
        this.productMapper = productMapper;
        this.aliasMapper = aliasMapper;
        this.supplierMapper = supplierMapper;
        this.llmGateway = llmGateway;
        this.purchasePriceMapper = purchasePriceMapper;
        this.docHeadMapper = docHeadMapper;
    }

    @Data
    public static class SupplierCandidate {
        private Long supplierId;
        private String supplierName;
        private double score;
    }

    @Data
    public static class Preview {
        private String documentNo;
        private String bizDate;
        private String supplierName;
        private Long supplierId;
        private String supplierMatchKind = "none";
        private List<SupplierCandidate> supplierCandidates = new ArrayList<>();
        private BigDecimal declaredTotal;
        private BigDecimal calculatedTotal = BigDecimal.ZERO;
        private BigDecimal taxAmount = BigDecimal.ZERO;
        private BigDecimal taxIncludedTotal = BigDecimal.ZERO;
        private List<Line> rows = new ArrayList<>();
        private List<String> warnings = new ArrayList<>();
        private List<String> duplicateWarnings = new ArrayList<>();
        private List<String> hardStopReasons = new ArrayList<>();
        private Long llmCallId;
        private boolean degraded;
        private String degradedReason;
        private String sourceMode = "ai-hub";
    }

    @Data
    public static class Candidate {
        private Long productId;
        private String productName;
        private String skuCode;
        private BigDecimal boxSpec;
        private String unit;
        private double score;
    }

    @Data
    public static class Line {
        private int rowNo;
        private String sourceName;
        private String sourceUnit;
        private String sourceSpec;
        private String unitMode;
        private Long productId;
        private String productName;
        private String skuCode;
        private String matchKind = "none";
        private List<Candidate> candidates = new ArrayList<>();
        private BigDecimal boxSpec;
        private String unit;
        private BigDecimal qty;
        private BigDecimal unitPrice;
        private BigDecimal sourceAmount;
        private BigDecimal calculatedAmount;
        private BigDecimal lastUnitPrice;
        private BigDecimal priceChangePct;
        private boolean priceAlert;
        /** 三态标记: green(高置信精确且零告警可折叠) / yellow(待人工核对) / excluded(已划掉) */
        private String fieldState = "yellow";
        private boolean crossedOut;
        private boolean uncertain;
        private List<String> warnings = new ArrayList<>();
    }

    /** 兼容既有契约:未配置时 fail-closed 抛异常 */
    public Preview preview(MultipartFile file) {
        return preview(file, false);
    }

    /**
     * 拍照/上传送货单预览; graceful=true 时若 8200 未配或不可达则返回 degraded=true 降级预览,
     * 前端自动切「左侧原图 + 右侧极速手录」而不阻断业务。
     */
    public Preview preview(MultipartFile file, boolean graceful) {
        if (file == null || file.isEmpty() || file.getSize() > MAX_BYTES) {
            throw new BizException("请选择不超过 10MB 的非空拿货单照片");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new BizException("照片读取失败，请重新选择文件");
        }
        String mime = imageMime(bytes);
        if (mime == null) {
            throw new BizException("目前支持 JPG、PNG 拿货单照片；Excel 请用按表格导入");
        }
        verifyImage(bytes);
        if (!llmProperties.isConfigured()) {
            if (graceful) {
                return degradedPhotoPreview("本地 8200 AI 中台未配置，已切换对照原图极速手录模式（不造模拟数据）",
                        file.getOriginalFilename(), bytes);
            }
            throw new BizException("图片识别尚未配置 AI 模型，请先用表格导入或手工录入；不会生成模拟采购数据");
        }
        String reply;
        Long callId = null;
        try {
            if (llmGateway != null) {
                String hash = DigestUtil.sha256Hex(bytes);
                LlmGateway.GatewayResult gw = llmGateway.invokeVision(LlmGateway.LlmTask.builder()
                        .scene(AiScenes.PURCHASE_OCR)
                        .sceneLabel("采购拿货单识图")
                        .bizKey("photo:" + hash.substring(0, 16))
                        .prompt(AiPromptGuard.DEFENSE_PREAMBLE + "\n" + PROMPT)
                        .reasoning("经本地 8200 中台 vision 识别票面原文,不自行计算/改写单价与箱规;后由确定性后端重算与匹品。")
                        .inputDigest(new JSONObject()
                                .set("fileName", file.getOriginalFilename())
                                .set("bytes", bytes.length)
                                .set("sha256", hash.substring(0, 16)).toString())
                        .confidence(new BigDecimal("0.85"))
                        .confidenceSource("fixed")
                        .promptFingerprint("purchase-photo-v2")
                        .fallbackText(graceful ? "{\"degraded\":true,\"items\":[]}" : null)
                        .build(), bytes, mime, false);
                callId = gw.getCall().getId();
                if ("降级".equals(gw.getCall().getCallStatus()) && graceful) {
                    Preview deg = degradedPhotoPreview("本地 8200 识图服务暂不可达，已切换对照原图极速手录模式",
                            file.getOriginalFilename(), bytes);
                    deg.setLlmCallId(callId);
                    return deg;
                }
                reply = gw.getCall().getOutputText();
            } else {
                reply = vision.chatVision(routeService.resolve(AiScenes.PURCHASE_OCR), PROMPT, bytes, mime).getText();
            }
        } catch (BizException ex) {
            if (graceful) {
                return degradedPhotoPreview(ex.getMessage() + "，已切换对照原图极速手录模式",
                        file.getOriginalFilename(), bytes);
            }
            throw ex;
        } catch (RuntimeException ex) {
            if (graceful) {
                return degradedPhotoPreview("图片识别服务暂不可用，已切换对照原图极速手录模式",
                        file.getOriginalFilename(), bytes);
            }
            throw new BizException("图片识别服务暂不可用，请对照照片手工填写");
        }
        Preview parsed = parseReply(reply);
        parsed.setLlmCallId(callId);
        parsed.setSourceMode("ai-hub");
        return parsed;
    }

    /**
     * 粘贴微信拿货清单 0ms 本地规则拆单 + 8200 AI 精修(P0-2 顶部翻转入口):
     * 1. 先走 0ms 确定性文本拆行,保证断网/未配中台照样秒出结构化草稿;
     * 2. 若 8200 在线则发数据段隔离 Prompt 精修,严格过 AiPromptGuard.assertNoDecisionKeys;
     * 3. 金额/3%税/查重/涨价预警全部由确定性后端算死。
     */
    public Preview previewText(String rawText) {
        if (rawText == null || rawText.trim().isEmpty()) {
            throw new BizException("请先粘贴微信拿货清单文本");
        }
        if (rawText.length() > 12_000) {
            throw new BizException("清单文本过长(超过12000字),请分批粘贴或改用Excel导入");
        }
        String sanitized = AiPiiSanitizer.sanitize(rawText);
        JSONObject localDraft = parseWeChatTextLocal(sanitized);
        String jsonStr = localDraft.toString();
        String sourceMode = "rule-0ms";
        boolean degraded = false;
        String degradedReason = null;
        Long callId = null;

        if (llmGateway != null) {
            String hash = DigestUtil.sha256Hex(sanitized).substring(0, 16);
            if (llmProperties.isConfigured()) {
                LlmGateway.GatewayResult gw = llmGateway.invoke(LlmGateway.LlmTask.builder()
                        .scene(AiScenes.PURCHASE_OCR)
                        .sceneLabel("采购微信清单拆单")
                        .bizKey("text:" + hash)
                        .prompt(AiPromptGuard.DEFENSE_PREAMBLE + "\n"
                                + "把下方微信拿货清单转成 JSON(只抄写原文,不算总价,不编造箱规/商品编码): "
                                + "{\"documentNo\":null,\"bizDate\":null,\"supplierName\":null,\"total\":null,"
                                + "\"items\":[{\"name\":null,\"sourceUnit\":null,\"sourceSpec\":null,\"qty\":null,\"unitPrice\":null,\"amount\":null,\"crossedOut\":false,\"uncertain\":false}]}\n"
                                + AiPromptGuard.wrapUntrusted("delivery_text", sanitized))
                        .reasoning("0ms 本地正则预拆 + 8200 中台语义精修(数字由后端确定性重算)")
                        .inputDigest(new JSONObject().set("chars", sanitized.length()).set("localRowCount", localDraft.getJSONArray("items").size()).toString())
                        .confidence(new BigDecimal("0.85"))
                        .confidenceSource("fixed")
                        .promptFingerprint("purchase-text-v1")
                        .fallbackText(jsonStr)
                        .build(), false);
                callId = gw.getCall().getId();
                if ("降级".equals(gw.getCall().getCallStatus())) {
                    degraded = true;
                    degradedReason = "8200 中台暂不可达，已用 0ms 本地规则完成拆单";
                    sourceMode = "rule_fallback";
                } else {
                    String out = gw.getCall().getOutputText();
                    if (extractJsonObject(out) != null) {
                        jsonStr = out;
                        sourceMode = "ai-hub";
                    } else {
                        degraded = true;
                        degradedReason = "AI 输出格式异常，已回退 0ms 本地规则拆单";
                        sourceMode = "rule_fallback";
                    }
                }
            } else {
                LlmGateway.GatewayResult gw = llmGateway.record(LlmGateway.LlmTask.builder()
                        .scene(AiScenes.PURCHASE_OCR)
                        .sceneLabel("采购微信清单拆单(0ms规则)")
                        .bizKey("text:" + hash)
                        .prompt("0ms本地规则解析微信拿货清单")
                        .reasoning("本地确定性正则解析(未配 8200 中台,零外呼)")
                        .inputDigest(new JSONObject().set("chars", sanitized.length()).set("localRowCount", localDraft.getJSONArray("items").size()).toString())
                        .confidence(new BigDecimal("0.75"))
                        .confidenceSource("computed")
                        .promptFingerprint("purchase-text-rule-v1")
                        .fallbackText(jsonStr)
                        .build(), LlmReply.rule(jsonStr), false);
                callId = gw.getCall().getId();
                sourceMode = "rule-0ms";
            }
        }

        Preview preview = parseReply(jsonStr);
        preview.setLlmCallId(callId);
        preview.setSourceMode(sourceMode);
        preview.setDegraded(degraded);
        preview.setDegradedReason(degradedReason);
        return preview;
    }

    private Preview degradedPhotoPreview(String reason, String fileName, byte[] bytes) {
        Preview p = new Preview();
        p.setDegraded(true);
        p.setDegradedReason(reason);
        p.setSourceMode("degraded");
        p.setBizDate(LocalDate.now().toString());
        p.getWarnings().add(reason);
        if (llmGateway != null) {
            String hash = DigestUtil.sha256Hex(bytes).substring(0, 16);
            LlmGateway.GatewayResult gw = llmGateway.record(LlmGateway.LlmTask.builder()
                    .scene(AiScenes.PURCHASE_OCR)
                    .sceneLabel("采购拿货单识图(降级)")
                    .bizKey("photo-deg:" + hash)
                    .prompt("photo degraded fallback")
                    .reasoning(reason)
                    .inputDigest(new JSONObject().set("fileName", fileName).set("sha256", hash).toString())
                    .confidence(new BigDecimal("0.00"))
                    .confidenceSource("fixed")
                    .promptFingerprint("purchase-photo-degraded-v1")
                    .build(), new LlmReply(reason, 0, 0, "degraded"), false);
            p.setLlmCallId(gw.getCall().getId());
        }
        return p;
    }

    static JSONObject parseWeChatTextLocal(String text) {
        JSONObject root = new JSONObject();
        JSONArray items = new JSONArray();
        String bizDate = null;
        String supplierName = null;
        BigDecimal declaredTotal = null;

        String[] rawLines = text.replace("\r", "\n").split("[\\n;；]+");
        for (String raw : rawLines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            // 日期提取
            boolean matchedDate = false;
            if (bizDate == null) {
                Matcher ym = DATE_YMD.matcher(line);
                if (ym.find()) {
                    try {
                        bizDate = LocalDate.of(Integer.parseInt(ym.group(1)),
                                Integer.parseInt(ym.group(2)), Integer.parseInt(ym.group(3))).toString();
                        matchedDate = true;
                    } catch (RuntimeException ignore) {}
                } else {
                    Matcher md = DATE_MD.matcher(line);
                    if (md.find() && (line.contains("日") || line.contains("月"))) {
                        try {
                            bizDate = LocalDate.of(LocalDate.now().getYear(),
                                    Integer.parseInt(md.group(1)), Integer.parseInt(md.group(2))).toString();
                            matchedDate = true;
                        } catch (RuntimeException ignore) {}
                    }
                }
            }
            if (matchedDate && (line.startsWith("日期") || line.replaceAll("[\\d\\-./年月日\\s:：]+", "").isEmpty())) {
                continue;
            }
            // 供应商行
            if (line.startsWith("供应商") || line.startsWith("供货商") || line.startsWith("商家")) {
                String v = line.replaceFirst("^(?:供应商|供货商|商家)[:：\\s]*", "").trim();
                if (!v.isEmpty()) supplierName = v;
                continue;
            }
            // 合计行
            if (line.matches("^(?:总计|合计|总额|共|应付).*")) {
                Matcher tm = Pattern.compile("(\\d+(?:\\.\\d+)?)").matcher(line);
                if (tm.find()) {
                    declaredTotal = new BigDecimal(tm.group(1));
                }
                continue;
            }
            Matcher m = TEXT_LINE.matcher(line);
            if (m.matches()) {
                String name = m.group(1).trim();
                if (name.length() < 2 || name.matches("^\\d+$")) continue;
                JSONObject item = new JSONObject();
                item.set("name", name);
                item.set("sourceUnit", m.group(3));
                Matcher vm = VOLUME.matcher(name.toLowerCase(Locale.ROOT));
                item.set("sourceSpec", vm.find() ? vm.group(0) : null);
                item.set("qty", decimal(m.group(2)));
                item.set("unitPrice", decimal(m.group(4)));
                item.set("amount", decimal(m.group(5)));
                item.set("crossedOut", false);
                item.set("uncertain", m.group(4) == null);
                items.add(item);
            } else if (supplierName == null && !line.matches(".*\\d.*") && line.length() <= 24) {
                supplierName = line;
            }
        }
        root.set("documentNo", null);
        root.set("bizDate", bizDate);
        root.set("supplierName", supplierName);
        root.set("total", declaredTotal);
        root.set("items", items);
        return root;
    }

    private static JSONObject extractJsonObject(String reply) {
        try {
            int start = reply == null ? -1 : reply.indexOf('{');
            int end = reply == null ? -1 : reply.lastIndexOf('}');
            if (start < 0 || end < start) return null;
            return JSONUtil.parseObj(reply.substring(start, end + 1));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    Preview parseReply(String reply) {
        JSONObject data = extractJsonObject(reply);
        if (data == null) {
            throw new BizException("图片识别结果无法解析，请重新拍清晰照片");
        }
        // 防提示词注入:严禁 AI 输出审批/自动过账裁决字段
        AiPromptGuard.assertNoDecisionKeys(data);
        JSONArray items = data.getJSONArray("items");
        if (items == null || items.isEmpty() || items.size() > 200) {
            throw new BizException("没有识别出有效商品行，请重新拍清晰照片或粘贴完整清单");
        }

        Preview result = new Preview();
        result.setDocumentNo(trim(data.getStr("documentNo")));
        result.setSupplierName(trim(data.getStr("supplierName")));
        result.setDeclaredTotal(decimal(data.get("total")));
        String date = trim(data.getStr("bizDate"));
        if (date != null) {
            try {
                result.setBizDate(LocalDate.parse(date).toString());
            } catch (DateTimeParseException ex) {
                result.getWarnings().add("日期未识别清楚，请手动选择入库日期");
            }
        } else {
            result.getWarnings().add("日期未识别清楚，请手动选择入库日期");
        }
        resolveSupplier(result);

        ProductNames byName = uniqueProducts();
        int index = 0;
        for (Object item : items) {
            index++;
            if (!(item instanceof JSONObject)) {
                throw new BizException("第 " + index + " 行识别格式异常，请重新上传照片");
            }
            JSONObject raw = (JSONObject) item;
            Line line = new Line();
            line.setRowNo(index);
            line.setSourceName(trim(raw.getStr("name")));
            line.setSourceUnit(trim(raw.getStr("sourceUnit")));
            line.setSourceSpec(trim(raw.getStr("sourceSpec")));
            line.setQty(decimal(raw.get("qty")));
            line.setUnitPrice(decimal(raw.get("unitPrice")));
            line.setSourceAmount(decimal(raw.get("amount")));
            line.setCrossedOut(Boolean.TRUE.equals(raw.getBool("crossedOut")));
            line.setUncertain(Boolean.TRUE.equals(raw.getBool("uncertain")));
            if (line.getSourceName() != null) {
                Product product = byName.match(line.getSourceName(), line.getSourceSpec());
                if (product != null) line.setMatchKind("exact");
                else {
                    List<Candidate> candidates = byName.suggest(line.getSourceName(), line.getSourceSpec());
                    line.setCandidates(candidates);
                    if (!candidates.isEmpty() && candidates.get(0).getScore() >= 0.86
                            && (candidates.size() == 1 || candidates.get(0).getScore() - candidates.get(1).getScore() >= 0.08)) {
                        product = byName.products.get(candidates.get(0).getProductId());
                        line.setMatchKind("suggested");
                    }
                }
                if (product != null) {
                    line.setProductId(product.getId());
                    line.setProductName(product.getProductName());
                    line.setSkuCode(product.getSkuCode());
                    line.setBoxSpec(product.getBoxSpec());
                    line.setUnit(product.getUnit());
                }
            }
            line.setUnitMode(unitMode(line.getSourceUnit(), line.getUnit()));
            if (line.isCrossedOut()) {
                line.setFieldState("excluded");
                line.getWarnings().add("票面已划掉，默认不带入入库单");
            } else {
                if (line.getProductId() == null) line.getWarnings().add("商品有歧义或未找到，请选择候选商品或搜索档案");
                if ("suggested".equals(line.getMatchKind())) line.getWarnings().add("已按相近名称推荐商品，请核对后整单确认");
                if (line.getUnitMode() == null) line.getWarnings().add("票面单位未能确定，请核对数量和单价按箱还是基本单位填写");
                if ("box".equals(line.getUnitMode()) && (line.getBoxSpec() == null || line.getBoxSpec().signum() <= 0)) {
                    line.getWarnings().add("商品档案缺少有效箱规，请核对每箱数量");
                }
                if (line.isUncertain()) line.getWarnings().add("票面内容不清楚，请对照照片核对");
                if (line.getQty() == null || line.getQty().signum() <= 0 ||
                        line.getUnitPrice() == null || line.getUnitPrice().signum() <= 0) {
                    line.getWarnings().add("数量或单价缺失/无效，请手动核对");
                } else {
                    line.setCalculatedAmount(line.getQty().multiply(line.getUnitPrice()));
                    result.setCalculatedTotal(result.getCalculatedTotal().add(line.getCalculatedAmount()));
                    if (line.getSourceAmount() != null &&
                            line.getCalculatedAmount().subtract(line.getSourceAmount()).abs().compareTo(CENT) > 0) {
                        line.getWarnings().add("票面金额与数量×单价不一致");
                    }
                    checkPriceSurge(line, result);
                }
                boolean isGreen = "exact".equals(line.getMatchKind())
                        && line.getWarnings().isEmpty()
                        && !line.isUncertain()
                        && !line.isPriceAlert();
                line.setFieldState(isGreen ? "green" : "yellow");
            }
            result.getRows().add(line);
        }

        // 确定性 3% 采购税重算
        result.setTaxAmount(PurchaseTax.taxOf(result.getCalculatedTotal()));
        result.setTaxIncludedTotal(PurchaseTax.grossOf(result.getCalculatedTotal()));

        if (result.getDeclaredTotal() != null) {
            BigDecimal diff = result.getCalculatedTotal().subtract(result.getDeclaredTotal()).abs();
            if (diff.compareTo(CENT) > 0) {
                result.getWarnings().add("票面合计与逐行计算不一致，请检查划掉的行及手写金额");
            }
            if (diff.compareTo(HARD_TOTAL_DIFF) > 0) {
                result.getHardStopReasons().add("整单票面合计与逐行重算差额达 ¥" + diff.setScale(2, RoundingMode.HALF_UP) + "(>¥5)，须逐行核实");
            }
        }
        checkDuplicateReceipts(result);
        return result;
    }

    private void resolveSupplier(Preview result) {
        if (result.getSupplierName() == null) {
            result.getWarnings().add("请手动选择供应商；单据上的收货单位不等于送货供应商");
            return;
        }
        List<Supplier> exact = supplierMapper.selectList(new LambdaQueryWrapper<Supplier>()
                .eq(Supplier::getSupplierName, result.getSupplierName()));
        if (exact != null && exact.size() == 1) {
            result.setSupplierId(exact.get(0).getId());
            result.setSupplierMatchKind("exact");
            return;
        }
        // 模糊候选匹配(不盲选,高分且唯一领先才预选为 suggested)
        List<Supplier> all = supplierMapper.selectList(null);
        if (all != null) {
            String q = normalize(result.getSupplierName());
            List<SupplierCandidate> cands = new ArrayList<>();
            for (Supplier s : all) {
                if (s == null || s.getSupplierName() == null) continue;
                String k = normalize(s.getSupplierName());
                if (k.isEmpty()) continue;
                double sc = 0;
                if (k.equals(q)) sc = 1.0;
                else if (k.contains(q) || q.contains(k)) sc = 0.85;
                else sc = cn.hutool.core.text.TextSimilarity.similar(q, k);
                if (sc >= 0.55) {
                    SupplierCandidate scObj = new SupplierCandidate();
                    scObj.setSupplierId(s.getId());
                    scObj.setSupplierName(s.getSupplierName());
                    scObj.setScore(BigDecimal.valueOf(sc).setScale(2, RoundingMode.HALF_UP).doubleValue());
                    cands.add(scObj);
                }
            }
            cands.sort(Comparator.comparingDouble(SupplierCandidate::getScore).reversed());
            if (cands.size() > 3) cands = new ArrayList<>(cands.subList(0, 3));
            result.setSupplierCandidates(cands);
            if (!cands.isEmpty() && cands.get(0).getScore() >= 0.82
                    && (cands.size() == 1 || cands.get(0).getScore() - cands.get(1).getScore() >= 0.12)) {
                result.setSupplierId(cands.get(0).getSupplierId());
                result.setSupplierMatchKind("suggested");
                result.getWarnings().add("已模糊推荐供应商「" + cands.get(0).getSupplierName() + "」，请核对确认");
                return;
            }
        }
        result.getWarnings().add("请手动选择供应商；单据上的收货单位不等于送货供应商");
    }

    private void checkPriceSurge(Line line, Preview result) {
        if (purchasePriceMapper == null || line.getProductId() == null || line.getUnitPrice() == null) return;
        BigDecimal effectiveUnit = line.getUnitPrice();
        if ("box".equals(line.getUnitMode())) {
            if (line.getBoxSpec() == null || line.getBoxSpec().signum() <= 0) return;
            effectiveUnit = line.getUnitPrice().divide(line.getBoxSpec(), 4, RoundingMode.HALF_UP);
        } else if (line.getUnitMode() == null) {
            return;
        }
        BigDecimal last = purchasePriceMapper.lastPrice(line.getProductId(), result.getSupplierId(), null);
        if (last == null || last.signum() <= 0) return;
        BigDecimal pct = effectiveUnit.subtract(last)
                .multiply(new BigDecimal("100"))
                .divide(last, 1, RoundingMode.HALF_UP);
        line.setLastUnitPrice(last);
        line.setPriceChangePct(pct);
        if (pct.abs().compareTo(PRICE_WARN_PCT) > 0) {
            line.setPriceAlert(true);
            String dir = pct.signum() >= 0 ? "上涨 +" : "下降 ";
            line.getWarnings().add(String.format("进价较上次(¥%s)%s%s%%，请核对单价与箱规",
                    last.stripTrailingZeros().toPlainString(), dir, pct.toPlainString()));
        }
        if (pct.compareTo(PRICE_HARD_PCT) > 0) {
            result.getHardStopReasons().add(String.format("商品「%s」进价暴涨 +%s%%(上次¥%s→本次¥%s)，触发高危确认",
                    line.getProductName(), pct.toPlainString(),
                    last.stripTrailingZeros().toPlainString(),
                    effectiveUnit.setScale(2, RoundingMode.HALF_UP).toPlainString()));
        }
    }

    private void checkDuplicateReceipts(Preview result) {
        if (docHeadMapper == null) return;
        LocalDate since = LocalDate.now().minusDays(14);
        List<DocHead> recent = docHeadMapper.selectList(new LambdaQueryWrapper<DocHead>()
                .eq(DocHead::getDocType, DocType.PURCHASE_IN)
                .ne(DocHead::getDocStatus, DocStatus.VOID)
                .ge(DocHead::getBizDate, since));
        if (recent == null || recent.isEmpty()) return;
        for (DocHead doc : recent) {
            boolean docNoHit = result.getDocumentNo() != null
                    && doc.getRemark() != null && doc.getRemark().contains(result.getDocumentNo());
            boolean sameCombo = result.getSupplierId() != null
                    && result.getSupplierId().equals(doc.getSupplierId())
                    && result.getBizDate() != null && doc.getBizDate() != null
                    && result.getBizDate().equals(doc.getBizDate().toString())
                    && doc.getTotalAmount() != null
                    && result.getCalculatedTotal().signum() > 0
                    && doc.getTotalAmount().subtract(result.getCalculatedTotal()).abs().compareTo(DUP_TOLERANCE) <= 0;
            if (docNoHit || sameCombo) {
                String msg = String.format("疑似重复录单：与已有入库单 %s(%s, ¥%s) 单号或同供同日同额高度一致",
                        doc.getDocNo(), doc.getBizDate(), doc.getTotalAmount());
                result.getDuplicateWarnings().add(msg);
                result.getHardStopReasons().add(msg);
            }
        }
    }

    private ProductNames uniqueProducts() {
        ProductNames names = new ProductNames();
        Map<Long, Product> products = new HashMap<>();
        for (Product product : productMapper.selectList(null)) {
            if ("停售".equals(product.getProductStatus())) continue;
            products.put(product.getId(), product);
            names.add(product.getProductName(), product);
        }
        for (SkuAlias alias : aliasMapper.selectList(null)) {
            names.add(alias.getAliasName(), products.get(alias.getProductId()));
        }
        names.ambiguous.forEach(names.unique::remove);
        return names;
    }

    private static class ProductNames {
        private final Map<String, Product> unique = new HashMap<>();
        private final Set<String> ambiguous = new HashSet<>();
        private final Map<Long, Set<String>> namesByProduct = new HashMap<>();
        private final Map<Long, Product> products = new HashMap<>();

        void add(String name, Product product) {
            if (name == null || product == null) return;
            String key = normalize(name);
            if (key.isEmpty()) return;
            namesByProduct.computeIfAbsent(product.getId(), id -> new HashSet<>()).add(key);
            products.put(product.getId(), product);
            Product previous = unique.putIfAbsent(key, product);
            if (previous != null && !previous.getId().equals(product.getId())) ambiguous.add(key);
        }

        Product match(String sourceName, String sourceSpec) {
            String name = normalize(sourceName);
            if (sourceSpec == null) return unique.get(name);
            String spec = normalize(sourceSpec);
            if (spec.isEmpty()) return null;
            Product combined = unique.get(normalize(sourceName + sourceSpec));
            if (combined != null) return combined;
            Product exact = unique.get(name);
            if (exact == null) return null;
            for (String knownName : namesByProduct.get(exact.getId())) {
                int start = knownName.indexOf(spec);
                while (start >= 0) {
                    int end = start + spec.length();
                    boolean leftBoundary = start == 0 || (!Character.isDigit(knownName.charAt(start - 1))
                            && knownName.charAt(start - 1) != '.');
                    boolean rightBoundary = end == knownName.length() || (!Character.isDigit(knownName.charAt(end))
                            && knownName.charAt(end) != '.');
                    if (leftBoundary && rightBoundary) return exact;
                    start = knownName.indexOf(spec, start + 1);
                }
            }
            return null;
        }

        List<Candidate> suggest(String sourceName, String sourceSpec) {
            String name = normalize(sourceName);
            String spec = sourceSpec == null ? "" : normalize(sourceSpec);
            Set<String> required = numbers(name + " " + spec);
            String query = words(name);
            String specWords = words(spec);
            if (specWords.length() >= 2 && !query.contains(specWords)) query += specWords;
            if (query.length() < 2) return java.util.Collections.emptyList();
            List<Candidate> candidates = new ArrayList<>();
            for (Map.Entry<Long, Set<String>> entry : namesByProduct.entrySet()) {
                if (!required.isEmpty() && entry.getValue().stream().noneMatch(n -> compatibleNumbers(required, numbers(n)))) continue;
                double score = 0;
                for (String known : entry.getValue()) {
                    score = Math.max(score, similarity(query, words(known), !required.isEmpty()));
                }
                if (score < 0.65) continue;
                Product product = products.get(entry.getKey());
                Candidate candidate = new Candidate();
                candidate.setProductId(product.getId());
                candidate.setProductName(product.getProductName());
                candidate.setSkuCode(product.getSkuCode());
                candidate.setBoxSpec(product.getBoxSpec());
                candidate.setUnit(product.getUnit());
                candidate.setScore(score);
                candidates.add(candidate);
            }
            candidates.sort(Comparator.comparingDouble(Candidate::getScore).reversed()
                    .thenComparing(Candidate::getProductId));
            return new ArrayList<>(candidates.subList(0, Math.min(3, candidates.size())));
        }

        private static Set<String> numbers(String value) {
            Set<String> numbers = new HashSet<>();
            Matcher matcher = Pattern.compile("\\d+(?:[.\\-/]\\d+)*(?:ml|kg|g|克|千克)?").matcher(value);
            while (matcher.find()) numbers.add(matcher.group());
            return numbers;
        }

        private static boolean compatibleNumbers(Set<String> required, Set<String> known) {
            for (String token : required) {
                if (known.contains(token)) continue;
                if (!token.matches("\\d+(?:\\.\\d+)?") || known.stream().noneMatch(n ->
                        n.matches(Pattern.quote(token) + "(?:ml|kg|g|克|千克)"))) return false;
            }
            return true;
        }

        private static String words(String value) {
            return value.replaceAll("\\d+(?:[.\\-/]\\d+)*(?:ml|kg|g|克|千克)?", "")
                    .replaceAll("[^\\p{IsHan}a-z]", "");
        }

        private static double similarity(String query, String known, boolean hasSize) {
            if (query.equals(known)) return 1;
            if (query.length() >= (hasSize ? 3 : 4) && known.length() >= query.length()
                    && (double) query.length() / known.length() >= 0.55) {
                int matched = 0;
                for (int i = 0; i < known.length() && matched < query.length(); i++) {
                    if (known.charAt(i) == query.charAt(matched)) matched++;
                }
                if (matched == query.length()) return 0.94;
            }
            if (query.length() < 4 || known.length() < 4) return 0;
            int[] previous = new int[known.length() + 1];
            for (int j = 0; j <= known.length(); j++) previous[j] = j;
            for (int i = 1; i <= query.length(); i++) {
                int[] current = new int[known.length() + 1];
                current[0] = i;
                for (int j = 1; j <= known.length(); j++) current[j] = Math.min(Math.min(
                        current[j - 1] + 1, previous[j] + 1), previous[j - 1]
                        + (query.charAt(i - 1) == known.charAt(j - 1) ? 0 : 1));
                previous = current;
            }
            return Math.min(0.90, 1.0 - (double) previous[known.length()] / Math.max(query.length(), known.length()));
        }
    }

    private static String normalize(String name) {
        String normalized = Normalizer.normalize(name, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        Matcher volumes = VOLUME.matcher(normalized);
        StringBuffer result = new StringBuffer();
        while (volumes.find()) {
            BigDecimal value = new BigDecimal(volumes.group(1));
            if ("升".equals(volumes.group(2)) || "l".equals(volumes.group(2))) {
                value = value.multiply(new BigDecimal("1000"));
            }
            volumes.appendReplacement(result, Matcher.quoteReplacement(value.stripTrailingZeros().toPlainString() + "ml"));
        }
        volumes.appendTail(result);
        return result.toString().replaceAll("[\\p{Punct}&&[^.\\-+/*]]|[，。；：（）【】]", "");
    }

    private static String unitMode(String sourceUnit, String productUnit) {
        if (sourceUnit == null) return null;
        String unit = Normalizer.normalize(sourceUnit, Normalizer.Form.NFKC).replaceAll("\\s+", "");
        if (unit.isEmpty()) return null;
        if (productUnit != null && unit.equals(Normalizer.normalize(productUnit, Normalizer.Form.NFKC)
                .replaceAll("\\s+", ""))) return "base";
        if ("箱".equals(unit) || "件".equals(unit) || "整箱".equals(unit) || "整件".equals(unit)) return "box";
        return null;
    }

    private static String trim(String text) {
        return text == null || text.trim().isEmpty() || "null".equalsIgnoreCase(text.trim()) ? null : text.trim();
    }

    private static BigDecimal decimal(Object value) {
        if (value == null) return null;
        try {
            return new BigDecimal(value.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String imageMime(byte[] bytes) {
        if (bytes.length >= 8 && (bytes[0] & 0xff) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N'
                && bytes[3] == 'G' && bytes[4] == '\r' && bytes[5] == '\n') return "image/png";
        if (bytes.length >= 3 && (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xd8
                && (bytes[2] & 0xff) == 0xff) return "image/jpeg";
        return null;
    }

    private static void verifyImage(byte[] bytes) {
        try (javax.imageio.stream.ImageInputStream stream = javax.imageio.ImageIO.createImageInputStream(
                new ByteArrayInputStream(bytes))) {
            java.util.Iterator<javax.imageio.ImageReader> readers = javax.imageio.ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw new BizException("照片无法读取，请上传清晰的 JPG 或 PNG");
            javax.imageio.ImageReader reader = readers.next();
            try {
                reader.setInput(stream);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width < 400 || height < 400 || (long) width * height > 40_000_000L) {
                    throw new BizException("照片分辨率过低或过大，请使用清晰的单据照片");
                }
            } finally {
                reader.dispose();
            }
        } catch (IOException e) {
            throw new BizException("照片无法读取，请上传清晰的 JPG 或 PNG");
        }
    }
}
