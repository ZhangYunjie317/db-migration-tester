# Changelog

## 未发布

- MCP 工具页新增可拖动的工具目录与说明分栏，支持单独启停、独立保存说明、页内接入自检及折叠运行策略。调用审计支持从异常数量和工具汇总跳转到明细，展开后可查看诊断信息。

- 结果与报告支持按技术结果或人工结论跨页筛选，主执行、复测可行内对照。支持调整显示列、宽度和顺序，导出前可预览范围和字段，最新结果同排附带复测结果与时间。

- 接口测试支持拖动分栏、按微服务或执行结果分组、独立草稿、折叠公共配置和批量执行前地址核对。单端执行标明历史响应，双端差异可批量加入忽略字段。SQL 页的关联接口可直接定位到接口编辑区。

- 参数配置改为可拖动分栏，支持表格与 JSON 切换、继承来源展开、覆盖与恢复、跨范围搜索、分范围草稿、批量复制与删除清单。保存全局或项目参数前可核对影响范围。

- SQL 测试改为可拖动分栏，新增 Mapper 分组、异常筛选、跨页全选、批量保存与执行前核对。支持双库 SQL 差异高亮、参数表单、行内对比、报错定位和人工复核。

- 任务中心新增双列任务卡、异常示例、行内日志及全选筛选结果。清理可按时间与保留数量预选再调整，续跑前展示处理范围，含写入授权的执行批次仍禁止自动重放。

- Git 变更分析支持同分支提交搜索与双选、版本恢复、部分预检通过后扫描、服务进度和失败重试。增加按文件分组、行内差异、接口反查、草稿复选框和导入明细。本次导入筛选按实际新增的用例 ID 统计。

- 项目与微服务页支持手动检测单个或全部 Git 仓库。扫描结果默认只显示未导入的仓库，批量设置支持预览并跳过未变更的服务。

- 数据源管理改为按当前筛选范围批量测试，支持行内诊断、地址录入偏好和保存前自动测试。未修改的连接可复用本次编辑的测试结果，失败后支持明确选择继续保存。

- 驱动管理支持多行展开、全部收起及按文件名搜索。列表直接显示内置保护、查看引用或删除入口，上传继续使用居中弹窗。

- 工作台改为浅色分组导航、单行多标签与可调密度，保留模块切换时的编辑状态，增加最近执行详情侧栏。
- 测试流程、统计卡片、最近任务和最近执行按顺序展示。任务通过率包含空结果一致并标明数量，报告汇总同步调整。

## 0.10.0

- SQL 批量清单展示最近执行及复核结论，参数表格支持与 JSON 双向编辑。
- 增加微服务双环境配置、从扫描结果生成接口草稿及双端 URL 预览。
- 报告增加最新结果、历史视图、跨页统计和复核入口，统一导出弹窗与内容选项。

### 128k MCP 深度优化

- **Streamable HTTP 协议合规与 JetBrains IDEA 插件原生适配**：
  - 完善 MCP 版本协商（`2024-11-05` / `2025-03-26` / `2025-06-18` / `2025-11-25`）、`OPTIONS` CORS 预检、浏览器 `Origin` 简单请求 `Content-Type` CSRF 拦截（不伤 IDEA/CLI）、`Mcp-Session-Id` 会话追踪、`notifications/cancelled` / `DELETE /mcp` 实时取消在途任务、长耗时工具按需 SSE 心跳保活，以及 `GlobalExceptionHandler` `/mcp` 标准 JSON-RPC 2.0 错误兜底；
  - 补齐 0 常驻 Token 税的 `resources/*`（`dmt://guide/workflow`、`dmt://services`、`dmt://cases/{caseId}`）与 `prompts/*`（`triage-failed-cases`、`fix-sql-case`、`scan-and-verify-commit`）。
