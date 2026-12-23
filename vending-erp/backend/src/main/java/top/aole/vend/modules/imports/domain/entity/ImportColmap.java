package top.aole.vend.modules.imports.domain.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;
import top.aole.vend.modules.basedata.domain.entity.BaseEntity;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("yc_vend_import_colmap")
public class ImportColmap extends BaseEntity {
    private String fileType;
    private String headerMd5;
    private String headersJson;
    private String columnMapJson;
    private Integer hitCount;
}
