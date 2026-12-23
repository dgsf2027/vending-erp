package top.aole.vend.modules.ai.service;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.IdUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.digest.DigestUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import top.aole.vend.common.config.LlmProperties;
import top.aole.vend.common.exception.BizException;
import top.aole.vend.modules.ai.domain.AiScenes;
import top.aole.vend.modules.ai.domain.LlmReply;
import top.aole.vend.modules.ai.mapper.LlmCallLogMapper;
import top.aole.vend.modules.basedata.domain.entity.Supplier;
import top.aole.vend.modules.basedata.infrastructure.mapper.SupplierMapper;
import top.aole.vend.modules.claim.domain.entity.Claim;
import top.aole.vend.modules.claim.mapper.ClaimMapper;
import top.aole.vend.modules.money.domain.entity.Account;
import top.aole.vend.modules.money.domain.entity.Attachment;
import top.aole.vend.modules.money.domain.entity.CashFlow;
import top.aole.vend.modules.money.mapper.AccountMapper;
import top.aole.vend.modules.money.mapper.AttachmentMapper;
import top.aole.vend.modules.money.mapper.CashFlowMapper;
import top.aole.vend.modules.money.service.AttachmentService;
import top.aole.vend.modules.settle.domain.entity.SettleBill;
import top.aole.vend.modules.settle.mapper.SettleBillMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 接入点#2 · 财务凭证智能识别与顶部翻转预览 (P0-4 升级):
 * - 统一经 LlmGateway.invokeVision / invoke 走本地 8200 AI 中台(脱敏+防注入+0ms优雅降级);
 * - 支持「先传临时凭证/贴一句话 → 识别分类与防重查重 → 建单时自动挂附件」;
 * - 确定性底座负责: 60天同额同日流水防重、文件SHA-256防重、>5000大额T3硬停、
 *   真实账户匹配(禁推虚拟账户)、待付款结算单/待收索赔单精准匹配。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CredentialOcrService {

    static final String VISION_PROMPT = AiPromptGuard.DEFENSE_PREAMBLE + "\n"
            + "你是财务凭证识别员。请从这张凭证图片中抄录真实票面信息(绝不算账、绝不编造)。\n"
            + "只输出 JSON:{\"docKind\":\"expense|payment|claim|settlement|offline_sale\","
            + "\"expenseCategory\":\"电费|维修|杂支|设备购置|null\","
            + "\"amount\":null,\"feeAmount\":null,\"bizDate\":null,\"counterparty\":null,"
            + "\"accountHint\":null,\"summary\":null};识别不出填 null。";

    public static final BigDecimal LARGE_AMOUNT_THRESHOLD = new BigDecimal("5000");

    private static final Pattern AMOUNT_IN_NAME = Pattern.compile("(\\d+(?:\\.\\d{1,2})?)");
    private static final Pattern AMOUNT_CN = Pattern.compile("(?:[¥￥]|金额[:：]?|支付|实付|转账|收款|电费|维修费?|杂费|货款|结算|赔付|共)\\s*(\\d+(?:\\.\\d{1,2})?)(?!号机|号|月|日|个|台|箱|瓶)\\s*元?");
    private static final Pattern AMOUNT_YUAN = Pattern.compile("(\\d+(?:\\.\\d{1,2})?)\\s*元");
    private static final Pattern FEE_PAT = Pattern.compile("(?:手续费|扣费|佣金)\\s*[:：]?\\s*[¥￥]?\\s*(\\d+(?:\\.\\d{1,2})?)");
    private static final Pattern DATE_YMD = Pattern.compile("(20\\d{2})[-/.年](\\d{1,2})[-/.月](\\d{1,2})日?");

    private final AttachmentMapper attachmentMapper;
    private final LlmGateway llmGateway;
    private final LlmProperties llmProperties;
    private final LlmCallLogMapper llmCallLogMapper;
    private final AttachmentService attachmentService;
    private final AccountMapper accountMapper;
    private final SupplierMapper supplierMapper;
    private final SettleBillMapper settleBillMapper;
    private final ClaimMapper claimMapper;
    private final CashFlowMapper cashFlowMapper;

    /** 暂存凭证内存缓存(用于先识图后建单一步自动挂载附件),同时记录近期上传 SHA-256 防双录 */
    private final Map<String, TempVoucher> tempStore = new ConcurrentHashMap<>();
    private final Map<String, String> recentShaRegistry = new ConcurrentHashMap<>();

    private static final int MAX_TEMP_ENTRIES = 32;
    private static final long MAX_TEMP_TOTAL_BYTES = 32L * 1024 * 1024;

    @Data
    private static class TempVoucher {
        private String token;
        private String fileName;
        private byte[] content;
        private String sha256;
        private String uploader;
        private LocalDateTime createdAt;
    }

    @Data
    public static class VoucherPreviewResp {
        private String tempToken;
        private String fileName;
        private String fileSha256;
        private String docKind; // expense / payment / claim / settlement / offline_sale
        private String docKindLabel;
        private String expenseCategory; // 电费 / 维修 / 杂支 / 设备购置
        private BigDecimal amount;
        private BigDecimal feeAmount;
        private String bizDate;
        private String counterparty;
        private String accountHint;
        private String summary;
        private Long suggestedAccountId;
        private String suggestedAccountName;
        private Long matchedSupplierId;
        private String matchedSupplierName;
        private Long matchedSettleBillId;
        private String matchedSettleBillNo;
        private Long matchedClaimId;
        private String matchedClaimNo;
        private boolean duplicateWarning;
        private String duplicateReason;
        private boolean largeAmountWarning;
        private boolean t3HardStop;
        private List<String> hardStopReasons = new ArrayList<>();
        private Map<String, String> fieldStates = new LinkedHashMap<>();
        private Long llmCallId;
        private String sourceMode; // ai-hub / rule-0ms / degraded
        private boolean degraded;
        private String degradedReason;
    }

    /** 原有接口(保持 AiFamilyTest 100% 兼容,真网关统一经 LlmGateway.invokeVision) */
    @Transactional(rollbackFor = Exception.class)
    public JSONObject recognize(Long attachmentId, boolean force) {
        Attachment att = attachmentMapper.selectById(attachmentId);
        if (att == null) {
            throw new BizException("凭证附件不存在:id=" + attachmentId);
        }
        if (!force && att.getOcrJson() != null) {
            top.aole.vend.modules.ai.domain.entity.LlmCallLog prev =
                    att.getLlmCallId() == null ? null : llmCallLogMapper.selectById(att.getLlmCallId());
            if (prev != null && prev.getCreateTime() != null
                    && prev.getCreateTime().toLocalDate().equals(LocalDate.now())) {
                JSONObject cached = new JSONObject(att.getOcrJson());
                cached.set("cacheHit", true);
                return cached;
            }
        }

        JSONObject extracted;
        String reasoning;
        Long callId;
        boolean cacheHit = false;
        String source;

        if (llmProperties.isConfigured()) {
            try {
                java.io.File file = new java.io.File(att.getFilePath());
                byte[] bytes = FileUtil.readBytes(file);
                String ext = FileUtil.extName(file.getName()).toLowerCase(Locale.ROOT);
                String mime = "png".equals(ext) ? "image/png" : "image/jpeg";
                LlmGateway.GatewayResult gw = llmGateway.invokeVision(LlmGateway.LlmTask.builder()
                        .scene(AiScenes.OCR)
                        .sceneLabel("财务凭证识图")
                        .bizKey("att:" + attachmentId)
                        .prompt(VISION_PROMPT)
                        .reasoning("8200 AI 中台视觉识别: 图片 → JSON 抽取,LLM 只抄录不算账。")
                        .inputDigest(new JSONObject().set("attachmentId", attachmentId).set("fileName", att.getFileName()).toString())
                        .confidence(new BigDecimal("0.85"))
                        .confidenceSource("computed")
                        .promptFingerprint("credential-ocr-v2")
                        .fallbackText("")
                        .build(), bytes, mime, force);
                callId = gw.getCall().getId();
                cacheHit = gw.isCacheHit();
                if (gw.isDegraded() || StrUtil.isBlank(gw.getCall().getOutputText())) {
                    extracted = mockExtract(att);
                    source = "degraded";
                } else {
                    extracted = parseVisionJson(gw.getCall().getOutputText(), att);
                    source = "ai-hub";
                }
            } catch (Exception ex) {
                log.warn("[OCR] 凭证识图异常,降级本地兜底: {}", ex.getMessage());
                extracted = mockExtract(att);
                source = "degraded";
                callId = recordFallback(att, extracted, "AI 中台识图降级兜底", force);
            }
        } else {
            extracted = mockExtract(att);
            source = "mock";
            reasoning = "mock 断路:未配 LLM key,不读图不外呼。金额从文件名抠数字(抠不到给占位 100),日期取今天,对方为占位文案——预填后必须人工核改。";
            callId = recordFallback(att, extracted, reasoning, force);
        }

        JSONObject ocr = new JSONObject();
        ocr.set("amount", extracted.get("amount"));
        ocr.set("bizDate", extracted.getStr("bizDate"));
        ocr.set("counterparty", AiPiiSanitizer.sanitize(extracted.getStr("counterparty")));
        ocr.set("source", source);
        ocr.set("llmCallId", callId);
        ocr.set("cacheHit", cacheHit);

        Attachment patch = new Attachment();
        patch.setId(att.getId());
        patch.setOcrJson(ocr.toString());
        patch.setLlmCallId(callId);
        attachmentMapper.updateById(patch);
        return ocr;
    }

    /**
     * P0-4 顶部翻转凭证识别预览:支持上传图片/PDF 或粘贴一句话财务说明;
     * 绝不抛 500 赶走用户,8200 不可用自动切「左侧原图对照 + 右侧手填」降级态。
     */
    public VoucherPreviewResp previewVoucher(MultipartFile file, String rawText) {
        return previewVoucher(file, rawText, "未知操作人");
    }

    public VoucherPreviewResp previewVoucher(MultipartFile file, String rawText, String uploader) {
        boolean hasFile = file != null && !file.isEmpty();
        String sanitizedText = AiPiiSanitizer.sanitize(StrUtil.trimToEmpty(rawText));
        if (!hasFile && sanitizedText.isEmpty()) {
            throw new BizException("请上传凭证截图/PDF，或输入一句话财务说明");
        }

        VoucherPreviewResp resp = new VoucherPreviewResp();
        resp.setBizDate(LocalDate.now().toString());
        resp.setDocKind("expense");
        resp.setSourceMode("rule-0ms");

        byte[] fileBytes = null;
        String fileName = null;
        String ext = "";

        if (hasFile) {
            try {
                fileBytes = file.getBytes();
            } catch (IOException e) {
                throw new BizException("读取凭证文件失败:" + e.getMessage());
            }
            if (fileBytes.length > 20 * 1024 * 1024) {
                throw new BizException("凭证文件超过 20MB 上限");
            }
            fileName = FileUtil.getName(StrUtil.nullToEmpty(file.getOriginalFilename()));
            ext = FileUtil.extName(fileName).toLowerCase(Locale.ROOT);
            String sha = DigestUtil.sha256Hex(fileBytes);
            String token = "VCH-" + IdUtil.fastSimpleUUID();
            TempVoucher tv = new TempVoucher();
            tv.setToken(token);
            tv.setFileName(fileName);
            tv.setContent(fileBytes);
            tv.setSha256(sha);
            tv.setUploader(StrUtil.blankToDefault(uploader, "未知操作人"));
            tv.setCreatedAt(LocalDateTime.now());
            evictExpiredTemp();
            enforceTempCapacity(fileBytes.length);
            tempStore.put(token, tv);

            resp.setTempToken(token);
            resp.setFileName(fileName);
            resp.setFileSha256(sha);

            // 检查是否重复上传同一张截图/发票文件
            if (recentShaRegistry.containsKey(sha)) {
                resp.setDuplicateWarning(true);
                resp.setDuplicateReason("检测到相同凭证文件指纹(曾用于 " + recentShaRegistry.get(sha) + "),谨防同一张截图重复入账");
            }
        }

        // 1. 先跑 0ms 本地规则解析(文本或文件名/PDF可读文本)
        String textForLocal = sanitizedText;
        if (textForLocal.isEmpty() && hasFile && "pdf".equals(ext)) {
            textForLocal = AiPiiSanitizer.sanitize(extractPlainPdfSnippet(fileBytes));
        }
        if (!textForLocal.isEmpty()) {
            parseTextLocal0ms(textForLocal, resp);
        } else if (fileName != null) {
            parseFileNameHint(fileName, resp);
        }

        // 2. 若 8200 中台在线则调用视觉/文本模型精修(失败自动降级,绝不报错阻断)
        if (hasFile && ("jpg".equals(ext) || "jpeg".equals(ext) || "png".equals(ext) || "webp".equals(ext))) {
            if (llmProperties.isConfigured()) {
                String mime = "png".equals(ext) ? "image/png" : ("webp".equals(ext) ? "image/webp" : "image/jpeg");
                String hash = resp.getFileSha256().substring(0, 16);
                LlmGateway.GatewayResult gw = llmGateway.invokeVision(LlmGateway.LlmTask.builder()
                        .scene(AiScenes.OCR)
                        .sceneLabel("财务凭证顶部识图")
                        .bizKey("vch-img:" + hash)
                        .prompt(VISION_PROMPT)
                        .reasoning("8200 AI 中台视觉识别财务凭证,金额与账户强制人工核对确认")
                        .inputDigest(new JSONObject().set("fileName", fileName).set("sha256", hash).toString())
                        .confidence(new BigDecimal("0.85"))
                        .confidenceSource("fixed")
                        .promptFingerprint("voucher-preview-v1")
                        .fallbackText("")
                        .build(), fileBytes, mime, false);
                resp.setLlmCallId(gw.getCall().getId());
                if ("degraded".equals(gw.getCall().getModel()) || StrUtil.isBlank(gw.getCall().getOutputText())) {
                    resp.setDegraded(true);
                    resp.setSourceMode("degraded");
                    resp.setDegradedReason("AI 识单暂不可用，已切换「对照原图手填」模式，凭证附件已自动挂好");
                } else if (!StrUtil.startWith(gw.getCall().getModel(), "mock")) {
                    applyStructuredJson(gw.getCall().getOutputText(), resp);
                    resp.setSourceMode("ai-hub");
                }
            } else {
                resp.setDegraded(true);
                resp.setSourceMode("degraded");
                resp.setDegradedReason("AI 视觉中台未配置，已保留原图对照并自动挂载凭证附件，请核填金额与账户");
            }
        } else if (!sanitizedText.isEmpty() && llmProperties.isConfigured()) {
            String hash = DigestUtil.sha256Hex(sanitizedText).substring(0, 16);
            LlmGateway.GatewayResult gw = llmGateway.invoke(LlmGateway.LlmTask.builder()
                    .scene(AiScenes.OCR)
                    .sceneLabel("财务一句话起草")
                    .bizKey("vch-txt:" + hash)
                    .prompt(VISION_PROMPT + "\n" + AiPromptGuard.wrapUntrusted("voucher_text", sanitizedText))
                    .reasoning("0ms 本地规则解析 + 8200 语义精修财务凭证草稿")
                    .inputDigest(new JSONObject().set("chars", sanitizedText.length()).toString())
                    .confidence(new BigDecimal("0.85"))
                    .confidenceSource("fixed")
                    .promptFingerprint("voucher-text-v1")
                    .fallbackText("")
                    .build(), false);
            resp.setLlmCallId(gw.getCall().getId());
            if (gw.isDegraded()) {
                resp.setDegraded(true);
                resp.setSourceMode("degraded");
                resp.setDegradedReason("AI 中台暂不可用，已用本地规则 0ms 拆好草稿");
            } else if (!StrUtil.startWith(gw.getCall().getModel(), "mock") && !"rule-0ms".equals(gw.getCall().getModel())) {
                applyStructuredJson(gw.getCall().getOutputText(), resp);
                resp.setSourceMode("ai-hub");
            }
        } else if (hasFile && "pdf".equals(ext)) {
            resp.setDegraded(true);
            resp.setSourceMode("degraded");
            resp.setDegradedReason("PDF 电子发票已自动暂存待挂凭证，请对照发票核填金额与账户");
        }

        // 3. 确定性后端兜底: 真实账户/供应商/待付结算单/待收索赔匹配 + 60天同额防重 + 大额硬停 + 软锁摘要
        resp.setDocKindLabel(labelOfKind(resp.getDocKind()));
        matchDeterministicEntities(resp);
        checkCashFlowDuplicateAndHardStop(resp);
        if (StrUtil.isBlank(resp.getSummary())) {
            resp.setSummary(buildSoftSummary(resp));
        }
        computeFieldStates(resp);
        return resp;
    }

    /** 将暂存凭证一步正式绑定到刚创建的业务单据(100% 走 AttachmentService 安全校验与归档) */
    @Transactional(rollbackFor = Exception.class)
    public Long bindTemp(String tempToken, String refType, Long refId, String attType, Long userId, String operator) {
        if (StrUtil.isBlank(tempToken)) {
            throw new BizException("缺少暂存凭证令牌 tempToken");
        }
        TempVoucher tv = tempStore.get(tempToken);
        if (tv == null) {
            throw new BizException("暂存凭证已过期，请重新上传凭证");
        }
        String op = StrUtil.blankToDefault(operator, "未知操作人");
        if (StrUtil.isNotBlank(tv.getUploader()) && !"未知操作人".equals(tv.getUploader())
                && !"未知操作人".equals(op) && !tv.getUploader().equals(op)) {
            throw new BizException("暂存凭证归属校验失败:只能由上传人本人绑定");
        }
        Long attId = attachmentService.upload(refType, refId, attType, tv.getFileName(), tv.getContent(), userId, operator);
        if (StrUtil.isNotBlank(tv.getSha256())) {
            recentShaRegistry.put(tv.getSha256(), refType + "#" + refId);
        }
        tempStore.remove(tempToken);
        return attId;
    }

    /** 供单测/运维记录已归档指纹 */
    public void registerArchivedSha(String sha256, String refLabel) {
        if (StrUtil.isNotBlank(sha256)) {
            recentShaRegistry.put(sha256, refLabel);
        }
    }

    private void parseTextLocal0ms(String text, VoucherPreviewResp r) {
        // 分类判定
        if (text.contains("货款") || text.contains("供应商") || text.contains("结货款") || text.contains("付给")) {
            r.setDocKind("payment");
        } else if (text.contains("赔付") || text.contains("索赔") || text.contains("退款赔")) {
            r.setDocKind("claim");
        } else if (text.contains("平台结算") || text.contains("平台打款") || text.contains("结算账单")) {
            r.setDocKind("settlement");
        } else if (text.contains("顾客") || text.contains("线下收") || text.contains("微信直转") || text.contains("吞货直转")) {
            r.setDocKind("offline_sale");
        } else {
            r.setDocKind("expense");
        }

        // 支出四分类
        if (text.contains("电费") || text.contains("电业") || text.contains("物业水电")) {
            r.setExpenseCategory("电费");
        } else if (text.contains("维修") || text.contains("修机") || text.contains("配件") || text.contains("换锁")) {
            r.setExpenseCategory("维修");
        } else if (text.contains("设备") || text.contains("买机器") || text.contains("购置")) {
            r.setExpenseCategory("设备购置");
        } else {
            r.setExpenseCategory("杂支");
        }

        // 手续费
        Matcher fm = FEE_PAT.matcher(text);
        if (fm.find()) {
            r.setFeeAmount(new BigDecimal(fm.group(1)).setScale(2, RoundingMode.HALF_UP));
        }

        // 金额(优先匹配显式带“元”的金额,防止把“3号机”误识别为金额)
        Matcher ym = AMOUNT_YUAN.matcher(text);
        if (ym.find()) {
            r.setAmount(new BigDecimal(ym.group(1)).setScale(2, RoundingMode.HALF_UP));
        } else {
            Matcher am = AMOUNT_CN.matcher(text);
            if (am.find()) {
                r.setAmount(new BigDecimal(am.group(1)).setScale(2, RoundingMode.HALF_UP));
            }
        }

        // 日期
        Matcher dm = DATE_YMD.matcher(text);
        if (dm.find()) {
            try {
                r.setBizDate(LocalDate.of(Integer.parseInt(dm.group(1)),
                        Integer.parseInt(dm.group(2)), Integer.parseInt(dm.group(3))).toString());
            } catch (RuntimeException ignore) {}
        }

        // 账户线索
        if (text.contains("现金")) r.setAccountHint("现金");
        else if (text.contains("垫付") || text.contains("私人")) r.setAccountHint("老板垫付");
        else if (text.contains("对公") || text.contains("银行")) r.setAccountHint("对公");
        else if (text.contains("微信")) r.setAccountHint("微信");

        // 对方提取
        Matcher cp = Pattern.compile("(?:给|向|付给|收到)([\\u4e00-\\u9fa5A-Za-z0-9]{2,16}?)(?:交|付|转|结|的|本月|货款|电费|维修)").matcher(text);
        if (cp.find()) {
            r.setCounterparty(cp.group(1));
        }
    }

    private void parseFileNameHint(String fileName, VoucherPreviewResp r) {
        if (fileName.contains("电费")) r.setExpenseCategory("电费");
        else if (fileName.contains("维修")) r.setExpenseCategory("维修");
        if (fileName.contains("货款") || fileName.contains("付款")) r.setDocKind("payment");
        else if (fileName.contains("结算")) r.setDocKind("settlement");
        else if (fileName.contains("赔")) r.setDocKind("claim");
    }

    private void applyStructuredJson(String output, VoucherPreviewResp r) {
        if (StrUtil.isBlank(output)) return;
        int s = output.indexOf('{');
        int e = output.lastIndexOf('}');
        if (s < 0 || e <= s) return;
        try {
            JSONObject obj = JSONUtil.parseObj(output.substring(s, e + 1));
            AiPromptGuard.assertNoDecisionKeys(obj);
            if (StrUtil.isNotBlank(obj.getStr("docKind"))) r.setDocKind(obj.getStr("docKind").trim());
            if (StrUtil.isNotBlank(obj.getStr("expenseCategory"))) r.setExpenseCategory(obj.getStr("expenseCategory").trim());
            if (obj.getBigDecimal("amount") != null && obj.getBigDecimal("amount").compareTo(BigDecimal.ZERO) > 0) {
                r.setAmount(obj.getBigDecimal("amount").setScale(2, RoundingMode.HALF_UP));
            }
            if (obj.getBigDecimal("feeAmount") != null) {
                r.setFeeAmount(obj.getBigDecimal("feeAmount").setScale(2, RoundingMode.HALF_UP));
            }
            if (StrUtil.isNotBlank(obj.getStr("bizDate"))) r.setBizDate(obj.getStr("bizDate").trim());
            if (StrUtil.isNotBlank(obj.getStr("counterparty"))) r.setCounterparty(AiPiiSanitizer.sanitize(obj.getStr("counterparty").trim()));
            if (StrUtil.isNotBlank(obj.getStr("accountHint"))) r.setAccountHint(obj.getStr("accountHint").trim());
            if (StrUtil.isNotBlank(obj.getStr("summary"))) r.setSummary(AiPiiSanitizer.sanitize(obj.getStr("summary").trim()));
        } catch (RuntimeException ex) {
            log.warn("[OCR] 结构化 JSON 精修忽略: {}", ex.getMessage());
        }
    }

    private void matchDeterministicEntities(VoucherPreviewResp r) {
        // 1. 仅从真实启用账户中推荐(严禁推荐虚拟账户)
        List<Account> realAccounts = accountMapper.selectList(new LambdaQueryWrapper<Account>()
                .eq(Account::getStatus, 1)
                .eq(Account::getIsVirtual, 0)
                .orderByAsc(Account::getId));
        if (!realAccounts.isEmpty()) {
            Account pick = realAccounts.get(0);
            if (StrUtil.isNotBlank(r.getAccountHint())) {
                for (Account a : realAccounts) {
                    if (StrUtil.containsIgnoreCase(a.getAccountName(), r.getAccountHint())
                            || StrUtil.containsIgnoreCase(a.getAccountType(), r.getAccountHint())) {
                        pick = a;
                        break;
                    }
                }
            }
            r.setSuggestedAccountId(pick.getId());
            r.setSuggestedAccountName(pick.getAccountName());
        }

        // 2. 供应商模糊匹配 + 待付款结算单精准匹配
        if (StrUtil.isNotBlank(r.getCounterparty())) {
            List<Supplier> suppliers = supplierMapper.selectList(new LambdaQueryWrapper<Supplier>());
            for (Supplier sp : suppliers) {
                if (StrUtil.isNotBlank(sp.getSupplierName())
                        && (sp.getSupplierName().contains(r.getCounterparty())
                        || r.getCounterparty().contains(sp.getSupplierName()))) {
                    r.setMatchedSupplierId(sp.getId());
                    r.setMatchedSupplierName(sp.getSupplierName());
                    if ("expense".equals(r.getDocKind())) {
                        r.setDocKind("payment");
                        r.setDocKindLabel(labelOfKind("payment"));
                    }
                    break;
                }
            }
        }
        if (r.getMatchedSupplierId() != null) {
            List<SettleBill> bills = settleBillMapper.selectList(new LambdaQueryWrapper<SettleBill>()
                    .eq(SettleBill::getSupplierId, r.getMatchedSupplierId())
                    .eq(SettleBill::getBillStatus, SettleBill.ST_PENDING_PAY)
                    .orderByAsc(SettleBill::getDueDate));
            for (SettleBill b : bills) {
                if (r.getAmount() != null && b.getAmountActual() != null
                        && b.getAmountActual().subtract(r.getAmount()).abs().compareTo(new BigDecimal("0.01")) <= 0) {
                    r.setMatchedSettleBillId(b.getId());
                    r.setMatchedSettleBillNo(b.getBillNo());
                    break;
                }
            }
            if (r.getMatchedSettleBillId() == null && !bills.isEmpty()) {
                r.setMatchedSettleBillId(bills.get(0).getId());
                r.setMatchedSettleBillNo(bills.get(0).getBillNo());
            }
        }

        // 3. 索赔待到账匹配
        if ("claim".equals(r.getDocKind())) {
            List<Claim> pendingClaims = claimMapper.selectList(new LambdaQueryWrapper<Claim>()
                    .eq(Claim::getClaimStatus, Claim.STATUS_PENDING)
                    .orderByAsc(Claim::getId));
            if (!pendingClaims.isEmpty()) {
                Claim hit = pendingClaims.get(0);
                if (r.getAmount() != null) {
                    for (Claim c : pendingClaims) {
                        if (c.getAmount() != null
                                && c.getAmount().subtract(r.getAmount()).abs().compareTo(new BigDecimal("0.50")) <= 0) {
                            hit = c;
                            break;
                        }
                    }
                }
                r.setMatchedClaimId(hit.getId());
                r.setMatchedClaimNo(hit.getClaimNo());
            }
        }
    }

    private void checkCashFlowDuplicateAndHardStop(VoucherPreviewResp r) {
        // 60 天内同金额同日期流水查重(按目标日期精确区间查SQL,避免全局 LIMIT 200 漏查)
        if (!r.isDuplicateWarning() && r.getAmount() != null && StrUtil.isNotBlank(r.getBizDate())) {
            try {
                LocalDate targetDate = LocalDate.parse(r.getBizDate());
                if (!targetDate.isBefore(LocalDate.now().minusDays(60))) {
                    LocalDateTime dayStart = targetDate.atStartOfDay();
                    LocalDateTime dayEnd = targetDate.plusDays(1).atStartOfDay();
                    List<CashFlow> sameDay = cashFlowMapper.selectList(new LambdaQueryWrapper<CashFlow>()
                            .ge(CashFlow::getBizTime, dayStart)
                            .lt(CashFlow::getBizTime, dayEnd)
                            .orderByDesc(CashFlow::getId));
                    for (CashFlow cf : sameDay) {
                        if (cf.getAmount() != null
                                && cf.getAmount().subtract(r.getAmount()).abs().compareTo(new BigDecimal("0.01")) <= 0) {
                            r.setDuplicateWarning(true);
                            r.setDuplicateReason("近60天内同日期(" + r.getBizDate() + ")已存在同金额 ¥"
                                    + cf.getAmount() + " 流水(" + cf.getFlowNo() + " · " + cf.getCategory() + "),请核实防重复记账");
                            break;
                        }
                    }
                }
            } catch (RuntimeException ignore) {
                // 非标准日期格式不阻断
            }
        }
        if (r.isDuplicateWarning()) {
            r.setT3HardStop(true);
            r.getHardStopReasons().add(r.getDuplicateReason());
        }
        if (r.getAmount() != null && r.getAmount().compareTo(LARGE_AMOUNT_THRESHOLD) > 0) {
            r.setLargeAmountWarning(true);
            r.setT3HardStop(true);
            r.getHardStopReasons().add("单笔金额 ¥" + r.getAmount() + " 超过大额硬停阈值 ¥" + LARGE_AMOUNT_THRESHOLD + "，须人工二次核验");
        }
    }

    private String buildSoftSummary(VoucherPreviewResp r) {
        String cat = "expense".equals(r.getDocKind())
                ? StrUtil.blankToDefault(r.getExpenseCategory(), "杂支")
                : labelOfKind(r.getDocKind());
        String cp = StrUtil.blankToDefault(r.getMatchedSupplierName(), StrUtil.blankToDefault(r.getCounterparty(), ""));
        String date = StrUtil.blankToDefault(r.getBizDate(), LocalDate.now().toString());
        return cp.isEmpty() ? (cat + " · " + date) : (cat + " · " + cp + " · " + date);
    }

    private void computeFieldStates(VoucherPreviewResp r) {
        Map<String, String> fs = r.getFieldStates();
        fs.put("docKind", "green");
        fs.put("bizDate", StrUtil.isNotBlank(r.getBizDate()) ? "blue" : "amber");
        fs.put("amount", "amber");      // 资金金额强制标橙人工确认
        fs.put("accountId", "amber");   // 真实收付款账户强制标橙人工确认
        fs.put("summary", "blue");
    }

    private String labelOfKind(String k) {
        if ("payment".equals(k)) return "供应商付款";
        if ("claim".equals(k)) return "索赔到账";
        if ("settlement".equals(k)) return "平台结算";
        if ("offline_sale".equals(k)) return "线下直转收款";
        return "日常支出";
    }

    private String extractPlainPdfSnippet(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        String ascii = new String(bytes, StandardCharsets.ISO_8859_1);
        return ascii.length() > 4000 ? ascii.substring(0, 4000) : ascii;
    }

    private void enforceTempCapacity(int incomingBytes) {
        while (tempStore.size() >= MAX_TEMP_ENTRIES
                || totalTempBytes() + incomingBytes > MAX_TEMP_TOTAL_BYTES) {
            String oldestKey = null;
            LocalDateTime oldestAt = null;
            for (Map.Entry<String, TempVoucher> e : tempStore.entrySet()) {
                LocalDateTime t = e.getValue().getCreatedAt();
                if (oldestAt == null || (t != null && t.isBefore(oldestAt))) {
                    oldestAt = t;
                    oldestKey = e.getKey();
                }
            }
            if (oldestKey == null) break;
            tempStore.remove(oldestKey);
        }
    }

    private long totalTempBytes() {
        long sum = 0L;
        for (TempVoucher tv : tempStore.values()) {
            if (tv.getContent() != null) sum += tv.getContent().length;
        }
        return sum;
    }

    private void evictExpiredTemp() {
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(30);
        tempStore.entrySet().removeIf(e -> e.getValue().getCreatedAt().isBefore(cutoff));
    }

    private Long recordFallback(Attachment att, JSONObject extracted, String reasoning, boolean force) {
        String draft = String.format("[MOCK] 识别到金额 %s 元,日期 %s,对方「%s」,已预填表单,请人工核对修改。",
                extracted.getStr("amount"), extracted.getStr("bizDate"), extracted.getStr("counterparty"));
        LlmGateway.GatewayResult result = llmGateway.record(LlmGateway.LlmTask.builder()
                .scene(AiScenes.OCR)
                .bizKey("att:" + att.getId())
                .prompt(VISION_PROMPT)
                .reasoning(reasoning)
                .inputDigest(new JSONObject()
                        .set("attachmentId", att.getId())
                        .set("fileName", att.getFileName())
                        .set("attType", att.getAttType())
                        .set("refType", att.getRefType())
                        .set("refId", att.getRefId()).toString())
                .confidence(new BigDecimal("0.30"))
                .confidenceSource("fixed")
                .promptFingerprint("credential-ocr-v2")
                .fallbackText(draft)
                .build(), LlmReply.mock(draft), force);
        return result.getCall().getId();
    }

    private JSONObject parseVisionJson(String reply, Attachment att) {
        try {
            int s = reply.indexOf('{');
            int e = reply.lastIndexOf('}');
            if (s >= 0 && e > s) {
                JSONObject parsed = JSONUtil.parseObj(reply.substring(s, e + 1));
                AiPromptGuard.assertNoDecisionKeys(parsed);
                return new JSONObject()
                        .set("amount", parsed.get("amount"))
                        .set("bizDate", parsed.getStr("bizDate"))
                        .set("counterparty", parsed.getStr("counterparty"))
                        .set("fileName", att.getFileName());
            }
        } catch (RuntimeException ex) {
            log.warn("[OCR] 解析 vision JSON 失败: {}", ex.getMessage());
        }
        return mockExtract(att);
    }

    private JSONObject mockExtract(Attachment att) {
        BigDecimal amount = new BigDecimal("100.00");
        String name = att.getFileName() == null ? "" : att.getFileName();
        Matcher m = AMOUNT_IN_NAME.matcher(name);
        if (m.find()) {
            try {
                BigDecimal v = new BigDecimal(m.group(1));
                if (v.compareTo(BigDecimal.ZERO) > 0 && v.compareTo(new BigDecimal("1000000")) < 0) {
                    amount = v.setScale(2, RoundingMode.HALF_UP);
                }
            } catch (NumberFormatException ignore) {}
        }
        return new JSONObject()
                .set("amount", amount)
                .set("bizDate", LocalDate.now().toString())
                .set("counterparty", "[MOCK] 请核对对方名称")
                .set("fileName", name);
    }
}
