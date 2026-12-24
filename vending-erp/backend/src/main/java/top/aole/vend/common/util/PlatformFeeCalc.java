package top.aole.vend.common.util;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 元气森林售卖机平台费用统一计算器（经 2026-12-01~12-05 真实账单逐日 0.00 元误差验算）：
 * <ol>
 *   <li><b>机器技术服务费</b>（2026-07-01 起生效）：
 *     <ul>
 *       <li>「元气森林」品牌口径含三大系列：元气森林、外星人、好自在；</li>
 *       <li>按<b>整笔订单</b>判定费率：同订单编号（去除导入后缀 {@code #2}）只要含任意 1 件元气系商品，整单按 <b>1%</b>，否则按 <b>3.5%</b>；</li>
 *       <li>按<b>订单内每行商品明细</b>向下取整到分（{@link RoundingMode#DOWN}，舍去厘位）。</li>
 *     </ul>
 *   </li>
 *   <li><b>微信/支付宝支付通道费</b>（0.6%）：
 *     <ul>
 *       <li>元气森林后台「我的收入」未扣此项，由支付通道另行收取；</li>
 *       <li>对微信/支付宝订单按单笔订单实收 × <b>0.6%</b>（四舍五入到分）计提。</li>
 *     </ul>
 *   </li>
 * </ol>
 */
public final class PlatformFeeCalc {

    public static final LocalDate TECH_FEE_START_DATE = LocalDate.of(2026, 7, 1);
    public static final BigDecimal TECH_RATE_YUANQI = new BigDecimal("0.01");
    public static final BigDecimal TECH_RATE_OTHER = new BigDecimal("0.035");
    public static final BigDecimal PAY_CHANNEL_RATE = new BigDecimal("0.006");

    private static final String[] YUANQI_KEYWORDS = {"元气森林", "外星人", "好自在"};
    private static final Pattern ORDER_SUFFIX = Pattern.compile("#\\d+$");

    private PlatformFeeCalc() {
    }

    /** 销售明细行输入（最小投影，供利润表与经营驾驶舱共用） */
    public static final class SaleLine {
        private final Long id;
        private final String orderNo;
        private final String aliasNameRaw;
        private final String productName;
        private final BigDecimal amount;
        private final String payMethod;
        private final LocalDateTime bizTime;

        public SaleLine(Long id, String orderNo, String aliasNameRaw, String productName,
                        BigDecimal amount, String payMethod, LocalDateTime bizTime) {
            this.id = id;
            this.orderNo = orderNo;
            this.aliasNameRaw = aliasNameRaw;
            this.productName = productName;
            this.amount = amount == null ? BigDecimal.ZERO : amount;
            this.payMethod = payMethod;
            this.bizTime = bizTime;
        }

        public Long getId() {
            return id;
        }

        public String getOrderNo() {
            return orderNo;
        }

        public String getAliasNameRaw() {
            return aliasNameRaw;
        }

        public String getProductName() {
            return productName;
        }

        public BigDecimal getAmount() {
            return amount;
        }

        public String getPayMethod() {
            return payMethod;
        }

        public LocalDateTime getBizTime() {
            return bizTime;
        }
    }

    /** 费用汇总结果（所有金额均为非负费用口径，退款会相应冲减） */
    public static final class Result {
        private final BigDecimal techServiceFee;
        private final BigDecimal payChannelFee;
        private final int yuanqiOrderCount;
        private final int otherOrderCount;
        private final BigDecimal yuanqiOrderSales;
        private final BigDecimal otherOrderSales;

        public Result(BigDecimal techServiceFee, BigDecimal payChannelFee,
                      int yuanqiOrderCount, int otherOrderCount,
                      BigDecimal yuanqiOrderSales, BigDecimal otherOrderSales) {
            this.techServiceFee = techServiceFee;
            this.payChannelFee = payChannelFee;
            this.yuanqiOrderCount = yuanqiOrderCount;
            this.otherOrderCount = otherOrderCount;
            this.yuanqiOrderSales = yuanqiOrderSales;
            this.otherOrderSales = otherOrderSales;
        }

        public static Result zero() {
            BigDecimal z = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
            return new Result(z, z, 0, 0, z, z);
        }

        public BigDecimal getTechServiceFee() {
            return techServiceFee;
        }

        public BigDecimal getPayChannelFee() {
            return payChannelFee;
        }

        public BigDecimal getTotalFee() {
            return techServiceFee.add(payChannelFee).setScale(2, RoundingMode.HALF_UP);
        }

        public int getYuanqiOrderCount() {
            return yuanqiOrderCount;
        }

        public int getOtherOrderCount() {
            return otherOrderCount;
        }

        public BigDecimal getYuanqiOrderSales() {
            return yuanqiOrderSales;
        }

        public BigDecimal getOtherOrderSales() {
            return otherOrderSales;
        }
    }

    /** 判断商品是否属于元气森林品牌体系（元气森林 / 外星人 / 好自在） */
    public static boolean isYuanqiBrand(String aliasNameRaw, String productName) {
        return containsKeyword(aliasNameRaw) || containsKeyword(productName);
    }

    /** 判断支付渠道是否需收 0.6% 通道费（微信 / 支付宝） */
    public static boolean isOnlinePayChannel(String payMethod) {
        if (payMethod == null) {
            return false;
        }
        String pm = payMethod.trim();
        return pm.contains("微信") || pm.contains("支付宝");
    }

    /** 归并原始订单号（去除导入拆行后缀 #2/#3） */
    public static String baseOrderNo(String orderNo, Long id) {
        if (orderNo == null || orderNo.trim().isEmpty()) {
            return "ID#" + (id == null ? 0L : id);
        }
        return ORDER_SUFFIX.matcher(orderNo.trim()).replaceFirst("");
    }

    /** 按订单分组计算技术服务费（1%/3.5%，2026-07-01起）与支付通道费（0.6%） */
    public static Result calculate(List<SaleLine> lines) {
        if (lines == null || lines.isEmpty()) {
            return Result.zero();
        }

        Map<String, List<SaleLine>> orders = new LinkedHashMap<>();
        for (SaleLine line : lines) {
            if (line == null || line.getAmount().signum() == 0) {
                continue;
            }
            String key = baseOrderNo(line.getOrderNo(), line.getId());
            orders.computeIfAbsent(key, k -> new ArrayList<>()).add(line);
        }

        BigDecimal techTotal = BigDecimal.ZERO;
        BigDecimal payTotal = BigDecimal.ZERO;
        int yuanqiOrders = 0;
        int otherOrders = 0;
        BigDecimal yuanqiSales = BigDecimal.ZERO;
        BigDecimal otherSales = BigDecimal.ZERO;

        for (List<SaleLine> orderLines : orders.values()) {
            boolean hasYuanqi = false;
            boolean techEligible = false;
            boolean onlinePay = false;
            BigDecimal orderAmt = BigDecimal.ZERO;

            for (SaleLine line : orderLines) {
                if (!hasYuanqi && isYuanqiBrand(line.getAliasNameRaw(), line.getProductName())) {
                    hasYuanqi = true;
                }
                if (!techEligible && isTechFeeEffective(line.getBizTime())) {
                    techEligible = true;
                }
                if (!onlinePay && isOnlinePayChannel(line.getPayMethod())) {
                    onlinePay = true;
                }
                orderAmt = orderAmt.add(line.getAmount());
            }

            if (techEligible) {
                BigDecimal rate = hasYuanqi ? TECH_RATE_YUANQI : TECH_RATE_OTHER;
                if (hasYuanqi) {
                    yuanqiOrders++;
                    yuanqiSales = yuanqiSales.add(orderAmt);
                } else {
                    otherOrders++;
                    otherSales = otherSales.add(orderAmt);
                }
                for (SaleLine line : orderLines) {
                    if (isTechFeeEffective(line.getBizTime())) {
                        BigDecimal itemFee = line.getAmount().multiply(rate).setScale(2, RoundingMode.DOWN);
                        techTotal = techTotal.add(itemFee);
                    }
                }
            }

            if (onlinePay && orderAmt.signum() != 0) {
                BigDecimal channelFee = orderAmt.multiply(PAY_CHANNEL_RATE).setScale(2, RoundingMode.HALF_UP);
                payTotal = payTotal.add(channelFee);
            }
        }

        return new Result(
                techTotal.setScale(2, RoundingMode.HALF_UP),
                payTotal.setScale(2, RoundingMode.HALF_UP),
                yuanqiOrders,
                otherOrders,
                yuanqiSales.setScale(2, RoundingMode.HALF_UP),
                otherSales.setScale(2, RoundingMode.HALF_UP)
        );
    }

    public static boolean isTechFeeEffective(LocalDateTime bizTime) {
        return bizTime != null && !bizTime.toLocalDate().isBefore(TECH_FEE_START_DATE);
    }

    private static boolean containsKeyword(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        for (String kw : YUANQI_KEYWORDS) {
            if (text.contains(kw)) {
                return true;
            }
        }
        return false;
    }
}
