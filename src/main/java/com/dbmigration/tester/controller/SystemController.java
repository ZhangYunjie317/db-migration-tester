package com.dbmigration.tester.controller;

import static com.dbmigration.tester.util.JsonUtil.G_COMPACT;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.parse;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;
import static com.dbmigration.tester.util.JsonUtil.utf;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.CallIndex;
import com.dbmigration.tester.engine.GitScanEngine;
import com.dbmigration.tester.mapper.DataSourceMapper;
import com.dbmigration.tester.mcp.McpBridgeService;
import com.dbmigration.tester.mcp.McpMetadataInspector;
import com.dbmigration.tester.mcp.McpSanitizer;
import com.dbmigration.tester.model.DataSourceEntity;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.servlet.http.HttpServletRequest;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * 系统运行状态、JVM 内存/线程指标与数据库连接池实时监控接口（零查询开销）。
 */
@RestController
public class SystemController {

  private static final String JSON_CONTENT_TYPE = "application/json;charset=utf-8";
  private static final int MAX_BODY_BYTES = 64 * 1024;

  private final DataSource controlDataSource;
  private final JdbcConnectionManager jdbcConnectionManager;
  private final DataSourceMapper dataSourceMapper;
  private final MigrationProperties properties;
  private final McpBridgeService mcpBridgeService;
  private final McpMetadataInspector metadataInspector;

  public SystemController(
      DataSource controlDataSource,
      JdbcConnectionManager jdbcConnectionManager,
      DataSourceMapper dataSourceMapper,
      MigrationProperties properties) {
    this(controlDataSource, jdbcConnectionManager, dataSourceMapper, properties, null, null);
  }

  public SystemController(
      DataSource controlDataSource,
      JdbcConnectionManager jdbcConnectionManager,
      DataSourceMapper dataSourceMapper,
      MigrationProperties properties,
      McpBridgeService mcpBridgeService) {
    this(controlDataSource, jdbcConnectionManager, dataSourceMapper, properties, mcpBridgeService, null);
  }

  @Autowired
  public SystemController(
      DataSource controlDataSource,
      JdbcConnectionManager jdbcConnectionManager,
      DataSourceMapper dataSourceMapper,
      MigrationProperties properties,
      @Nullable McpBridgeService mcpBridgeService,
      @Nullable McpMetadataInspector metadataInspector) {
    this.controlDataSource = controlDataSource;
    this.jdbcConnectionManager = jdbcConnectionManager;
    this.dataSourceMapper = dataSourceMapper;
    this.properties = properties;
    this.mcpBridgeService = mcpBridgeService;
    this.metadataInspector = metadataInspector;
  }

  @RequestMapping(
      value = "/api/system/info",
      method = {RequestMethod.GET, RequestMethod.POST})
  public ResponseEntity<byte[]> systemInfo() {
    JsonObject info = buildSystemMetrics();
    info.add("poolSummary", buildPoolSummary());
    return json(info);
  }

  @RequestMapping(
      value = "/api/system/pools",
      method = {RequestMethod.GET, RequestMethod.POST})
  public ResponseEntity<byte[]> connectionPools() {
    return json(buildConnectionPoolsSnapshot());
  }

  @RequestMapping(
      value = "/api/system/pools/evict",
      method = RequestMethod.POST)
  public ResponseEntity<byte[]> evictPool(HttpServletRequest request) throws Exception {
    JsonObject q = parseBody(request);
    String sourceId = s(q, "id").trim();
    require(!sourceId.isEmpty(), "缺少数据源 ID");
    DataSourceEntity ds = dataSourceMapper.findById(sourceId);
    require(ds != null, "数据源不存在或已删除");
    jdbcConnectionManager.evictSource(sourceId);
    if (metadataInspector != null) {
      metadataInspector.evictSource(sourceId);
    } else if (mcpBridgeService != null) {
      mcpBridgeService.evictMetadataSource(sourceId);
    }
    return json(buildConnectionPoolsSnapshot());
  }

