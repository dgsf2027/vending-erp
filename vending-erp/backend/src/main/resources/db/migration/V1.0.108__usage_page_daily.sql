-- V1.0.108__usage_page_daily：售卖机 ERP 极轻页面到场日聚合表（供 bi.vvaix.com 区分「根本没登」与「只看不写」）
-- 幂等独立无外键表（零改动存量业务表），utf8mb4_0900_ai_ci，不记录任何业务正文或 PII。

CREATE TABLE IF NOT EXISTS yc_vend_usage_page_daily (
  id         BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  user_id    BIGINT UNSIGNED NOT NULL COMMENT '售卖机本地 yc_vend_auth_user.id',
  day        VARCHAR(10)     NOT NULL COMMENT '上海时区业务日 YYYY-MM-DD',
  module     VARCHAR(32)     NOT NULL COMMENT '归一模块键：purchase/sales/stock/replenish/finance/expense/ai/system',
  client     VARCHAR(16)     NOT NULL DEFAULT 'pc' COMMENT '终端类型：pc / mobile',
  hits       INT UNSIGNED    NOT NULL DEFAULT 1 COMMENT '当日进入/切回该模块次数',
  active_sec INT UNSIGNED    NOT NULL DEFAULT 0 COMMENT '当日累计停留秒数（单次上报钳位 0..300）',
  first_at   DATETIME(3)     NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  last_at    DATETIME(3)     NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
  PRIMARY KEY (id),
  UNIQUE KEY uk_vend_usage_page_daily (user_id, day, module, client),
  KEY idx_vend_usage_day (day)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='售卖机极轻页面到场日聚合表（零 PII）';
