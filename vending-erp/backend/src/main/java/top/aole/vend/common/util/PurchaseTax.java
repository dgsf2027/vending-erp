package top.aole.vend.common.util;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 采购入库统一税率计算（当前固定 3%，含税总额 = 货款金额 × 1.03）。
 * 统一按单据级先算两位小数税额再相加，保证「货款 + 税费 = 含税总额」逐单分毫不差。
 */
public final class PurchaseTax {

    public static final BigDecimal RATE = new BigDecimal("0.03");
    public static final BigDecimal GROSS_MULTIPLIER = new BigDecimal("1.03");

    private PurchaseTax() {
    }

    public static BigDecimal taxOf(BigDecimal baseAmount) {
        if (baseAmount == null) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        return baseAmount.multiply(RATE).setScale(2, RoundingMode.HALF_UP);
    }

    public static BigDecimal grossOf(BigDecimal baseAmount) {
        if (baseAmount == null) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        return baseAmount.add(taxOf(baseAmount)).setScale(2, RoundingMode.HALF_UP);
    }

    public static BigDecimal toDecimal(Object value) {
        if (value == null) {
            return BigDecimal.ZERO;
        }
        if (value instanceof BigDecimal) {
            return (BigDecimal) value;
        }
        return new BigDecimal(String.valueOf(value));
    }
}
