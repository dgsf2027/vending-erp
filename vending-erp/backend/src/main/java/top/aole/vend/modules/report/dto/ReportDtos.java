package top.aole.vend.modules.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 报表模块出入参(M1-6):毛利报表 / 进销存汇总 / 库存查询。
 */
public final class ReportDtos {

    private ReportDtos() {
    }

    // ============================== 引擎输入事件(mybatis 直映) ==============================

    /** 仓库账流水事件(带单据类型,成本引擎按 biz_time 时序遍历) */
    @Data
    public static class LedgerEvent {
        private Long id;
        private Long productId;
        private String docType;
        /** 红冲行:原单据类型(按原单方向反向计入;转移类红冲同样不进成本池) */
        private String originDocType;
        private BigDecimal changeQty;
        private BigDecimal amount;
        private BigDecimal unitCost;
        private LocalDateTime bizTime;
    }

    /** 销售事件(毛利口径:正常计销售额,退款负,兑换收入0计成本,测试不计) */
    @Data
    public static class SaleEvent {
        private Long id;
        private String orderNo;
        private Long productId;
        private String aliasNameRaw;
        private Long machineId;
        private BigDecimal qty;
        private BigDecimal amountReceived;
        private String payMethod;
        private String orderType;
        private LocalDateTime bizTime;
        private String bizPeriod;
    }

    // ============================== 毛利报表 ==============================

    @Data
    public static class GrossMarginRow {
        /** SKU 维=productId;机器维=machineId;未绑定行=null */
        private Long key;
        private String code;
        private String name;
        private BigDecimal salesQty;
        /** 销售额:正常 + 退款(负);兑换/线下补录收入 0 */
        private BigDecimal salesAmt;
        /** 加权成本(无采购史=null → 前端显「—(成本待补)」) */
        private BigDecimal costAmt;
        private BigDecimal grossProfit;
        /** 毛利率 %(salesAmt 为 0 或无成本时 null) */
        private BigDecimal marginPct;
        /** 是否有成本(false=无采购史,毛利显「—」) */
        private boolean hasCost = true;
        /** 机器维:该机器上无成本 SKU 个数(>0 表示成本仅部分) */
        private int noCostSkuCount;
    }

    @Data
    public static class GrossMarginResp {
        private String month;
        private String dim;
        private List<String> months = new ArrayList<>();
        private List<GrossMarginRow> rows = new ArrayList<>();
        /** 合计:销售额全口径;成本/毛利仅「有成本」行合计 */
        private BigDecimal totalSalesAmt;
        private BigDecimal totalCostAmt;
        private BigDecimal totalGrossProfit;
        private BigDecimal totalMarginPct;
        /** 无成本 SKU 数(毛利未计入合计) */
        private int noCostCount;
        /** 有成本行的销售额(毛利率分母口径说明用) */
        private BigDecimal costedSalesAmt;
        private LocalDateTime dataAsOf;
    }

    // ============================== 进销存汇总 ==============================

    /** 全局口径(仓库+机器合计,销售即出库),数量+金额(金额按移动加权) */
    @Data
    public static class InventorySummaryRow {
        private Long productId;
        private String code;
        private String name;
        private BigDecimal openingQty;
        private BigDecimal openingAmt;
        private BigDecimal inQty;
        private BigDecimal inAmt;
        private BigDecimal outQty;
        private BigDecimal outAmt;
        private BigDecimal closingQty;
        private BigDecimal closingAmt;
        private boolean hasCost = true;
    }

    @Data
    public static class InventorySummaryResp {
        private String month;
        private List<String> months = new ArrayList<>();
        private List<InventorySummaryRow> rows = new ArrayList<>();
        private InventorySummaryRow total;
        private LocalDateTime dataAsOf;
    }

    // ============================== 库存查询 ==============================

    @Data
    public static class StockMachineCol {
        private Long machineId;
        private String machineName;
    }

    @Data
    public static class StockRow {
        private Long productId;
        private String code;
        private String name;
        private String category;
        private String productStatus;
        /** 仓库 = 合计 − 已建机器账的机器现存(旧版一本账:没建机器账的销售直接扣这里) */
        private BigDecimal warehouseQty;
        /** machineId → 推算库存(仅该机该品有转移单/快照锚点时给出,否则不出现=「—」) */
        private Map<Long, BigDecimal> machineQty = new LinkedHashMap<>();
        /** 合计 = 期初 + 入库 − 销售 − 盘亏/报损(旧版「期末结存」) */
        private BigDecimal totalQty;
        /** 库存不足(0 ≤ 合计 ≤ 阈值,旧版看板预警) */
        private boolean lowStock;
        /** 当前移动加权单位成本(无采购史=null) */
        private BigDecimal unitCost;
        /** 成本金额 = 合计 × 单位成本 */
        private BigDecimal amount;
        /** 负库存红灯(仓库或任一机器为负) */
        private boolean negative;
    }

