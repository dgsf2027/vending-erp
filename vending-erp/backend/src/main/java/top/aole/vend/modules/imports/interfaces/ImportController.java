package top.aole.vend.modules.imports.interfaces;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import top.aole.vend.common.exception.BizException;
import top.aole.vend.common.result.R;
import top.aole.vend.modules.basedata.interfaces.Operators;
import top.aole.vend.modules.imports.dto.ImportDtos;
import top.aole.vend.modules.imports.domain.entity.ImportBatch;
import top.aole.vend.modules.imports.domain.entity.ImportError;
import top.aole.vend.modules.imports.service.ImportService;
import top.aole.vend.modules.imports.service.ImportFixService;
import top.aole.vend.modules.imports.service.ImportArchiveService;
import top.aole.vend.modules.imports.service.SalesDataClearService;

import javax.validation.Valid;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/**
 * 导入中心接口(M1-3):三通道两步式(上传预览 → 确认入账)+ 批次/错误/回滚/重处理/改价。
 */
@Api(tags = "导入中心 · 三通道")
@RestController
@RequestMapping("/v1/imports")
@RequiredArgsConstructor
public class ImportController {

    private final ImportService importService;
    private final ImportFixService importFixService;
    private final ImportArchiveService importArchiveService;
    private final SalesDataClearService salesDataClearService;

    @ApiOperation("导入自愈:AI 猜列映射(厂家改模板→期望列对到实际表头)")
    @PostMapping("/fix/suggest")
    public R<ImportDtos.FixSuggestResp> fixSuggest(@Valid @RequestBody ImportDtos.FixSuggestReq req) {
        return R.ok(importFixService.suggest(req.getToken(), req.isForce()));
    }

    @ApiOperation("导入自愈:按确认的列映射重新校验预览(不重传文件)")
    @PostMapping("/fix/apply")
    public R<ImportDtos.PreviewResp> fixApply(@Valid @RequestBody ImportDtos.FixApplyReq req) {
        return R.ok(importFixService.applyAndRemember(req.getToken(), req.getColumnMap()));
    }

    @ApiOperation("取批次失败行(带原始数据,供修改)")
    @GetMapping("/batches/{id}/failed-rows")
    public R<ImportDtos.FailedRowsResp> failedRows(@PathVariable Long id) {
        return R.ok(importService.failedRows(id));
    }

    @ApiOperation("修改失败行后重新导入(建修正批次)")
    @PostMapping("/batches/{id}/refix")
    public R<ImportDtos.CommitResp> refix(@PathVariable Long id,
                                          @Valid @RequestBody ImportDtos.RefixReq req,
                                          @RequestHeader(value = Operators.HEADER, required = false) String userName) {
        return R.ok(importService.refix(id, req.getRows(), Operators.resolve(userName)));
    }

    @ApiOperation("第①步:上传解析预览(前20行+列映射校验,未入账)")
    @PostMapping("/upload")
    public R<ImportDtos.PreviewResp> upload(@RequestParam("fileType") String fileType,
                                            @RequestParam("file") MultipartFile file) {
        if (file.isEmpty()) {
            throw new BizException("文件为空");
        }
        try {
            return R.ok(importService.upload(fileType, file.getOriginalFilename(), file.getBytes()));
        } catch (IOException e) {
            throw new BizException("读文件失败:" + e.getMessage());
        }
    }

    @ApiOperation("第②步:确认入账(按 token 取回暂存文件,真正处理)")
    @PostMapping("/confirm")
    public R<ImportDtos.CommitResp> confirm(@Valid @RequestBody ImportDtos.ConfirmReq req,
                                            @RequestHeader(value = Operators.HEADER, required = false) String userName) {
        return R.ok(importService.confirm(req.getToken(), Operators.resolve(userName)));
    }

    @ApiOperation("批次历史分页")
    @GetMapping("/batches")
    public R<Page<ImportBatch>> batches(@RequestParam(defaultValue = "1") long current,
                                        @RequestParam(defaultValue = "20") long size,
                                        @RequestParam(required = false) String fileType) {
        return R.ok(importService.pageBatches(current, size, fileType));
    }

    @ApiOperation("查看批次归档原表(按工作表、原始行号分页,支持关键字搜索)")
    @GetMapping("/batches/{id}/file-preview")
    public R<ImportDtos.FilePreviewResp> filePreview(@PathVariable Long id,
                                                    @RequestParam(defaultValue = "0") int sheetIndex,
                                                    @RequestParam(defaultValue = "1") long current,
                                                    @RequestParam(defaultValue = "50") int size,
                                                    @RequestParam(required = false) String keyword,
                                                    HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        return R.ok(importArchiveService.preview(id, sheetIndex, current, size, keyword));
    }