- **Smart-Compact 工具目录收口、新诊断工作流与 128k BPE 预算引擎**：
  - 将重叠/碎片化入口收口为精炼核心目录（保留全部旧工具名静默兼容路由），新增统一任务管理 `manage_task`、异步批测 `start_batch_task`、批次查询 `list_batches` 与只读 SQL 渲染/执行计划/方言参数诊断 `render_and_explain_sql`；
  - 升级 `analyze_failed_cases` 为默认 `latestPerCase=true` + `view="clusters"` 根因聚类引擎并消除 N+1 CLOB 查询；增强 `compare_ad_hoc_sql`（`saveMode` / `recordRunOnPass` / 差异子类型自动识别）与 `run_dml_rollback`（临时改写回滚闭环 + 自动主键推断 + 强校验 `WHERE`）；
  - 重构 `McpBudgetGuard`：新增 BPE 加权 Token 估算（CJK `0.75` / JSON 标点 `0.55` / ASCII `0.28`）、数据区保留显式 `null`、四级语义裁剪 + 双端对称缩容 + 结构化骨架兜底（废除双重转义 `preview`）。
- **核心引擎、元数据探查与持久审计加固**：
  - 加固多方言 SQL 词法扫描（嵌套块注释、美元引号、Oracle `q'...'`、只读探查函数黑名单与安全 `EXPLAIN` 校验）、MyBatis OGNL AST 安全解析、单数据源并发信号量（`maxActivePerSource`/`availablePermits`）与 Socket 读超时、`McpProbe` 生产库只读事务与 SQL 行数下推；
  - 升级 `McpMetadataInspector`（JSqlParser 表提取、Oracle 同义词/DBLink/合并 PK+索引查询、GaussDB `search_path`/`pg_catalog`/`pg_synonym`、等价类型归一化、Single-Flight 并发合并、30s 负缓存与动态可调 TTL）；
  - 新建独立审计表 `mcp_audit_log` 与 `mcp_config` 原生扩展列，精准识别业务软失败（`soft_fail`）与异常（`error`），暴露 `GET /api/mcp/audit` 服务端分页检索排序与 `auditByTool` 聚合诊断。
- **前端 MCP 工作台重构、系统监控抽屉增强与文档同步**：
  - `McpPage.jsx` 全面升级：接入 BPE 实时 128k 常驻 Token 估算条、阶梯式响应预算推荐、可编辑元数据缓存 TTL（30~3600s）与审计保留条数（100~10000）、只读 `instructionsSuffix` 透明展示、每工具及按分组启用/禁用开关（`disabledTools`）、Tab 2 与弹窗「AI 实际所见 / 完整 Schema」切换、基于 `auditByTool` 的按工具聚合诊断看板（含软失败/兜底降级/高频重试告警与点击联动筛选）、服务端分页排序审计表（`r.seq` 稳定主键 + 一键复制/导出诊断 JSON）；
  - Modal 1 置顶 JetBrains IDEA 插件（Streamable HTTP）接入卡片，新增 Windows PowerShell 5.1 / curl 命令行切换与本机回环内网提醒，重构为带 10s 超时与响应头校验的标准 Streamable HTTP 四步探活（`initialize` → `notifications/initialized` → `tools/list` → `ping`）；
  - `App.jsx` 新增 `mcpDirty` 导航离开与 `beforeunload` 草稿防丢保护；`ResourceMonitorDrawer.jsx` 新增「MCP 运行健康与线程池」紧凑面板及 JDBC 连接池并发许可（`availablePermits / maxActivePerSource`）展示；同步修正 `AI_DEV_GUIDE.md` 与 `README.md`。

## 0.9.0

- **核心业务工作台全面升级（React 18 + shadcn/ui + Radix UI + Tailwind CSS 离线重构）**：
  - **首页工作台与全局通知系统**：优化首页 KPI、6 步迁移流程条、近期任务联动与资源监控抽屉交互；新增主内容区顶部居中轻重分层全局通知系统（`NoticeToastStack` + `noticeClassifier`），自动按错误码/语义去重分流；
  - **驱动管理、数据源管理与项目微服务**：重构驱动弹窗上传/依赖拦截与数据源多方言构建器/保存前草稿连接测试；升级项目与微服务为五列紧凑自适应布局 + 右侧粘性操作列、目录扫描批量导入及五类弹窗交互；
  - **Git 变更分析三步分 Tab 工作台**：重构为「选择服务与版本 / 扫描进度与记录 / 变更结果与导入」三步工作台与七类弹窗，支持同分支历史、跨分支/标签对比、手填 SHA/Ref 及后端统一版本引用解析，全面升级 `DiffBox` 差异块定位、自动换行与上下/左右对照；
  - **任务中心双页签与日志弹窗**：重构「正在进行 / 历史记录」双页签视图、紧凑历史表格（右侧粘性操作列、多维筛选与分页）、`TaskLogsModal` 独立筛选/下载/防截断日志控制台，新增历史任务按条件与勾选批量清理接口（`/api/tasks/delete`）；
  - **MCP 工具三页签工作台与七类弹窗**：重构「运行策略与 AI 指引 / 工具目录与说明 / 调用审计与诊断」三页签工作台，支持接入配置一键探测、按范围恢复默认、参数结构编辑、AI 指引 Diff 对照及调用诊断详情。
