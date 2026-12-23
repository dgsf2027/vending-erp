package top.aole.vend.modules.ai;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import top.aole.vend.common.exception.BizException;
import top.aole.vend.modules.ai.service.DashboardDecisionService;
import top.aole.vend.modules.ai.service.NlQueryService;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles({"test", "test-ai"})
@Transactional
class P11DecisionCardAndText2SqlTest {

    @Autowired private NlQueryService nlQueryService;
    @Autowired private DashboardDecisionService decisionService;

    @Test
    void nlQueryRoleFenceBlocksFinanceViewsForReplenisher() {
        // 补货员查询财务敏感视图应被硬拦
        assertThrows(BizException.class, () ->
                nlQueryService.enforceSafety("SELECT * FROM v_ai_month_gross", "补货员"));
        assertThrows(BizException.class, () ->
                nlQueryService.enforceSafety("SELECT * FROM v_ai_cash_summary", "补货员"));
        assertThrows(BizException.class, () ->
                nlQueryService.ask("各机器本月毛利多少?", false, "补货员"));

        // 补货员查询运营视图放行
        String opsSql = nlQueryService.enforceSafety("SELECT * FROM v_ai_stock_current", "补货员");
        assertTrue(opsSql.toUpperCase().contains("LIMIT 200"));
        List<String> opsSugg = nlQueryService.suggestions("补货员");
        assertEquals(3, opsSugg.size());

        // 老板可查全部 5 张视图
        assertEquals(5, nlQueryService.suggestions("老板").size());
        assertNotNull(nlQueryService.enforceSafety("SELECT * FROM v_ai_month_gross", "老板"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void dashboardAndBiDecisionCardsEnforceRoleFenceAndFactRefs() {
        Map<String, Object> bossCard = decisionService.dashboardCard(null, "老板", true);
        Map<String, Object> bossEv = (Map<String, Object>) bossCard.get("evidenceMap");
        assertTrue(bossEv.containsKey("monthSales"));
        assertTrue(bossEv.containsKey("monthGross"));
        assertNotNull(bossCard.get("llmCallId"));

        // 补货员角色不暴露毛利/销售额/钱账红灯证据
        Map<String, Object> staffCard = decisionService.dashboardCard(null, "补货员", true);
        Map<String, Object> staffEv = (Map<String, Object>) staffCard.get("evidenceMap");
        assertFalse(staffEv.containsKey("monthSales"));
        assertFalse(staffEv.containsKey("monthGross"));
        assertFalse(staffEv.containsKey("moneyLights"));
        assertTrue(staffEv.containsKey("orderVolume"));

        Map<String, Object> biCard = decisionService.biCard(null, "老板", true);
        Map<String, Object> biEv = (Map<String, Object>) biCard.get("evidenceMap");
        assertTrue(biEv.containsKey("quadrantSummary"));
        assertTrue(biEv.containsKey("stockoutLoss"));
    }
}
