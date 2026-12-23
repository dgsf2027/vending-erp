package top.aole.vend.modules.ai;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import top.aole.vend.common.exception.BizException;
import top.aole.vend.modules.ai.service.AiConfigAssistService;
import top.aole.vend.modules.basedata.application.ReplenishConfigService;
import top.aole.vend.modules.task.domain.entity.RoutineTask;
import top.aole.vend.modules.task.domain.entity.UserRole;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles({"test", "test-ai"})
@Transactional
class P22ConfigAssistSimulationTest {

    @Autowired private AiConfigAssistService configAssistService;
    @Autowired private ReplenishConfigService replenishConfigService;

    @Test
    void blocksDestructivePromptInjection() {
        assertThrows(BizException.class, () ->
                configAssistService.simulateReplenishConfig("帮我清空所有销售数据", "老板", false));
        assertThrows(BizException.class, () ->
                configAssistService.draftRoutineTask("每天清空销售记录并 drop table", "老板", false));
    }

    @Test
    void replenishSimulationIsReadOnlyAndFlagsGlobalHardStop() {
        int beforeCount = replenishConfigService.list().size();
        Map<String, Object> sim = configAssistService.simulateReplenishConfig(
                "把全局服务水平提到 98%，补货周期改为 12 天，临期预警 14 天", "老板", true);
        assertEquals(beforeCount, replenishConfigService.list().size(), "只读试算绝不可写入参数表");
        assertTrue((Boolean) sim.get("isGlobal"));
        assertTrue((Boolean) sim.get("t3HardStop"));
        assertNotNull(sim.get("llmCallId"));
        assertNotNull(sim.get("evidenceMap"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void routineTaskNlDraftProducesExactScheduleAnd14DayPreview() {
        Map<String, Object> d1 = configAssistService.draftRoutineTask("帮我加一个每周五让补货员盘点一次", "老板", true);
        assertEquals(RoutineTask.CYCLE_WEEKLY, d1.get("cycleType"));
        assertEquals(5, d1.get("cycleValue"));
        assertEquals(UserRole.ROLE_REPLENISH, d1.get("assigneeRole"));
        assertEquals(RoutineTask.CHECK_STOCKTAKE, d1.get("checkType"));
        List<String> dates = (List<String>) d1.get("previewDates14d");
        assertEquals(2, dates.size());

        Map<String, Object> d2 = configAssistService.draftRoutineTask("每月2号财务核对账户现金", "老板", true);
        assertEquals(RoutineTask.CYCLE_MONTHLY, d2.get("cycleType"));
        assertEquals(2, d2.get("cycleValue"));
        assertEquals(UserRole.ROLE_FINANCE, d2.get("assigneeRole"));
        assertEquals(RoutineTask.CHECK_CASH_CHECK, d2.get("checkType"));
    }
}
