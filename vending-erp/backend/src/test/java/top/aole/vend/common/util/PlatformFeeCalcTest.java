package top.aole.vend.common.util;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 元气森林机器技术服务费(1%/3.5%)与微信/支付宝通道费(0.6%)算法单测。
 */
class PlatformFeeCalcTest {

    @Test
    void testYuanqiBrandRecognition() {
        assertTrue(PlatformFeeCalc.isYuanqiBrand("元气森林冰茶900ml", null));
        assertTrue(PlatformFeeCalc.isYuanqiBrand("外星人电解质水西柚味600ml", null));
        assertTrue(PlatformFeeCalc.isYuanqiBrand("好自在红枣枸杞水500ml", null));
        assertTrue(PlatformFeeCalc.isYuanqiBrand(null, "元气森林气泡水480ml"));
        assertFalse(PlatformFeeCalc.isYuanqiBrand("可口可乐摩登罐 330ml", "可口可乐摩登罐 330ml"));
        assertFalse(PlatformFeeCalc.isYuanqiBrand("东鹏特饮500ml", "东鹏特饮500ml"));
    }

    @Test
    void testMixedOrderUsesLowRateAndPerItemFloor() {
        LocalDateTime afterStart = LocalDateTime.of(2026, 12, 3, 12, 0);
        List<PlatformFeeCalc.SaleLine> lines = Arrays.asList(
                // 混合订单 ORD1: 含元气系(外星人 4.80) + 非元气(可乐 4.80) -> 整单按 1%
                // 逐行向下取整: floor(4.80*0.01)=0.04 + floor(4.80*0.01)=0.04 = 0.08
                // 支付通道费: round(9.60*0.006)=0.06
                new PlatformFeeCalc.SaleLine(1L, "ORD1", "外星人维C水500ml", null,
                        new BigDecimal("4.80"), "微信", afterStart),
                new PlatformFeeCalc.SaleLine(2L, "ORD1#2", "可口可乐330ml", null,
                        new BigDecimal("4.80"), "微信", afterStart),
                // 纯非元气订单 ORD2: 4.80 -> 按 3.5%, floor(4.80*0.035=0.168)=0.16
                // 支付通道费: round(4.80*0.006=0.0288)=0.03
                new PlatformFeeCalc.SaleLine(3L, "ORD2", "东鹏特饮500ml", null,
                        new BigDecimal("4.80"), "支付宝", afterStart)
        );

        PlatformFeeCalc.Result r = PlatformFeeCalc.calculate(lines);
        assertEquals(0, new BigDecimal("0.24").compareTo(r.getTechServiceFee()));
        assertEquals(0, new BigDecimal("0.09").compareTo(r.getPayChannelFee()));
        assertEquals(0, new BigDecimal("0.33").compareTo(r.getTotalFee()));
        assertEquals(1, r.getYuanqiOrderCount());
        assertEquals(1, r.getOtherOrderCount());
    }

    @Test
    void testBeforeJuly2026NoTechFee() {
        LocalDateTime beforeStart = LocalDateTime.of(2026, 6, 30, 23, 59);
        List<PlatformFeeCalc.SaleLine> lines = Arrays.asList(
                new PlatformFeeCalc.SaleLine(1L, "OLD1", "可口可乐330ml", null,
                        new BigDecimal("10.00"), "微信", beforeStart)
        );
        PlatformFeeCalc.Result r = PlatformFeeCalc.calculate(lines);
        assertEquals(0, BigDecimal.ZERO.compareTo(r.getTechServiceFee()));
        assertEquals(0, new BigDecimal("0.06").compareTo(r.getPayChannelFee()));
    }
}
