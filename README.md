# Database Migration Tester

数据库迁移效果测试工具：面向 **Oracle → GaussDB** 迁移场景的 SQL 与 HTTP 接口回归测试辅助平台。

## V0.3.0 技术栈（根目录）

- **后端**：JDK 1.8 + Spring Boot 2.7.18 + MyBatis 3.5.19 + Maven + 嵌入式 H2（零外部数据库依赖，自动迁移旧版 `state.json`）+ JGit + JavaParser + PDFBox + Apache HttpClient
- **前端**：React 18 + Vite 5 + jsdiff（编译产物内嵌于单一可执行 JAR，全离线运行，保留完整原有样式与 11 个功能模块）
- **AI 扩展**：内置本机 HTTP MCP Server（`/mcp`，JSON-RPC 2.0，13 项只读/草稿工具）

## 快速构建与运行

### 1. 构建前端（React → 静态资源）

```bash
cd frontend
npm install
npm run build
```

（Windows PowerShell 请使用 `npm.cmd install` 与 `npm.cmd run build`）

### 2. 编译、测试并打包单可执行 Fat JAR（JDK 8 + Maven）

```bash
mvn clean package
```

（Windows PowerShell 使用 `mvn.cmd clean package`），产物位于 `target/db-migration-tester.jar`。

### 3. 启动与停止平台（支持双击脚本 / 内网开箱即用）

打包完成后，`target/` 目录下会自动生成 `db-migration-tester.jar` 以及配套启停脚本：
- **Windows 本地双击使用**：直接双击 `target/start.bat` 后台启动并自动打开浏览器，双击 `target/stop.bat` 优雅关闭服务（支持通过环境变量 `PORT`、`DATA_DIR` 覆盖默认端口 `8080` 和数据目录）。
- **Linux 服务器使用**：在同目录执行 `./start.sh` 启动、`./stop.sh` 停止。

Fat JAR 默认内置 **Oracle (`ojdbc8 19.24`, `oracle.jdbc.OracleDriver`)** 与 **openGauss / GaussDB (`opengauss-jdbc 5.1.0-og`, `org.opengauss.Driver`)** 驱动，启动后自动注册，无需手工上传即可直接配置数据源（仍支持上传其他自定义 JDBC 驱动）。

默认监听 `0.0.0.0:8080`，内网所有用户可直接通过浏览器访问；如需开启令牌保护，显式传入 `--shared-token` 即可：

```bash
# 直接启动（默认 0.0.0.0:8080，内网免登录直接访问，含内置 Oracle & openGauss 驱动）
java -jar target/db-migration-tester.jar --port=8080 --data=/data/migration-data

# 如需开启访问令牌保护与仓库目录白名单（可选）
java -jar target/db-migration-tester.jar --port=8080 --data=/data/migration-data --shared-token=YOUR_TOKEN --allowed-roots=/path/to/repos
```

## 下载与历史版本

- **[下载已发布版本（JAR、使用说明等）](https://github.com/ZhangYunjie317/db-migration-tester/releases)**
- [查看所有历史版本快照](https://github.com/ZhangYunjie317/db-migration-tester/tree/main/versions)
- [查看 V0.2.1 恢复重建版源码](https://github.com/ZhangYunjie317/db-migration-tester/tree/main/versions/v0.2.1-reconstructed)

## 仓库结构

- `pom.xml`、`src/` — V0.3.0 Spring Boot + MyBatis 后端与 JUnit 5 测试
- `frontend/` — V0.3.0 React 18 + Vite 前端源码
- `docs/` — 项目和版本文档
- `versions/` — 历史版本源码快照（如 `v0.2.1-reconstructed`）
- `CHANGELOG.md` — 版本变更记录
- `SECURITY.md` — 公开仓库安全规则

## 安全说明

本仓库为公开仓库。禁止提交真实数据库账号密码、内部 JDBC 地址、银行或客户数据、MCP Token、私有密钥、未经授权再分发的驱动，以及机密业务源码。上传前请检查源代码、配置、测试数据和第三方依赖许可证。
