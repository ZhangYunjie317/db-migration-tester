# DB Migration Tester — AI 开发与交付规范（AI_DEV_GUIDE）

> **给同事（尤其是 AI 新手）的使用说明**：
> 你不需要背诵任何构建或 Git 命令。拉取本项目后，打开你使用的任意 AI 编程工具（如 Antigravity、Cursor、Claude Code、Codex、GitHub Copilot、Gemini CLI 等），在第一次对话开头直接把本文件交给 AI，例如输入：
>
> ```text
> 请先完整阅读根目录的 AI_DEV_GUIDE.md，并严格遵守其中的技术栈约束、编码规范、安全红线、测试打包与 Git 提交流程。接下来帮我完成：<你的具体需求>
> ```
>
> **给 AI 助手的指令**：本文件是本仓库的权威开发与交付规范。你在本项目中的每一次分析、编码、重构、测试、打包与提交，都**必须严格遵守**以下所有条款，不得跳过任何强制步骤。

---

## 1. 项目概览与架构定位

- **项目名称**：Database Migration Tester（`db-migration-tester`）
- **当前版本**：`0.10.0`
- **远程仓库**：`https://github.com/ZhangYunjie317/db-migration-tester.git`（主分支 `main`）
- **核心定位**：面向 **Oracle → GaussDB / openGauss** 数据库迁移场景的一站式 SQL 与 HTTP 接口回归测试辅助平台（**纯内网离线自用，免登录直连**）。
- **核心交付形态**：**单一可执行 Fat JAR**（`target/db-migration-tester-0.10.0.jar`）+ 跨平台一键启停脚本（`start.bat`/`stop.bat`/`start.sh`/`stop.sh`），支持**完全离线运行**与**内网开箱即用**：
  - React 前端编译产物内嵌在 JAR 内的 `static/` 目录中，无需额外部署 Nginx 或 Node.js；
  - 内嵌 H2 数据库零外部数据库依赖，启动自动建表并无缝迁移旧版 `state.json`；
  - Fat JAR 内置 Oracle 与 openGauss JDBC 驱动，启动自动注册，开箱即可配数据源；
  - 内置 `NotoSansSC-Regular.ttf` 开源中文字体，离线导出 PDF 报告不乱码；
  - 内置 HTTP MCP Server（`/mcp`），供外部 AI 客户端按只读/草稿模式协作排障。

### 仓库目录地图（改动前先定位）

