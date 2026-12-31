# Database Migration Tester

面向 **Oracle → GaussDB / openGauss** 数据库迁移场景的一站式 **SQL 与 HTTP 接口回归测试辅助平台**。  
专为 **纯内网离线自用** 打造：单可执行 Fat JAR 交付、**100% 离线运行**、**零登录门槛开箱即用**、**内置 Oracle 与 openGauss JDBC 驱动**，并自带免鉴权直连的 **HTTP MCP Server** 供内网 AI 编程助手协同排障。

> **AI 协作上手**：如果你或同事准备使用 AI 工具参与本项目开发，请直接将根目录的 **[AI_DEV_GUIDE.md](AI_DEV_GUIDE.md)** 交给 AI 阅读，其中完整约定了技术栈、JDK 8 红线、安全规则、前端构建、Maven 打包、测试验证与中文 Git 提交流程。

---

## 核心特性与功能模块（V0.10.0）

### 新版工作台

- 左侧按原流程分组，可折叠。顶部单行标签支持在已打开的模块间切换，保留页面输入和滚动位置。关闭标签会卸载页面，工作台常驻。刷新浏览器前请保存草稿。
- 右上角「显示设置」提供自动、紧凑、标准、宽松四种密度。浏览器记住密度、侧栏折叠和首页测试流程的展开状态。
- 首页四张统计卡片直达微服务、SQL 用例、待补参列表及任务中心。最近任务优先显示进行中的任务，点击任务行展开统计。最近执行支持仅看异常，右侧详情可在当前列表内逐条切换。
- SQL 测试左侧按微服务和 Mapper 分组。分组勾选仅作用于本页，“全选筛选结果”跨页生效。拖动列表或双库编辑器分隔线调整宽度，双击还原。浏览器记住宽度和分组折叠状态。
- 切换用例保留内存草稿，Ctrl+S 保存当前草稿。单条执行和批量执行先保存对应草稿，失败时停止，已保存项不回退。批量预览标明预计跳过和待核对项，实际判定以任务日志为准。写入默认回滚。
- 绑定参数支持 JSON 和表单切换，表单值使用 JSON 格式。执行结果默认显示差异行，支持全部数据和差异字段。旧结果保留供参考，能定位的报错可跳转至 SQL。复核后保留当前用例。
- 每个执行任务单独显示通过率。通过合计为常规通过与空结果一致之和，分母为通过合计、失败与待复核之和。跳过和未处理不计入，分母为零显示「—」。空结果一致单独标注。进度表示已处理数量占任务总量的比例。
- HTML、XLSX 和 PDF 报告按实际导出记录汇总，筛选后的结果可能与完整任务不同。JSON 仍为原始记录数组。

### 功能模块

平台内置 React 18 单页应用，涵盖 **11 个完整业务模块**：

