package top.aole.vend.modules.basedata.application;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ProductNameNormalizerTest {

    @Test
    void normalizesUnitsBrandAndStripsPromoNoise() {
        String n1 = ProductNameNormalizer.normalizeSingle("【特价】元气 白桃气泡水 480毫升*15瓶/箱 1号机专用");
        assertEquals("元气森林 白桃气泡水 480ml", n1);

        String n2 = ProductNameNormalizer.normalizeSingle("农夫山泉股份有限公司 东方树叶茉莉花茶 1.5L 新包装");
        assertTrue(n2.startsWith("农夫山泉 "));
        assertTrue(n2.endsWith("1500ml"));
        assertFalse(n2.contains("新包装"));
    }

    @Test
    void sizeConflictHardGuardPreventsMismerge() {
        assertTrue(ProductNameNormalizer.hasConflictingSize("可口可乐 500ml", "可口可乐 330ml"));
        assertFalse(ProductNameNormalizer.hasConflictingSize("可口可乐 500毫升", "可口可乐 500ML"));
        assertFalse(ProductNameNormalizer.hasConflictingSize("红牛 250ml", "红牛饮料"));
    }
}
