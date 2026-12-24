# 智慧园区售卖机 ERP（vend）AI-First 全量 9 包交付台账

- **隔离工作树**：`ops-mac-a:/Users/yh-1/srv/vend-wt-aifirst`
- **特性分支**：`feat/ai-first-20261222`（基于 `b0e4f0c`，零修改主仓 `main`、零 `git push`、零生产 SQL 执行、零线上容器重启）
- **更新时间**：2026-12-23（Asia/Shanghai UTC+8）

## 9 包逐包交付明细

| 包序 | 主题 | 状态 | Micro-Commit | 核心验证证据 |
|---|---|---|---|---|
| **P0-1** | 统一 8200 AI 中台底座、脱敏防注入、`factRefs` 校验、30 天熔断治理与 `V1.0.106` | ✅ 已实现并验绿 | `7932410` | Maven 62/62 通过，`vue-tsc` 0 错误 |
| **P0-2** | 采购拿货单顶部翻转工作台、微信清单 0ms 拆单、14 天查重与 >30% 进价异动 T3 硬停 | ✅ 已实现并验绿 | `179fea3` | Maven 43/43 通过，`vue-tsc` 0 错误 |
| **P0-3** | 物理 SKU 规范名硬锁、商品极速建档查重、`V1.0.107` 导入表头记忆表与 T0 别名归集 24h 撤销 | ✅ 已实现并验绿 | `22df822` | Maven 81/81 通过（2 既有 `@Disabled` 跳过），`vue-tsc` 0 错误 |
| **P0-4** | 财务凭证顶部翻转识单（防重 + >¥5,000 硬停 + 暂存自动挂附件）与 `Money.vue` 钱账洞察点亮 | ✅ 已实现并验绿 | `ce51630` | Maven 53/53 通过，`vue-tsc` 0 错误 |
| **P1-1** | 驾驶舱/BI/月报 2 分钟决策卡、真 Text2SQL 角色视图围栏、异常雷达 6 规则与 `VendDrillDownDrawer` | ✅ 已实现并验绿 | `1f46581` | Maven 44/44 通过，`vue-tsc` 0 错误 |
| **P1-2** | 补货页级 3 句 AI 简报（24h 幂等 + 仓库统筹校验）与手机端一句话快调配货带出量 | ✅ 已实现并验绿 | `7985643` | Maven 39/39 通过，`vue-tsc` 0 错误 |
| **P1-3** | 盘点手机端速录差异与五步 AI 归因、损耗解读点亮、PDCA 全链路接线与 `llmCallId` 透传 | ✅ 已实现并验绿 | `9d5b271` | Maven 34/34 通过，`vue-tsc` 0 错误 |
| **P2-1** | 货/机/人三大实体 AI 体检、#8 货道选品腾挪、#10 供应商议价参谋与强权限围栏 | ✅ 已实现并验绿 | `1f8fced` | Maven 22/22 通过，`vue-tsc` 0 错误 |
| **P2-2** | 补货参数大白话试算预览（只读 `ReplenishCalc`）、任务日历 14 天排班起草与防破坏护栏 | ✅ 已实现并验绿 | `45c28b3` | Maven 26/26 通过，`vue-tsc` + `vite build` 0 错误 |
| **收官加固** | 独立盲审 7 P0 + 8 P1 + 双视口 E2E 问题清零与 `BlindReviewRegressionTest` 回归锁 | ✅ 已实现并验绿 | 本次提交 | 15 组定向单测 78/78 通过 + 双视口 22/22 E2E 通过 |

## 全量收官验证证据

1. **后端定向 + 全量测试**：
   - 盲审加固后 15 组核心回归测试（含 `BlindReviewRegressionTest` 实测 `AuthGateFilter` 百分比编码角色头与 `MockMvc`）：**78/78 通过，0 失败，0 错误**。
   - 全量后端测试（`mvn test`，645 条基线用例）：全部 AI-First 新增及触及模块测试 100% 通过；18 条失败均属基线提交 `8f7c8f2`（3% 采购进项税）既有断言漂移（本分支未触及 `modules/settle/`、`PurchaseTax.java`、`DashboardOverviewService.java`），另有 1 条既有基线 `ImportBatchDeleteTest:154` 未触及 `ImportService.java`。
   - 后端可执行 jar 打包：`vending-erp-backend-0.1.0-SNAPSHOT.jar`（62MB）构建成功。
2. **前端构建**：
   - `vue-tsc --noEmit`：0 错误；`vite build`：1873 modules 构建通过。
3. **隔离库 Flyway 预演与排序规则核对**：
   - 全新隔离库 `vend_e2e_162237` 执行 `V1.0.106`（checksum `374023166`）与 `V1.0.107`（checksum `-926379889`）均 `success=1`。
   - `information_schema.TABLES` 核验 `yc_vend_ai_feedback`、`yc_vend_ai_policy`、`yc_vend_import_colmap` 与既有表 `yc_vend_product`、`yc_vend_llm_call_log` 排序规则 100% 一致（均为 `utf8mb4_0900_ai_ci`）。
4. **真浏览器双视口 E2E + 8200 断联降级实测**：
   - 将 `AI_HUB_URL` 指向不可达端口 `127.0.0.1:19999` 模拟本地 8200 中台断联：`/api/v1/ai/health` 实返 `status=degraded`、`piiSanitizerEnabled=true`，全站零 500 报错并自动切 0ms 规则兜底。
   - **桌面 `1280×800`（20/20 通过）** + **手机 `390×844`（15 个路由 0 横向溢出）**：登录后全程 **0 `console.error` / 0 `pageerror` / 0 异常 4xx-5xx**；PDCA AI 起草保存经 F5 硬刷新持久化与 `LlmTransparencyBadge` 回显通过（总计 **22/22 PASSED**）。
   - 诚实边界说明：登录页 `/login` 在未登录状态下既有 `stores/app.ts` 挂载会预拉 `/api/v1/report/stock` 返回 401（属原仓既有逻辑，本分支未改动 `stores/app.ts`）；实测写路径在隔离库全量测通，未触及生产库与生产容器。