  private JsonObject buildSystemMetrics() {
    Runtime rt = Runtime.getRuntime();
    long usedMb = Math.max(0L, (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L));
    long totalMb = Math.max(1L, rt.totalMemory() / (1024L * 1024L));
    long maxMb = Math.max(1L, rt.maxMemory() / (1024L * 1024L));
    int heapPct = (int) Math.min(100L, Math.round((usedMb * 100.0) / maxMb));
    int threadCount = ManagementFactory.getThreadMXBean().getThreadCount();
    long uptimeSec = ManagementFactory.getRuntimeMXBean().getUptime() / 1000L;

    JsonObject out = new JsonObject();
    out.addProperty("version", properties.getVersion());
    out.addProperty("javaVersion", System.getProperty("java.version", "1.8"));
    out.addProperty("processors", rt.availableProcessors());
    out.addProperty("threadCount", threadCount);
    out.addProperty("uptimeSec", uptimeSec);
    out.addProperty("heapUsedMb", usedMb);
    out.addProperty("heapCommittedMb", totalMb);
    out.addProperty("heapMaxMb", maxMb);
    out.addProperty("heapPct", heapPct);
    out.addProperty("metaStoreDbType", "H2");
    Path rootPath = properties.getRootPath();
    out.addProperty("dataDir", formatRelativePath(rootPath, "./migration-data"));
    out.addProperty("dataDirFull", rootPath.toAbsolutePath().normalize().toString().replace('\\', '/'));
    int xmlCacheSize = GitScanEngine.xmlCacheSize();
    int astCacheSize = CallIndex.astCacheSize();
    out.addProperty("zeroRttReuseCount", jdbcConnectionManager.getZeroRttReuseCount());
    out.addProperty("xmlCacheSize", xmlCacheSize);
    out.addProperty("astCacheSize", astCacheSize);

    JsonObject caches = new JsonObject();
    caches.addProperty("xmlCacheSize", xmlCacheSize);
    caches.addProperty("astCacheSize", astCacheSize);
    if (mcpBridgeService != null) {
      JsonObject mcpStats = mcpBridgeService.getRuntimeStats();
      if (mcpStats != null) {
        if (mcpStats.has("catalogTools")) {
          caches.add("mcpCatalogTools", mcpStats.get("catalogTools"));
        } else if (mcpStats.has("activeToolCount")) {
          caches.add("mcpCatalogTools", mcpStats.get("activeToolCount"));
        }
        if (mcpStats.has("compactCatalog")) {
          caches.add("mcpCompactCatalog", mcpStats.get("compactCatalog"));
        }
        if (mcpStats.has("metadataCacheEntries")) {
          caches.add("metadataCacheEntries", mcpStats.get("metadataCacheEntries"));
        }
        if (mcpStats.has("metadataCacheHits")) {
          caches.add("metadataCacheHits", mcpStats.get("metadataCacheHits"));
        }
        if (mcpStats.has("metadataCacheMisses")) {
          caches.add("metadataCacheMisses", mcpStats.get("metadataCacheMisses"));
        }
        if (mcpStats.has("metadataCacheHitRate")) {
          caches.add("metadataCacheHitRate", mcpStats.get("metadataCacheHitRate"));
        }
        out.add("mcp", mcpStats);
      }
    }
    out.add("caches", caches);
    return out;
  }

  private JsonObject buildPoolSummary() {
    JsonObject ctrl = extractControlPlanePool();
    Map<String, JdbcConnectionManager.PoolStats> dynMap = jdbcConnectionManager.snapshotPools();
    List<DataSourceEntity> allDs = dataSourceMapper.findAll();

    boolean ctrlInit = ctrl.get("initialized").getAsBoolean();
    int activeDynamicCount = 0;
    int configuredCount = 0;
    int active = ctrl.get("activeConnections").getAsInt();
    int idle = ctrl.get("idleConnections").getAsInt();
    int total = ctrl.get("totalConnections").getAsInt();
    int max = ctrl.get("maxPoolSize").getAsInt();
    int awaiting = ctrl.get("threadsAwaitingConnection").getAsInt();

    int maxActivePerSource = jdbcConnectionManager.getMaxActivePerSource();
    int totalAvailablePermits = 0;
    if (allDs != null) {
      for (DataSourceEntity ds : allDs) {
        if (ds == null || ds.getId() == null) {
          continue;
        }
        configuredCount++;
        JdbcConnectionManager.PoolStats st = dynMap.get(ds.getId());
        if (st != null && st.initialized) {
          activeDynamicCount++;
          active += st.activeConnections;
          idle += st.idleConnections;
          total += st.totalConnections;
          max += st.maxPoolSize;
          totalAvailablePermits += st.availablePermits;
        }
      }
    }

    return jo(
        "poolCount",
        (ctrlInit ? 1 : 0) + activeDynamicCount,
        "dynamicPoolCount",
        activeDynamicCount,
        "configuredDatasourceCount",
        configuredCount,
        "activeConnections",
        active,
        "idleConnections",
        idle,
        "totalConnections",
        total,
        "maxPoolSize",
        max,
        "maxActivePerSource",
        maxActivePerSource,
        "availablePermits",
        activeDynamicCount == 0 ? maxActivePerSource : totalAvailablePermits,
        "threadsAwaitingConnection",
        awaiting);
  }

