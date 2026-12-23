package top.aole.vend.modules.ai.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@TableName("yc_vend_ai_policy")
public class AiPolicy implements Serializable {

    private static final long serialVersionUID = 1L;

    public static final String MODE_OFF = "OFF";
    public static final String MODE_SHADOW = "SHADOW";
    public static final String MODE_ENABLED = "ENABLED";

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;
    private String scene;
    private String rolloutMode;
    private Integer revokeWindowHours;
    private BigDecimal circuitBreakerRate;
    private Integer minSamples;
    private LocalDateTime trippedAt;
    private String tripReason;
    private String updatedBy;
    private LocalDateTime updateTime;

    @TableLogic
    private Integer isDeleted;
}