- **全量前后端功能、样式与并发安全加固**：
  - **全局 CSS 与弹窗交互修复**：将 `style.css` 基础/组件样式归入 `@layer base` / `@layer components` 彻底消除与 `@tailwind utilities` 的层叠冲突，修复 `DiffBox` 上下对比与自动换行、任务中心卡片与 KPI 边框、MCP 底部保存条防遮挡侧边栏与 `1024×768` 2×2 KPI 适配、`RunDetailModal` 单元格弹窗 Portal 滚动/焦点、`Select` 失效选项清空按钮、`ConfirmDialog` 小屏防截断与 `getBadgeVariant('未完成')` 语义修正；
  - **前端核心缺陷修复**：修复 `McpPage` 元数据缓存命中率因 `parseExact` 十进制包装显示 `—`、按范围恢复默认/调大预算误清空未保存草稿、连通性探针误把 HTTP 200 JSON-RPC 错误判绿；修复 `ScanPage` 切批次残留服务筛选、单分支单提交预检与后台扫描劫持弹窗；修复 `ReposPage` 批量「统一修改」空值误清空绑定及默认空数组导致的无限渲染循环；
  - **后端并发与安全加固**：修复 `GitScanEngine` 遇到非 Commit Tag 导致 `/api/branches` 报错、提交时间 `CST` 时区偏移（改为 ISO-8601 UTC）与多行换行符校验绕过；修复 `TaskService` 取消并行扫描提前关闭 `Repository`、任务发布竞态、并发双删重复计数与非事务删库；修复 `McpBridgeService` 审计清空/持久化写覆盖竞态、空白工具说明与显式 `null` 覆盖问题；加固草稿 `testConnection` 仅在同主机端口允许回填已存密码。
- **前后端全链路性能优化与实测**：
  - **前端按需懒加载与大表分页**：10 个非首页模块与 5 个重型弹窗全部 `React.lazy` 分包 + Vite `manualChunks` 拆分，入口 JS 由 `796.31 kB`（gzip `244.77 kB`）降至 **`133.11 kB`**（gzip **`43.76 kB`**，**-83%**），消除 Vite 体积与 CSS 压缩告警；拆分独立 `<ElapsedTimer>` 消除 1s 根级重渲染风暴，为扫描结果、微服务列表与 MCP 审计新增客户端分页，`DiffBox` 公共前后缀裁剪使 >120 KB 偏移对比提速 **3.5x**，大列表渲染提速 **5.4x ~ 7.6x**（DOM 减少 **80% ~ 94%**）；
  - **后端查询与轮询加速**：`/api/branches` 复用单 `RevWalk` 使 P50 降低 **34.1%**（吞吐 **+47.8%**）；`/api/mcp/settings` 支持 `includeSchemas=false` 轻量轮询使载荷缩减 **84.9%**（吞吐达 **6,401 req/s**）；`schema.sql` 新增 `test_cases(pending)`、`test_cases(service)` 与 `test_runs(case_id, seq DESC)` 索引。

## 0.8.0

