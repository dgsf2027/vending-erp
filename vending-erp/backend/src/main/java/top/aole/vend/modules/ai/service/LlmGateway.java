package top.aole.vend.modules.ai.service;

import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.digest.DigestUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import top.aole.vend.common.config.LlmProperties;
import top.aole.vend.modules.ai.domain.AiScenes;
import top.aole.vend.modules.ai.domain.ILlmService;
import top.aole.vend.modules.ai.domain.LlmReply;
import top.aole.vend.modules.ai.domain.entity.LlmCallLog;
import top.aole.vend.modules.ai.infrastructure.OpenAiCompatLlmService;
import top.aole.vend.modules.ai.mapper.LlmCallLogMapper;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 统一本地 8200 AI 中台网关(全局 §4.19 & §4.28):
 * 1. 24h idempotent:幂等键 = 接入点 + 业务key + 当日日期;
 * 2. 多模型路由:由 AiModelRouteService 按接入点解析;
 * 3. 出站脱敏:自动过 AiPiiSanitizer;
 * 4. 统一支持文本 invoke() 与视觉 invokeVision(),四件套全量落 yc_vend_llm_call_log;
 * 5. 双轨优雅降级:中台未配/不可达/超时均自动回落 fallbackText 并记「降级」,主业务 0 阻塞。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LlmGateway {

    private final ILlmService llmService;
    private final OpenAiCompatLlmService openAiCompatLlmService;
    private final LlmProperties llmProperties;
    private final AiModelRouteService routeService;
    private final LlmCallLogMapper llmCallLogMapper;

    @Data
    @Builder
    public static class LlmTask {
        private AiScenes scene;
        private String sceneLabel;
        private String bizKey;
        private String prompt;
        private String reasoning;
        private String inputDigest;
        private BigDecimal confidence;
        private String confidenceSource;
        private String promptFingerprint;
        private String fallbackText;
    }

    @Value
    public static class GatewayResult {
        LlmCallLog call;
        boolean cacheHit;

        /** 是否处于降级态(8200不可达/调用异常回退规则草稿) */
        public boolean isDegraded() {
            if (call == null) return false;
            return "降级".equals(call.getCallStatus()) || StrUtil.startWith(call.getModel(), "degraded");
        }
    }

    public GatewayResult invoke(LlmTask task, boolean force) {
        String idemKey = idempotentKey(task.getScene(), task.getBizKey());
        if (!force) {
            LlmCallLog cached = findCached(idemKey);
            if (cached != null) {
                log.debug("[LlmGateway] 幂等命中 {} → 复用 call#{}", idemKey, cached.getId());
                return new GatewayResult(cached, true);
            }
        }

        boolean configured = llmProperties.isConfigured();
        String routedModel = routeService.resolve(task.getScene());
        long start = System.currentTimeMillis();

        String outputText;
        String callStatus = "成功";
        Integer tokensIn = null;
        Integer tokensOut = null;
        try {
            LlmReply reply = llmService.chat(routedModel, AiPiiSanitizer.sanitize(task.getPrompt()));
            outputText = reply.getText();
            tokensIn = reply.getTokensIn();
            tokensOut = reply.getTokensOut();
        } catch (Exception ex) {
            if (task.getFallbackText() == null) {
                throw ex;
            }
            log.warn("[LlmGateway] {} 调用失败,降级用规则草稿:{}", task.getScene().getKey(), ex.getMessage());
            outputText = task.getFallbackText();
            callStatus = "降级";
        }

        LlmCallLog call = persistLog(task, idemKey,
                configured ? ("降级".equals(callStatus) ? "degraded(" + routedModel + ")" : routedModel) : "mock(" + routedModel + ")",
                outputText, callStatus, tokensIn, tokensOut, (int) (System.currentTimeMillis() - start));
        return new GatewayResult(call, false);
    }

    public GatewayResult invokeVision(LlmTask task, byte[] imageBytes, String mime, boolean force) {
        String idemKey = idempotentKey(task.getScene(), task.getBizKey());
        if (!force) {
            LlmCallLog cached = findCached(idemKey);
            if (cached != null) {
                return new GatewayResult(cached, true);
            }
        }
        boolean configured = llmProperties.isConfigured();
        String routedModel = routeService.resolve(task.getScene());
        long start = System.currentTimeMillis();

        String outputText;
        String callStatus;
        Integer tokensIn = 0;
        Integer tokensOut = 0;
        String modelLabel;
        if (!configured) {
            outputText = task.getFallbackText() == null ? "" : task.getFallbackText();
            callStatus = "降级";
            modelLabel = "mock(" + routedModel + ")";
        } else {
            try {
                LlmReply reply = openAiCompatLlmService.chatVision(routedModel,
                        AiPiiSanitizer.sanitize(task.getPrompt()), imageBytes, mime);
                outputText = reply.getText();
                tokensIn = reply.getTokensIn();
                tokensOut = reply.getTokensOut();
                callStatus = "成功";
                modelLabel = routedModel;
            } catch (Exception ex) {
                if (task.getFallbackText() == null) {
                    throw ex;
                }
                log.warn("[LlmGateway] vision {} 调用失败,降级兜底:{}", task.getScene().getKey(), ex.getMessage());
                outputText = task.getFallbackText();
                callStatus = "降级";
                modelLabel = "degraded(" + routedModel + ")";
            }
        }
        LlmCallLog call = persistLog(task, idemKey, modelLabel, outputText, callStatus,
                tokensIn, tokensOut, (int) (System.currentTimeMillis() - start));
        return new GatewayResult(call, false);
    }

    public GatewayResult record(LlmTask task, LlmReply reply, boolean force) {
        String idemKey = idempotentKey(task.getScene(), task.getBizKey());
        if (!force) {
            LlmCallLog cached = findCached(idemKey);
            if (cached != null) {
                return new GatewayResult(cached, true);
            }
        }
        boolean configured = llmProperties.isConfigured();
        String routedModel = routeService.resolve(task.getScene());
        String modelLabel;
        String callStatus = "成功";
        if ("rule-0ms".equals(reply.getExecutor())) {
            modelLabel = "rule-0ms";
        } else if ("degraded".equals(reply.getExecutor())) {
            modelLabel = "degraded(" + routedModel + ")";
            callStatus = "降级";
        } else {
            modelLabel = configured ? routedModel : "mock(" + routedModel + ")";
        }
        LlmCallLog call = persistLog(task, idemKey, modelLabel, reply.getText(), callStatus,
                reply.getTokensIn(), reply.getTokensOut(), 0);
        return new GatewayResult(call, false);
    }

    private LlmCallLog persistLog(LlmTask task, String idemKey, String modelLabel, String outputText,
                                  String callStatus, Integer tokensIn, Integer tokensOut, int durationMs) {
        LlmCallLog call = new LlmCallLog();
        String rawScene = StrUtil.blankToDefault(task.getSceneLabel(), task.getScene().getLabel());
        call.setScene(rawScene.length() > 32 ? rawScene.substring(0, 32) : rawScene);
        String safeModel = StrUtil.nullToEmpty(modelLabel);
        call.setModel(safeModel.length() > 64 ? safeModel.substring(0, 64) : safeModel);
        call.setPromptFingerprint(task.getPromptFingerprint());
        call.setIdempotentKey(idemKey);
        call.setCacheHit(0);
        call.setInputDigest(AiPiiSanitizer.sanitize(task.getInputDigest()));
        call.setReasoning(AiPiiSanitizer.sanitize(task.getReasoning()));
        call.setOutputText(outputText);
        call.setConfidence(task.getConfidence());
        call.setConfidenceSource(StrUtil.blankToDefault(task.getConfidenceSource(), "fixed"));
        call.setTokensIn(tokensIn);
        call.setTokensOut(tokensOut);
        call.setDurationMs(durationMs);
        call.setCallStatus(callStatus);
        llmCallLogMapper.insert(call);
        return call;
    }

    public String idempotentKey(AiScenes scene, String bizKey) {
        String raw = scene.getKey() + ":" + StrUtil.nullToEmpty(bizKey) + ":" + LocalDate.now();
        if (raw.length() <= 128) {
            return raw;
        }
        return scene.getKey() + ":h:" + DigestUtil.sha256Hex(raw).substring(0, 32) + ":" + LocalDate.now();
    }

    private LlmCallLog findCached(String idemKey) {
        return llmCallLogMapper.selectOne(new LambdaQueryWrapper<LlmCallLog>()
                .eq(LlmCallLog::getIdempotentKey, idemKey)
                .ne(LlmCallLog::getCallStatus, "失败")
                .ne(LlmCallLog::getCallStatus, "降级")
                .orderByDesc(LlmCallLog::getId)
                .last("LIMIT 1"));
    }
}
