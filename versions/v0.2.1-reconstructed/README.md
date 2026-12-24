# Database Migration Tester 0.2.1 (reconstructed source)

**Status: V0.2.1 backend and frontend fully aligned and bytecode-verified on JDK 8.**

See [RECOVERY-STATUS.md](./RECOVERY-STATUS.md) for the full list of reconstructed V0.2.1 backend changes and verification details.

## Build

- **Windows (PowerShell + JDK 8)**:
  ```powershell
  .\build.ps1
  ```
- **Linux / macOS (Bash + JDK 8 + Python 3)**:
  ```bash
  ./build.sh
  ```

Both produce `build/db-migration-tester.jar`.

## Run

```bash
java -jar build/db-migration-tester.jar --port=8080
```