| 模块 | 核心能力 |
|---|---|
| **工作台** | 汇总驱动、数据源、微服务、用例与测试批次状态，快捷查看运行中任务与近期测试结果；左侧边栏左下角内嵌**实时资源与连接池监控卡片**（JVM 内存、活跃/空闲连接与一键释放抽屉） |
| **驱动管理** | Fat JAR **内置 Oracle (`ojdbc8 19.24.0.0` + `orai18n 19.24.0.0`，原生兼容 `ZHS16GBK`) 与 openGauss/GaussDB (`opengauss-jdbc 5.1.0-og`) 驱动**，启动自动注册；同时支持上传其他自定义 JDBC 驱动。点击驱动名称可同时展开多条详情，查看文件、安装时间及关联数据源。仅未被引用的自定义驱动可从列表确认删除。 |
| **数据源管理** | 管理源库（Oracle）与目标库（GaussDB/openGauss）连接与默认 Schema，纯内网自用明文存储（自动兼容读取历史旧密文）；内置按数据源隔离的轻量 JDBC 连接池（支持 30 秒宽限期零 RTT 复用、Schema 缓存、单源 16 连接与空闲回收），自动兼容 `jdbc:postgresql:` 转发至 openGauss 驱动 |
| **项目与微服务** | 自动扫描发现本地 Git 仓库与微服务目录，支持为每个微服务绑定默认源库/目标库 |
| **Git 变更分析** | 支持**分支 / Tag 选择器**定位 Commit 区间，基于 **JGit `TreeFilter.ANY_DIFF` 差异优先扫描 + JavaParser** 对比 MyBatis XML / Mapper SQL 变更；内置 **Blob SHA-1 XML 与 AST 双缓存**显著提速，支持公共 SQL 片段展开、可视化 Diff 与一键导入用例 |
| **任务中心** | 异步执行代码扫描与批量回归任务，支持并发预验证、节流任务落盘、实时进度轮询（后台页签自动暂停）、查看日志、优雅取消、断点续跑与任务删除 |
| **SQL 测试** | 支持 **8 路并发批量 SELECT**、双库并发建连/执行（只读零额外 RTT + `fetchSize=200`）与 **6 路并发参数采样**（含索引去重）；DML 默认**事务回滚优先**且支持双库全阶段并发回放并经 `DmlVerifier` 校验；增强比对支持零缩进热路径加速、忽略零点时分秒、忽略列、数值容差、空串按 NULL 对比、无序截断告警与列元数据精度/类型差异提示 |
| **参数配置** | 按作用域配置可复用的公共 SQL 测试参数预设，减少重复补参 |
| **接口测试** | 基于 **Apache HttpClient**（原生支持 `PATCH`）执行单条与**批量并发 HTTP 接口回归**，支持嵌套 JSON 路径与数组通配忽略（如 `data.traceId`、`data.items[].time`）及结构化 `fieldDiffs` 差异展示，可与 SQL 用例关联联动 |
| **结果与报告** | 通过轻量 `/api/meta` 启动与 H2 SQL 下推服务端分页（`/api/cases/query`、`/api/runs/query`）快速检索；结果详情弹窗支持**按需懒加载 JSON 与 100 行分页渲染**；提供 **DML 变更前/变更后/自定义校验可视化差异对比表**与 `align()` 行级主键对齐（同步支持 `emptyStringAsNull`）；一键导出 **HTML（支持 `includeRaw` 精简切换）/ Excel (`.xlsx`，支持超 26 列）/ PDF（O(L) 高速渲染 + 页码 + 内置中文字体）/ JSON**；支持按天数与保留条数组合清理历史记录 |
| **MCP 工具** | 内置 HTTP MCP Server（`/mcp`，JSON-RPC 2.0 + Streamable HTTP，面向 128k 上下文深度优化），纯内网零鉴权直连，原生适配 **JetBrains IDEA 插件** / Cursor / Cline；采用 **Smart-Compact 核心工具目录收口**（支持按工具禁用与旧工具名全兼容）、`Mcp-Session-Id` 与 `notifications/cancelled` 真取消、按需 `resources/*` & `prompts/*`（0 常驻 Token 税）；新增 `render_and_explain_sql`（OGNL 渲染 + 只读 EXPLAIN + 方言兼容参数）、`manage_task`、`start_batch_task`、`list_batches`、`analyze_failed_cases` 根因聚类模式；独立 `mcp_audit_log` 审计表支持软失败识别、BPE 加权 Token 统计与按工具聚合诊断看板 |

---

## 技术栈总览

- **后端**：JDK 1.8 + Spring Boot `2.7.18` + MyBatis `3.5.19`（`mybatis-spring-boot-starter 2.3.2`）+ Maven + 嵌入式 H2 `2.2.224` + Gson `2.11.0` + JGit `5.13.3` + JavaParser `3.25.10` + JSqlParser `4.6` + Apache PDFBox `2.0.32` + Apache HttpClient `4.5.14` + JUnit 5
- **内置驱动与字体**：`ojdbc8 19.24.0.0`、`opengauss-jdbc 5.1.0-og`、`NotoSansSC-Regular.ttf`（全离线 PDF 中文渲染）
- **前端**：React `18.3.1` + Vite `5.4.11` + `diff` (`jsdiff 5.2.0`)，产物内嵌于 Fat JAR 的 `static/` 目录，零外网 CDN 依赖
- **数据持久化**：嵌入式 H2（`${dataDir}/platform`）采用紧凑 JSON 存储与 SQL 下推分页查询，启动自动加文件锁（`.lock`）并自动备份迁移旧版 `state.json` / `records/` / `tasks/` / `mcp.json`

---

## 环境要求

- **运行环境**：仅需 **JDK 1.8（Java 8）**（运行已打包的 Fat JAR 无需安装 Node.js、Maven 或外部数据库）。
- **构建环境**（从源码构建）：JDK 1.8 + Maven 3.6+ + Node.js 18+（含 npm）。

---

## 任务中心

运行中的任务并排展示，刚结束的任务可在当前会话中收起。通过率将空结果一致计入通过并单独标注，分母不含跳过和未处理。新执行任务记录首个待复核和失败示例，点击报告可查看该批次历史。任务日志支持行内筛选、复制和放大。

中止前确认影响，已处理结果保留。扫描、参数生成和明确允许续跑的只读执行批次可在核对范围后继续。已处理的异常项不重复执行。允许写入或提交的执行批次禁止自动重放。旧记录缺少许可标记时不提供执行续跑入口。

历史页支持状态、类型、时间和关键字组合查询。全选当前页只影响本页，全选筛选结果覆盖所有匹配页，两者都保留筛选外的勾选。条件清理从全部历史中按状态和类型匹配，保护最近指定条数后筛选时间，预选会替换已有勾选。调整后确认删除才会移除任务、日志及对应扫描结果。已导入用例和执行报告保留。

## Git 变更分析

1. **选择服务与版本**。首次展开服务会读取分支和提交。同分支历史支持按摘要、哈希搜索，已选基准和目标分别高亮。批量配置默认采用同分支最新提交，预检不通过的服务保留勾选，启动前需确认跳过。浏览器本地记住上次成功启动的版本配置，刷新页面后重新读取分支，手动指定的提交保持固定。点击「清空版本配置」可移除记忆。
2. **扫描进度与记录**。运行中任务排在历史记录前。新任务按服务列出实际对比的提交，可单独或批量重试失败项。重试产生独立扫描，原任务仍可查看。历史记录清理支持勾选或按时间、数量预选，确认后删除扫描结果，保留已导入用例。
3. **变更结果与导入**。默认按 Mapper 文件分组，可切换平铺。筛选保留已选 SQL，切换批次会重置选择。删除项只供查看。行内与大窗口分别记住代码布局，长代码支持折叠和差异跳转。导入预览可逐项排除，本批已导入项跳过，跨批次新建用例并按现有规则尝试继承同组参数。成功后可点击「查看本次用例」仅查看本次新增的记录。

全部变更文件按微服务分组。开启深度分析后，可从关联接口查找 SQL，也可在 SQL 明细中查看调用链。生成双环境接口草稿时请按微服务选择，默认勾选新接口，已有接口不可选。保存草稿不会发送接口请求。

## 项目与微服务

- 按项目或关键词筛选时，系统会取消勾选不再匹配的服务。表头全选覆盖符合筛选条件的所有分页。点击「编辑」可调整项目、数据源绑定和接口配置。
- 打开列表或详情时不会自动检测 Git。可逐行检测，也可点击「检测全部」检查所有已登记仓库，包括当前筛选条件以外的仓库。
- 扫描目录后默认只展示未导入的仓库。批量设置项目或数据源时，展开「变更预览」可逐项核对，保存时只提交有变化的服务。

## 数据源管理

- 列表保留源库橙色、目标库青色标识。批量连接测试只覆盖点击时符合角色和搜索条件的数据源，按钮显示测试数量。点击失败状态可在行内查看报错、复制错误信息并重试。
- 首次使用默认填写完整 JDBC URL，也可切换为分项填写。浏览器只记住录入方式。分项修改实时更新连接串，同一方言保留原有附加参数。多主机、TNS 等无法解析的地址请使用完整地址模式。
- 新增、复制或编辑后，保存前自动测试连接。本次编辑中已通过测试且连接配置未变时可直接保存，修改名称无需重新测试。测试失败后可修改配置重试，或选择「仍然保存」，列表会保留失败状态。

## 接口测试

- 左侧默认按微服务分组，也可以按最近一次执行结果分组、搜索接口、筛选异常。全选作用于当前筛选结果，切换筛选时保留勾选，执行前可核对全部选中的接口。拖动分隔线调整宽度，双击复位。
- 右侧编辑请求，原系统和迁移后的完整地址随路径更新。切换接口保留独立草稿，Ctrl+S 保存当前接口，也能保存全部草稿。刷新或离开浏览器前请先保存。单条执行使用已保存的接口配置，悬停或点击执行按钮旁的箭头可选择单端。单端执行可能与另一端的历史响应比较。
- 顶部公共配置只作用于批量执行，收起后仍显示覆盖摘要。公共地址留空时沿用各接口地址，同名请求头优先使用公共值。执行前请核对实际请求地址，确认后将向两端发送真实 HTTP 请求。切勿对生产环境运行可能写入数据的接口。
- 在响应差异中勾选 JSON 字段加入忽略列表，或展开「忽略字段」自行填写路径。数组下标按具体位置添加。保存后在下次对比时生效，不修改历史记录。HTTP 状态码与整段非 JSON 响应不支持作为 JSON 字段忽略。

## 快速构建

### 1. 构建前端（React → `src/main/resources/static/`）

Windows PowerShell：

```powershell
cd frontend
npm.cmd install
npm.cmd run build
cd ..
```

Linux / macOS：

```bash
cd frontend
npm install
npm run build
cd ..
```

### 2. 编译、测试并打包 Fat JAR

Windows PowerShell：

```powershell
mvn.cmd clean package
```

Linux / macOS：

```bash
mvn clean package
```

打包完成后，`target/` 目录会自动产出完整部署包：
- `target/db-migration-tester-0.10.0.jar` — 单可执行 Fat JAR（含前端静态资源 + 内置驱动 + 内置中文字体）
- `target/start.bat` / `target/stop.bat` — Windows 一键双击启停脚本
- `target/start.sh` / `target/stop.sh` — Linux / macOS 一键启停脚本

---

## 启动、停止与运行配置

本工具定位于 **纯内网离线自用**，不设登录鉴权与数据脱敏门槛，启动即可直接访问页面、接口及 `/mcp` 端点（含自由只读 `query_test_data`），数据源密码默认明文保存并自动兼容读取历史密文，同时保留 **DML 默认事务回滚优先与双端校验** 防止误改测试库数据。

### 方式一：一键脚本启停（推荐）

将 `target/` 目录下的 `db-migration-tester-0.10.0.jar` 与对应平台的启停脚本放在同一目录即可使用：

- **Windows 本地使用**：
  - 双击 `start.bat`：后台启动服务、等待端口就绪并自动打开浏览器访问 `http://127.0.0.1:8080`；
  - 双击 `stop.bat`：优雅停止服务并清理残留进程。
- **Linux / macOS 服务器使用**：
  - 执行 `chmod +x start.sh stop.sh` 后，运行 `./start.sh` 启动、`./stop.sh` 停止（支持按 `PORT` 精准关闭指定端口实例）。

脚本支持通过环境变量自定义运行参数：

| 环境变量 | 默认值 | 说明 |
|---|---|---|
| `PORT` | `8080` | 服务监听端口 |
| `DATA_DIR` | `<脚本同目录>/migration-data` | 持久化数据目录（H2 数据库、密钥、上传驱动） |
| `JAVA_OPTS` | `-Xms256m -Xmx1024m` | JVM 启动参数 |
| `NO_OPEN_BROWSER` | 空（仅 Windows） | 设为 `1` 时启动后不自动打开浏览器 |
| `NO_PAUSE` | 空（仅 Windows） | 设为 `1` 时脚本退出前不等待倒计时/按键 |

### 方式二：命令行直接启动

默认监听 `0.0.0.0:8080`，内网免登录开箱即用：

```bash
# 直接启动（默认 0.0.0.0:8080）
java -jar target/db-migration-tester-0.10.0.jar --port=8080 --data=/data/migration-data

# 仅限本机访问（可选）
java -jar target/db-migration-tester-0.10.0.jar --port=8080 --bind=127.0.0.1 --data=/data/migration-data
```

### 常用启动参数与配置项

| 参数 / 配置项 | 默认值 | 说明 |
|---|---|---|
| `--port=<端口>` | `8080` | HTTP 服务端口（`1-65535`） |
| `--bind=<地址>` | `0.0.0.0` | 监听网卡地址（如仅本机可设为 `127.0.0.1`） |
| `--data=<目录>` | `migration-data` | 数据存储目录（也支持环境变量 `MIGRATION_DATA_DIR`） |
| `--migration.max-rows=<行数>` | `500` | 单次 SQL 查询结果最大拉取与比对行数 |
| `--migration.max-cell-chars=<字符数>` | `4096` | 单单元格截断上限 |
| `--migration.query-timeout-seconds=<秒>` | `30` | SQL 执行超时时间 |
| `--migration.sample-timeout-seconds=<秒>` | `8` | 参数采样超时时间 |
| `--migration.pdf-font=<字体路径>` | 内置 `NotoSansSC-Regular.ttf` | 自定义 PDF 报告字体文件路径 |

---

## V0.10.0 测试与验收

- SQL 测试清单分别展示参数状态、最近一次主执行和人工结论。点击结果查看技术记录，点击详情打开下方编辑区。修改状态可单条操作或跨页勾选后批量处理。修改 SQL、参数或数据源后应重新执行，既有执行记录保留。
- 参数配置左侧按项目筛选范围，拖动分隔线调整宽度，双击复位。右侧可切换表格和 JSON，前导零值选文本，数组及对象选 JSON。点击来源查看已保存的上级值与本级草稿合并后的结果，手工填写的用例参数优先。
- 表格支持跨范围搜索定位。勾选本级参数后可批量删除或复制至多个微服务，复制时默认保留同名值。删除清单会显示恢复的继承值。两种操作仅更新草稿，Ctrl+S 保存当前范围，保存全部草稿会逐个提交，失败时保留未提交的草稿。全局或项目参数变更会先预览受影响的微服务。草稿仅在当前页面会话内保留，刷新前请保存。
- 在项目与微服务的编辑弹窗展开「接口测试地址与服务前缀」，配置两个 HTTP 地址及可选路径。深度扫描后按微服务勾选 SQL，点「生成接口用例」预览并选择接口，确认后导入相关 SQL 并保存草稿，重复接口保留首条关联。不会自动发送请求。请核对推断的方法、路径占位符、请求头和业务参数后再在测试库环境执行。
- 结果与报告默认按用例取最新主执行（选定批次后在批次内取最新）。复测结果和时间与主执行同排，展开「详情」可对照两次执行，全部历史中复测也独立列出。显示列、列宽和顺序可调整。
- 验收总览可在技术结果与当前人工结论之间切换。数字覆盖批次和搜索条件下的所有页，点击数字筛选，再次点击清除。空结果一致单列并计入通过。人工结论不改变执行事实，批量修改限本页勾选的 SQL 用例。
- 导出预览展示所选范围、数量、字段和前三条摘要。最新结果导出在主执行记录附加复测结果和时间，复测不重复计数。
- 「导出报告」可选勾选记录、当前筛选、选定批次或全部历史，以及 Excel、HTML、PDF、JSON。默认不附 SQL 与绑定值，开启完整记录会包含业务数据，请仅在获授权的环境内保管。
- 首次启动自动给 H2 的 repos 增加可空 api_env 列。升级前请停止旧版并备份数据目录。

## V0.9.0 用例处理流程

1. 导入扫描结果后，缺参项显示「待 DevAgent 补充」，无参项显示「待执行」，有历史参数时先验证。导入本身不访问业务库。
2. 在 SQL 测试页勾选用例，点击「一键自动测试」。平台按原用例联合采样，保留可识别的固定条件和关联关系，双端验证命中后原位保存并执行查询。失败保留原值，查看来源及验证记录。写入另走批量执行或回滚工具。
3. 前台每四秒同步当前分页，后台及弹窗暂停。正在编辑的草稿会保留，出现更新标记时请先核对。用「处理当前用例」或「处理勾选项」确认、转交、忽略或恢复。已确认通过、已忽略、原 SQL 异常和业务未使用会从网页批量任务排除，恢复后可重测。历史执行记录保持不变。
4. DevAgent 用 `get_pending_cases(scope="ai")` 领取待办，用 `get_case_detail` 查看尝试记录和缺参原因，再结合业务源码反查数据。调用 `validate_test_parameters` 时可传 `values={"_constants":{"demo.State@ACTIVE":"A"}}` 及其他参数。用例常量优先于环境变量，以 JDBC 参数绑定，不加载业务类。用 `runImmediately=true` 立即回放。无参查询调用 `generate_test_parameters` 会直接执行。
5. 双端空且结构兼容时单列统计「空结果一致」，未覆盖有数据的分支。确认接受后用 `allowEmpty=true` 保存双空查询参数。单侧为空记数据差异。对于简单单表查询，平台最多探测四个顶层固定字符串等值条件，仅在源库确无匹配时给出具体条件。
6. 无别名单列函数或计算表达式按位置和兼容类型比较，保留原始列名提示。依赖列名映射时开启「严格核对无别名单列表达式的列名」。差异按业务键和字段并排展示，截断样本中的缺行不能证明全表缺失。
7. MERGE 仅允许双端事务回滚。影响行数相同仍为部分验证，可补充自定义查询核对前后结果。其他写入被阻止时查看核验阶段、影响行数及业务键。回滚异常须立即核查数据库。

## 核心能力详解

### 1. 高规模深度性能架构（V0.5.0 ~ V0.7.0 持续演进）

针对大规模用例库、高频批量回归、大型 Git 仓库与真实跨机房高延迟数据库场景，平台对前后端全链路实施了深度性能优化：

- **轻量 `/api/meta` 与服务端分页**：首屏加载改用轻量 `/api/meta` 元数据接口，用例列表与执行记录页全面切换为后端 SQL 下推分页（`/api/cases/query`、`/api/runs/query`），结果详情弹窗支持**按需懒加载 JSON 明细与 100 行分页渲染**，在海量用例与大结果集下保持流畅交互。
- **高并发批量回归与采样流水线（V0.7.0 升级）**：批量 SELECT 回归升级至 **8 路并发**、批量参数采样升级至 **6 路并发**（单源连接池扩至 16、查询池 24 线程、采样池 16 线程），只读 SELECT 保持默认 `autoCommit=true` 消除每次 4 次多余网络 RTT 并开启 `setFetchSize(200)`；全链路并发建连内置中断/异常连接守卫杜绝泄漏。
- **零 RTT JDBC 连接池复用**：连接池引入 **30 秒健康宽限期**内免探活零 RTT 复用、**默认 Schema 缓存**与**空闲连接自动回收**，大幅削减短查询与批量任务的建连与网络往返开销。
- **H2 紧凑 JSON 存储**：H2 数据库持久化层切换为紧凑 JSON 序列化存储，减少磁盘占用与读写反序列化耗时。
- **零缩进 `ResultComparator` 比对热路径**：移除 `ResultComparator` 热循环中的冗余格式化（pretty-print）开销，显著加速大结果集逐行比对并降低 GC 压力。
- **Git 差异优先高速扫描与 XML 缓存**：基于 JGit `TreeFilter.ANY_DIFF` 仅追踪实际变更路径，并新增基于 **Blob SHA-1 的 MyBatis XML 解析缓存**（与 AST 缓存协同），大幅缩短大仓库重复扫描耗时。

#### 性能表现（V0.9.0 实测更新）

V0.9.0 在 Windows、JDK 8 和 H2 上复测了全量前后端性能（后端 103/103 JUnit 5 测试含 `PerformanceBenchmarkTest` 11/11、前端 `node --test` 21/21 + Vitest 64/64、Fat JAR 20 并发实机压测与前端大数据集渲染压测）：

| 压测维度（V0.9.0 新增/复测优化） | 优化前基线（V0.8.0 / 重构初版） | V0.9.0 实测表现 | 提升效果 |
|---|---|---|---|
| **前端入口 JS 产物分包（Vite `manualChunks` + `React.lazy`）** | 单 Chunk `796.31 kB`（gzip `244.77 kB`，触发 `>500 kB` 告警） | 入口 `133.11 kB`（gzip **`43.76 kB`**），0 体积/CSS 告警 | 首屏核心包体积缩小 **83%** |
| **前端大列表渲染（`ReposPage` 200×500 / `ScanPage` 500 / `McpPage` 500）** | `444.2 ms` / `638.0 ms` / `215.5 ms`（`10,220 ~ 14,290` DOM） | **`58.4 ms`** / **`119.1 ms`** / **`31.1 ms`**（`600 ~ 1,524` DOM） | **5.4x ~ 7.6x 提速**，DOM 减少 **89% ~ 94%** |
| **`DiffBox` 超大偏移文本对比（>120 KB，900 行）** | `498.5 ms`（`16,270` DOM） | **`143.2 ms`**（`3,269` DOM，公共前后缀裁剪） | **3.5x 提速**，DOM 减少 **80%** |
| **Git 分支列表 `POST /api/branches`（20 并发）** | P50 `26.32 ms` / P95 `43.28 ms`（`683 req/s`） | P50 **`17.34 ms`** / P95 **`31.05 ms`**（**`1,009 req/s`**） | P50 **-34.1%**，吞吐 **+47.8%** |
| **MCP 审计轻量轮询 `POST /api/mcp/settings`（`includeSchemas=false`）** | 全量 `20,233 B`，P50 `7.91 ms`（`2,565 req/s`） | 精简 **`3,061 B`**，P50 **`2.92 ms`**（**`6,401 req/s`**） | 轮询载荷 **-84.9%**，吞吐 **2.50x** |
| **用例分页 `POST /api/cases/query`（20 并发 + H2 热点索引）** | P50 `10.26 ms`（`1,392 req/s`） | P50 **`9.20 ms`**（**`1,484 req/s`**） | P50 **-10.3%**，吞吐 **+6.6%** |
| **MCP 并发批处理 `POST /mcp`（Batch × 5，20 并发）** | P50 `11.12 ms`（`1,498 req/s`） | P50 **`8.78 ms`**（**`1,822 req/s`**） | P50 **-21.0%**，吞吐 **+21.6%** |

V0.8.0 在 Windows、JDK 8 和 H2 上复测 5,000 条用例与 10,000 条执行记录。普通关键词采用 LOCATE，含通配符或转义符的查询保留 LIKE。带服务名、关键词和最近执行记录的 50 条分页平均耗时 20.98 ms，25 条执行记录分页平均耗时 1.54 ms。500 行 × 60 列的无序比对平均 24.45 ms。基准结果受机器负载影响。

以下数据基于本仓库内置压测套件（`mvn test -Dtest=PerformanceBenchmarkTest`）与打包后 Fat JAR 实机压测测得（环境：Windows + JDK 1.8，H2 模拟双库并发及本地 Mock HTTP）：

| 压测维度 | 测试规模 / 串行基线 | V0.5.0 实测表现 | 提升效果 |
|---|---|---|---|
| **海量用例与记录分页** | 5,000 用例 + 10,000 执行记录（全量 `/api/state` 约 `4,007.2 KB`） | `/api/meta` 仅 **`445.5 KB`**；`queryCases(50条+lastRun)` **`14.69 ms`**；`queryRuns(25条)` **`0.76 ms`**；单用例最近记录 **`0.17 ms`**；批量清理 7,000 条 **`212.8 ms`** | 首屏与刷新载荷缩小 **9.0x**，分页毫秒级响应 |
| **JDBC 连接池零 RTT 复用** | 200 次带默认 Schema 借用与归还 | 总耗时 **`31.92 ms`**，单次均值 **`0.160 ms`**，零 RTT 复用命中 **199 / 199** | 每次借用省去 3 次数据库网络往返 |
| **大宽表结果比对热路径** | 500 行 × 60 列（30,000 单元格） | 有序比对 **`3.25 ms`**、无序比对 **`9.59 ms`**、复合键对齐 **`5.79 ms`** | 零格式化开销，毫秒级完成 |
| **批量并发 SELECT 回归** | 18 条用例 × 双库 × 80ms（逐条 ~1,440ms / 全串行 ~2,880ms） | 总耗时 **`497.5 ms`**（18/18 通过） | **2.9x ~ 5.8x 提速** |
| **双库并发 SELECT / 参数预查** | 单侧模拟延迟 150ms / 120ms（串行基线 ~300ms / ~240ms） | 双库并发 SELECT **`155.2 ms`**、并发预查 **`124.5 ms`** | **1.93x 提速** |
| **并发批量 HTTP 接口回归** | 8 个接口 × 双端 × 60ms（串行基线 ~960ms） | 总耗时 **`166.9 ms`** | **5.75x 提速** |
| **Git 500 XML 单仓快扫** | 500 个 XML 文件中仅修改 2 个 | 差异优先快扫 **`2.8 ms`**（仅读 4 个变更 Blob）；全仓快照缓存热扫 **`58.9 ms → 11.7 ms`** | 跳过 99% 未变更文件，热扫提速 **5.0x** |
| **Git 深度调用链 AST 缓存** | 60 个 Java + 20 个 XML（20 个端点） | 冷扫 **`121.6 ms`** → 热扫 **`5.3 ms`** | **22.74x 提速** |
| **多格式报告导出** | 250 条富记录（含中文字体与每条 12 行结果） | XLSX **`61.6 ms`**、PDF **`114.5 ms`**、HTML 精简 **`20.6 ms (175 KB)`** vs 完整 **`95.0 ms (1.92 MB)`** | HTML 体积缩小 **11.0x** |
| **Fat JAR 实机 HTTP 吞吐** | `http://127.0.0.1:8080/api/meta` 连续 100 次请求 | 总耗时 **`355 ms`**，平均 **`3.55 ms/次`** | **`281.6 req/s`** |

### 2. 并发执行与批量提速

- **双库并发 SELECT**：源库（Oracle）与目标库（GaussDB/openGauss）并行建连并拉取查询结果，结合 **8 路批量并发**显著缩短单条与批量回归耗时。
- **并发参数预验证与采样**：批量执行与参数校验阶段并发探活双端命中情况，快速标记就绪用例与跳过原因。
- **批量并发 HTTP 回归**：支持通过 `/api/apiBatchRun` 接口与前端批量勾选执行，对多个微服务接口并行发起双端比对。

### 3. 增强结果比对与行级对齐

在 SQL 测试执行与报告查看中，支持针对 Oracle → GaussDB 迁移常见差异按需配置比对选项：

- **忽略零点时分秒（`ignoreMidnightTime`）**：将 `2025-01-01 00:00:00` 与 `2025-01-01` 视为等价，平滑处理 Oracle `DATE` 与 GaussDB `DATE`/`TIMESTAMP` 格式化差异。
- **忽略指定列（`ignoreColumns`）**：跳过时间戳、流水号等动态列，聚焦业务字段比对。
- **数值容差（`numericTolerance`）**：允许浮点/小数在指定误差范围内判为一致。
- **Oracle 空串按 NULL 对比（`emptyStringAsNull`）**：主比对与 `/api/align` 行级主键对齐视图采用完全一致的判定逻辑。
- **无序截断告警与列元数据差异提示**：当查询缺少 `ORDER BY` 且命中 `max-rows` 截断上限时发出风险提示；同时提示双端列类型、精度、可空性等元数据差异。

### 4. DML 写入校验、可视化对比表与采样增强

仅连接获授权的测试库，**默认回滚**。用例中的业务键填写两端对应的唯一非空列名（复合键使用英文逗号；留空时按 `id` 检查，仅在校验结果集内检查唯一性，不推断数据库主键）。

- **完整 DML 校验规则**：`INSERT` 比对写入前后完整结果并核对新增键与既有记录不变；`UPDATE` 支持带表别名的语句，要求目标键集合稳定、赋值可验证且发生变化；`DELETE` 支持带表别名的语句，先比对删除前记录并确认删除后目标集合为空。自定义校验必须成对提供且不能替代自动核对；影响行数必须相同且大于零，任何未命中、截断、差异或缺少业务键均禁止提交。
- **可视化执行详情对比表**：前端结果详情页直接展示 DML **变更前 / 变更后 / 自定义校验**双端结构化对比表，差异字段高亮一目了然，并对高精度数值格式（如 `150` 与 `150.00`）自动规范化比对避免误报。
- **真实提交双端保护**：即使校验通过仍需明确授权；两端按顺序提交，无法保证跨库原子性，若出现单边提交警告或待确认状态，请停止重试并按运行记录逐库人工核对。
- **智能参数采样与 MyBatis 渲染扩展**：引入 **JSqlParser 4.6**，扩展 `SqlParameterSampler` 对 `WITH` CTE、Oracle 2/3 层内联视图 `ROWNUM <= ?` 分页、`TO_DATE` 日期时间掩码（`YYYY-MM-DD HH24:MI:SS`、`YYYY/MM/DD`、`YYYYMMDDHH24MISS` 等）、引号标识符、`JOIN`、`OR` 条件、双 `<foreach>` 及无参子查询/简单关联 `EXISTS` 的解析与采样能力；`MyBatisSqlRenderer` 支持独立 `<![CDATA[ ... ]]>` 片段；编辑器与表单完整保留高精度小数与科学计数法数值文本（拒绝指数绝对值大于 `10000` 的数字）。

### 5. 接口回归增强、Git 扫描提速与分页/导出优化

- **HTTP 接口深度比对**：支持按嵌套 JSON 路径与数组通配忽略动态字段（如 `data.traceId`、`data.items[].time`），返回结构化 `fieldDiffs` 列表便于快速定位差异。
- **Git 分支 / Tag 选择与 AST 缓存**：Commit 扫描页面支持通过 `/api/branches` 切换分支或 Tag 拉取提交列表；深度 JavaParser 调用链扫描按 Git Blob SHA-1 缓存解析结果，重复扫描同一代码库大幅提速。
- **H2 SQL 下推分页与记录清理**：新增 `/api/cases/query` 与 `/api/runs/query` SQL 下推分页检索接口，大数据量下保持低内存与快速响应；修复按「保留天数 + 保留条数」组合清理历史执行记录时的联动逻辑。
- **多格式报告导出优化**：修复 Excel (`.xlsx`) 超过 26 列（`AA`+ 列名）时的列坐标异常；PDF 导出优化为 O(L) 线性断行渲染并自动添加页码；HTML 报告新增 `includeRaw` 开关，可按需导出精简版以大幅减小文件体积。

### 6. 默认 Schema 与批量执行

在「数据源」中分别编辑源库和目标库，填写默认 Schema，保存后点击「连接测试」（如源端 `DEMO`、目标端 `demo`，留空沿用数据库默认设置）。旧库启动时自动补列；选择 Schema 不会授予额外权限，也不会替换 SQL 中已显式指定的表前缀。

已保存的 SELECT 用例单条执行后，若两端均有数据且脚本、参数与数据源未变化，参数自动标记为就绪；批量执行旧草稿时，平台会并发只读预验证待确认的 SELECT，并在任务日志中记录缺参、未命中或写操作待审核等跳过原因。

---

## 内置 HTTP MCP Server（纯内网直连 · 128k 上下文深度优化 · IDEA Streamable HTTP 原生适配）

「MCP 工具」首次打开工具目录，之后记住上次页签。拖动分隔线调整列表宽度，双击还原。单个工具开关立即生效，整组启停需点击「保存并生效」。切换工具保留说明草稿，点击「保存说明」只提交当前工具的说明。入参表和完整 Schema 可分别展开。

「接入配置与自检」可在页内展开。运行策略默认展示常用设置，记住手动展开的分组。调用审计支持按时间查看、按工具汇总，点击顶部异常数量可直接查看对应记录。

在网页「**MCP 工具**」页面启用后，平台会在 `/mcp` 暴露符合 **MCP Streamable HTTP（JSON-RPC 2.0）** 标准的 MCP 服务（协议版本协商支持 `2024-11-05`、`2025-03-26`、`2025-06-18`、`2025-11-25`）。针对纯内网自用场景，全工具免鉴权直连、不做业务数据/PII 脱敏（报错日志自动脱敏 JDBC 账号密码凭据），支持 `Mcp-Session-Id` 会话追踪、`notifications/cancelled` / `DELETE /mcp` 实时取消在途查询、长任务按需 SSE 保活、CORS 预检与浏览器 CSRF `Content-Type` 防护，同时严禁直接提交 DML 写库（`run_dml_rollback` 强制 `WHERE` 校验与纯回滚实测，正式写库仍需经 `create_dml_task` 转交网页人工审核）。

面向内网 128k 上下文 AI 的全链路性能、协议与 Token 优化：
- **Smart-Compact 工具目录收口（`compactCatalog`，默认开启）+ 按工具禁用开关（`disabledTools`）**：将重复与碎片化入口收口为精炼高信噪比的核心工具集，砍掉冗余 Schema 样板并在前端按 **BPE 加权公式**（CJK × `0.75` + JSON 标点 × `0.55` + 其余 ASCII × `0.28`）实时核算常驻 Token 与占 128k 比例；同时支持在「MCP 工具」页按分组/单工具启用禁用，且旧工具名（`manage_scan_task`、`get_scan_results`、`import_scan_cases`、`sample_test_data`、`update_test_cases`）在 `tools/call` 仍 **100% 静默兼容**。
- **0 常驻 Token 税的 `resources/*` 与 `prompts/*`**：提供 `dmt://guide/workflow`、`dmt://services`、`dmt://cases/{caseId}` 资源以及 `triage-failed-cases`、`fix-sql-case`、`scan-and-verify-commit` 提示词模板，按需拉取不占用每轮 System Prompt 空间。
- **四级语义裁剪 + 结构化骨架兜底（`McpBudgetGuard`）**：采用 `G_MCP` 禁 HTML 转义并保留数据区显式 `null`（修复 Oracle `""` 与 GaussDB `null` 右侧蒸发问题）；超预算时按 4 级语义优先级裁剪并保持同级双端数组对称缩容、回写一致的 `hasMore`/`nextOffset`/`resumeHint`，极端超限时退回结构化紧凑骨架（标记 `fallbackUsed: true`）彻底废除双重转义 `preview`。
- **生产级双库元数据与只读护栏**：`McpMetadataInspector` 集成 JSqlParser 表提取、Oracle 同义词/DBLink/合并 PK+索引查询、GaussDB/openGauss `search_path` + `pg_catalog`/`pg_synonym`、等价类型归一化、Single-Flight 防并发击穿、30s 负缓存与可配置 TTL（`30~3600s`）；`McpProbe` 对生产源/目标库（Oracle/openGauss/PostgreSQL）强制 `SET TRANSACTION READ ONLY` + `rollback` 与 SQL 行数下推、256KB 熔断保护。
- **独立审计表 `mcp_audit_log` 与按工具聚合诊断看板**：持久化所有工具调用与协议错误（可配置保留 `100~10000` 条），精准区分「成功 / 业务软失败（`soft_fail`）/ 异常（`error`）」，提供 `GET /api/mcp/audit` 服务端检索排序与按工具维度聚合看板（含高频重试告警、Token 消耗、截断/兜底降级率与缓存命中率），并在左下角资源监控抽屉展示 MCP 运行健康与线程池队列深度。

### JetBrains IDEA 插件（Streamable HTTP）接入示例（推荐）

在 JetBrains IDEA 中打开 `Settings → Tools → AI Assistant / MCP Servers`，选择 **Streamable HTTP** 类型，填入接入地址或粘贴以下 JSON（也可直接从网页「**MCP 工具 → 接入配置与自检**」一键复制）：

```json
{
  "mcpServers": {
    "migration-tester": {
      "type": "streamable-http",
      "url": "http://127.0.0.1:8080/mcp",
      "timeout": 60
    }
  }
}
```

> 如服务端部署在内网其他主机，或分享配置给同事的 IDEA 插件，请将 `127.0.0.1:8080` 替换为本机实际内网 IP 与端口（无需配置 `Authorization` 请求头）。Cursor / Cline / 通用 MCP 客户端同样支持从「MCP 工具」页一键复制对应片段。

### 命令行三步握手探活示例（Windows PowerShell 5.1 / Linux curl）

Windows PowerShell 5.1（避免 bash `\` 换行报错）：

```powershell
$url = "http://127.0.0.1:8080/mcp"
# 1. initialize 握手并读取协商协议与 Mcp-Session-Id
$initBody = '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"ps-probe","version":"1.0"}}}'
$initResp = Invoke-WebRequest -Method Post -Uri $url -ContentType "application/json; charset=utf-8" -Headers @{ Accept = "application/json, text/event-stream" } -Body $initBody -UseBasicParsing
$proto = ($initResp.Content | ConvertFrom-Json).result.protocolVersion
$hdrs = @{ Accept = "application/json, text/event-stream"; "MCP-Protocol-Version" = $proto }
if ($initResp.Headers["Mcp-Session-Id"]) { $hdrs["Mcp-Session-Id"] = $initResp.Headers["Mcp-Session-Id"] }

# 2. 发送 notifications/initialized（期望返回 HTTP 202）
Invoke-WebRequest -Method Post -Uri $url -ContentType "application/json; charset=utf-8" -Headers $hdrs -Body '{"jsonrpc":"2.0","method":"notifications/initialized"}' -UseBasicParsing | Select-Object StatusCode

# 3. 拉取暴露工具目录 tools/list
Invoke-RestMethod -Method Post -Uri $url -ContentType "application/json; charset=utf-8" -Headers $hdrs -Body '{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}' | ConvertTo-Json -Depth 4
```

Linux / macOS (`curl`)：

```bash
curl -sS -i -X POST "http://127.0.0.1:8080/mcp" -H "Content-Type: application/json" -H "Accept: application/json, text/event-stream" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"curl-probe","version":"1.0"}}}'
curl -sS -i -X POST "http://127.0.0.1:8080/mcp" -H "Content-Type: application/json" -H "MCP-Protocol-Version: 2025-03-26" \
  -d '{"jsonrpc":"2.0","method":"notifications/initialized"}'
