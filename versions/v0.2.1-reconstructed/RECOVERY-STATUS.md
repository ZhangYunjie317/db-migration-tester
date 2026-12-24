# V0.2.1 reconstructed source snapshot

**Status: backend and frontend reconstructed and bytecode-verified against the original V0.2.1 `.class` files on JDK 8.**

This project was assembled and verified from:
1. The V0.2.0 Java source baseline updated with all V0.2.1 backend changes reconstructed via `javap` bytecode comparison against `recovery-reference/original-jar-classes/*.class`.
2. Exact frontend and font resources extracted from the supplied V0.2.1 JAR.
3. Original V0.2.1 application `.class` files retained under `recovery-reference/original-jar-classes/` as reference.

## Ported V0.2.1 backend changes
- **App.java**:
  - Version updated to `0.2.1` (`main`, `init`), with automatic backup migration from `0.2.0` (`state-v020-*.bak`).
  - `delete`: blocks deleting a datasource still referenced by SQL cases.
  - `upload`: decodes `X-Driver-Name` when `X-Name-Encoding: uri` is set.
  - `discover`: validates non-empty directory path.
  - `commits`: verifies `HEAD` exists, reads current branch history (`log()` instead of `log().all()`), includes `parents` count and sets `parent` whenever `getParentCount() >= 1`.
  - `value`: supports `{"$type":"decimal","value":"..."}` via `BigDecimal`.
  - `Bound` & `render`: tracks missing bound parameters (`missing` set, including `?` placeholders without `_args` outside string literals).
  - `doRun`: validates required bound params on SQL and verify queries; refuses to commit DML when affected rows differ or equal zero (forces rollback and updates `mode`/`status`); flags rollback failures clearly in `finally` without clobbering single-side commit warnings.
  - `infer`: snapshots `sources` under `LOCK` and validates exact `TABLE_NAME`/`TABLE_SCHEM` match in metadata results.
  - `apiRun`: runs without holding global `LOCK`, validates configured side base URLs upfront, and only updates `apis` state if the record was not concurrently modified.
  - `pdf`: defers Helvetica fallback until font loading fails and includes batch name in each record header line.
  - `route` (`/api/save`): adds server-side validation for `repos`, `apis` (clears stale responses), `cases` (`name` and `params` JSON object), and `sources` (`name`, `jdbc:` URL, and existing `driver`).
- **Engine.java**:
  - Adds `required(Bound...)` check used by `skip`, `validate`, and `App.doRun`.
  - `summary` includes `retryStatus`, `mode`, `variant`; `record` preserves `variant`.
  - `execute` requires non-empty `source` and `target`.
  - `generate` honors `origin == "人工填写"`, only puts current/preset params in candidate pool when all parameter names are present, and only adds paging rule candidates when at least one SQL parameter is covered.
- **Tasks.java**:
  - `Job.snapshot` copies entries without deep-copying `request`/`done`/`log`; `Job.logs` deep-copies `log`; `Job.launch` sets `active = true` only after `persist()` succeeds (recording `保存失败` on `IOException`).
  - Adds `Job.tally` counters (`passed`, `failed`, `review`, `skipped`, `pending`) initialized on execution batches and updated during batch parameter/execution jobs.
  - `batch`: limits variant expansion when `variant > 1`, deduplicates generated variant cases, guards deleted cases on error, and updates `variant` cleanly.
  - `route2`: routes `/api/apiRun` outside `synchronized (LOCK)`.
- **Reports.java**:
  - Expands Excel/table export columns from 13 to 18 (`记录 ID`, `用例分支`, `执行方式`, `Oracle 已提交`, `GaussDB 已提交`).
- **Bridge.java**:
  - Updates MCP `serverInfo.version` to `0.2.1`.

## Build & verification
- **JDK 8 bytecode parity**: Compiled with JDK 8 (`javac 1.8.0_451 -source 8 -target 8 -encoding UTF-8`). Normalized `javap -c -p -constants` comparison against all 10 classes in `recovery-reference/original-jar-classes/` shows **0 instruction differences**.
- **Build scripts**:
  - Windows: `.\build.ps1` → `build/db-migration-tester.jar`
  - Linux/macOS: `./build.sh` → `build/db-migration-tester.jar`
