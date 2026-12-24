-- =====================================================================
-- V1.0.107: AI-First 导入自愈表头列映射记忆表 (P0-3)
-- 目的: 用户确认一次厂家改版表头映射后,下次同表头指纹 0ms 自动命中,不再重复询问/调模型
-- 编码与排序规则: 沿用库默认 utf8mb4 (与全仓 V1.0.0~V1.0.106 所有 yc_vend_* 表一致,防 MySQL 8 JOIN 排序规则冲突)
-- =====================================================================

CREATE TABLE IF NOT EXISTS yc_vend_import_colmap (
    id              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    tenant_id       VARCHAR(64)  NOT NULL DEFAULT '000000' COMMENT '租户ID',
    file_type       VARCHAR(32)  NOT NULL COMMENT '文件类型(出货明细/系统补货记录/商品列表)',
    header_md5      VARCHAR(64)  NOT NULL COMMENT '排序表头MD5指纹',
    headers_json    TEXT         NOT NULL COMMENT '文件原始表头数组JSON',
    column_map_json TEXT         NOT NULL COMMENT '确认后的期望列->文件实际表头映射JSON',
    hit_count       INT          NOT NULL DEFAULT 1 COMMENT '复用命中次数',
    create_user     BIGINT       DEFAULT NULL COMMENT '创建人',
    create_dept     BIGINT       DEFAULT NULL COMMENT '创建部门',
    create_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_user     BIGINT       DEFAULT NULL COMMENT '更新人',
    update_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    status          TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '记录状态',
    is_deleted      TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    PRIMARY KEY (id),
    UNIQUE KEY uk_colmap (tenant_id, file_type, header_md5)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI-First 导入自愈表头列映射记忆表';