curl -sS -X POST "http://127.0.0.1:8080/mcp" -H "Content-Type: application/json" -H "MCP-Protocol-Version: 2025-03-26" \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}'
```

### Smart-Compact 核心工具目录（旧入口静默全兼容）

- **服务发现、Git 扫描与异步任务编排**：
  - `list_services` — 分页查服务名、仓库路径与双库数据源 ID
  - `list_git_commits` — 查服务分支/Tag 与最近提交历史（支持 `offset` 与 `includeBranches`）
  - `scan_sql_changes` — 扫 Git 提交 SQL 变更（事件驱动 `waitSeconds` 与 `autoImport=true` 自动导入）
  - `manage_task` — **统一任务控制入口**（收口替代 `manage_scan_task` / `get_scan_results` / `import_scan_cases` 并支持批量任务：`action="status"|"wait"|"logs"|"stop"|"resume"|"list"|"scan_results"|"import_cases"`，支持事件驱动等待与增量 `logCursor`）
  - `start_batch_task` — 面向 `>20` 条用例发起异步批量执行/取参任务并产出 `batchId`（强制 `commit=false`）
  - `list_batches` — 分页查询执行批次 ID、名称与创建时间
- **用例洞察、表元数据与参数治理**：
  - `get_pending_cases` — SQL 索引分页查待补参/全部用例（支持 `kind`、`hasParams` 与列式 `format="compact"` 省 60% Token）
  - `get_case_detail` — 1-Turn 排障诊断包（支持 `caseId` 或 `service+keyword`，默认 `sqlView="diff"` 与 `metaMode="referenced"`，按需展开 `includeAttempts`/`includeReviewHistory`）
  - `get_table_metadata` — 查双端/单端表结构与等价类型归一化差异（支持传 `service`、`includeComments`、`onlyIncompatible=true`、`refresh=true` 与可配置 TTL 缓存）
  - `generate_test_parameters` — 6 路并发采样验证参数（`≤20` 条，支持 `dryRun=true` 吸收旧 `sample_test_data`、`onlyNonPass=true`）
  - `validate_test_parameters` — 双库并行验参/原位保存/即测（单条或 `items≤20`，支持 `validate=false` 吸收旧 `update_test_cases`、`expectedVersion`、`allowEmpty` 与 `runImmediately=true`）
  - `mark_case_status` — 支持单条 `caseId` 或批量 `caseIds[]`（`≤100`）登记人工状态与依据（人工确认通过仅限网页）
- **双库执行、改写沙箱、SQL 诊断与 DML 回滚实测**：
  - `run_select_tests` — 8 路并发执行就绪 SELECT（`≤20` 条，支持 `onlyNonPass=true`、`keys` 与 `compareOptions` 5 键，直出 `diffSamples` 与 `renderedSql`）
  - `compare_ad_hoc_sql` — 双库沙箱比对改写 SELECT（支持 `service` 自动解析数据源、`saveMode="none"|"onPass"|"force"` 防差异误覆盖、`recordRunOnPass=true` 原子通过回写并记账 `runs`、`expectedVersion` 乐观锁与 `emptyNullOnly`/`midnightTimeOnly`/`rowOrderOnly` 自动诊断）
  - `render_and_explain_sql` — **只读诊断工具**：一步完成 MyBatis OGNL 渲染 + 可选双库只读 `EXPLAIN`（严禁 `ANALYZE`）+ 可选双库兼容参数探查（Oracle `NLS_*` / GaussDB `sql_compatibility` & `behavior_compat_options`）
  - `run_dml_rollback` — 强制回滚实测 DML（统一 `writeLock` + 强校验 `WHERE` + 未传 `keys` 自动主键推断，支持临时 `newScript`/`oldScript`/`saveOnPass` 打通 DML 改写闭环，绝不提交写库）
  - `create_dml_task` — 登记写库任务转交网页人工审核
- **失败聚类分析、数据探查与报告**：
  - `get_test_results` — 分页查执行历史摘要（支持 `service`、`onlyFailed`、`summaryOnly`）
  - `analyze_failed_cases` — **根因聚类引擎**（默认 `latestPerCase=true` 消除已修复历史干扰、默认 `view="clusters"` 按错误码/归一化指纹/差异子类型输出 Top-K 根因簇及 `summaryByCategory`，支持 `view="items"` 与 `service`/`batchId`/`category`/`errorCode`/`failedSide`/`table`/`keyword` 过滤）
  - `query_test_data` — 免凭据只读探查（支持 `service` 自动解析双库、`side="source"|"target"|"both"`、`format="compact"|"objects"`、`maxCellChars` 与生产库只读事务护栏）
  - `export_test_report` — 导出测试报告（`xlsx`/`html`/`pdf`/`json`，支持通过 `disabledTools` 按需关闭）
- **向下兼容旧工具名（Smart-Compact 目录默认隐藏，`tools/call` 全兼容）**：`manage_scan_task`、`get_scan_results`、`import_scan_cases`、`sample_test_data`、`update_test_cases`。

### 给内网 AI 的最短操作步骤

1. **扫改与任务编排**：调用 `list_git_commits({"service":"orders"})` 获取提交区间，调用 `scan_sql_changes({"service":"orders","before":"...","after":"...","waitSeconds":10,"autoImport":true})` 一步扫测导入；大仓库或 `>20` 条用例批测用 `start_batch_task` + `manage_task(action="wait"|"logs")` 跟进，`list_batches` 查历史批次。
2. **失败聚类与 1-Turn 定位**：大批量回归后先调 `analyze_failed_cases({"service":"orders"})`（默认 `view="clusters"` + `latestPerCase=true`）一眼看清 Top-K 根因簇；再对代表用例调 `get_case_detail({"caseId":"...","metaMode":"referenced"})` 一次拿齐 SQL Diff、参数、表结构差异，复杂渲染/执行计划或方言差异直接用 `render_and_explain_sql` 诊断。
3. **并发取参或批量验证一步执行**：批量自动采样调 `generate_test_parameters({"caseIds":[...],"onlyNonPass":true})`；用 `query_test_data(..., side="both")` 探出数据后，调 `validate_test_parameters({"caseId":"...","values":{...},"runImmediately":true})` 一步验参、保存并比对。
4. **改写验证与 DML 回滚闭环**：调优/改写 SELECT 用 `compare_ad_hoc_sql({"caseId":"...","newScript":"...","saveMode":"onPass","recordRunOnPass":true})` 原子完成验证、通过回写与记账；DML 改写先用 `run_dml_rollback({"caseId":"...","newScript":"...","saveOnPass":true})` 强制回滚实测，确需落库再调用 `create_dml_task` 转交网页人工审核。

失败时优先查看 `renderedSql`、`diffSamples`、`clusters` 与 `resumeHint` 避免循环重试；如需离线查阅完整约定，可直接读取 MCP Resource `dmt://guide/workflow`。

