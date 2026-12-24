package top.aole.vend.modules.ai.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.time.LocalDateTime;

@Data
@TableName("yc_vend_ai_feedback")
public class AiFeedback implements Serializable {

    private static final long serialVersionUID = 1L;

    public static final String ACT_ACCEPT = "ACCEPT";
    public static final String ACT_EDIT = "EDIT";
    public static final String ACT_OVERRIDE = "OVERRIDE";
    public static final String ACT_REVOKE = "REVOKE";

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;
    private String scene;
    private Long llmCallId;
    private String refType;
    private String refId;
    private String actionType;
    private String reasonCode;
    private String reasonNote;
    private String beforeValue;
    private String afterValue;
    private String operator;
    private LocalDateTime createTime;

    @TableLogic
    private Integer isDeleted;
}