    @Data
    public static class StockResp {
        private List<StockMachineCol> machines = new ArrayList<>();
        private List<StockRow> rows = new ArrayList<>();
        private BigDecimal totalAmount;
        private BigDecimal warehouseAmount;
        private BigDecimal machineAmount;
        private int negativeCount;
        /** 库存预警(旧版看板口径):在售商品 期末结存 ≤ 阈值(且 ≥0)的个数 */
        private int lowStockCount;
        private int lowStockThreshold;
        /** 数据截至水印:流水/销售/快照三处最大业务时间 */
        private LocalDateTime dataAsOf;
    }

    /** 单品流水(点开看流水,p13) */
    @Data
    public static class StockLedgerRow {
        private Long id;
        /** 单据 ID(七律#3:单号可下钻到通用单据详情抽屉) */
        private Long docId;
        private LocalDateTime bizTime;
        private String docNo;
        private String docType;
        private String locationType;
        private String machineName;
        private BigDecimal changeQty;
        private BigDecimal balanceQty;
        private BigDecimal unitCost;
        private BigDecimal amount;
    }

    // ============================== 成本重算 ==============================

    @Data
    public static class RecalcResp {
        /** 回写 sale_record.cost_amount 条数 */
        private int saleUpdated;
        /** 回写 stock_ledger 出库/转移行成本快照条数 */
        private int ledgerUpdated;
        private int products;
    }

    // ============================== 单品详情(M1-9,p14 体检报告) ==============================

    /** 趋势点(周/日通用):label=周一日期或天日期 */
    @Data
    public static class TrendPoint {
        private String label;
        private BigDecimal salesQty = BigDecimal.ZERO;
        private BigDecimal salesAmt = BigDecimal.ZERO;
        /** 毛利(无成本销售不计,null=该期全无成本) */
        private BigDecimal grossProfit = BigDecimal.ZERO;
    }

    /** 机器分布行(30 天销量 / 现存) */
    @Data
    public static class MachineDistRow {
        private Long machineId;
        private String machineName;
        private BigDecimal salesQty30 = BigDecimal.ZERO;
        /** 该机现存(锚点+增量推算) */
        private BigDecimal stockQty;
    }

    /** 采购史行(来自 采购入库/期初 已过账流水) */
    @Data
    public static class PurchaseHistRow {
        /** 单据 ID(七律#3:单号可下钻到通用单据详情抽屉) */
        private Long docId;
        private LocalDateTime bizTime;
        private String docNo;
        private String docType;
        private String supplierName;
        private BigDecimal qty;
        private BigDecimal unitCost;
        private BigDecimal amount;
    }

    /** 单品下合并的口味/别名及其销售明细(共用库存与关联归并核对销售用) */
    @Data
    public static class MergedFlavorRow {
        /** 口味 / 销售原名 */
        private String flavorName;
        /** 原商品编码(如 YQ000014 / YQ000028,可空) */
        private String skuCode;
        /** 来源: 合并口味 / 合并别名 / 销售原名 */
        private String source;
        /** 近 30 天销量 */
        private BigDecimal salesQty30 = BigDecimal.ZERO;
        /** 近 30 天销售额 */
        private BigDecimal salesAmt30 = BigDecimal.ZERO;
        /** 累计销量 */
        private BigDecimal totalSalesQty = BigDecimal.ZERO;
        /** 累计销售额 */
        private BigDecimal totalSalesAmt = BigDecimal.ZERO;
        /** 占本商品累计销量比例(%) */
        private BigDecimal sharePct;
    }

    /** 内部查询投影:归入当前共用库存的原口味子商品 */
    @Data
    public static class SharedMemberRow {
        private Long id;
        private String skuCode;
        private String productName;
    }

    /** 内部查询投影:商品别名行 */
    @Data
    public static class ProductAliasRow {
        private String aliasCode;
        private String aliasName;
        private String bindSource;
    }

    /** 内部查询投影:单品销售原名流水 */
    @Data
    public static class ProductSaleRawRow {
        private String aliasNameRaw;
        private BigDecimal qty;
        private BigDecimal amountReceived;
        private LocalDateTime bizTime;
    }

