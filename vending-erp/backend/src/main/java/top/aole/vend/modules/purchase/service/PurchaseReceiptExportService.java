package top.aole.vend.modules.purchase.service;

import lombok.RequiredArgsConstructor;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.DataFormat;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;
import top.aole.vend.common.exception.BizException;
import top.aole.vend.common.util.PurchaseTax;
import top.aole.vend.modules.basedata.domain.entity.Supplier;
import top.aole.vend.modules.basedata.infrastructure.mapper.SupplierMapper;
import top.aole.vend.modules.doc.domain.entity.DocHead;
import top.aole.vend.modules.doc.domain.enums.DocType;
import top.aole.vend.modules.doc.service.DocService;
import top.aole.vend.modules.purchase.mapper.PurchasePriceMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 采购入库单 Excel 导出服务（支持单张导出 + 批量导出）。
 * 单张导出：单据头汇总 + 商品明细（含 3% 税费与含税总额）。
 * 批量导出：Sheet1「入库单汇总」+ Sheet2「全部商品明细」，均带合计行。
 */
@Service
@RequiredArgsConstructor
public class PurchaseReceiptExportService {

    private final DocService docService;
    private final PurchasePriceMapper priceMapper;
    private final SupplierMapper supplierMapper;

    public static class ExportFile {
        private final String fileName;
        private final byte[] bytes;

        public ExportFile(String fileName, byte[] bytes) {
            this.fileName = fileName;
            this.bytes = bytes;
        }

        public String getFileName() {
            return fileName;
        }

        public byte[] getBytes() {
            return bytes;
        }
    }

