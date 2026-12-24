# Database Migration Tester

面向 **Oracle → GaussDB / openGauss** 数据库迁移场景的一站式 **SQL 与 HTTP 接口回归测试辅助平台**。  
采用单可执行 Fat JAR 交付，支持 **100% 离线运行**、**内网开箱即用**、**内置 Oracle 与 openGauss JDBC 驱动**，并自带 **HTTP MCP Server** 供 AI 编程助手协同排障。

> **AI 协作上手**：如果你或同事准备使用 AI 工具参与本项目开发，请直接将根目录的 **[AI_DEV_GUIDE.md](AI_DEV_GUIDE.md)** 交给 AI 阅读，其中完整约定了技术栈、JDK 8 红线、安全规则、前端构建、Maven 打包、测试验证与中文 Git 提交流程。

---

## 核心特性与功能模块（V0.3.1）

平台内置 React 18 单页应用，涵盖 **11 个完整业务模块**：

| 模块 | 核心能力 |
|---|---|
| **工作台** | 汇总驱动、数据源、微服务、用例与测试批次状态，快捷查看运行中任务与近期测试结果 |
| **驱动管理** | Fat JAR **内置 Oracle (`ojdbc8 19.24.0.0`) 与 openGauss/GaussDB (`opengauss-jdbc 5.1.0-og`) 驱动**，启动自动注册；同时支持上传其他自定义 JDBC 驱动 |
| **数据源管理** | 管理源库（Oracle）与目标库（GaussDB/openGauss）连接，密码采用 **AES-128-GCM** 本地加密存储；内置按数据源隔离的轻量 JDBC 连接池，自动兼容 `jdbc:postgresql:` 转发至 openGauss 驱动 |
| **项目与微服务** | 自动扫描发现本地 Git 仓库与微服务目录，支持为每个微服务绑定默认源库/目标库 |
| **Git 变更分析** | 基于 **JGit + JavaParser** 对比指定 Commit 区间内的 MyBatis XML / Mapper SQL 变更，支持快速扫描与深度调用链扫描、公共 SQL 片段展开、可视化 Diff 与一键导入用例 |
| **任务中心** | 异步执行代码扫描与批量回归任务，支持实时进度轮询（后台页签自动暂停）、查看日志、优雅取消、断点续跑与任务删除 |
| **SQL 测试** | 双端渲染并执行 MyBatis 动态 SQL（内置 `OgnlSafetyGuard` 防注入）；支持只读采样智能补参、草稿防误丢；DML 默认**事务回滚优先**并经 `DmlVerifier` 校验；支持「Oracle 空串按 NULL 对比」、兼容类型归类及精准识别「数据差异（`review`）」 |
| **参数配置** | 按作用域配置可复用的公共 SQL 测试参数预设，减少重复补参 |
| **接口测试** | 基于 **Apache HttpClient**（原生支持 `PATCH`）执行微服务 HTTP 接口回归测试，可与 SQL 用例关联联动，内置云元数据与链路本地地址 SSRF 防护 |
| **结果与报告** | 按批次/关键字检索执行记录，支持行级结果主键对齐查看；支持一键导出 **HTML / Excel (`.xlsx`) / PDF（内置中文字体）/ JSON** 报告；支持历史执行记录清理 |
| **MCP 工具** | 内置 HTTP MCP Server（`/mcp`，JSON-RPC 2.0，面向 128k 上下文深度优化），提供 **17 项只读/草稿工具**，支持紧凑序列化、单次输出字符预算护栏、Bearer Token 加密存储、工具级规则定制与耗时/截断审计 |

---

## 技术栈总览

- **后端**：JDK 1.8 + Spring Boot `2.7.18` + MyBatis `3.5.19`（`mybatis-spring-boot-starter 2.3.2`）+ Maven + 嵌入式 H2 `2.2.224` + Gson `2.11.0` + JGit `5.13.3` + JavaParser `3.25.10` + Apache PDFBox `2.0.32` + Apache HttpClient `4.5.14` + JUnit 5
- **内置驱动与字体**：`ojdbc8 19.24.0.0`、`opengauss-jdbc 5.1.0-og`、`NotoSansSC-Regular.ttf`（全离线 PDF 中文渲染）
- **前端**：React `18.3.1` + Vite `5.4.11` + `diff` (`jsdiff 5.2.0`)，产物内嵌于 Fat JAR 的 `static/` 目录，零外网 CDN 依赖
- **数据持久化**：嵌入式 H2（`${dataDir}/platform`）替代旧版全量 `state.json` 重写，启动自动加文件锁（`.lock`）并自动备份迁移旧版 `state.json` / `records/` / `tasks/` / `mcp.json`

---

## 环境要求

- **运行环境**：仅需 **JDK 1.8（Java 8）**（运行已打包的 Fat JAR 无需安装 Node.js、Maven 或外部数据库）。
- **构建环境**（从源码构建）：JDK 1.8 + Maven 3.6+ + Node.js 18+（含 npm）。

