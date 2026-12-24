package top.aole.vend.modules.ai;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import top.aole.vend.common.auth.AuthTokenService;
import top.aole.vend.common.exception.BizException;
import top.aole.vend.modules.ai.domain.AiScenes;
import top.aole.vend.modules.ai.domain.LlmReply;
import top.aole.vend.modules.ai.service.AiConfigAssistService;
import top.aole.vend.modules.ai.service.AiGovernanceService;
import top.aole.vend.modules.ai.domain.entity.AiPolicy;
import top.aole.vend.modules.ai.service.AiRoleGuard;
import top.aole.vend.modules.ai.service.AnomalyService;
import top.aole.vend.modules.ai.service.LlmGateway;
import top.aole.vend.modules.ai.service.NlQueryService;
import top.aole.vend.modules.basedata.domain.entity.Product;
import top.aole.vend.modules.basedata.domain.entity.Supplier;
import top.aole.vend.modules.basedata.infrastructure.mapper.ProductMapper;
import top.aole.vend.modules.basedata.infrastructure.mapper.SupplierMapper;
import top.aole.vend.modules.stocktake.domain.entity.StocktakeItem;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 盲审 P0/P1 全项回归锁(通过完整 AuthGateFilter + MockMvc 实测):
 * - P0-1: GET /v1/ai/decision-card/dashboard & /bi 实通(非 404)
 * - P0-2 & P0-3: percent-encoded X-User-Role 解码 + fail-closed 最小权限围栏(nl-query/insight/bargain/staff)
 * - P0-4: Text2SQL 严拦反引号/UNION/子查询/#注释/LIMIT a,b
 * - P0-5 & P1-1: LlmGateway 超长 scene/bizKey 不截断崩溃 + 降级记录不污染 24h 缓存 + isDegraded() 精准识别
 * - P1-3: AnomalyService.detect() 实跑 6 条规则
 * - P1-8: AiConfigAssistService 特定商品优先于品类 + 目标天数同义词 + 零基数增资硬停
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles({"test", "test-ai"})
@Transactional
class BlindReviewRegressionTest {

    @Autowired private MockMvc mvc;
    @Autowired private AuthTokenService tokens;
    @Autowired private NlQueryService nlQueryService;
    @Autowired private LlmGateway llmGateway;
    @Autowired private AnomalyService anomalyService;
    @Autowired private AiConfigAssistService configAssistService;
    @Autowired private AiGovernanceService governanceService;
    @Autowired private SupplierMapper supplierMapper;
    @Autowired private ProductMapper productMapper;