- SQL 测试新增一键反查参数、执行查询、回显待补充原因。无参查询直接执行，用例常量支持独立绑定。
- 新增人工处理记录与批量恢复、MCP 待办和状态工具，页面自动同步变更。
- 双空单独统计，诊断固定条件，单侧空归入差异。无别名表达式支持按位置比对，差异字段左右并列。
- MERGE 支持双库回滚测试，写入阻断提示展示具体核验阶段。
- **前端全量组件库升级（方案 A：shadcn/ui + Radix UI + Tailwind CSS + Lucide，100% 离线打包）**：构建统一 `components/ui/` 原语库与柔雾浅灰填充点亮交互（`Button`、`Input`/`PasswordInput`/`SearchInput`/`NumberStepper`/`CodeTextarea`/`TagInput`、支持实时搜索与分组的 `Select`、支持半选态的 `Checkbox`、`Switch`/`SwitchCard`、`Segmented`/`RadioCards`、`FileDropzone`、`Collapsible`、以及基于 Radix AlertDialog 的全局 `ConfirmDialog`），全面改造 11 个业务页面、表格工具栏、弹窗表单、运行详情弹窗与资源监控抽屉，彻底替换全部 6 处原生 `window.confirm()` 危险确认，并补齐全量前端单测与 Vitest/RTL UI 集成测试。

## 0.7.0

- **MCP 128k 极致体验、21 项工具与高并发架构全面升级**：
  - **新增 3 大高阶核心工具（工具总数增至 21 项）**：
    - `compare_ad_hoc_sql`：AI 改写 SQL 实时双库比对沙箱（纯内存运行不污染 `runs` 历史，支持复用 `caseId` 仅传改写 `newScript`，可选 `saveNewScript=true` 写回用例）；
    - `run_dml_rollback`：强制 `commit=false` 双库并发纯回滚实测 DML（返回影响行数、变更前后差异摘要且绝不提交写库）；
    - `list_git_commits`：查询服务分支/Tag 与提交历史，打通按提交自动扫描测试闭环。
  - **128k 精简工具目录（`compactCatalog`）与 Token 极限压缩**：
    - 新增 `compactCatalog` 精简目录模式（默认开启，MCP 页面提供勾选开关并实时展示当前暴露工具数/估算 Token 与表元数据缓存指标）：默认向 AI 隐藏重叠旧入口节省约 **55%~60%** 每轮 System Prompt 目录 Token，老工具名 `tools/call` 仍 100% 向下兼容，且目录直接显式提示 `compareOptions` 4 个合法键名；
    - `McpBudgetGuard` 全面启用 **`G_MCP` 禁用 HTML 转义**（消除 `\u003c`/`\u003d` 节省约 25%~40% SQL Token）并重构大响应预算裁剪为估算收敛算法，消除 $O(N^2)$ 反复整树序列化；
    - `query_test_data` 默认返回紧凑二维数组（`format="compact"`，省 45%~60% Token，`format="objects"` 兼容），支持 `side="source"|"target"|"both"` 双端并发探查及单传 `targetId` 直连目标库；
    - 数据差异自动直出前 5 条 `diffSamples` 差异列摘要（支持透传 `CompareOptions` 并修复 `onlyIn="gauss"` 主键列索引）、列元数据差异精简为 4 键 `{column, oracle, gauss, reason}` 且优先输出「需复核/不兼容」高风险项；执行失败直出双端完整渲染 `renderedSql` 与 `bindValues`。
  - **多轮合一参数、并发批量、表元数据 5 分钟 TTL 缓存与协议加固**：
    - 多轮合一升级：`get_case_detail(includeMeta=true)`（3 轮合 1 轮，同时透出 `updatedAt`）、`scan_sql_changes(waitSeconds, autoImport=true)`（5 轮合 1 轮）、`validate_test_parameters(items, runImmediately=true)`（批量验证通过直接执行，2 轮合 1 轮，并支持 `expectedVersion` 乐观锁防并发覆盖）；
    - MCP 专用并发池与协议加速：`run_select_tests` 升级 **8 路并发**（支持 `compareOptions` 覆盖）、`generate_test_parameters` 升级 **6 路并发**、单批上限扩至 **20 条**；`validate_test_parameters` 双库并行建连且消除只读多余 RTT；支持 **JSON-RPC 2.0 Batch Array** 并发数组请求，严格校验 `"jsonrpc":"2.0"` 并保留成功响应 `"id":null`；`get_pending_cases` 先切片分页再解析正则；配置改用无锁 `volatile` 快照，审计改用防抖异步落盘与有序 `@PreDestroy` 停池刷盘；
    - 表元数据新增 **5 分钟 TTL 进程级缓存**（按数据源 epoch 自动失效，排序淘汰采用不可变时间戳快照杜绝并发 TimSort 异常，支持 `refresh=true` 穿透）、双库并行建连与 Oracle/openGauss 批量字典 SQL 加速，修复含 `&lt;=`/`&gt;=` XML 实体的 MyBatis SQL 丢失 `kind` 问题；系统资源监控抽屉同步新增 MCP 表元数据缓存条目与命中次数展示。
