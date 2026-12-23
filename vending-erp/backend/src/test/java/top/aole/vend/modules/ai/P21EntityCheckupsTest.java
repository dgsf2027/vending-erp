package top.aole.vend.modules.ai;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import top.aole.vend.common.exception.BizException;
import top.aole.vend.modules.ai.service.EntityCheckupService;
import top.aole.vend.modules.basedata.application.MachineService;
import top.aole.vend.modules.basedata.application.ProductService;
import top.aole.vend.modules.basedata.application.SupplierService;
import top.aole.vend.modules.basedata.domain.entity.Machine;
import top.aole.vend.modules.basedata.domain.entity.Product;
import top.aole.vend.modules.basedata.domain.entity.Supplier;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles({"test", "test-ai"})
@Transactional
class P21EntityCheckupsTest {

    @Autowired private EntityCheckupService checkupService;
    @Autowired private ProductService productService;
    @Autowired private MachineService machineService;
    @Autowired private SupplierService supplierService;

    @Test
    @SuppressWarnings("unchecked")
    void productMachineStaffAndSupplierCheckupsEnforceRoleFencesAndIdempotency() {
        Product p = new Product();
        p.setProductName("可口可乐 330ml");
        p.setCategory("饮料");
        p.setUnit("罐");
        p.setBoxSpec(new BigDecimal("24"));
        Product savedP = productService.create(p, "tester");

        // 老板可见成本/毛利证据,补货员自动隐藏
        Map<String, Object> pBoss = checkupService.productCheckup(savedP.getId(), "老板", false);
        assertTrue(((Map<String, Object>) pBoss.get("evidenceMap")).containsKey("profit30"));
        Map<String, Object> pStaff = checkupService.productCheckup(savedP.getId(), "补货员", false);
        assertFalse(((Map<String, Object>) pStaff.get("evidenceMap")).containsKey("profit30"));
        assertTrue(((Map<String, Object>) pStaff.get("evidenceMap")).containsKey("sales30"));

        // 24h 幂等复用同一 callId
        Map<String, Object> pBoss2 = checkupService.productCheckup(savedP.getId(), "老板", false);
        assertEquals(pBoss.get("llmCallId"), pBoss2.get("llmCallId"));

        // 机器体检 + #8 选品腾挪
        Machine m = new Machine();
        m.setMachineCode("M-P21");
        m.setMachineName("体检测试1号机");
        m.setDeviceId("DEV-P21");
        m.setMachineStatus("在线");
        Machine savedM = machineService.create(m, "tester");
        Map<String, Object> mCheck = checkupService.machineCheckup(savedM.getId(), "老板", false);
        assertTrue(((Map<String, Object>) mCheck.get("evidenceMap")).containsKey("pickCandidates"));

        // 员工工作画像: 本人与老板放行, 越权他人抛 403
        Map<String, Object> selfRes = checkupService.staffCheckup("小王", "小王", "补货员", false);
        assertNotNull(selfRes.get("summary"));
        BizException ex403 = assertThrows(BizException.class, () ->
                checkupService.staffCheckup("小王", "小李", "补货员", false));
        assertEquals(403, ex403.getCode());

        // 供应商 #10 议价参谋: 老板放行 + 生成微信话术, 补货员抛 403
        Supplier sp = new Supplier();
        sp.setSupplierCode("SUP-P21");
        sp.setSupplierName("华南饮料批发商");
        sp.setCoopStatus("合作中");
        sp.setSettleMethod("月结");
        sp.setAccountDays(30);
        Supplier savedSp = supplierService.create(sp, "tester");
        Map<String, Object> spRes = checkupService.supplierBargain(savedSp.getId(), "老板", false);
        assertNotNull(spRes.get("wechatScript"));
        BizException spEx = assertThrows(BizException.class, () ->
                checkupService.supplierBargain(savedSp.getId(), "补货员", false));
        assertEquals(403, spEx.getCode());
    }
}