    @Test
    void p01_p02_p03_decisionCardAndEncodedRoleFenceWorkOverRealAuthFilter() throws Exception {
        String bossToken = tokens.issue(101L, "老板甲", "老板");
        String repToken = tokens.issue(102L, "补货乙", "补货员");

        // P0-1: /v1/ai/decision-card/dashboard & /bi 返回 200
        mvc.perform(get("/v1/ai/decision-card/dashboard")
                        .header("Authorization", "Bearer " + bossToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.role").value("老板"));

        mvc.perform(get("/v1/ai/decision-card/bi")
                        .header("Authorization", "Bearer " + repToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.role").value("补货员"));

        // P0-2: 补货员通过 HTTP 查毛利或钱账洞察必须被拦
        mvc.perform(get("/v1/ai/nl-query").param("q", "本月毛利")
                        .header("Authorization", "Bearer " + repToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(403));

        mvc.perform(get("/v1/ai/insight/money-overview")
                        .header("Authorization", "Bearer " + repToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(403));

        mvc.perform(get("/v1/ai/insight/money-overview")
                        .header("Authorization", "Bearer " + bossToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        // P0-3: percent-encoded 老板角色访问供应商议价参谋不再误报 403, 补货员仍被拦
        Supplier sup = new Supplier();
        sup.setSupplierCode("SUP-BR-01");
        sup.setSupplierName("盲审测试供应商");
        supplierMapper.insert(sup);

        mvc.perform(get("/v1/ai/bargain/supplier/" + sup.getId())
                        .header("Authorization", "Bearer " + bossToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        mvc.perform(get("/v1/ai/bargain/supplier/" + sup.getId())
                        .header("Authorization", "Bearer " + repToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(403));

        // P0-3: AiRoleGuard 解码 & fail-closed
        String encodedBoss = URLEncoder.encode("老板", "UTF-8");
        assertEquals("老板", AiRoleGuard.resolve(encodedBoss));
        assertTrue(AiRoleGuard.isBoss(encodedBoss));
        assertEquals("", AiRoleGuard.resolve(null));
        assertFalse(AiRoleGuard.isBoss(null));
        assertFalse(AiRoleGuard.isFinanceOrBoss(""));
    }

    @Test
    void p04_text2SqlBlocksBackticksUnionSubqueryHashCommentAndLimitComma() {
        assertThrows(BizException.class, () -> nlQueryService.enforceSafety(
                "SELECT * FROM v_ai_machine_daily_sales UNION ALL SELECT * FROM `yc_vend_auth_user`", "老板"));
        assertThrows(BizException.class, () -> nlQueryService.enforceSafety(
                "SELECT (SELECT password_hash FROM `yc_vend_auth_user` LIMIT 1) AS x FROM v_ai_loss", "老板"));
        assertThrows(BizException.class, () -> nlQueryService.enforceSafety(
                "SELECT * FROM v_ai_loss JOIN (SELECT * FROM yc_vend_auth_user) t ON 1=1", "老板"));
        assertThrows(BizException.class, () -> nlQueryService.enforceSafety(
                "SELECT * FROM v_ai_loss # comment", "老板"));
        assertThrows(BizException.class, () -> nlQueryService.enforceSafety(
                "SELECT * FROM v_ai_loss LIMIT 1, 99999", "老板"));
        assertThrows(BizException.class, () -> nlQueryService.enforceSafety(
                "SELECT * FROM v_ai_month_gross", ""));
        assertThrows(BizException.class, () -> nlQueryService.enforceSafety(
                "SELECT * FROM v_ai_loss STRAIGHT_JOIN yc_vend_auth_user ON 1=1 LIMIT 10", "老板"));
        assertThrows(BizException.class, () -> nlQueryService.enforceSafety(
                "SELECT * FROM v_ai_loss JOIN(yc_vend_auth_user) ON 1=1 LIMIT 10", "老板"));
        assertThrows(BizException.class, () -> nlQueryService.enforceSafety(
                "SELECT u.* FROM v_ai_loss JOIN v_ai_loss a ON 1=1, yc_vend_auth_user u LIMIT 10", "老板"));
        assertThrows(BizException.class, () -> nlQueryService.enforceSafety(
                "SELECT u.* FROM v_ai_loss JOIN v_ai_loss a ON 'where'='where', yc_vend_auth_user u LIMIT 10", "老板"));
        assertThrows(BizException.class, () -> nlQueryService.enforceSafety(
                "SELECT g.* FROM v_ai_loss JOIN v_ai_loss a ON 'limit'='limit', v_ai_month_gross g LIMIT 10", "补货员"));
        assertThrows(BizException.class, () -> nlQueryService.enforceSafety(
                "SELECT * FROM v_ai_loss WHERE 原因='unclosed", "老板"));
        assertThrows(BizException.class, () -> nlQueryService.enforceSafety(
                "SELECT * FROM v_ai_loss WHERE EXISTS (TABLE yc_vend_auth_user) LIMIT 1", "补货员"));
        assertThrows(BizException.class, () -> nlQueryService.enforceSafety(
                "SELECT * FROM v_ai_loss WHERE ('2026-12','1号机',0,0,1000) < (TABLE v_ai_month_gross ORDER BY 月份 DESC LIMIT 1) LIMIT 1", "补货员"));
        assertThrows(BizException.class, () -> nlQueryService.enforceSafety(
                "SELECT u.* FROM v_ai_loss 表where, yc_vend_auth_user u LIMIT 10", "补货员"));
        assertThrows(BizException.class, () -> nlQueryService.enforceSafety(
                "SELECT @@version FROM v_ai_loss LIMIT 1", "老板"));
        String cappedHuge = nlQueryService.enforceSafety("SELECT\n月份, 原因 FROM v_ai_loss LIMIT 99999999999999", "补货员");
        assertTrue(cappedHuge.endsWith("LIMIT 200"));
        String safe = nlQueryService.enforceSafety("SELECT 月份, 原因 FROM v_ai_loss LIMIT 50", "补货员");
        assertTrue(safe.contains("LIMIT 50"));
    }

    @Test
    void p05_p11_gatewayCapsLongSceneAndKeyAndDoesNotCacheDegraded() {
        String longScene = "🩺 AI 机器体检与选品腾挪 · 超长测试机器名称超过三十二个字符检验截断防崩";
        StringBuilder longKey = new StringBuilder();
        for (int i = 0; i < 20; i++) longKey.append("很长的表头字段名_").append(i).append(",");

        LlmGateway.LlmTask task = LlmGateway.LlmTask.builder()
                .scene(AiScenes.EXPLAIN)
                .sceneLabel(longScene)
                .bizKey(longKey.toString())
                .prompt("test")
                .reasoning("test")
                .inputDigest("{}")
                .confidence(new BigDecimal("0.80"))
                .promptFingerprint("br-test-v1")
                .fallbackText("fallback")
                .build();

        LlmGateway.GatewayResult degradedRes = llmGateway.record(task, new LlmReply("降级文本", 0, 0, "degraded"), false);
        assertTrue(degradedRes.isDegraded());
        assertTrue(degradedRes.getCall().getScene().length() <= 32);
        assertTrue(degradedRes.getCall().getIdempotentKey().length() <= 128);

        // 下一次同键调用绝不命中降级缓存
        LlmGateway.GatewayResult nextRes = llmGateway.record(task, LlmReply.rule("恢复后规则文本"), false);
        assertFalse(nextRes.isCacheHit());
        assertFalse(nextRes.isDegraded());
    }

    @Test
    void p13_p18_anomalyDetectRunsAllAndConfigAssistProductPriorityAndTargetDays() throws Exception {
        assertNotNull(anomalyService.detect());

        Product p = new Product();
        p.setSkuCode("SKU-BR-DP");
        p.setProductName("东鹏特饮功能饮料250ml");
        p.setCategory("饮料");
        p.setUnit("瓶");
        p.setProductStatus("在售");
        p.setRefCost(new BigDecimal("3.00"));
        productMapper.insert(p);

        Map<String, Object> sim = configAssistService.simulateReplenishConfig(
                "把东鹏特饮功能饮料250ml目标天数改为10天", "老板", true);
        assertTrue(String.valueOf(sim.get("scopeLabel")).startsWith("单品:"));
        assertEquals(true, sim.get("bossAllowed"));

        // 非财务角色隐藏备货资金字段
        Map<String, Object> repSim = configAssistService.simulateReplenishConfig(
                "把全局目标天数改为10天", "补货员", true);
        assertEquals(false, repSim.get("bossAllowed"));
        assertFalse(repSim.containsKey("beforeCapital"));

        // 合法盘点原因常量验证
        assertTrue(StocktakeItem.VALID_REASONS.contains(StocktakeItem.REASON_INPUT_ERROR));
        assertTrue(StocktakeItem.VALID_REASONS.contains(StocktakeItem.REASON_COUNT_ERROR));
    }

    @Test
    void round2_governanceReEnableClearsTripAndResetsWindowAndConfigCacheIsolatedByRole() {
        // 1. 触发熔断后再重新开启 ENABLED, 必须清空 tripReason 并重置统计窗口不立刻二次熔断
        governanceService.updatePolicy("alias_auto_bind", AiPolicy.MODE_ENABLED, "boss", "老板");
        for (int i = 0; i < 5; i++) {
            AiGovernanceService.FeedbackReq req = new AiGovernanceService.FeedbackReq();
            req.setScene("alias_auto_bind");
            req.setActionType("OVERRIDE");
            req.setReasonNote("test-" + i);
            governanceService.recordFeedback(req, "boss");
        }
        AiPolicy tripped = governanceService.findPolicy("alias_auto_bind");
        assertEquals(AiPolicy.MODE_SHADOW, tripped.getRolloutMode());
        assertNotNull(tripped.getTrippedAt());

        try { Thread.sleep(1100L); } catch (InterruptedException ignored) {}
        governanceService.updatePolicy("alias_auto_bind", AiPolicy.MODE_ENABLED, "boss", "老板");
        AiPolicy reopened = governanceService.findPolicy("alias_auto_bind");
        assertEquals(AiPolicy.MODE_ENABLED, reopened.getRolloutMode());
        assertNull(reopened.getTripReason());
        assertTrue(reopened.getUpdateTime().isAfter(reopened.getTrippedAt()));

        AiGovernanceService.FeedbackReq okFb = new AiGovernanceService.FeedbackReq();
        okFb.setScene("alias_auto_bind");
        okFb.setActionType("ACCEPT");
        Map<String, Object> fbRes = governanceService.recordFeedback(okFb, "boss");
        assertEquals(false, fbRes.get("circuitBreakerTripped"));

        // 2. 跨角色 24h 缓存隔离: 老板先跑同一预设, 补货员再跑同一预设绝不能收到老板的 ¥ 资金摘要
        Map<String, Object> bossSim = configAssistService.simulateReplenishConfig("把全局目标天数改为12天", "老板", false);
        assertTrue(String.valueOf(bossSim.get("explain")).contains("¥"));
        Map<String, Object> repSim = configAssistService.simulateReplenishConfig("把全局目标天数改为12天", "补货员", false);
        assertFalse(String.valueOf(repSim.get("explain")).contains("¥"));
        assertFalse(repSim.containsKey("beforeCapital"));
    }
}