- **纯内网零鉴权与去脱敏精简**：
  - 彻底移除 `McpReadAccess`（`DBMT_READ_TOKEN` / `DBMT_READ_POLICY` 白名单）与 `McpSanitizer` 数据掩码，MCP 错误与诊断直出原始完整信息；`get_case_detail`、`sample_test_data`、`list_services` 直接返回真实参数、样本与仓库路径；`query_test_data` 放开任意只读 `SELECT` / `WITH` 查询（支持 `SELECT *`、函数、子查询，默认 20 行、上限 200 行）。
  - 移除 MCP 废弃 `token`、JDBC URL 脱敏、驱动上传「确认可信」与 HTTP 接口「确认写入」勾选；数据源密码改为明文落库并自动无感兼容读取历史 `local.key` AES-GCM 密文；DML 保留默认回滚优先并精简冗余二次确认。
- **核心引擎性能优化与深度功能加固（SQL 回放 / 采样器 / Git 分析 / 报告导出 / 脚本）**：
  - SQL 只读 SELECT 保持默认 `autoCommit=true` 消除每次 4 次多余网络 RTT（实库云端 openGauss 热池 P50 由 825ms 降至 192ms，提速 4.3x）；增加 `setFetchSize(200)` 加速 Oracle 大结果集拉取；SELECT/DML/采样全部改为双库并发建连并增加中断/异常连接守卫杜绝连接泄漏；批量并发扩至 8 路执行 / 6 路采样 / 24 线程查询池 / 16 线程采样池 / 单源 16 连接池；消除 `execute()` 双重 MyBatis 渲染；`MyBatisSqlRenderer` 支持独立 `<![CDATA[ ... ]]>` 片段。
  - `SqlParameterSampler` 支持 `TO_DATE` 日期时间格式掩码（`YYYY-MM-DD HH24:MI:SS`、`YYYY/MM/DD`、`YYYYMMDDHH24MISS` 等）与 Oracle 2/3 层内联视图 `ROWNUM` 分页嵌套参数采样；修复 `COND_PATTERN` 词边界（`KIND`/`LOGIN`/`MIN_AMT`）及双 `<foreach>` 同 `item` 问题。
  - Git 深度扫描改为双版本单次 `TreeWalk` 合并遍历与同 SHA-1 `<sql>` DOM 共享、多核并行 JavaParser AST/XML 解析与 POJO 轻量预筛、多变更文件并行 `analyze()` 及 `Transformer` 复用，并本地化缺失 Commit 的 `MissingObjectException` 提示。
  - 报告导出一次性加载批次映射消除 N+1 并进程级缓存 PDF 字体；静态 `/assets/**` 配置 `immutable` 强缓存；前端轮询按摘要去重且空闲自动降频。
- **全量功能、前端样式与部署脚本完善**：
  - 修复 `--data=` 启动参数失效、`start.bat` 空格路径与 `NO_PAUSE=1` 阻塞问题、`stop.bat` 与 `stop.sh` 按 `PORT` 精准停服（保持 `.sh` 纯 LF 换行）；引入 `orai18n` 彻底解决真实 Oracle `ZHS16GBK` 字符集下 `get_table_metadata` 与 `/api/infer` 失败问题；禁用 Gson HTML 转义修复搜索含 `=`/`<`/`>` 返回 0 条；修复 `analyze_failed_cases` 误报、预算硬截断超限、跨 Schema 元数据错配、`create_dml_task` 原位更新及报告遗漏 HTTP `"响应一致"` 统计。
  - 前端修复 30 列宽表横滚与首列粘性固定、三段式防遮挡 `ModalDialog`（支持点击遮罩关闭）、DML 变更前后比对表高精度数值规范化（消除 `150` 与 `150.00` 误标差异）、1024×768 与 1280×620 侧栏/Logo 适配、WCAG AA 对比度恢复、`ReposPage` `#root` ID 冲突及缺失 `favicon.svg` 404 问题。

## 0.6.0