---

## 本地开发模式（前后端热更新）

开发调试阶段可同时启动 Spring Boot 后端与 Vite 开发服务器（已配置 `/api` 与 `/mcp` 自动代理到 `127.0.0.1:8080`）：

```bash
# 终端 1：启动后端
mvn spring-boot:run

# 终端 2：启动前端 Vite 热更新
cd frontend && npm run dev
```

开发完成后，请务必按照 **[AI_DEV_GUIDE.md](AI_DEV_GUIDE.md)** 执行前端构建、Maven 单元测试与 Fat JAR 打包验证。

---

## 仓库结构

- `pom.xml`、`src/` — V0.10.0 Spring Boot + MyBatis 后端源码、H2 Schema、MyBatis XML、内置字体与 JUnit 5 测试
- `frontend/` — V0.10.0 React 18 + Vite 5 前端源码（11 个业务模块，支持按需懒加载分包）
- `scripts/` — Windows (`start.bat`/`stop.bat`) 与 Linux (`start.sh`/`stop.sh`) 启停脚本
- `AI_DEV_GUIDE.md` — **AI 与团队开发交付规范**（拉取后可直接提供给 AI 上手开发）
- `CHANGELOG.md` — 版本变更记录
- `SECURITY.md` — 公开仓库安全规则
- `docs/` — 项目和历史产物清单文档
- `versions/` — 历史版本源码快照（如 `versions/v0.2.1-reconstructed`）