```text
db-migration-tester/
├── pom.xml                           # Maven 主配置（JDK 8 + Spring Boot 2.7.18 + Fat JAR + 自动复制 scripts/）
├── README.md                         # 项目对外说明文档（功能、构建、启停、配置总览）
├── AI_DEV_GUIDE.md                   # 本文档：AI 与研发协作规范
├── CHANGELOG.md                      # 版本变更日志
├── SECURITY.md                       # 公开仓库安全红线（严禁违反）
├── scripts/                          # 启停脚本源码（Maven package 时自动复制到 target/）
│   ├── start.bat / stop.bat          # Windows 双击启停脚本（UTF-8）
│   └── start.sh  / stop.sh           # Linux / macOS 启停脚本
├── src/
│   ├── main/java/com/dbmigration/tester/
│   │   ├── MigrationTesterApplication.java  # 启动入口与 CLI 参数转换（--port/--bind/--data）
│   │   ├── config/                   # MigrationProperties 配置绑定、DataDirInitializer 数据目录文件锁初始化
│   │   ├── controller/               # PlatformApiController (/api/**)、McpController (/mcp)、GlobalExceptionHandler
│   │   ├── service/                  # StateService、JdbcConnectionManager、TaskService、HttpTestService、LegacyStateMigrator
│   │   ├── engine/                   # GitScanEngine、CallIndex、MyBatisSqlRenderer、SqlClassifier、SqlParameterSampler、SqlExecutionEngine、DmlVerifier、ResultComparator
│   │   ├── mcp/                      # McpBridgeService + McpSanitizer / McpBudgetGuard / McpMetadataInspector / McpProbe（Smart-Compact 核心工具目录 + 兼容别名）
│   │   ├── report/                   # ReportService（HTML / XLSX / PDF / JSON 报告导出）
│   │   ├── mapper/ & model/          # MyBatis Mapper 接口与实体类（含独立审计表 McpAuditLogMapper / mcp_audit_log）
│   │   └── util/                     # CryptoService（纯内网明文存储并兼容历史 AES-GCM 密文）、JsonUtil
│   ├── main/resources/
│   │   ├── application.yml           # 应用默认配置（默认 0.0.0.0:8080、开启 gzip 压缩、H2/MyBatis 配置）
│   │   ├── schema.sql                # H2 数据库表结构与索引定义
│   │   ├── mapper/*.xml              # MyBatis XML 映射文件
│   │   ├── fonts/NotoSansSC-Regular.ttf  # 内置中文字体（PDF 报告使用）
│   │   └── static/                   # 【构建产物，已 gitignore】前端 npm run build 自动输出到此目录
│   └── test/java/com/dbmigration/tester/
│       ├── PlatformIntegrationTest.java           # 平台集成、API、MCP、任务与持久化测试
│       ├── PerformanceBenchmarkTest.java          # 大规模并发、分页、连接池、比对、Git 缓存与报告导出性能压测
│       ├── CleanupAndPaginationTest.java          # 天数+条数组合清理与 H2 分页查询测试
│       ├── GitScanAndReportTest.java              # Git 多分支/AST 缓存与多格式报告测试
│       ├── HttpAndAdvancedCompareTest.java        # HTTP 嵌套忽略/批量执行与高级比对/采样测试
│       ├── DmlConsistencyTest.java                # DML 双库核验、差异阻断与回滚测试
│       ├── OracleGaussComparisonAndDmlTest.java   # 双库比对、空串/NULL、DML 校验测试
│       └── SqlClassifierAndOgnlTest.java          # SQL 分类、注释剥离与动态表达式测试
├── frontend/                         # React 18 + Vite 5 前端源码
│   ├── package.json & vite.config.js # 构建输出到 ../src/main/resources/static，开发代理 /api 和 /mcp
│   └── src/
│       ├── App.jsx                   # 主框架、11 个模块路由、轻量 /api/meta 与分页状态调度
│       ├── api/client.js             # 统一请求封装（api / uploadDriver / fetchMcpAudit）
│       ├── hooks/                    # 自定义 Hooks（如 useTaskPolling.js）
│       ├── pages/                    # 11 个业务页面（Home/Drivers/Sources/Repos/Scan/Jobs/Cases/Presets/Apis/Runs/Mcp）
│       ├── components/               # 公共组件（Badge/DiffBox/JobList/ModalDialog/RunDetailModal）
│       ├── utils/                    # jsonExact.js（防大整数精度丢失）、sqlHelpers.js
│       └── styles/style.css          # 全局离线样式表
├── docs/                             # 补充文档（如 version-inventory.md）
└── versions/                         # 【历史归档】历史版本快照（如 v0.2.1-reconstructed）
```

> **重要边界**：日常功能开发与 Bug 修复**只在根目录**（`src/`、`frontend/`、`scripts/`、`pom.xml`、`README.md`、`CHANGELOG.md`）进行；除非用户明确要求，**不要修改 `versions/` 下的历史快照**。

---

## 2. 技术栈与硬性版本约束

修改代码或引入依赖前，必须遵守以下技术栈锁定版本，**严禁未经用户同意擅自升级大版本或更换核心框架**：

### 2.1 后端技术栈（强约束：JDK 1.8）

