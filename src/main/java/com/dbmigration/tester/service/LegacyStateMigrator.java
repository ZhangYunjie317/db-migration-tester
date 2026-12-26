package com.dbmigration.tester.service;

import static com.dbmigration.tester.util.JsonUtil.G;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.now;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.parse;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.mapper.ApiCaseMapper;
import com.dbmigration.tester.mapper.BatchMapper;
import com.dbmigration.tester.mapper.DataSourceMapper;
import com.dbmigration.tester.mapper.DriverMapper;
import com.dbmigration.tester.mapper.McpConfigMapper;
import com.dbmigration.tester.mapper.MetaMapper;
import com.dbmigration.tester.mapper.PresetMapper;
import com.dbmigration.tester.mapper.RepoMapper;
import com.dbmigration.tester.mapper.TaskMapper;
import com.dbmigration.tester.mapper.TestCaseMapper;
import com.dbmigration.tester.mapper.TestRunMapper;
import com.dbmigration.tester.model.ApiCaseEntity;
import com.dbmigration.tester.model.AsyncTaskEntity;
import com.dbmigration.tester.model.BatchEntity;
import com.dbmigration.tester.model.DataSourceEntity;
import com.dbmigration.tester.model.DriverEntity;
import com.dbmigration.tester.model.McpConfigEntity;
import com.dbmigration.tester.model.PresetEntity;
import com.dbmigration.tester.model.RepoEntity;
import com.dbmigration.tester.model.TaskScanFileEntity;
import com.dbmigration.tester.model.TestCaseEntity;
import com.dbmigration.tester.model.TestRunEntity;
import com.dbmigration.tester.util.CryptoService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class LegacyStateMigrator {

  private static final Logger log = LoggerFactory.getLogger(LegacyStateMigrator.class);
  private static final String MIGRATED_KEY = "migrated_legacy";
  private static final String MIGRATED_VERSION = "0.3.0";
  private static final List<String> ACTIVE_STATES = Arrays.asList("运行中", "排队中", "取消中");
  private static final String[] SUMMARY_KEYS =
      ("id caseId batch name time status type difference oracleAffected gaussAffected "
              + "oracleCommitted gaussCommitted retryOf retryId retryStatus service mode variant")
          .split(" ");

  private final MigrationProperties properties;
  private final MetaMapper metaMapper;
  private final DriverMapper driverMapper;
  private final DataSourceMapper dataSourceMapper;
  private final RepoMapper repoMapper;
  private final TestCaseMapper testCaseMapper;
  private final TestRunMapper testRunMapper;
  private final ApiCaseMapper apiCaseMapper;
  private final BatchMapper batchMapper;
  private final PresetMapper presetMapper;
  private final TaskMapper taskMapper;
  private final McpConfigMapper mcpConfigMapper;
  private final CryptoService cryptoService;

  public LegacyStateMigrator(
      MigrationProperties properties,
      MetaMapper metaMapper,
      DriverMapper driverMapper,
      DataSourceMapper dataSourceMapper,
      RepoMapper repoMapper,
      TestCaseMapper testCaseMapper,
      TestRunMapper testRunMapper,
      ApiCaseMapper apiCaseMapper,
      BatchMapper batchMapper,
      PresetMapper presetMapper,
      TaskMapper taskMapper,
      McpConfigMapper mcpConfigMapper,
      CryptoService cryptoService) {
    this.properties = properties;
    this.metaMapper = metaMapper;
    this.driverMapper = driverMapper;
    this.dataSourceMapper = dataSourceMapper;
    this.repoMapper = repoMapper;
    this.testCaseMapper = testCaseMapper;
    this.testRunMapper = testRunMapper;
    this.apiCaseMapper = apiCaseMapper;
    this.batchMapper = batchMapper;
    this.presetMapper = presetMapper;
    this.taskMapper = taskMapper;
    this.mcpConfigMapper = mcpConfigMapper;
    this.cryptoService = cryptoService;
  }

  @EventListener(ApplicationReadyEvent.class)
  @Order(1)
  @Transactional
  public void migrateIfNeeded() {
    if (metaMapper.get(MIGRATED_KEY) != null) {
      return;
    }
    Path root = properties.getRootPath();
    Path stateFile = root.resolve("state.json");
    if (!Files.exists(stateFile)) {
      return;
    }

    log.info("Detected legacy state.json at {}, starting migration to H2...", stateFile);
    try {
      Path backupPath = root.resolve("state-legacy-" + System.currentTimeMillis() + ".bak");
      Files.copy(stateFile, backupPath, StandardCopyOption.REPLACE_EXISTING);
      log.info("Backed up legacy state.json to {}", backupPath.getFileName());

      JsonObject state =
          parse(new String(Files.readAllBytes(stateFile), StandardCharsets.UTF_8));
      String ts = now();

      int drivers = importDrivers(arr(state, "drivers"), ts);
      int sources = importSources(arr(state, "sources"), ts);
      int repos = importRepos(arr(state, "repos"), ts);
      int cases = importCases(arr(state, "cases"), ts);
      int runs = importRuns(arr(state, "runs"), root.resolve("records"), ts);
      int apis = importApis(arr(state, "apis"));
      int batches = importBatches(arr(state, "batches"), ts);
      int presets = importPresets(arr(state, "presets"));
      int tasks = importTasks(root.resolve("tasks"));
      boolean mcpImported = importMcpConfig(root.resolve("mcp.json"));

      if (metaMapper.update(MIGRATED_KEY, MIGRATED_VERSION) == 0) {
        metaMapper.insert(MIGRATED_KEY, MIGRATED_VERSION);
      }

      log.info(
          "Legacy migration complete: drivers={}, sources={}, repos={}, cases={}, runs={}, "
              + "apis={}, batches={}, presets={}, tasks={}, mcp={}",
          drivers,
          sources,
          repos,
          cases,
          runs,
          apis,
          batches,
          presets,
          tasks,
          mcpImported);
    } catch (Exception e) {
      throw new IllegalStateException("迁移旧版 state.json 失败: " + e.getMessage(), e);
    }
  }

  private int importDrivers(JsonArray list, String ts) {
    int count = 0;
    for (JsonElement el : list) {
      if (!el.isJsonObject()) {
        continue;
      }
      JsonObject o = el.getAsJsonObject();
      String did = s(o, "id").isEmpty() ? id() : s(o, "id");
      DriverEntity entity =
          new DriverEntity(did, s(o, "name"), s(o, "class"), s(o, "file"), ts);
      if (driverMapper.update(entity) == 0) {
        driverMapper.insert(entity);
      }
      count++;
    }
    return count;
  }

  private int importSources(JsonArray list, String ts) {
    int count = 0;
    for (JsonElement el : list) {
      if (!el.isJsonObject()) {
        continue;
      }
      JsonObject o = el.getAsJsonObject();
      String sid = s(o, "id").isEmpty() ? id() : s(o, "id");
      DataSourceEntity entity =
          new DataSourceEntity(
              sid,
              s(o, "name"),
              s(o, "driver"),
              s(o, "role"),
              s(o, "url"),
              s(o, "user"),
              s(o, "encrypted"),
              ts);
      if (dataSourceMapper.update(entity) == 0) {
        dataSourceMapper.insert(entity);
      }
      count++;
    }
    return count;
  }

  private int importRepos(JsonArray list, String ts) {
    int count = 0;
    for (JsonElement el : list) {
      if (!el.isJsonObject()) {
        continue;
      }
      JsonObject o = el.getAsJsonObject();
      String rid = s(o, "id").isEmpty() ? id() : s(o, "id");
      RepoEntity entity =
          new RepoEntity(
              rid,
              s(o, "name"),
              s(o, "project"),
              s(o, "path"),
              s(o, "source"),
              s(o, "target"),
              ts);
      if (repoMapper.update(entity) == 0) {
        repoMapper.insert(entity);
      }
      count++;
    }
    return count;
  }

  private int importCases(JsonArray list, String ts) {
    int count = 0;
    for (JsonElement el : list) {
      if (!el.isJsonObject()) {
        continue;
      }
      JsonObject o = el.getAsJsonObject().deepCopy();
      String cid = s(o, "id").isEmpty() ? id() : s(o, "id");
      o.addProperty("id", cid);
      TestCaseEntity entity =
          new TestCaseEntity(
              cid,
              null,
              G.toJson(o),
              s(o, "service"),
              s(o, "status"),
              b(o, "pending"),
              s(o, "group"),
              s(o, "scanId"),
              ts);
      if (testCaseMapper.update(entity) == 0) {
        testCaseMapper.insert(entity);
      }
      count++;
    }
    return count;
  }

  private int importRuns(JsonArray list, Path recordsDir, String ts) {
    int count = 0;
    for (JsonElement el : list) {
      if (!el.isJsonObject()) {
        continue;
      }
      JsonObject entry = el.getAsJsonObject().deepCopy();
      String runId = s(entry, "id").isEmpty() ? id() : s(entry, "id");
      entry.addProperty("id", runId);

      JsonObject detailObj = entry;
      if (Files.isDirectory(recordsDir)
          && !runId.contains("..")
          && !runId.contains("/")
          && !runId.contains("\\")) {
        Path recordFile = recordsDir.resolve(runId + ".json").normalize();
        if (recordFile.startsWith(recordsDir.normalize()) && Files.exists(recordFile)) {
          try {
            detailObj = parse(new String(Files.readAllBytes(recordFile), StandardCharsets.UTF_8));
          } catch (Exception e) {
            log.warn("Failed to read legacy record file {}: {}", recordFile, e.getMessage());
          }
        }
      }

      JsonObject summaryObj = b(entry, "stored") ? entry.deepCopy() : buildSummary(detailObj);
      summaryObj.addProperty("id", runId);
      summaryObj.addProperty("stored", true);

      String createdAt = s(detailObj, "time").isEmpty() ? ts : s(detailObj, "time");
      TestRunEntity entity =
          new TestRunEntity(
              runId,
              null,
              s(detailObj, "caseId"),
              s(detailObj, "batch"),
              G.toJson(summaryObj),
              G.toJson(detailObj),
              createdAt);
      if (testRunMapper.update(entity) == 0) {
        testRunMapper.insert(entity);
      }
      count++;
    }
    return count;
  }

  private int importApis(JsonArray list) {
    int count = 0;
    for (JsonElement el : list) {
      if (!el.isJsonObject()) {
        continue;
      }
      JsonObject o = el.getAsJsonObject().deepCopy();
      String aid = s(o, "id").isEmpty() ? id() : s(o, "id");
      o.addProperty("id", aid);
      ApiCaseEntity entity = new ApiCaseEntity(aid, null, G.toJson(o));
      if (apiCaseMapper.update(entity) == 0) {
        apiCaseMapper.insert(entity);
      }
      count++;
    }
    return count;
  }

  private int importBatches(JsonArray list, String ts) {
    int count = 0;
    for (JsonElement el : list) {
      if (!el.isJsonObject()) {
        continue;
      }
      JsonObject o = el.getAsJsonObject();
      String bid = s(o, "id").isEmpty() ? id() : s(o, "id");
      String time = s(o, "time").isEmpty() ? ts : s(o, "time");
      BatchEntity entity = new BatchEntity(bid, null, s(o, "name"), s(o, "note"), time);
      if (batchMapper.update(entity) == 0) {
        batchMapper.insert(entity);
      }
      count++;
    }
    return count;
  }

  private int importPresets(JsonArray list) {
    int count = 0;
    for (JsonElement el : list) {
      if (!el.isJsonObject()) {
        continue;
      }
      JsonObject o = el.getAsJsonObject();
      String pid = s(o, "id").isEmpty() ? id() : s(o, "id");
      String scope = s(o, "scope").isEmpty() ? "global" : s(o, "scope");
      PresetEntity entity = new PresetEntity(pid, scope, G.toJson(obj(o, "params")));
      if (presetMapper.update(entity) == 0) {
        presetMapper.insert(entity);
      }
      count++;
    }
    return count;
  }

  private int importTasks(Path tasksDir) throws IOException {
    if (!Files.isDirectory(tasksDir)) {
      return 0;
    }
    int count = 0;
    try (DirectoryStream<Path> stream = Files.newDirectoryStream(tasksDir, "*.json")) {
      for (Path taskFile : stream) {
        if (!Files.isRegularFile(taskFile)) {
          continue;
        }
        try {
          JsonObject taskObj =
              parse(new String(Files.readAllBytes(taskFile), StandardCharsets.UTF_8));
          String tid = s(taskObj, "id");
          if (tid.isEmpty()) {
            String fn = taskFile.getFileName().toString();
            tid = fn.substring(0, fn.length() - 5);
            taskObj.addProperty("id", tid);
          }

          String state = s(taskObj, "state");
          String type = s(taskObj, "type");
          if (ACTIVE_STATES.contains(state)) {
            state = "已中止";
            taskObj.addProperty("state", state);
            taskObj.addProperty(
                "error", "执行".equals(type) ? "中断，写入状态须人工核对" : "重启后可继续");
          }

          long epoch = System.currentTimeMillis();
          if (taskObj.has("epoch") && !taskObj.get("epoch").isJsonNull()) {
            try {
              epoch = taskObj.get("epoch").getAsLong();
            } catch (Exception ignored) {
            }
          }

          JsonObject requestObj = obj(taskObj, "request").deepCopy();
          JsonObject infoObj = taskObj.deepCopy();
          infoObj.remove("request");

          AsyncTaskEntity entity =
              new AsyncTaskEntity(
                  tid, epoch, type, state, G.toJson(infoObj), G.toJson(requestObj));
          if (taskMapper.updateTask(entity) == 0) {
            taskMapper.insertTask(entity);
          }

          Path scanSubDir = tasksDir.resolve(tid);
          if (Files.isDirectory(scanSubDir)) {
            importTaskScanFiles(tid, scanSubDir);
          }
          count++;
        } catch (Exception e) {
          log.warn("Failed to migrate legacy task file {}: {}", taskFile, e.getMessage());
        }
      }
    }
    return count;
  }

  private void importTaskScanFiles(String taskId, Path scanSubDir) throws IOException {
    try (DirectoryStream<Path> stream = Files.newDirectoryStream(scanSubDir, "*.json")) {
      for (Path file : stream) {
        if (!Files.isRegularFile(file)) {
          continue;
        }
        String fileName = file.getFileName().toString();
        String fileKey = fileName.substring(0, fileName.length() - 5);
        String content = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        TaskScanFileEntity entity = new TaskScanFileEntity(taskId, fileKey, null, content);
        if (taskMapper.updateScanFile(entity) == 0) {
          taskMapper.insertScanFile(entity);
        }
      }
    }
  }

  private boolean importMcpConfig(Path mcpFile) throws IOException {
    if (!Files.exists(mcpFile)) {
      return false;
    }
    JsonObject cfg = parse(new String(Files.readAllBytes(mcpFile), StandardCharsets.UTF_8));
    String plainToken = s(cfg, "token");
    String encryptedToken =
        plainToken.isEmpty() ? "" : cryptoService.encrypt(plainToken);

    int maxResponseChars =
        cfg.has("maxResponseChars") && cfg.get("maxResponseChars").isJsonPrimitive()
            ? cfg.get("maxResponseChars").getAsInt()
            : 12000;
    Boolean compactCatalog =
        cfg.has("compactCatalog") && cfg.get("compactCatalog").isJsonPrimitive()
            ? Boolean.valueOf(cfg.get("compactCatalog").getAsBoolean())
            : Boolean.TRUE;
    String disabledToolsJson =
        cfg.has("disabledTools") && cfg.get("disabledTools").isJsonArray()
            ? G.toJson(arr(cfg, "disabledTools"))
            : "[]";
    int metaCacheTtlSeconds =
        cfg.has("metaCacheTtlSeconds") && cfg.get("metaCacheTtlSeconds").isJsonPrimitive()
            ? cfg.get("metaCacheTtlSeconds").getAsInt()
            : 300;
    int auditRetentionCount =
        cfg.has("auditRetentionCount") && cfg.get("auditRetentionCount").isJsonPrimitive()
            ? cfg.get("auditRetentionCount").getAsInt()
            : 1000;

    McpConfigEntity entity =
        new McpConfigEntity(
            1,
            b(cfg, "enabled"),
            encryptedToken,
            s(cfg, "guide"),
            G.toJson(obj(cfg, "rules")),
            G.toJson(arr(cfg, "audit")),
            maxResponseChars,
            compactCatalog,
            disabledToolsJson,
            metaCacheTtlSeconds,
            auditRetentionCount);
    if (mcpConfigMapper.update(entity) == 0) {
      mcpConfigMapper.insert(entity);
    }
    return true;
  }

  private JsonObject buildSummary(JsonObject r) {
    JsonObject t = new JsonObject();
    for (String k : SUMMARY_KEYS) {
      if (r.has(k)) {
        t.add(k, r.get(k));
      }
    }
    String raw =
        s(r, "error")
            .trim()
            .replaceFirst("^[\\w.]+(?:Exception|Error):\\s*", "")
            .split("(?i)[\\r\\n]|; SQL statement|\\s+at [a-z]+\\.")[0];
    String brief =
        (s(r, "side").isEmpty() ? "" : s(r, "side") + " · ")
            + (raw.length() > 165 ? raw.substring(0, 165) + "…" : raw);
    t.addProperty("brief", brief);
    for (String side : new String[] {"oracle", "gauss"}) {
      JsonObject x = obj(r, side);
      if (x.has("count")) {
        t.addProperty(side + "Count", s(x, "count") + (b(x, "truncated") ? "+" : ""));
      }
      if (x.has("ms")) {
        t.add(side + "Ms", x.get("ms"));
      }
    }
    return t;
  }
}