  private JsonObject buildConnectionPoolsSnapshot() {
    JsonObject ctrl = extractControlPlanePool();
    Map<String, JdbcConnectionManager.PoolStats> dynMap = jdbcConnectionManager.snapshotPools();
    List<DataSourceEntity> allDs = dataSourceMapper.findAll();

    int active = ctrl.get("activeConnections").getAsInt();
    int idle = ctrl.get("idleConnections").getAsInt();
    int total = ctrl.get("totalConnections").getAsInt();
    int max = ctrl.get("maxPoolSize").getAsInt();
    int awaiting = ctrl.get("threadsAwaitingConnection").getAsInt();
    int activeDynamicCount = 0;
    int maxActivePerSource = jdbcConnectionManager.getMaxActivePerSource();
    int totalAvailablePermits = 0;

    List<JsonObject> dsItems = new ArrayList<JsonObject>();
    if (allDs != null) {
      for (DataSourceEntity ds : allDs) {
        if (ds == null || ds.getId() == null) {
          continue;
        }
        JdbcConnectionManager.PoolStats st = dynMap.get(ds.getId());
        JsonObject item = new JsonObject();
        item.addProperty("kind", "DATASOURCE");
        item.addProperty("datasourceId", ds.getId());
        item.addProperty("name", ds.getName() == null ? "" : ds.getName());
        item.addProperty("role", ds.getRole() == null ? "" : ds.getRole());
        item.addProperty("dbType", inferDbType(ds.getUrl()));
        item.addProperty("schema", ds.getSchemaName() == null ? "" : ds.getSchemaName());
        item.addProperty("url", ds.getUrl() == null ? "" : McpSanitizer.maskCredentials(ds.getUrl()));
        if (st != null && st.initialized) {
          activeDynamicCount++;
          active += st.activeConnections;
          idle += st.idleConnections;
          total += st.totalConnections;
          max += st.maxPoolSize;
          totalAvailablePermits += st.availablePermits;
          item.addProperty("initialized", true);
          item.addProperty("poolName", "JdbcPool-" + ds.getId().substring(0, Math.min(6, ds.getId().length())));
          item.addProperty("activeConnections", st.activeConnections);
          item.addProperty("idleConnections", st.idleConnections);
          item.addProperty("totalConnections", st.totalConnections);
          item.addProperty("maxPoolSize", st.maxPoolSize);
          item.addProperty("maxActivePerSource", st.maxActivePerSource);
          item.addProperty("availablePermits", st.availablePermits);
          item.addProperty("threadsAwaitingConnection", 0);
          item.addProperty("idleTimeoutMs", st.idleTtlMs);
        } else {
          item.addProperty("initialized", false);
          item.addProperty("poolName", "");
          item.addProperty("activeConnections", 0);
          item.addProperty("idleConnections", 0);
          item.addProperty("totalConnections", 0);
          item.addProperty("maxPoolSize", jdbcConnectionManager.getMaxIdlePerSource());
          item.addProperty("maxActivePerSource", maxActivePerSource);
          item.addProperty("availablePermits", jdbcConnectionManager.getAvailablePermits(ds.getId()));
          item.addProperty("threadsAwaitingConnection", 0);
          item.addProperty("idleTimeoutMs", jdbcConnectionManager.getIdleTtlMs());
        }
        dsItems.add(item);
      }
    }

    Collections.sort(
        dsItems,
        new Comparator<JsonObject>() {
          @Override
          public int compare(JsonObject a, JsonObject b) {
            boolean initA = a.get("initialized").getAsBoolean();
            boolean initB = b.get("initialized").getAsBoolean();
            if (initA != initB) {
              return initA ? -1 : 1;
            }
            int actCmp =
                Integer.compare(
                    b.get("activeConnections").getAsInt(), a.get("activeConnections").getAsInt());
            if (actCmp != 0) {
              return actCmp;
            }
            return Integer.compare(
                b.get("totalConnections").getAsInt(), a.get("totalConnections").getAsInt());
          }
        });

    JsonArray dsArr = new JsonArray();
    for (JsonObject item : dsItems) {
      dsArr.add(item);
    }

    boolean ctrlInit = ctrl.get("initialized").getAsBoolean();
    JsonObject summary =
        jo(
            "poolCount",
            (ctrlInit ? 1 : 0) + activeDynamicCount,
            "dynamicPoolCount",
            activeDynamicCount,
            "configuredDatasourceCount",
            dsItems.size(),
            "activeConnections",
            active,
            "idleConnections",
            idle,
            "totalConnections",
            total,
            "maxPoolSize",
            max,
            "maxActivePerSource",
            maxActivePerSource,
            "availablePermits",
            activeDynamicCount == 0 ? maxActivePerSource : totalAvailablePermits,
            "threadsAwaitingConnection",
            awaiting);

    JsonObject out = new JsonObject();
    out.addProperty("capturedAt", System.currentTimeMillis());
    out.add("system", buildSystemMetrics());
    out.add("summary", summary);
    out.add("controlPlane", ctrl);
    out.add("datasources", dsArr);
    return out;
  }