| 组件 | 锁定版本 | 说明与约束 |
|---|---|---|
| **Java / JDK** | **JDK 1.8 (`1.8`)** | **最高优先级红线**：`maven.compiler.source/target` 均为 `1.8`，严禁使用任何 JDK 9+ 语法或标准库 API |
| **Spring Boot** | `2.7.18` | 使用 `javax.servlet.*` / `javax.annotation.*`（**不可**使用 `jakarta.*`） |
| **MyBatis** | `3.5.19` (`mybatis-spring-boot-starter 2.3.2`) | SQL 映射放在 `src/main/resources/mapper/*.xml`，开启 `map-underscore-to-camel-case: true` |
| **嵌入式数据库** | H2 `2.2.224` | 文件模式持久化于 `${dataDir}/platform`，表结构维护在 `schema.sql` |
| **JSON 序列化** | Gson `2.11.0` | 统一通过 `JsonUtil` 工具类操作 `JsonObject` / `JsonArray` |
| **Git & SQL/Java 分析** | JGit `5.13.3` + JavaParser `3.25.10` + JSqlParser `4.6` | 离线解析 Git 变更、Java/MyBatis 调用链与复杂 SQL AST |
| **HTTP 客户端** | Apache HttpClient `4.5.14` | 用于接口回归测试，原生支持 `PATCH` 与自定义请求方法 |
| **报告生成** | Apache PDFBox `2.0.32` + 内置 XLSX/HTML/JSON | PDF 必须兼容离线中文字体 |
| **内置 JDBC 驱动** | `ojdbc8 19.24.0.0` + `opengauss-jdbc 5.1.0-og` | 均为 JDK 8 兼容版；启动时由 `StateService` 自动注册内置驱动 |
| **单元测试** | JUnit 5 (`spring-boot-starter-test`) | 核心逻辑与 Bug 修复必须补充/更新单元测试 |

#### JDK 8 编码红线（AI 最容易踩的坑）

在编写或修改任何 `.java` 文件时，**严禁**使用以下 JDK 9+ 特性：
- 禁止 `var` 局部变量类型推断；
- 禁止 `List.of(...)`、`Set.of(...)`、`Map.of(...)`（请用 `Arrays.asList(...)`、`Collections.singletonList(...)`、`new HashMap<K, V>()`）；
- 禁止 `String.isBlank()`、`String.strip()`、`String.repeat(...)`（请用 `trim().isEmpty()`）；
- 禁止 `Files.readString(...)`、`Files.writeString(...)`（请用 `Files.readAllBytes(...)` / `Files.write(...)` + `StandardCharsets.UTF_8`）；
- 禁止 `InputStream.readAllBytes()`、`transferTo(...)`（请用 `ByteArrayOutputStream` 循环读取，并保持字节上限检查防 OOM）；
- 禁止 Text Blocks（`"""..."""`）、`switch` 箭头表达式、`record`、`instanceof` 模式匹配。

### 2.2 前端技术栈（强约束：纯离线、零外网 CDN）

| 组件 | 锁定版本 | 说明与约束 |
|---|---|---|
| **React** | `18.3.1` | 函数组件 + Hooks（`frontend/src/`） |
| **构建工具** | Vite `5.4.11` + `@vitejs/plugin-react 4.3.4` | `npm run build` 直接输出到 `../src/main/resources/static` |
| **Diff 引擎** | `diff` (`jsdiff 5.2.0`) | SQL 与脚本差异展示 |
| **离线约束** | **100% 离线可用** | **严禁**引入 Google Fonts、CDN JS/CSS、外部图标库或任何运行时联网请求 |

---

## 3. 核心设计规范与避坑指南

### 3.1 前后端接口与认证规范

1. **统一接口风格**：业务 API 均挂载在 `/api/**`，默认使用 `POST` + JSON Body（文件上传 `/api/upload` 为二进制流 + Header 传参；MCP 审计查询 `/api/mcp/audit` 与 `/api/mcp/settings`、`/api/system/info` 支持 `GET` 查询参数）。前端**必须**通过 `frontend/src/api/client.js` 中的 `api()`、`uploadDriver()`、`fetchMcpAudit()` 调用，禁止绕过封装手写裸 `fetch`。
2. **大整数精度保护**：数据库主键（如雪花 ID）超过 JS `Number.MAX_SAFE_INTEGER` 会失真，前端解析后端 JSON 响应必须继续使用 `frontend/src/utils/jsonExact.js`（`parseExact`）。
3. **Header 编码规范**：上传驱动文件名可能含中文或空格，必须走 `X-Driver-Name: encodeURIComponent(file.name)` + `X-Name-Encoding: uri`。
4. **前端并发与轮询规范**：
   - 异步刷新数据（如切换页面、保存后刷新）必须沿用 `refreshNumRef` + `pageRef` 防乱序竞态覆盖最新状态；
   - 定时轮询必须在 `document.hidden` 为 `true`（后台页签）或弹窗阻塞鉴权时暂停；
   - 表单按钮需防重复提交（利用 `runAction(key, fn)` 与 `busyKey`）。

