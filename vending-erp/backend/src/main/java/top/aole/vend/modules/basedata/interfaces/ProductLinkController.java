package top.aole.vend.modules.basedata.interfaces;

import io.swagger.annotations.Api;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import top.aole.vend.common.result.R;
import top.aole.vend.modules.basedata.application.ProductLinkService;
import top.aole.vend.modules.basedata.domain.entity.Product;
import top.aole.vend.modules.report.service.ReportService;
import javax.validation.Valid;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import java.util.List;

@Api(tags="商品 · 关联已有商品")
@RestController @RequiredArgsConstructor
@RequestMapping("/v1/basedata/products/{id}/link")
public class ProductLinkController {
    private final ProductLinkService service;
    private final ReportService reportService;
    @Data public static class Request {
        @NotNull private Long targetId;
        @NotBlank private String token;
        private Boolean mergeHistory;
        private Long keepId;
    }
    @GetMapping("/candidates") public R<List<Product>> candidates(@PathVariable Long id){return R.ok(service.candidates(id));}
    @GetMapping("/preview") public R<ProductLinkService.Preview> preview(
            @PathVariable Long id,
            @RequestParam Long targetId,
            @RequestParam(defaultValue="false") boolean mergeHistory,
            @RequestParam(required=false) Long keepId){
        return R.ok(service.preview(id,targetId,mergeHistory,keepId));
    }
    @PostMapping public R<Void> link(@PathVariable Long id,@Valid @RequestBody Request req,
            @RequestHeader(value=Operators.HEADER,required=false) String userName){
        String operator=Operators.resolve(userName);
        boolean mergeHistory=Boolean.TRUE.equals(req.getMergeHistory());
        service.link(id,req.getTargetId(),req.getToken(),operator,mergeHistory,req.getKeepId());
        if(mergeHistory) {
            reportService.recalc(operator);
        }
        return R.ok();
    }
}