---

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
- `target/db-migration-tester.jar` — 单可执行 Fat JAR（含前端静态资源 + 内置驱动 + 内置中文字体）
- `target/start.bat` / `target/stop.bat` — Windows 一键双击启停脚本
- `target/start.sh` / `target/stop.sh` — Linux / macOS 一键启停脚本

---

## 启动、停止与运行配置

### 方式一：一键脚本启停（推荐）

将 `target/` 目录下的 `db-migration-tester.jar` 与对应平台的启停脚本放在同一目录即可使用：

- **Windows 本地使用**：
  - 双击 `start.bat`：后台启动服务、等待端口就绪并自动打开浏览器访问 `http://127.0.0.1:8080`；
  - 双击 `stop.bat`：优雅停止服务并清理残留进程。
- **Linux / macOS 服务器使用**：
  - 执行 `chmod +x start.sh stop.sh` 后，运行 `./start.sh` 启动、`./stop.sh` 停止。

脚本支持通过环境变量自定义运行参数：

| 环境变量 | 默认值 | 说明 |
|---|---|---|
| `PORT` | `8080` | 服务监听端口 |
| `DATA_DIR` | `<脚本同目录>/migration-data` | 持久化数据目录（H2 数据库、密钥、上传驱动） |
| `JAVA_OPTS` | `-Xms256m -Xmx1024m` | JVM 启动参数 |
| `NO_OPEN_BROWSER` | 空（仅 Windows） | 设为 `1` 时启动后不自动打开浏览器 |
| `NO_PAUSE` | 空（仅 Windows） | 设为 `1` 时脚本退出前不等待倒计时/按键 |

### 方式二：命令行直接启动

默认监听 `0.0.0.0:8080`，内网用户可直接通过浏览器访问；如需开启访问令牌保护或限制 Git 仓库扫描根目录，传入对应参数即可：

```bash
# 直接启动（默认 0.0.0.0:8080，内网免登录开箱即用）
java -jar target/db-migration-tester.jar --port=8080 --data=/data/migration-data

# 开启访问令牌保护与仓库扫描目录白名单（可选）
java -jar target/db-migration-tester.jar \
  --port=8080 \
  --bind=0.0.0.0 \
  --data=/data/migration-data \
  --shared-token=YOUR_STRONG_TOKEN \
  --allowed-roots=/path/to/repos1,/path/to/repos2
```

### 常用启动参数与配置项

| 参数 / 配置项 | 默认值 | 说明 |
|---|---|---|
| `--port=<端口>` | `8080` | HTTP 服务端口（`1-65535`） |
| `--bind=<地址>` | `0.0.0.0` | 监听网卡地址（如仅本机可设为 `127.0.0.1`） |
| `--data=<目录>` | `migration-data` | 数据存储目录（也支持环境变量 `MIGRATION_DATA_DIR`） |
| `--shared-token=<令牌>` | 空（不启用） | 显式设置后开启访问令牌保护，所有 `/api/**` 需携带 `X-App-Token` |
| `--allowed-roots=<路径列表>` | 空（不限制） | 逗号分隔的允许扫描 Git 仓库根目录白名单 |
| `--migration.max-rows=<行数>` | `500` | 单次 SQL 查询结果最大拉取与比对行数 |
| `--migration.max-cell-chars=<字符数>` | `4096` | 单单元格截断上限 |
| `--migration.query-timeout-seconds=<秒>` | `30` | SQL 执行超时时间 |
| `--migration.sample-timeout-seconds=<秒>` | `8` | 参数采样超时时间 |
| `--migration.allow-private-http=<布尔>` | `true` | 接口测试是否允许访问内网私有地址（云元数据与链路本地地址始终拦截） |
| `--migration.pdf-font=<字体路径>` | 内置 `NotoSansSC-Regular.ttf` | 自定义 PDF 报告字体文件路径 |

---

## v0.3.1 写入校验与参数精度

仅连接获授权的测试库。默认回滚。用例中的业务键填写两端对应的唯一非空列名，复合键使用英文逗号。留空时按 id 检查，请确认它确实是业务键。只在校验结果集内检查唯一性，不推断数据库主键。两端列名或顺序无法对应时需要复核。

- INSERT 比较写入前后两端的完整结果，检查新增键数量及原有记录是否保持不变。UPDATE 还要求目标键集合稳定、可验证赋值且发生变化。DELETE 比较删除前记录并确认删除后目标集合为空。
- 自定义校验必须成对提供，不能替代自动核对。影响行数必须相同且大于零。未命中、结果截断、字段差异、无法验证或缺少业务键时，禁止提交。批量执行也遵守此规则。
- 即使校验通过，仍需明确授权真实提交。两端按顺序提交，无法保证跨库原子性。若出现单边提交警告或提交状态待确认，停止重试，按运行记录逐库核对后人工处置。
- 高精度小数和科学计数法保留数值文本。旧浏览器使用 decimal 类型包装。编辑器拒绝指数绝对值大于 10000 的数字。目标库的取值范围和小数位仍由实际字段决定。
- 使用 Node 24 在 frontend 目录运行 npm test 可检查原生及兼容解析路径。后端运行 mvn clean package，双库回归使用两套隔离 H2 数据。