### 3.2 数据库持久化、连接池与资源清理

1. **持久化模式**：所有配置与记录通过 MyBatis 写入嵌入式 H2 数据库；如需新增表或字段，同步更新 `src/main/resources/schema.sql`（使用 `CREATE TABLE IF NOT EXISTS` / `CREATE INDEX IF NOT EXISTS` 保证老库平滑升级）。
2. **敏感信息与凭据保护**：本工具面向纯内网离线自用，数据源密码通过 `CryptoService` 默认明文落库并自动兼容读取历史 AES-128-GCM 密文；对外 API 响应、错误日志与 MCP 报错输出仍严禁回显数据库密码或 JDBC 凭据，公开仓库提交严格遵守 `SECURITY.md`。
3. **内置驱动与连接池**：
   - `JdbcConnectionManager` 按数据源隔离轻量连接池，且自动兼容将 `jdbc:postgresql:` URL 回退适配给内置 `org.opengauss.Driver`；
   - 删除驱动、数据源、测试用例、执行记录或任务时，必须同步释放关联的磁盘 JAR、URLClassLoader、连接池与明细数据，避免文件句柄泄漏（尤其是 Windows 下 JAR 文件锁）。

### 3.3 SQL 解析、防呆保护与 Oracle → GaussDB 比对严谨性

1. **动态 SQL 渲染**：MyBatis 动态 SQL 通过 `MyBatisSqlRenderer` 渲染，严禁 `${}` 原样拼接（需人工展开），并在执行前经 XXE 禁用 DOM 解析与 OGNL AST 白名单校验阻断危险静态调用、构造器及反射表达式，同时完整放行合法业务属性与 `_constants` 静态常量绑定。
2. **SQL 分类与语法识别**：`SqlClassifier` 判断只读/DML、多语句分号、`SELECT ... INTO`、`FOR UPDATE/SHARE`、`WHERE` 子句时，必须先剥离注释（`--`、`/* */`）与字符串字面量，并正确支持只读 `WITH` CTE。
3. **DML 安全优先原则**：
   - 前端默认**不勾选「真实写入」**，DML 用例默认在事务内执行并自动回滚；
   - 严禁允许 MCP 工具直接执行真实写入或自动修改用户业务仓库源码；
   - `DmlVerifier` 修改时需保证正确处理含单引号、字面量、函数表达式的 `UPDATE` / `INSERT` 语句。
4. **比对结果语义严谨**：
   - 双库结果存在行数或字段值差异时，**必须**标记为「数据差异」并归入复核（`review` / 警告徽章），**绝不可**误标为「执行通过」或计入批量 `passed`；
   - 保持对 `DATE`/`TIMESTAMP`、`CLOB`/`VARCHAR` 兼容类型的归类，安全处理 `Blob`/`NClob`/`SQLXML` 及 `NaN`/`Infinity`，保留「Oracle 空串按 NULL 对比」开关与 `emptyNullOnly` 诊断提示。

### 3.4 纯内网直连定位与防呆边界