  private JsonObject extractControlPlanePool() {
    JsonObject item = new JsonObject();
    item.addProperty("kind", "CONTROL_PLANE");
    item.addProperty("name", "平台内置库 (H2)");
    item.addProperty("role", "CONTROL_PLANE");
    item.addProperty("dbType", "H2");
    item.addProperty("schema", "PUBLIC");

    if (controlDataSource instanceof HikariDataSource) {
      HikariDataSource hikari = (HikariDataSource) controlDataSource;
      HikariPoolMXBean mx = hikari.getHikariPoolMXBean();
      item.addProperty("initialized", mx != null && !hikari.isClosed());
      item.addProperty("poolName", hikari.getPoolName() == null ? "HikariPool" : hikari.getPoolName());
      item.addProperty("activeConnections", mx == null ? 0 : mx.getActiveConnections());
      item.addProperty("idleConnections", mx == null ? 0 : mx.getIdleConnections());
      item.addProperty("totalConnections", mx == null ? 0 : mx.getTotalConnections());
      item.addProperty("maxPoolSize", hikari.getMaximumPoolSize());
      item.addProperty("threadsAwaitingConnection", mx == null ? 0 : mx.getThreadsAwaitingConnection());
      item.addProperty("connectionTimeoutMs", hikari.getConnectionTimeout());
      item.addProperty("idleTimeoutMs", hikari.getIdleTimeout());
    } else {
      item.addProperty("initialized", true);
      item.addProperty("poolName", "DefaultPool");
      item.addProperty("activeConnections", 0);
      item.addProperty("idleConnections", 0);
      item.addProperty("totalConnections", 0);
      item.addProperty("maxPoolSize", 10);
      item.addProperty("threadsAwaitingConnection", 0);
    }
    return item;
  }

  private static String inferDbType(String url) {
    if (url == null) {
      return "JDBC";
    }
    String lower = url.toLowerCase(Locale.ROOT);
    if (lower.startsWith("jdbc:oracle:")) {
      return "Oracle";
    }
    if (lower.startsWith("jdbc:opengauss:")) {
      return "GaussDB";
    }
    if (lower.startsWith("jdbc:postgresql:")) {
      return "PG/Gauss";
    }
    if (lower.startsWith("jdbc:h2:")) {
      return "H2";
    }
    if (lower.startsWith("jdbc:mysql:")) {
      return "MySQL";
    }
    return "JDBC";
  }

  private static String formatRelativePath(Path path, String fallback) {
    if (path == null) {
      return fallback;
    }
    try {
      Path cwd = Paths.get("").toAbsolutePath().normalize();
      Path abs = path.toAbsolutePath().normalize();
      String rel = cwd.relativize(abs).toString().replace('\\', '/');
      if (rel.isEmpty()) {
        return ".";
      }
      if (rel.startsWith("./") || rel.startsWith("../")) {
        return rel;
      }
      return "./" + rel;
    } catch (Exception ignored) {
      // Different drive root on Windows: fall back to clean normalized path
      return path.toAbsolutePath().normalize().toString().replace('\\', '/');
    }
  }

  private ResponseEntity<byte[]> json(Object payload) {
    return ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_TYPE, JSON_CONTENT_TYPE)
        .body(utf(G_COMPACT.toJson(payload)));
  }

  private static JsonObject parseBody(HttpServletRequest request) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    InputStream in = request.getInputStream();
    byte[] buf = new byte[4096];
    int len;
    while ((len = in.read(buf)) != -1) {
      if (out.size() + len > MAX_BODY_BYTES) {
        throw new IOException("内容超过限制");
      }
      out.write(buf, 0, len);
    }
    String text = new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
    return text.isEmpty() ? new JsonObject() : parse(text);
  }
}
