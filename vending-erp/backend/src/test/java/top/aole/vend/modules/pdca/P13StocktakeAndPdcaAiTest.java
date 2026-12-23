package top.aole.vend.modules.pdca;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import top.aole.vend.modules.ai.domain.IPdcaDraftService;
import top.aole.vend.modules.pdca.dto.PdcaDtos;
import top.aole.vend.modules.pdca.service.ActionItemService;
import top.aole.vend.modules.stocktake.service.StocktakeAiAssistService;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles({"test", "test-pdca"})
@Transactional
class P13StocktakeAndPdcaAiTest {

    @Autowired private IPdcaDraftService pdcaDraftService;
    @Autowired private ActionItemService actionItemService;
    @Autowired private StocktakeAiAssistService stocktakeAiAssistService;

    @Test
    void pdcaDraftSuggestsMetricKeyAndItemRowExposesLlmCallId() {
        IPdcaDraftService.PdcaDraftReq draftReq = IPdcaDraftService.PdcaDraftReq.builder()
                .bizKey("p13-test-1")
                .metricName("当月损耗额")
                .actualValue(new BigDecimal("120"))
                .targetValue(new BigDecimal("30"))
                .scope("盘点")
                .context("2号机最近老吞货，两周内把损耗压到30元以下")
                .build();
        IPdcaDraftService.PdcaDraftResult draft = pdcaDraftService.draft(draftReq);
        assertNotNull(draft.getLlmCallId());
        assertEquals("stocktake.loss_amount", draft.getSuggestedMetricKey());
        assertEquals("盘点", draft.getSuggestedScene());

        PdcaDtos.ItemSaveReq save = new PdcaDtos.ItemSaveReq();
        save.setSourceScene("盘点");
        save.setProblemDesc("2号机吞货损耗偏高");
        save.setMeasure(draft.getMeasureDetail());
        save.setVerifyMetric("当月损耗额(元)");
        save.setMetricKey(draft.getSuggestedMetricKey());
        save.setTargetValue(new BigDecimal("30"));
        save.setCompareOp("<=");
        save.setVerifyDate(LocalDate.now().plusDays(14));
        save.setAiDraft(true);
        save.setLlmCallId(draft.getLlmCallId());

        Long itemId = actionItemService.create(save, 1L, "tester");
        List<PdcaDtos.ItemRow> list = actionItemService.list(null, "盘点", null, null);
        PdcaDtos.ItemRow found = list.stream().filter(r -> r.getId().equals(itemId)).findFirst().orElse(null);
        assertNotNull(found);
        assertTrue(Boolean.TRUE.equals(found.getAiDraft()));
        assertEquals(draft.getLlmCallId(), found.getLlmCallId());
    }

    @Test
    void stocktakeLossFeedbackReturnsReadOnlyPreviewAndInsight() {
        Map<String, Object> fb = stocktakeAiAssistService.lossFeedback(true);
        assertNotNull(fb.get("insight"));
        assertNotNull(fb.get("paramHints"));
    }
}
