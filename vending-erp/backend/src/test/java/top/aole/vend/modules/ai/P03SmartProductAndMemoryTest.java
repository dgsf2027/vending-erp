package top.aole.vend.modules.ai;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import top.aole.vend.modules.ai.domain.entity.AiPolicy;
import top.aole.vend.modules.ai.service.AiGovernanceService;
import top.aole.vend.modules.ai.service.AliasSuggestService;
import top.aole.vend.modules.basedata.application.AliasService;
import top.aole.vend.modules.basedata.application.ProductService;
import top.aole.vend.modules.basedata.application.ProductSmartDraftService;
import top.aole.vend.modules.basedata.domain.entity.AliasPending;
import top.aole.vend.modules.basedata.domain.entity.Product;
import top.aole.vend.modules.basedata.infrastructure.mapper.AliasPendingMapper;
import top.aole.vend.modules.imports.domain.entity.ImportColmap;
import top.aole.vend.modules.imports.mapper.ImportColmapMapper;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles({"test", "test-ai"})
@Transactional
class P03SmartProductAndMemoryTest {

    @Autowired private ProductSmartDraftService smartDraftService;
    @Autowired private ProductService productService;
    @Autowired private AliasPendingMapper aliasPendingMapper;
    @Autowired private AliasSuggestService aliasSuggestService;
    @Autowired private AliasService aliasService;
    @Autowired private AiGovernanceService governanceService;
    @Autowired private ImportColmapMapper importColmapMapper;

    @Test
    void smartDraftExtractsFieldsNormalizesSkuAndDetectsDuplicates() {
        Product p = new Product();
        p.setProductName("元气森林 白桃气泡水 480ml");
        p.setBarcode("6971234567890");
        p.setCategory("饮料");
        p.setUnit("瓶");
        p.setBoxSpec(new BigDecimal("15"));
        p.setRefCost(new BigDecimal("2.60"));
        p.setRefPrice(new BigDecimal("5.50"));
        Product created = productService.create(p, "tester");

        ProductSmartDraftService.SmartDraftReq req = new ProductSmartDraftService.SmartDraftReq();
        req.setRawText("【促销】元气 白桃气泡水 480毫升*15瓶/箱 条码6971234567890 保质期9个月 拿货39元 卖5.5");
        ProductSmartDraftService.SmartDraftResp resp = smartDraftService.draft(req);

        assertEquals("元气森林 白桃气泡水 480ml", resp.getCanonicalName());
        assertEquals("6971234567890", resp.getBarcode());
        assertEquals(Integer.valueOf(15), resp.getBoxSpec());
        assertEquals(Integer.valueOf(270), resp.getShelfLifeDays());
        assertEquals(new BigDecimal("2.60"), resp.getRefCost());
        assertEquals(new BigDecimal("5.50"), resp.getRefPrice());
        assertEquals("饮料", resp.getCategory());
        assertFalse(resp.getDuplicateCandidates().isEmpty());
        assertEquals(created.getId(), resp.getDuplicateCandidates().get(0).getProductId());
        assertEquals("EXACT_BARCODE", resp.getDuplicateCandidates().get(0).getMatchType());
    }

    @Test
    void aliasAutoBindRespectsOffShadowEnabledAnd24hRevokeAndBlocksNoBarcode() {
        Product p = new Product();
        p.setProductName("东鹏特饮 能量饮料 500ml");
        p.setBarcode("6954523700018");
        p.setCategory("饮料");
        p.setUnit("瓶");
        p.setBoxSpec(new BigDecimal("24"));
        productService.create(p, "tester");

        AliasPending withBc = new AliasPending();
        withBc.setTenantId("000000");
        withBc.setAliasCode("BG-DP-01");
        withBc.setAliasBarcode("6954523700018");
        withBc.setAliasName("东鹏特饮500毫升");
        withBc.setHitCount(3);
        withBc.setPendingStatus("待绑定");
        aliasPendingMapper.insert(withBc);

        AliasPending noBc = new AliasPending();
        noBc.setTenantId("000000");
        noBc.setAliasCode("BG-DP-02");
        noBc.setAliasBarcode("");
        noBc.setAliasName("东鹏特饮 能量饮料 500ml");
        noBc.setHitCount(2);
        noBc.setPendingStatus("待绑定");
        aliasPendingMapper.insert(noBc);

        Map<String, Object> rOff = aliasSuggestService.suggestAll(false);
        assertEquals(AiPolicy.MODE_OFF, rOff.get("policyMode"));
        assertEquals(0, rOff.get("autoBound"));
        assertEquals("待绑定", aliasPendingMapper.selectById(withBc.getId()).getPendingStatus());

        governanceService.updatePolicy("alias_auto_bind", AiPolicy.MODE_SHADOW, "boss", "老板");
        Map<String, Object> rShadow = aliasSuggestService.suggestAll(false);
        assertEquals(1, rShadow.get("shadowEligible"));
        assertEquals(0, rShadow.get("autoBound"));

        governanceService.updatePolicy("alias_auto_bind", AiPolicy.MODE_ENABLED, "boss", "老板");
        Map<String, Object> rEn = aliasSuggestService.suggestAll(false);
        assertEquals(1, rEn.get("autoBound"));
        assertEquals("已绑定", aliasPendingMapper.selectById(withBc.getId()).getPendingStatus());
        assertEquals("待绑定", aliasPendingMapper.selectById(noBc.getId()).getPendingStatus());

        aliasService.revokeAutoPending(withBc.getId(), "boss");
        assertEquals("待绑定", aliasPendingMapper.selectById(withBc.getId()).getPendingStatus());
    }

    @Test
    void importColmapTableExistsAndSavesMapping() {
        ImportColmap row = new ImportColmap();
        row.setTenantId("000000");
        row.setFileType("出货明细");
        row.setHeaderMd5("testmd5000001");
        row.setHeadersJson("[\"设备\",\"商品\"]");
        row.setColumnMapJson("{\"机器名称\":\"设备\"}");
        row.setHitCount(1);
        importColmapMapper.insert(row);
        assertNotNull(row.getId());
    }
}