## 下载与历史版本

- **[下载已发布版本（JAR、使用说明等）](https://github.com/ZhangYunjie317/db-migration-tester/releases)**
- [查看所有历史版本快照](https://github.com/ZhangYunjie317/db-migration-tester/tree/main/versions)
- [查看 V0.2.1 恢复重建版源码](https://github.com/ZhangYunjie317/db-migration-tester/tree/main/versions/v0.2.1-reconstructed)

## 安全说明

本仓库为公开仓库，严格遵守 **[SECURITY.md](SECURITY.md)**。禁止提交真实数据库账号密码、内部 JDBC 地址、银行或客户数据、私有密钥、未经授权再分发的驱动，以及机密业务源码。提交前请务必检查源代码、配置、测试数据和 `git diff`。

## DevAgent / 内网 AI 取参与用例管理

推荐指令：请通过 migration-tester 批量调用 `generate_test_parameters`（上限 20 条，6 路并发），对未命中的用例查看失败提示并直接用 `query_test_data`（支持 `side="source"|"target"|"both"` 或直传 `targetId`）探查真实数据，再用原 `caseId` 调用 `validate_test_parameters`（支持批量 `items`、`expectedVersion` 乐观锁与 `runImmediately=true` 一步回放）。改写验证请用 `compare_ad_hoc_sql`，DML 安全实测请用 `run_dml_rollback`，均无需绕过 MCP 直调 REST 接口。

历史派生草稿由操作人复核后在网页勾选删除，MCP 不提供自动合并或删除。

SQL 测试支持跨页勾选后批量删除，确认后仅删除选中用例，保留运行历史。选中未保存编辑或编号失效时整批取消。

MCP 生成、更新、验证参数均按原 caseId 就地保存，draftId 与 caseId 相同。失败的采样或验证不覆盖旧值，并发编辑会拒绝过期保存。多组参数请先在网页复制用例。

foreach 标量集合按数组采样，用真实命中的一行生成单元素数组并重新执行双端验证。多个不同集合请使用不同的 item 名。对象数组仍需提供完整 values。

日期范围优先围绕满足业务过滤条件的样本取前后一天，支持 YYYYMMDD 日期键、原生日期及常用 TO_DATE 格式。保留同一行的账号等关联条件，双库验证通过才写回。

运行详情显示字段名、类型、精度和小数位，并提示缺列、类型不兼容或范围缩窄。MCP 运行摘要列出前 8 项差异。精度提示用于复核，不代表对所有可能取值兼容。

静态值引用 ${@example.Kind@OPEN} 可由管理员通过环境变量 DBMT_SQL_CONSTANTS 配置 JSON 映射（如 {"example.Kind@OPEN":"A"}）。重启生效，仅绑定标量值，不执行表达式或替换表名。

采样失败提示区分集合运算、带引号标识符和无法反推的条件，展示绑定名及去除字面值的表达式。请按提示提供 values，避免相同请求反复重试。

`query_test_data` 免凭据零白名单直连，支持任意单条只读 `SELECT` / `WITH ... SELECT` 查询（支持 `SELECT *`、函数、子查询、字面量及 `side="source"|"target"|"both"` 查单库或双库并发对比，默认 `format="compact"` 紧凑二维数组并兼容 `format="objects"`，默认最多 20 行、上限 200 行，禁止分号多语句与写操作）。`get_case_detail` 与 `sample_test_data` 默认直接返回完整真实参数值与采样结果，报错信息完整透出并附带渲染后 `renderedSql` 与差异行 `diffSamples`，便于纯内网快速排障；实时改写验证推荐使用 `compare_ad_hoc_sql`，DML 安全实测推荐使用强制纯回滚的 `run_dml_rollback`。