    @Data
    public static class ProductOverviewResp {
        // 档案
        private Long productId;
        private String skuCode;
        private String productName;
        private String category;
        private String productStatus;
        private Boolean sharedStock;
        private String unit;
        private BigDecimal boxSpec;
        private Integer shelfLifeDays;
        private BigDecimal refPrice;
        // 库存两级
        private BigDecimal warehouseQty;
        private BigDecimal machineQtyTotal;
        private BigDecimal totalQty;
        private BigDecimal unitCost;
        private BigDecimal stockAmount;
        private boolean hasCost = true;
        // 30 天口径(以 dataAsOf 为"今天")
        private BigDecimal salesQty30 = BigDecimal.ZERO;
        private BigDecimal salesAmt30 = BigDecimal.ZERO;
        private BigDecimal grossProfit30;
        private BigDecimal marginPct30;
        private BigDecimal dailyAvg30 = BigDecimal.ZERO;
        /** 够卖天数 = 合计现存 ÷ 日均(日均 0 → null 显「—」) */
        private BigDecimal daysOfStock;
        // 合并口味与对应销售
        private List<MergedFlavorRow> mergedFlavors = new ArrayList<>();
        // 走势 + 分布 + 采购史
        private List<TrendPoint> weeklyTrend = new ArrayList<>();
        private List<MachineDistRow> machineDist = new ArrayList<>();
        private List<PurchaseHistRow> purchaseHist = new ArrayList<>();
        private BigDecimal purchaseTotalQty = BigDecimal.ZERO;
        private BigDecimal purchaseTotalAmt = BigDecimal.ZERO;
        private LocalDateTime dataAsOf;
    }

    // ============================== 机器详情(M1-9,p15) ==============================

    /**
     * 货道行(planogram 格子)。
     * 口径(M1-10 P1-2 整改):slot.current_qty 无写手恒 0(仅 initSlots 写过一次),不可信;
     * 格子现量/配色一律用 estQty(该机该 SKU 推算库存 = 最近快照锚点 + 增量),
     * 同 SKU 绑多货道无法拆分 → estShared=true,格子显示 SKU 级合并量 + 「按品合并」徽标。
     */
    @Data
    public static class SlotRow {
        private Long slotId;
        private String slotNo;
        private Long productId;
        private String productName;
        private String skuCode;
        private BigDecimal capacity;
        /** ⚠️ stale:slot 表现量无写手恒 0,前端禁止用它出红绿灯(P1-2),仅保留字段兼容 */
        private BigDecimal currentQty;
        private String slotStatus;
        /** 该机该 SKU 推算库存(锚点快照+增量;null=该 SKU 无任何推算数据) */
        private BigDecimal estQty;
        /** 配色分母:该 SKU 在本机所有货道的容量合计(单货道时=本格容量) */
        private BigDecimal estCapacity;
        /** 同 SKU 绑了多条货道,推算量无法拆分到格子(前端显「按品合并」徽标) */
        private boolean estShared;
    }

    /** 本机 SKU 销量行(30 天 TOP) */
    @Data
    public static class SkuSalesRow {
        private Long productId;
        private String skuCode;
        private String productName;
        private BigDecimal salesQty30 = BigDecimal.ZERO;
        private BigDecimal salesAmt30 = BigDecimal.ZERO;
    }

    /** 补货史行(该机转移单:出库上架/退库) */
    @Data
    public static class TransferHistRow {
        private Long docId;
        private String docNo;
        private String docType;
        private String docStatus;
        private java.time.LocalDate bizDate;
        private String sourceType;
        private int itemCount;
        private BigDecimal totalQty;
    }

    @Data
    public static class MachineOverviewResp {
        // 档案
        private Long machineId;
        private String machineCode;
        private String machineName;
        private String deviceId;
        private String location;
        private String model;
        private Integer slotCount;
        private String machineStatus;
        private String onlineDate;
        // 当月(dataAsOf 所在月)经营
        private String month;
        private BigDecimal monthSalesAmt = BigDecimal.ZERO;
        private BigDecimal monthSalesQty = BigDecimal.ZERO;
        private BigDecimal monthGrossProfit;
        private BigDecimal monthMarginPct;
        /** 全场占比 %(本机当月销售额 ÷ 全场当月销售额) */
        private BigDecimal salesSharePct;
        private BigDecimal dailyAvgAmt = BigDecimal.ZERO;
        // 机内库存(推算合计 / 货道容量合计)
        private BigDecimal machineStockQty = BigDecimal.ZERO;
        private BigDecimal capacityTotal = BigDecimal.ZERO;
        // 近 14 天走势(以 dataAsOf 为终点)
        private List<TrendPoint> dailyTrend = new ArrayList<>();
        // 本机 SKU 销量 TOP(30 天)
        private List<SkuSalesRow> topSkus = new ArrayList<>();
        // 货道 planogram + 补货史
        private List<SlotRow> slots = new ArrayList<>();
        private List<TransferHistRow> transferHist = new ArrayList<>();
        private LocalDateTime dataAsOf;
    }
}