- 采样失败提示区分集合运算、带引号标识符和无法反推的条件，展示绑定名及去除字面值的表达式。请按提示提供 values，避免相同请求反复重试。

- 静态值引用 ${@example.Kind@OPEN} 可由管理员通过环境变量 DBMT_SQL_CONSTANTS 配置 JSON 映射（如 {"example.Kind@OPEN":"A"}）。重启生效，仅绑定标量值，不执行表达式或替换表名。

- 运行详情显示字段名、类型、精度和小数位，并提示缺列、类型不兼容或范围缩窄。MCP 运行摘要列出前 8 项差异。精度提示用于复核，不代表对所有可能取值兼容。

- 日期范围优先围绕满足业务过滤条件的样本取前后一天，支持 YYYYMMDD 日期键、原生日期及常用 TO_DATE 格式。保留同一行的账号等关联条件，双库验证通过才写回。

- foreach 标量集合按数组采样，用真实命中的一行生成单元素数组并重新执行双端验证。多个不同集合请使用不同的 item 名。对象数组仍需提供完整 values。

- MCP 生成、更新、验证参数均按原 caseId 就地保存，draftId 与 caseId 相同。失败的采样或验证不覆盖旧值，并发编辑会拒绝过期保存。多组参数请先在网页复制用例。

- SQL 测试支持跨页勾选后批量删除，确认后仅删除选中用例，保留运行历史。选中未保存编辑或编号失效时整批取消。

## 0.5.0

- **左下角实时资源与连接池监控**：
  - 侧边栏左下角新增隔离轮询的运行状态与资源监控卡片（每 10s 自动刷新且后台页签自动暂停，不触发主页面重渲染），实时显示服务在线状态、JVM 堆内存使用率进度条及数据库连接池活跃/空闲堆叠条。
  - 点击卡片滑出右侧实时监控抽屉（支持 3s 自动刷新），展示 4 格核心 KPI、运行时线程与 XML/AST/零 RTT 复用缓存指标、H2 管控库 HikariCP 连接池状态与各业务数据源连接池状态，并支持一键释放指定数据源空闲连接池。
- **轻量元数据启动与前端服务端分页 / 懒加载**：
  - 新增轻量 `/api/meta` 元数据接口替代全量初始化拉取；用例列表与执行记录页全面接入后端 SQL 下推服务端分页（`/api/cases/query`、`/api/runs/query`），大幅降低大规模数据下的首屏加载与渲染开销。
  - 执行结果详情弹窗支持按需懒加载 JSON 明细，并提供 **100 行/页**的结果集分页浏览，避免大结果集渲染卡顿。
- **高并发批量执行与参数采样流水线**：
  - 批量 SELECT 回归升级为 **6 路并发**执行，批量参数采样升级为 **4 路并发**处理。
  - 引入**索引去重**与**节流任务持久化（throttled task persistence）**，显著降低批量导入、采样及回归过程中的锁竞争与数据库写放大。
- **零 RTT JDBC 连接池复用与空闲回收**：
  - `JdbcConnectionManager` 引入 **30 秒健康宽限期**，宽限期内零额外 RTT 探活直接复用连接；新增默认 **Schema 会话缓存**与**空闲连接回收**机制，大幅降低高频查询与批量回归的建连和网络往返延迟。
- **H2 紧凑 JSON 存储**：
  - H2 持久化层全面切换为紧凑 JSON 序列化存储，缩减数据库体积并加快读写与反序列化速度。
- **零缩进 `ResultComparator` 比对热路径优化**：
  - 消除 `ResultComparator` 热循环中的 pretty-print 格式化开销，显著提升大结果集逐行比对吞吐并降低临时对象分配与 GC 压力。
- **Git 差异优先高速扫描与 XML Blob SHA-1 缓存**：
  - Git 变更扫描改用 JGit `TreeFilter.ANY_DIFF` 差异优先快速筛选变更文件，并新增基于 **Blob SHA-1 的 MyBatis XML 解析缓存**（与既有 JavaParser AST 缓存协同），大幅缩短大型代码库扫描耗时。

## 0.4.0

