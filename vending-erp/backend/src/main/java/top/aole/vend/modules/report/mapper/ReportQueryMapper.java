package top.aole.vend.modules.report.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import top.aole.vend.modules.report.dto.ReportDtos;
import top.aole.vend.modules.report.dto.ReportDtos.LedgerEvent;
import top.aole.vend.modules.report.dto.ReportDtos.SaleEvent;
import top.aole.vend.modules.report.dto.ReportDtos.StockLedgerRow;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 报表模块只读查询(M1-6):成本引擎事件流 + 水印 + 单品流水。
 */
@Mapper
public interface ReportQueryMapper {

    /**
     * 成本引擎输入①:全部仓库账流水(带单据类型),按业务时间时序。
     * 同一时刻先入库后出库(id 升序兜底);qty=0 成本调整行也在其中(附录C)。
     */
    @Select("SELECT l.id, l.product_id, d.doc_type, o.doc_type AS origin_doc_type, " +
            "       l.change_qty, l.amount, l.unit_cost, l.biz_time " +
            "FROM yc_vend_stock_ledger l JOIN yc_vend_doc_head d ON d.id = l.doc_id " +
            "LEFT JOIN yc_vend_doc_head o ON o.id = d.red_flush_of " +
            "WHERE l.location_type='仓库' AND l.is_deleted=0 " +
            "ORDER BY l.biz_time, l.id")
    List<LedgerEvent> ledgerEvents();

    /** 成本引擎输入③:商品参考成本(旧版「成本单价」兜底:没有入库史时按它计成本) */
    @Select("SELECT id, ref_cost AS refCost FROM yc_vend_product WHERE is_deleted=0")
    List<Map<String, Object>> productRefCosts();

    /** 成本引擎输入②:全部销售事件(含未绑定行 product_id NULL,单独出「未绑定」聚合行) */
    @Select("SELECT id, order_no, product_id, alias_name_raw, machine_id, qty, amount_received, pay_method, order_type, biz_time, biz_period " +
            "FROM yc_vend_sale_record WHERE is_deleted=0 ORDER BY biz_time, id")
    List<SaleEvent> saleEvents();

    /** 驾驶舱采购/期初单据列表(与 systemPurchaseTotal 同口径) */
    @Select("SELECT biz_date AS bizDate, book_period AS bookPeriod, doc_type AS docType, " +
            "       COALESCE(total_qty, 0) AS totalQty, COALESCE(total_amount, 0) AS totalAmount " +
            "FROM yc_vend_doc_head " +
            "WHERE doc_type IN ('期初', '采购入库') " +
            "  AND doc_status NOT IN ('已作废', '已红冲', '草稿', '待确认') " +
            "  AND is_deleted = 0 " +
            "ORDER BY biz_date, id")
    List<top.aole.vend.modules.report.dto.DashboardDtos.PurchaseDocEvent> dashboardPurchaseDocs();

    /** 厂家补贴按月汇总(已抵扣确认单按结算单入账月归月) */
    @Select("SELECT b.book_period AS period, COALESCE(SUM(d.amount), 0) AS amount " +
            "FROM yc_vend_deduction d " +
            "JOIN yc_vend_settle_bill b ON b.id = d.used_settle_bill_id " +
            "WHERE d.ded_status = '已抵扣' AND d.is_deleted = 0 AND b.is_deleted = 0 " +
            "GROUP BY b.book_period")
    List<Map<String, Object>> subsidyUsedAllPeriods();

    /** 数据截至水印:流水/销售/机器快照三处最大业务时间 */
    @Select("SELECT GREATEST(" +
            " COALESCE((SELECT MAX(biz_time) FROM yc_vend_stock_ledger WHERE is_deleted=0), '1970-01-01')," +
            " COALESCE((SELECT MAX(biz_time) FROM yc_vend_sale_record WHERE is_deleted=0), '1970-01-01')," +
            " COALESCE((SELECT MAX(snapshot_time) FROM yc_vend_machine_stock_snapshot WHERE is_deleted=0), '1970-01-01'))")
    LocalDateTime dataAsOf();

    /** 单品流水(仓库+机器两本账,时序倒排),点开看流水 */
    @Select("SELECT l.id, l.doc_id, l.biz_time, d.doc_no, d.doc_type, l.location_type, m.machine_name, " +
            "       l.change_qty, l.balance_qty, l.unit_cost, l.amount " +
            "FROM yc_vend_stock_ledger l " +
            "JOIN yc_vend_doc_head d ON d.id = l.doc_id " +
            "LEFT JOIN yc_vend_machine m ON m.id = l.machine_id " +
            "WHERE l.product_id=#{productId} AND l.is_deleted=0 " +
            "ORDER BY l.biz_time DESC, l.id DESC LIMIT #{limit}")
    List<StockLedgerRow> productLedger(@Param("productId") Long productId, @Param("limit") int limit);

    /** 回写①:销售行成本快照 */
    @Update("UPDATE yc_vend_sale_record SET cost_amount=#{cost} WHERE id=#{id}")
    int updateSaleCost(@Param("id") Long id, @Param("cost") BigDecimal cost);

