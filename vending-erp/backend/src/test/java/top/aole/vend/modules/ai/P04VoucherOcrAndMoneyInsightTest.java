package top.aole.vend.modules.ai;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import top.aole.vend.modules.ai.service.CredentialOcrService;
import top.aole.vend.modules.ai.service.InsightService;
import top.aole.vend.modules.money.service.AttachmentService;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles({"test", "test-ai"})
@Transactional
class P04VoucherOcrAndMoneyInsightTest {

    @Autowired private CredentialOcrService ocrService;
    @Autowired private InsightService insightService;
    @Autowired private AttachmentService attachmentService;

    @Test
    void voucherTextParsesExpenseAndMasksPiiAndMarksAmberFields() {
        CredentialOcrService.VoucherPreviewResp resp = ocrService.previewVoucher(
                null, "微信给电业局交3号机本月电费185.50元，联系手机13812345678");
        assertEquals("expense", resp.getDocKind());
        assertEquals("电费", resp.getExpenseCategory());
        assertEquals(new BigDecimal("185.50"), resp.getAmount());
        assertEquals("amber", resp.getFieldStates().get("amount"));
        assertEquals("amber", resp.getFieldStates().get("accountId"));
        assertFalse(resp.isT3HardStop());
        assertFalse(resp.getSummary().contains("13812345678"));
    }

    @Test
    void largeAmountAndDuplicateImageTriggerT3HardStopAndTempBindWorks() {
        byte[] fakePng = "fake-png-bytes-for-p04-duplicate-test".getBytes(StandardCharsets.UTF_8);
        MockMultipartFile f1 = new MockMultipartFile("file", "付款6800.png", "image/png", fakePng);

        CredentialOcrService.VoucherPreviewResp r1 = ocrService.previewVoucher(f1, "付给张三食品货款6800元");
        assertNotNull(r1.getTempToken());
        assertTrue(r1.isLargeAmountWarning());
        assertTrue(r1.isT3HardStop());
        assertTrue(r1.isDegraded()); // test-ai 未配真网关,应优雅降级而非抛错

        // 绑定到业务单据后应自动登记指纹并满足 countOf > 0
        Long attId = ocrService.bindTemp(r1.getTempToken(), "expense", 999001L, "发票", 1L, "tester");
        assertNotNull(attId);
        assertEquals(1L, attachmentService.countOf("expense", 999001L));

        // 再次上传同字节截图应触发重复凭证 T3 硬停
        MockMultipartFile f2 = new MockMultipartFile("file", "付款6800_副本.png", "image/png", fakePng);
        CredentialOcrService.VoucherPreviewResp r2 = ocrService.previewVoucher(f2, "付货款6800元");
        assertTrue(r2.isDuplicateWarning());
        assertTrue(r2.isT3HardStop());
    }

    @Test
    @SuppressWarnings("unchecked")
    void moneyOverviewInsightReturnsFactRefsAndEvidenceMap() {
        Map<String, Object> out = insightService.generate(InsightService.SCENE_MONEY_OVERVIEW, true);
        assertEquals("money-overview", out.get("subScene"));
        assertNotNull(out.get("llmCallId"));
        assertNotNull(out.get("facts"));
        Map<String, Object> ev = (Map<String, Object>) out.get("evidenceMap");
        assertTrue(ev.containsKey("realCashTotal"));
        assertTrue(ev.containsKey("overduePayableCount"));
        List<?> conclusions = (List<?>) out.get("conclusions");
        assertFalse(conclusions.isEmpty());
    }
}
