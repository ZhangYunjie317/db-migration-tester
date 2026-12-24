# Database Migration Tester

数据库迁移效果测试工具：面向 Oracle → GaussDB 迁移场景的 SQL 回归测试辅助平台。

## 下载与版本

- **[下载已发布版本（JAR、使用说明等）](https://github.com/ZhangYunjie317/db-migration-tester/releases)**
- [查看所有源码版本](https://github.com/ZhangYunjie317/db-migration-tester/tree/main/versions)
- [查看 V0.2.1 恢复重建版源码](https://github.com/ZhangYunjie317/db-migration-tester/tree/main/versions/v0.2.1-reconstructed)

> 注意：`v0.2.1-reconstructed` 是基于现有 V0.2.0 源码和 V0.2.1 JAR 资源恢复的重建版本，尚未验证与原始 V0.2.1 JAR 完全等价。请勿将其视为原始开发源码。

## 仓库结构

- `docs/` — 项目和版本文档
- `versions/` — 按版本保存的源码快照
- `CHANGELOG.md` — 版本变更记录
- `SECURITY.md` — 公开仓库安全规则

## 安全说明

本仓库为公开仓库。禁止提交真实数据库账号密码、内部 JDBC 地址、银行或客户数据、MCP Token、私有密钥、未经授权再分发的驱动，以及机密业务源码。上传前请检查源代码、配置、测试数据和第三方依赖许可证。

## 构建与运行

请查看对应版本目录中的 README 和恢复说明。不同历史 JAR 与源码快照之间的对应关系需以各版本说明为准，不应默认所有源码快照都能重现对应二进制文件。
