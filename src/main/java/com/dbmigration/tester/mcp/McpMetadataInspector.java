package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.dbmigration.tester.engine.SqlClassifier;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class McpMetadataInspector {

  private static final Logger log = LoggerFactory.getLogger(McpMetadataInspector.class);

  private static final int MAX_META_TABLES = 5;
  private static final int MAX_META_COLUMNS = 200;
  private static final int COMMON_COL_INLINE_LIMIT = 60;
  private static final int POOL_THREADS = 8;
  private static final long DEFAULT_CACHE_TTL_MS = 5L * 60L * 1000L;
  private static final int DEFAULT_MAX_CACHE_ENTRIES = 2000;
  private static final int DICT_QUERY_TIMEOUT_SEC = 15;
  private static final int DICT_FETCH_SIZE = 200;

  private static final Pattern TABLE_REF_PATTERN =
      Pattern.compile("(?i)\\b(?:FROM|JOIN|UPDATE|INTO)\\s+([a-zA-Z_][\\w$]*(?:\\.[a-zA-Z_][\\w$]*)?)");
  private static final Pattern SAFE_TABLE_PATTERN =
      Pattern.compile("^[a-zA-Z_][\\w$]*(?:\\.[a-zA-Z_][\\w$]*)?$");
  private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("\\b([a-zA-Z_][\\w$]*)\\b");

  private final JdbcConnectionManager jdbcConnectionManager;
  private final long cacheTtlMs;
  private final int maxCacheEntries;
  private final ConcurrentHashMap<String, CachedMeta> metaCache =
      new ConcurrentHashMap<String, CachedMeta>();
  private final ConcurrentHashMap<String, String> defaultSchemaCache =
      new ConcurrentHashMap<String, String>();
  private final AtomicLong cacheHits = new AtomicLong(0L);
  private final AtomicLong cacheMisses = new AtomicLong(0L);
  private final AtomicBoolean evicting = new AtomicBoolean(false);
  private final ThreadPoolExecutor metaExecutor = createMetaExecutor();

  public McpMetadataInspector(JdbcConnectionManager jdbcConnectionManager) {
    this(jdbcConnectionManager, DEFAULT_CACHE_TTL_MS, DEFAULT_MAX_CACHE_ENTRIES);
  }

  McpMetadataInspector(
      JdbcConnectionManager jdbcConnectionManager, long cacheTtlMs, int maxCacheEntries) {
    this.jdbcConnectionManager = jdbcConnectionManager;
    this.cacheTtlMs = Math.max(1L, cacheTtlMs);
    this.maxCacheEntries = Math.max(1, maxCacheEntries);
  }

  private static ThreadPoolExecutor createMetaExecutor() {
    final AtomicInteger seq = new AtomicInteger(1);
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            POOL_THREADS,
            POOL_THREADS,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(),
            new ThreadFactory() {
              @Override
              public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "dmt-mcp-meta-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
              }
            });
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  public void shutdown() {
    metaExecutor.shutdownNow();
  }

  public void clearCache() {
    metaCache.clear();
    defaultSchemaCache.clear();
  }

  public void clearCacheAndResetStats() {
    clearCache();
    cacheHits.set(0L);
    cacheMisses.set(0L);
  }

  public JsonObject cacheStats() {
    long hits = cacheHits.get();
    long misses = cacheMisses.get();
    long total = hits + misses;
    double hitRate = total == 0L ? 0.0 : Math.round((hits * 10000.0) / total) / 10000.0;
    long ttlSeconds = Math.max(1L, cacheTtlMs / 1000L);
    return jo(
        "size",
        metaCache.size(),
        "hits",
        hits,
        "misses",
        misses,
        "hitRate",
        hitRate,
        "ttlSeconds",
        ttlSeconds);
  }

  public JsonObject handleGetTableMetadata(JsonObject c, JsonObject q) throws Exception {
    JsonObject query = q == null ? new JsonObject() : q;
    boolean hasCase = c != null && c.size() > 0;

    String sourceId = hasCase ? s(c, "source").trim() : "";
    String targetId = hasCase ? s(c, "target").trim() : "";
    if (sourceId.isEmpty()) {
      sourceId = s(query, "sourceId").trim();
    }
    if (targetId.isEmpty()) {
      targetId = s(query, "targetId").trim();
    }
    require(!sourceId.isEmpty() || !targetId.isEmpty(), "缺少数据源配置（请传 caseId 或 sourceId/targetId）");

    String oldScript = hasCase ? s(c, "oldScript") : "";
    String newScript = hasCase ? s(c, "newScript") : "";
    String combinedSql = (oldScript + "\n" + newScript).trim();
    boolean hasCaseSql = hasCase && !combinedSql.isEmpty();

    List<TablePair> alignedAll =
        hasCaseSql ? extractAlignedTables(oldScript, newScript) : Collections.<TablePair>emptyList();
    Map<String, TablePair> alignedByKey = new LinkedHashMap<String, TablePair>();
    for (TablePair pair : alignedAll) {
      alignedByKey.put(pair.canonicalName, pair);
    }

    List<TablePair> requestedPairs = new ArrayList<TablePair>();
    Set<String> addedKeys = new LinkedHashSet<String>();
    List<String> rawRequested = new ArrayList<String>();
    if (query.has("tables") && query.get("tables").isJsonArray()) {
      for (JsonElement el : arr(query, "tables")) {
        if (el != null && el.isJsonPrimitive()) {
          String t = el.getAsString().trim();
          if (!t.isEmpty()) {
            rawRequested.add(t);
          }
        }
      }
    }
    String singleTable = s(query, "table").trim();
    if (!singleTable.isEmpty()) {
      rawRequested.add(singleTable);
    }

    if (rawRequested.isEmpty()) {
      for (int i = 0; i < alignedAll.size() && i < MAX_META_TABLES; i++) {
        requestedPairs.add(alignedAll.get(i));
      }
    } else {
      for (String tbl : rawRequested) {
        require(SAFE_TABLE_PATTERN.matcher(tbl).matches(), "表名格式非法: " + tbl);
        String key = shortTableKey(tbl);
        if (hasCaseSql) {
          TablePair matched = alignedByKey.get(key);
          boolean referenced =
              matched != null
                  || Pattern.compile(
                          "(?i)\\b(?:FROM|JOIN|UPDATE|INTO)\\s+(?:[a-zA-Z_][\\w$]*\\.)?"
                              + Pattern.quote(key)
                              + "\\b")
                      .matcher(combinedSql)
                      .find();
          require(referenced, "仅支持查询当前用例关联表: " + tbl);
          if (!addedKeys.add(key)) {
            continue;
          }
          requestedPairs.add(resolveRequestedPair(tbl, key, matched));
        } else {
          String dedupKey = tbl.toLowerCase(Locale.ROOT);
          if (!addedKeys.add(dedupKey)) {
            continue;
          }
          requestedPairs.add(new TablePair(key, tbl, tbl, tbl));
        }
      }
    }

    require(!requestedPairs.isEmpty(), "未指定表名且未能从 SQL 自动提取关联表");
    require(requestedPairs.size() <= MAX_META_TABLES, "单次最多查询 " + MAX_META_TABLES + " 张关联表");

    String mode = s(query, "mode").trim().toLowerCase(Locale.ROOT);
    if (mode.isEmpty()) {
      mode = "diff";
    }
    require(
        "diff".equals(mode) || "referenced".equals(mode) || "full".equals(mode),
        "mode 仅支持 diff/referenced/full");

    final boolean refresh = b(query, "refresh");
    final List<String> srcSpecs = new ArrayList<String>(requestedPairs.size());
    final List<String> tgtSpecs = new ArrayList<String>(requestedPairs.size());
    for (TablePair pair : requestedPairs) {
      srcSpecs.add(pair.sourceSpec);
      tgtSpecs.add(pair.targetSpec);
    }

    final String finalSourceId = sourceId;
    final String finalTargetId = targetId;

    Future<Map<String, TableMeta>> srcFuture =
        finalSourceId.isEmpty()
            ? null
            : metaExecutor.submit(
                new Callable<Map<String, TableMeta>>() {
                  @Override
                  public Map<String, TableMeta> call() throws Exception {
                    return loadSideTables(finalSourceId, srcSpecs, refresh);
                  }
                });
    Future<Map<String, TableMeta>> tgtFuture =
        finalTargetId.isEmpty()
            ? null
            : metaExecutor.submit(
                new Callable<Map<String, TableMeta>>() {
                  @Override
                  public Map<String, TableMeta> call() throws Exception {
                    return loadSideTables(finalTargetId, tgtSpecs, refresh);
                  }
                });

    Map<String, TableMeta> srcMap = Collections.emptyMap();
    Map<String, TableMeta> tgtMap = Collections.emptyMap();
    Throwable srcErr = null;
    Throwable tgtErr = null;

    if (srcFuture != null) {
      try {
        srcMap = srcFuture.get();
      } catch (ExecutionException ee) {
        srcErr = ee.getCause() != null ? ee.getCause() : ee;
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        srcErr = ie;
      }
    }
    if (tgtFuture != null) {
      try {
        tgtMap = tgtFuture.get();
      } catch (ExecutionException ee) {
        tgtErr = ee.getCause() != null ? ee.getCause() : ee;
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        tgtErr = ie;
      }
    }

    if (srcErr != null || tgtErr != null) {
      if (srcErr != null && tgtErr != null) {
        throw new RuntimeException(
            "源库元数据查询失败: " + srcErr.getMessage() + " | 目标库元数据查询失败: " + tgtErr.getMessage(),
            srcErr);
      }
      Throwable single = srcErr != null ? srcErr : tgtErr;
      if (single instanceof Exception) {
        throw (Exception) single;
      }
      if (single instanceof Error) {
        throw (Error) single;
      }
      throw new RuntimeException(single);
    }

    Set<String> sqlTokens = extractUpperIdentifiers(combinedSql);
    JsonArray tableResults = new JsonArray();
    for (TablePair pair : requestedPairs) {
      TableMeta oraMeta = srcMap.get(pair.sourceSpec);
      if (oraMeta == null) {
        oraMeta = new TableMeta();
      }
      TableMeta gauMeta = tgtMap.get(pair.targetSpec);
      if (gauMeta == null) {
        gauMeta = new TableMeta();
      }
      JsonObject formatted = formatTableMeta(pair.displayName, oraMeta, gauMeta, mode, sqlTokens);
      if (!pair.sourceSpec.equalsIgnoreCase(pair.targetSpec)) {
        formatted.addProperty("sourceTable", pair.sourceSpec);
        formatted.addProperty("targetTable", pair.targetSpec);
      }
      tableResults.add(formatted);
    }

    if (requestedPairs.size() == 1 && !query.has("tables")) {
      JsonObject single = tableResults.get(0).getAsJsonObject();
      single.addProperty("mode", mode);
      return single;
    }
    return jo("mode", mode, "tables", tableResults);
  }

  private Map<String, TableMeta> loadSideTables(
      String sourceId, List<String> tableSpecs, boolean refresh) throws Exception {
    long epoch = jdbcConnectionManager.getSourceEpoch(sourceId);
    String schemaEpochKey = sourceId + "|" + epoch;
    Map<String, TableMeta> results = new LinkedHashMap<String, TableMeta>();

    List<TableRequest> uniqueRequests = new ArrayList<TableRequest>();
    Set<String> seenSpecs = new LinkedHashSet<String>();
    for (String spec : tableSpecs) {
      if (spec != null && seenSpecs.add(spec)) {
        uniqueRequests.add(parseTableRequest(spec));
      }
    }

    String cachedDefaultSchema = defaultSchemaCache.get(schemaEpochKey);
    List<TableRequest> misses = new ArrayList<TableRequest>();
    List<TableRequest> unresolved = new ArrayList<TableRequest>();

    for (TableRequest req : uniqueRequests) {
      if (refresh) {
        if (req.explicitSchema != null) {
          req.resolvedSchemaLower = req.explicitSchema.toLowerCase(Locale.ROOT);
          misses.add(req);
        } else {
          unresolved.add(req);
        }
        continue;
      }
      String resolvedSchema =
          req.explicitSchema != null
              ? req.explicitSchema.toLowerCase(Locale.ROOT)
              : cachedDefaultSchema;
      if (resolvedSchema == null) {
        unresolved.add(req);
        continue;
      }
      req.resolvedSchemaLower = resolvedSchema;
      String cacheKey = buildCacheKey(sourceId, epoch, resolvedSchema, req.tableLower);
      TableMeta hit = getCachedMeta(cacheKey);
      if (hit != null) {
        cacheHits.incrementAndGet();
        results.put(req.spec, hit);
      } else {
        misses.add(req);
      }
    }

    if (misses.isEmpty() && unresolved.isEmpty()) {
      return results;
    }

    try (Connection con = jdbcConnectionManager.connect(sourceId)) {
      DatabaseMetaData md = con.getMetaData();
      String product =
          md.getDatabaseProductName() == null
              ? ""
              : md.getDatabaseProductName().toLowerCase(Locale.ROOT);

      if (!unresolved.isEmpty()) {
        String defaultSchema = safeGetSchema(con, product);
        String defaultSchemaLower = defaultSchema.toLowerCase(Locale.ROOT);
        if (defaultSchemaCache.size() > 500) {
          defaultSchemaCache.clear();
        }
        defaultSchemaCache.put(schemaEpochKey, defaultSchemaLower);
        for (TableRequest req : unresolved) {
          req.resolvedSchemaLower = defaultSchemaLower;
          if (!refresh) {
            String cacheKey = buildCacheKey(sourceId, epoch, defaultSchemaLower, req.tableLower);
            TableMeta hit = getCachedMeta(cacheKey);
            if (hit != null) {
              cacheHits.incrementAndGet();
              results.put(req.spec, hit);
              continue;
            }
          }
          misses.add(req);
        }
      }

      if (misses.isEmpty()) {
        return results;
      }

      cacheMisses.addAndGet(misses.size());

      Map<String, List<TableRequest>> bySchema = new LinkedHashMap<String, List<TableRequest>>();
      for (TableRequest req : misses) {
        String schemaKey = req.resolvedSchemaLower == null ? "" : req.resolvedSchemaLower;
        List<TableRequest> group = bySchema.get(schemaKey);
        if (group == null) {
          group = new ArrayList<TableRequest>();
          bySchema.put(schemaKey, group);
        }
        group.add(req);
      }

      for (Map.Entry<String, List<TableRequest>> entry : bySchema.entrySet()) {
        String schemaLower = entry.getKey();
        List<TableRequest> group = entry.getValue();
        Map<String, TableMeta> loaded = null;

        if (product.contains("oracle")) {
          try {
            loaded = batchLoadOracle(con, schemaLower, group);
          } catch (Exception e) {
            log.debug("Oracle batch dictionary query failed, falling back to JDBC metadata: {}", e.getMessage());
            loaded = null;
          }
        } else if (product.contains("postgre") || product.contains("gauss")) {
          try {
            loaded = batchLoadPostgresOrGauss(con, schemaLower, group);
          } catch (Exception e) {
            log.debug(
                "PostgreSQL/openGauss batch dictionary query failed, falling back to JDBC metadata: {}",
                e.getMessage());
            loaded = null;
          }
        }

        for (TableRequest req : group) {
          TableMeta meta = loaded == null ? null : loaded.get(req.tableLower);
          if (meta == null || meta.columns.isEmpty()) {
            meta = loadTableMeta(con, req.spec);
          }
          if (meta == null) {
            meta = new TableMeta();
          }
          results.put(req.spec, meta);
          if (!meta.columns.isEmpty()) {
            String cacheKey = buildCacheKey(sourceId, epoch, schemaLower, req.tableLower);
            putCachedMeta(cacheKey, meta);
          }
        }
      }
    }
    return results;
  }

  private Map<String, TableMeta> batchLoadOracle(
      Connection con, String schemaLower, List<TableRequest> group) throws Exception {
    Map<String, TableMeta> out = new LinkedHashMap<String, TableMeta>();
    if (group.isEmpty()) {
      return out;
    }
    boolean hasSchema = schemaLower != null && !schemaLower.isEmpty();
    String ownerExpr = hasSchema ? "?" : "SYS_CONTEXT('USERENV','CURRENT_SCHEMA')";
    String placeholders = buildPlaceholders(group.size());

    String colSql =
        "SELECT c.TABLE_NAME, c.COLUMN_NAME, c.DATA_TYPE, c.DATA_LENGTH, c.CHAR_LENGTH, "
            + "c.DATA_PRECISION, c.DATA_SCALE, cc.COMMENTS "
            + "FROM ALL_TAB_COLUMNS c "
            + "LEFT JOIN ALL_COL_COMMENTS cc "
            + "ON cc.OWNER = c.OWNER AND cc.TABLE_NAME = c.TABLE_NAME AND cc.COLUMN_NAME = c.COLUMN_NAME "
            + "WHERE c.OWNER = "
            + ownerExpr
            + " AND c.TABLE_NAME IN ("
            + placeholders
            + ") "
            + "ORDER BY c.TABLE_NAME, c.COLUMN_ID";

    try (PreparedStatement ps = con.prepareStatement(colSql)) {
      applyDictStatementOptions(ps);
      int idx = 1;
      if (hasSchema) {
        ps.setString(idx++, schemaLower.toUpperCase(Locale.ROOT));
      }
      for (TableRequest req : group) {
        ps.setString(idx++, req.rawTable.toUpperCase(Locale.ROOT));
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String tbl = rs.getString(1);
          if (tbl == null || tbl.isEmpty()) {
            continue;
          }
          String tblKey = tbl.toLowerCase(Locale.ROOT);
          TableMeta meta = out.get(tblKey);
          if (meta == null) {
            meta = new TableMeta();
            out.put(tblKey, meta);
          }
          if (meta.columns.size() >= MAX_META_COLUMNS) {
            continue;
          }
          String colName = rs.getString(2);
          if (colName == null || colName.isEmpty()) {
            continue;
          }
          String dataType = rs.getString(3);
          int dataLen = getNullableInt(rs, 4, 0);
          int charLen = getNullableInt(rs, 5, 0);
          int precision = getNullableInt(rs, 6, 0);
          int scale = getNullableInt(rs, 7, 0);
          String remarks = rs.getString(8);

          String upperType = dataType == null ? "" : dataType.trim().toUpperCase(Locale.ROOT);
          int size;
          if (upperType.contains("NUMBER")
              || upperType.contains("NUMERIC")
              || upperType.contains("DECIMAL")) {
            size = precision;
          } else if (upperType.contains("CHAR")) {
            size = charLen > 0 ? charLen : dataLen;
          } else {
            size = dataLen;
          }
          meta.columns.put(
              colName.toUpperCase(Locale.ROOT),
              new ColMeta(colName, formatTypeWithSize(dataType, size, scale), remarks));
        }
      }
    }

    if (out.isEmpty()) {
      return out;
    }

    String pkSql =
        "SELECT acc.TABLE_NAME, acc.COLUMN_NAME "
            + "FROM ALL_CONSTRAINTS ac "
            + "JOIN ALL_CONS_COLUMNS acc "
            + "ON ac.OWNER = acc.OWNER AND ac.CONSTRAINT_NAME = acc.CONSTRAINT_NAME "
            + "WHERE ac.OWNER = "
            + ownerExpr
            + " AND ac.CONSTRAINT_TYPE = 'P' "
            + "AND ac.TABLE_NAME IN ("
            + placeholders
            + ") "
            + "ORDER BY acc.TABLE_NAME, acc.POSITION";

    try (PreparedStatement ps = con.prepareStatement(pkSql)) {
      applyDictStatementOptions(ps);
      int idx = 1;
      if (hasSchema) {
        ps.setString(idx++, schemaLower.toUpperCase(Locale.ROOT));
      }
      for (TableRequest req : group) {
        ps.setString(idx++, req.rawTable.toUpperCase(Locale.ROOT));
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String tbl = rs.getString(1);
          String col = rs.getString(2);
          if (tbl == null || col == null) {
            continue;
          }
          TableMeta meta = out.get(tbl.toLowerCase(Locale.ROOT));
          if (meta != null && !meta.primaryKeys.contains(col)) {
            meta.primaryKeys.add(col);
          }
        }
      }
    }
    return out;
  }

  private Map<String, TableMeta> batchLoadPostgresOrGauss(
      Connection con, String schemaLower, List<TableRequest> group) throws Exception {
    Map<String, TableMeta> out = new LinkedHashMap<String, TableMeta>();
    if (group.isEmpty()) {
      return out;
    }
    boolean hasSchema = schemaLower != null && !schemaLower.isEmpty();
    String schemaExpr = hasSchema ? "?" : "current_schema()";
    String placeholders = buildPlaceholders(group.size());

    String colSql =
        "SELECT c.table_name, c.column_name, c.udt_name, c.data_type, "
            + "c.character_maximum_length, c.numeric_precision, c.numeric_scale, "
            + "pg_catalog.col_description(cls.oid, CAST(COALESCE(a.attnum, c.ordinal_position) AS INTEGER)) AS remarks "
            + "FROM information_schema.columns c "
            + "LEFT JOIN pg_catalog.pg_namespace ns ON ns.nspname = c.table_schema "
            + "LEFT JOIN pg_catalog.pg_class cls ON cls.relnamespace = ns.oid AND cls.relname = c.table_name "
            + "LEFT JOIN pg_catalog.pg_attribute a "
            + "ON a.attrelid = cls.oid AND a.attname = c.column_name AND NOT a.attisdropped "
            + "WHERE c.table_schema = "
            + schemaExpr
            + " AND c.table_name IN ("
            + placeholders
            + ") "
            + "ORDER BY c.table_name, c.ordinal_position";

    try (PreparedStatement ps = con.prepareStatement(colSql)) {
      applyDictStatementOptions(ps);
      int idx = 1;
      if (hasSchema) {
        ps.setString(idx++, schemaLower);
      }
      for (TableRequest req : group) {
        ps.setString(idx++, req.tableLower);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String tbl = rs.getString(1);
          if (tbl == null || tbl.isEmpty()) {
            continue;
          }
          String tblKey = tbl.toLowerCase(Locale.ROOT);
          TableMeta meta = out.get(tblKey);
          if (meta == null) {
            meta = new TableMeta();
            out.put(tblKey, meta);
          }
          if (meta.columns.size() >= MAX_META_COLUMNS) {
            continue;
          }
          String colName = rs.getString(2);
          if (colName == null || colName.isEmpty()) {
            continue;
          }
          String udtName = rs.getString(3);
          String dataType = rs.getString(4);
          String effectiveType = (udtName != null && !udtName.trim().isEmpty()) ? udtName : dataType;
          int charMaxLen = getNullableInt(rs, 5, 0);
          int numPrecision = getNullableInt(rs, 6, 0);
          int numScale = getNullableInt(rs, 7, 0);
          String remarks = rs.getString(8);

          String upperType = effectiveType == null ? "" : effectiveType.trim().toUpperCase(Locale.ROOT);
          int size =
              (upperType.contains("NUMBER")
                      || upperType.contains("NUMERIC")
                      || upperType.contains("DECIMAL"))
                  ? numPrecision
                  : charMaxLen;
          meta.columns.put(
              colName.toUpperCase(Locale.ROOT),
              new ColMeta(colName, formatTypeWithSize(effectiveType, size, numScale), remarks));
        }
      }
    }

    if (out.isEmpty()) {
      return out;
    }

    // Compatible with openGauss (PG 9.2 base) and PostgreSQL 9.2..17 without array_position()
    String pkSql =
        "SELECT cls.relname AS table_name, a.attname AS column_name, a.attnum, i.indkey::text AS indkey_text "
            + "FROM pg_catalog.pg_index i "
            + "JOIN pg_catalog.pg_class cls ON cls.oid = i.indrelid "
            + "JOIN pg_catalog.pg_namespace ns ON ns.oid = cls.relnamespace "
            + "JOIN pg_catalog.pg_attribute a ON a.attrelid = cls.oid AND a.attnum = ANY(i.indkey) "
            + "WHERE i.indisprimary AND ns.nspname = "
            + schemaExpr
            + " AND cls.relname IN ("
            + placeholders
            + ") "
            + "ORDER BY cls.relname, a.attnum";

    Map<String, Map<Integer, String>> pkAttrNames = new LinkedHashMap<String, Map<Integer, String>>();
    Map<String, String> pkKeyOrderText = new HashMap<String, String>();

    try (PreparedStatement ps = con.prepareStatement(pkSql)) {
      applyDictStatementOptions(ps);
      int idx = 1;
      if (hasSchema) {
        ps.setString(idx++, schemaLower);
      }
      for (TableRequest req : group) {
        ps.setString(idx++, req.tableLower);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String tbl = rs.getString(1);
          String col = rs.getString(2);
          int attnum = rs.getInt(3);
          String indkeyText = rs.getString(4);
          if (tbl == null || col == null) {
            continue;
          }
          String tblKey = tbl.toLowerCase(Locale.ROOT);
          Map<Integer, String> byAttnum = pkAttrNames.get(tblKey);
          if (byAttnum == null) {
            byAttnum = new LinkedHashMap<Integer, String>();
            pkAttrNames.put(tblKey, byAttnum);
          }
          byAttnum.put(Integer.valueOf(attnum), col);
          if (indkeyText != null && !pkKeyOrderText.containsKey(tblKey)) {
            pkKeyOrderText.put(tblKey, indkeyText);
          }
        }
      }
    }

    for (Map.Entry<String, Map<Integer, String>> e : pkAttrNames.entrySet()) {
      TableMeta meta = out.get(e.getKey());
      if (meta == null) {
        continue;
      }
      Map<Integer, String> byAttnum = e.getValue();
      String orderText = pkKeyOrderText.get(e.getKey());
      Set<String> added = new LinkedHashSet<String>();
      if (orderText != null && !orderText.trim().isEmpty()) {
        String cleaned = orderText.replace("{", " ").replace("}", " ").replace(",", " ").trim();
        for (String tok : cleaned.split("\\s+")) {
          if (tok.isEmpty()) {
            continue;
          }
          try {
            int att = Integer.parseInt(tok);
            String colName = byAttnum.get(Integer.valueOf(att));
            if (colName != null && added.add(colName)) {
              meta.primaryKeys.add(colName);
            }
          } catch (NumberFormatException ignored) {
          }
        }
      }
      for (String colName : byAttnum.values()) {
        if (added.add(colName)) {
          meta.primaryKeys.add(colName);
        }
      }
    }
    return out;
  }

  private static void applyDictStatementOptions(PreparedStatement ps) {
    try {
      ps.setQueryTimeout(DICT_QUERY_TIMEOUT_SEC);
    } catch (Throwable ignored) {
    }
    try {
      ps.setFetchSize(DICT_FETCH_SIZE);
    } catch (Throwable ignored) {
    }
  }

  private static int getNullableInt(ResultSet rs, int columnIndex, int defaultVal) {
    try {
      int v = rs.getInt(columnIndex);
      return rs.wasNull() ? defaultVal : v;
    } catch (Exception ignored) {
      return defaultVal;
    }
  }

  private static String buildPlaceholders(int count) {
    StringBuilder sb = new StringBuilder(count * 2);
    for (int i = 0; i < count; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append('?');
    }
    return sb.toString();
  }

  private static String safeGetSchema(Connection con, String productLower) {
    try {
      String schema = con.getSchema();
      if (schema != null && !schema.trim().isEmpty()) {
        return schema.trim();
      }
    } catch (Throwable ignored) {
    }
    if (productLower != null && productLower.contains("oracle")) {
      try {
        String user = con.getMetaData().getUserName();
        if (user != null && !user.trim().isEmpty()) {
          return user.trim();
        }
      } catch (Throwable ignored) {
      }
    }
    return "";
  }

  static String buildCacheKey(
      String sourceId, long epoch, String resolvedSchemaLower, String tableLower) {
    return sourceId
        + "|"
        + epoch
        + "|"
        + (resolvedSchemaLower == null ? "" : resolvedSchemaLower)
        + "|"
        + (tableLower == null ? "" : tableLower);
  }

  private TableMeta getCachedMeta(String key) {
    CachedMeta entry = metaCache.get(key);
    if (entry == null) {
      return null;
    }
    long now = System.currentTimeMillis();
    if (now > entry.expiresAt) {
      metaCache.remove(key, entry);
      return null;
    }
    entry.lastAccessAt = now;
    return entry.meta;
  }

  void putCachedMeta(String key, TableMeta meta) {
    long now = System.currentTimeMillis();
    if (metaCache.size() >= maxCacheEntries && !metaCache.containsKey(key)) {
      evictCacheIfNeeded(now);
    }
    metaCache.put(key, new CachedMeta(meta, now, now + cacheTtlMs));
  }

  private static final class EvictionCandidate {
    final String key;
    final CachedMeta entry;
    final long lastAccessAt;

    EvictionCandidate(String key, CachedMeta entry, long lastAccessAt) {
      this.key = key;
      this.entry = entry;
      this.lastAccessAt = lastAccessAt;
    }
  }

  void evictCacheIfNeeded(long now) {
    if (!evicting.compareAndSet(false, true)) {
      return;
    }
    try {
      for (Map.Entry<String, CachedMeta> entry : metaCache.entrySet()) {
        if (now > entry.getValue().expiresAt) {
          metaCache.remove(entry.getKey(), entry.getValue());
        }
      }
      if (metaCache.size() < maxCacheEntries) {
        return;
      }
      List<EvictionCandidate> candidates =
          new ArrayList<EvictionCandidate>(metaCache.size());
      for (Map.Entry<String, CachedMeta> e : metaCache.entrySet()) {
        CachedMeta meta = e.getValue();
        if (meta != null) {
          candidates.add(new EvictionCandidate(e.getKey(), meta, meta.lastAccessAt));
        }
      }
      Collections.sort(
          candidates,
          new Comparator<EvictionCandidate>() {
            @Override
            public int compare(EvictionCandidate a, EvictionCandidate b) {
              return Long.compare(a.lastAccessAt, b.lastAccessAt);
            }
          });
      int toRemove = Math.max(1, (int) Math.ceil(maxCacheEntries * 0.2));
      int excess = metaCache.size() - maxCacheEntries + 1;
      if (excess > toRemove) {
        toRemove = excess;
      }
      for (int i = 0; i < toRemove && i < candidates.size(); i++) {
        EvictionCandidate victim = candidates.get(i);
        metaCache.remove(victim.key, victim.entry);
      }
    } finally {
      evicting.set(false);
    }
  }

  private static TableRequest parseTableRequest(String spec) {
    String trimmed = spec.trim();
    String explicitSchema = null;
    String rawTable = trimmed;
    int dot = trimmed.lastIndexOf('.');
    if (dot > 0) {
      explicitSchema = trimmed.substring(0, dot).trim();
      rawTable = trimmed.substring(dot + 1).trim();
    }
    return new TableRequest(spec, explicitSchema, rawTable);
  }

  private static TablePair resolveRequestedPair(String tbl, String key, TablePair matched) {
    if (matched == null) {
      return new TablePair(key, tbl, tbl, tbl);
    }
    if (!tbl.contains(".")) {
      return new TablePair(key, matched.sourceSpec, matched.targetSpec, tbl);
    }
    boolean matchesSrc = tbl.equalsIgnoreCase(matched.sourceSpec);
    boolean matchesTgt = tbl.equalsIgnoreCase(matched.targetSpec);
    if (matchesSrc && !matchesTgt) {
      return new TablePair(key, tbl, matched.targetSpec, matched.displayName);
    }
    if (matchesTgt && !matchesSrc) {
      return new TablePair(key, matched.sourceSpec, tbl, matched.displayName);
    }
    return new TablePair(key, tbl, tbl, tbl);
  }

  public TableMeta loadTableMeta(Connection con, String tableSpec) throws Exception {
    DatabaseMetaData md = con.getMetaData();
    String explicitSchema = null;
    String rawTable = tableSpec;
    int dot = tableSpec.lastIndexOf('.');
    if (dot > 0) {
      explicitSchema = tableSpec.substring(0, dot);
      rawTable = tableSpec.substring(dot + 1);
    }
    String defaultSchema = null;
    try {
      defaultSchema = con.getSchema();
    } catch (Throwable ignored) {
    }
    String schemaToUse =
        (explicitSchema != null && !explicitSchema.isEmpty()) ? explicitSchema : defaultSchema;
    if (schemaToUse != null && !schemaToUse.isEmpty()) {
      schemaToUse =
          md.storesLowerCaseIdentifiers()
              ? schemaToUse.toLowerCase(Locale.ROOT)
              : schemaToUse.toUpperCase(Locale.ROOT);
    }
    String tablePattern =
        md.storesLowerCaseIdentifiers()
            ? rawTable.toLowerCase(Locale.ROOT)
            : rawTable.toUpperCase(Locale.ROOT);

    TableMeta meta = new TableMeta();
    try (ResultSet rs = md.getColumns(null, schemaToUse, tablePattern, null)) {
      while (rs.next() && meta.columns.size() < MAX_META_COLUMNS) {
        if (rawTable.equalsIgnoreCase(rs.getString("TABLE_NAME"))
            && (schemaToUse == null
                || schemaToUse.isEmpty()
                || schemaToUse.equalsIgnoreCase(rs.getString("TABLE_SCHEM")))) {
          String colName = rs.getString("COLUMN_NAME");
          String typeName = rs.getString("TYPE_NAME");
          int colSize = rs.getInt("COLUMN_SIZE");
          int scale = safeGetDecimalDigits(rs);
          String remarks = rs.getString("REMARKS");
          meta.columns.put(
              colName.toUpperCase(Locale.ROOT),
              new ColMeta(colName, formatTypeWithSize(typeName, colSize, scale), remarks));
        }
      }
    }
    // Fallback without schema filter if explicit schema had case mismatch and zero columns found
    if (meta.columns.isEmpty() && explicitSchema != null) {
      try (ResultSet rs = md.getColumns(null, null, tablePattern, null)) {
        while (rs.next() && meta.columns.size() < MAX_META_COLUMNS) {
          if (rawTable.equalsIgnoreCase(rs.getString("TABLE_NAME"))
              && explicitSchema.equalsIgnoreCase(rs.getString("TABLE_SCHEM"))) {
            String colName = rs.getString("COLUMN_NAME");
            String typeName = rs.getString("TYPE_NAME");
            int colSize = rs.getInt("COLUMN_SIZE");
            int scale = safeGetDecimalDigits(rs);
            String remarks = rs.getString("REMARKS");
            meta.columns.put(
                colName.toUpperCase(Locale.ROOT),
                new ColMeta(colName, formatTypeWithSize(typeName, colSize, scale), remarks));
          }
        }
      }
    }
    loadPrimaryKeysJdbc(md, schemaToUse, explicitSchema, rawTable, tablePattern, meta);
    return meta;
  }

  private static void loadPrimaryKeysJdbc(
      DatabaseMetaData md,
      String schemaToUse,
      String explicitSchema,
      String rawTable,
      String tablePattern,
      TableMeta meta)
      throws Exception {
    TreeMap<Integer, String> orderedPks = new TreeMap<Integer, String>();
    try (ResultSet rs = md.getPrimaryKeys(null, schemaToUse, tablePattern)) {
      int fallbackSeq = 1000;
      while (rs.next()) {
        if (rawTable.equalsIgnoreCase(rs.getString("TABLE_NAME"))
            && (schemaToUse == null
                || schemaToUse.isEmpty()
                || schemaToUse.equalsIgnoreCase(rs.getString("TABLE_SCHEM")))) {
          int seq;
          try {
            seq = rs.getShort("KEY_SEQ");
            if (seq <= 0) {
              seq = fallbackSeq++;
            }
          } catch (Exception ignored) {
            seq = fallbackSeq++;
          }
          orderedPks.put(Integer.valueOf(seq), rs.getString("COLUMN_NAME"));
        }
      }
    }
    if (orderedPks.isEmpty() && explicitSchema != null) {
      try (ResultSet rs = md.getPrimaryKeys(null, null, tablePattern)) {
        int fallbackSeq = 1000;
        while (rs.next()) {
          if (rawTable.equalsIgnoreCase(rs.getString("TABLE_NAME"))
              && explicitSchema.equalsIgnoreCase(rs.getString("TABLE_SCHEM"))) {
            int seq;
            try {
              seq = rs.getShort("KEY_SEQ");
              if (seq <= 0) {
                seq = fallbackSeq++;
              }
            } catch (Exception ignored) {
              seq = fallbackSeq++;
            }
            orderedPks.put(Integer.valueOf(seq), rs.getString("COLUMN_NAME"));
          }
        }
      }
    }
    for (String pkCol : orderedPks.values()) {
      if (pkCol != null && !meta.primaryKeys.contains(pkCol)) {
        meta.primaryKeys.add(pkCol);
      }
    }
  }

  private static int safeGetDecimalDigits(ResultSet rs) {
    try {
      int scale = rs.getInt("DECIMAL_DIGITS");
      return rs.wasNull() ? 0 : scale;
    } catch (Exception ignored) {
      return 0;
    }
  }

  public JsonObject formatTableMeta(
      String table, TableMeta ora, TableMeta gau, String mode, Set<String> sqlTokens) {
    if ("full".equals(mode)) {
      return jo(
          "table",
          table,
          "source",
          jo("columns", toColJsonArray(ora.columns.values()), "primaryKey", ora.primaryKeys),
          "target",
          jo("columns", toColJsonArray(gau.columns.values()), "primaryKey", gau.primaryKeys));
    }

    if ("referenced".equals(mode)) {
      JsonArray matchedCols = new JsonArray();
      Set<String> allKeys = new LinkedHashSet<String>(ora.columns.keySet());
      allKeys.addAll(gau.columns.keySet());
      for (String k : allKeys) {
        if (!sqlTokens.contains(k)) {
          continue;
        }
        ColMeta oc = ora.columns.get(k);
        ColMeta gc = gau.columns.get(k);
        JsonObject row = new JsonObject();
        row.addProperty("name", oc != null ? oc.name : gc.name);
        if (oc != null) {
          row.addProperty("oracleType", oc.type);
        }
        if (gc != null) {
          row.addProperty("gaussType", gc.type);
        }
        String comment =
            (oc != null && !oc.comment.isEmpty())
                ? oc.comment
                : (gc != null ? gc.comment : "");
        if (!comment.isEmpty()) {
          row.addProperty("comment", comment);
        }
        matchedCols.add(row);
      }
      return jo(
          "table",
          table,
          "oracleColCount",
          ora.columns.size(),
          "gaussColCount",
          gau.columns.size(),
          "oraclePk",
          ora.primaryKeys,
          "gaussPk",
          gau.primaryKeys,
          "referencedColumns",
          matchedCols);
    }

    // Default: "diff" mode — minimal tokens for 128k models
    JsonArray onlyInOracle = new JsonArray();
    JsonArray onlyInGauss = new JsonArray();
    JsonArray typeDiffs = new JsonArray();
    List<String> commonCompact = new ArrayList<String>();
    List<String> commonRefCompact = new ArrayList<String>();

    for (Map.Entry<String, ColMeta> e : ora.columns.entrySet()) {
      String k = e.getKey();
      ColMeta oc = e.getValue();
      ColMeta gc = gau.columns.get(k);
      if (gc == null) {
        onlyInOracle.add(oc.toJson());
      } else if (!oc.type.equalsIgnoreCase(gc.type)) {
        JsonObject diffObj = jo("name", oc.name, "oracleType", oc.type, "gaussType", gc.type);
        if (!oc.comment.isEmpty()) {
          diffObj.addProperty("comment", oc.comment);
        } else if (!gc.comment.isEmpty()) {
          diffObj.addProperty("comment", gc.comment);
        }
        typeDiffs.add(diffObj);
      } else {
        String compactStr = oc.name + ":" + oc.type;
        commonCompact.add(compactStr);
        if (sqlTokens.contains(k)) {
          commonRefCompact.add(compactStr);
        }
      }
    }
    for (Map.Entry<String, ColMeta> e : gau.columns.entrySet()) {
      if (!ora.columns.containsKey(e.getKey())) {
        onlyInGauss.add(e.getValue().toJson());
      }
    }

    JsonObject out =
        jo(
            "table",
            table,
            "oracleColCount",
            ora.columns.size(),
            "gaussColCount",
            gau.columns.size(),
            "oraclePk",
            ora.primaryKeys,
            "gaussPk",
            gau.primaryKeys,
            "primaryKeyDiff",
            !upperList(ora.primaryKeys).equals(upperList(gau.primaryKeys)),
            "onlyInOracle",
            onlyInOracle,
            "onlyInGauss",
            onlyInGauss,
            "typeDiffs",
            typeDiffs,
            "commonColCount",
            commonCompact.size());

    if (commonCompact.size() <= COMMON_COL_INLINE_LIMIT) {
      out.add("commonColumns", McpBudgetGuard.G_MCP.toJsonTree(commonCompact));
    } else {
      out.add("referencedCommonColumns", McpBudgetGuard.G_MCP.toJsonTree(commonRefCompact));
      out.addProperty("omittedCommonCols", commonCompact.size() - commonRefCompact.size());
      out.addProperty("note", "宽表已自动折叠未引用相同列；如需全量请传 mode='full'");
    }
    return out;
  }

  /**
   * 分别提取源端与目标端表清单（各自保留显式 Schema），按去 Schema 后的小写表名归并对齐，
   * 消除大小写重复查表及跨库 Schema 错配。
   */
  public static List<TablePair> extractAlignedTables(String oldSql, String newSql) {
    Map<String, String> srcMap = extractTablesByShortName(oldSql);
    Map<String, String> tgtMap = extractTablesByShortName(newSql);
    Set<String> allKeys = new LinkedHashSet<String>(srcMap.keySet());
    allKeys.addAll(tgtMap.keySet());

    List<TablePair> pairs = new ArrayList<TablePair>(allKeys.size());
    for (String key : allKeys) {
      String srcSpec = srcMap.get(key);
      String tgtSpec = tgtMap.get(key);
      String resolvedSrc = srcSpec != null ? srcSpec : key;
      String resolvedTgt = tgtSpec != null ? tgtSpec : key;
      String display;
      if (srcSpec != null && tgtSpec != null) {
        if (srcSpec.equalsIgnoreCase(tgtSpec)) {
          display = srcSpec;
        } else if (!srcSpec.contains(".")) {
          display = srcSpec;
        } else if (!tgtSpec.contains(".")) {
          display = tgtSpec;
        } else {
          display = key;
        }
      } else if (srcSpec != null) {
        display = srcSpec;
      } else {
        display = tgtSpec;
      }
      pairs.add(new TablePair(key, resolvedSrc, resolvedTgt, display));
    }
    return pairs;
  }

  static Map<String, String> extractTablesByShortName(String sql) {
    Map<String, String> map = new LinkedHashMap<String, String>();
    if (sql == null || sql.isEmpty()) {
      return map;
    }
    String stripped = SqlClassifier.stripCommentsAndLiterals(sql);
    Matcher m = TABLE_REF_PATTERN.matcher(stripped);
    while (m.find()) {
      String tbl = m.group(1);
      if (tbl == null || tbl.isEmpty()) {
        continue;
      }
      String key = shortTableKey(tbl);
      if (key.isEmpty()) {
        continue;
      }
      String existing = map.get(key);
      if (existing == null || (!existing.contains(".") && tbl.contains("."))) {
        map.put(key, tbl);
      }
    }
    return map;
  }

  static String shortTableKey(String tableSpec) {
    if (tableSpec == null) {
      return "";
    }
    String t = tableSpec.trim();
    int dot = t.lastIndexOf('.');
    String shortName = dot >= 0 ? t.substring(dot + 1) : t;
    return shortName.toLowerCase(Locale.ROOT);
  }

  public static List<String> extractTables(String oldSql, String newSql) {
    List<TablePair> pairs = extractAlignedTables(oldSql, newSql);
    List<String> out = new ArrayList<String>(pairs.size());
    for (TablePair pair : pairs) {
      out.add(pair.displayName);
    }
    return out;
  }

  public static Set<String> extractUpperIdentifiers(String sql) {
    Set<String> tokens = new LinkedHashSet<String>();
    if (sql == null || sql.isEmpty()) {
      return tokens;
    }
    Matcher m = IDENTIFIER_PATTERN.matcher(sql);
    while (m.find()) {
      tokens.add(m.group(1).toUpperCase(Locale.ROOT));
    }
    return tokens;
  }

  public static String safeSqlKind(String oldSql, String newSql) {
    try {
      String sample = (oldSql != null && !oldSql.trim().isEmpty()) ? oldSql : newSql;
      if (sample == null || sample.trim().isEmpty()) {
        return "";
      }
      String cleaned = sample.replace("<![CDATA[", " ").replace("]]>", " ");
      cleaned = cleaned.replaceAll("(?s)<!--.*?-->", " ");
      cleaned = cleaned.replaceAll("</?[a-zA-Z_][\\w:.-]*(?:\\s[^>]*)?/?>", " ");
      cleaned =
          cleaned
              .replace("&lt;", "<")
              .replace("&gt;", ">")
              .replace("&quot;", "\"")
              .replace("&apos;", "'")
              .replace("&amp;", "&");
      return SqlClassifier.kind(cleaned);
    } catch (Exception e) {
      return "";
    }
  }

  static String formatTypeWithSize(String typeName, int size, int scale) {
    String t = typeName == null ? "" : typeName.trim();
    if (t.isEmpty() || t.contains("(")) {
      return t;
    }
    String upper = t.toUpperCase(Locale.ROOT);
    boolean isNumeric = upper.matches(".*(NUMBER|NUMERIC|DECIMAL).*");
    boolean isChar = upper.matches(".*(CHAR|VARCHAR).*");
    if (isNumeric) {
      if (size > 0 && size < 65535) {
        if (scale > 0) {
          return t + "(" + size + "," + scale + ")";
        }
        return t + "(" + size + ")";
      }
      return t;
    }
    if (isChar && size > 0 && size < 65535) {
      return t + "(" + size + ")";
    }
    return t;
  }

  private static List<String> upperList(List<String> in) {
    List<String> out = new ArrayList<String>(in.size());
    for (String x : in) {
      out.add(x == null ? "" : x.toUpperCase(Locale.ROOT));
    }
    return out;
  }

  private static JsonArray toColJsonArray(Iterable<ColMeta> cols) {
    JsonArray arr = new JsonArray();
    for (ColMeta cm : cols) {
      arr.add(cm.toJson());
    }
    return arr;
  }

  private static final class CachedMeta {
    final TableMeta meta;
    final long expiresAt;
    volatile long lastAccessAt;

    CachedMeta(TableMeta meta, long cachedAt, long expiresAt) {
      this.meta = meta;
      this.expiresAt = expiresAt;
      this.lastAccessAt = cachedAt;
    }
  }

  private static final class TableRequest {
    final String spec;
    final String explicitSchema;
    final String rawTable;
    final String tableLower;
    String resolvedSchemaLower;

    TableRequest(String spec, String explicitSchema, String rawTable) {
      this.spec = spec;
      this.explicitSchema =
          (explicitSchema != null && !explicitSchema.isEmpty()) ? explicitSchema : null;
      this.rawTable = rawTable;
      this.tableLower = rawTable.toLowerCase(Locale.ROOT);
    }
  }

  public static final class TablePair {
    public final String canonicalName;
    public final String sourceSpec;
    public final String targetSpec;
    public final String displayName;

    public TablePair(
        String canonicalName, String sourceSpec, String targetSpec, String displayName) {
      this.canonicalName = canonicalName;
      this.sourceSpec = sourceSpec;
      this.targetSpec = targetSpec;
      this.displayName = displayName;
    }
  }

  public static final class TableMeta {
    public final Map<String, ColMeta> columns = new LinkedHashMap<String, ColMeta>();
    public final List<String> primaryKeys = new ArrayList<String>();
  }

  public static final class ColMeta {
    public final String name;
    public final String type;
    public final String comment;

    public ColMeta(String name, String type, String comment) {
      this.name = name == null ? "" : name;
      this.type = type == null ? "" : type;
      this.comment = comment == null ? "" : comment.trim();
    }

    public JsonObject toJson() {
      JsonObject o = new JsonObject();
      o.addProperty("name", name);
      o.addProperty("type", type);
      if (!comment.isEmpty()) {
        o.addProperty("comment", comment);
      }
      return o;
    }
  }
}
