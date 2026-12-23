package top.aole.vend.modules.ai.service;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import top.aole.vend.common.exception.BizException;
import top.aole.vend.modules.ai.domain.entity.AiFeedback;
import top.aole.vend.modules.ai.domain.entity.AiPolicy;
import top.aole.vend.modules.ai.mapper.AiFeedbackMapper;
import top.aole.vend.modules.ai.mapper.AiPolicyMapper;
import top.aole.vend.modules.basedata.application.OpLogService;
import top.aole.vend.modules.period.service.PeriodLockService;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * AI 分级放权、人工推翻反哺与 30 天自动熔断治理服务(ai-first-design 铁律4 & 6):
 * - 任何 T0 自动能力默认 OFF,必经 OFF -> SHADOW(试运行) -> ENABLED(老板批准);
 * - 记录每次人工采纳/修改/推翻/撤销,30 天内样本 >= minSamples(默认5) 且
 *   (OVERRIDE + REVOKE)/total > circuitBreakerRate(默认15%) → 自动熔断降回 SHADOW 并记 op_log。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiGovernanceService {

    private static final Set<String> VALID_ACTIONS = new HashSet<>(Arrays.asList(
            AiFeedback.ACT_ACCEPT, AiFeedback.ACT_EDIT, AiFeedback.ACT_OVERRIDE, AiFeedback.ACT_REVOKE));
    private static final Set<String> VALID_MODES = new HashSet<>(Arrays.asList(
            AiPolicy.MODE_OFF, AiPolicy.MODE_SHADOW, AiPolicy.MODE_ENABLED));

    private final AiFeedbackMapper feedbackMapper;
    private final AiPolicyMapper policyMapper;
    private final PeriodLockService periodLockService;
    private final OpLogService opLogService;

    @Data
    public static class FeedbackReq {
        private String scene;
        private Long llmCallId;
        private String refType;
        private String refId;
        private String actionType;
        private String reasonCode;
        private String reasonNote;
        private String beforeValue;
        private String afterValue;
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> recordFeedback(FeedbackReq req, String operator) {
        if (req == null || StrUtil.isBlank(req.getScene())) {
            throw new BizException("缺少反馈场景 scene");
        }
        String action = StrUtil.isBlank(req.getActionType()) ? AiFeedback.ACT_ACCEPT : req.getActionType().trim().toUpperCase();
        if (!VALID_ACTIONS.contains(action)) {
            throw new BizException("不支持的反馈动作:" + action);
        }
        AiFeedback fb = new AiFeedback();
        fb.setTenantId("000000");
        fb.setScene(req.getScene().trim());
        fb.setLlmCallId(req.getLlmCallId());
        fb.setRefType(StrUtil.trimToNull(req.getRefType()));
        fb.setRefId(StrUtil.trimToNull(req.getRefId()));
        fb.setActionType(action);
        fb.setReasonCode(StrUtil.trimToNull(req.getReasonCode()));
        fb.setReasonNote(AiPiiSanitizer.sanitize(StrUtil.trimToNull(req.getReasonNote())));
        fb.setBeforeValue(AiPiiSanitizer.sanitize(StrUtil.trimToNull(req.getBeforeValue())));
        fb.setAfterValue(AiPiiSanitizer.sanitize(StrUtil.trimToNull(req.getAfterValue())));
        fb.setOperator(operator);
        feedbackMapper.insert(fb);

        boolean tripped = evaluateCircuitBreaker(fb.getScene(), operator);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", fb.getId());
        resp.put("scene", fb.getScene());
        resp.put("actionType", action);
        resp.put("circuitBreakerTripped", tripped);
        resp.put("stats30d", stats30d(fb.getScene()));
        return resp;
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean evaluateCircuitBreaker(String scene, String operator) {
        AiPolicy policy = findPolicy(scene);
        if (policy == null || !AiPolicy.MODE_ENABLED.equals(policy.getRolloutMode())) {
            return false;
        }
        Map<String, Object> stats = stats30d(scene);
        long total = ((Number) stats.get("total")).longValue();
        BigDecimal rate = (BigDecimal) stats.get("overrideOrRevokeRate");
        int minSamples = policy.getMinSamples() == null ? 5 : policy.getMinSamples();
        BigDecimal limit = policy.getCircuitBreakerRate() == null ? new BigDecimal("0.1500") : policy.getCircuitBreakerRate();
        if (total >= minSamples && rate.compareTo(limit) > 0) {
            String reason = String.format("近30天样本%d条中推翻/撤销率%.1f%%超过熔断阈值%.1f%%,已自动降回SHADOW试运行",
                    total, rate.multiply(new BigDecimal("100")).doubleValue(), limit.multiply(new BigDecimal("100")).doubleValue());
            policy.setRolloutMode(AiPolicy.MODE_SHADOW);
            policy.setTrippedAt(LocalDateTime.now());
            policy.setTripReason(reason);
            policy.setUpdatedBy("circuit-breaker");
            policyMapper.updateById(policy);
            opLogService.record(StrUtil.blankToDefault(operator, "system"), "AI策略自动熔断",
                    "ai_policy", policy.getId(), AiPolicy.MODE_ENABLED, AiPolicy.MODE_SHADOW + ":" + reason);
            log.warn("[AiGovernance] 场景 {} 触发自动熔断:{}", scene, reason);
            return true;
        }
        return false;
    }

    public Map<String, Object> stats30d(String scene) {
        LocalDateTime since = LocalDateTime.now().minusDays(30);
        AiPolicy policy = findPolicy(scene);
        if (policy != null && AiPolicy.MODE_ENABLED.equals(policy.getRolloutMode())
                && policy.getTrippedAt() != null && policy.getUpdateTime() != null
                && policy.getUpdateTime().isAfter(policy.getTrippedAt())
                && policy.getUpdateTime().isAfter(since)) {
            since = policy.getUpdateTime();
        }
        List<AiFeedback> rows = feedbackMapper.selectList(new LambdaQueryWrapper<AiFeedback>()
                .eq(AiFeedback::getScene, scene)
                .ge(AiFeedback::getCreateTime, since));
        long accept = 0, edit = 0, overrideCnt = 0, revoke = 0;
        for (AiFeedback r : rows) {
            if (AiFeedback.ACT_ACCEPT.equals(r.getActionType())) accept++;
            else if (AiFeedback.ACT_EDIT.equals(r.getActionType())) edit++;
            else if (AiFeedback.ACT_OVERRIDE.equals(r.getActionType())) overrideCnt++;
            else if (AiFeedback.ACT_REVOKE.equals(r.getActionType())) revoke++;
        }
        long total = rows.size();
        BigDecimal badRate = total == 0 ? BigDecimal.ZERO
                : BigDecimal.valueOf(overrideCnt + revoke).divide(BigDecimal.valueOf(total), 4, RoundingMode.HALF_UP);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", total);
        m.put("accept", accept);
        m.put("edit", edit);
        m.put("override", overrideCnt);
        m.put("revoke", revoke);
        m.put("overrideOrRevokeRate", badRate);
        return m;
    }

    public String effectiveMode(String scene) {
        AiPolicy p = findPolicy(scene);
        return p == null ? AiPolicy.MODE_OFF : p.getRolloutMode();
    }

    public List<Map<String, Object>> listPolicies() {
        List<AiPolicy> policies = policyMapper.selectList(new LambdaQueryWrapper<AiPolicy>().orderByAsc(AiPolicy::getId));
        List<Map<String, Object>> out = new ArrayList<>();
        for (AiPolicy p : policies) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("scene", p.getScene());
            row.put("rolloutMode", p.getRolloutMode());
            row.put("revokeWindowHours", p.getRevokeWindowHours());
            row.put("circuitBreakerRate", p.getCircuitBreakerRate());
            row.put("minSamples", p.getMinSamples());
            row.put("trippedAt", p.getTrippedAt());
            row.put("tripReason", p.getTripReason());
            row.put("updatedBy", p.getUpdatedBy());
            row.put("stats30d", stats30d(p.getScene()));
            out.add(row);
        }
        return out;
    }

    @Transactional(rollbackFor = Exception.class)
    public AiPolicy updatePolicy(String scene, String rolloutMode, String operator, String role) {
        periodLockService.assertBossRole(role, "调整 AI 放权策略");
        String mode = StrUtil.trimToEmpty(rolloutMode).toUpperCase();
        if (!VALID_MODES.contains(mode)) {
            throw new BizException("放权档位仅支持 OFF / SHADOW / ENABLED");
        }
        AiPolicy p = findPolicy(scene);
        String before = p == null ? null : p.getRolloutMode();
        if (p == null) {
            p = new AiPolicy();
            p.setTenantId("000000");
            p.setScene(scene);
            p.setRolloutMode(mode);
            p.setRevokeWindowHours(24);
            p.setCircuitBreakerRate(new BigDecimal("0.1500"));
            p.setMinSamples(5);
            p.setUpdatedBy(operator);
            policyMapper.insert(p);
        } else {
            LocalDateTime now = LocalDateTime.now();
            p.setRolloutMode(mode);
            if (!AiPolicy.MODE_SHADOW.equals(mode)) {
                p.setTripReason(null);
            }
            p.setUpdatedBy(operator);
            p.setUpdateTime(now);
            LambdaUpdateWrapper<AiPolicy> uw = new LambdaUpdateWrapper<AiPolicy>()
                    .eq(AiPolicy::getId, p.getId())
                    .set(AiPolicy::getRolloutMode, mode)
                    .set(AiPolicy::getUpdatedBy, operator)
                    .set(AiPolicy::getUpdateTime, now);
            if (!AiPolicy.MODE_SHADOW.equals(mode)) {
                uw.set(AiPolicy::getTripReason, null);
            }
            policyMapper.update(null, uw);
        }
        opLogService.record(operator, "修改AI放权策略", "ai_policy", p.getId(),
                scene + "=" + before, scene + "=" + mode);
        return p;
    }

    public AiPolicy findPolicy(String scene) {
        return policyMapper.selectOne(new LambdaQueryWrapper<AiPolicy>()
                .eq(AiPolicy::getScene, scene).last("LIMIT 1"));
    }
}