    @ApiOperation("下载批次归档原文件")
    @GetMapping("/batches/{id}/file")
    public ResponseEntity<Resource> file(@PathVariable Long id) {
        ImportArchiveService.ArchivedFile archive = importArchiveService.file(id);
        try {
            Resource resource = new InputStreamResource(Files.newInputStream(archive.getPath()));
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .contentLength(archive.getSize())
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                            .filename(archive.getFileName(), StandardCharsets.UTF_8).build().toString())
                    .body(resource);
        } catch (IOException e) {
            throw new BizException("原始文件暂时无法读取，请稍后重试");
        }
    }

    @ApiOperation("删除导入批次并自动清除关联业务数据(销售/补货/库存流水等)")
    @DeleteMapping("/batches/{id}")
    public R<ImportDtos.RollbackResp> deleteBatch(@PathVariable Long id,
                                                  @RequestHeader(value = Operators.HEADER, required = false) String userName) {
        return R.ok(importService.deleteBatch(id, Operators.resolve(userName)));
    }

    @ApiOperation("批次行级错误分页")
    @GetMapping("/batches/{id}/errors")
    public R<Page<ImportError>> errors(@PathVariable Long id,
                                       @RequestParam(defaultValue = "1") long current,
                                       @RequestParam(defaultValue = "50") long size) {
        return R.ok(importService.pageErrors(id, current, size));
    }

    @ApiOperation("整批回滚(下游已引用则拒绝并列出引用)")
    @PostMapping("/batches/{id}/rollback")
    public R<ImportDtos.RollbackResp> rollback(@PathVariable Long id,
                                               @RequestHeader(value = Operators.HEADER, required = false) String userName) {
        return R.ok(importService.rollback(id, Operators.resolve(userName)));
    }

    @ApiOperation("重处理该批待绑定行(绑定后回补 product_id + 成本)")
    @PostMapping("/batches/{id}/reprocess")
    public R<ImportDtos.ReprocessResp> reprocess(@PathVariable Long id,
                                                 @RequestHeader(value = Operators.HEADER, required = false) String userName) {
        return R.ok(importService.reprocessPending(id, Operators.resolve(userName)));
    }

    @ApiOperation("查看未绑定商品的销售明细分组(供报表点开核对)")
    @GetMapping("/unbound-sales")
    public R<List<ImportDtos.UnboundSaleGroup>> unboundSales(@RequestParam(required = false) String month) {
        return R.ok(importService.listUnboundSales(month));
    }

    @ApiOperation("一键补绑未绑定销售商品并回补历史销售记录")
    @PostMapping("/unbound-sales/bind")
    public R<ImportDtos.BindUnboundSaleResp> bindUnboundSales(
            @Valid @RequestBody ImportDtos.BindUnboundSaleReq req,
            @RequestHeader(value = Operators.HEADER, required = false) String userName) {
        return R.ok(importService.bindUnboundSales(req, Operators.resolve(userName)));
    }

    @ApiOperation("改价待确认清单(行成交价≠档案参考价)")
    @GetMapping("/batches/{id}/price-changes")
    public R<List<ImportDtos.PriceChange>> priceChanges(@PathVariable Long id) {
        return R.ok(importService.listPriceChanges(id));
    }

    @ApiOperation("确认改价:更新档案参考价+写 price_log")
    @PostMapping("/batches/{id}/price-changes/confirm")
    public R<Integer> confirmPriceChanges(@PathVariable Long id,
                                          @Valid @RequestBody ImportDtos.PriceConfirmReq req,
                                          @RequestHeader(value = Operators.HEADER, required = false) String userName) {
        return R.ok(importService.confirmPriceChanges(id, req, Operators.resolve(userName)));
    }

    @ApiOperation("清空已导入销售数据前预览(统计记录数/批次数/涉及日期/已核销数)")
    @GetMapping("/sales/clear-preview")
    public R<ImportDtos.ClearSalesPreviewResp> clearSalesPreview() {
        return R.ok(salesDataClearService.preview());
    }

    @ApiOperation("清空已导入销售数据(物理删销售记录+回滚销售批次,保留商品/采购/库存/线下补录,需口令确认)")
    @PostMapping("/sales/clear")
    public R<ImportDtos.ClearSalesResp> clearSales(
            @Valid @RequestBody ImportDtos.ClearSalesReq req,
            @RequestHeader(value = Operators.HEADER, required = false) String userName) {
        return R.ok(salesDataClearService.clear(req, Operators.resolve(userName)));
    }
}