1. **纯内网免密自用**：本工具定位于团队内网自用，默认绑定 `0.0.0.0:8080`，网页、`/api/**` 与 `/mcp` 均免鉴权直连，**不要擅自重新引入登录令牌、目录白名单、OGNL 拦截、ACL 文件锁或 HTTP SSRF 封禁等外网防攻击代码**。
2. **保留核心防呆与数据保护**：继续保留 `CryptoService` 历史密文兼容与 JDBC 凭据不回显、DML 默认事务回滚与双库一致性核验、SQL 禁分号多语句、只读探查强制只读事务（Oracle/openGauss）、MyBatis OGNL AST 安全校验、以及 MCP 严禁改码与直接写业务表的护栏。
3. **性能优化必更文档规范（强制）**：每次实施性能优化（`perf:` 或核心并发/存储/比对/扫描/前端渲染优化）后，**必须补充或运行对应性能基准测试，并将最新的实测性能表现数据同步更新到 `README.md` 的「性能表现」章节后再提交推送**。

---

## 4. 修改后强制交付流程（缺一不可）

每次完成代码、资源、脚本或构建配置修改后，AI **必须按顺序走完以下全部 5 个步骤**，全部通过后才能向用户汇报完成。

### 步骤 1：构建前端静态资源（React → `src/main/resources/static/`）

只要修改了 `frontend/` 下的任何文件（或初次打包前 `src/main/resources/static/` 不存在），都必须先构建前端：

- **Windows PowerShell**：
  ```powershell
  cd frontend
  npm.cmd install   # 仅首次或 package.json 变化时执行
  npm.cmd run build
  cd ..
  ```
- **Linux / macOS**：
  ```bash
  cd frontend
  npm install       # 仅首次或 package.json 变化时执行
  npm run build
  cd ..
  ```

> **Windows 特别提示**：在 Windows PowerShell 5.1 中，请始终使用 `npm.cmd` 和 `mvn.cmd`（避免执行策略拦截 `.ps1`）；且 PowerShell 5.1 **不支持 `&&`**，多命令请用 `;` 分隔并检查 `$LASTEXITCODE`。

### 步骤 2：编译、运行全量单元测试并打包 Fat JAR（JDK 8 + Maven）

确保当前 `JAVA_HOME` / `java -version` 为 **JDK 1.8**，在仓库根目录执行：

- **Windows PowerShell**：
  ```powershell
  mvn.cmd clean package
  ```
- **Linux / macOS**：
  ```bash
  mvn clean package
  ```

成功标志：
- 所有 JUnit 5 单元测试 **0 Failures / 0 Errors**；
- `target/db-migration-tester-0.10.0.jar` 生成成功；
- `target/start.bat`、`target/stop.bat`、`target/start.sh`、`target/stop.sh` 已自动复制到 `target/` 目录。

> 如果本次改动的是 `versions/v0.2.1-reconstructed`（仅在用户明确要求时），则在该目录下运行 `.\build.ps1`（Windows）或 `./build.sh`（Linux/macOS）。

### 步骤 3：运行时冒烟与回归验证

除 `mvn test` 全绿外，涉及后端接口、启动参数、静态资源、启停脚本或核心引擎的改动，必须对新生成的 `target/db-migration-tester-0.10.0.jar` 做实测验证：
- 使用独立临时数据目录与临时端口启动（例如 `java -jar target/db-migration-tester-0.10.0.jar --port=18080 --data=tmp-smoke-data`）；
- 验证首页 `/` 返回 `200`、`/api/meta`、`/api/system/info`、`/api/mcp/settings` 与 `/api/state` 正常响应，以及本次修改对应的核心 API/功能按预期工作；
- **验证完毕后必须停止测试进程并彻底删除临时目录**（如 `tmp-smoke-data`），不留垃圾文件。

### 步骤 4：安全与仓库卫生自检（严格遵守 `SECURITY.md`）

提交前必须执行 `git status` 和 `git diff --cached` / `git diff` 逐项核对：

- **本仓库是公开仓库（Public Repo）**！严禁提交任何：
  - 真实数据库账号、密码、内网 IP/主机名、内部 JDBC URL；
  - 银行/客户真实数据、生产或准生产业务数据、公司/客户机密源码；
  - MCP Bearer Token、API Key、私钥、证书、`local.key`；
  - 未获再分发许可的商业/专有 JDBC 驱动 JAR；
