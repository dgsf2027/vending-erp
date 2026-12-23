-- AI-First P0-1: 人工推翻反哺日志 + 场景放权与30天自动熔断策略表
-- 仅在隔离测试库由 Flyway 自动预演；生产执行前须单独走 schema-migration 弹窗审批。

CREATE TABLE IF NOT EXISTS yc_vend_ai_feedback (
  id           bigint       NOT NULL AUTO_INCREMENT COMMENT '主键',
  tenant_id    varchar(64)  NOT NULL DEFAULT '000000' COMMENT '租户ID',
  scene        varchar(48)  NOT NULL COMMENT 'AI 场景键(如 alias_auto_bind/purchase_ocr/ocr/nlquery/pdca)',
  llm_call_id  bigint       DEFAULT NULL COMMENT '关联 yc_vend_llm_call_log.id',
  ref_type     varchar(48)  DEFAULT NULL COMMENT '关联业务对象类型',
  ref_id       varchar(64)  DEFAULT NULL COMMENT '关联业务对象ID',
  action_type  varchar(24)  NOT NULL COMMENT '动作类型:ACCEPT/EDIT/OVERRIDE/REVOKE',
  reason_code  varchar(64)  DEFAULT NULL COMMENT '原因码',
  reason_note  varchar(500) DEFAULT NULL COMMENT '人工说明/纠偏理由',
  before_value text         COMMENT 'AI 原建议值(脱敏摘要)',
  after_value  text         COMMENT '人工最终值(脱敏摘要)',
  operator     varchar(64)  DEFAULT NULL COMMENT '操作人',
  create_time  datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  is_deleted   tinyint(1)   NOT NULL DEFAULT 0 COMMENT '逻辑删除',
  PRIMARY KEY (id),
  KEY idx_ai_fb_scene_time (tenant_id, scene, create_time),
  KEY idx_ai_fb_call (llm_call_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI人工推翻与反馈反哺记录(30天熔断统计源)';

CREATE TABLE IF NOT EXISTS yc_vend_ai_policy (
  id                   bigint        NOT NULL AUTO_INCREMENT COMMENT '主键',
  tenant_id            varchar(64)   NOT NULL DEFAULT '000000' COMMENT '租户ID',
  scene                varchar(48)   NOT NULL COMMENT '受控场景键',
  rollout_mode         varchar(16)   NOT NULL DEFAULT 'OFF' COMMENT '放权档位:OFF/SHADOW/ENABLED',
  revoke_window_hours  int           NOT NULL DEFAULT 24 COMMENT '事后可撤销窗口(小时)',
  circuit_breaker_rate decimal(6,4)  NOT NULL DEFAULT 0.1500 COMMENT '30天推翻/撤销率熔断阈值(默认15%)',
  min_samples          int           NOT NULL DEFAULT 5 COMMENT '触发熔断最小样本量',
  tripped_at           datetime      DEFAULT NULL COMMENT '最近一次自动熔断时间',
  trip_reason          varchar(255)  DEFAULT NULL COMMENT '熔断原因说明',
  updated_by           varchar(64)   DEFAULT NULL COMMENT '更新人',
  update_time          datetime      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  is_deleted           tinyint(1)    NOT NULL DEFAULT 0 COMMENT '逻辑删除',
  PRIMARY KEY (id),
  UNIQUE KEY uk_ai_policy_scene (tenant_id, scene)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI分级放权与自动熔断策略表(默认OFF安全关闭)';

INSERT IGNORE INTO yc_vend_ai_policy (tenant_id, scene, rollout_mode, revoke_window_hours, circuit_breaker_rate, min_samples, updated_by)
VALUES ('000000', 'alias_auto_bind', 'OFF', 24, 0.1500, 5, 'system');
