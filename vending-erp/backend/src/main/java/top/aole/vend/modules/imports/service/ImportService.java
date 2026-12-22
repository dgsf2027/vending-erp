package top.aole.vend.modules.imports.service;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.IdUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import top.aole.vend.common.exception.BizException;
import top.aole.vend.modules.basedata.application.AliasService;
import top.aole.vend.modules.basedata.application.OpLogService;
import top.aole.vend.modules.basedata.domain.entity.Machine;
import top.aole.vend.modules.basedata.domain.entity.PriceLog;
import top.aole.vend.modules.basedata.domain.entity.Product;
import top.aole.vend.modules.basedata.infrastructure.mapper.MachineMapper;
import top.aole.vend.modules.basedata.infrastructure.mapper.PriceLogMapper;
import top.aole.vend.modules.basedata.infrastructure.mapper.ProductMapper;
import top.aole.vend.modules.basedata.interfaces.dto.Dtos;
import top.aole.vend.modules.doc.domain.entity.DocHead;
import top.aole.vend.modules.doc.domain.enums.DocStatus;
import top.aole.vend.modules.doc.domain.enums.DocType;
import top.aole.vend.modules.doc.dto.DocCreateReq;
import top.aole.vend.modules.doc.dto.DocItemReq;
import top.aole.vend.modules.doc.mapper.DocHeadMapper;
import top.aole.vend.modules.doc.service.DocService;
import top.aole.vend.modules.imports.dto.ImportDtos;
import top.aole.vend.modules.imports.dto.ImportDtos.ColumnCheck;
import top.aole.vend.modules.imports.dto.ImportDtos.CommitResp;
import top.aole.vend.modules.imports.dto.ImportDtos.NegativeStock;
import top.aole.vend.modules.imports.dto.ImportDtos.PreviewResp;
import top.aole.vend.modules.imports.dto.ImportDtos.PriceChange;
import top.aole.vend.modules.imports.dto.ImportDtos.PriceConfirmReq;
import top.aole.vend.modules.imports.dto.ImportDtos.ReprocessResp;
import top.aole.vend.modules.imports.dto.ImportDtos.RollbackResp;
import top.aole.vend.modules.imports.domain.entity.ImportBatch;
import top.aole.vend.modules.settle.service.SettleBillService;
import top.aole.vend.modules.imports.domain.entity.ImportError;
import top.aole.vend.modules.imports.mapper.ImportBatchMapper;
import top.aole.vend.modules.imports.mapper.ImportErrorMapper;
import top.aole.vend.modules.imports.mapper.ImportQueryMapper;
import top.aole.vend.modules.imports.parser.ExcelParser;
import top.aole.vend.modules.imports.parser.ParsedSheet;
import top.aole.vend.modules.prekit.service.PrekitService;
import top.aole.vend.modules.stock.domain.entity.SaleRecord;
import top.aole.vend.modules.stock.domain.entity.StockLedger;
import top.aole.vend.modules.stock.domain.entity.MachineStockSnapshot;
import top.aole.vend.modules.stock.mapper.MachineStockSnapshotMapper;
import top.aole.vend.modules.stock.mapper.SaleRecordMapper;
import top.aole.vend.modules.stock.mapper.StockLedgerMapper;
import top.aole.vend.modules.stock.service.StockService;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 导入中心(M1-3):全系统数据入口,三通道两步式(上传预览 → 确认入账)。
 *
 * 通道1 出货明细 → sale_record(订单号+订单类型去重,重复导入零副作用);
 * 通道2 系统补货记录 → 出库上架/退库转移单(转移单唯一生产者=本通道,P0-4);
 * 通道3 商品列表 → sku_alias 初始化/增量(编号+条码绑,条码挂 SKU)。
 *
 * 通用机制:import_batch 批次落档 + 原始文件归档;行错进 import_error;整批可回滚;
 * 待绑定行(product_id=NULL)绑定后可"重处理"回补;改价侦测待确认清单。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ImportService {
    private final top.aole.vend.modules.basedata.application.ProductCodeService productCodes;

    /** 导入操作系统用户占位(SSO 接入后换真实 userId) */
    public static final Long IMPORT_USER = 1L;

    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter PERIOD = DateTimeFormatter.ofPattern("yyyy-MM");

    // ---- 通道列规格(表头名,与 fanmaiji 导出 / sprint0 数据字典对齐) ----
    private static final String[][] SALE_COLS = {
            {"订单号", "1"}, {"商品名称", "1"}, {"出货数量", "1"}, {"商品金额(元)", "1"},
            {"设备ID", "1"}, {"订单类型", "1"}, {"出货时间", "1"},
            {"商品条形码", "0"}, {"货道号", "0"}, {"支付方式", "0"}, {"设备名称", "0"}};
    private static final String[][] REPLENISH_COLS = {
            {"设备ID", "1"}, {"商品名称", "1"}, {"本次补货数", "1"}, {"补货时间", "1"},
            {"货道号", "0"}, {"商品条形码", "0"}, {"商品价格", "0"},
            {"补货前库存", "0"}, {"补货后库存", "0"}, {"补货人", "0"}};
    private static final String[][] PRODUCT_LIST_COLS = {
            {"商品编号", "1"}, {"商品名称", "1"},
            {"商品条形码", "0"}, {"售价", "0"}, {"商品分类", "0"}};

    private final ExcelParser excelParser;
    private final AliasMatcher aliasMatcher;
    private final SalesProductService salesProducts;
    private final AliasService aliasService;
    private final DocService docService;
    private final StockService stockService;
    private final SettleBillService settleBillService;
    private final OpLogService opLogService;
    /** M2-3:通道2导入完成后核销 Pre-kit 配货单(afterImport 钩子唯一挂点) */
    private final PrekitService prekitService;

    private final ImportBatchMapper batchMapper;
    private final ImportErrorMapper errorMapper;
    private final ImportQueryMapper queryMapper;
    private final SaleRecordMapper saleRecordMapper;
    private final MachineMapper machineMapper;
    private final ProductMapper productMapper;
    private final PriceLogMapper priceLogMapper;
    private final DocHeadMapper docHeadMapper;
    private final StockLedgerMapper stockLedgerMapper;
    private final MachineStockSnapshotMapper snapshotMapper;

    /** 归档根目录(默认 backend 同级 ../storage/imports;测试用 target 下临时目录) */
    @Value("${vend.import.storage-dir:../storage/imports}")
    private String storageDir;

    /** 两步式第①步的暂存登记(重启即失效,失效后重新上传即可) */
    private final Map<String, PendingUpload> pendingUploads = new ConcurrentHashMap<>();

    @Data
    static class PendingUpload {
        private String fileType;
        private String fileName;
        private String tmpPath;
        /** 导入自愈:期望列名 → 文件实际表头(厂家改模板后的重映射);空=不重映射 */
        private Map<String, String> columnMap;
    }

    /** 导入自愈上下文:给 ImportFixService 猜映射用(不暴露内部暂存结构) */
    @Data
    public static class FixContext {
        private String fileType;
        private String[][] spec;
        private List<String> headers;
        private List<Map<String, String>> sampleRows;
        private List<String> missingExpected;
    }

    // ============================== 第①步:上传解析预览 ==============================

    public PreviewResp upload(String fileType, String fileName, byte[] content) {
        String[][] spec = specOf(fileType);
        ParsedSheet sheet = parseUpload(fileType, content);
        boolean yuanqi = ImportBatch.TYPE_SALE.equals(fileType) && SalesSheetNormalizer.isYuanqi(sheet);
        List<String> sourceHeaders = new ArrayList<>(sheet.getHeaders());
        List<Map<String, String>> allSourceRows = ImportBatch.TYPE_SALE.equals(fileType) ? snapshotCells(sheet) : null;
        normalizeReplenishHeaders(fileType, sheet);

        PreviewResp resp = new PreviewResp();
        resp.setFileName(fileName);
        resp.setFileType(fileType);
        fillPreview(spec, sheet, resp);
        if (ImportBatch.TYPE_SALE.equals(fileType)) {
            resp.setSourceHeaders(sourceHeaders);
            fillSalesPreview(sheet, allSourceRows, resp, yuanqi);
        }

        // 暂存原始文件,等第②步确认
        String token = IdUtil.fastSimpleUUID();
        File tmp = new File(storageDir, "tmp/" + token + excelSuffix(fileName));
        FileUtil.writeBytes(content, tmp);
        PendingUpload pending = new PendingUpload();
        pending.setFileType(fileType);
        pending.setFileName(fileName);
        pending.setTmpPath(tmp.getAbsolutePath());
        pendingUploads.put(token, pending);
        resp.setToken(token);
        return resp;
    }

    private ParsedSheet parseUpload(String fileType, byte[] content) {
        return ImportBatch.TYPE_SALE.equals(fileType)
                ? excelParser.parse(new ByteArrayInputStream(content), SalesSheetNormalizer::isSalesHeader)
                : excelParser.parse(new ByteArrayInputStream(content));
    }

    private List<Map<String, String>> snapshotCells(ParsedSheet sheet) {
        List<Map<String, String>> rows = new ArrayList<>(sheet.getRows().size());
        for (ParsedSheet.Row row : sheet.getRows()) {
            rows.add(new LinkedHashMap<>(row.getCells()));
        }
        return rows;
    }

    static String normalizeOrderNo(String raw) {
        if (raw == null) return null;
        String cleaned = raw.replaceAll("[\\u200B-\\u200D\\uFEFF]", "")
                .replace('\u00A0', ' ')
                .replace('\u3000', ' ')
                .trim();
        if (cleaned.startsWith("'")) {
            cleaned = cleaned.substring(1).trim();
        }
        return cleaned.isEmpty() ? null : cleaned;
    }

    static String baseOrderNo(String orderNo) {
        String normalized = normalizeOrderNo(orderNo);
        return normalized == null ? null : normalized.replaceFirst("#\\d+$", "");
    }

    private Set<String> loadExistingBaseOrderKeys(Set<String> exactKeysOut) {
        Set<String> baseKeys = new HashSet<>();
        List<Map<String, Object>> existing = queryMapper.existingSaleKeys();
        if (existing == null) return baseKeys;
        for (Map<String, Object> row : existing) {
            if (row == null) continue;
            Object orderObj = row.get("orderNo");
            if (orderObj == null) continue;
            String normalized = normalizeOrderNo(orderObj.toString());
            if (normalized == null) continue;
            String base = baseOrderNo(normalized);
            Object typeObj = row.get("orderType");
            String orderType = typeObj == null ? "正常" : normalizeOrderType(typeObj.toString());
            if (base != null) baseKeys.add(base + "\u0001" + orderType);
            if (exactKeysOut != null) exactKeysOut.add(normalized + "\u0001" + orderType);
        }
        return baseKeys;
    }

    private static BigDecimal tryParseDecimal(String text) {
        if (text == null || text.trim().isEmpty()) return null;
        try {
            return new BigDecimal(text.replace(",", "").trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String normalizeNumText(String text) {
        BigDecimal num = tryParseDecimal(text);
        return num != null ? num.stripTrailingZeros().toPlainString() : StrUtil.nullToEmpty(StrUtil.trim(text));
    }

    /** 同表完全一致的重复行指纹（不误伤同一订单的不同商品、不同货道或不同实收/优惠行）。 */
    private static String saleLineFingerprint(String baseOrder, String orderType, ParsedSheet.Row row) {
        return String.join("\u0001",
                baseOrder,
                orderType,
                StrUtil.nullToEmpty(StrUtil.trim(row.get("设备ID"))),
                StrUtil.nullToEmpty(StrUtil.trim(row.get("货道号"))),
                StrUtil.nullToEmpty(StrUtil.trim(row.get("商品条形码"))),
                StrUtil.nullToEmpty(StrUtil.trim(row.get("商品名称"))),
                normalizeNumText(row.get("出货数量")),
                normalizeNumText(row.get("商品金额(元)")),
                normalizeNumText(row.get("优惠券抵扣金额")),
                StrUtil.nullToEmpty(StrUtil.trim(row.get("出货时间"))),
                StrUtil.nullToEmpty(StrUtil.trim(row.get("支付方式"))));
    }

    /** 表格合计与档案匹配只做预检；按订单编号与历史已导入销售记录核对，先清除重复再统计待导入数据。 */
    private void fillSalesPreview(ParsedSheet sheet, List<Map<String, String>> allSourceRows, PreviewResp resp, boolean yuanqi) {
        ImportDtos.SalesPreview result = new ImportDtos.SalesPreview();
        result.setFormat(yuanqi ? "元气森林销售表" : "出货明细");
        result.setRawRowCount(sheet.getRows().size());
        Map<String, Long> machines = loadMachines();
        Set<String> existingBaseKeys = loadExistingBaseOrderKeys(null);
        Set<String> seenInFileLines = new HashSet<>();
        Set<String> orderIds = new HashSet<>(), deviceIds = new HashSet<>(), missing = new LinkedHashSet<>();
        Set<String> duplicateOrders = new LinkedHashSet<>();
        Map<String, ImportDtos.SalesProductPreview> products = new LinkedHashMap<>();
        List<Map<String, String>> newSourcePreview = new ArrayList<>();
        List<Map<String, String>> newNormalizedPreview = new ArrayList<>();
        LocalDateTime from = null, to = null;
        int newRows = 0, duplicateRows = 0;

        for (int i = 0; i < sheet.getRows().size(); i++) {
            ParsedSheet.Row row = sheet.getRows().get(i);
            Map<String, String> sourceCell = allSourceRows != null && i < allSourceRows.size()
                    ? allSourceRows.get(i) : new LinkedHashMap<>(row.getCells());
            BigDecimal rawQty = tryParseDecimal(row.get("出货数量"));
            BigDecimal rawAmt = tryParseDecimal(row.get("商品金额(元)"));
            if (rawQty != null) result.setRawQuantity(result.getRawQuantity().add(rawQty));
            if (rawAmt != null) result.setRawAmount(result.getRawAmount().add(rawAmt));

            String orderRaw = normalizeOrderNo(row.get("订单号"));
            String baseOrder = baseOrderNo(orderRaw);
            String rawType = row.get("订单类型");
            if (baseOrder != null && rawType != null) {
                String orderType = normalizeOrderType(rawType);
                boolean dupExisting = existingBaseKeys.contains(baseOrder + "\u0001" + orderType);
                boolean dupInFile = !dupExisting && !seenInFileLines.add(saleLineFingerprint(baseOrder, orderType, row));
                if (dupExisting || dupInFile) {
                    duplicateRows++;
                    duplicateOrders.add(baseOrder);
                    if (rawQty != null) result.setDuplicateQuantity(result.getDuplicateQuantity().add(rawQty));
                    if (rawAmt != null) result.setDuplicateAmount(result.getDuplicateAmount().add(rawAmt));
                    if (result.getDuplicatePreviewRows().size() < 20) {
                        Map<String, String> dupCopy = new LinkedHashMap<>(sourceCell);
                        dupCopy.put("__dupReason", dupExisting ? "历史已导入" : "表内重复");
                        result.getDuplicatePreviewRows().add(dupCopy);
                    }
                    continue;
                }
            }

            newRows++;
            if (newSourcePreview.size() < 20) newSourcePreview.add(sourceCell);
            if (newNormalizedPreview.size() < 20) newNormalizedPreview.add(row.getCells());

            String name = row.get("商品名称"), device = row.get("设备ID");
            if (baseOrder != null) orderIds.add(baseOrder);
            if (device != null) {
                deviceIds.add(device);
                if (!machines.containsKey(device)) missing.add(device);
            }
            ImportDtos.SalesProductPreview product = null;
            if (name != null) {
                String key = name + "\u0001" + StrUtil.nullToEmpty(row.get("商品条形码"));
                product = products.computeIfAbsent(key, k -> {
                    ImportDtos.SalesProductPreview p = new ImportDtos.SalesProductPreview();
                    p.setSourceName(name); p.setBarcode(row.get("商品条形码")); return p;
                });
                product.setRowCount(product.getRowCount() + 1);
            }
            try {
                BigDecimal qty = parseDecimal(required(row, "出货数量"), "出货数量");
                BigDecimal amount = parseDecimal(required(row, "商品金额(元)"), "商品金额(元)");
                result.setQuantity(result.getQuantity().add(qty)); result.setAmount(result.getAmount().add(amount));
                if (product != null) {
                    product.setQuantity(product.getQuantity().add(qty)); product.setAmount(product.getAmount().add(amount));
                }
                if (row.get("优惠券抵扣金额") != null) result.setDiscount(result.getDiscount().add(parseDecimal(row.get("优惠券抵扣金额"), "优惠券抵扣金额")));
                required(row, "订单号"); required(row, "设备ID"); required(row, "商品名称");
                String type = normalizeOrderType(required(row, "订单类型"));
                if (("正常".equals(type) || "兑换".equals(type)) && (qty.signum() <= 0 || amount.signum() < 0))
                    throw new RowException(ImportError.TYPE_FORMAT, "正常销售数量须大于0、金额不能为负；退款请补充订单类型");
                if (name.length() > 128 || (row.get("商品条形码") != null && row.get("商品条形码").length() > 64))
                    throw new RowException(ImportError.TYPE_FORMAT, "商品名称或条码过长");
                LocalDateTime time = parseDateTime(required(row, "出货时间"), "出货时间");
                if (from == null || time.isBefore(from)) from = time;
                if (to == null || time.isAfter(to)) to = time;
            } catch (RowException e) {
                result.setInvalidRows(result.getInvalidRows() + 1);
                if (result.getIssues().size() < 20) result.getIssues().add("第" + row.getRowNo() + "行：" + e.getMessage());
            }
        }
        result.setNewRowCount(newRows);
        result.setDuplicateRowCount(duplicateRows);
        result.setDuplicateOrderCount(duplicateOrders.size());
        int sampleLimit = 0;
        for (String dupOrder : duplicateOrders) {
            if (sampleLimit++ >= 20) break;
            result.getSampleDuplicateOrders().add(dupOrder);
        }
        result.setOrderCount(orderIds.size()); result.setMachineCount(deviceIds.size()); result.setProductCount(products.size());
        result.getMissingMachines().addAll(missing); result.getProducts().addAll(products.values());
        result.setDateFrom(from == null ? null : from.format(DT)); result.setDateTo(to == null ? null : to.format(DT));
        salesProducts.previewMatches(result.getProducts());
        resp.setSourcePreviewRows(newSourcePreview);
        resp.setPreviewRows(newNormalizedPreview);
        resp.setSales(result);
        if (yuanqi) resp.getWarnings().add("已识别元气森林销售表，无需修改表头；按订单时间记销售，支付金额作为实收，优惠券仅展示、不重复加计。未填订单类型的正常正数行自动识别。");
    }

    /** 售卖机后台新导出表头与旧版同义,统一为现有处理管线使用的列名。 */
    private static void normalizeReplenishHeaders(String fileType, ParsedSheet sheet) {
        if (ImportBatch.TYPE_SALE.equals(fileType)) { SalesSheetNormalizer.normalize(sheet); return; }
        if (!ImportBatch.TYPE_REPLENISH.equals(fileType)) return;
        Map<String, String> aliases = new LinkedHashMap<>();
        aliases.put("本次补货数量", "本次补货数");
        aliases.put("补货人员", "补货人");
        for (Map.Entry<String, String> alias : aliases.entrySet()) {
            if (!sheet.getHeaders().contains(alias.getKey()) || sheet.getHeaders().contains(alias.getValue())) continue;
            int index = sheet.getHeaders().indexOf(alias.getKey());
            sheet.getHeaders().set(index, alias.getValue());
            for (ParsedSheet.Row row : sheet.getRows()) {
                Map<String, String> cells = new LinkedHashMap<>();
                for (Map.Entry<String, String> cell : row.getCells().entrySet()) {
                    cells.put(cell.getKey().equals(alias.getKey()) ? alias.getValue() : cell.getKey(), cell.getValue());
                }
                row.setCells(cells);
            }
        }
    }

    static String excelSuffix(String fileName) {
        return fileName != null && fileName.toLowerCase(java.util.Locale.ROOT).endsWith(".xls") ? ".xls" : ".xlsx";
    }

    /** 填列校验 + 预览(upload 与导入自愈 applyFix 共用) */
    private void fillPreview(String[][] spec, ParsedSheet sheet, PreviewResp resp) {
        resp.getColumnChecks().clear();
        resp.getWarnings().clear();
        resp.getPreviewRows().clear();
        resp.setRowTotal(sheet.getRows().size());
        resp.setHeaders(sheet.getHeaders());
        boolean ok = true;
        for (String[] col : spec) {
            boolean required = "1".equals(col[1]);
            boolean found = sheet.getHeaders().contains(col[0]);
            resp.getColumnChecks().add(new ColumnCheck(col[0], required, found));
            if (required && !found) {
                ok = false;
                resp.getWarnings().add("缺少必填列「" + col[0] + "」,无法导入(厂家改模板了?)");
            }
        }
        resp.setColumnsOk(ok);
        int previewCount = Math.min(20, sheet.getRows().size());
        for (int i = 0; i < previewCount; i++) {
            resp.getPreviewRows().add(sheet.getRows().get(i).getCells());
        }
    }

    /**
     * 导入自愈:按列映射(期望列→文件实际表头)把解析结果的表头改名成期望名。
     * 改名后下游所有 required(row,"出货数量") 无需改动即可命中。空映射不动。
     */
    private void remapHeaders(ParsedSheet sheet, Map<String, String> columnMap) {
        if (columnMap == null || columnMap.isEmpty()) {
            return;
        }
        // 实际表头 → 期望名(反向,便于按行改 key)
        Map<String, String> actual2expected = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : columnMap.entrySet()) {
            String expected = e.getKey();
            String actual = e.getValue();
            if (actual != null && !actual.trim().isEmpty() && !actual.equals(expected)) {
                actual2expected.put(actual, expected);
            }
        }
        if (actual2expected.isEmpty()) {
            return;
        }
        // 改表头列表
        List<String> newHeaders = new ArrayList<>();
        for (String h : sheet.getHeaders()) {
            newHeaders.add(actual2expected.getOrDefault(h, h));
        }
        sheet.setHeaders(newHeaders);
        // 改每行 cells 的 key
        for (ParsedSheet.Row row : sheet.getRows()) {
            Map<String, String> newCells = new LinkedHashMap<>();
            for (Map.Entry<String, String> c : row.getCells().entrySet()) {
                newCells.put(actual2expected.getOrDefault(c.getKey(), c.getKey()), c.getValue());
            }
            row.setCells(newCells);
        }
    }

    /** 导入自愈:取暂存文件的表头/样本/缺失必填列,供 ImportFixService 猜映射 */
    public FixContext peekForFix(String token) {
        PendingUpload pending = pendingUploads.get(token);
        if (pending == null) {
            throw new BizException("上传凭据已失效,请重新上传预览");
        }
        File tmp = new File(pending.getTmpPath());
        if (!tmp.exists()) {
            throw new BizException("暂存文件丢失,请重新上传");
        }
        String[][] spec = specOf(pending.getFileType());
        ParsedSheet sheet = parseUpload(pending.getFileType(), FileUtil.readBytes(tmp));
        normalizeReplenishHeaders(pending.getFileType(), sheet);
        FixContext ctx = new FixContext();
        ctx.setFileType(pending.getFileType());
        ctx.setSpec(spec);
        ctx.setHeaders(new ArrayList<>(sheet.getHeaders()));
        List<Map<String, String>> samples = new ArrayList<>();
        for (int i = 0; i < Math.min(3, sheet.getRows().size()); i++) {
            samples.add(sheet.getRows().get(i).getCells());
        }
        ctx.setSampleRows(samples);
        List<String> missing = new ArrayList<>();
        for (String[] col : spec) {
            if (!sheet.getHeaders().contains(col[0])) {
                missing.add(col[0]);
            }
        }
        ctx.setMissingExpected(missing);
        return ctx;
    }

    /** 导入自愈:确认列映射后,把映射存进暂存并重新校验预览(不重传文件) */
    public PreviewResp applyFix(String token, Map<String, String> columnMap) {
        PendingUpload pending = pendingUploads.get(token);
        if (pending == null) {
            throw new BizException("上传凭据已失效,请重新上传预览");
        }
        File tmp = new File(pending.getTmpPath());
        if (!tmp.exists()) {
            throw new BizException("暂存文件丢失,请重新上传");
        }
        pending.setColumnMap(columnMap);
        String[][] spec = specOf(pending.getFileType());
        ParsedSheet sheet = parseUpload(pending.getFileType(), FileUtil.readBytes(tmp));
        boolean yuanqi = ImportBatch.TYPE_SALE.equals(pending.getFileType()) && SalesSheetNormalizer.isYuanqi(sheet);
        List<String> sourceHeaders = new ArrayList<>(sheet.getHeaders());
        List<Map<String, String>> allSourceRows = ImportBatch.TYPE_SALE.equals(pending.getFileType()) ? snapshotCells(sheet) : null;
        normalizeReplenishHeaders(pending.getFileType(), sheet);
        remapHeaders(sheet, columnMap);
        PreviewResp resp = new PreviewResp();
        resp.setToken(token);
        resp.setFileName(pending.getFileName());
        resp.setFileType(pending.getFileType());
        fillPreview(spec, sheet, resp);
        if (ImportBatch.TYPE_SALE.equals(pending.getFileType())) {
            resp.setSourceHeaders(sourceHeaders);
            fillSalesPreview(sheet, allSourceRows, resp, yuanqi);
        }
        return resp;
    }

    // ============================== 修改失败行 → 重导 ==============================

    /** 取某批次的失败行(带原始行数据,供前端编辑)+ 该通道列规格 */
    public ImportDtos.FailedRowsResp failedRows(Long batchId) {
        ImportBatch batch = batchMapper.selectById(batchId);
        if (batch == null) {
            throw new BizException("批次不存在");
        }
        ImportDtos.FailedRowsResp resp = new ImportDtos.FailedRowsResp();
        resp.setFileType(batch.getFileType());
        for (String[] col : specOf(batch.getFileType())) {
            resp.getColumnSpec().add(new String[]{col[0], col[1]});
        }
        List<ImportError> errs = errorMapper.selectList(new LambdaQueryWrapper<ImportError>()
                .eq(ImportError::getBatchId, batchId)
                .orderByAsc(ImportError::getRowNo));
        for (ImportError e : errs) {
            ImportDtos.FailedRow fr = new ImportDtos.FailedRow();
            fr.setErrorId(e.getId());
            fr.setRowNo(e.getRowNo());
            fr.setErrorType(e.getErrorType());
            fr.setErrorMsg(e.getErrorMsg());
            if (StrUtil.isNotBlank(e.getRawContent())) {
                cn.hutool.json.JSONObject obj = JSONUtil.parseObj(e.getRawContent());
                for (String k : obj.keySet()) {
                    fr.getCells().put(k, obj.getStr(k));
                }
            }
            resp.getRows().add(fr);
        }
        return resp;
    }

    /** 把修改后的失败行建一个"修正批次"重新导入(走原通道处理管线) */
    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public CommitResp refix(Long batchId, List<Map<String, String>> rows, String operator) {
        ImportBatch orig = batchMapper.selectById(batchId);
        if (orig == null) {
            throw new BizException("原批次不存在");
        }
        if (orig.getColumnMapJson() != null && orig.getColumnMapJson().contains("smart-product")) {
            throw new BizException("请在商品自动建档预览中重试失败行，或重新上传原表格；已有商品会沿用原编码");
        }
        if (rows == null || rows.isEmpty()) {
            throw new BizException("没有要重导的行");
        }
        String fileType = orig.getFileType();
        String[][] spec = specOf(fileType);

        // 用编辑后的行拼一张 ParsedSheet(表头 = 通道期望列 ∪ 行里出现的列)
        ParsedSheet sheet = new ParsedSheet();
        List<String> headers = new ArrayList<>();
        for (String[] col : spec) {
            if (!headers.contains(col[0])) headers.add(col[0]);
        }
        for (Map<String, String> r : rows) {
            for (String k : r.keySet()) {
                if (!headers.contains(k)) headers.add(k);
            }
        }
        sheet.getHeaders().addAll(headers);
        int rn = 1;
        for (Map<String, String> r : rows) {
            ParsedSheet.Row row = new ParsedSheet.Row();
            row.setRowNo(rn++);
            if (r != null) {
                row.getCells().putAll(r);
            }
            sheet.getRows().add(row);
        }

        // 建修正批次
        ImportBatch batch = new ImportBatch();
        batch.setBatchNo("REFIX-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
                + "-" + IdUtil.fastSimpleUUID().substring(0, 4).toUpperCase());
        batch.setFileName(orig.getBatchNo() + "(修正重导)");
        batch.setFileType(fileType);
        batch.setRowTotal(rows.size());
        batch.setBatchStatus(ImportBatch.STATUS_PROCESSING);
        batch.setCreateUser(IMPORT_USER);
        batchMapper.insert(batch);

        CommitResp resp = new CommitResp();
        resp.setBatchId(batch.getId());
        resp.setBatchNo(batch.getBatchNo());
        resp.setFileType(fileType);
        resp.setRowTotal(rows.size());
        switch (fileType) {
            case ImportBatch.TYPE_SALE:
                processSale(batch, sheet, resp, operator);
                break;
            case ImportBatch.TYPE_REPLENISH:
                processReplenish(batch, sheet, resp);
                break;
            case ImportBatch.TYPE_PRODUCT_LIST:
                processProductList(batch, sheet, resp, operator);
                break;
            default:
                throw new BizException("不支持的导入类型:" + fileType);
        }
        batch.setRowOk(resp.getRowOk());
        batch.setRowFail(resp.getRowFail());
        batch.setRowDup(resp.getRowDup());
        batch.setBatchStatus(ImportBatch.STATUS_IMPORTED);
        batch.setUpdateUser(IMPORT_USER);
        batchMapper.updateById(batch);
        opLogService.record(operator, "修改失败行重导", "import_batch", batch.getId(), null,
                "源批次 " + orig.getBatchNo() + " 修正重导 " + rows.size() + " 行 → 成 "
                        + resp.getRowOk() + " 败 " + resp.getRowFail());
        resp.setPriceChangeCount(listPriceChanges(batch.getId()).size());
        return resp;
    }

    // ============================== 第②步:确认入账 ==============================

    /**
     * P1-1:确认入账整体包事务——中途崩溃/异常时批次行、明细、单据、流水一起回滚,
     * 不再留下永远卡在「处理中」的僵尸批次(归档文件为文件系统操作不随事务回滚,
     * 失败后留下的孤儿归档目录无副作用,重新上传即可)。
     */
    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public CommitResp confirm(String token, String operator) {
        productCodes.lock();
        PendingUpload pending = pendingUploads.remove(token);
        if (pending == null) {
            throw new BizException("上传凭据已失效(服务重启或已确认过),请重新上传预览");
        }
        File tmp = new File(pending.getTmpPath());
        if (!tmp.exists()) {
            throw new BizException("暂存文件丢失,请重新上传");
        }
        ParsedSheet sheet = parseUpload(pending.getFileType(), FileUtil.readBytes(tmp));
        normalizeReplenishHeaders(pending.getFileType(), sheet);
        // 导入自愈:若确认过列映射,把厂家改了名的表头改回期望名,下游取列逻辑无需改动
        remapHeaders(sheet, pending.getColumnMap());

        // 建批次(先落库拿 id,归档路径带批次号)
        ImportBatch batch = new ImportBatch();
        batch.setBatchNo("IMP-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
                + "-" + IdUtil.fastSimpleUUID().substring(0, 4).toUpperCase());
        // P0-B:原始文件名只存 DB 字段,且 FileUtil.getName 兜底剥掉客户端可能带的路径
        batch.setFileName(FileUtil.getName(pending.getFileName()));
        batch.setFileType(pending.getFileType());
        batch.setRowTotal(sheet.getRows().size());
        batch.setBatchStatus(ImportBatch.STATUS_PROCESSING);
        batch.setCreateUser(IMPORT_USER);
        batchMapper.insert(batch);

        // P0-B 路径穿越修复:归档名一律用服务端生成的 batchNo+固定后缀,
        // 绝不拼接客户端传来的原始文件名(../../xx 之类会写出存储目录并覆盖任意文件)。
        // 原始文件名仅存 import_batch.file_name 字段供展示。
        File archive = new File(storageDir, batch.getId() + "/" + batch.getBatchNo() + excelSuffix(pending.getFileName()));
        FileUtil.move(tmp, archive, true);
        batch.setArchivePath(archive.getAbsolutePath());

        CommitResp resp = new CommitResp();
        resp.setBatchId(batch.getId());
        resp.setBatchNo(batch.getBatchNo());
        resp.setFileType(pending.getFileType());
        resp.setRowTotal(sheet.getRows().size());

        switch (pending.getFileType()) {
            case ImportBatch.TYPE_SALE:
                processSale(batch, sheet, resp, operator);
                break;
            case ImportBatch.TYPE_REPLENISH:
                processReplenish(batch, sheet, resp);
                break;
            case ImportBatch.TYPE_PRODUCT_LIST:
                processProductList(batch, sheet, resp, operator);
                break;
            default:
                throw new BizException("不支持的导入类型:" + pending.getFileType());
        }

        batch.setRowOk(resp.getRowOk());
        batch.setRowFail(resp.getRowFail());
        batch.setRowDup(resp.getRowDup());
        batch.setBatchStatus(ImportBatch.STATUS_IMPORTED);
        batch.setUpdateUser(IMPORT_USER);
        batchMapper.updateById(batch);
        opLogService.record(operator, "导入", "import_batch", batch.getId(), null, batch);

        resp.setPriceChangeCount(listPriceChanges(batch.getId()).size());
        return resp;
    }

    // ============================== 通道1:出货明细 → sale_record ==============================

    /** 包私有:期初向导第③步(历史销售)复用同一处理管线(InitialImportService) */
    void processSale(ImportBatch batch, ParsedSheet sheet, CommitResp resp, String operator) {
        // 锁后再读去重键及档案；READ_COMMITTED 避免 MySQL 旧快照漏看并发刚建的商品。
        salesProducts.lockImport();
        AliasMatcher.Session alias = aliasMatcher.openSession();
        Map<String, SalesProductService.Resolution> productCache = new HashMap<>();
        Set<Long> newProductIds = new HashSet<>();
        Map<String, Long> machineByDevice = loadMachines();
        Set<String> existingKeys = new HashSet<>();
        Set<String> existingBaseKeys = loadExistingBaseOrderKeys(existingKeys);
        Set<String> seenInFileLines = new HashSet<>();
        Map<Long, BigDecimal> costCache = new HashMap<>();
        Map<String, Boolean> lockCache = new HashMap<>();
        Map<String, Integer> orderOccurrence = new HashMap<>();
        String currentMonth = YearMonth.now().format(PERIOD);
        String minPeriod = null;
        String maxPeriod = null;
        int ok = 0;
        int dup = 0;
        int fail = 0;
        int pendingBind = 0;

        for (ParsedSheet.Row row : sheet.getRows()) {
            try {
                String orderNoRaw = normalizeOrderNo(required(row, "订单号"));
                if (orderNoRaw == null) {
                    throw new RowException(ImportError.TYPE_FORMAT, "「订单号」为空");
                }
                String baseOrder = baseOrderNo(orderNoRaw);
                String orderTypeRaw = required(row, "订单类型");
                String orderType = normalizeOrderType(orderTypeRaw);
                String baseKey = baseOrder + "\u0001" + orderType;
                // 与历史已导入销售记录对比订单编号：凡历史已导入过的订单编号或表内完全重复行直接清除跳过。
                if (existingBaseKeys.contains(baseKey) || !seenInFileLines.add(saleLineFingerprint(baseOrder, orderType, row))) {
                    dup++;
                    continue;
                }

                String name = required(row, "商品名称");
                BigDecimal qty = parseDecimal(required(row, "出货数量"), "出货数量");
                BigDecimal amount = parseDecimal(required(row, "商品金额(元)"), "商品金额(元)");
                String deviceId = required(row, "设备ID");
                LocalDateTime bizTime = parseDateTime(required(row, "出货时间"), "出货时间");
                String barcode = row.get("商品条形码");
                if (name.trim().isEmpty() || name.length() > 128 || (barcode != null && barcode.length() > 64)) {
                    throw new RowException(ImportError.TYPE_FORMAT, "商品名称须为 1 至 128 个字符，条码最多 64 个字符");
                }

                Long machineId = machineByDevice.get(deviceId);
                if (machineId == null) {
                    fail++;
                    recordError(batch.getId(), row, ImportError.TYPE_MACHINE_MISSING,
                            "设备ID[" + deviceId + "]没有对应机器档案,请先在基础档案建机器");
                    continue;
                }

                if (("正常".equals(orderType) || "兑换".equals(orderType)) && (qty.signum() <= 0 || amount.signum() < 0)) {
                    throw new RowException(ImportError.TYPE_FORMAT, "正常销售数量须大于 0、金额不能为负；退款请填写退款订单类型");
                }
                // 新订单一单多行:按(基础订单号+订单类型)计次加确定性后缀 #k，同单不同品保留、退款与正常单不互串号
                int occ = orderOccurrence.merge(baseKey, 1, Integer::sum);
                String orderNo = occ == 1 ? baseOrder : baseOrder + "#" + occ;

                String dedupKey = orderNo + "\u0001" + orderType;
                if (existingKeys.contains(dedupKey)) {
                    dup++;
                    continue;
                }

                String productKey = StrUtil.nullToEmpty(StrUtil.trim(barcode)) + "\u0001"
                        + top.aole.vend.modules.basedata.application.ProductCatalogMatcher.normalize(name);
                SalesProductService.Resolution resolution = productCache.get(productKey);
                if (resolution == null) {
                    String category = StrUtil.blankToDefault(row.get("商品分类"), row.get("品类"));
                    if (category != null && category.length() > 32) throw new RowException(ImportError.TYPE_FORMAT, "商品分类最多 32 个字符");
                    resolution = salesProducts.resolve(name, barcode, category,
                            "正常".equals(orderType) || "兑换".equals(orderType), operator);
                    if (resolution.getProduct() != null) productCache.put(productKey, resolution);
                }
                Long productId = resolution.getProduct() == null ? null : resolution.getProduct().getId();
                if (productId == null) {
                    alias.pendingUpsert(SalesProductService.aliasCode(name), barcode, name, batch.getId());
                    pendingBind++;
                }

                String bizPeriod = bizTime.format(PERIOD);
                boolean locked = lockCache.computeIfAbsent(bizPeriod, p -> queryMapper.periodLocked(p) > 0);

                SaleRecord sale = new SaleRecord();
                sale.setOrderNo(orderNo);
                sale.setMachineId(machineId);
                sale.setDeviceId(deviceId);
                sale.setSlotNo(row.get("货道号"));
                sale.setAliasCodeRaw(SalesProductService.aliasCode(name));
                sale.setAliasBarcodeRaw(barcode);
                sale.setAliasNameRaw(name);
                sale.setProductId(productId);
                sale.setQty(qty);
                sale.setAmountReceived(amount);
                sale.setUnitPrice(qty.compareTo(BigDecimal.ZERO) != 0
                        ? amount.divide(qty, 4, RoundingMode.HALF_UP) : null);
                sale.setPayMethod(row.get("支付方式"));
                sale.setOrderType(orderType);
                sale.setBizTime(bizTime);
                sale.setBizPeriod(bizPeriod);
                sale.setBookPeriod(locked ? currentMonth : bizPeriod);
                sale.setCostAmount(costOf(costCache, productId, qty));
                sale.setImportBatchId(batch.getId());
                sale.setOfflineFlag(false);
                sale.setCreateUser(IMPORT_USER);
                saleRecordMapper.insert(sale);
                if (resolution.isCreated() && newProductIds.add(productId)) {
                    Product product = resolution.getProduct();
                    ImportDtos.AutoCreatedProduct created = new ImportDtos.AutoCreatedProduct();
                    created.setProductId(product.getId()); created.setSkuCode(product.getSkuCode());
                    created.setProductName(product.getProductName());
                    resp.getAutoCreatedProducts().add(created);
                }
                existingKeys.add(dedupKey);
                ok++;

                minPeriod = minPeriod == null || bizPeriod.compareTo(minPeriod) < 0 ? bizPeriod : minPeriod;
                maxPeriod = maxPeriod == null || bizPeriod.compareTo(maxPeriod) > 0 ? bizPeriod : maxPeriod;
            } catch (RowException e) {
                fail++;
                recordError(batch.getId(), row, e.errorType, e.getMessage());
            } catch (Exception e) {
                // 建档、别名、销售必须一起成功，持久化故障不能吞掉后留下孤立商品。
                log.error("销售导入失败 batch={} row={}", batch.getId(), row.getRowNo(), e);
                throw new BizException("销售保存失败，本批次已撤销，请重新上传；行号 " + row.getRowNo());
            }
        }
        if (minPeriod != null) {
            batch.setPeriodRange(minPeriod.equals(maxPeriod) ? minPeriod : minPeriod + " ~ " + maxPeriod);
        }
        resp.setRowOk(ok);
        resp.setRowDup(dup);
        resp.setRowFail(fail);
        resp.setPendingBind(pendingBind);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("autoProductCodePrefix", "YQ");
        metadata.put("autoCreatedProducts", resp.getAutoCreatedProducts());
        batch.setColumnMapJson(JSONUtil.toJsonStr(metadata));
    }

    // ====================== 通道2:系统补货记录 → 出库上架/退库转移单 ======================

    private void processReplenish(ImportBatch batch, ParsedSheet sheet, CommitResp resp) {
        AliasMatcher.Session alias = aliasMatcher.openSession();
        Map<String, Long> machineByDevice = loadMachines();
        Map<Long, BigDecimal> costCache = new HashMap<>();
        Set<String> seenInFile = new HashSet<>();
        int dup = 0;
        int fail = 0;
        int pendingBind = 0;

        // 有效行分组:机器 + 补货时间戳 + 方向(正=出库上架,负=退库取回) → 一张转移单
        Map<String, List<ReplenishRow>> groups = new LinkedHashMap<>();
        List<ReplenishRow> snapshotRows = new ArrayList<>();

        for (ParsedSheet.Row row : sheet.getRows()) {
            try {
                String deviceId = required(row, "设备ID");
                String name = required(row, "商品名称");
                BigDecimal qty = parseDecimal(required(row, "本次补货数"), "本次补货数");
                LocalDateTime time = parseDateTime(required(row, "补货时间"), "补货时间");
                String barcode = row.get("商品条形码");

                Long machineId = machineByDevice.get(deviceId);
                if (machineId == null) {
                    fail++;
                    recordError(batch.getId(), row, ImportError.TYPE_MACHINE_MISSING,
                            "设备ID[" + deviceId + "]没有对应机器档案");
                    continue;
                }
                if (qty.compareTo(BigDecimal.ZERO) == 0) {
                    fail++;
                    recordError(batch.getId(), row, ImportError.TYPE_FORMAT, "本次补货数为 0,无意义行");
                    continue;
                }
                Long productId = alias.match(barcode, name);
                if (productId == null) {
                    alias.pendingUpsert(null, barcode, name, batch.getId());
                    pendingBind++;
                    fail++;
                    recordError(batch.getId(), row, ImportError.TYPE_ALIAS_UNBOUND,
                            "商品「" + name + "」别名未绑定,已进待绑定队列;绑定后请重新导入本文件(转移单不允许无 SKU)");
                    continue;
                }

                String slotNo = row.get("货道号") == null ? null : row.get("货道号").trim();
                if (slotNo != null && slotNo.isEmpty()) slotNo = null;
                BigDecimal before = row.get("补货前库存") == null ? null
                        : parseDecimal(row.get("补货前库存"), "补货前库存");
                BigDecimal after = row.get("补货后库存") == null ? null
                        : parseDecimal(row.get("补货后库存"), "补货后库存");
                if (before != null && after != null && before.add(qty).compareTo(after) != 0) {
                    fail++;
                    recordError(batch.getId(), row, ImportError.TYPE_FORMAT,
                            "库存数量不一致:补货前库存 + 本次补货数 应等于补货后库存");
                    continue;
                }

                // 一货道一行；同机同商品同时间的不同货道均须入账。
                String key = machineId + "\u0001" + productId + "\u0001" + slotNo + "\u0001" + time;
                if (!seenInFile.add(key) || queryMapper.replenishRowExists(machineId, productId, slotNo, time) > 0) {
                    dup++;
                    continue;
                }

                ReplenishRow r = new ReplenishRow();
                r.machineId = machineId;
                r.productId = productId;
                r.slotNo = slotNo;
                r.qty = qty;
                r.time = time;
                r.stockAfter = after;
                r.rowNo = row.getRowNo();
                r.raw = JSONUtil.toJsonStr(row.getCells());
                String groupKey = machineId + "\u0001" + time + "\u0001" + (qty.signum() > 0 ? "+" : "-");
                groups.computeIfAbsent(groupKey, k -> new ArrayList<>()).add(r);
            } catch (RowException e) {
                fail++;
                recordError(batch.getId(), row, e.errorType, e.getMessage());
            } catch (Exception e) {
                fail++;
                recordError(batch.getId(), row, ImportError.TYPE_FORMAT, "未预期错误:" + e.getMessage());
            }
        }

        int ok = 0;
        int docs = 0;
        int matched = 0;
        for (Map.Entry<String, List<ReplenishRow>> e : groups.entrySet()) {
            List<ReplenishRow> rows = e.getValue();
            ReplenishRow first = rows.get(0);
            boolean forward = first.qty.signum() > 0;
            try {
                DocCreateReq req = new DocCreateReq();
                // 负数补货 = 取出调整 → 逆向转移(机器→仓库,退库单)
                req.setDocType(forward ? DocType.TRANSFER_OUT : DocType.RETURN_BACK);
                req.setBizDate(first.time.toLocalDate());
                req.setMachineId(first.machineId);
                req.setImportBatchId(batch.getId());
                req.setRemark("后台补货记录导入 " + first.time.format(DT));
                List<DocItemReq> items = new ArrayList<>();
                for (ReplenishRow r : rows) {
                    DocItemReq item = new DocItemReq();
                    item.setProductId(r.productId);
                    item.setSlotNo(r.slotNo);
                    item.setQty(r.qty.abs());
                    BigDecimal cost = costOf1(costCache, r.productId);
                    item.setUnitPrice(cost);
                    items.add(item);
                }
                req.setItems(items);
                // P1-5:导入来源由服务端受信通道设置(公开 createDoc 强制手工)
                Long docId = docService.createDocWithSource(req, IMPORT_USER, DocService.SOURCE_IMPORT);
                docService.submit(docId, IMPORT_USER);
                // 确认:exempt=true 负库存豁免(导入通道特权,豁免放行后亮"待补录采购"红灯);
                // bizTime=补货记录真实时间戳(机器库存增量推算靠它,绝不能用 00:00)
                docService.confirm(docId, IMPORT_USER, true, first.time);
                if (forward) {
                    // 预挂单冲抵:同机器+SKU+当日窗口的手工预挂单 → 作废+matched_doc_id(P0-4 防双扣)
                    matched += stockService.matchPendingTransfer(docId, IMPORT_USER).size();
                }
                docs++;
                ok += rows.size();
                for (ReplenishRow r : rows) {
                    if (r.stockAfter != null) snapshotRows.add(r);
                }
            } catch (Exception ex) {
                for (ReplenishRow r : rows) {
                    fail++;
                    ImportError err = new ImportError();
                    err.setBatchId(batch.getId());
                    err.setRowNo(r.rowNo);
                    err.setRawContent(r.raw);
                    err.setErrorType(ImportError.TYPE_FORMAT);
                    err.setErrorMsg("转移单生成失败:" + ex.getMessage());
                    err.setResolveStatus("待处理");
                    err.setCreateUser(IMPORT_USER);
                    errorMapper.insert(err);
                }
            }
        }

        // 每行的库存是货道库存。先按货道记快照，再将各货道合成商品总库存锚点。
        // 按业务时间处理，后导入的早期文件也可按时间重算已知货道。
        snapshotRows.sort(java.util.Comparator.comparing(r -> r.time));
        int snapshots = 0;
        Set<String> aggregateKeys = new java.util.LinkedHashSet<>();
        for (ReplenishRow r : snapshotRows) {
            stockService.recordMachineSnapshot(r.machineId, r.productId, r.slotNo,
                    r.stockAfter, "补货记录", r.time, IMPORT_USER, batch.getId());
            if (r.slotNo != null) {
                aggregateKeys.add(r.machineId + "\u0001" + r.productId + "\u0001" + r.time);
            }
            snapshots++;
        }
        for (String key : aggregateKeys) {
            String[] parts = key.split("\u0001");
            Long machineId = Long.valueOf(parts[0]);
            Long productId = Long.valueOf(parts[1]);
            LocalDateTime at = LocalDateTime.parse(parts[2]);
            BigDecimal total = BigDecimal.ZERO;
            for (MachineStockSnapshot slot : snapshotMapper.latestSlotsAt(machineId, productId, at)) {
                BigDecimal sold = saleRecordMapper.sumSlotOutboundBetween(machineId, productId,
                        slot.getSlotNo(), slot.getSnapshotTime(), at);
                total = total.add(slot.getQty()).subtract(sold);
            }
            stockService.recordMachineSnapshot(machineId, productId, null,
                    total, "补货记录", at, IMPORT_USER, batch.getId());
        }

        // 负库存红灯:本批导致仓库结存为负的商品(待补录采购)
        for (Map<String, Object> row : queryMapper.negativeWarehouseOfBatch(batch.getId())) {
            NegativeStock ns = new NegativeStock();
            ns.setProductId(((Number) row.get("productId")).longValue());
            ns.setSkuCode((String) row.get("skuCode"));
            ns.setProductName((String) row.get("productName"));
            ns.setBalance(new BigDecimal(row.get("balance").toString()));
            resp.getNegativeStock().add(ns);
        }

        // M2-3 afterImport 钩子:配货单核销(±48h 窗口按机器×SKU 匹配本批转移单 → 带回率);同事务
        resp.setPrekitVerified(prekitService.verifyAfterImport(batch.getId(), "导入通道2"));

        resp.setRowOk(ok);
        resp.setRowDup(dup);
        resp.setRowFail(fail);
        resp.setPendingBind(pendingBind);
        resp.setDocsCreated(docs);
        resp.setMatchedPrePending(matched);
        resp.setSnapshots(snapshots);
    }

    private static class ReplenishRow {
        Long machineId;
        Long productId;
        String slotNo;
        BigDecimal qty;
        LocalDateTime time;
        BigDecimal stockAfter;
        int rowNo;
        String raw;
    }

    // ====================== 通道3:商品列表 → sku_alias 初始化/增量 ======================

    private void processProductList(ImportBatch batch, ParsedSheet sheet, CommitResp resp, String operator) {
        // 挂 SKU 靠条码:product.barcode → product
        Map<String, Product> productByBarcode = new HashMap<>();
        for (Product p : productMapper.selectList(new LambdaQueryWrapper<Product>()
                .isNotNull(Product::getBarcode).ne(Product::getBarcode, ""))) {
            productByBarcode.put(p.getBarcode(), p);
        }
        AliasMatcher.Session alias = aliasMatcher.openSession();
        int ok = 0;
        int fail = 0;
        int pendingBind = 0;
        for (ParsedSheet.Row row : sheet.getRows()) {
            try {
                String code = required(row, "商品编号");
                String name = required(row, "商品名称");
                String barcode = row.get("商品条形码");
                Product product = barcode == null ? null : productByBarcode.get(barcode);
                if (product == null) {
                    // 条码挂不上 SKU → 待绑定队列(人工/AI 建议后确认)
                    alias.pendingUpsert(code, barcode, name, batch.getId());
                    pendingBind++;
                    ok++;
                    continue;
                }
                Dtos.BindAliasReq req = new Dtos.BindAliasReq();
                req.setAliasCode(code);
                req.setAliasBarcode(barcode);
                req.setAliasName(name);
                req.setProductId(product.getId());
                req.setBindSource("商品列表导入");
                aliasService.bind(req, operator);
                ok++;
            } catch (RowException e) {
                fail++;
                recordError(batch.getId(), row, e.errorType, e.getMessage());
            } catch (Exception e) {
                fail++;
                recordError(batch.getId(), row, ImportError.TYPE_FORMAT, "绑定失败:" + e.getMessage());
            }
        }
        resp.setRowOk(ok);
        resp.setRowFail(fail);
        resp.setPendingBind(pendingBind);
    }

    // ============================== 批次查询 / 错误 ==============================

    public Page<ImportBatch> pageBatches(long current, long size, String fileType) {
        Page<ImportBatch> page = batchMapper.selectPage(new Page<>(current, size),
                new LambdaQueryWrapper<ImportBatch>()
                        .eq(ImportBatch::getStatus, ImportBatch.HISTORY_VISIBLE)
                        .eq(StrUtil.isNotBlank(fileType), ImportBatch::getFileType, fileType)
                        .orderByDesc(ImportBatch::getId));
        pruneMergedAutoCreatedProducts(page.getRecords());
        return page;
    }

    /**
     * 过滤掉已被「关联已有商品 / 共用库存」合并（stock_owner_id 非空）或已删除的自动建档商品，
     * 让「新增商品」列只反映当前仍独立存在的新品，避免已合并商品持续残留提示。
     */
    private void pruneMergedAutoCreatedProducts(List<ImportBatch> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        Set<Long> productIds = new HashSet<>();
        Set<String> skuCodes = new HashSet<>();
        List<ImportBatch> candidates = new ArrayList<>();
        for (ImportBatch batch : records) {
            String json = batch.getColumnMapJson();
            if (StrUtil.isBlank(json) || !json.contains("autoCreatedProducts")) {
                continue;
            }
            try {
                cn.hutool.json.JSONObject obj = JSONUtil.parseObj(json);
                cn.hutool.json.JSONArray arr = obj.getJSONArray("autoCreatedProducts");
                if (arr == null || arr.isEmpty()) {
                    continue;
                }
                candidates.add(batch);
                for (int i = 0; i < arr.size(); i++) {
                    cn.hutool.json.JSONObject item = arr.getJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    Long pid = item.getLong("productId");
                    String code = item.getStr("skuCode");
                    if (pid != null) {
                        productIds.add(pid);
                    }
                    if (StrUtil.isNotBlank(code)) {
                        skuCodes.add(code.trim());
                    }
                }
            } catch (Exception ignored) {
                // 非预期 JSON 原样保留，不影响批次列表展示。
            }
        }
        if (candidates.isEmpty() || (productIds.isEmpty() && skuCodes.isEmpty())) {
            return;
        }
        LambdaQueryWrapper<Product> qw = new LambdaQueryWrapper<>();
        if (!productIds.isEmpty() && !skuCodes.isEmpty()) {
            qw.and(w -> w.in(Product::getId, productIds).or().in(Product::getSkuCode, skuCodes));
        } else if (!productIds.isEmpty()) {
            qw.in(Product::getId, productIds);
        } else {
            qw.in(Product::getSkuCode, skuCodes);
        }
        List<Product> liveProducts = productMapper.selectList(qw);
        Map<Long, Product> activeById = new HashMap<>();
        Map<String, Product> activeByCode = new HashMap<>();
        if (liveProducts != null) {
            for (Product p : liveProducts) {
                if (p == null || p.getStockOwnerId() != null) {
                    continue;
                }
                if (p.getId() != null) {
                    activeById.put(p.getId(), p);
                }
                if (StrUtil.isNotBlank(p.getSkuCode())) {
                    activeByCode.put(p.getSkuCode().trim(), p);
                }
            }
        }
        for (ImportBatch batch : candidates) {
            try {
                cn.hutool.json.JSONObject obj = JSONUtil.parseObj(batch.getColumnMapJson());
                cn.hutool.json.JSONArray arr = obj.getJSONArray("autoCreatedProducts");
                if (arr == null || arr.isEmpty()) {
                    continue;
                }
                cn.hutool.json.JSONArray filtered = new cn.hutool.json.JSONArray();
                for (int i = 0; i < arr.size(); i++) {
                    cn.hutool.json.JSONObject item = arr.getJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    Long pid = item.getLong("productId");
                    String code = item.getStr("skuCode");
                    Product live = pid != null ? activeById.get(pid) : null;
                    if (live == null && StrUtil.isNotBlank(code)) {
                        live = activeByCode.get(code.trim());
                    }
                    if (live == null) {
                        continue;
                    }
                    cn.hutool.json.JSONObject keep = new cn.hutool.json.JSONObject();
                    keep.set("productId", live.getId());
                    keep.set("skuCode", live.getSkuCode());
                    keep.set("productName", live.getProductName());
                    boolean hasBoxSpec = live.getBoxSpec() != null && live.getBoxSpec().signum() > 0;
                    boolean hasRefCost = live.getRefCost() != null && live.getRefCost().signum() > 0;
                    boolean hasRefPrice = live.getRefPrice() != null && live.getRefPrice().signum() > 0;
                    keep.set("alreadyCreated", true);
                    keep.set("hasBoxSpec", hasBoxSpec);
                    keep.set("hasRefCost", hasRefCost);
                    keep.set("hasRefPrice", hasRefPrice);
                    keep.set("boxSpec", hasBoxSpec ? live.getBoxSpec() : null);
                    keep.set("refCost", hasRefCost ? live.getRefCost() : null);
                    keep.set("refPrice", hasRefPrice ? live.getRefPrice() : null);
                    keep.set("configured", hasBoxSpec && hasRefCost);
                    filtered.add(keep);
                }
                obj.set("autoCreatedProducts", filtered);
                batch.setColumnMapJson(obj.toString());
            } catch (Exception ignored) {
                // 保持原样
            }
        }
    }

    /**
     * 删除导入批次并自动级联清除该批关联业务数据(销售记录/补货转移单/库存流水/机器快照等),
     * 使经营驾驶舱与报表数据同步减少;商品/别名类主档案批次仅隐藏历史,保留商品档案与别名。
     * 若关联数据已被下游引用(如平台已结算/已红冲/已付款),则整笔事务拒绝删除并列出引用。
     */
    @Transactional(rollbackFor = Exception.class)
    public RollbackResp deleteBatch(Long batchId, String operator) {
        ImportBatch batch = mustGetBatch(batchId);
        if (ImportBatch.STATUS_PROCESSING.equals(batch.getBatchStatus())) {
            throw new BizException("批次正在处理中,请等待导入完成后再删除");
        }
        if (Integer.valueOf(ImportBatch.HISTORY_HIDDEN).equals(batch.getStatus())) {
            RollbackResp noop = new RollbackResp();
            noop.setSuccess(true);
            return noop;
        }
        RollbackResp cascade = new RollbackResp();
        cascade.setSuccess(true);
        boolean cascadeType = ImportBatch.TYPE_SALE.equals(batch.getFileType())
                || ImportBatch.TYPE_INITIAL_SALE.equals(batch.getFileType())
                || ImportBatch.TYPE_REPLENISH.equals(batch.getFileType())
                || ImportBatch.TYPE_INITIAL_PURCHASE.equals(batch.getFileType());
        if (cascadeType && ImportBatch.STATUS_IMPORTED.equals(batch.getBatchStatus())) {
            cascade = rollback(batchId, operator);
            if (!cascade.isSuccess()) {
                throw new BizException("无法删除该导入批次,相关数据已被下游引用:"
                        + String.join(";", cascade.getBlockers()));
            }
        }
        int changed = batchMapper.update(null, new LambdaUpdateWrapper<ImportBatch>()
                .eq(ImportBatch::getId, batchId)
                .eq(ImportBatch::getStatus, ImportBatch.HISTORY_VISIBLE)
                .ne(ImportBatch::getBatchStatus, ImportBatch.STATUS_PROCESSING)
                .set(ImportBatch::getStatus, ImportBatch.HISTORY_HIDDEN)
                .set(ImportBatch::getUpdateUser, IMPORT_USER));
        if (changed > 0) {
            opLogService.record(operator, "删除批次及关联数据", "import_batch", batchId,
                    batch, batchMapper.selectById(batchId));
        }
        return cascade;
    }

    public Page<ImportError> pageErrors(Long batchId, long current, long size) {
        return errorMapper.selectPage(new Page<>(current, size),
                new LambdaQueryWrapper<ImportError>()
                        .eq(ImportError::getBatchId, batchId)
                        .orderByAsc(ImportError::getRowNo));
    }

    // ============================== 整批回滚 ==============================

    /**
     * 整批回滚:撤销该批产生的 sale_record / 转移单 / 库存流水 / 机器快照。
     * 已被下游引用(结算回填/红冲/预挂单冲抵)→ 拒绝并列出引用。
     * sale_record 物理删除(uk 是物理约束,逻辑删会挡住重新导入);原始文件仍在归档,op_log 留痕。
     */
    @Transactional(rollbackFor = Exception.class)
    public RollbackResp rollback(Long batchId, String operator) {
        ImportBatch batch = mustGetBatch(batchId);
        if (!ImportBatch.STATUS_IMPORTED.equals(batch.getBatchStatus())) {
            throw new BizException("批次[" + batch.getBatchNo() + "]状态为「" + batch.getBatchStatus() + "」,只有「已导入」可回滚");
        }
        RollbackResp resp = new RollbackResp();

        if (ImportBatch.TYPE_PRODUCT_LIST.equals(batch.getFileType())
                || ImportBatch.TYPE_INITIAL_PRODUCT.equals(batch.getFileType())) {
            throw new BizException("商品/别名类导入不支持整批回滚(别名绑一次终身生效);如需调整请到「商品档案 → 别名管理」逐条解绑");
        }

        boolean saleLike = ImportBatch.TYPE_SALE.equals(batch.getFileType())
                || ImportBatch.TYPE_INITIAL_SALE.equals(batch.getFileType());
        boolean docLike = ImportBatch.TYPE_REPLENISH.equals(batch.getFileType())
                || ImportBatch.TYPE_INITIAL_PURCHASE.equals(batch.getFileType());

        if (saleLike) {
            // 下游引用检查:已被平台结算单核销的销售记录不许撤
            List<SaleRecord> settled = saleRecordMapper.selectList(new LambdaQueryWrapper<SaleRecord>()
                    .eq(SaleRecord::getImportBatchId, batchId).isNotNull(SaleRecord::getSettlementId));
            if (!settled.isEmpty()) {
                resp.setSuccess(false);
                for (SaleRecord s : settled.subList(0, Math.min(10, settled.size()))) {
                    resp.getBlockers().add("订单[" + s.getOrderNo() + "]已被结算单[" + s.getSettlementId() + "]核销");
                }
                if (settled.size() > 10) {
                    resp.getBlockers().add("……共 " + settled.size() + " 条已核销记录");
                }
                return resp;
            }
            int removed = saleRecordMapper.delete(new LambdaQueryWrapper<SaleRecord>()
                    .eq(SaleRecord::getImportBatchId, batchId));
            queryMapper.ignorePendingAliasesByBatch(batchId);
            errorMapper.update(null, new LambdaUpdateWrapper<ImportError>()
                    .eq(ImportError::getBatchId, batchId)
                    .eq(ImportError::getResolveStatus, "待处理")
                    .set(ImportError::getResolveStatus, "已忽略"));
            resp.setSaleRemoved(removed);
        }

        if (docLike) {
            List<DocHead> docs = docHeadMapper.selectList(new LambdaQueryWrapper<DocHead>()
                    .eq(DocHead::getImportBatchId, batchId));
            List<Long> docIds = docs.stream().map(DocHead::getId).collect(Collectors.toList());
            if (!docIds.isEmpty()) {
                // 下游引用①:被红冲过
                List<DocHead> redRefs = docHeadMapper.selectList(new LambdaQueryWrapper<DocHead>()
                        .in(DocHead::getRedFlushOf, docIds));
                for (DocHead d : redRefs) {
                    resp.getBlockers().add("单据已被红冲单[" + d.getDocNo() + "]引用");
                }
                // 下游引用②:冲抵过手工预挂单(预挂单已作废,撤导入单会让手工账凭空消失)
                List<DocHead> matchedRefs = docHeadMapper.selectList(new LambdaQueryWrapper<DocHead>()
                        .in(DocHead::getMatchedDocId, docIds));
                for (DocHead d : matchedRefs) {
                    resp.getBlockers().add("手工预挂单[" + d.getDocNo() + "]已被本批冲抵,请先人工处理该单");
                }
                // 下游引用③(M3-9 P0-3):应付链——来源单据挂着的结算单已付款/已进应付流程 → 拒绝,
                // 指引走红冲连锁(它会正确生成应付红字);仅[待确认无付款]的在下方随回滚同事务作废
                resp.getBlockers().addAll(settleBillService.importRollbackBlockers(docIds));
                if (!resp.getBlockers().isEmpty()) {
                    resp.setSuccess(false);
                    return resp;
                }
                // 应付链连锁:待确认无付款的结算单作废 + 释放已带入抵扣(同事务)
                resp.setSettleBillsVoided(settleBillService.voidUnpaidOnImportRollback(
                        docIds, batch.getBatchNo(), IMPORT_USER, operator));

                // 反做:库存流水物理删 + 机器快照删 + 单据作废(导入中心特权通道,绕状态机,op_log 留痕)
                List<StockLedger> ledgers = stockLedgerMapper.selectList(new LambdaQueryWrapper<StockLedger>()
                        .in(StockLedger::getDocId, docIds));
                Set<String> snapKeys = new HashSet<>();
                for (StockLedger l : ledgers) {
                    if (StockLedger.LOC_MACHINE.equals(l.getLocationType())) {
                        snapKeys.add(l.getMachineId() + "\u0001" + l.getBizTime());
                    }
                }
                int ledgerRemoved = stockLedgerMapper.delete(new LambdaQueryWrapper<StockLedger>()
                        .in(StockLedger::getDocId, docIds));
                int snapRemoved = snapshotMapper.delete(new LambdaQueryWrapper<MachineStockSnapshot>()
                        .eq(MachineStockSnapshot::getImportBatchId, batch.getId()));
                for (String key : snapKeys) {
                    String[] parts = key.split("\u0001");
                    snapRemoved += snapshotMapper.delete(new LambdaQueryWrapper<MachineStockSnapshot>()
                            .eq(MachineStockSnapshot::getMachineId, Long.valueOf(parts[0]))
                            .eq(MachineStockSnapshot::getSnapshotTime, LocalDateTime.parse(parts[1]))
                            .eq(MachineStockSnapshot::getSnapshotSource, "补货记录")
                            .isNull(MachineStockSnapshot::getImportBatchId));
                }
                for (DocHead d : docs) {
                    String before = JSONUtil.toJsonStr(d);
                    d.setDocStatus(DocStatus.VOID);
                    d.setRemark(StrUtil.nullToEmpty(d.getRemark()) + "|整批回滚 " + batch.getBatchNo());
                    docHeadMapper.updateById(d);
                    opLogService.record(operator, "整批回滚-单据作废", "doc_head", d.getId(), before, d);
                }
                resp.setDocsVoided(docs.size());
                resp.setLedgerRemoved(ledgerRemoved);
                resp.setSnapshotRemoved(snapRemoved);
            }
        }

        batch.setBatchStatus(ImportBatch.STATUS_ROLLED_BACK);
        batch.setUpdateUser(IMPORT_USER);
        // 只改回滚字段,避免把回滚前读取的 status 写回,恢复并发删除的历史记录。
        batchMapper.update(null, new LambdaUpdateWrapper<ImportBatch>()
                .eq(ImportBatch::getId, batchId)
                .set(ImportBatch::getBatchStatus, ImportBatch.STATUS_ROLLED_BACK)
                .set(ImportBatch::getUpdateUser, IMPORT_USER));
        opLogService.record(operator, "整批回滚", "import_batch", batchId, null, batch);
        resp.setSuccess(true);
        return resp;
    }

    // ============================== 重处理待绑定行 ==============================

    /**
     * 绑定后回补:扫该批 product_id 为空的销售行,用最新 sku_alias 重新匹配(条码为主/名称兜底),
     * 命中则回填 product_id + 成本快照。
     */
    @Transactional(rollbackFor = Exception.class)
    public ReprocessResp reprocessPending(Long batchId, String operator) {
        ImportBatch batch = mustGetBatch(batchId);
        if (!ImportBatch.TYPE_SALE.equals(batch.getFileType())
                && !ImportBatch.TYPE_INITIAL_SALE.equals(batch.getFileType())) {
            throw new BizException("只有「出货明细/期初-历史销售」批次支持重处理待绑定行(补货记录的未绑定行请重新导入原文件)");
        }
        List<SaleRecord> rows = saleRecordMapper.selectList(new LambdaQueryWrapper<SaleRecord>()
                .eq(SaleRecord::getImportBatchId, batchId).isNull(SaleRecord::getProductId));
        AliasMatcher.Session alias = aliasMatcher.openSession();
        Map<Long, BigDecimal> costCache = new HashMap<>();
        int rebound = 0;
        for (SaleRecord row : rows) {
            Long productId = alias.match(row.getAliasBarcodeRaw(), row.getAliasNameRaw());
            if (productId == null) {
                continue;
            }
            row.setProductId(productId);
            row.setCostAmount(costOf(costCache, productId, row.getQty()));
            row.setUpdateUser(IMPORT_USER);
            saleRecordMapper.updateById(row);
            rebound++;
        }
        opLogService.record(operator, "重处理待绑定行", "import_batch", batchId, null,
                "扫描" + rows.size() + " 回补" + rebound);
        ReprocessResp resp = new ReprocessResp();
        resp.setScanned(rows.size());
        resp.setRebound(rebound);
        resp.setStillPending(rows.size() - rebound);
        return resp;
    }

    /**
     * 汇总尚未绑定到商品档案的销售记录(product_id IS NULL),按销售原始商品名+条码聚合，
     * 供报表中点击「(未绑定商品)」查看具体品名与订单，并一键补绑回补。
     */
    public List<ImportDtos.UnboundSaleGroup> listUnboundSales(String month) {
        LambdaQueryWrapper<SaleRecord> qw = new LambdaQueryWrapper<SaleRecord>()
                .isNull(SaleRecord::getProductId)
                .ne(SaleRecord::getOrderType, "测试")
                .apply("is_deleted = 0")
                .orderByDesc(SaleRecord::getBizTime);
        if (StrUtil.isNotBlank(month) && !"累计".equals(month.trim())) {
            qw.eq(SaleRecord::getBizPeriod, month.trim());
        }
        List<SaleRecord> rows = saleRecordMapper.selectList(qw);
        Map<String, ImportDtos.UnboundSaleGroup> map = new LinkedHashMap<>();
        for (SaleRecord r : rows) {
            String name = r.getAliasNameRaw() == null ? "" : r.getAliasNameRaw().trim();
            String code = r.getAliasCodeRaw() == null ? "" : r.getAliasCodeRaw().trim();
            String barcode = r.getAliasBarcodeRaw() == null ? "" : r.getAliasBarcodeRaw().trim();
            String key = name + "\u0001" + barcode;
            ImportDtos.UnboundSaleGroup g = map.computeIfAbsent(key, k -> {
                ImportDtos.UnboundSaleGroup item = new ImportDtos.UnboundSaleGroup();
                item.setAliasNameRaw(name);
                item.setAliasCodeRaw(code);
                item.setAliasBarcodeRaw(barcode);
                return item;
            });
            if (StrUtil.isBlank(g.getAliasCodeRaw()) && StrUtil.isNotBlank(code)) {
                g.setAliasCodeRaw(code);
            }
            g.setRowCount(g.getRowCount() + 1);
            if (r.getQty() != null) {
                g.setTotalQty(g.getTotalQty().add(r.getQty()));
            }
            if (r.getAmountReceived() != null) {
                g.setTotalAmount(g.getTotalAmount().add(r.getAmountReceived()));
            }
            if (r.getBizTime() != null) {
                String t = DT.format(r.getBizTime());
                if (g.getFirstBizTime() == null || t.compareTo(g.getFirstBizTime()) < 0) {
                    g.setFirstBizTime(t);
                }
                if (g.getLastBizTime() == null || t.compareTo(g.getLastBizTime()) > 0) {
                    g.setLastBizTime(t);
                }
            }
            if (StrUtil.isNotBlank(r.getOrderNo()) && g.getSampleOrders().size() < 3
                    && !g.getSampleOrders().contains(r.getOrderNo())) {
                g.getSampleOrders().add(r.getOrderNo());
            }
        }
        List<ImportDtos.UnboundSaleGroup> list = new ArrayList<>(map.values());
        for (ImportDtos.UnboundSaleGroup g : list) {
            g.setTotalAmount(g.getTotalAmount().setScale(2, RoundingMode.HALF_UP));
            if (g.getTotalQty().signum() > 0) {
                g.setAvgPrice(g.getTotalAmount().divide(g.getTotalQty(), 2, RoundingMode.HALF_UP));
            }
        }
        list.sort((a, b) -> {
            int cmp = b.getTotalAmount().compareTo(a.getTotalAmount());
            if (cmp != 0) return cmp;
            return b.getTotalQty().compareTo(a.getTotalQty());
        });
        return list;
    }

    /**
     * 一键补绑未绑定销售商品：写入 sku_alias（后续导入自动识别）并立即回补全部同类历史销售记录的 product_id 与成本。
     */
    @Transactional(rollbackFor = Exception.class)
    public ImportDtos.BindUnboundSaleResp bindUnboundSales(ImportDtos.BindUnboundSaleReq req, String operator) {
        Product target = productMapper.selectById(req.getProductId());
        if (target == null) {
            throw new BizException("目标商品不存在，请刷新后重选");
        }
        if (target.getStockOwnerId() != null) {
            Product owner = productMapper.selectById(target.getStockOwnerId());
            if (owner == null) {
                throw new BizException("目标商品已归入共用库存，请选择主库存商品");
            }
            target = owner;
        }
        String rawName = req.getAliasNameRaw() == null ? "" : req.getAliasNameRaw().trim();
        String rawCode = req.getAliasCodeRaw() == null ? "" : req.getAliasCodeRaw().trim();
        String rawBarcode = req.getAliasBarcodeRaw() == null ? "" : req.getAliasBarcodeRaw().trim();
        if (rawName.isEmpty() && rawCode.isEmpty() && rawBarcode.isEmpty()) {
            throw new BizException("缺少原始商品名称或编码，无法绑定");
        }
        // 写入别名，确保后续导入自动识别
        if (!rawName.isEmpty()) {
            Dtos.BindAliasReq byName = new Dtos.BindAliasReq();
            byName.setProductId(target.getId());
            byName.setAliasCode(SalesProductService.aliasCode(rawName));
            byName.setAliasBarcode("");
            byName.setAliasName(rawName);
            byName.setBindSource("报表未绑定补绑");
            aliasService.bind(byName, operator);
        }
        if (!rawCode.isEmpty() || !rawBarcode.isEmpty()) {
            Dtos.BindAliasReq byCode = new Dtos.BindAliasReq();
            byCode.setProductId(target.getId());
            byCode.setAliasCode(rawCode.isEmpty() ? SalesProductService.aliasCode(rawName) : rawCode);
            byCode.setAliasBarcode(rawBarcode);
            byCode.setAliasName(rawName.isEmpty() ? target.getProductName() : rawName);
            byCode.setBindSource("报表未绑定补绑");
            aliasService.bind(byCode, operator);
        }

        // 回补全部同类未绑定历史销售记录
        List<SaleRecord> unbound = saleRecordMapper.selectList(new LambdaQueryWrapper<SaleRecord>()
                .isNull(SaleRecord::getProductId)
                .apply("is_deleted = 0"));
        Map<Long, BigDecimal> costCache = new HashMap<>();
        int updated = 0;
        for (SaleRecord row : unbound) {
            String rName = row.getAliasNameRaw() == null ? "" : row.getAliasNameRaw().trim();
            String rBarcode = row.getAliasBarcodeRaw() == null ? "" : row.getAliasBarcodeRaw().trim();
            if (!rName.equals(rawName) || !rBarcode.equals(rawBarcode)) {
                continue;
            }
            row.setProductId(target.getId());
            row.setCostAmount(costOf(costCache, target.getId(), row.getQty()));
            row.setUpdateUser(IMPORT_USER);
            saleRecordMapper.updateById(row);
            updated++;
        }
        opLogService.record(operator, "报表未绑定补绑", "product", target.getId(), rawName,
                "目标=" + target.getSkuCode() + " 回补=" + updated);
        ImportDtos.BindUnboundSaleResp resp = new ImportDtos.BindUnboundSaleResp();
        resp.setUpdatedRows(updated);
        resp.setTargetSkuCode(target.getSkuCode());
        resp.setTargetProductName(target.getProductName());
        return resp;
    }

    // ============================== 改价侦测 ==============================

    /** 改价待确认清单(P2-9):行成交价 ≠ product.ref_price;档案没参考价(NULL)不算改价 */
    public List<PriceChange> listPriceChanges(Long batchId) {
        ImportBatch batch = mustGetBatch(batchId);
        List<PriceChange> result = new ArrayList<>();
        if (ImportBatch.TYPE_SALE.equals(batch.getFileType())) {
            for (Map<String, Object> row : queryMapper.salePriceGroups(batchId)) {
                Object refObj = row.get("refPrice");
                if (refObj == null) {
                    continue;
                }
                BigDecimal ref = new BigDecimal(refObj.toString());
                BigDecimal latest = new BigDecimal(row.get("latestPrice").toString());
                if (ref.compareTo(latest) == 0) {
                    continue;
                }
                PriceChange pc = new PriceChange();
                pc.setProductId(((Number) row.get("productId")).longValue());
                pc.setSkuCode((String) row.get("skuCode"));
                pc.setProductName((String) row.get("productName"));
                pc.setRefPrice(ref);
                pc.setNewPrice(latest);
                pc.setRowCount(((Number) row.get("rowCount")).longValue());
                result.add(pc);
            }
        } else if (ImportBatch.TYPE_PRODUCT_LIST.equals(batch.getFileType())) {
            // 商品列表通道:重读归档文件比对售价(已绑条码的商品)
            File archive = batch.getArchivePath() == null ? null : new File(batch.getArchivePath());
            if (archive == null || !archive.exists()) {
                return result;
            }
            Map<String, Product> productByBarcode = new HashMap<>();
            for (Product p : productMapper.selectList(new LambdaQueryWrapper<Product>()
                    .isNotNull(Product::getBarcode).ne(Product::getBarcode, ""))) {
                productByBarcode.put(p.getBarcode(), p);
            }
            ParsedSheet sheet = excelParser.parse(new ByteArrayInputStream(FileUtil.readBytes(archive)));
            for (ParsedSheet.Row row : sheet.getRows()) {
                String barcode = row.get("商品条形码");
                String priceText = row.get("售价");
                if (barcode == null || priceText == null) {
                    continue;
                }
                Product p = productByBarcode.get(barcode);
                if (p == null || p.getRefPrice() == null) {
                    continue;
                }
                BigDecimal newPrice;
                try {
                    newPrice = new BigDecimal(priceText);
                } catch (NumberFormatException e) {
                    continue;
                }
                if (p.getRefPrice().compareTo(newPrice) == 0) {
                    continue;
                }
                PriceChange pc = new PriceChange();
                pc.setProductId(p.getId());
                pc.setSkuCode(p.getSkuCode());
                pc.setProductName(p.getProductName());
                pc.setRefPrice(p.getRefPrice());
                pc.setNewPrice(newPrice);
                pc.setRowCount(1);
                result.add(pc);
            }
        }
        return result;
    }

    /** 确认改价:更新档案参考价 + 写 price_log(change_source=导入侦测,喂定价 PDCA) */
    @Transactional(rollbackFor = Exception.class)
    public int confirmPriceChanges(Long batchId, PriceConfirmReq req, String operator) {
        mustGetBatch(batchId);
        int updated = 0;
        for (PriceConfirmReq.Item item : req.getItems()) {
            Product product = productMapper.selectById(item.getProductId());
            if (product == null) {
                throw new BizException("商品不存在:id=" + item.getProductId());
            }
            BigDecimal old = product.getRefPrice();
            if (old != null && old.compareTo(item.getNewPrice()) == 0) {
                continue;
            }
            productMapper.update(null, new LambdaUpdateWrapper<Product>()
                    .eq(Product::getId, product.getId())
                    .set(Product::getRefPrice, item.getNewPrice())
                    .set(Product::getUpdateUser, IMPORT_USER));
            PriceLog log = new PriceLog();
            log.setProductId(product.getId());
            log.setOldPrice(old);
            log.setNewPrice(item.getNewPrice());
            log.setChangeSource("导入侦测");
            log.setImportBatchId(batchId);
            log.setEffectDate(LocalDate.now());
            log.setConfirmBy(IMPORT_USER);
            log.setCreateUser(IMPORT_USER);
            priceLogMapper.insert(log);
            opLogService.record(operator, "确认改价", "product", product.getId(),
                    old, item.getNewPrice());
            updated++;
        }
        return updated;
    }

    // ============================== 内部工具 ==============================

    private ImportBatch mustGetBatch(Long batchId) {
        ImportBatch batch = batchMapper.selectById(batchId);
        if (batch == null) {
            throw new BizException("导入批次不存在:" + batchId);
        }
        return batch;
    }

    private Map<String, Long> loadMachines() {
        Map<String, Long> map = new HashMap<>();
        for (Machine m : machineMapper.selectList(null)) {
            map.put(m.getDeviceId(), m.getId());
        }
        return map;
    }

    /** 订单类型规整:后台「正常订单/退款订单/兑换订单/测试订单」→ 五枚举 */
    static String normalizeOrderType(String raw) {
        if (raw == null) {
            return "正常";
        }
        if (raw.contains("退款")) {
            return "退款";
        }
        if (raw.contains("兑换")) {
            return "兑换";
        }
        if (raw.contains("测试")) {
            return "测试";
        }
        return "正常";
    }

    /** 成本快照 = 全期加权单价 × 数量;无采购史 NULL(禁 0 加权,§13 场景7) */
    private BigDecimal costOf(Map<Long, BigDecimal> cache, Long productId, BigDecimal qty) {
        BigDecimal unit = costOf1(cache, productId);
        return unit == null ? null : unit.multiply(qty).setScale(2, RoundingMode.HALF_UP);
    }

    private BigDecimal costOf1(Map<Long, BigDecimal> cache, Long productId) {
        if (productId == null) {
            return null;
        }
        if (!cache.containsKey(productId)) {
            cache.put(productId, queryMapper.weightedCost(productId));
        }
        return cache.get(productId);
    }

    private void recordError(Long batchId, ParsedSheet.Row row, String type, String msg) {
        ImportError err = new ImportError();
        err.setBatchId(batchId);
        err.setRowNo(row.getRowNo());
        err.setRawContent(JSONUtil.toJsonStr(row.getCells()));
        err.setErrorType(type);
        err.setErrorMsg(StrUtil.maxLength(msg, 480));
        err.setResolveStatus("待处理");
        err.setCreateUser(IMPORT_USER);
        errorMapper.insert(err);
    }

    private static String required(ParsedSheet.Row row, String header) {
        String v = row.get(header);
        if (v == null) {
            throw new RowException(ImportError.TYPE_FORMAT, "「" + header + "」为空");
        }
        return v;
    }

    private static BigDecimal parseDecimal(String text, String field) {
        try {
            return new BigDecimal(text.replace(",", ""));
        } catch (NumberFormatException e) {
            throw new RowException(ImportError.TYPE_FORMAT, "「" + field + "」不是数字:" + text);
        }
    }

    /** 出货时间是文本(数据字典脏点①),兼容 yyyy-MM-dd HH:mm:ss / yyyy/M/d H:m:s / 无秒 */
    private static LocalDateTime parseDateTime(String text, String field) {
        String t = text.replace('/', '-').trim();
        List<DateTimeFormatter> fmts = Arrays.asList(
                DT,
                DateTimeFormatter.ofPattern("yyyy-M-d H:m:s"),
                DateTimeFormatter.ofPattern("yyyy-M-d H:m"),
                DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"));
        for (DateTimeFormatter f : fmts) {
            try {
                return LocalDateTime.parse(t, f);
            } catch (Exception ignore) {
                // 试下一种
            }
        }
        throw new RowException(ImportError.TYPE_FORMAT, "「" + field + "」时间格式无法识别:" + text);
    }

    private static String[][] specOf(String fileType) {
        if (fileType == null) {
            throw new BizException("导入类型不能为空");
        }
        switch (fileType) {
            case ImportBatch.TYPE_SALE:
                return SALE_COLS;
            case ImportBatch.TYPE_REPLENISH:
                return REPLENISH_COLS;
            case ImportBatch.TYPE_PRODUCT_LIST:
                return PRODUCT_LIST_COLS;
            default:
                throw new BizException("不支持的导入类型:" + fileType + "(可选:出货明细/系统补货记录/商品列表)");
        }
    }

    /** 行级错误(带类型),被捕获后进 import_error */
    private static class RowException extends RuntimeException {
        final String errorType;

        RowException(String errorType, String message) {
            super(message);
            this.errorType = errorType;
        }
    }
}