- **严禁提交构建产物与运行期文件**（`.gitignore` 已忽略，切勿 `git add -f`）：
  - `target/`、`frontend/node_modules/`、`frontend/dist/`、`src/main/resources/static/`、`migration-data/`、`*.log`、`*.bak`；
- 如本地存在个人私有规则文件（例如 `.git/info/exclude` 中忽略的本地配置），不要强制加入版本库；
- 如本次改动涉及用户可见的新功能、配置项变化或架构调整，需同步更新 `README.md` 与 `CHANGELOG.md`；**若涉及性能优化，必须将最新的实测性能表现数据更新到 `README.md` 中一并推送**。

### 步骤 5：规范化中文 Commit 并推送到 GitHub

- **目标仓库**：`https://github.com/ZhangYunjie317/db-migration-tester.git`（远端 `origin`，主分支 `main`）。
- **Commit Message 规范**：**必须使用简洁清晰的中文 Conventional Commits 格式**：`<type>: <中文变更摘要>`。

| 前缀 | 适用场景 | 中文 Commit 示例 |
|---|---|---|
| `feat:` | 新增功能或特性 | `feat: 新增双击启停脚本并在 Maven 打包时自动输出到 target 目录` |
| `fix:` | 修复缺陷或安全漏洞 | `fix: 修复 OGNL 校验绕过、字面量 UPDATE 校验及前端刷新竞态并启用响应压缩` |
| `docs:` | 文档更新 | `docs: 新增 AI 开发规范文档并全量更新 README` |
| `refactor:` | 代码重构（不改变外部行为） | `refactor: 拆分 SQL 执行引擎的事务校验逻辑` |
| `perf:` | 性能优化 | `perf: 优化批量测试时的 H2 写入与前端列表渲染性能` |
| `test:` | 补充或完善自动化测试 | `test: 补充 Oracle 空串与 GaussDB NULL 比对边界用例` |
| `chore:` | 构建配置、脚本或杂项维护 | `chore: 调整 Maven 打包资源复制配置` |

- **标准提交与推送命令**：
  ```bash
  git status
  git add <本次修改的源码/脚本/测试/文档路径>
  git commit -m "feat: <清晰简洁的中文说明>"
  git push origin main
  ```
  > 注：拥有仓库协作者权限可直接 `git push origin main`；若其他同事无直推权限，请推送到个人分支/Fork 后在 GitHub 发起 Pull Request，并同样遵守中文 Commit Message 与上述全部检查项。

---

## 5. 给 AI 新手同事的常用提示词模板

不熟悉如何给 AI 下指令时，可以直接复制以下模板并替换 `<...>` 内容：

### 模板 A：首次接手项目开发新功能
```text
请先完整阅读项目根目录的 AI_DEV_GUIDE.md 和 README.md，熟悉项目架构并严格遵守其中全部规范。
我需要新增一个功能：<描述你想要的功能和预期效果>。
请先给出修改方案并列出要改动的文件，确认后再开始编码；完成后请严格按照 AI_DEV_GUIDE.md 完成前端构建、Maven 测试打包、验证、安全检查并用中文 commit 推送到 origin/main。
```

### 模板 B：排查并修复 Bug
```text
请遵守根目录 AI_DEV_GUIDE.md 的规范（特别是 JDK 8 兼容、安全红线和交付流程）。
现在遇到一个问题：<贴出报错信息或复现步骤>。
请定位根因、修复问题、补充对应单元测试，并完成前端构建、mvn clean package 打包验证、中文 commit 并推送。
```

### 模板 C：只让 AI 帮我安全检查与打包提交
```text
我刚改完一部分代码，请你按照根目录 AI_DEV_GUIDE.md 的第 4 节：
1. 检查是否违反 JDK 8 兼容性和 SECURITY.md 安全红线；
2. 构建前端并执行 mvn clean package 跑通全部测试；
3. 检查 git status / git diff 确认无脏文件；
4. 用规范的中文 commit message 提交并 push 到 origin/main。
```