- **纯内网离线自用零门槛体验**：
  - 移除面向公网暴露场景的冗余外部鉴权与限制项（`--shared-token`、`--allowed-roots`、`--migration.allow-private-http`、`OgnlSafetyGuard`、`X-App-Token`、SSRF 拦截、MCP `Origin` 校验与强制 `Authorization: Bearer` 请求头），实现零登录门槛与内网免鉴权直连 MCP。
  - 完整保留核心数据安全机制：数据源密码 AES-128-GCM 本地加密存储、DML 默认事务回滚优先与双端校验、以及 MCP 只读/草稿非写护栏。
- **并发执行与批量回归提速**：
  - SELECT 双库比对改为源库/目标库并发执行；批量回归与草稿校验支持并发参数预验证。
  - 新增 HTTP 接口批量并发回归（`/api/apiBatchRun`）及前端多选批量执行能力。
- **结果比对与 DML 校验增强**：
  - 新增多项 Oracle → GaussDB 比对选项：忽略零点时分秒（`ignoreMidnightTime`，兼容 Oracle `DATE` 与 GaussDB `DATE`/`TIMESTAMP`）、忽略指定列（`ignoreColumns`）、数值容差（`numericTolerance`）、无 `ORDER BY` 截断风险提示及列元数据差异提示。
  - 修复 `/api/align` 行级主键对齐与 `emptyStringAsNull` 判定逻辑不一致的问题。
  - 前端执行详情新增 DML 变更前、变更后及自定义校验结果的可视化差异对比表；后端 `DmlVerifier` 补全带表别名的 `UPDATE`/`DELETE` 校验支持。
- **采样器与 Git 扫描升级**：
  - 引入 **JSqlParser 4.6**，扩展 `SqlParameterSampler` 对 `WITH` CTE、`ROWNUM <= ?`、引号标识符、`JOIN` 与 `OR` 条件的采样覆盖能力。
  - Git Commit 扫描新增分支 / Tag 选择器（`/api/branches`）；深度 JavaParser 调用链扫描引入基于 Git Blob SHA-1 的 AST 缓存以大幅缩短重复扫描耗时。
- **HTTP 接口回归增强**：
  - 支持嵌套 JSON 路径与数组通配忽略（如 `data.traceId`、`data.items[].time`），输出结构化 `fieldDiffs` 差异明细。
- **分页查询、数据清理与报告导出优化**：
  - 新增基于 H2 SQL 下推的分页查询接口（`/api/cases/query`、`/api/runs/query`）。
  - 修复按保留天数与保留条数组合清理历史执行记录时的逻辑问题。
  - 修复 Excel (`.xlsx`) 超过 26 列时的列坐标编码错误；PDF 导出优化为 O(L) 线性快速渲染并补全页码；HTML 导出新增 `includeRaw` 精简模式开关。

## 0.3.1

- 修复 INSERT、UPDATE 双端业务值不同仍判通过的问题。DELETE 先比对删除前记录和业务键，缺键、重复键、截断和不完整验证进入复核。
- 后端仅允许明确授权且双端校验完整通过的 DML 提交。差异导致的回滚保留原因，批量统计和导出沿用同一结论。自定义校验作为附加检查。
- 修复 JSON 高精度小数和科学计数法在编辑器往返时被舍入、变成零或 null 的问题。新增前端数值测试和双库提交、回滚与故障回归。

- MCP 配置采用 streamable-http 和 60 秒超时。支持服务简称、分页、单条诊断、双端验证草稿和后续操作提示。
- 数据源支持默认 Schema，配置随 H2 自动升级，在 JDBC 连接和复用时校验。
- 修复待验证查询单条执行后仍被批量跳过的问题，增加旧草稿只读预查和跳过日志。
- 只读采样保留子查询与业务常量，支持简单关联 EXISTS 内部取参和日期类型绑定。

## 0.3.0

- **架构升级**：使用 **JDK 1.8 + Spring Boot 2.7.18 + MyBatis 3.5.19 + Maven + React 18 (Vite)** 全面重构平台，完整保留全部原有业务流程与 UI 样式，保留 `versions/v0.2.1-reconstructed` 历史快照。
- **内网开箱即用**：
  - Fat JAR 内置 JDK 8 兼容的 **Oracle (`ojdbc8 19.24.0.0`)** 与 **openGauss / GaussDB (`opengauss-jdbc 5.1.0-og`)** JDBC 驱动，启动后自动注册内置驱动（支持 `jdbc:oracle:thin:`、`jdbc:opengauss:` 及自动兼容 `jdbc:postgresql:`），同时保留手工上传自定义驱动能力。
  - 默认绑定 `0.0.0.0:8080`，放开 Host 头、远程驱动上传与 MCP 管理的回环限制，内网直接访问开箱即用；传入 `--shared-token` 时仍支持开启访问令牌保护。