    /** 单张采购入库单导出 xlsx */
    public ExportFile exportSingle(Long docId) {
        DocHead head = mustGetPurchaseHead(docId);
        List<Map<String, Object>> items = priceMapper.receiptItems(docId);
        String supplierName = resolveSupplierName(head.getSupplierId());

        BigDecimal totalQty = nz(head.getTotalQty());
        BigDecimal totalBase = nz(head.getTotalAmount());
        BigDecimal totalTax = PurchaseTax.taxOf(totalBase);
        BigDecimal totalGross = PurchaseTax.grossOf(totalBase);

        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            Styles st = new Styles(wb);
            Sheet sheet = wb.createSheet("入库明细");
            sheet.createFreezePane(0, 5);

            int r = 0;
            Row title = sheet.createRow(r++);
            title.setHeightInPoints(24);
            textCell(title, 0, "采购入库单 · " + head.getDocNo(), st.title);

            Row meta = sheet.createRow(r++);
            textCell(meta, 0, "入库日期：" + head.getBizDate(), st.meta);
            textCell(meta, 2, "供应商：" + supplierName, st.meta);
            textCell(meta, 4, "状态：" + (head.getDocStatus() == null ? "—" : head.getDocStatus().getLabel()), st.meta);
            textCell(meta, 6, "备注：" + str(head.getRemark()), st.meta);

            Row summary = sheet.createRow(r++);
            textCell(summary, 0, "总数量：" + totalQty.stripTrailingZeros().toPlainString(), st.metaBold);
            textCell(summary, 2, "货款金额：¥" + totalBase.toPlainString(), st.metaBold);
            textCell(summary, 4, "税费(3%)：¥" + totalTax.toPlainString(), st.metaBold);
            textCell(summary, 6, "含税总额：¥" + totalGross.toPlainString(), st.metaBold);

            r++; // 空行分隔

            String[] heads = {"序号", "商品编码", "商品名称", "数量", "进货单价(¥)", "货款金额(¥)", "税费3%(¥)", "含税金额(¥)", "备注"};
            Row header = sheet.createRow(r++);
            header.setHeightInPoints(22);
            for (int i = 0; i < heads.length; i++) {
                textCell(header, i, heads[i], st.header);
            }

            int idx = 1;
            for (Map<String, Object> item : items) {
                Row row = sheet.createRow(r++);
                BigDecimal qty = PurchaseTax.toDecimal(item.get("qty"));
                BigDecimal unitPrice = PurchaseTax.toDecimal(item.get("unitPrice"));
                BigDecimal amt = PurchaseTax.toDecimal(item.get("amount"));
                BigDecimal tax = PurchaseTax.taxOf(amt);
                BigDecimal gross = PurchaseTax.grossOf(amt);

                numCell(row, 0, idx++, st.intCell);
                textCell(row, 1, str(item.get("skuCode")), st.text);
                textCell(row, 2, str(item.get("productName")), st.text);
                numCell(row, 3, qty.doubleValue(), st.qty);
                numCell(row, 4, unitPrice.doubleValue(), st.price);
                numCell(row, 5, amt.doubleValue(), st.money);
                numCell(row, 6, tax.doubleValue(), st.money);
                numCell(row, 7, gross.doubleValue(), st.money);
                textCell(row, 8, str(item.get("remark")), st.text);
            }

            Row totalRow = sheet.createRow(r);
            totalRow.setHeightInPoints(21);
            textCell(totalRow, 0, "合计", st.totalText);
            textCell(totalRow, 1, "", st.totalText);
            textCell(totalRow, 2, "共 " + items.size() + " 个品项", st.totalText);
            numCell(totalRow, 3, totalQty.doubleValue(), st.totalQty);
            textCell(totalRow, 4, "", st.totalText);
            numCell(totalRow, 5, totalBase.doubleValue(), st.totalMoney);
            numCell(totalRow, 6, totalTax.doubleValue(), st.totalMoney);
            numCell(totalRow, 7, totalGross.doubleValue(), st.totalMoney);
            textCell(totalRow, 8, "", st.totalText);

            setWidths(sheet, new int[]{8, 16, 34, 12, 14, 15, 14, 15, 24});
            wb.write(bos);
            return new ExportFile("采购入库单-" + head.getDocNo() + ".xlsx", bos.toByteArray());
        } catch (IOException e) {
            throw new BizException("采购入库单导出失败:" + e.getMessage());
        }
    }

    /** 批量导出多张采购入库单 xlsx（Sheet1 汇总 + Sheet2 全部商品明细） */
    public ExportFile exportBatch(List<Long> requestedIds) {
        List<DocHead> heads = resolveBatchHeads(requestedIds);
        if (heads.isEmpty()) {
            throw new BizException("没有可导出的采购入库单");
        }
        Map<Long, String> supplierNames = loadSupplierNames();

        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            Styles st = new Styles(wb);

            // -------- Sheet 1: 入库单汇总 --------
            Sheet s1 = wb.createSheet("入库单汇总");
            s1.createFreezePane(0, 2);
            Row t1 = s1.createRow(0);
            t1.setHeightInPoints(24);
            textCell(t1, 0, "采购入库单汇总（共 " + heads.size() + " 张，含 3% 统一税费）", st.title);

            String[] h1 = {"单号", "入库日期", "供应商", "品项数", "数量", "货款金额(¥)", "税费3%(¥)", "含税总额(¥)", "状态", "备注"};
            Row hr1 = s1.createRow(1);
            hr1.setHeightInPoints(22);
            for (int i = 0; i < h1.length; i++) {
                textCell(hr1, i, h1[i], st.header);
            }

            // -------- Sheet 2: 全部商品明细 --------
            Sheet s2 = wb.createSheet("全部商品明细");
            s2.createFreezePane(0, 2);
            Row t2 = s2.createRow(0);
            t2.setHeightInPoints(24);
            textCell(t2, 0, "采购入库商品明细（共 " + heads.size() + " 张单据）", st.title);

            String[] h2 = {"单号", "入库日期", "供应商", "状态", "商品编码", "商品名称", "数量", "进货单价(¥)", "货款金额(¥)", "税费3%(¥)", "含税金额(¥)", "行备注"};
            Row hr2 = s2.createRow(1);
            hr2.setHeightInPoints(22);
            for (int i = 0; i < h2.length; i++) {
                textCell(hr2, i, h2[i], st.header);
            }

            int r1 = 2;
            int r2 = 2;
            int sumItemCount = 0;
            BigDecimal sumQty = BigDecimal.ZERO;
            BigDecimal sumBase = BigDecimal.ZERO;
            BigDecimal sumTax = BigDecimal.ZERO;
            BigDecimal sumGross = BigDecimal.ZERO;

            BigDecimal detailQty = BigDecimal.ZERO;
            BigDecimal detailBase = BigDecimal.ZERO;
            BigDecimal detailTax = BigDecimal.ZERO;
            BigDecimal detailGross = BigDecimal.ZERO;

            for (DocHead head : heads) {
                List<Map<String, Object>> items = priceMapper.receiptItems(head.getId());
                String supplierName = head.getSupplierId() == null ? "—"
                        : supplierNames.getOrDefault(head.getSupplierId(), "供应商#" + head.getSupplierId());
                String status = head.getDocStatus() == null ? "—" : head.getDocStatus().getLabel();
                BigDecimal qty = nz(head.getTotalQty());
                BigDecimal base = nz(head.getTotalAmount());
                BigDecimal tax = PurchaseTax.taxOf(base);
                BigDecimal gross = PurchaseTax.grossOf(base);

                Row row1 = s1.createRow(r1++);
                textCell(row1, 0, head.getDocNo(), st.text);
                textCell(row1, 1, String.valueOf(head.getBizDate()), st.text);
                textCell(row1, 2, supplierName, st.text);
                numCell(row1, 3, items.size(), st.intCell);
                numCell(row1, 4, qty.doubleValue(), st.qty);
                numCell(row1, 5, base.doubleValue(), st.money);
                numCell(row1, 6, tax.doubleValue(), st.money);
                numCell(row1, 7, gross.doubleValue(), st.money);
                textCell(row1, 8, status, st.text);
                textCell(row1, 9, str(head.getRemark()), st.text);

                sumItemCount += items.size();
                sumQty = sumQty.add(qty);
                sumBase = sumBase.add(base);
                sumTax = sumTax.add(tax);
                sumGross = sumGross.add(gross);

                for (Map<String, Object> item : items) {
                    BigDecimal iQty = PurchaseTax.toDecimal(item.get("qty"));
                    BigDecimal iPrice = PurchaseTax.toDecimal(item.get("unitPrice"));
                    BigDecimal iAmt = PurchaseTax.toDecimal(item.get("amount"));
                    BigDecimal iTax = PurchaseTax.taxOf(iAmt);
                    BigDecimal iGross = PurchaseTax.grossOf(iAmt);

                    Row row2 = s2.createRow(r2++);
                    textCell(row2, 0, head.getDocNo(), st.text);
                    textCell(row2, 1, String.valueOf(head.getBizDate()), st.text);
                    textCell(row2, 2, supplierName, st.text);
                    textCell(row2, 3, status, st.text);
                    textCell(row2, 4, str(item.get("skuCode")), st.text);
                    textCell(row2, 5, str(item.get("productName")), st.text);
                    numCell(row2, 6, iQty.doubleValue(), st.qty);
                    numCell(row2, 7, iPrice.doubleValue(), st.price);
                    numCell(row2, 8, iAmt.doubleValue(), st.money);
                    numCell(row2, 9, iTax.doubleValue(), st.money);
                    numCell(row2, 10, iGross.doubleValue(), st.money);
                    textCell(row2, 11, str(item.get("remark")), st.text);

                    detailQty = detailQty.add(iQty);
                    detailBase = detailBase.add(iAmt);
                    detailTax = detailTax.add(iTax);
                    detailGross = detailGross.add(iGross);
                }
            }

            // Sheet1 合计行
            Row total1 = s1.createRow(r1);
            total1.setHeightInPoints(21);
            textCell(total1, 0, "合计", st.totalText);
            textCell(total1, 1, "", st.totalText);
            textCell(total1, 2, "共 " + heads.size() + " 张单据", st.totalText);
            numCell(total1, 3, sumItemCount, st.totalInt);
            numCell(total1, 4, sumQty.doubleValue(), st.totalQty);
            numCell(total1, 5, sumBase.doubleValue(), st.totalMoney);
            numCell(total1, 6, sumTax.doubleValue(), st.totalMoney);
            numCell(total1, 7, sumGross.doubleValue(), st.totalMoney);
            textCell(total1, 8, "", st.totalText);
            textCell(total1, 9, "", st.totalText);

            // Sheet2 合计行
            Row total2 = s2.createRow(r2);
            total2.setHeightInPoints(21);
            textCell(total2, 0, "合计", st.totalText);
            textCell(total2, 1, "", st.totalText);
            textCell(total2, 2, "", st.totalText);
            textCell(total2, 3, "", st.totalText);
            textCell(total2, 4, "", st.totalText);
            textCell(total2, 5, "共 " + (r2 - 2) + " 行明细", st.totalText);
            numCell(total2, 6, detailQty.doubleValue(), st.totalQty);
            textCell(total2, 7, "", st.totalText);
            numCell(total2, 8, detailBase.doubleValue(), st.totalMoney);
            numCell(total2, 9, detailTax.doubleValue(), st.totalMoney);
            numCell(total2, 10, detailGross.doubleValue(), st.totalMoney);
            textCell(total2, 11, "", st.totalText);

            setWidths(s1, new int[]{20, 14, 14, 10, 12, 15, 14, 15, 12, 32});
            setWidths(s2, new int[]{20, 14, 14, 10, 16, 32, 11, 14, 15, 14, 15, 24});

            wb.write(bos);
            return new ExportFile("采购入库批量导出-" + java.time.LocalDate.now() + ".xlsx", bos.toByteArray());
        } catch (IOException e) {
            throw new BizException("采购入库批量导出失败:" + e.getMessage());
        }
    }

    private List<DocHead> resolveBatchHeads(List<Long> requestedIds) {
        List<Long> ids = new ArrayList<>();
        if (requestedIds != null && !requestedIds.isEmpty()) {
            Set<Long> unique = new LinkedHashSet<>();
            for (Long id : requestedIds) {
                if (id != null) {
                    unique.add(id);
                }
            }
            ids.addAll(unique);
        } else {
            for (Map<String, Object> row : priceMapper.receiptList()) {
                String status = str(row.get("docStatus"));
                if ("已作废".equals(status) || "已红冲".equals(status)) {
                    continue;
                }
                Object idVal = row.get("id");
                if (idVal instanceof Number) {
                    ids.add(((Number) idVal).longValue());
                }
            }
        }
        List<DocHead> out = new ArrayList<>();
        for (Long id : ids) {
            out.add(mustGetPurchaseHead(id));
        }
        return out;
    }

    private DocHead mustGetPurchaseHead(Long docId) {
        DocHead head = docService.getDoc(docId).getHead();
        if (head.getDocType() != DocType.PURCHASE_IN) {
            throw new BizException("单据[" + head.getDocNo() + "]不是采购入库单");
        }
        return head;
    }

    private String resolveSupplierName(Long supplierId) {
        if (supplierId == null) {
            return "—";
        }
        Supplier s = supplierMapper.selectById(supplierId);
        return s == null ? "供应商#" + supplierId : s.getSupplierName();
    }

    private Map<Long, String> loadSupplierNames() {
        Map<Long, String> map = new HashMap<>();
        for (Supplier s : supplierMapper.selectList(null)) {
            if (s.getId() != null) {
                map.put(s.getId(), s.getSupplierName());
            }
        }
        return map;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static void textCell(Row row, int col, String value, CellStyle style) {
        Cell cell = row.createCell(col);
        cell.setCellValue(value == null ? "" : value);
        cell.setCellStyle(style);
    }

    private static void numCell(Row row, int col, double value, CellStyle style) {
        Cell cell = row.createCell(col);
        cell.setCellValue(value);
        cell.setCellStyle(style);
    }

    private static void setWidths(Sheet sheet, int[] chars) {
        for (int i = 0; i < chars.length; i++) {
            sheet.setColumnWidth(i, chars[i] * 256);
        }
    }

    private static final class Styles {
        final CellStyle title;
        final CellStyle meta;
        final CellStyle metaBold;
        final CellStyle header;
        final CellStyle text;
        final CellStyle intCell;
        final CellStyle qty;
        final CellStyle price;
        final CellStyle money;
        final CellStyle totalText;
        final CellStyle totalInt;
        final CellStyle totalQty;
        final CellStyle totalMoney;

        Styles(XSSFWorkbook wb) {
            DataFormat fmt = wb.createDataFormat();

            Font titleFont = wb.createFont();
            titleFont.setBold(true);
            titleFont.setFontHeightInPoints((short) 13);
            title = wb.createCellStyle();
            title.setFont(titleFont);
            title.setVerticalAlignment(VerticalAlignment.CENTER);

            meta = wb.createCellStyle();
            meta.setVerticalAlignment(VerticalAlignment.CENTER);

            Font boldFont = wb.createFont();
            boldFont.setBold(true);
            metaBold = wb.createCellStyle();
            metaBold.setFont(boldFont);
            metaBold.setVerticalAlignment(VerticalAlignment.CENTER);

            header = wb.createCellStyle();
            header.setFont(boldFont);
            header.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
            header.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            header.setAlignment(HorizontalAlignment.CENTER);
            header.setVerticalAlignment(VerticalAlignment.CENTER);
            applyBorders(header);

            text = baseBordered(wb, false, null);
            intCell = baseBordered(wb, false, fmt.getFormat("#,##0"));
            intCell.setAlignment(HorizontalAlignment.RIGHT);
            qty = baseBordered(wb, false, fmt.getFormat("#,##0.###"));
            qty.setAlignment(HorizontalAlignment.RIGHT);
            price = baseBordered(wb, false, fmt.getFormat("#,##0.00##"));
            price.setAlignment(HorizontalAlignment.RIGHT);
            money = baseBordered(wb, false, fmt.getFormat("#,##0.00"));
            money.setAlignment(HorizontalAlignment.RIGHT);

            totalText = totalStyle(wb, boldFont, null);
            totalInt = totalStyle(wb, boldFont, fmt.getFormat("#,##0"));
            totalInt.setAlignment(HorizontalAlignment.RIGHT);
            totalQty = totalStyle(wb, boldFont, fmt.getFormat("#,##0.###"));
            totalQty.setAlignment(HorizontalAlignment.RIGHT);
            totalMoney = totalStyle(wb, boldFont, fmt.getFormat("#,##0.00"));
            totalMoney.setAlignment(HorizontalAlignment.RIGHT);
        }

        private CellStyle baseBordered(XSSFWorkbook wb, boolean bold, Short dataFormat) {
            CellStyle s = wb.createCellStyle();
            s.setVerticalAlignment(VerticalAlignment.CENTER);
            if (dataFormat != null) {
                s.setDataFormat(dataFormat);
            }
            applyBorders(s);
            return s;
        }

        private CellStyle totalStyle(XSSFWorkbook wb, Font boldFont, Short dataFormat) {
            CellStyle s = wb.createCellStyle();
            s.setFont(boldFont);
            s.setFillForegroundColor(IndexedColors.LIGHT_GREEN.getIndex());
            s.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            s.setVerticalAlignment(VerticalAlignment.CENTER);
            if (dataFormat != null) {
                s.setDataFormat(dataFormat);
            }
            applyBorders(s);
            return s;
        }

        private static void applyBorders(CellStyle s) {
            s.setBorderTop(BorderStyle.THIN);
            s.setBorderBottom(BorderStyle.THIN);
            s.setBorderLeft(BorderStyle.THIN);
            s.setBorderRight(BorderStyle.THIN);
        }
    }
}
