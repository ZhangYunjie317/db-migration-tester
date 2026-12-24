# Database Migration Tester

数据库迁移效果测试工具：面向 Oracle → GaussDB 迁移场景的 SQL 回归测试辅助平台。

## Repository status

This repository is being prepared for source snapshots and release artifacts. Historical version labels are not assigned until the exact source/JAR correspondence is verified.

## Planned layout

- `docs/` — project and release documentation
- `versions/` — verified source snapshots by version
- `CHANGELOG.md` — release history
- `SECURITY.md` — public-repository handling rules
- GitHub Releases — JAR, source archives, PDF guides, and SHA-256 checksums

## Security notice

This repository is public. Never commit real database credentials, internal JDBC URLs, bank/customer data, MCP access tokens, proprietary JDBC drivers, or confidential business source code. Review every file and dependency license before publication.

## Build and runtime

Build/runtime instructions will be documented per verified source snapshot. Do not assume different historical JARs are reproducible from the same source archive.