## 默认 Schema 和批量执行

在「数据源」中分别编辑源库和目标库，填写默认 Schema，保存后点击「连接测试」。支持普通标识符，例如源端 DEMO、目标端 demo。留空沿用数据库默认设置。旧库启动时自动补列。选择 Schema 不会授予额外权限，也不会替换 SQL 中已经明确指定的表前缀。名称不正确或无权限时请先检查数据源配置。

已保存的 SELECT 用例单条执行后，若两端均有数据且脚本、参数和数据源没有变化，参数会标记为就绪。结果是否一致仍由比对结论决定。批量执行旧草稿时，平台会先只读验证待确认的 SELECT。缺参、两端未同时命中或写操作待审核时，请查看任务日志中的跳过原因。

## 内置 HTTP MCP Server（面向 128k 上下文深度优化）

在网页「**MCP 工具**」页面启用后，平台会在 `/mcp` 暴露符合 JSON-RPC 2.0 标准的 MCP 服务（支持协议版本 `2025-03-26`、`2025-06-18`、`2025-11-25`），强制校验 `Authorization: Bearer <token>` 并拒绝浏览器跨源 `Origin` 请求。

针对内网 AI 128k 上下文做了全链路优化：紧凑无空序列化（节省约 35%~45% Token）、可配置单次响应字符预算护栏（`maxResponseChars`，默认 `12000`）、列表分页、表元数据「差异优先（`mode=diff`）」压缩、幂等草稿防克隆、以及保留错误码且脱敏字面量/长数字/IP/URL 的诊断摘要。

内置 **17 项只读 / 草稿类工具**（严禁自动修改业务代码或直接向业务表真实写入）：
- **服务发现与变更扫描**：`list_services`、`scan_sql_changes`、`manage_scan_task`、`get_scan_results`、`import_scan_cases`
- **用例与元数据洞察**：`get_pending_cases`、`get_case_detail`、`get_table_metadata`（支持 `diff`/`referenced`/`full` 与多表/跨 Schema）、`sample_test_data`
- **参数生成、幂等草稿与验证**：`generate_test_parameters`（支持单条/小批量）、`validate_test_parameters`（默认自动保存就绪草稿并返回 `draftId`）、`update_test_cases`
- **安全执行、诊断与报告**：`run_select_tests`（支持单条/小批量）、`create_dml_task`、`get_test_results`、`analyze_failed_cases`（按错误类别聚合 + 结构差异提示）、`export_test_report`

---

### 给内网 AI 的最短操作步骤

从 MCP 页面重新复制配置。连接项使用 `"transportType": "streamable-http"` 和数字 `"timeout": 60`。保管好含令牌的配置。

1. 调用 `get_pending_cases({"service":"orders"})`。按服务名片段匹配，忽略大小写。核对完整服务名再选择用例。默认每页 20 条，按实际返回条数递增 offset，limit 最大 50。已知 caseId 时可以直接进入下一步。
2. 调用 `generate_test_parameters({"caseId":"用例编号"})`。平台在库内采样并用原 SQL 验证两端。readyToRun 为 true 时，保留原用例并生成独立草稿。记录 draftId，不必重复采样、更新和验证。已知参数可直接调用 `validate_test_parameters` 并提供 values。
3. 需要执行查询时，调用 `run_select_tests({"caseId":"上一步的 draftId"})`。查运行历史也使用这个编号。写操作转交网页人工审核。

失败时先看 nextHint，避免循环重试。用 `get_case_detail({"caseId":"用例编号"})` 获取两端 Schema 配置、关联表和参数名，按需调用 get_table_metadata。参数草稿通过 update_test_cases 创建后，应向 validate_test_parameters 传入草稿编号和相同的 values。readyToRun 表示保存的用例是否已就绪。

采样保留无绑定参数的子查询过滤，支持部分含参数的正向关联 EXISTS（单表别名、SELECT 1、等值关联）。对于外层 OR、复杂嵌套或无法安全推导的条件，提供明确的 values 或人工复核。不要通过 REST 绕过 MCP 执行任意探测语句。采样值留在平台，工具返回摘要。客户端超时不等于数据库查询时限。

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

- `pom.xml`、`src/` — V0.3.1 Spring Boot + MyBatis 后端源码、H2 Schema、MyBatis XML、内置字体与 JUnit 5 测试
- `frontend/` — V0.3.1 React 18 + Vite 5 前端源码（11 个业务模块）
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

本仓库为公开仓库，严格遵守 **[SECURITY.md](SECURITY.md)**。禁止提交真实数据库账号密码、内部 JDBC 地址、银行或客户数据、MCP Token、私有密钥、未经授权再分发的驱动，以及机密业务源码。提交前请务必检查源代码、配置、测试数据和 `git diff`。
