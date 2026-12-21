package top.aole.vend.modules.purchase.service;

import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import top.aole.vend.common.exception.BizException;
import top.aole.vend.common.util.PurchaseTax;
import top.aole.vend.modules.basedata.application.OpLogService;
import top.aole.vend.modules.basedata.domain.entity.Supplier;
import top.aole.vend.modules.basedata.infrastructure.mapper.SupplierMapper;
import top.aole.vend.modules.doc.domain.entity.DocHead;
import top.aole.vend.modules.doc.domain.enums.DocStatus;
import top.aole.vend.modules.doc.domain.enums.DocType;
import top.aole.vend.modules.doc.service.DocService;
import top.aole.vend.modules.period.service.PeriodLockService;
import top.aole.vend.modules.settle.domain.entity.SettleBill;
import top.aole.vend.modules.settle.service.SettleBillService;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 采购入库单恢复服务：支持一键恢复「已红冲」或「已作废」的采购入库单，并自动调整库存结存与应付结算单。
 *
 * <ul>
 *   <li>已红冲：撤销对应红冲单（逻辑删除其单据头/明细/负向库存流水），把原入库单恢复为「已确认」、
 *       恢复/补齐含 3% 税额的待确认应付结算单，并按业务时间顺序重算受影响商品的库存流水结存；
 *       避免跨月红冲+重录造成上月重复入库、本月大额负入库。</li>
 *   <li>已作废：若未过账过库存，恢复为草稿后走正常确认过账流程，自动入账库存与生成结算单。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class PurchaseReceiptRestoreService {

    private static final String TENANT = "000000";
    private static final DateTimeFormatter PERIOD = DateTimeFormatter.ofPattern("yyyy-MM");

    private final JdbcTemplate jdbc;
    private final DocService docService;
    private final PurchaseReceiptService receiptService;
    private final PeriodLockService periodLockService;
    private final SettleBillService settleBillService;
    private final SupplierMapper supplierMapper;
    private final OpLogService opLogService;

    @Data
    public static class RestoreResult {
        private Long docId;
        private String docNo;
        private String fromStatus;
        private String toStatus = "已确认";
        private List<String> removedRedDocs = new ArrayList<>();
        private int adjustedProducts;
        private String settleNote;
        private BigDecimal totalQty;
        private BigDecimal totalAmount;
        private BigDecimal taxAmount;
        private BigDecimal taxIncludedAmount;
    }

    @Transactional(rollbackFor = Exception.class)
    public RestoreResult restore(Long docId, Long userId, String operator) {
        DocHead origin = docService.getDoc(docId).getHead();
        if (origin.getDocType() != DocType.PURCHASE_IN) {
            throw new BizException("单据[" + origin.getDocNo() + "]不是采购入库单，无法使用入库恢复");
        }
        DocStatus from = origin.getDocStatus();
        if (from == DocStatus.RED_FLUSHED) {
            return restoreRedFlushed(origin, userId, operator);
        }
        if (from == DocStatus.VOID) {
            return restoreVoided(origin, userId, operator);
        }
        throw new BizException("单据[" + origin.getDocNo() + "]当前状态为[" + from.getLabel() + "]，无需恢复");
    }

    /** 恢复已红冲的采购入库单：撤销对应红冲单 + 恢复原单 + 恢复结算单 + 重算受影响商品流水结存 */
    private RestoreResult restoreRedFlushed(DocHead origin, Long userId, String operator) {
        Long docId = origin.getId();
        String originPeriod = origin.getBookPeriod() != null
                ? origin.getBookPeriod()
                : origin.getBizDate().format(PERIOD);
        periodLockService.assertPeriodOperable(originPeriod, "恢复采购入库", false, null);

        // 查找指向原单且未删除的红冲单
        List<Map<String, Object>> redDocs = jdbc.queryForList(
                "SELECT id, doc_no, book_period FROM yc_vend_doc_head " +
                        "WHERE tenant_id=? AND doc_type='红冲' AND red_flush_of=? AND is_deleted=0 ORDER BY id",
                TENANT, docId);
        for (Map<String, Object> rd : redDocs) {
            String rp = rd.get("book_period") == null ? null : String.valueOf(rd.get("book_period"));
            if (rp != null && !rp.trim().isEmpty()) {
                periodLockService.assertPeriodOperable(rp, "撤销红冲单", false, null);
            }
            Long redDocId = ((Number) rd.get("id")).longValue();
            // 如果已付款采购单红冲时生成了红字结算单，拒绝自动恢复，防止应付双算
            Integer redBillCnt = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM yc_vend_settle_bill " +
                            "WHERE tenant_id=? AND source_doc_id=? AND direction='红字' AND is_deleted=0",
                    Integer.class, TENANT, redDocId);
            if (redBillCnt != null && redBillCnt > 0) {
                throw new BizException(String.format(
                        "单据[%s]的红冲单[%s]已产生红字应付结算单（说明原单曾有付款记录），请先核对往来账再手动补录",
                        origin.getDocNo(), rd.get("doc_no")));
            }
        }

        // 收集受影响商品（原单明细 + 原单/红冲单库存流水）
        Set<Long> productIds = new LinkedHashSet<>();
        collectProductIds(productIds,
                "SELECT DISTINCT product_id FROM yc_vend_doc_item WHERE tenant_id=? AND doc_id=? AND is_deleted=0",
                docId);
        collectProductIds(productIds,
                "SELECT DISTINCT product_id FROM yc_vend_stock_ledger WHERE tenant_id=? AND doc_id=? AND is_deleted=0",
                docId);

        List<String> removedRedDocs = new ArrayList<>();
        for (Map<String, Object> rd : redDocs) {
            Long redDocId = ((Number) rd.get("id")).longValue();
            String redDocNo = String.valueOf(rd.get("doc_no"));
            collectProductIds(productIds,
                    "SELECT DISTINCT product_id FROM yc_vend_stock_ledger WHERE tenant_id=? AND doc_id=? AND is_deleted=0",
                    redDocId);
            // 逻辑删除红冲单的流水、明细与单据头，消除跨月负入库并保留审计日志
            jdbc.update("UPDATE yc_vend_stock_ledger SET is_deleted=1, update_user=? WHERE tenant_id=? AND doc_id=? AND is_deleted=0",
                    userId, TENANT, redDocId);
            jdbc.update("UPDATE yc_vend_doc_item SET is_deleted=1, update_user=? WHERE tenant_id=? AND doc_id=? AND is_deleted=0",
                    userId, TENANT, redDocId);
            jdbc.update("UPDATE yc_vend_doc_head SET is_deleted=1, update_user=? WHERE tenant_id=? AND id=? AND is_deleted=0",
                    userId, TENANT, redDocId);
            removedRedDocs.add(redDocNo);
        }

        // 防御性校验：确认原单自身仍有有效库存流水，避免变成无流水空单
        Integer originLedgerCnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM yc_vend_stock_ledger WHERE tenant_id=? AND doc_id=? AND is_deleted=0",
                Integer.class, TENANT, docId);
        if (originLedgerCnt == null || originLedgerCnt == 0) {
            throw new BizException(String.format("单据[%s]缺少原始库存流水，无法直接撤销红冲，请改用重新录单", origin.getDocNo()));
        }

        // 原单恢复为「已确认」
        int updated = jdbc.update(
                "UPDATE yc_vend_doc_head SET doc_status='已确认', update_user=? " +
                        "WHERE tenant_id=? AND id=? AND doc_status='已红冲' AND is_deleted=0",
                userId, TENANT, docId);
        if (updated != 1) {
            throw new BizException("单据[" + origin.getDocNo() + "]状态已变化，请刷新列表后重试");
        }

        // 恢复/补齐应付结算单（按统一 3% 含税总额）
        String settleNote = restoreSettleBill(origin, userId);

        // 重算所有受影响商品的仓库/机器流水顺序结存
        for (Long productId : productIds) {
            recomputeLedgerBalances(productId);
        }

        Map<String, Object> after = new LinkedHashMap<>();
        after.put("docNo", origin.getDocNo());
        after.put("removedRedDocs", removedRedDocs);
        after.put("adjustedProducts", productIds.size());
        after.put("settleNote", settleNote);
        opLogService.record(operator, "恢复已红冲采购入库单", "doc_head", docId,
                Collections.singletonMap("docStatus", "已红冲"), after);

        return buildResult(origin, "已红冲", removedRedDocs, productIds.size(), settleNote);
    }

    /** 恢复已作废的采购入库单：转回草稿并走正常确认过账流程 */
    private RestoreResult restoreVoided(DocHead origin, Long userId, String operator) {
        Long docId = origin.getId();
        Integer itemCnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM yc_vend_doc_item WHERE tenant_id=? AND doc_id=? AND is_deleted=0",
                Integer.class, TENANT, docId);
        if (itemCnt == null || itemCnt == 0) {
            throw new BizException("单据[" + origin.getDocNo() + "]没有商品明细，无法恢复入库");
        }
        String bizPeriod = origin.getBizDate().format(PERIOD);
        periodLockService.assertPeriodOperable(bizPeriod, "恢复采购入库", false, null);

        Set<Long> productIds = new LinkedHashSet<>();
        collectProductIds(productIds,
                "SELECT DISTINCT product_id FROM yc_vend_doc_item WHERE tenant_id=? AND doc_id=? AND is_deleted=0",
                docId);

        int updated = jdbc.update(
                "UPDATE yc_vend_doc_head SET doc_status='草稿', update_user=? " +
                        "WHERE tenant_id=? AND id=? AND doc_status='已作废' AND is_deleted=0",
                userId, TENANT, docId);
        if (updated != 1) {
            throw new BizException("单据[" + origin.getDocNo() + "]状态已变化，请刷新列表后重试");
        }

        // 走标准确认入库：写库存流水、更新价格本、自动生成含 3% 税额的结算单
        receiptService.confirm(docId, userId);

        for (Long productId : productIds) {
            recomputeLedgerBalances(productId);
        }

        String settleNote = origin.getSupplierId() == null ? "无供应商，未生成结算单" : "已按含 3% 税额重新生成待确认结算单";
        opLogService.record(operator, "恢复已作废采购入库单", "doc_head", docId,
                Collections.singletonMap("docStatus", "已作废"),
                Collections.singletonMap("docStatus", "已确认"));

        return buildResult(origin, "已作废", Collections.emptyList(), productIds.size(), settleNote);
    }

    private String restoreSettleBill(DocHead origin, Long userId) {
        if (origin.getSupplierId() == null) {
            return "无供应商，无需恢复结算单";
        }
        BigDecimal grossAmount = PurchaseTax.grossOf(origin.getTotalAmount());
        List<Map<String, Object>> bills = jdbc.queryForList(
                "SELECT id, bill_no, bill_status FROM yc_vend_settle_bill " +
                        "WHERE tenant_id=? AND source_doc_id=? AND direction='正常' AND is_deleted=0 ORDER BY id DESC",
                TENANT, origin.getId());
        for (Map<String, Object> b : bills) {
            if (!SettleBill.ST_VOID.equals(String.valueOf(b.get("bill_status")))) {
                return "原结算单[" + b.get("bill_no") + "]已处于有效状态";
            }
        }
        if (!bills.isEmpty()) {
            Map<String, Object> latestVoid = bills.get(0);
            Long billId = ((Number) latestVoid.get("id")).longValue();
            String billNo = String.valueOf(latestVoid.get("bill_no"));
            jdbc.update(
                    "UPDATE yc_vend_settle_bill SET bill_status=?, amount_due=?, deduction_amount=0, " +
                            "amount_actual=?, diff_note=?, update_user=? WHERE tenant_id=? AND id=?",
                    SettleBill.ST_PENDING_CONFIRM, grossAmount, grossAmount,
                    "随采购入库单[" + origin.getDocNo() + "]恢复（含3%税）", userId, TENANT, billId);
            return "已恢复结算单[" + billNo + "]（含税 ¥" + grossAmount.toPlainString() + "）";
        }
        LocalDate dueDate = dueDateOf(origin.getSupplierId(), origin.getBizDate());
        SettleBill created = settleBillService.createFromPurchase(origin, grossAmount, dueDate);
        return "已补建结算单[" + created.getBillNo() + "]（含税 ¥" + grossAmount.toPlainString() + "）";
    }

    private LocalDate dueDateOf(Long supplierId, LocalDate bizDate) {
        Supplier supplier = supplierMapper.selectById(supplierId);
        if (supplier != null && "月结".equals(supplier.getSettleMethod())
                && supplier.getAccountDays() != null && supplier.getAccountDays() > 0) {
            return bizDate.plusDays(supplier.getAccountDays());
        }
        return bizDate;
    }

    private void collectProductIds(Set<Long> out, String sql, Long docId) {
        List<Long> ids = jdbc.queryForList(sql, Long.class, TENANT, docId);
        for (Long id : ids) {
            if (id != null) {
                out.add(id);
            }
        }
    }

    private void recomputeLedgerBalances(Long productId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, location_type, machine_id, change_qty FROM yc_vend_stock_ledger " +
                        "WHERE tenant_id=? AND product_id=? AND is_deleted=0 ORDER BY biz_time ASC, id ASC",
                TENANT, productId);
        Map<String, BigDecimal> running = new HashMap<>();
        for (Map<String, Object> row : rows) {
            String loc = String.valueOf(row.get("location_type"));
            Object mid = row.get("machine_id");
            String key = loc + "#" + (mid == null ? "0" : String.valueOf(mid));
            BigDecimal qty = PurchaseTax.toDecimal(row.get("change_qty"));
            BigDecimal bal = running.getOrDefault(key, BigDecimal.ZERO).add(qty);
            running.put(key, bal);
            jdbc.update("UPDATE yc_vend_stock_ledger SET balance_qty=? WHERE tenant_id=? AND id=?",
                    bal, TENANT, row.get("id"));
        }
    }

    private RestoreResult buildResult(DocHead origin, String fromStatus, List<String> removedRedDocs,
                                      int adjustedProducts, String settleNote) {
        BigDecimal base = origin.getTotalAmount() == null ? BigDecimal.ZERO : origin.getTotalAmount();
        RestoreResult r = new RestoreResult();
        r.setDocId(origin.getId());
        r.setDocNo(origin.getDocNo());
        r.setFromStatus(fromStatus);
        r.setRemovedRedDocs(removedRedDocs);
        r.setAdjustedProducts(adjustedProducts);
        r.setSettleNote(settleNote);
        r.setTotalQty(origin.getTotalQty() == null ? BigDecimal.ZERO : origin.getTotalQty());
        r.setTotalAmount(base);
        r.setTaxAmount(PurchaseTax.taxOf(base));
        r.setTaxIncludedAmount(PurchaseTax.grossOf(base));
        return r;
    }
}
