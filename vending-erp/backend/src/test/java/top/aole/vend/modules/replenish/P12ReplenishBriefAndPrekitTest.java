package top.aole.vend.modules.replenish;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import top.aole.vend.modules.replenish.service.ReplenishBriefService;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles({"test", "test-replenish"})
@Transactional
class P12ReplenishBriefAndPrekitTest {

    @Autowired private ReplenishBriefService briefService;

    @Test
    @SuppressWarnings("unchecked")
    void pageBriefAggregatesDeterministicFactsAndWarehouseCheckWith24hIdempotency() {
        Map<String, Object> b1 = briefService.brief(null, false);
        assertNotNull(b1.get("summary"));
        assertNotNull(b1.get("llmCallId"));
        List<?> conclusions = (List<?>) b1.get("conclusions");
        assertEquals(3, conclusions.size());
        Map<String, Object> ev = (Map<String, Object>) b1.get("evidenceMap");
        assertTrue(ev.containsKey("urgentMachines"));
        assertTrue(ev.containsKey("warehouseShortfalls"));
        assertTrue(ev.containsKey("clearanceStagnant"));
        assertNotNull(b1.get("warehouseShortfalls"));

        Map<String, Object> b2 = briefService.brief(null, false);
        assertEquals(b1.get("llmCallId"), b2.get("llmCallId"));
    }
}