- **安全加固**：
  - `--shared` 共享模式强制访问令牌鉴权（不向未鉴权首页泄漏 Token），支持 `--shared-token` 与 `--allowed-roots` 仓库根目录白名单，使用常量时间比较验证 Token/Bearer。
  - 增加 `OgnlSafetyGuard` 拦截 MyBatis 动态标签中的危险 OGNL 表达式；HTTP 接口测试接入 Apache HttpClient（原生支持 `PATCH`）并阻止云元数据/链路本地地址 SSRF。
  - 补全 Windows NTFS ACL 属主权限限制（`FileSecurityUtil`），并对 MCP Bearer Token 采用 AES-128-GCM 加密存储。
  - 改进 `SqlClassifier`（先剥离注释与字符串字面量再做分号、`INTO`、`FOR UPDATE/SHARE`、`WHERE` 检查，支持只读 `WITH` CTE）。
- **Oracle → GaussDB 正确性与比对增强**：
  - 修复数据/行数差异误标为「执行通过」与计入批量 `passed` 的问题，统一标记为「数据差异」并计入 `review` 与警告徽章。
  - 统一 `DATE`/`TIMESTAMP`、`CLOB`/`VARCHAR` 兼容类型类别，安全处理 `Blob`/`NClob`/`SQLXML` 与 `NaN`/`Infinity`，新增 `Oracle 空串按 NULL 对比` 开关与 `emptyNullOnly` 诊断提示。
  - 增强 `DmlVerifier`（支持含单引号与函数表达式的 `UPDATE`/`INSERT` 校验）、`MyBatisSqlRenderer`（支持 `<foreach collection>` 与 Yoda 条件参数提取）、`SqlParameterSampler` 与 `CallIndex` Mapper 类名亲和度过滤。
- **MCP 服务 128k 上下文深度优化**：
  - 切换紧凑无空序列化并新增全局单次响应字符预算护栏（`maxResponseChars`，默认 12000，支持网页配置与审计展示耗时/截断状态），显著降低 128k 内网 AI 上下文消耗。
  - 修复 `validate_test_parameters` / `update_test_cases` 草稿 ID 断裂与无限克隆问题，支持幂等草稿复用与验证通过一步标记就绪；修复报错黑盒，提供脱敏 `errorCode` / `sanitizedError`（自动掩码字面量、长数字、IP 与 JDBC URL）。
  - 扩展至 17 项只读/草稿工具：新增 `list_services`、`get_scan_results`、`import_scan_cases`、`get_case_detail` 打通端到端闭环；`get_table_metadata` 默认 `mode=diff` 差异优先压缩并支持多表与显式 `SCHEMA.TABLE`；列表工具全面支持分页/过滤，`generate_test_parameters` 与 `run_select_tests` 支持小批量（≤10）；补全 JSON-RPC `-32700`/`-32600`/`-32602`、`MCP-Protocol-Version` 与 MCP 2025 `annotations`。
- **性能、持久化与前端体验**：
  - 使用 MyBatis + 嵌入式 H2 替代全量 `state.json` 重写（启动自动备份并迁移旧版 `state.json`/`records/`/`tasks/`/`mcp.json`）。
  - 新增按数据源隔离的轻量 JDBC 连接池（`JdbcConnectionManager`），删除驱动/记录时同步清理 JAR、类加载器、连接池与明细数据，并新增任务删除与历史执行记录清理接口。
  - 前端默认取消勾选「真实写入」（回滚优先），修复带注释 SQL 的只读识别、接口请求头 JSON 校验与后台页签暂停轮询。

## Version inventory (historical snapshots)

- `0.1.0`: historical JAR/source files are present in the working artifact area, but exact source-to-binary correspondence has not yet been verified. Not published as a release.
- `0.2.0`: source archive and JAR are available locally.
- `0.2.1`: backend parity reconstructed and bytecode-verified on JDK 8 under `versions/v0.2.1-reconstructed`.