    /** 回写②:流水行(出库/转移)加权成本快照(附录C:出库按当前单位成本结转) */
    @Update("UPDATE yc_vend_stock_ledger SET unit_cost=#{unitCost}, amount=#{amount} WHERE id=#{id}")
    int updateLedgerCost(@Param("id") Long id,
                         @Param("unitCost") BigDecimal unitCost,
                         @Param("amount") BigDecimal amount);

    /** 期初对平:系统总采购额(期初/采购入库 已确认单据合计) */
    @Select("SELECT COALESCE(SUM(total_amount),0) FROM yc_vend_doc_head " +
            "WHERE doc_type IN ('期初','采购入库') " +
            "AND doc_status NOT IN ('已作废','已红冲','草稿','待确认') AND is_deleted=0")
    BigDecimal systemPurchaseTotal();

    /** 期初对平:系统总销售额(全部订单类型实收合计,退款为负) */
    @Select("SELECT COALESCE(SUM(amount_received),0) FROM yc_vend_sale_record " +
            "WHERE is_deleted=0 AND order_type <> '测试'")
    BigDecimal systemSaleTotal();

    /** 机器清单(库存页列头) */
    @Select("SELECT id AS machineId, machine_name AS machineName FROM yc_vend_machine " +
            "WHERE is_deleted=0 ORDER BY id")
    List<Map<String, Object>> machineCols();

    // ============================== 单品/机器详情(M1-9 只读) ==============================

    /** 单品采购史(采购入库/期初 已过账仓库正向流水,带供应商),时序倒排 */
    @Select("SELECT d.id AS docId, l.biz_time, d.doc_no, d.doc_type, s.supplier_name, " +
            "       l.change_qty AS qty, l.unit_cost, l.amount " +
            "FROM yc_vend_stock_ledger l " +
            "JOIN yc_vend_doc_head d ON d.id = l.doc_id " +
            "LEFT JOIN yc_vend_supplier s ON s.id = d.supplier_id " +
            "WHERE l.product_id=#{productId} AND l.is_deleted=0 AND l.location_type='仓库' " +
            "AND d.doc_type IN ('采购入库','期初') AND l.change_qty > 0 " +
            "ORDER BY l.biz_time DESC, l.id DESC LIMIT #{limit}")
    List<ReportDtos.PurchaseHistRow> purchaseHist(@Param("productId") Long productId,
                                                  @Param("limit") int limit);

    /** 机器货道 + 绑定商品(planogram) */
    @Select("SELECT sl.id AS slotId, sl.slot_no, sl.product_id, sl.capacity, sl.current_qty, sl.slot_status, " +
            "       p.product_name, p.sku_code " +
            "FROM yc_vend_slot sl " +
            "LEFT JOIN yc_vend_product p ON p.id = sl.product_id " +
            "WHERE sl.machine_id=#{machineId} AND sl.is_deleted=0 " +
            "ORDER BY CAST(sl.slot_no AS UNSIGNED), sl.slot_no")
    List<ReportDtos.SlotRow> machineSlots(@Param("machineId") Long machineId);

    /** 机器补货史(该机转移单:出库上架/退库),时序倒排 */
    @Select("SELECT d.id AS docId, d.doc_no, d.doc_type, d.doc_status, d.biz_date AS bizDate, " +
            "       d.doc_source AS sourceType, COUNT(i.id) AS itemCount, COALESCE(SUM(i.qty),0) AS totalQty " +
            "FROM yc_vend_doc_head d " +
            "LEFT JOIN yc_vend_doc_item i ON i.doc_id = d.id AND i.is_deleted=0 " +
            "WHERE d.machine_id=#{machineId} AND d.is_deleted=0 " +
            "AND d.doc_type IN ('出库上架','退库') " +
            "GROUP BY d.id, d.doc_no, d.doc_type, d.doc_status, d.biz_date, d.doc_source " +
            "ORDER BY d.biz_date DESC, d.id DESC LIMIT #{limit}")
    List<ReportDtos.TransferHistRow> machineTransferHist(@Param("machineId") Long machineId,
                                                         @Param("limit") int limit);

    /** 归入该商品共用库存的原口味子商品 */
    @Select("SELECT id, sku_code AS skuCode, product_name AS productName " +
            "FROM yc_vend_product " +
            "WHERE stock_owner_id=#{productId} AND is_deleted=0 " +
            "ORDER BY id")
    List<ReportDtos.SharedMemberRow> sharedStockMembers(@Param("productId") Long productId);

    /** 该商品绑定的全部有效别名 */
    @Select("SELECT alias_code AS aliasCode, alias_name AS aliasName, bind_source AS bindSource " +
            "FROM yc_vend_sku_alias " +
            "WHERE product_id=#{productId} AND is_deleted=0 " +
            "ORDER BY id")
    List<ReportDtos.ProductAliasRow> productAliases(@Param("productId") Long productId);

    /** 该商品全部有效销售行的原始商品名与数量金额(供按合并口味聚合) */
    @Select("SELECT alias_name_raw AS aliasNameRaw, qty, amount_received AS amountReceived, biz_time AS bizTime " +
            "FROM yc_vend_sale_record " +
            "WHERE product_id=#{productId} AND is_deleted=0 AND order_type <> '测试'")
    List<ReportDtos.ProductSaleRawRow> productSaleRawRows(@Param("productId") Long productId);
}
