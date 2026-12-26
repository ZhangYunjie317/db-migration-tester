package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.dbmigration.tester.engine.SqlClassifier;
import com.dbmigration.tester.model.DataSourceEntity;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.PreDestroy;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.UnsupportedStatement;
import net.sf.jsqlparser.statement.merge.Merge;
import net.sf.jsqlparser.statement.select.WithItem;
import net.sf.jsqlparser.util.TablesNamesFinder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class McpMetadataInspector {

  private static final Logger log = LoggerFactory.getLogger(McpMetadataInspector.class);

  private static final int MAX_META_TABLES = 5;
  private static final int MAX_META_COLUMNS = 200;
  private static final int MAX_META_INDEXES = 15;
  private static final int MAX_DEFAULT_LEN = 80;
  private static final int COMMON_COL_INLINE_LIMIT = 60;
  private static final int POOL_CORE_THREADS = 8;
  private static final int POOL_MAX_THREADS = 16;
  private static final int POOL_QUEUE_CAPACITY = 64;
  private static final long FUTURE_GET_TIMEOUT_SEC = 25L;
  private static final long PARTIAL_DEGRADE_GRACE_MS = 1500L;
  private static final long DEFAULT_CACHE_TTL_MS = 5L * 60L * 1000L;
  private static final long NEGATIVE_CACHE_TTL_MS = 30L * 1000L;
  private static final int MIN_CONFIG_TTL_SECONDS = 30;
  private static final int MAX_CONFIG_TTL_SECONDS = 3600;
  private static final int DEFAULT_MAX_CACHE_ENTRIES = 2000;
  private static final int DICT_QUERY_TIMEOUT_SEC = 15;
  private static final int DICT_FETCH_SIZE = 200;
  private static final int MAX_SYNONYM_DEPTH = 2;
  private static final String UNQUALIFIED_GROUP_KEY = "__default__";

  private static final String SAFE_IDENT_PART = "(?:\"[A-Za-z_][\\w$]*\"|[A-Za-z_][\\w$]*)";
  private static final Pattern SAFE_TABLE_PATTERN =
      Pattern.compile("^" + SAFE_IDENT_PART + "(?:\\." + SAFE_IDENT_PART + ")?$");
  private static final Pattern DIRECT_TABLE_REF_PATTERN =
      Pattern.compile(
          "(?i)\\b(?:JOIN|UPDATE|INTO|USING)\\s+(?:ONLY\\s+)?("
              + SAFE_IDENT_PART
              + "(?:\\."
              + SAFE_IDENT_PART
              + ")?)");
  private static final Pattern QUALIFIED_IDENT_AT_START =
      Pattern.compile("^(" + SAFE_IDENT_PART + "(?:\\." + SAFE_IDENT_PART + ")?)");
  private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("\\b([a-zA-Z_][\\w$]*)\\b");
  private static final Pattern FROM_KEYWORD_PATTERN = Pattern.compile("(?i)\\bFROM\\b");
  private static final Pattern WITH_KEYWORD_PATTERN = Pattern.compile("(?i)\\bWITH\\b");
  private static final Pattern FUNC_WITH_FROM_PATTERN =
      Pattern.compile("(?i)\\b(?:EXTRACT|TRIM|SUBSTRING|OVERLAY|POSITION)\\s*\\(");
  private static final Pattern MYBATIS_PARAM_PATTERN = Pattern.compile("[#$]\\{[^}]*\\}");
  private static final Pattern XML_COMMENT_PATTERN = Pattern.compile("(?s)<!--.*?-->");
  private static final Pattern XML_TAG_PATTERN =
      Pattern.compile("</?[a-zA-Z_][\\w:.-]*(?:\\s[^>]*)?/?>");
  private static final Pattern FOREACH_BLOCK_PATTERN =
      Pattern.compile("(?is)<foreach\\b([^>]*)>(.*?)</foreach\\s*>");
  private static final Pattern WHERE_TAG_OPEN_PATTERN = Pattern.compile("(?i)<where\\s*>");
  private static final Pattern SET_TAG_OPEN_PATTERN = Pattern.compile("(?i)<set\\s*>");
  private static final Pattern WHERE_LEADING_LOGIC_PATTERN =
      Pattern.compile("(?i)\\bWHERE\\s+(?:AND|OR)\\b");
  private static final Pattern SET_LEADING_COMMA_PATTERN = Pattern.compile("(?i)\\bSET\\s*,");
  private static final Pattern COMMA_BEFORE_WHERE_PATTERN = Pattern.compile(",\\s*(?=(?i)\\bWHERE\\b)");
  private static final Pattern NUMBER_TYPE_ARGS_PATTERN =
      Pattern.compile("\\(\\s*(\\d+|\\*)\\s*(?:,\\s*(-?\\d+)\\s*)?\\)");
  private static final Pattern CHAR_TYPE_ARGS_PATTERN =
      Pattern.compile("(?i)\\(\\s*(\\d+)\\s*(CHAR|BYTE)?\\s*\\)");
  private static final Pattern TIMESTAMP_PREC_PATTERN =
      Pattern.compile("(?i)TIMESTAMP\\s*\\(\\s*(\\d+)\\s*\\)");

  private static final Set<String> SQL_NON_TABLE_KEYWORDS =
      Collections.unmodifiableSet(
          new HashSet<String>(
              Arrays.asList(
                  "SELECT",
                  "FROM",
                  "WHERE",
                  "JOIN",
                  "INNER",
                  "LEFT",
                  "RIGHT",
                  "FULL",
                  "OUTER",
                  "CROSS",
                  "NATURAL",
                  "ON",
                  "USING",
                  "GROUP",
                  "ORDER",
                  "HAVING",
                  "UNION",
                  "INTERSECT",
                  "EXCEPT",
                  "MINUS",
                  "LIMIT",
                  "OFFSET",
                  "FETCH",
                  "CONNECT",
                  "START",
                  "MODEL",
                  "FOR",
                  "WINDOW",
                  "QUALIFY",
                  "SET",
                  "INTO",
                  "VALUES",
                  "WHEN",
                  "THEN",
                  "ELSE",
                  "END",
                  "AS",
                  "AND",
                  "OR",
                  "NOT",
                  "NULL",
                  "TRUE",
                  "FALSE",
                  "LATERAL",
                  "ONLY",
                  "TABLE",
                  "UNNEST",
                  "RETURNING",
                  "BY",
                  "WITH",
                  "RECURSIVE",
                  "CASE")));

  private static final Set<String> FROM_CLAUSE_STOP_KEYWORDS =
      Collections.unmodifiableSet(
          new HashSet<String>(
              Arrays.asList(
                  "WHERE",
                  "JOIN",
                  "INNER",
                  "LEFT",
                  "RIGHT",
                  "FULL",
                  "CROSS",
                  "NATURAL",
                  "ON",
                  "GROUP",
                  "ORDER",
                  "HAVING",
                  "UNION",
                  "INTERSECT",
                  "EXCEPT",
                  "MINUS",
                  "LIMIT",
                  "OFFSET",
                  "FETCH",
                  "CONNECT",
                  "START",
                  "MODEL",
                  "FOR",
                  "WINDOW",
                  "QUALIFY",
                  "SET",
                  "INTO",
                  "WHEN",
                  "RETURNING",
                  "VALUES")));

  private final JdbcConnectionManager jdbcConnectionManager;
  private volatile long cacheTtlMs;
  private final int maxCacheEntries;
  private final ConcurrentHashMap<String, CachedMeta> metaCache =
      new ConcurrentHashMap<String, CachedMeta>();
  private final ConcurrentHashMap<String, CachedSchema> defaultSchemaCache =
      new ConcurrentHashMap<String, CachedSchema>();
  private final ConcurrentHashMap<String, CachedCompatParams> compatParamsCache =
      new ConcurrentHashMap<String, CachedCompatParams>();
  private final ConcurrentHashMap<String, FutureTask<TableMeta>> inFlight =
      new ConcurrentHashMap<String, FutureTask<TableMeta>>();
  private final AtomicLong globalEpochGen = new AtomicLong(0L);
  private final ConcurrentHashMap<String, Long> localSourceEpochs =
      new ConcurrentHashMap<String, Long>();
  private final ConcurrentHashMap<String, String> lastSeenEpochBySource =
      new ConcurrentHashMap<String, String>();
  private volatile long removedEpochFloor = 0L;
  private static final ThreadLocal<SideCancelContext> ACTIVE_CANCEL_CTX =
      new ThreadLocal<SideCancelContext>();

  private final AtomicLong cacheHits = new AtomicLong(0L);
  private final AtomicLong cacheMisses = new AtomicLong(0L);
  private final ThreadLocal<int[]> callCacheCounters = new ThreadLocal<int[]>();
  private final ThreadLocal<Boolean> lastCallCacheHit = new ThreadLocal<Boolean>();
  private final AtomicBoolean evicting = new AtomicBoolean(false);
  private final ThreadPoolExecutor metaExecutor = createMetaExecutor();

  @Autowired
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
            POOL_CORE_THREADS,
            POOL_MAX_THREADS,
            60L,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<Runnable>(POOL_QUEUE_CAPACITY),
            new ThreadFactory() {
              @Override
              public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "dmt-mcp-meta-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
              }
            },
            new RejectedExecutionHandler() {
              @Override
              public void rejectedExecution(Runnable r, ThreadPoolExecutor executor) {
                throw new RejectedExecutionException("元数据查询队列已满，请降低并发后重试");
              }
            });
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  @PreDestroy
  public void shutdown() {
    metaExecutor.shutdownNow();
  }

  public JsonObject getPoolMetrics() {
    int qSize = metaExecutor.getQueue() == null ? 0 : metaExecutor.getQueue().size();
    return jo(
        "name", "mcp-meta",
        "active", metaExecutor.getActiveCount(),
        "poolSize", metaExecutor.getPoolSize(),
        "maxPoolSize", metaExecutor.getMaximumPoolSize(),
        "queueSize", qSize,
        "queueCapacity", POOL_QUEUE_CAPACITY);
  }

  /**
   * 消费当前线程最近一次 handleGetTableMetadata 调用的缓存命中状态（true=全部命中，false=发生回源，null=未触发查询）。
   */
  public Boolean consumeLastCallCacheHit() {
    Boolean hit = lastCallCacheHit.get();
    lastCallCacheHit.remove();
    return hit;
  }

  private void recordCacheHit(AtomicInteger callHits) {
    cacheHits.incrementAndGet();
    if (callHits != null) {
      callHits.incrementAndGet();
    }
    int[] local = callCacheCounters.get();
    if (local != null && local.length >= 2) {
      local[0]++;
    }
  }

  private void recordCacheMisses(int count, AtomicInteger callMisses) {
    if (count <= 0) {
      return;
    }
    cacheMisses.addAndGet(count);
    if (callMisses != null) {
      callMisses.addAndGet(count);
    }
    int[] local = callCacheCounters.get();
    if (local != null && local.length >= 2) {
      local[1] += count;
    }
  }

  public int getCacheTtlSeconds() {
    return (int) Math.max(1L, cacheTtlMs / 1000L);
  }

  public void setCacheTtlSeconds(int seconds) {
    int clamped = Math.max(MIN_CONFIG_TTL_SECONDS, Math.min(MAX_CONFIG_TTL_SECONDS, seconds));
    this.cacheTtlMs = clamped * 1000L;
  }

  public void evictSource(String sourceId) {
    if (sourceId == null || sourceId.trim().isEmpty()) {
      return;
    }
    String sid = sourceId.trim();
    long nextEpoch = globalEpochGen.incrementAndGet();
    localSourceEpochs.put(sid, Long.valueOf(nextEpoch));
    purgeSourceEntries(sid);
    pruneLocalSourceEpochsIfNeeded();
  }

  public void removeSource(String sourceId) {
    if (sourceId == null || sourceId.trim().isEmpty()) {
      return;
    }
    String sid = sourceId.trim();
    // Bump monotonically without resetting to 0 so re-creating the same sourceId never collides
    long nextEpoch = globalEpochGen.incrementAndGet();
    localSourceEpochs.put(sid, Long.valueOf(nextEpoch));
    purgeSourceEntries(sid);
    pruneLocalSourceEpochsIfNeeded();
  }

  public long getLocalSourceEpoch(String sourceId) {
    if (sourceId == null || sourceId.trim().isEmpty()) {
      return 0L;
    }
    String sid = sourceId.trim();
    Long epoch = localSourceEpochs.get(sid);
    if (epoch != null) {
      return epoch.longValue();
    }
    return removedEpochFloor;
  }

  private void purgeSourceEntries(String sourceId) {
    String prefix = sourceId + "|";
    lastSeenEpochBySource.remove(sourceId);
    for (Iterator<Map.Entry<String, CachedMeta>> it = metaCache.entrySet().iterator();
        it.hasNext(); ) {
      if (it.next().getKey().startsWith(prefix)) {
        it.remove();
      }
    }
    for (Iterator<Map.Entry<String, CachedSchema>> it = defaultSchemaCache.entrySet().iterator();
        it.hasNext(); ) {
      if (it.next().getKey().startsWith(prefix)) {
        it.remove();
      }
    }
    for (Iterator<Map.Entry<String, CachedCompatParams>> it =
            compatParamsCache.entrySet().iterator();
        it.hasNext(); ) {
      if (it.next().getKey().startsWith(prefix)) {
        it.remove();
      }
    }
  }

  private void purgeStaleEpochEntriesForSource(String sourceId, String activeEpochKey) {
    String sourcePrefix = sourceId + "|";
    String activeExact = sourcePrefix + activeEpochKey;
    String activePrefix = activeExact + "|";
    for (Iterator<Map.Entry<String, CachedMeta>> it = metaCache.entrySet().iterator();
        it.hasNext(); ) {
      String k = it.next().getKey();
      if (k.startsWith(sourcePrefix) && !k.startsWith(activePrefix)) {
        it.remove();
      }
    }
    for (Iterator<Map.Entry<String, CachedSchema>> it = defaultSchemaCache.entrySet().iterator();
        it.hasNext(); ) {
      String k = it.next().getKey();
      if (k.startsWith(sourcePrefix) && !k.equals(activeExact)) {
        it.remove();
      }
    }
    for (Iterator<Map.Entry<String, CachedCompatParams>> it =
            compatParamsCache.entrySet().iterator();
        it.hasNext(); ) {
      String k = it.next().getKey();
      if (k.startsWith(sourcePrefix) && !k.equals(activeExact)) {
        it.remove();
      }
    }
  }

  private void trackAndPurgeEpochChange(String sourceId, String currentEpochKey) {
    String prev = lastSeenEpochBySource.put(sourceId, currentEpochKey);
    if (prev != null && !prev.equals(currentEpochKey)) {
      purgeStaleEpochEntriesForSource(sourceId, currentEpochKey);
    }
  }

  private boolean isStaleEpochKey(String cacheKey) {
    int firstBar = cacheKey.indexOf('|');
    if (firstBar <= 0) {
      return false;
    }
    int secondBar = cacheKey.indexOf('|', firstBar + 1);
    if (secondBar <= firstBar + 1) {
      return false;
    }
    String sourceId = cacheKey.substring(0, firstBar);
    String embeddedEpoch = cacheKey.substring(firstBar + 1, secondBar);
    return !embeddedEpoch.equals(effectiveEpochKey(sourceId));
  }

  private void purgeExpiredAndStaleMetaEntries(long now) {
    for (Iterator<Map.Entry<String, CachedMeta>> it = metaCache.entrySet().iterator();
        it.hasNext(); ) {
      Map.Entry<String, CachedMeta> entry = it.next();
      CachedMeta cm = entry.getValue();
      if (cm == null || isMetaExpired(cm, now) || isStaleEpochKey(entry.getKey())) {
        metaCache.remove(entry.getKey(), cm);
      }
    }
  }

  private boolean isMetaExpired(CachedMeta entry, long now) {
    long dynamicTtl =
        entry.negative ? Math.min(NEGATIVE_CACHE_TTL_MS, this.cacheTtlMs) : this.cacheTtlMs;
    long effectiveTtl = Math.min(entry.ttlAtPutMs, dynamicTtl);
    return now - entry.cachedAt >= Math.max(1L, effectiveTtl);
  }

  private void pruneLocalSourceEpochsIfNeeded() {
    if (localSourceEpochs.size() > 4096) {
      removedEpochFloor = globalEpochGen.incrementAndGet();
      localSourceEpochs.clear();
    }
  }

  public void clearCache() {
    metaCache.clear();
    defaultSchemaCache.clear();
    compatParamsCache.clear();
    lastSeenEpochBySource.clear();
  }

  public void clearCacheAndResetStats() {
    clearCache();
    cacheHits.set(0L);
    cacheMisses.set(0L);
  }

  public JsonObject cacheStats() {
    purgeExpiredAndStaleMetaEntries(System.currentTimeMillis());
    long hits = cacheHits.get();
    long misses = cacheMisses.get();
    long total = hits + misses;
    double hitRate = total == 0L ? 0.0 : Math.round((hits * 10000.0) / total) / 10000.0;
    long ttlSeconds = Math.max(1L, cacheTtlMs / 1000L);
    int negativeCount = 0;
    for (CachedMeta cm : metaCache.values()) {
      if (cm != null && cm.negative) {
        negativeCount++;
      }
    }
    return jo(
        "size",
        metaCache.size(),
        "negativeEntries",
        negativeCount,
        "hits",
        hits,
        "misses",
        misses,
        "hitRate",
        hitRate,
        "ttlSeconds",
        ttlSeconds);
  }

  /**
   * 查询单张表主键列列表（供 run_dml_rollback 自动推断主键）。
   * 复用缓存、Single-Flight、同义词与多 Schema search_path 解析。
   */
  public List<String> getPrimaryKeys(DataSourceEntity source, String tableName) {
    if (source == null || source.getId() == null) {
      return Collections.emptyList();
    }
    return getPrimaryKeys(source.getId(), tableName);
  }

  public List<String> getPrimaryKeys(String sourceId, String tableName) {
    if (sourceId == null
        || sourceId.trim().isEmpty()
        || tableName == null
        || tableName.trim().isEmpty()) {
      return Collections.emptyList();
    }
    String tbl = tableName.trim();
    if (!SAFE_TABLE_PATTERN.matcher(tbl).matches()) {
      return Collections.emptyList();
    }
    try {
      Map<String, TableMeta> map =
          loadSideTables(sourceId.trim(), Collections.singletonList(tbl), false);
      TableMeta meta = map.get(tbl);
      if (meta == null || meta.primaryKeys.isEmpty()) {
        return Collections.emptyList();
      }
      return new ArrayList<String>(meta.primaryKeys);
    } catch (Exception e) {
      log.debug("getPrimaryKeys failed for source={} table={}: {}", sourceId, tbl, e.getMessage());
      return Collections.emptyList();
    }
  }

  /**
   * 只读探查数据库兼容性关键参数（Oracle NLS_* 或 GaussDB/openGauss sql_compatibility/search_path 等），带缓存。
   */
  public JsonObject inspectCompatParams(DataSourceEntity source) {
    if (source == null || source.getId() == null || source.getId().trim().isEmpty()) {
      return jo("ok", false, "error", "数据源为空");
    }
    return inspectCompatParams(source.getId().trim());
  }

  public JsonObject inspectCompatParams(String sourceId) {
    if (sourceId == null || sourceId.trim().isEmpty()) {
      return jo("ok", false, "error", "缺少 sourceId");
    }
    String sid = sourceId.trim();
    String epochKey = effectiveEpochKey(sid);
    trackAndPurgeEpochChange(sid, epochKey);
    String cacheKey = sid + "|" + epochKey;
    long now = System.currentTimeMillis();
    CachedCompatParams cached = compatParamsCache.get(cacheKey);
    if (cached != null) {
      if (now - cached.cachedAt < this.cacheTtlMs) {
        JsonObject copy = cached.payload.deepCopy();
        copy.addProperty("cached", true);
        return copy;
      }
      compatParamsCache.remove(cacheKey, cached);
    }

    JsonObject out = new JsonObject();
    out.addProperty("ok", true);
    out.addProperty("sourceId", sid);
    JsonObject params = new JsonObject();
    JsonArray hints = new JsonArray();

    try (Connection con = jdbcConnectionManager.connect(sid)) {
      DatabaseMetaData md = con.getMetaData();
      String productName = md.getDatabaseProductName() == null ? "" : md.getDatabaseProductName();
      String productVersion =
          md.getDatabaseProductVersion() == null ? "" : md.getDatabaseProductVersion();
      String productLower = productName.toLowerCase(Locale.ROOT);
      String currentSchema = safeGetSchema(con, productLower);

      out.addProperty("productName", productName);
      out.addProperty("productVersion", productVersion);
      if (!currentSchema.isEmpty()) {
        out.addProperty("currentSchema", currentSchema);
      }

      if (productLower.contains("oracle")) {
        out.addProperty("dialect", "oracle");
        queryOracleCompatParams(con, params, hints, out);
      } else if (productLower.contains("gauss") || productLower.contains("postgre")) {
        out.addProperty("dialect", productLower.contains("gauss") ? "gaussdb" : "postgresql");
        queryPostgresOrGaussCompatParams(con, params, hints, out);
      } else if (productLower.contains("h2")) {
        out.addProperty("dialect", "h2");
      } else {
        out.addProperty("dialect", "other");
      }

      out.add("params", params);
      if (hints.size() > 0) {
        out.add("hints", hints);
      }

      if (compatParamsCache.size() > 500) {
        compatParamsCache.clear();
      }
      compatParamsCache.put(cacheKey, new CachedCompatParams(out.deepCopy(), now));
      out.addProperty("cached", false);
      return out;
    } catch (Exception e) {
      String rawErr = e.getMessage() == null ? e.toString() : e.getMessage();
      return jo("ok", false, "sourceId", sid, "error", McpSanitizer.sanitizeError(rawErr));
    }
  }

  private static void queryOracleCompatParams(
      Connection con, JsonObject params, JsonArray hints, JsonObject out) {
    Map<String, String> values = new LinkedHashMap<String, String>();
    // 1. Database-level NLS parameters (for NLS_CHARACTERSET and fallback values)
    String dbSql =
        "SELECT PARAMETER, VALUE FROM NLS_DATABASE_PARAMETERS "
            + "WHERE PARAMETER IN ('NLS_CHARACTERSET', 'NLS_NCHAR_CHARACTERSET', "
            + "'NLS_LENGTH_SEMANTICS', 'NLS_DATE_FORMAT')";
    try (PreparedStatement ps = con.prepareStatement(dbSql)) {
      applyDictStatementOptions(ps);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String k = rs.getString(1);
          String v = rs.getString(2);
          if (k != null && v != null) {
            values.put(k.trim(), v.trim());
          }
        }
      }
    } catch (Exception e) {
      log.debug("Oracle NLS_DATABASE_PARAMETERS query skipped: {}", e.getMessage());
    }
    // 2. Session-level NLS parameters override database defaults
    String sessSql =
        "SELECT PARAMETER, VALUE FROM NLS_SESSION_PARAMETERS "
            + "WHERE PARAMETER IN ('NLS_DATE_FORMAT', 'NLS_TIMESTAMP_FORMAT', "
            + "'NLS_LENGTH_SEMANTICS', 'NLS_SORT', 'NLS_COMP')";
    try (PreparedStatement ps = con.prepareStatement(sessSql)) {
      applyDictStatementOptions(ps);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String k = rs.getString(1);
          String v = rs.getString(2);
          if (k != null && v != null) {
            values.put(k.trim(), v.trim());
          }
        }
      }
    } catch (Exception e) {
      log.debug("Oracle NLS_SESSION_PARAMETERS query skipped: {}", e.getMessage());
    }
    // 3. Current schema via SYS_CONTEXT
    try (PreparedStatement ps =
        con.prepareStatement("SELECT SYS_CONTEXT('USERENV','CURRENT_SCHEMA') FROM DUAL")) {
      applyDictStatementOptions(ps);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          String cs = rs.getString(1);
          if (cs != null && !cs.trim().isEmpty()) {
            out.addProperty("currentSchema", cs.trim());
          }
        }
      }
    } catch (Exception ignored) {
    }

    for (Map.Entry<String, String> e : values.entrySet()) {
      params.addProperty(e.getKey(), e.getValue());
    }
    if ("CHAR".equalsIgnoreCase(values.get("NLS_LENGTH_SEMANTICS"))) {
      hints.add("Oracle 会话/库级 NLS_LENGTH_SEMANTICS=CHAR，迁移至 GaussDB 需关注多字节字符长度截断风险");
    }
  }

  private static void queryPostgresOrGaussCompatParams(
      Connection con, JsonObject params, JsonArray hints, JsonObject out) {
    Map<String, String> values = new LinkedHashMap<String, String>();
    String settingsSql =
        "SELECT name, setting FROM pg_catalog.pg_settings "
            + "WHERE name IN ('sql_compatibility', 'behavior_compat_options', 'search_path', "
            + "'standard_conforming_strings', 'DateStyle', 'TimeZone', 'server_encoding')";
    try (PreparedStatement ps = con.prepareStatement(settingsSql)) {
      applyDictStatementOptions(ps);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String k = rs.getString(1);
          String v = rs.getString(2);
          if (k != null && v != null) {
            values.put(k.trim(), v.trim());
          }
        }
      }
    } catch (Exception e) {
      log.debug("PG/Gauss pg_settings query skipped: {}", e.getMessage());
    }

    try (PreparedStatement ps =
        con.prepareStatement(
            "SELECT current_schema(), array_to_string(current_schemas(false), ',')")) {
      applyDictStatementOptions(ps);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          String cs = rs.getString(1);
          String sp = rs.getString(2);
          if (cs != null && !cs.trim().isEmpty()) {
            out.addProperty("currentSchema", cs.trim());
          }
          if (sp != null && !sp.trim().isEmpty()) {
            out.addProperty("resolvedSearchPath", sp.trim());
          }
        }
      }
    } catch (Exception ignored) {
    }

    for (Map.Entry<String, String> e : values.entrySet()) {
      params.addProperty(e.getKey(), e.getValue());
    }
    String compat = values.get("sql_compatibility");
    if (compat != null && !compat.isEmpty()) {
      out.addProperty("dialect", "gaussdb");
      if (!"A".equalsIgnoreCase(compat) && !"ORA".equalsIgnoreCase(compat)) {
        hints.add("GaussDB/openGauss sql_compatibility=" + compat + "（非 A/Oracle 兼容模式），空串/DATE/函数语义可能存在差异");
      }
    }
    if ("off".equalsIgnoreCase(values.get("standard_conforming_strings"))) {
      hints.add("standard_conforming_strings=off，反斜杠转义行为不同于标准 SQL");
    }
  }

  public JsonObject inspectTables(
      DataSourceEntity source,
      DataSourceEntity target,
      List<String> tables,
      String mode,
      boolean refresh)
      throws Exception {
    boolean defaultComments = "full".equalsIgnoreCase(mode == null ? "" : mode.trim());
    return inspectTables(source, target, tables, mode, refresh, defaultComments, true);
  }

  public JsonObject inspectTables(
      DataSourceEntity source,
      DataSourceEntity target,
      List<String> tables,
      String mode,
      boolean refresh,
      boolean includeComments,
      boolean onlyIncompatible)
      throws Exception {
    String sourceId = source == null || source.getId() == null ? "" : source.getId().trim();
    String targetId = target == null || target.getId() == null ? "" : target.getId().trim();
    return inspectTables(
        sourceId, targetId, tables, mode, refresh, includeComments, onlyIncompatible);
  }

  public JsonObject inspectTables(
      String sourceId,
      String targetId,
      List<String> tables,
      String mode,
      boolean refresh)
      throws Exception {
    boolean defaultComments = "full".equalsIgnoreCase(mode == null ? "" : mode.trim());
    return inspectTables(sourceId, targetId, tables, mode, refresh, defaultComments, true);
  }

  public JsonObject inspectTables(
      String sourceId,
      String targetId,
      List<String> tables,
      String mode,
      boolean refresh,
      boolean includeComments,
      boolean onlyIncompatible)
      throws Exception {
    JsonObject query = new JsonObject();
    if (sourceId != null && !sourceId.trim().isEmpty()) {
      query.addProperty("sourceId", sourceId.trim());
    }
    if (targetId != null && !targetId.trim().isEmpty()) {
      query.addProperty("targetId", targetId.trim());
    }
    if (tables != null) {
      JsonArray tblArr = new JsonArray();
      for (String t : tables) {
        if (t != null && !t.trim().isEmpty()) {
          tblArr.add(t.trim());
        }
      }
      query.add("tables", tblArr);
    }
    if (mode != null && !mode.trim().isEmpty()) {
      query.addProperty("mode", mode.trim());
    }
    query.addProperty("refresh", refresh);
    query.addProperty("includeComments", includeComments);
    query.addProperty("onlyIncompatible", onlyIncompatible);
    return handleGetTableMetadata(null, query);
  }

  public JsonObject handleGetTableMetadata(JsonObject c, JsonObject q) throws Exception {
    lastCallCacheHit.remove();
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

    boolean allowExtraTables = b(query, "allowExtraTables");
    if (rawRequested.isEmpty()) {
      for (int i = 0; i < alignedAll.size() && i < MAX_META_TABLES; i++) {
        requestedPairs.add(alignedAll.get(i));
      }
    } else {
      for (String tbl : rawRequested) {
        require(isSafeTableIdentifier(tbl), "表名格式非法: " + tbl);
        String key = shortTableKey(tbl);
        if (hasCaseSql) {
          TablePair matched = alignedByKey.get(key);
          boolean referenced =
              matched != null
                  || Pattern.compile(
                          "(?i)\\b(?:FROM|JOIN|UPDATE|INTO|USING)\\s+(?:"
                              + SAFE_IDENT_PART
                              + "\\.)?\"?"
                              + Pattern.quote(key)
                              + "\"?(?![\\w$])")
                      .matcher(combinedSql)
                      .find();
          if (referenced) {
            if (!addedKeys.add(key)) {
              continue;
            }
            requestedPairs.add(resolveRequestedPair(tbl, key, matched));
          } else {
            require(allowExtraTables, "仅支持查询当前用例关联表: " + tbl);
            TableRequest parsed = parseTableRequest(tbl);
            String dedupKey = parsed.schemaCachePart() + "." + parsed.tableCachePart();
            if (!addedKeys.add(dedupKey)) {
              continue;
            }
            requestedPairs.add(new TablePair(key, tbl, tbl, tbl));
          }
        } else {
          TableRequest parsed = parseTableRequest(tbl);
          String dedupKey = parsed.schemaCachePart() + "." + parsed.tableCachePart();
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

    final boolean includeComments =
        query.has("includeComments") && !query.get("includeComments").isJsonNull()
            ? b(query, "includeComments")
            : "full".equals(mode);
    final boolean onlyIncompatible =
        query.has("onlyIncompatible") && !query.get("onlyIncompatible").isJsonNull()
            ? b(query, "onlyIncompatible")
            : true;

    final boolean refresh = b(query, "refresh");
    final List<String> srcSpecs = new ArrayList<String>(requestedPairs.size());
    final List<String> tgtSpecs = new ArrayList<String>(requestedPairs.size());
    for (TablePair pair : requestedPairs) {
      srcSpecs.add(pair.sourceSpec);
      tgtSpecs.add(pair.targetSpec);
    }

    final String finalSourceId = sourceId;
    final String finalTargetId = targetId;
    final boolean dualSide = !finalSourceId.isEmpty() && !finalTargetId.isEmpty();

    final AtomicInteger callHits = new AtomicInteger(0);
    final AtomicInteger callMisses = new AtomicInteger(0);
    final SideCancelContext srcCancelCtx = new SideCancelContext();
    final SideCancelContext tgtCancelCtx = new SideCancelContext();

    final BlockingQueue<SideLoadOutcome> completedSides =
        new LinkedBlockingQueue<SideLoadOutcome>(2);
    int pendingSides = 0;
    Future<?> srcFuture = null;
    Future<?> tgtFuture = null;
    try {
      if (!finalSourceId.isEmpty()) {
        pendingSides++;
        srcFuture =
            metaExecutor.submit(
                new Runnable() {
                  @Override
                  public void run() {
                    ACTIVE_CANCEL_CTX.set(srcCancelCtx);
                    try {
                      completedSides.offer(
                          new SideLoadOutcome(
                              true,
                              loadSideTables(
                                  finalSourceId,
                                  srcSpecs,
                                  refresh,
                                  includeComments,
                                  callHits,
                                  callMisses),
                              null));
                    } catch (Throwable t) {
                      completedSides.offer(new SideLoadOutcome(true, null, t));
                    } finally {
                      ACTIVE_CANCEL_CTX.remove();
                    }
                  }
                });
      }
      if (!finalTargetId.isEmpty()) {
        pendingSides++;
        tgtFuture =
            metaExecutor.submit(
                new Runnable() {
                  @Override
                  public void run() {
                    ACTIVE_CANCEL_CTX.set(tgtCancelCtx);
                    try {
                      completedSides.offer(
                          new SideLoadOutcome(
                              false,
                              loadSideTables(
                                  finalTargetId,
                                  tgtSpecs,
                                  refresh,
                                  includeComments,
                                  callHits,
                                  callMisses),
                              null));
                    } catch (Throwable t) {
                      completedSides.offer(new SideLoadOutcome(false, null, t));
                    } finally {
                      ACTIVE_CANCEL_CTX.remove();
                    }
                  }
                });
      }
    } catch (RuntimeException submitEx) {
      if (srcFuture != null) {
        srcCancelCtx.cancelAndPoison();
        srcFuture.cancel(true);
      }
      if (tgtFuture != null) {
        tgtCancelCtx.cancelAndPoison();
        tgtFuture.cancel(true);
      }
      throw submitEx;
    }

    long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(FUTURE_GET_TIMEOUT_SEC);
    long siblingGraceDeadlineNanos = 0L;
    Map<String, TableMeta> srcMap = Collections.emptyMap();
    Map<String, TableMeta> tgtMap = Collections.emptyMap();
    Throwable srcErr = null;
    Throwable tgtErr = null;
    boolean srcDone = finalSourceId.isEmpty();
    boolean tgtDone = finalTargetId.isEmpty();

    for (int received = 0; received < pendingSides; received++) {
      long effectiveDeadline =
          siblingGraceDeadlineNanos > 0L
              ? Math.min(deadlineNanos, siblingGraceDeadlineNanos)
              : deadlineNanos;
      long remainMs = TimeUnit.NANOSECONDS.toMillis(effectiveDeadline - System.nanoTime());
      SideLoadOutcome outcome = null;
      if (remainMs > 0L) {
        try {
          outcome = completedSides.poll(remainMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
          if (srcFuture != null && !srcDone) {
            srcCancelCtx.cancelAndPoison();
            srcFuture.cancel(true);
          }
          if (tgtFuture != null && !tgtDone) {
            tgtCancelCtx.cancelAndPoison();
            tgtFuture.cancel(true);
          }
          Thread.currentThread().interrupt();
          if (!srcDone) {
            srcErr = ie;
          }
          if (!tgtDone) {
            tgtErr = ie;
          }
          break;
        }
      }
      if (outcome == null) {
        if (srcFuture != null && !srcDone) {
          srcCancelCtx.cancelAndPoison();
          srcFuture.cancel(true);
          srcErr = new RuntimeException("源库元数据查询超时（超过 " + FUTURE_GET_TIMEOUT_SEC + " 秒）");
        }
        if (tgtFuture != null && !tgtDone) {
          tgtCancelCtx.cancelAndPoison();
          tgtFuture.cancel(true);
          tgtErr = new RuntimeException("目标库元数据查询超时（超过 " + FUTURE_GET_TIMEOUT_SEC + " 秒）");
        }
        break;
      }
      if (outcome.isSource) {
        srcDone = true;
        if (outcome.error != null) {
          srcErr = outcome.error;
        } else if (outcome.tables != null) {
          srcMap = outcome.tables;
        }
      } else {
        tgtDone = true;
        if (outcome.error != null) {
          tgtErr = outcome.error;
        } else if (outcome.tables != null) {
          tgtMap = outcome.tables;
        }
      }
      // If one side failed while the other is still running in dual-side mode, grant a short grace window
      // so healthy peers complete cleanly for partial degradation while hung peers still fail fast.
      if (dualSide && (srcErr != null || tgtErr != null) && !(srcDone && tgtDone)) {
        siblingGraceDeadlineNanos =
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PARTIAL_DEGRADE_GRACE_MS);
      }
    }

    int totalCallHits = callHits.get();
    int totalCallMisses = callMisses.get();
    if (totalCallHits > 0 && totalCallMisses == 0) {
      lastCallCacheHit.set(Boolean.TRUE);
    } else if (totalCallMisses > 0) {
      lastCallCacheHit.set(Boolean.FALSE);
    }

    boolean partialMetadata = false;
    String oracleError = null;
    String gaussError = null;

    if (srcErr != null || tgtErr != null) {
      if (dualSide && (srcErr == null || tgtErr == null)) {
        partialMetadata = true;
        if (srcErr != null) {
          oracleError = sanitizeThrowableMessage(srcErr);
        }
        if (tgtErr != null) {
          gaussError = sanitizeThrowableMessage(tgtErr);
        }
      } else if (srcErr != null && tgtErr != null) {
        throw new RuntimeException(
            "源库元数据查询失败: " + srcErr.getMessage() + " | 目标库元数据查询失败: " + tgtErr.getMessage(),
            srcErr);
      } else {
        Throwable single = srcErr != null ? srcErr : tgtErr;
        if (single instanceof Exception) {
          throw (Exception) single;
        }
        if (single instanceof Error) {
          throw (Error) single;
        }
        throw new RuntimeException(single);
      }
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
      JsonObject formatted =
          formatTableMeta(
              pair.displayName,
              oraMeta,
              gauMeta,
              mode,
              sqlTokens,
              includeComments,
              onlyIncompatible);
      if (!pair.sourceSpec.equalsIgnoreCase(pair.targetSpec)) {
        formatted.addProperty("sourceTable", pair.sourceSpec);
        formatted.addProperty("targetTable", pair.targetSpec);
      }
      tableResults.add(formatted);
    }

    JsonObject out;
    if (requestedPairs.size() == 1 && !query.has("tables")) {
      out = tableResults.get(0).getAsJsonObject();
      out.addProperty("mode", mode);
    } else {
      out = jo("mode", mode, "tables", tableResults);
    }
    if (partialMetadata) {
      out.addProperty("partialMetadata", true);
      if (oracleError != null) {
        out.addProperty("oracleError", oracleError);
      }
      if (gaussError != null) {
        out.addProperty("gaussError", gaussError);
      }
    }
    return out;
  }

  private static String sanitizeThrowableMessage(Throwable t) {
    if (t == null) {
      return "未知元数据查询错误";
    }
    String raw = t.getMessage() != null && !t.getMessage().trim().isEmpty()
        ? t.getMessage()
        : t.toString();
    String sanitized = McpSanitizer.sanitizeError(raw);
    return sanitized.isEmpty() ? "元数据查询失败" : sanitized;
  }

  private String effectiveEpochKey(String sourceId) {
    long mgrEpoch = jdbcConnectionManager.getSourceEpoch(sourceId);
    long localEpoch = getLocalSourceEpoch(sourceId);
    if (localEpoch == 0L) {
      return String.valueOf(mgrEpoch);
    }
    return mgrEpoch + ":" + localEpoch;
  }

  private String getCachedDefaultSchema(String schemaEpochKey) {
    CachedSchema entry = defaultSchemaCache.get(schemaEpochKey);
    if (entry == null) {
      return null;
    }
    if (System.currentTimeMillis() - entry.cachedAt >= this.cacheTtlMs) {
      defaultSchemaCache.remove(schemaEpochKey, entry);
      return null;
    }
    return entry.schemaLower;
  }

  private void putCachedDefaultSchema(String schemaEpochKey, String schemaLower) {
    if (defaultSchemaCache.size() > 500) {
      defaultSchemaCache.clear();
    }
    defaultSchemaCache.put(
        schemaEpochKey,
        new CachedSchema(schemaLower == null ? "" : schemaLower, System.currentTimeMillis()));
  }

  private Map<String, TableMeta> loadSideTables(
      String sourceId, List<String> tableSpecs, boolean refresh) throws Exception {
    return loadSideTables(sourceId, tableSpecs, refresh, false, null, null);
  }

  private Map<String, TableMeta> loadSideTables(
      String sourceId,
      List<String> tableSpecs,
      boolean refresh,
      boolean includeComments,
      AtomicInteger callHits,
      AtomicInteger callMisses)
      throws Exception {
    String epochKey = effectiveEpochKey(sourceId);
    trackAndPurgeEpochChange(sourceId, epochKey);
    String schemaEpochKey = sourceId + "|" + epochKey;
    Map<String, TableMeta> results = new LinkedHashMap<String, TableMeta>();

    List<TableRequest> uniqueRequests = new ArrayList<TableRequest>();
    Set<String> seenSpecs = new LinkedHashSet<String>();
    for (String spec : tableSpecs) {
      if (spec != null && seenSpecs.add(spec)) {
        uniqueRequests.add(parseTableRequest(spec));
      }
    }

    String cachedDefaultSchema = refresh ? null : getCachedDefaultSchema(schemaEpochKey);
    List<TableRequest> needLoad = new ArrayList<TableRequest>();

    for (TableRequest req : uniqueRequests) {
      if (!refresh) {
        String resolvedSchemaPart =
            req.explicitSchema != null ? req.schemaCachePart() : cachedDefaultSchema;
        if (resolvedSchemaPart != null) {
          req.resolvedSchemaKey = resolvedSchemaPart;
          String cacheKey =
              buildCacheKeyWithEpoch(sourceId, epochKey, resolvedSchemaPart, req.tableCachePart());
          TableMeta hit = getCachedMeta(cacheKey, includeComments);
          if (hit != null) {
            recordCacheHit(callHits);
            results.put(req.spec, hit);
            continue;
          }
        }
      }
      needLoad.add(req);
    }

    if (needLoad.isEmpty()) {
      return results;
    }

    // Single-Flight registration: claim uncontested keys as leader, join already-running flights
    Map<TableRequest, OwnedFlight> ownedFlights = new LinkedHashMap<TableRequest, OwnedFlight>();
    Map<TableRequest, FutureTask<TableMeta>> joinedFlights =
        new LinkedHashMap<TableRequest, FutureTask<TableMeta>>();

    for (TableRequest req : needLoad) {
      String scopeForFlight =
          req.explicitSchema != null
              ? req.schemaCachePart()
              : (cachedDefaultSchema != null ? cachedDefaultSchema : UNQUALIFIED_GROUP_KEY);
      String flightKey =
          buildFlightKey(
              sourceId, epochKey, scopeForFlight, req.tableCachePart(), refresh, includeComments);

      SingleFlightTask newTask = new SingleFlightTask();
      FutureTask<TableMeta> existing = inFlight.putIfAbsent(flightKey, newTask);
      if (existing == null) {
        ownedFlights.put(req, new OwnedFlight(flightKey, newTask));
      } else {
        joinedFlights.put(req, existing);
      }
    }

    // Execute owned flights FIRST and complete all owned FutureTasks BEFORE waiting on joinedFlights
    // (guarantees zero deadlock even if concurrent callers request overlapping tables in opposite orders)
    if (!ownedFlights.isEmpty()) {
      executeOwnedFlights(
          sourceId,
          epochKey,
          schemaEpochKey,
          refresh,
          includeComments,
          callHits,
          callMisses,
          ownedFlights,
          results);
    }

    // Wait on joined Single-Flight tasks
    if (!joinedFlights.isEmpty()) {
      long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(FUTURE_GET_TIMEOUT_SEC);
      for (Map.Entry<TableRequest, FutureTask<TableMeta>> entry : joinedFlights.entrySet()) {
        TableRequest req = entry.getKey();
        FutureTask<TableMeta> task = entry.getValue();
        try {
          long remainMs =
              Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
          TableMeta meta = task.get(remainMs, TimeUnit.MILLISECONDS);
          if (meta == null) {
            meta = new TableMeta();
          }
          recordCacheHit(callHits);
          results.put(req.spec, meta);
        } catch (TimeoutException te) {
          throw new RuntimeException(
              "等待并发元数据加载超时（表: " + req.spec + "，超过 " + FUTURE_GET_TIMEOUT_SEC + " 秒）", te);
        } catch (ExecutionException ee) {
          Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
          if (cause instanceof Exception) {
            throw (Exception) cause;
          }
          if (cause instanceof Error) {
            throw (Error) cause;
          }
          throw new RuntimeException(cause);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          throw ie;
        }
      }
    }

    return results;
  }

  private void executeOwnedFlights(
      String sourceId,
      String epochKey,
      String schemaEpochKey,
      boolean refresh,
      boolean includeComments,
      AtomicInteger callHits,
      AtomicInteger callMisses,
      Map<TableRequest, OwnedFlight> ownedFlights,
      Map<String, TableMeta> results)
      throws Exception {
    List<TableRequest> toQuery = new ArrayList<TableRequest>();
    try {
      // Double-check cache after claiming leadership in case a previous leader just finished
      if (!refresh) {
        String latestDefault = getCachedDefaultSchema(schemaEpochKey);
        for (Map.Entry<TableRequest, OwnedFlight> e : ownedFlights.entrySet()) {
          TableRequest req = e.getKey();
          OwnedFlight flight = e.getValue();
          String schemaPart = req.explicitSchema != null ? req.schemaCachePart() : latestDefault;
          if (schemaPart != null) {
            req.resolvedSchemaKey = schemaPart;
            String cacheKey =
                buildCacheKeyWithEpoch(sourceId, epochKey, schemaPart, req.tableCachePart());
            TableMeta hit = getCachedMeta(cacheKey, includeComments);
            if (hit != null) {
              recordCacheHit(callHits);
              results.put(req.spec, hit);
              completeOwnedFlight(flight, hit);
              continue;
            }
          }
          toQuery.add(req);
        }
      } else {
        toQuery.addAll(ownedFlights.keySet());
      }

      if (toQuery.isEmpty()) {
        return;
      }

      SideCancelContext cancelCtx = ACTIVE_CANCEL_CTX.get();
      try (Connection con = jdbcConnectionManager.connect(sourceId)) {
        if (cancelCtx != null) {
          cancelCtx.setConnection(con);
          if (cancelCtx.isCancelled() || Thread.currentThread().isInterrupted()) {
            JdbcConnectionManager.markPoisoned(con);
            throw new InterruptedException("元数据查询已取消");
          }
        }
        try {
          DatabaseMetaData md = con.getMetaData();
          String product =
              md.getDatabaseProductName() == null
                  ? ""
                  : md.getDatabaseProductName().toLowerCase(Locale.ROOT);

          List<TableRequest> unresolved = new ArrayList<TableRequest>();
          List<TableRequest> misses = new ArrayList<TableRequest>();
          for (TableRequest req : toQuery) {
            if (req.explicitSchema == null) {
              unresolved.add(req);
            } else {
              req.resolvedSchemaKey = req.schemaCachePart();
              misses.add(req);
            }
          }

          String defaultSchemaLower = "";
          if (!unresolved.isEmpty()) {
            String defaultSchema = safeGetSchema(con, product);
            defaultSchemaLower = defaultSchema.toLowerCase(Locale.ROOT);
            // Alias unresolved flights under resolved defaultSchema BEFORE publishing defaultSchemaCache
            // so concurrent callers after cold-start schema discovery join the exact same in-flight query.
            for (TableRequest req : unresolved) {
              OwnedFlight flight = ownedFlights.get(req);
              if (flight != null) {
                String resolvedFlightKey =
                    buildFlightKey(
                        sourceId,
                        epochKey,
                        defaultSchemaLower,
                        req.tableCachePart(),
                        refresh,
                        includeComments);
                if (!resolvedFlightKey.equals(flight.key)
                    && inFlight.putIfAbsent(resolvedFlightKey, flight.task) == null) {
                  flight.aliasKey = resolvedFlightKey;
                }
              }
            }
            putCachedDefaultSchema(schemaEpochKey, defaultSchemaLower);
            for (TableRequest req : unresolved) {
              req.resolvedSchemaKey = defaultSchemaLower;
              if (!refresh) {
                String cacheKey =
                    buildCacheKeyWithEpoch(
                        sourceId, epochKey, defaultSchemaLower, req.tableCachePart());
                TableMeta hit = getCachedMeta(cacheKey, includeComments);
                if (hit != null) {
                  recordCacheHit(callHits);
                  results.put(req.spec, hit);
                  completeOwnedFlight(ownedFlights.get(req), hit);
                  continue;
                }
              }
              misses.add(req);
            }
          }

          if (misses.isEmpty()) {
            return;
          }

          recordCacheMisses(misses.size(), callMisses);

          // Group misses by explicit schema (exact group) vs unqualified default group
          Map<String, List<TableRequest>> byGroup = new LinkedHashMap<String, List<TableRequest>>();
          for (TableRequest req : misses) {
            String gKey =
                req.explicitSchema != null ? req.schemaCachePart() : UNQUALIFIED_GROUP_KEY;
            List<TableRequest> group = byGroup.get(gKey);
            if (group == null) {
              group = new ArrayList<TableRequest>();
              byGroup.put(gKey, group);
            }
            group.add(req);
          }

          boolean isOracle = product.contains("oracle");
          boolean isPgOrGauss = product.contains("postgre") || product.contains("gauss");

          for (Map.Entry<String, List<TableRequest>> entry : byGroup.entrySet()) {
            String gKey = entry.getKey();
            List<TableRequest> group = entry.getValue();
            boolean isUnqualifiedGroup = UNQUALIFIED_GROUP_KEY.equals(gKey);
            TableRequest sample = group.get(0);
            String explicitSchema = isUnqualifiedGroup ? null : sample.explicitSchema;
            boolean schemaQuoted = !isUnqualifiedGroup && sample.schemaQuoted;

            Map<String, TableMeta> loaded = null;
            boolean batchSucceeded = false;

            if (isOracle) {
              try {
                loaded =
                    batchLoadOracle(
                        con,
                        explicitSchema,
                        schemaQuoted,
                        isUnqualifiedGroup ? defaultSchemaLower : null,
                        group,
                        0,
                        includeComments);
                batchSucceeded = true;
              } catch (Exception e) {
                if ((cancelCtx != null && cancelCtx.isCancelled())
                    || Thread.currentThread().isInterrupted()) {
                  throw new InterruptedException("元数据查询已取消");
                }
                log.debug(
                    "Oracle batch dictionary query failed, falling back to JDBC metadata: {}",
                    e.getMessage());
                loaded = null;
              }
            } else if (isPgOrGauss) {
              try {
                loaded =
                    batchLoadPostgresOrGauss(
                        con,
                        explicitSchema,
                        schemaQuoted,
                        defaultSchemaLower,
                        group,
                        0,
                        includeComments);
                batchSucceeded = true;
              } catch (Exception e) {
                if ((cancelCtx != null && cancelCtx.isCancelled())
                    || Thread.currentThread().isInterrupted()) {
                  throw new InterruptedException("元数据查询已取消");
                }
                log.debug(
                    "PostgreSQL/openGauss batch dictionary query failed, falling back to JDBC metadata: {}",
                    e.getMessage());
                loaded = null;
              }
            }

            for (TableRequest req : group) {
              if ((cancelCtx != null && cancelCtx.isCancelled())
                  || Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("元数据查询已取消");
              }
              TableMeta meta = loaded == null ? null : loaded.get(req.lookupKey());
              if (!batchSucceeded && (meta == null || meta.columns.isEmpty())) {
                meta = loadTableMeta(con, req.spec);
              }
              if (meta == null) {
                meta = new TableMeta();
              }
              boolean isEmptyNotFound = meta.columns.isEmpty() && !meta.resolvedFromSynonym;
              if (isEmptyNotFound) {
                meta.notFound = true;
              }

              results.put(req.spec, meta);

              String primarySchemaPart =
                  req.resolvedSchemaKey == null ? "" : req.resolvedSchemaKey;
              String cacheKey =
                  buildCacheKeyWithEpoch(
                      sourceId, epochKey, primarySchemaPart, req.tableCachePart());
              if (isEmptyNotFound) {
                long negTtl = Math.min(NEGATIVE_CACHE_TTL_MS, cacheTtlMs);
                putCachedMeta(cacheKey, meta, negTtl, true);
              } else {
                putCachedMeta(cacheKey, meta, cacheTtlMs, false, refresh);
                // Populate resolved schema alias ONLY for non-synonym search_path hits
                // (synonym APP.EMP -> HR.EMPLOYEES_V2 must NEVER poison HR.EMP!)
                if (req.explicitSchema == null
                    && !meta.resolvedFromSynonym
                    && meta.resolvedSchema != null
                    && !meta.resolvedSchema.isEmpty()) {
                  String resolvedLower = meta.resolvedSchema.toLowerCase(Locale.ROOT);
                  if (!resolvedLower.equals(primarySchemaPart)) {
                    String altKey =
                        buildCacheKeyWithEpoch(
                            sourceId, epochKey, resolvedLower, req.tableCachePart());
                    putCachedMeta(altKey, meta, cacheTtlMs, false, refresh);
                  }
                }
              }

              completeOwnedFlight(ownedFlights.get(req), meta);
            }
          }
        } finally {
          if (cancelCtx != null) {
            if (cancelCtx.isCancelled() || Thread.currentThread().isInterrupted()) {
              JdbcConnectionManager.markPoisoned(con);
            }
            cancelCtx.clearConnection();
          }
        }
      }
    } catch (Throwable t) {
      failAllIncompleteFlights(ownedFlights, t);
      if (t instanceof Exception) {
        throw (Exception) t;
      }
      if (t instanceof Error) {
        throw (Error) t;
      }
      throw new RuntimeException(t);
    } finally {
      // Safety net: ensure no inFlight entry ever leaks even on unexpected control flow
      for (OwnedFlight flight : ownedFlights.values()) {
        removeFlightKeys(flight);
        if (!flight.task.isDone()) {
          flight.task.complete(new TableMeta());
        }
      }
    }
  }

  private void removeFlightKeys(OwnedFlight flight) {
    if (flight == null) {
      return;
    }
    inFlight.remove(flight.key, flight.task);
    if (flight.aliasKey != null) {
      inFlight.remove(flight.aliasKey, flight.task);
    }
  }

  private void completeOwnedFlight(OwnedFlight flight, TableMeta meta) {
    if (flight == null) {
      return;
    }
    removeFlightKeys(flight);
    flight.task.complete(meta);
  }

  private void failAllIncompleteFlights(Map<TableRequest, OwnedFlight> ownedFlights, Throwable t) {
    for (OwnedFlight flight : ownedFlights.values()) {
      removeFlightKeys(flight);
      if (!flight.task.isDone()) {
        flight.task.completeExceptionally(t);
      }
    }
  }

  private Map<String, TableMeta> batchLoadOracle(
      Connection con,
      String explicitSchema,
      boolean schemaQuoted,
      String defaultSchemaLower,
      List<TableRequest> group,
      int synonymDepth,
      boolean includeComments)
      throws Exception {
    Map<String, TableMeta> out = new LinkedHashMap<String, TableMeta>();
    if (group.isEmpty()) {
      return out;
    }

    String ownerParam = null;
    if (explicitSchema != null && !explicitSchema.isEmpty()) {
      ownerParam = schemaQuoted ? explicitSchema : explicitSchema.toUpperCase(Locale.ROOT);
    } else if (defaultSchemaLower != null && !defaultSchemaLower.isEmpty()) {
      ownerParam = defaultSchemaLower.toUpperCase(Locale.ROOT);
    }
    boolean hasOwnerParam = ownerParam != null && !ownerParam.isEmpty();
    String ownerExpr = hasOwnerParam ? "?" : "SYS_CONTEXT('USERENV','CURRENT_SCHEMA')";
    String placeholders = buildPlaceholders(group.size());

    Map<String, List<TableRequest>> reqsByExactOraName =
        new LinkedHashMap<String, List<TableRequest>>();
    Map<String, List<TableRequest>> reqsByLowerOraName =
        new LinkedHashMap<String, List<TableRequest>>();
    List<String> queryTableNames = new ArrayList<String>(group.size());
    for (TableRequest req : group) {
      String oraName = req.tableQuoted ? req.rawTable : req.rawTable.toUpperCase(Locale.ROOT);
      queryTableNames.add(oraName);
      addToMultiMap(reqsByExactOraName, oraName, req);
      if (!req.tableQuoted) {
        addToMultiMap(reqsByLowerOraName, oraName.toLowerCase(Locale.ROOT), req);
      }
    }

    // Query #1: Never SELECT LONG column c.DATA_DEFAULT in the main query (preserves ojdbc8 fetchSize=200 prefetch).
    // When includeComments=false, skip ALL_COL_COMMENTS / ALL_TAB_COMMENTS / ALL_MVIEWS joins.
    String colSql;
    if (includeComments) {
      colSql =
          "SELECT c.TABLE_NAME, c.COLUMN_NAME, c.DATA_TYPE, c.DATA_LENGTH, c.CHAR_LENGTH, "
              + "c.DATA_PRECISION, c.DATA_SCALE, cc.COMMENTS, "
              + "c.NULLABLE, c.CHAR_USED, t.NUM_ROWS, "
              + "CASE WHEN mv.MVIEW_NAME IS NOT NULL THEN 'MATERIALIZED VIEW' ELSE tc.TABLE_TYPE END AS TABLE_TYPE, "
              + "tc.COMMENTS AS TABLE_COMMENTS, "
              + "c.DEFAULT_LENGTH "
              + "FROM ALL_TAB_COLUMNS c "
              + "LEFT JOIN ALL_COL_COMMENTS cc "
              + "ON cc.OWNER = c.OWNER AND cc.TABLE_NAME = c.TABLE_NAME AND cc.COLUMN_NAME = c.COLUMN_NAME "
              + "LEFT JOIN ALL_TABLES t "
              + "ON t.OWNER = c.OWNER AND t.TABLE_NAME = c.TABLE_NAME "
              + "LEFT JOIN ALL_TAB_COMMENTS tc "
              + "ON tc.OWNER = c.OWNER AND tc.TABLE_NAME = c.TABLE_NAME "
              + "LEFT JOIN ALL_MVIEWS mv "
              + "ON mv.OWNER = c.OWNER AND mv.MVIEW_NAME = c.TABLE_NAME "
              + "WHERE c.OWNER = "
              + ownerExpr
              + " AND c.TABLE_NAME IN ("
              + placeholders
              + ") "
              + "ORDER BY c.TABLE_NAME, c.COLUMN_ID";
    } else {
      colSql =
          "SELECT c.TABLE_NAME, c.COLUMN_NAME, c.DATA_TYPE, c.DATA_LENGTH, c.CHAR_LENGTH, "
              + "c.DATA_PRECISION, c.DATA_SCALE, NULL AS COMMENTS, "
              + "c.NULLABLE, c.CHAR_USED, t.NUM_ROWS, "
              + "CASE WHEN t.TABLE_NAME IS NOT NULL THEN 'TABLE' ELSE NULL END AS TABLE_TYPE, "
              + "NULL AS TABLE_COMMENTS, "
              + "c.DEFAULT_LENGTH "
              + "FROM ALL_TAB_COLUMNS c "
              + "LEFT JOIN ALL_TABLES t "
              + "ON t.OWNER = c.OWNER AND t.TABLE_NAME = c.TABLE_NAME "
              + "WHERE c.OWNER = "
              + ownerExpr
              + " AND c.TABLE_NAME IN ("
              + placeholders
              + ") "
              + "ORDER BY c.TABLE_NAME, c.COLUMN_ID";
    }

    Map<String, TableMeta> metaByRawTbl = new LinkedHashMap<String, TableMeta>();
    Set<String> tablesWithDefaults = new LinkedHashSet<String>();
    try (PreparedStatement ps = con.prepareStatement(colSql)) {
      applyDictStatementOptions(ps);
      try {
        int idx = 1;
        if (hasOwnerParam) {
          ps.setString(idx++, ownerParam);
        }
        for (String tblName : queryTableNames) {
          ps.setString(idx++, tblName);
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String tbl = rs.getString(1);
            if (tbl == null || tbl.isEmpty()) {
              continue;
            }
            String colName = rs.getString(2);
            String dataType = rs.getString(3);
            int dataLen = getNullableInt(rs, 4, 0);
            int charLen = getNullableInt(rs, 5, 0);
            Integer precision = getNullableInteger(rs, 6);
            Integer scale = getNullableInteger(rs, 7);
            String remarks = includeComments ? rs.getString(8) : null;
            String nullableFlag = safeGetString(rs, 9);
            String charUsed = safeGetString(rs, 10);
            Long numRows = getNullableLong(rs, 11);
            String tableType = safeGetString(rs, 12);
            String tableComment = includeComments ? safeGetString(rs, 13) : null;
            int defaultLen = getNullableInt(rs, 14, 0);

            if (colName == null || colName.isEmpty()) {
              continue;
            }

            TableMeta meta = metaByRawTbl.get(tbl);
            if (meta == null) {
              meta = new TableMeta();
              meta.commentsLoaded = includeComments;
              if (hasOwnerParam) {
                meta.resolvedSchema = ownerParam;
              }
              metaByRawTbl.put(tbl, meta);
            }
            if (meta.tableType.isEmpty() && tableType != null && !tableType.trim().isEmpty()) {
              meta.tableType = tableType.trim().toUpperCase(Locale.ROOT);
            }
            if (meta.estimatedRows == null && numRows != null && numRows.longValue() >= 0L) {
              meta.estimatedRows = numRows;
            }
            if (meta.tableComment.isEmpty()
                && tableComment != null
                && !tableComment.trim().isEmpty()) {
              meta.tableComment = tableComment.trim();
            }

            meta.totalColumns++;
            if (meta.columns.size() >= MAX_META_COLUMNS) {
              continue;
            }

            if (defaultLen > 0) {
              tablesWithDefaults.add(tbl);
            }

            Boolean nullable = null;
            if (nullableFlag != null && !nullableFlag.trim().isEmpty()) {
              nullable = Boolean.valueOf(!"N".equalsIgnoreCase(nullableFlag.trim()));
            }
            String normalizedCharUsed =
                charUsed == null ? "" : charUsed.trim().toUpperCase(Locale.ROOT);
            String formattedType =
                formatOracleType(dataType, dataLen, charLen, precision, scale, normalizedCharUsed);

            meta.columns.put(
                colName.toUpperCase(Locale.ROOT),
                new ColMeta(colName, formattedType, remarks, nullable, "", normalizedCharUsed));
          }
        }
      } finally {
        clearActiveStatement(ps);
      }
    }

    // Map found tables back to requested TableRequests
    Map<String, TableMeta> foundByLowerTbl = new LinkedHashMap<String, TableMeta>();
    for (Map.Entry<String, TableMeta> e : metaByRawTbl.entrySet()) {
      String rawTbl = e.getKey();
      TableMeta meta = e.getValue();
      foundByLowerTbl.put(rawTbl.toLowerCase(Locale.ROOT), meta);
      List<TableRequest> matchedReqs = reqsByExactOraName.get(rawTbl);
      if (matchedReqs == null) {
        matchedReqs = reqsByLowerOraName.get(rawTbl.toLowerCase(Locale.ROOT));
      }
      if (matchedReqs != null) {
        for (TableRequest req : matchedReqs) {
          out.put(req.lookupKey(), meta);
        }
      }
    }

    // Query #1b: Fetch LONG DATA_DEFAULT ONLY for tables that actually have DEFAULT_LENGTH > 0
    if (!tablesWithDefaults.isEmpty()) {
      List<String> defTables = new ArrayList<String>(tablesWithDefaults);
      String defSql =
          "SELECT TABLE_NAME, COLUMN_NAME, DATA_DEFAULT "
              + "FROM ALL_TAB_COLUMNS "
              + "WHERE OWNER = "
              + ownerExpr
              + " AND TABLE_NAME IN ("
              + buildPlaceholders(defTables.size())
              + ") "
              + "AND DEFAULT_LENGTH IS NOT NULL";
      try (PreparedStatement ps = con.prepareStatement(defSql)) {
        applyDictStatementOptions(ps);
        try {
          int idx = 1;
          if (hasOwnerParam) {
            ps.setString(idx++, ownerParam);
          }
          for (String tblName : defTables) {
            ps.setString(idx++, tblName);
          }
          try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
              String tbl = rs.getString(1);
              String colName = rs.getString(2);
              String dataDefault = safeGetString(rs, 3);
              if (tbl == null || colName == null || dataDefault == null) {
                continue;
              }
              String formattedDefault = normalizeDefaultSnippet(dataDefault);
              if (formattedDefault.isEmpty()) {
                continue;
              }
              TableMeta meta = metaByRawTbl.get(tbl);
              if (meta == null) {
                meta = foundByLowerTbl.get(tbl.toLowerCase(Locale.ROOT));
              }
              if (meta == null) {
                continue;
              }
              String colKey = colName.toUpperCase(Locale.ROOT);
              ColMeta existing = meta.columns.get(colKey);
              if (existing != null) {
                meta.columns.put(
                    colKey,
                    new ColMeta(
                        existing.name,
                        existing.type,
                        existing.comment,
                        existing.nullable,
                        formattedDefault,
                        existing.charUsed));
              }
            }
          }
        } finally {
          clearActiveStatement(ps);
        }
      } catch (Exception e) {
        log.debug("Oracle DATA_DEFAULT supplemental lookup skipped: {}", e.getMessage());
      }
    }

    // Query #2: Primary keys + Indexes in ONE UNION ALL statement (fixed slow join with TABLE_NAME + OWNER)
    if (!metaByRawTbl.isEmpty()) {
      List<String> foundNames = new ArrayList<String>(metaByRawTbl.keySet());
      String foundPlaceholders = buildPlaceholders(foundNames.size());
      String pkAndIdxSql =
          "SELECT acc.TABLE_NAME, acc.COLUMN_NAME, 'P' AS ROW_KIND, "
              + "acc.CONSTRAINT_NAME AS OBJ_NAME, 'UNIQUE' AS UNIQUENESS, acc.POSITION AS COL_POS "
              + "FROM ALL_CONSTRAINTS ac "
              + "JOIN ALL_CONS_COLUMNS acc "
              + "ON ac.OWNER = acc.OWNER AND ac.TABLE_NAME = acc.TABLE_NAME AND ac.CONSTRAINT_NAME = acc.CONSTRAINT_NAME "
              + "WHERE ac.OWNER = "
              + ownerExpr
              + " AND acc.OWNER = "
              + ownerExpr
              + " AND ac.CONSTRAINT_TYPE = 'P' "
              + "AND ac.TABLE_NAME IN ("
              + foundPlaceholders
              + ") "
              + "UNION ALL "
              + "SELECT ic.TABLE_NAME, ic.COLUMN_NAME, 'I' AS ROW_KIND, "
              + "i.INDEX_NAME AS OBJ_NAME, i.UNIQUENESS, ic.COLUMN_POSITION AS COL_POS "
              + "FROM ALL_INDEXES i "
              + "JOIN ALL_IND_COLUMNS ic "
              + "ON i.OWNER = ic.INDEX_OWNER AND i.INDEX_NAME = ic.INDEX_NAME "
              + "AND i.TABLE_OWNER = ic.TABLE_OWNER AND i.TABLE_NAME = ic.TABLE_NAME "
              + "WHERE i.TABLE_OWNER = "
              + ownerExpr
              + " AND ic.TABLE_OWNER = "
              + ownerExpr
              + " AND i.TABLE_NAME IN ("
              + foundPlaceholders
              + ") "
              + "ORDER BY 3 DESC, 1, 4, 6";

      Map<TableMeta, Map<String, IndexBuilder>> idxBuilders =
          new LinkedHashMap<TableMeta, Map<String, IndexBuilder>>();

      try (PreparedStatement ps = con.prepareStatement(pkAndIdxSql)) {
        applyDictStatementOptions(ps);
        try {
          int idx = 1;
          // Branch 1: PK
          if (hasOwnerParam) {
            ps.setString(idx++, ownerParam);
            ps.setString(idx++, ownerParam);
          }
          for (String tblName : foundNames) {
            ps.setString(idx++, tblName);
          }
          // Branch 2: Indexes
          if (hasOwnerParam) {
            ps.setString(idx++, ownerParam);
            ps.setString(idx++, ownerParam);
          }
          for (String tblName : foundNames) {
            ps.setString(idx++, tblName);
          }

          try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
              String tbl = rs.getString(1);
              String col = rs.getString(2);
              if (tbl == null || col == null) {
                continue;
              }
              String rowKind = safeGetString(rs, 3);
              String objName = safeGetString(rs, 4);
              String uniqueness = safeGetString(rs, 5);

              TableMeta meta = metaByRawTbl.get(tbl);
              if (meta == null) {
                meta = foundByLowerTbl.get(tbl.toLowerCase(Locale.ROOT));
              }
              if (meta == null) {
                continue;
              }

              if (rowKind == null || "P".equalsIgnoreCase(rowKind.trim())) {
                if (!meta.primaryKeys.contains(col)) {
                  meta.primaryKeys.add(col);
                }
              } else if ("I".equalsIgnoreCase(rowKind.trim())
                  && objName != null
                  && !objName.trim().isEmpty()) {
                Map<String, IndexBuilder> byIdx = idxBuilders.get(meta);
                if (byIdx == null) {
                  byIdx = new LinkedHashMap<String, IndexBuilder>();
                  idxBuilders.put(meta, byIdx);
                }
                IndexBuilder ib = byIdx.get(objName);
                if (ib == null) {
                  if (byIdx.size() >= MAX_META_INDEXES) {
                    continue;
                  }
                  ib = new IndexBuilder(objName, "UNIQUE".equalsIgnoreCase(uniqueness));
                  byIdx.put(objName, ib);
                }
                if (!ib.columns.contains(col)) {
                  ib.columns.add(col);
                }
              }
            }
          }
        } finally {
          clearActiveStatement(ps);
        }
      }

      for (Map.Entry<TableMeta, Map<String, IndexBuilder>> e : idxBuilders.entrySet()) {
        TableMeta meta = e.getKey();
        for (IndexBuilder ib : e.getValue().values()) {
          if (!ib.columns.isEmpty() && meta.indexes.size() < MAX_META_INDEXES) {
            meta.indexes.add(new IndexMeta(ib.name, ib.unique, ib.columns));
          }
        }
      }
    }

    // Synonym Resolution (ONLY executed if some requested tables were NOT found in ALL_TAB_COLUMNS)
    List<TableRequest> missingReqs = new ArrayList<TableRequest>();
    for (TableRequest req : group) {
      if (!out.containsKey(req.lookupKey())) {
        missingReqs.add(req);
      }
    }
    if (!missingReqs.isEmpty() && synonymDepth < MAX_SYNONYM_DEPTH) {
      resolveOracleSynonyms(
          con,
          explicitSchema,
          ownerParam,
          hasOwnerParam,
          missingReqs,
          out,
          synonymDepth,
          includeComments);
    }

    return out;
  }

  private void resolveOracleSynonyms(
      Connection con,
      String explicitSchema,
      String ownerParam,
      boolean hasOwnerParam,
      List<TableRequest> missingReqs,
      Map<String, TableMeta> out,
      int synonymDepth,
      boolean includeComments) {
    boolean allowPublic = explicitSchema == null || explicitSchema.isEmpty();
    String ownerExpr = hasOwnerParam ? "?" : "SYS_CONTEXT('USERENV','CURRENT_SCHEMA')";
    String placeholders = buildPlaceholders(missingReqs.size());
    String synSql =
        "SELECT OWNER, SYNONYM_NAME, TABLE_OWNER, TABLE_NAME, DB_LINK "
            + "FROM ALL_SYNONYMS "
            + "WHERE "
            + (allowPublic ? "OWNER IN (" + ownerExpr + ", 'PUBLIC')" : "OWNER = " + ownerExpr)
            + " AND SYNONYM_NAME IN ("
            + placeholders
            + ")";

    Map<String, OracleSynonymInfo> bestBySynName = new LinkedHashMap<String, OracleSynonymInfo>();
    try (PreparedStatement ps = con.prepareStatement(synSql)) {
      applyDictStatementOptions(ps);
      try {
        int idx = 1;
        if (hasOwnerParam) {
          ps.setString(idx++, ownerParam);
        }
        for (TableRequest req : missingReqs) {
          ps.setString(
              idx++, req.tableQuoted ? req.rawTable : req.rawTable.toUpperCase(Locale.ROOT));
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String synOwner = rs.getString(1);
            String synName = rs.getString(2);
            String tblOwner = rs.getString(3);
            String tblName = rs.getString(4);
            String dbLink = rs.getString(5);
            if (synName == null || tblName == null || tblName.trim().isEmpty()) {
              continue;
            }
            boolean isPublic = "PUBLIC".equalsIgnoreCase(synOwner);
            OracleSynonymInfo existing = bestBySynName.get(synName);
            // Prefer private schema synonym over PUBLIC synonym
            if (existing == null || (existing.isPublic && !isPublic)) {
              bestBySynName.put(
                  synName,
                  new OracleSynonymInfo(
                      synOwner,
                      synName,
                      tblOwner == null ? "" : tblOwner.trim(),
                      tblName.trim(),
                      dbLink == null ? "" : dbLink.trim(),
                      isPublic));
            }
          }
        }
      } finally {
        clearActiveStatement(ps);
      }
    } catch (Exception e) {
      log.debug("Oracle ALL_SYNONYMS lookup skipped: {}", e.getMessage());
      return;
    }

    if (bestBySynName.isEmpty()) {
      return;
    }

    // Separate DBLink synonyms vs local synonyms
    Map<String, List<SynonymTargetLink>> localByTargetOwner =
        new LinkedHashMap<String, List<SynonymTargetLink>>();

    for (TableRequest req : missingReqs) {
      String lookupName = req.tableQuoted ? req.rawTable : req.rawTable.toUpperCase(Locale.ROOT);
      OracleSynonymInfo info = bestBySynName.get(lookupName);
      if (info == null) {
        continue;
      }
      if (!info.dbLink.isEmpty()) {
        TableMeta remoteMeta = new TableMeta();
        remoteMeta.resolvedFromSynonym = true;
        remoteMeta.dbLink = info.dbLink;
        remoteMeta.synonymTarget =
            (info.tableOwner.isEmpty() ? info.tableName : info.tableOwner + "." + info.tableName)
                + "@"
                + info.dbLink;
        remoteMeta.tableType = "SYNONYM(DBLINK)";
        out.put(req.lookupKey(), remoteMeta);
      } else {
        String targetOwner = info.tableOwner.isEmpty() ? (ownerParam == null ? "" : ownerParam) : info.tableOwner;
        List<SynonymTargetLink> list = localByTargetOwner.get(targetOwner);
        if (list == null) {
          list = new ArrayList<SynonymTargetLink>();
          localByTargetOwner.put(targetOwner, list);
        }
        TableRequest targetReq =
            new TableRequest(
                targetOwner.isEmpty() ? info.tableName : targetOwner + "." + info.tableName,
                targetOwner.isEmpty() ? null : targetOwner,
                true,
                info.tableName,
                true);
        list.add(new SynonymTargetLink(req, targetReq, info));
      }
    }

    // Batch-load real target tables grouped by targetOwner
    for (Map.Entry<String, List<SynonymTargetLink>> entry : localByTargetOwner.entrySet()) {
      String targetOwner = entry.getKey();
      List<SynonymTargetLink> links = entry.getValue();
      List<TableRequest> targetReqs = new ArrayList<TableRequest>(links.size());
      for (SynonymTargetLink link : links) {
        targetReqs.add(link.targetReq);
      }
      try {
        Map<String, TableMeta> resolved =
            batchLoadOracle(
                con, targetOwner, true, null, targetReqs, synonymDepth + 1, includeComments);
        for (SynonymTargetLink link : links) {
          TableMeta targetMeta = resolved.get(link.targetReq.lookupKey());
          if (targetMeta != null) {
            targetMeta.resolvedFromSynonym = true;
            if (targetMeta.synonymTarget.isEmpty()) {
              targetMeta.synonymTarget =
                  link.info.tableOwner.isEmpty()
                      ? link.info.tableName
                      : link.info.tableOwner + "." + link.info.tableName;
            }
            out.put(link.originalReq.lookupKey(), targetMeta);
          }
        }
      } catch (Exception e) {
        log.debug(
            "Oracle synonym target load failed for owner={}: {}", targetOwner, e.getMessage());
      }
    }
  }

  private Map<String, TableMeta> batchLoadPostgresOrGauss(
      Connection con,
      String explicitSchema,
      boolean schemaQuoted,
      String defaultSchemaLower,
      List<TableRequest> group)
      throws Exception {
    return batchLoadPostgresOrGauss(
        con, explicitSchema, schemaQuoted, defaultSchemaLower, group, 0, true);
  }

  private Map<String, TableMeta> batchLoadPostgresOrGauss(
      Connection con,
      String explicitSchema,
      boolean schemaQuoted,
      String defaultSchemaLower,
      List<TableRequest> group,
      int synonymDepth)
      throws Exception {
    return batchLoadPostgresOrGauss(
        con, explicitSchema, schemaQuoted, defaultSchemaLower, group, synonymDepth, true);
  }

  private Map<String, TableMeta> batchLoadPostgresOrGauss(
      Connection con,
      String explicitSchema,
      boolean schemaQuoted,
      String defaultSchemaLower,
      List<TableRequest> group,
      int synonymDepth,
      boolean includeComments)
      throws Exception {
    Map<String, TableMeta> out = new LinkedHashMap<String, TableMeta>();
    if (group.isEmpty()) {
      return out;
    }

    boolean hasExplicitSchema = explicitSchema != null && !explicitSchema.isEmpty();
    String schemaParam =
        hasExplicitSchema
            ? (schemaQuoted ? explicitSchema : explicitSchema.toLowerCase(Locale.ROOT))
            : null;
    String schemaPredicate =
        hasExplicitSchema ? "n.nspname = ?" : "n.nspname = ANY(current_schemas(false))";
    String placeholders = buildPlaceholders(group.size());

    Map<String, List<TableRequest>> reqsByExactName =
        new LinkedHashMap<String, List<TableRequest>>();
    Map<String, List<TableRequest>> reqsByLowerName =
        new LinkedHashMap<String, List<TableRequest>>();
    List<String> queryTableNames = new ArrayList<String>(group.size());
    for (TableRequest req : group) {
      String pgName = req.tableQuoted ? req.rawTable : req.rawTable.toLowerCase(Locale.ROOT);
      queryTableNames.add(pgName);
      addToMultiMap(reqsByExactName, pgName, req);
      if (!req.tableQuoted) {
        addToMultiMap(reqsByLowerName, pgName.toLowerCase(Locale.ROOT), req);
      }
    }

    // Query #1: Direct pg_catalog query (covers ordinary tables r, views v, MVs m, partitioned p, foreign f)
    // Skip pg_description double-JOIN when includeComments=false to reduce catalog scan cost on large DBs.
    String colSql;
    if (includeComments) {
      colSql =
          "/* pg_catalog metadata (replaces information_schema.columns) */ "
              + "SELECT c.relname AS table_name, "
              + "a.attname AS column_name, "
              + "t.typname AS udt_name, "
              + "pg_catalog.format_type(a.atttypid, a.atttypmod) AS formatted_type, "
              + "NULL::integer AS legacy_char_len, "
              + "NULL::integer AS legacy_num_prec, "
              + "NULL::integer AS legacy_num_scale, "
              + "dc.description AS remarks, "
              + "NOT a.attnotnull AS is_nullable, "
              + "pg_catalog.pg_get_expr(d.adbin, d.adrelid) AS col_default, "
              + "c.relkind::text AS relkind, "
              + "c.reltuples::bigint AS est_rows, "
              + "n.nspname AS schema_name, "
              + "dt.description AS table_comment, "
              + "array_to_string(current_schemas(false), ',') AS search_path_schemas "
              + "FROM pg_catalog.pg_class c "
              + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
              + "JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid "
              + "JOIN pg_catalog.pg_type t ON t.oid = a.atttypid "
              + "LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid = c.oid AND d.adnum = a.attnum "
              + "LEFT JOIN pg_catalog.pg_description dc "
              + "ON dc.classoid = 'pg_catalog.pg_class'::regclass AND dc.objoid = c.oid AND dc.objsubid = a.attnum "
              + "LEFT JOIN pg_catalog.pg_description dt "
              + "ON dt.classoid = 'pg_catalog.pg_class'::regclass AND dt.objoid = c.oid AND dt.objsubid = 0 "
              + "WHERE c.relkind IN ('r', 'v', 'm', 'p', 'f') "
              + "AND a.attnum > 0 AND NOT a.attisdropped "
              + "AND "
              + schemaPredicate
              + " AND c.relname IN ("
              + placeholders
              + ") "
              + "ORDER BY n.nspname, c.relname, a.attnum";
    } else {
      colSql =
          "/* pg_catalog metadata (replaces information_schema.columns) */ "
              + "SELECT c.relname AS table_name, "
              + "a.attname AS column_name, "
              + "t.typname AS udt_name, "
              + "pg_catalog.format_type(a.atttypid, a.atttypmod) AS formatted_type, "
              + "NULL::integer AS legacy_char_len, "
              + "NULL::integer AS legacy_num_prec, "
              + "NULL::integer AS legacy_num_scale, "
              + "NULL::text AS remarks, "
              + "NOT a.attnotnull AS is_nullable, "
              + "pg_catalog.pg_get_expr(d.adbin, d.adrelid) AS col_default, "
              + "c.relkind::text AS relkind, "
              + "c.reltuples::bigint AS est_rows, "
              + "n.nspname AS schema_name, "
              + "NULL::text AS table_comment, "
              + "array_to_string(current_schemas(false), ',') AS search_path_schemas "
              + "FROM pg_catalog.pg_class c "
              + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
              + "JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid "
              + "JOIN pg_catalog.pg_type t ON t.oid = a.atttypid "
              + "LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid = c.oid AND d.adnum = a.attnum "
              + "WHERE c.relkind IN ('r', 'v', 'm', 'p', 'f') "
              + "AND a.attnum > 0 AND NOT a.attisdropped "
              + "AND "
              + schemaPredicate
              + " AND c.relname IN ("
              + placeholders
              + ") "
              + "ORDER BY n.nspname, c.relname, a.attnum";
    }

    // Keyed by schemaName -> (rawTableName -> TableMeta) to resolve search_path priority cleanly
    Map<String, Map<String, TableMeta>> bySchemaAndTable =
        new LinkedHashMap<String, Map<String, TableMeta>>();
    Map<String, Integer> searchPathRanks = new HashMap<String, Integer>();
    boolean legacyMockMode = false;

    try (PreparedStatement ps = con.prepareStatement(colSql)) {
      applyDictStatementOptions(ps);
      try {
        int idx = 1;
        if (hasExplicitSchema) {
          ps.setString(idx++, schemaParam);
        }
        for (String tblName : queryTableNames) {
          ps.setString(idx++, tblName);
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String tbl = rs.getString(1);
            if (tbl == null || tbl.isEmpty()) {
              continue;
            }
            String colName = rs.getString(2);
            if (colName == null || colName.isEmpty()) {
              continue;
            }
            String udtName = rs.getString(3);
            String formattedTypeOrDataType = rs.getString(4);
            int legacyCharLen = getNullableInt(rs, 5, 0);
            int legacyNumPrec = getNullableInt(rs, 6, 0);
            int legacyNumScale = getNullableInt(rs, 7, 0);
            String remarks = rs.getString(8);
            Boolean isNullable = getNullableBoolean(rs, 9);
            String colDefault = safeGetString(rs, 10);
            String relkind = safeGetString(rs, 11);
            Long estRows = getNullableLong(rs, 12);
            String schemaName = safeGetString(rs, 13);
            String tableComment = safeGetString(rs, 14);
            String searchPathCsv = safeGetString(rs, 15);

            if (searchPathRanks.isEmpty() && searchPathCsv != null && !searchPathCsv.trim().isEmpty()) {
              String[] spParts = searchPathCsv.split(",");
              for (int r = 0; r < spParts.length; r++) {
                String sp = spParts[r].trim();
                if (!sp.isEmpty() && !searchPathRanks.containsKey(sp)) {
                  searchPathRanks.put(sp, Integer.valueOf(r));
                }
              }
            }

            boolean isPgCatalogRow = (relkind != null || schemaName != null);
            if (!isPgCatalogRow) {
              legacyMockMode = true;
            }
            String effectiveSchema =
                schemaName != null
                    ? schemaName
                    : (hasExplicitSchema
                        ? schemaParam
                        : (defaultSchemaLower == null ? "" : defaultSchemaLower));

            Map<String, TableMeta> tablesInSchema = bySchemaAndTable.get(effectiveSchema);
            if (tablesInSchema == null) {
              tablesInSchema = new LinkedHashMap<String, TableMeta>();
              bySchemaAndTable.put(effectiveSchema, tablesInSchema);
            }
            TableMeta meta = tablesInSchema.get(tbl);
            if (meta == null) {
              meta = new TableMeta();
              meta.commentsLoaded = includeComments;
              meta.resolvedSchema = effectiveSchema;
              if (relkind != null) {
                meta.tableType = mapPgRelkind(relkind);
              }
              if (estRows != null && estRows.longValue() >= 0L) {
                meta.estimatedRows = estRows;
              }
              if (tableComment != null && !tableComment.trim().isEmpty()) {
                meta.tableComment = tableComment.trim();
              }
              tablesInSchema.put(tbl, meta);
            }

            meta.totalColumns++;
            if (meta.columns.size() >= MAX_META_COLUMNS) {
              continue;
            }

            String finalType;
            if (isPgCatalogRow && formattedTypeOrDataType != null && !formattedTypeOrDataType.trim().isEmpty()) {
              finalType = formattedTypeOrDataType.trim();
            } else {
              String effectiveType =
                  (udtName != null && !udtName.trim().isEmpty()) ? udtName : formattedTypeOrDataType;
              String upperType =
                  effectiveType == null ? "" : effectiveType.trim().toUpperCase(Locale.ROOT);
              int size =
                  (upperType.contains("NUMBER")
                          || upperType.contains("NUMERIC")
                          || upperType.contains("DECIMAL"))
                      ? legacyNumPrec
                      : legacyCharLen;
              finalType = formatTypeWithSize(effectiveType, size, legacyNumScale);
            }

            String formattedDefault = normalizeDefaultSnippet(colDefault);
            meta.columns.put(
                colName.toUpperCase(Locale.ROOT),
                new ColMeta(colName, finalType, remarks, isNullable, formattedDefault, ""));
          }
        }
      } finally {
        clearActiveStatement(ps);
      }
    }

    // Pick winning TableMeta per table name according to search_path order
    Map<String, TableMeta> winningByExactTable = new LinkedHashMap<String, TableMeta>();
    Map<String, Integer> winningRankByExactTable = new HashMap<String, Integer>();
    Set<String> matchedSchemas = new LinkedHashSet<String>();
    Set<String> matchedTables = new LinkedHashSet<String>();

    for (Map.Entry<String, Map<String, TableMeta>> se : bySchemaAndTable.entrySet()) {
      String sch = se.getKey();
      int rank = searchPathRanks.containsKey(sch) ? searchPathRanks.get(sch).intValue() : 999999;
      for (Map.Entry<String, TableMeta> te : se.getValue().entrySet()) {
        String tbl = te.getKey();
        TableMeta candidate = te.getValue();
        Integer curRank = winningRankByExactTable.get(tbl);
        if (curRank == null || rank < curRank.intValue()) {
          winningRankByExactTable.put(tbl, Integer.valueOf(rank));
          winningByExactTable.put(tbl, candidate);
        }
      }
    }

    Map<String, TableMeta> winningByLowerTable = new LinkedHashMap<String, TableMeta>();
    for (Map.Entry<String, TableMeta> e : winningByExactTable.entrySet()) {
      String tbl = e.getKey();
      TableMeta meta = e.getValue();
      winningByLowerTable.put(tbl.toLowerCase(Locale.ROOT), meta);
      if (meta.resolvedSchema != null && !meta.resolvedSchema.isEmpty()) {
        matchedSchemas.add(meta.resolvedSchema);
      }
      matchedTables.add(tbl);

      List<TableRequest> matchedReqs = reqsByExactName.get(tbl);
      if (matchedReqs == null) {
        matchedReqs = reqsByLowerName.get(tbl.toLowerCase(Locale.ROOT));
      }
      if (matchedReqs != null) {
        for (TableRequest req : matchedReqs) {
          out.put(req.lookupKey(), meta);
        }
      }
    }

    // Query #2: Primary keys + all indexes in ONE pg_index query (openGauss PG 9.2 compatible, no array_position)
    if (!winningByExactTable.isEmpty()) {
      boolean filterByMatchedSchemas = !matchedSchemas.isEmpty();
      String idxSchemaPredicate =
          filterByMatchedSchemas
              ? "ns.nspname IN (" + buildPlaceholders(matchedSchemas.size()) + ")"
              : (hasExplicitSchema ? "ns.nspname = ?" : "ns.nspname = ANY(current_schemas(false))");
      String idxTablePlaceholders = buildPlaceholders(matchedTables.size());

      String pkAndIdxSql =
          "SELECT cls.relname AS table_name, a.attname AS column_name, a.attnum, "
              + "i.indkey::text AS indkey_text, i.indisprimary, i.indisunique, "
              + "ic.relname AS index_name, ns.nspname AS schema_name "
              + "FROM pg_catalog.pg_index i "
              + "JOIN pg_catalog.pg_class cls ON cls.oid = i.indrelid "
              + "JOIN pg_catalog.pg_class ic ON ic.oid = i.indexrelid "
              + "JOIN pg_catalog.pg_namespace ns ON ns.oid = cls.relnamespace "
              + "JOIN pg_catalog.pg_attribute a ON a.attrelid = cls.oid AND a.attnum = ANY(i.indkey) "
              + "WHERE "
              + idxSchemaPredicate
              + " AND cls.relname IN ("
              + idxTablePlaceholders
              + ") "
              + "ORDER BY cls.relname, i.indisprimary DESC, ic.relname, a.attnum";

      Map<TableMeta, Map<String, PgIndexCollector>> collectors =
          new LinkedHashMap<TableMeta, Map<String, PgIndexCollector>>();

      try (PreparedStatement ps = con.prepareStatement(pkAndIdxSql)) {
        applyDictStatementOptions(ps);
        try {
          int idx = 1;
          if (filterByMatchedSchemas) {
            for (String sch : matchedSchemas) {
              ps.setString(idx++, sch);
            }
          } else if (hasExplicitSchema) {
            ps.setString(idx++, schemaParam);
          }
          for (String tbl : matchedTables) {
            ps.setString(idx++, tbl);
          }
          try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
              String tbl = rs.getString(1);
              String col = rs.getString(2);
              int attnum = rs.getInt(3);
              String indkeyText = rs.getString(4);
              Boolean isPrimaryObj = getNullableBoolean(rs, 5);
              Boolean isUniqueObj = getNullableBoolean(rs, 6);
              String indexName = safeGetString(rs, 7);
              String schemaName = safeGetString(rs, 8);
              if (tbl == null || col == null) {
                continue;
              }
              TableMeta meta = winningByExactTable.get(tbl);
              if (meta == null) {
                meta = winningByLowerTable.get(tbl.toLowerCase(Locale.ROOT));
              }
              if (meta == null) {
                continue;
              }
              if (!legacyMockMode
                  && schemaName != null
                  && !schemaName.isEmpty()
                  && meta.resolvedSchema != null
                  && !meta.resolvedSchema.isEmpty()
                  && !meta.resolvedSchema.equals(schemaName)) {
                continue;
              }

              boolean isPrimary =
                  isPrimaryObj != null ? isPrimaryObj.booleanValue() : (indexName == null);
              boolean isUnique =
                  isUniqueObj != null ? isUniqueObj.booleanValue() : isPrimary;
              String collectorKey =
                  isPrimary
                      ? "__PRIMARY__"
                      : (indexName == null || indexName.isEmpty() ? "__IDX__" : indexName);

              Map<String, PgIndexCollector> byIndex = collectors.get(meta);
              if (byIndex == null) {
                byIndex = new LinkedHashMap<String, PgIndexCollector>();
                collectors.put(meta, byIndex);
              }
              PgIndexCollector collector = byIndex.get(collectorKey);
              if (collector == null) {
                collector = new PgIndexCollector(indexName == null ? "" : indexName, isPrimary, isUnique);
                byIndex.put(collectorKey, collector);
              }
              collector.byAttnum.put(Integer.valueOf(attnum), col);
              if (indkeyText != null && collector.indkeyText == null) {
                collector.indkeyText = indkeyText;
              }
            }
          }
        } finally {
          clearActiveStatement(ps);
        }
      }

      for (Map.Entry<TableMeta, Map<String, PgIndexCollector>> e : collectors.entrySet()) {
        TableMeta meta = e.getKey();
        for (PgIndexCollector collector : e.getValue().values()) {
          List<String> orderedCols = decodePgIndkeyOrder(collector.byAttnum, collector.indkeyText);
          if (orderedCols.isEmpty()) {
            continue;
          }
          if (collector.isPrimary) {
            for (String c : orderedCols) {
              if (!meta.primaryKeys.contains(c)) {
                meta.primaryKeys.add(c);
              }
            }
          } else if (!collector.name.isEmpty() && meta.indexes.size() < MAX_META_INDEXES) {
            meta.indexes.add(new IndexMeta(collector.name, collector.isUnique, orderedCols));
          }
        }
      }
    }

    // openGauss pg_catalog.pg_synonym resolution (ONLY if some tables are still missing)
    List<TableRequest> missingReqs = new ArrayList<TableRequest>();
    for (TableRequest req : group) {
      if (!out.containsKey(req.lookupKey())) {
        missingReqs.add(req);
      }
    }
    if (!missingReqs.isEmpty() && synonymDepth < MAX_SYNONYM_DEPTH) {
      resolveOpenGaussSynonyms(
          con, hasExplicitSchema, schemaParam, missingReqs, out, synonymDepth, includeComments);
    }

    return out;
  }

  private void resolveOpenGaussSynonyms(
      Connection con,
      boolean hasExplicitSchema,
      String schemaParam,
      List<TableRequest> missingReqs,
      Map<String, TableMeta> out,
      int synonymDepth,
      boolean includeComments) {
    String schemaPredicate =
        hasExplicitSchema ? "n.nspname = ?" : "n.nspname = ANY(current_schemas(false))";
    String placeholders = buildPlaceholders(missingReqs.size());
    String synSql =
        "SELECT s.synname, n.nspname AS syn_schema, s.synobjschema, s.synobjname, "
            + "array_to_string(current_schemas(false), ',') AS search_path_schemas "
            + "FROM pg_catalog.pg_synonym s "
            + "JOIN pg_catalog.pg_namespace n ON n.oid = s.synnamespace "
            + "WHERE "
            + schemaPredicate
            + " AND s.synname IN ("
            + placeholders
            + ")";

    Savepoint sp = null;
    boolean inTx = false;
    try {
      inTx = !con.getAutoCommit();
      if (inTx) {
        sp = con.setSavepoint("dmt_pg_syn");
      }
    } catch (Throwable ignored) {
    }

    Map<String, PgSynonymInfo> bestBySyn = new LinkedHashMap<String, PgSynonymInfo>();
    Map<String, Integer> bestRankBySyn = new HashMap<String, Integer>();
    Map<String, Integer> spRanks = new HashMap<String, Integer>();

    try (PreparedStatement ps = con.prepareStatement(synSql)) {
      applyDictStatementOptions(ps);
      try {
        int idx = 1;
        if (hasExplicitSchema) {
          ps.setString(idx++, schemaParam);
        }
        for (TableRequest req : missingReqs) {
          ps.setString(idx++, req.tableQuoted ? req.rawTable : req.rawTable.toLowerCase(Locale.ROOT));
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String synName = rs.getString(1);
            String synSchema = rs.getString(2);
            String objSchema = rs.getString(3);
            String objName = rs.getString(4);
            String spCsv = safeGetString(rs, 5);
            if (synName == null || objName == null || objName.trim().isEmpty()) {
              continue;
            }
            if (spRanks.isEmpty() && spCsv != null && !spCsv.trim().isEmpty()) {
              String[] parts = spCsv.split(",");
              for (int r = 0; r < parts.length; r++) {
                String p = parts[r].trim();
                if (!p.isEmpty() && !spRanks.containsKey(p)) {
                  spRanks.put(p, Integer.valueOf(r));
                }
              }
            }
            int rank =
                synSchema != null && spRanks.containsKey(synSchema)
                    ? spRanks.get(synSchema).intValue()
                    : 999999;
            Integer cur = bestRankBySyn.get(synName);
            if (cur == null || rank < cur.intValue()) {
              bestRankBySyn.put(synName, Integer.valueOf(rank));
              bestBySyn.put(
                  synName,
                  new PgSynonymInfo(
                      synName,
                      objSchema == null ? "" : objSchema.trim(),
                      objName.trim()));
            }
          }
        }
      } finally {
        clearActiveStatement(ps);
      }
      if (inTx && sp != null) {
        try {
          con.releaseSavepoint(sp);
        } catch (Throwable ignored) {
        }
      }
    } catch (Exception e) {
      if (inTx && sp != null) {
        try {
          con.rollback(sp);
        } catch (Throwable ignored) {
        }
      }
      // Vanilla PostgreSQL does not have pg_catalog.pg_synonym — ignore quietly
      log.debug("pg_catalog.pg_synonym query skipped (non-openGauss or unsupported): {}", e.getMessage());
      return;
    }

    if (bestBySyn.isEmpty()) {
      return;
    }

    Map<String, List<PgSynonymTargetLink>> byTargetSchema =
        new LinkedHashMap<String, List<PgSynonymTargetLink>>();
    for (TableRequest req : missingReqs) {
      String keyName = req.tableQuoted ? req.rawTable : req.rawTable.toLowerCase(Locale.ROOT);
      PgSynonymInfo info = bestBySyn.get(keyName);
      if (info == null) {
        continue;
      }
      String tgtSchema = info.objSchema;
      List<PgSynonymTargetLink> list = byTargetSchema.get(tgtSchema);
      if (list == null) {
        list = new ArrayList<PgSynonymTargetLink>();
        byTargetSchema.put(tgtSchema, list);
      }
      TableRequest targetReq =
          new TableRequest(
              tgtSchema.isEmpty() ? info.objName : tgtSchema + "." + info.objName,
              tgtSchema.isEmpty() ? null : tgtSchema,
              true,
              info.objName,
              true);
      list.add(new PgSynonymTargetLink(req, targetReq, info));
    }

    for (Map.Entry<String, List<PgSynonymTargetLink>> e : byTargetSchema.entrySet()) {
      String tgtSchema = e.getKey();
      List<PgSynonymTargetLink> links = e.getValue();
      List<TableRequest> targetReqs = new ArrayList<TableRequest>(links.size());
      for (PgSynonymTargetLink link : links) {
        targetReqs.add(link.targetReq);
      }
      try {
        Map<String, TableMeta> resolved =
            batchLoadPostgresOrGauss(
                con,
                tgtSchema.isEmpty() ? null : tgtSchema,
                true,
                "",
                targetReqs,
                synonymDepth + 1,
                includeComments);
        for (PgSynonymTargetLink link : links) {
          TableMeta targetMeta = resolved.get(link.targetReq.lookupKey());
          if (targetMeta != null) {
            targetMeta.resolvedFromSynonym = true;
            if (targetMeta.synonymTarget.isEmpty()) {
              targetMeta.synonymTarget =
                  link.info.objSchema.isEmpty()
                      ? link.info.objName
                      : link.info.objSchema + "." + link.info.objName;
            }
            out.put(link.originalReq.lookupKey(), targetMeta);
          }
        }
      } catch (Exception ex) {
        log.debug("openGauss synonym target load failed for schema={}: {}", tgtSchema, ex.getMessage());
      }
    }
  }

  private static List<String> decodePgIndkeyOrder(
      Map<Integer, String> byAttnum, String orderText) {
    List<String> out = new ArrayList<String>();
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
            out.add(colName);
          }
        } catch (NumberFormatException ignored) {
        }
      }
    }
    for (String colName : byAttnum.values()) {
      if (added.add(colName)) {
        out.add(colName);
      }
    }
    return out;
  }

  private static String mapPgRelkind(String relkind) {
    if (relkind == null) {
      return "";
    }
    String rk = relkind.trim().toLowerCase(Locale.ROOT);
    if ("r".equals(rk)) {
      return "TABLE";
    }
    if ("p".equals(rk)) {
      return "PARTITIONED TABLE";
    }
    if ("v".equals(rk)) {
      return "VIEW";
    }
    if ("m".equals(rk)) {
      return "MATERIALIZED VIEW";
    }
    if ("f".equals(rk)) {
      return "FOREIGN TABLE";
    }
    return rk.toUpperCase(Locale.ROOT);
  }

  private static void applyDictStatementOptions(PreparedStatement ps) {
    SideCancelContext cancelCtx = ACTIVE_CANCEL_CTX.get();
    if (cancelCtx != null) {
      cancelCtx.setStatement(ps);
    }
    try {
      ps.setQueryTimeout(DICT_QUERY_TIMEOUT_SEC);
    } catch (Throwable ignored) {
    }
    try {
      ps.setFetchSize(DICT_FETCH_SIZE);
    } catch (Throwable ignored) {
    }
  }

  private static void clearActiveStatement(PreparedStatement ps) {
    SideCancelContext cancelCtx = ACTIVE_CANCEL_CTX.get();
    if (cancelCtx != null) {
      cancelCtx.clearStatement(ps);
    }
  }

  private static String safeGetString(ResultSet rs, int columnIndex) {
    try {
      return rs.getString(columnIndex);
    } catch (Throwable ignored) {
      return null;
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

  private static Integer getNullableInteger(ResultSet rs, int columnIndex) {
    try {
      int v = rs.getInt(columnIndex);
      return rs.wasNull() ? null : Integer.valueOf(v);
    } catch (Exception ignored) {
      return null;
    }
  }

  private static Long getNullableLong(ResultSet rs, int columnIndex) {
    try {
      Object o = rs.getObject(columnIndex);
      if (o == null) {
        return null;
      }
      if (o instanceof Number) {
        return Long.valueOf(((Number) o).longValue());
      }
      return Long.valueOf(Long.parseLong(o.toString().trim()));
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static Boolean getNullableBoolean(ResultSet rs, int columnIndex) {
    try {
      Object o = rs.getObject(columnIndex);
      if (o == null) {
        return null;
      }
      if (o instanceof Boolean) {
        return (Boolean) o;
      }
      String s = o.toString().trim().toLowerCase(Locale.ROOT);
      if ("true".equals(s) || "t".equals(s) || "1".equals(s) || "y".equals(s) || "yes".equals(s)) {
        return Boolean.TRUE;
      }
      if ("false".equals(s) || "f".equals(s) || "0".equals(s) || "n".equals(s) || "no".equals(s)) {
        return Boolean.FALSE;
      }
      return null;
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static String normalizeDefaultSnippet(String raw) {
    if (raw == null) {
      return "";
    }
    String trimmed = raw.trim().replaceAll("\\s+", " ");
    if (trimmed.isEmpty()) {
      return "";
    }
    if (trimmed.length() > MAX_DEFAULT_LEN) {
      return trimmed.substring(0, MAX_DEFAULT_LEN - 3) + "...";
    }
    return trimmed;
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
    return buildCacheKeyWithEpoch(
        sourceId, String.valueOf(epoch), resolvedSchemaLower, tableLower);
  }

  private static String buildCacheKeyWithEpoch(
      String sourceId, String epochKey, String resolvedSchemaKey, String tableKey) {
    return sourceId
        + "|"
        + epochKey
        + "|"
        + (resolvedSchemaKey == null ? "" : resolvedSchemaKey)
        + "|"
        + (tableKey == null ? "" : tableKey);
  }

  private static String buildFlightKey(
      String sourceId,
      String epochKey,
      String schemaScope,
      String tableKey,
      boolean refresh,
      boolean includeComments) {
    return sourceId
        + "|"
        + epochKey
        + "|"
        + (schemaScope == null ? "" : schemaScope)
        + "|"
        + (tableKey == null ? "" : tableKey)
        + (includeComments ? "|cmt" : "")
        + (refresh ? "|refresh" : "");
  }

  private TableMeta getCachedMeta(String key, boolean requireComments) {
    CachedMeta entry = metaCache.get(key);
    if (entry == null) {
      return null;
    }
    long now = System.currentTimeMillis();
    if (isMetaExpired(entry, now)) {
      metaCache.remove(key, entry);
      return null;
    }
    if (requireComments && !entry.negative && entry.meta != null && !entry.meta.commentsLoaded) {
      return null;
    }
    entry.lastAccessAt = now;
    return entry.meta;
  }

  void putCachedMeta(String key, TableMeta meta) {
    putCachedMeta(key, meta, cacheTtlMs, false);
  }

  void putCachedMeta(String key, TableMeta meta, long ttlMs, boolean negative) {
    putCachedMeta(key, meta, ttlMs, negative, true);
  }

  void putCachedMeta(
      String key, TableMeta meta, long ttlMs, boolean negative, boolean forceOverwrite) {
    long now = System.currentTimeMillis();
    if (!forceOverwrite && !negative && meta != null && !meta.commentsLoaded) {
      CachedMeta existing = metaCache.get(key);
      if (existing != null
          && !existing.negative
          && existing.meta != null
          && existing.meta.commentsLoaded
          && !isMetaExpired(existing, now)) {
        return;
      }
    }
    if (metaCache.size() >= maxCacheEntries && !metaCache.containsKey(key)) {
      evictCacheIfNeeded(now);
    }
    metaCache.put(key, new CachedMeta(meta, now, Math.max(1L, ttlMs), negative));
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
      purgeExpiredAndStaleMetaEntries(now);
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

  static boolean isSafeTableIdentifier(String tableSpec) {
    return tableSpec != null && SAFE_TABLE_PATTERN.matcher(tableSpec.trim()).matches();
  }

  private static String unquoteIdent(String ident) {
    if (ident == null) {
      return "";
    }
    String t = ident.trim();
    if (t.length() >= 2 && t.charAt(0) == '"' && t.charAt(t.length() - 1) == '"') {
      return t.substring(1, t.length() - 1);
    }
    return t;
  }

  private static boolean isQuotedIdent(String ident) {
    if (ident == null) {
      return false;
    }
    String t = ident.trim();
    return t.length() >= 2 && t.charAt(0) == '"' && t.charAt(t.length() - 1) == '"';
  }

  private static TableRequest parseTableRequest(String spec) {
    String trimmed = spec.trim();
    String explicitSchema = null;
    boolean schemaQuoted = false;
    String rawTable = trimmed;
    boolean tableQuoted = false;

    int dot = findUnquotedDot(trimmed);
    if (dot > 0) {
      String rawSch = trimmed.substring(0, dot).trim();
      String rawTbl = trimmed.substring(dot + 1).trim();
      schemaQuoted = isQuotedIdent(rawSch);
      explicitSchema = unquoteIdent(rawSch);
      tableQuoted = isQuotedIdent(rawTbl);
      rawTable = unquoteIdent(rawTbl);
    } else {
      tableQuoted = isQuotedIdent(trimmed);
      rawTable = unquoteIdent(trimmed);
    }
    return new TableRequest(spec, explicitSchema, schemaQuoted, rawTable, tableQuoted);
  }

  private static int findUnquotedDot(String spec) {
    boolean inQuote = false;
    for (int i = 0; i < spec.length(); i++) {
      char c = spec.charAt(i);
      if (c == '"') {
        inQuote = !inQuote;
      } else if (c == '.' && !inQuote) {
        return i;
      }
    }
    return -1;
  }

  private static TablePair resolveRequestedPair(String tbl, String key, TablePair matched) {
    if (matched == null) {
      return new TablePair(key, tbl, tbl, tbl);
    }
    if (findUnquotedDot(tbl) < 0) {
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
    String product =
        md.getDatabaseProductName() == null
            ? ""
            : md.getDatabaseProductName().toLowerCase(Locale.ROOT);
    TableRequest req = parseTableRequest(tableSpec);
    String defaultSchema = safeGetSchema(con, product);
    boolean storesLower = safeStoresLowerCase(md);

    String schemaToUse;
    if (req.explicitSchema != null && !req.explicitSchema.isEmpty()) {
      schemaToUse =
          req.schemaQuoted
              ? req.explicitSchema
              : (storesLower
                  ? req.explicitSchema.toLowerCase(Locale.ROOT)
                  : req.explicitSchema.toUpperCase(Locale.ROOT));
    } else if (!defaultSchema.isEmpty()) {
      schemaToUse =
          storesLower
              ? defaultSchema.toLowerCase(Locale.ROOT)
              : defaultSchema.toUpperCase(Locale.ROOT);
    } else {
      // Only null when currentSchema itself is empty (e.g., embedded H2/SQLite without schema)
      schemaToUse = null;
    }

    String tableToUse =
        req.tableQuoted
            ? req.rawTable
            : (storesLower
                ? req.rawTable.toLowerCase(Locale.ROOT)
                : req.rawTable.toUpperCase(Locale.ROOT));

    String escape = safeGetSearchStringEscape(md);
    TableMeta meta = new TableMeta();
    loadColumnsJdbc(md, schemaToUse, tableToUse, req, escape, meta);

    // If explicit unquoted schema had opposite case on target engine, retry opposite case ONLY
    // (NEVER pass schemaPattern=null to scan the entire database dictionary!)
    if (meta.columns.isEmpty()
        && req.explicitSchema != null
        && !req.schemaQuoted
        && schemaToUse != null
        && !schemaToUse.isEmpty()) {
      String altSchema =
          schemaToUse.equals(req.explicitSchema.toUpperCase(Locale.ROOT))
              ? req.explicitSchema.toLowerCase(Locale.ROOT)
              : req.explicitSchema.toUpperCase(Locale.ROOT);
      String altTable =
          req.tableQuoted
              ? req.rawTable
              : (tableToUse.equals(req.rawTable.toUpperCase(Locale.ROOT))
                  ? req.rawTable.toLowerCase(Locale.ROOT)
                  : req.rawTable.toUpperCase(Locale.ROOT));
      if (!altSchema.equals(schemaToUse)) {
        loadColumnsJdbc(md, altSchema, altTable, req, escape, meta);
        if (!meta.columns.isEmpty()) {
          schemaToUse = altSchema;
          tableToUse = altTable;
        }
      }
    }

    if (schemaToUse != null && !schemaToUse.isEmpty()) {
      meta.resolvedSchema = schemaToUse;
    }
    loadPrimaryKeysJdbc(md, schemaToUse, tableToUse, req, meta);
    return meta;
  }

  private static void loadColumnsJdbc(
      DatabaseMetaData md,
      String schemaExact,
      String tableExact,
      TableRequest req,
      String escape,
      TableMeta meta)
      throws Exception {
    String schemaPattern =
        (schemaExact == null || schemaExact.isEmpty())
            ? null
            : escapeJdbcPattern(schemaExact, escape);
    String tablePattern = escapeJdbcPattern(tableExact, escape);

    try (ResultSet rs = md.getColumns(null, schemaPattern, tablePattern, null)) {
      while (rs.next()) {
        String rsTable = rs.getString("TABLE_NAME");
        String rsSchema = rs.getString("TABLE_SCHEM");
        if (!matchesIdentifier(req.rawTable, rsTable, req.tableQuoted)) {
          continue;
        }
        if (schemaExact != null
            && !schemaExact.isEmpty()
            && !matchesIdentifier(schemaExact, rsSchema, req.schemaQuoted)) {
          continue;
        }
        meta.totalColumns++;
        if (meta.columns.size() >= MAX_META_COLUMNS) {
          continue;
        }
        String colName = rs.getString("COLUMN_NAME");
        if (colName == null || colName.isEmpty()) {
          continue;
        }
        String typeName = rs.getString("TYPE_NAME");
        int colSize = rs.getInt("COLUMN_SIZE");
        int scale = safeGetDecimalDigits(rs);
        String remarks = rs.getString("REMARKS");
        Boolean nullable = safeGetJdbcNullable(rs);
        String colDef = normalizeDefaultSnippet(safeGetColumnDef(rs));
        meta.columns.put(
            colName.toUpperCase(Locale.ROOT),
            new ColMeta(
                colName,
                formatTypeWithSize(typeName, colSize, scale),
                remarks,
                nullable,
                colDef,
                ""));
      }
    }
  }

  private static void loadPrimaryKeysJdbc(
      DatabaseMetaData md,
      String schemaExact,
      String tableExact,
      TableRequest req,
      TableMeta meta)
      throws Exception {
    TreeMap<Integer, String> orderedPks = new TreeMap<Integer, String>();
    // Per JDBC spec, getPrimaryKeys accepts literal schema & table names (not LIKE patterns)
    try (ResultSet rs = md.getPrimaryKeys(null, schemaExact, tableExact)) {
      int fallbackSeq = 1000;
      while (rs.next()) {
        if (matchesIdentifier(req.rawTable, rs.getString("TABLE_NAME"), req.tableQuoted)
            && (schemaExact == null
                || schemaExact.isEmpty()
                || matchesIdentifier(schemaExact, rs.getString("TABLE_SCHEM"), req.schemaQuoted))) {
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
    for (String pkCol : orderedPks.values()) {
      if (pkCol != null && !meta.primaryKeys.contains(pkCol)) {
        meta.primaryKeys.add(pkCol);
      }
    }
  }

  private static boolean matchesIdentifier(String expected, String actual, boolean caseSensitive) {
    if (expected == null || actual == null) {
      return false;
    }
    return caseSensitive ? expected.equals(actual) : expected.equalsIgnoreCase(actual);
  }

  private static boolean safeStoresLowerCase(DatabaseMetaData md) {
    try {
      return md.storesLowerCaseIdentifiers();
    } catch (Throwable ignored) {
      return false;
    }
  }

  private static String safeGetSearchStringEscape(DatabaseMetaData md) {
    try {
      String esc = md.getSearchStringEscape();
      return esc == null ? "" : esc;
    } catch (Throwable ignored) {
      return "";
    }
  }

  static String escapeJdbcPattern(String literal, String escape) {
    if (literal == null || literal.isEmpty() || escape == null || escape.isEmpty()) {
      return literal;
    }
    StringBuilder sb = new StringBuilder(literal.length() + 4);
    for (int i = 0; i < literal.length(); i++) {
      if (literal.startsWith(escape, i)) {
        sb.append(escape).append(escape);
        i += escape.length() - 1;
      } else {
        char c = literal.charAt(i);
        if (c == '_' || c == '%') {
          sb.append(escape).append(c);
        } else {
          sb.append(c);
        }
      }
    }
    return sb.toString();
  }

  private static int safeGetDecimalDigits(ResultSet rs) {
    try {
      int scale = rs.getInt("DECIMAL_DIGITS");
      return rs.wasNull() ? 0 : scale;
    } catch (Exception ignored) {
      return 0;
    }
  }

  private static Boolean safeGetJdbcNullable(ResultSet rs) {
    try {
      String isNullable = rs.getString("IS_NULLABLE");
      if (isNullable != null && !isNullable.trim().isEmpty()) {
        if ("YES".equalsIgnoreCase(isNullable.trim())) {
          return Boolean.TRUE;
        }
        if ("NO".equalsIgnoreCase(isNullable.trim())) {
          return Boolean.FALSE;
        }
      }
      int nullable = rs.getInt("NULLABLE");
      if (!rs.wasNull()) {
        if (nullable == DatabaseMetaData.columnNoNulls) {
          return Boolean.FALSE;
        }
        if (nullable == DatabaseMetaData.columnNullable) {
          return Boolean.TRUE;
        }
      }
    } catch (Throwable ignored) {
    }
    return null;
  }

  private static String safeGetColumnDef(ResultSet rs) {
    try {
      return rs.getString("COLUMN_DEF");
    } catch (Throwable ignored) {
      return null;
    }
  }

  public JsonObject formatTableMeta(
      String table, TableMeta ora, TableMeta gau, String mode, Set<String> sqlTokens) {
    boolean defaultComments = "full".equals(mode);
    return formatTableMeta(table, ora, gau, mode, sqlTokens, defaultComments, true);
  }

  public JsonObject formatTableMeta(
      String table,
      TableMeta ora,
      TableMeta gau,
      String mode,
      Set<String> sqlTokens,
      boolean includeComments,
      boolean onlyIncompatible) {
    Set<String> tokens = sqlTokens == null ? Collections.<String>emptySet() : sqlTokens;

    if ("full".equals(mode)) {
      return jo(
          "table",
          table,
          "source",
          formatSingleSideFull(ora, includeComments),
          "target",
          formatSingleSideFull(gau, includeComments));
    }

    if ("referenced".equals(mode)) {
      JsonArray matchedCols = new JsonArray();
      Set<String> allKeys = new LinkedHashSet<String>(ora.columns.keySet());
      allKeys.addAll(gau.columns.keySet());
      int equivalentTypeCount = 0;
      for (String k : allKeys) {
        if (!tokens.contains(k)) {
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
        if (oc != null && gc != null) {
          ColumnDiffResult diff = compareColumns(oc, gc);
          if (diff.typeCategory == DiffCategory.DIALECT_EQUIVALENT) {
            equivalentTypeCount++;
          }
          if (diff.hasActionableDiff() || (!onlyIncompatible && diff.hasAnyDiff())) {
            row.addProperty("category", diff.primaryCategory());
            row.addProperty("severity", diff.severity);
            if (!diff.reason.isEmpty()) {
              row.addProperty("reason", diff.reason);
            }
            if (diff.nullabilityDiff) {
              row.addProperty("oracleNullable", oc.nullable.booleanValue());
              row.addProperty("gaussNullable", gc.nullable.booleanValue());
            }
            if (diff.defaultDiff) {
              row.addProperty("oracleDefault", oc.defaultValue);
              row.addProperty("gaussDefault", gc.defaultValue);
            }
          }
        }
        if (includeComments) {
          String comment =
              (oc != null && !oc.comment.isEmpty())
                  ? oc.comment
                  : (gc != null ? gc.comment : "");
          if (!comment.isEmpty()) {
            row.addProperty("comment", comment);
          }
        }
        matchedCols.add(row);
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
              "equivalentTypeCount",
              equivalentTypeCount,
              "referencedColumns",
              matchedCols);
      appendSideTableSummary(out, ora, gau);
      return out;
    }

    // Default: "diff" mode — Oracle <-> GaussDB equivalence normalization + minimal tokens for 128k models
    JsonArray onlyInOracle = new JsonArray();
    JsonArray onlyInGauss = new JsonArray();
    JsonArray typeDiffs = new JsonArray();
    List<String> commonCompact = new ArrayList<String>();
    List<String> commonRefCompact = new ArrayList<String>();
    int equivalentTypeCount = 0;

    for (Map.Entry<String, ColMeta> e : ora.columns.entrySet()) {
      String k = e.getKey();
      ColMeta oc = e.getValue();
      ColMeta gc = gau.columns.get(k);
      if (gc == null) {
        onlyInOracle.add(oc.toJson(includeComments));
        continue;
      }

      ColumnDiffResult diff = compareColumns(oc, gc);
      if (diff.typeCategory == DiffCategory.DIALECT_EQUIVALENT) {
        equivalentTypeCount++;
      }

      boolean reportDiff =
          diff.hasActionableDiff() || (!onlyIncompatible && diff.hasAnyDiff());
      if (reportDiff) {
        JsonObject diffObj =
            jo(
                "name",
                oc.name,
                "oracleType",
                oc.type,
                "gaussType",
                gc.type,
                "category",
                diff.primaryCategory(),
                "severity",
                diff.severity);
        if (!diff.reason.isEmpty()) {
          diffObj.addProperty("reason", diff.reason);
        }
        if (diff.nullabilityDiff) {
          diffObj.addProperty("oracleNullable", oc.nullable.booleanValue());
          diffObj.addProperty("gaussNullable", gc.nullable.booleanValue());
        }
        if (diff.defaultDiff) {
          diffObj.addProperty("oracleDefault", oc.defaultValue);
          diffObj.addProperty("gaussDefault", gc.defaultValue);
        }
        if (includeComments) {
          if (!oc.comment.isEmpty()) {
            diffObj.addProperty("comment", oc.comment);
          } else if (!gc.comment.isEmpty()) {
            diffObj.addProperty("comment", gc.comment);
          }
        }
        typeDiffs.add(diffObj);
      } else {
        String compactStr = oc.name + ":" + oc.type;
        commonCompact.add(compactStr);
        if (tokens.contains(k)) {
          commonRefCompact.add(compactStr);
        }
      }
    }
    for (Map.Entry<String, ColMeta> e : gau.columns.entrySet()) {
      if (!ora.columns.containsKey(e.getKey())) {
        onlyInGauss.add(e.getValue().toJson(includeComments));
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
            commonCompact.size(),
            "equivalentTypeCount",
            equivalentTypeCount);

    if (commonCompact.size() <= COMMON_COL_INLINE_LIMIT) {
      out.add("commonColumns", McpBudgetGuard.G_MCP.toJsonTree(commonCompact));
    } else {
      out.add("referencedCommonColumns", McpBudgetGuard.G_MCP.toJsonTree(commonRefCompact));
      out.addProperty("omittedCommonCols", commonCompact.size() - commonRefCompact.size());
      out.addProperty("note", "宽表已自动折叠未引用相同列；如需全量请传 mode='full'");
    }
    appendSideTableSummary(out, ora, gau);
    return out;
  }

  private static JsonObject formatSingleSideFull(TableMeta meta, boolean includeComments) {
    JsonObject side =
        jo(
            "columns",
            toColJsonArray(meta.columns.values(), includeComments),
            "primaryKey",
            meta.primaryKeys);
    if (!meta.tableType.isEmpty()) {
      side.addProperty("tableType", meta.tableType);
    }
    if (meta.estimatedRows != null) {
      side.addProperty("estimatedRows", meta.estimatedRows.longValue());
    }
    if (includeComments && !meta.tableComment.isEmpty()) {
      side.addProperty("tableComment", meta.tableComment);
    }
    if (!meta.indexes.isEmpty()) {
      JsonArray idxArr = new JsonArray();
      for (IndexMeta idx : meta.indexes) {
        idxArr.add(idx.toJson());
      }
      side.add("indexes", idxArr);
    }
    if (meta.isColumnsTruncated()) {
      side.addProperty("columnsTruncated", true);
      side.addProperty("totalColumns", meta.effectiveTotalColumns());
    }
    if (meta.resolvedFromSynonym) {
      side.addProperty("resolvedFromSynonym", true);
      if (!meta.synonymTarget.isEmpty()) {
        side.addProperty("synonymTarget", meta.synonymTarget);
      }
      if (!meta.dbLink.isEmpty()) {
        side.addProperty("dbLink", meta.dbLink);
      }
    }
    if (meta.notFound) {
      side.addProperty("notFound", true);
    }
    return side;
  }

  private static void appendSideTableSummary(JsonObject out, TableMeta ora, TableMeta gau) {
    boolean oraTrunc = ora.isColumnsTruncated();
    boolean gauTrunc = gau.isColumnsTruncated();
    if (oraTrunc || gauTrunc) {
      out.addProperty("columnsTruncated", true);
      out.addProperty(
          "totalColumns", Math.max(ora.effectiveTotalColumns(), gau.effectiveTotalColumns()));
      if (oraTrunc) {
        out.addProperty("oracleTotalColumns", ora.effectiveTotalColumns());
      }
      if (gauTrunc) {
        out.addProperty("gaussTotalColumns", gau.effectiveTotalColumns());
      }
    }
    if (!ora.tableType.isEmpty()) {
      out.addProperty("oracleTableType", ora.tableType);
    }
    if (!gau.tableType.isEmpty()) {
      out.addProperty("gaussTableType", gau.tableType);
    }
    if (ora.estimatedRows != null) {
      out.addProperty("oracleEstimatedRows", ora.estimatedRows.longValue());
    }
    if (gau.estimatedRows != null) {
      out.addProperty("gaussEstimatedRows", gau.estimatedRows.longValue());
    }
    if (!ora.indexes.isEmpty()) {
      out.add("oracleIndexes", toCompactIndexArray(ora.indexes));
    }
    if (!gau.indexes.isEmpty()) {
      out.add("gaussIndexes", toCompactIndexArray(gau.indexes));
    }
    if (ora.resolvedFromSynonym) {
      out.addProperty("oracleResolvedFromSynonym", true);
      if (!ora.synonymTarget.isEmpty()) {
        out.addProperty("oracleSynonymTarget", ora.synonymTarget);
      }
      if (!ora.dbLink.isEmpty()) {
        out.addProperty("oracleDbLink", ora.dbLink);
      }
    }
    if (gau.resolvedFromSynonym) {
      out.addProperty("gaussResolvedFromSynonym", true);
      if (!gau.synonymTarget.isEmpty()) {
        out.addProperty("gaussSynonymTarget", gau.synonymTarget);
      }
    }
    if (ora.notFound) {
      out.addProperty("oracleNotFound", true);
    }
    if (gau.notFound) {
      out.addProperty("gaussNotFound", true);
    }
  }

  private static JsonArray toCompactIndexArray(List<IndexMeta> indexes) {
    JsonArray arr = new JsonArray();
    for (IndexMeta idx : indexes) {
      arr.add(idx.toCompactString());
    }
    return arr;
  }

  // ==================== Oracle <-> GaussDB Type Equivalence Normalizer ====================

  static ColumnDiffResult compareColumns(ColMeta ora, ColMeta gau) {
    TypeCompareResult typeRes = compareTypes(ora, gau);
    boolean nullDiff =
        ora.nullable != null && gau.nullable != null && !ora.nullable.equals(gau.nullable);
    boolean defDiff = isDefaultValueDifferent(ora.defaultValue, gau.defaultValue);

    String severity = typeRes.severity;
    StringBuilder reason = new StringBuilder();
    if (!typeRes.reason.isEmpty()) {
      reason.append(typeRes.reason);
    }
    if (nullDiff) {
      if (reason.length() > 0) {
        reason.append("; ");
      }
      reason.append(
          Boolean.FALSE.equals(gau.nullable)
              ? "可空性收紧(Oracle可空->GaussDB非空)"
              : "可空性放宽(Oracle非空->GaussDB可空)");
      severity = maxSeverity(severity, "warning");
    }
    if (defDiff) {
      if (reason.length() > 0) {
        reason.append("; ");
      }
      reason.append("默认值定义不一致");
      severity = maxSeverity(severity, "warning");
    }

    return new ColumnDiffResult(
        typeRes.category, nullDiff, defDiff, severity, reason.toString());
  }

  private static String maxSeverity(String a, String b) {
    return severityRank(a) >= severityRank(b) ? a : b;
  }

  private static int severityRank(String s) {
    if ("high".equals(s)) {
      return 3;
    }
    if ("warning".equals(s)) {
      return 2;
    }
    if ("info".equals(s)) {
      return 1;
    }
    return 0;
  }

  private static boolean isDefaultValueDifferent(String oraDef, String gauDef) {
    String a = normalizeDefaultForCompare(oraDef);
    String b = normalizeDefaultForCompare(gauDef);
    return !a.equals(b);
  }

  private static String normalizeDefaultForCompare(String raw) {
    if (raw == null) {
      return "";
    }
    String s = raw.trim();
    if (s.isEmpty()) {
      return "";
    }
    // Strip PG type cast suffix e.g. '0'::character varying, 0::numeric, NULL::text
    s = s.replaceAll("(?i)::[a-z_][\\w\\s()]*$", "").trim();
    while (s.length() >= 2 && s.charAt(0) == '(' && s.charAt(s.length() - 1) == ')') {
      String inner = s.substring(1, s.length() - 1).trim();
      if (hasBalancedParens(inner)) {
        s = inner;
      } else {
        break;
      }
    }
    String lower = s.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    if ("null".equals(lower)) {
      return "";
    }
    if ("sysdate".equals(lower)
        || "systimestamp".equals(lower)
        || "current_timestamp".equals(lower)
        || "now()".equals(lower)
        || "current_date".equals(lower)) {
      return "__NOW__";
    }
    return lower;
  }

  private static boolean hasBalancedParens(String s) {
    int depth = 0;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth--;
        if (depth < 0) {
          return false;
        }
      }
    }
    return depth == 0;
  }

  static TypeCompareResult compareTypes(ColMeta oraCol, ColMeta gauCol) {
    String oraRaw = oraCol.type == null ? "" : oraCol.type.trim();
    String gauRaw = gauCol.type == null ? "" : gauCol.type.trim();
    if (oraRaw.equalsIgnoreCase(gauRaw)) {
      return new TypeCompareResult(DiffCategory.EXACT, "none", "");
    }

    ParsedType ora = parseType(oraRaw, oraCol.charUsed);
    ParsedType gau = parseType(gauRaw, gauCol.charUsed);

    // 1. Variable-length string family
    if (ora.family == TypeFamily.STRING_VAR && gau.family == TypeFamily.STRING_VAR) {
      if (ora.length != null && gau.length != null) {
        if (gau.length.intValue() < ora.length.intValue()) {
          return new TypeCompareResult(
              DiffCategory.PRECISION_SHRINK,
              "warning",
              "字符串长度变小(" + ora.length + "->" + gau.length + ")");
        }
        // Oracle CHAR semantics vs target BYTE semantics / GaussDB A-mode varchar2 byte semantics
        boolean targetByteSemantics =
            gau.byteSemantics
                || (gau.rawUpper.startsWith("VARCHAR2") && !gau.charSemantics);
        if (ora.charSemantics
            && targetByteSemantics
            && gau.length.intValue() < ora.length.intValue() * 3) {
          return new TypeCompareResult(
              DiffCategory.PRECISION_SHRINK,
              "warning",
              "Oracle CHAR 语义遇字节长度(" + gauRaw + ")可能发生多字节字符截断");
        }
      }
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价字符串类型");
    }

    // VARCHAR2 -> TEXT/CLOB is safe widening
    if (ora.family == TypeFamily.STRING_VAR && gau.family == TypeFamily.TEXT_CLOB) {
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "变长串平滑扩宽为文本类型");
    }
    // CLOB -> VARCHAR(n) is precision shrink
    if (ora.family == TypeFamily.TEXT_CLOB && gau.family == TypeFamily.STRING_VAR) {
      return new TypeCompareResult(DiffCategory.PRECISION_SHRINK, "warning", "CLOB 缩窄为有界字符串");
    }

    // 2. Fixed-length string family (CHAR/NCHAR <-> bpchar/character)
    if (ora.family == TypeFamily.STRING_FIXED && gau.family == TypeFamily.STRING_FIXED) {
      if (ora.length != null && gau.length != null) {
        if (gau.length.intValue() < ora.length.intValue()) {
          return new TypeCompareResult(
              DiffCategory.PRECISION_SHRINK,
              "warning",
              "定长字符长度变小(" + ora.length + "->" + gau.length + ")");
        }
        if (ora.charSemantics
            && gau.byteSemantics
            && gau.length.intValue() < ora.length.intValue() * 3) {
          return new TypeCompareResult(
              DiffCategory.PRECISION_SHRINK,
              "warning",
              "Oracle CHAR 语义遇字节定长可能截断多字节字符");
        }
      }
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价定长字符类型");
    }

    // 3. CLOB / TEXT family
    if (ora.family == TypeFamily.TEXT_CLOB && gau.family == TypeFamily.TEXT_CLOB) {
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价大文本类型");
    }

    // 4. BLOB / BYTEA / RAW family
    if (ora.family == TypeFamily.BINARY_BLOB && gau.family == TypeFamily.BINARY_BLOB) {
      if (ora.length != null && gau.length != null && gau.length.intValue() < ora.length.intValue()) {
        return new TypeCompareResult(
            DiffCategory.PRECISION_SHRINK,
            "warning",
            "二进制长度变小(" + ora.length + "->" + gau.length + ")");
      }
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价二进制类型");
    }

    // 5. Numeric family (NUMBER / NUMERIC / DECIMAL / INTEGER / BIGINT / SMALLINT)
    if (ora.family == TypeFamily.NUMERIC && gau.family == TypeFamily.NUMERIC) {
      return compareNumericTypes(ora, gau);
    }

    // 6. Floating point family
    if (ora.family == TypeFamily.FLOAT && gau.family == TypeFamily.FLOAT) {
      if (ora.floatBits > gau.floatBits) {
        return new TypeCompareResult(
            DiffCategory.PRECISION_SHRINK, "warning", "浮点精度变小");
      }
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价浮点类型");
    }
    // Oracle FLOAT(126)/FLOAT <-> GaussDB numeric is safe numeric representation
    if (ora.family == TypeFamily.FLOAT && gau.family == TypeFamily.NUMERIC && gau.unboundedNumeric) {
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "浮点映射为无界数值");
    }

    // 7. DATE family (Oracle DATE <-> GaussDB date or timestamp(0) without time zone)
    if (ora.family == TypeFamily.DATE && gau.family == TypeFamily.DATE) {
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价日期类型");
    }
    if (ora.family == TypeFamily.DATE
        && gau.family == TypeFamily.TIMESTAMP
        && (gau.timestampPrecision == null || gau.timestampPrecision.intValue() == 0)) {
      return new TypeCompareResult(
          DiffCategory.DIALECT_EQUIVALENT, "info", "Oracle DATE 与 timestamp(0) 等价");
    }

    // 8. TIMESTAMP family (without time zone)
    if (ora.family == TypeFamily.TIMESTAMP && gau.family == TypeFamily.TIMESTAMP) {
      int oraP = ora.timestampPrecision != null ? ora.timestampPrecision.intValue() : 6;
      int gauP = gau.timestampPrecision != null ? gau.timestampPrecision.intValue() : 6;
      if (oraP == gauP) {
        return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价时间戳类型");
      }
      if (gauP < oraP) {
        return new TypeCompareResult(
            DiffCategory.PRECISION_SHRINK,
            "warning",
            "TIMESTAMP 小数秒精度变小(" + oraP + "->" + gauP + ")");
      }
      return new TypeCompareResult(
          DiffCategory.DIALECT_EQUIVALENT,
          "info",
          "TIMESTAMP 小数秒精度安全扩宽(" + oraP + "->" + gauP + ")");
    }

    // 9. TIMESTAMP WITH TIME ZONE family
    if (ora.family == TypeFamily.TIMESTAMP_TZ && gau.family == TypeFamily.TIMESTAMP_TZ) {
      int oraP = ora.timestampPrecision != null ? ora.timestampPrecision.intValue() : 6;
      int gauP = gau.timestampPrecision != null ? gau.timestampPrecision.intValue() : 6;
      if (oraP == gauP) {
        return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价带时区时间戳");
      }
      if (gauP < oraP) {
        return new TypeCompareResult(
            DiffCategory.PRECISION_SHRINK,
            "warning",
            "TIMESTAMPTZ 精度变小(" + oraP + "->" + gauP + ")");
      }
      return new TypeCompareResult(
          DiffCategory.DIALECT_EQUIVALENT,
          "info",
          "TIMESTAMPTZ 精度安全扩宽(" + oraP + "->" + gauP + ")");
    }

    // 10. BOOLEAN / UUID / JSON / XML
    if (ora.family != TypeFamily.OTHER && ora.family == gau.family) {
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价类型");
    }

    // Cross-family incompatibility (e.g. DATE vs varchar, NUMBER vs varchar, CHAR vs varchar, TIMESTAMP vs TIMESTAMPTZ)
    return new TypeCompareResult(
        DiffCategory.INCOMPATIBLE,
        "high",
        "类型跨大类不兼容(" + oraRaw + " vs " + gauRaw + ")");
  }

  private static TypeCompareResult compareNumericTypes(ParsedType ora, ParsedType gau) {
    // Unconstrained NUMBER vs unconstrained numeric/decimal
    if (ora.unboundedNumeric && gau.unboundedNumeric) {
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价无界数值类型");
    }
    // Unconstrained NUMBER vs constrained integer/numeric -> potential decimal/precision loss
    if (ora.unboundedNumeric && !gau.unboundedNumeric) {
      if (gau.isIntegerType) {
        return new TypeCompareResult(
            DiffCategory.PRECISION_SHRINK, "warning", "无界 NUMBER 映射为整型可能丢失小数或溢出");
      }
      if (gau.scale != null && gau.scale.intValue() == 0) {
        return new TypeCompareResult(
            DiffCategory.PRECISION_SHRINK, "warning", "无界 NUMBER 映射为定点数可能截断精度");
      }
      return new TypeCompareResult(
          DiffCategory.PRECISION_SHRINK, "warning", "无界 NUMBER 映射为有界数值需复核范围");
    }
    // Constrained numeric -> unconstrained numeric is safe widening
    if (!ora.unboundedNumeric && gau.unboundedNumeric) {
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "数值平滑映射为无界 numeric");
    }

    // Oracle INTEGER / NUMBER(*,0) <-> integer / int4 / bigint / int8 / numeric(38,0)
    if (ora.isOracleUnboundedInt) {
      int gauScale = gau.scale == null ? 0 : gau.scale.intValue();
      if (gauScale == 0 && gau.precision != null && gau.precision.intValue() >= 10) {
        return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价整型");
      }
      if (gauScale != 0) {
        return new TypeCompareResult(
            DiffCategory.INCOMPATIBLE, "high", "整型与带小数数值标度不一致");
      }
      return new TypeCompareResult(DiffCategory.PRECISION_SHRINK, "warning", "目标整数精度变小");
    }

    int oraScale = ora.scale == null ? 0 : ora.scale.intValue();
    int gauScale = gau.scale == null ? 0 : gau.scale.intValue();

    // Scale mismatch checks
    if (oraScale > 0 && gau.isIntegerType) {
      return new TypeCompareResult(
          DiffCategory.PRECISION_SHRINK,
          "warning",
          "小数类型(" + ora.rawUpper + ")映射为整型将丢失小数位");
    }
    if (oraScale != gauScale) {
      if (gauScale < oraScale) {
        return new TypeCompareResult(
            DiffCategory.PRECISION_SHRINK,
            "warning",
            "小数标度变小(scale " + oraScale + "->" + gauScale + ")");
      }
      if (ora.precision != null && gau.precision != null) {
        int oraIntDigits = ora.precision.intValue() - oraScale;
        int gauIntDigits = gau.precision.intValue() - gauScale;
        if (gauIntDigits >= oraIntDigits) {
          return new TypeCompareResult(
              DiffCategory.PRECISION_WIDEN,
              "warning",
              "小数标度扩宽(scale " + oraScale + "->" + gauScale + "，整数位未缩窄)");
        }
        return new TypeCompareResult(
            DiffCategory.PRECISION_SHRINK,
            "warning",
            "整数位宽变小("
                + oraIntDigits
                + "->"
                + gauIntDigits
                + ")且小数标度变化(scale "
                + oraScale
                + "->"
                + gauScale
                + ")");
      }
      return new TypeCompareResult(
          DiffCategory.PRECISION_WIDEN,
          "warning",
          "小数标度扩宽(scale " + oraScale + "->" + gauScale + ")");
    }

    // Same scale (both 0 or both equal non-zero)
    if (ora.precision != null && gau.precision != null) {
      // Special standard equivalence: Oracle INTEGER (precision=10 or 38) <-> int4/integer/numeric(38,0)
      if (ora.isIntegerType && gau.isIntegerType) {
        if (gau.precision.intValue() < ora.precision.intValue()) {
          return new TypeCompareResult(
              DiffCategory.PRECISION_SHRINK,
              "warning",
              "整型位宽变小(" + ora.rawUpper + "->" + gau.rawUpper + ")");
        }
        return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价整型");
      }
      // NUMBER(10)/NUMBER(10,0) <-> integer/int4/numeric(10,0)
      // NUMBER(19)/NUMBER(19,0) <-> bigint/int8/numeric(19,0)
      if (gau.precision.intValue() < ora.precision.intValue()) {
        return new TypeCompareResult(
            DiffCategory.PRECISION_SHRINK,
            "warning",
            "数值精度变小(" + ora.precision + "->" + gau.precision + ")");
      }
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价数值类型");
    }

    return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价数值类型");
  }

  private static ParsedType parseType(String raw, String charUsedHint) {
    String upper = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
    ParsedType pt = new ParsedType(upper);

    if (upper.isEmpty()) {
      pt.family = TypeFamily.OTHER;
      return pt;
    }

    // Timestamp with/without timezone
    if (upper.startsWith("TIMESTAMP") || upper.equals("TIMESTAMPTZ")) {
      boolean hasTz =
          upper.contains("WITH TIME ZONE")
              || upper.contains("WITH LOCAL TIME ZONE")
              || upper.equals("TIMESTAMPTZ");
      pt.family = hasTz ? TypeFamily.TIMESTAMP_TZ : TypeFamily.TIMESTAMP;
      Matcher m = TIMESTAMP_PREC_PATTERN.matcher(upper);
      if (m.find()) {
        try {
          pt.timestampPrecision = Integer.valueOf(Integer.parseInt(m.group(1)));
        } catch (NumberFormatException ignored) {
        }
      }
      return pt;
    }

    if (upper.equals("DATE")) {
      pt.family = TypeFamily.DATE;
      return pt;
    }

    // Variable-length string types
    if (upper.startsWith("VARCHAR2")
        || upper.startsWith("NVARCHAR2")
        || upper.startsWith("NVARCHAR")
        || upper.startsWith("VARCHAR")
        || upper.startsWith("CHARACTER VARYING")) {
      pt.family = TypeFamily.STRING_VAR;
      parseCharArgs(upper, charUsedHint, pt);
      return pt;
    }

    // Fixed-length string types
    if (upper.equals("CHAR")
        || upper.startsWith("CHAR(")
        || upper.equals("NCHAR")
        || upper.startsWith("NCHAR(")
        || upper.equals("BPCHAR")
        || upper.startsWith("BPCHAR(")
        || upper.equals("CHARACTER")
        || upper.startsWith("CHARACTER(")) {
      pt.family = TypeFamily.STRING_FIXED;
      parseCharArgs(upper, charUsedHint, pt);
      return pt;
    }

    // CLOB / TEXT
    if (upper.equals("CLOB")
        || upper.equals("NCLOB")
        || upper.equals("TEXT")
        || upper.equals("LONG")) {
      pt.family = TypeFamily.TEXT_CLOB;
      return pt;
    }

    // Binary / BLOB / RAW
    if (upper.equals("BLOB")
        || upper.equals("BYTEA")
        || upper.equals("LONG RAW")
        || upper.startsWith("RAW")
        || upper.startsWith("VARBINARY")
        || upper.startsWith("BINARY VARYING")
        || upper.equals("BINARY")
        || upper.startsWith("BINARY(")) {
      pt.family = TypeFamily.BINARY_BLOB;
      Matcher m = CHAR_TYPE_ARGS_PATTERN.matcher(upper);
      if (m.find()) {
        try {
          pt.length = Integer.valueOf(Integer.parseInt(m.group(1)));
        } catch (NumberFormatException ignored) {
        }
      }
      return pt;
    }

    // Floating point
    if (upper.equals("BINARY_FLOAT") || upper.equals("REAL") || upper.equals("FLOAT4")) {
      pt.family = TypeFamily.FLOAT;
      pt.floatBits = 32;
      return pt;
    }
    if (upper.equals("BINARY_DOUBLE")
        || upper.equals("DOUBLE PRECISION")
        || upper.equals("DOUBLE")
        || upper.equals("FLOAT8")
        || upper.startsWith("FLOAT")) {
      pt.family = TypeFamily.FLOAT;
      pt.floatBits = 64;
      Matcher m = CHAR_TYPE_ARGS_PATTERN.matcher(upper);
      if (m.find()) {
        try {
          int bits = Integer.parseInt(m.group(1));
          pt.floatBits = bits <= 24 ? 32 : 64;
        } catch (NumberFormatException ignored) {
        }
      }
      return pt;
    }

    // Integer aliases
    if (upper.equals("TINYINT") || upper.equals("INT1")) {
      pt.family = TypeFamily.NUMERIC;
      pt.isIntegerType = true;
      pt.precision = Integer.valueOf(3);
      pt.scale = Integer.valueOf(0);
      return pt;
    }
    if (upper.equals("SMALLINT") || upper.equals("INT2")) {
      pt.family = TypeFamily.NUMERIC;
      pt.isIntegerType = true;
      pt.precision = Integer.valueOf(5);
      pt.scale = Integer.valueOf(0);
      return pt;
    }
    if (upper.equals("INT") || upper.equals("INTEGER") || upper.equals("INT4") || upper.equals("SERIAL")) {
      pt.family = TypeFamily.NUMERIC;
      pt.isIntegerType = true;
      pt.isOracleUnboundedInt = upper.equals("INTEGER");
      pt.precision = Integer.valueOf(10);
      pt.scale = Integer.valueOf(0);
      return pt;
    }
    if (upper.equals("BIGINT") || upper.equals("INT8") || upper.equals("BIGSERIAL")) {
      pt.family = TypeFamily.NUMERIC;
      pt.isIntegerType = true;
      pt.precision = Integer.valueOf(19);
      pt.scale = Integer.valueOf(0);
      return pt;
    }

    // NUMBER / NUMERIC / DECIMAL
    if (upper.startsWith("NUMBER")
        || upper.startsWith("NUMERIC")
        || upper.startsWith("DECIMAL")
        || upper.equals("DEC")
        || upper.startsWith("DEC(")) {
      pt.family = TypeFamily.NUMERIC;
      Matcher m = NUMBER_TYPE_ARGS_PATTERN.matcher(upper);
      if (m.find()) {
        String pStr = m.group(1);
        String sStr = m.group(2);
        int sc = 0;
        if (sStr != null && !sStr.isEmpty()) {
          try {
            sc = Integer.parseInt(sStr);
          } catch (NumberFormatException ignored) {
          }
        }
        pt.scale = Integer.valueOf(sc);
        if ("*".equals(pStr)) {
          pt.precision = Integer.valueOf(38);
          if (sc == 0) {
            pt.isOracleUnboundedInt = true;
          }
        } else {
          try {
            pt.precision = Integer.valueOf(Integer.parseInt(pStr));
          } catch (NumberFormatException ignored) {
          }
        }
      } else {
        pt.unboundedNumeric = true;
      }
      return pt;
    }

    if (upper.equals("BOOLEAN") || upper.equals("BOOL")) {
      pt.family = TypeFamily.BOOLEAN;
      return pt;
    }
    if (upper.equals("UUID")) {
      pt.family = TypeFamily.UUID;
      return pt;
    }
    if (upper.equals("JSON") || upper.equals("JSONB")) {
      pt.family = TypeFamily.JSON;
      return pt;
    }
    if (upper.equals("XML") || upper.equals("XMLTYPE")) {
      pt.family = TypeFamily.XML;
      return pt;
    }
    if (upper.startsWith("INTERVAL")) {
      pt.family = TypeFamily.INTERVAL;
      return pt;
    }

    pt.family = TypeFamily.OTHER;
    return pt;
  }

  private static void parseCharArgs(String upper, String charUsedHint, ParsedType pt) {
    Matcher m = CHAR_TYPE_ARGS_PATTERN.matcher(upper);
    if (m.find()) {
      try {
        pt.length = Integer.valueOf(Integer.parseInt(m.group(1)));
      } catch (NumberFormatException ignored) {
      }
      String unit = m.group(2);
      if ("CHAR".equalsIgnoreCase(unit)) {
        pt.charSemantics = true;
      } else if ("BYTE".equalsIgnoreCase(unit)) {
        pt.byteSemantics = true;
      }
    }
    if (!pt.charSemantics && !pt.byteSemantics && charUsedHint != null) {
      if ("C".equalsIgnoreCase(charUsedHint)) {
        pt.charSemantics = true;
      } else if ("B".equalsIgnoreCase(charUsedHint)) {
        pt.byteSemantics = true;
      }
    }
  }

  // ==================== SQL Table Name Extractor (JSqlParser + Enhanced Regex Fallback) ====================

  /**
   * 分别提取源端与目标端表清单（各自保留显式 Schema 与双引号精确大小写），
   * 按去 Schema 与去引号后的小写表名归并对齐，消除大小写重复查表及跨库 Schema 错配。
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
        } else if (findUnquotedDot(srcSpec) < 0) {
          display = srcSpec;
        } else if (findUnquotedDot(tgtSpec) < 0) {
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
    if (sql == null || sql.trim().isEmpty()) {
      return map;
    }

    String preprocessed = preprocessMyBatisForTableExtraction(sql);
    if (preprocessed.isEmpty()) {
      return map;
    }

    // Primary extractor: JSqlParser + SafeTablesNamesFinder
    List<String> parsedTables = tryExtractTablesWithJSqlParser(preprocessed);
    if (parsedTables != null) {
      for (String rawTbl : parsedTables) {
        addExtractedTable(map, rawTbl);
      }
      return map;
    }

    // Fallback extractor: Enhanced multi-dialect regex (supports comma joins, MERGE USING,
    // quoted identifiers, excludes CTEs and EXTRACT/TRIM/SUBSTRING(... FROM ...))
    List<String> fallbackTables = extractTablesWithEnhancedRegex(preprocessed);
    for (String rawTbl : fallbackTables) {
      addExtractedTable(map, rawTbl);
    }
    return map;
  }

  private static void addExtractedTable(Map<String, String> map, String rawTbl) {
    if (rawTbl == null) {
      return;
    }
    String tbl = rawTbl.trim();
    if (tbl.isEmpty() || !SAFE_TABLE_PATTERN.matcher(tbl).matches()) {
      return;
    }
    String key = shortTableKey(tbl);
    if (key.isEmpty() || SQL_NON_TABLE_KEYWORDS.contains(key.toUpperCase(Locale.ROOT))) {
      return;
    }
    String existing = map.get(key);
    if (existing == null || (findUnquotedDot(existing) < 0 && findUnquotedDot(tbl) >= 0)) {
      map.put(key, tbl);
    }
  }

  static String preprocessMyBatisForTableExtraction(String sql) {
    if (sql == null || sql.trim().isEmpty()) {
      return "";
    }
    String s = sql.replace("<![CDATA[", " ").replace("]]>", " ");
    s = XML_COMMENT_PATTERN.matcher(s).replaceAll(" ");
    s =
        s.replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&");
    // Preserve WHERE/SET semantics for MyBatis <where> / <set> tags so JSqlParser parses cleanly
    s = WHERE_TAG_OPEN_PATTERN.matcher(s).replaceAll(" WHERE ");
    s = SET_TAG_OPEN_PATTERN.matcher(s).replaceAll(" SET ");
    // Handle <foreach open="(" close=")" ...>...</foreach> with balanced parens
    Matcher fm = FOREACH_BLOCK_PATTERN.matcher(s);
    StringBuffer fsb = new StringBuffer();
    while (fm.find()) {
      String attrs = fm.group(1) == null ? "" : fm.group(1);
      String body = fm.group(2) == null ? "" : fm.group(2);
      boolean hasOpenParen = attrs.contains("open=\"(\"") || attrs.contains("open='('");
      boolean hasCloseParen = attrs.contains("close=\")\"") || attrs.contains("close=')'");
      String replacement = (hasOpenParen ? " ( " : " ") + body + (hasCloseParen ? " ) " : " ");
      fm.appendReplacement(fsb, Matcher.quoteReplacement(replacement));
    }
    fm.appendTail(fsb);
    s = fsb.toString();
    // Strip all remaining MyBatis XML tags (<if>, <choose>, <when>, <otherwise>, <trim>, <select>, etc.)
    s = XML_TAG_PATTERN.matcher(s).replaceAll(" ");
    // Replace #{...} and ${...} placeholders with literal 1
    s = MYBATIS_PARAM_PATTERN.matcher(s).replaceAll(" 1 ");
    // Clean up dangling leading AND/OR right after WHERE, or comma right after SET / before WHERE
    s = WHERE_LEADING_LOGIC_PATTERN.matcher(s).replaceAll("WHERE ");
    s = SET_LEADING_COMMA_PATTERN.matcher(s).replaceAll("SET ");
    s = COMMA_BEFORE_WHERE_PATTERN.matcher(s).replaceAll(" ");
    s = s.trim();
    if (s.endsWith(";")) {
      s = s.substring(0, s.length() - 1).trim();
    }
    return s;
  }

  private static List<String> tryExtractTablesWithJSqlParser(String cleanedSql) {
    try {
      Statement stmt = CCJSqlParserUtil.parse(cleanedSql);
      if (stmt == null) {
        return null;
      }
      SafeTablesNamesFinder finder = new SafeTablesNamesFinder();
      List<String> found = finder.getTableList(stmt);
      return found == null ? Collections.<String>emptyList() : found;
    } catch (Throwable t) {
      if (t instanceof OutOfMemoryError || t instanceof ThreadDeath) {
        throw (Error) t;
      }
      return null;
    }
  }

  private static final class SafeTablesNamesFinder extends TablesNamesFinder {
    private final Set<String> normalizedCteNames = new HashSet<String>();

    @Override
    public void visit(WithItem withItem) {
      if (withItem == null) {
        return;
      }
      String name = withItem.getName();
      if (name != null && !name.trim().isEmpty()) {
        normalizedCteNames.add(unquoteIdent(name).toLowerCase(Locale.ROOT));
      }
      if (withItem.getSubSelect() != null) {
        super.visit(withItem);
      }
    }

    @Override
    public void visit(Table tableName) {
      if (tableName == null) {
        return;
      }
      String fq = extractTableName(tableName);
      if (fq == null || fq.trim().isEmpty()) {
        return;
      }
      if (findUnquotedDot(fq) < 0
          && normalizedCteNames.contains(unquoteIdent(fq).toLowerCase(Locale.ROOT))) {
        return;
      }
      super.visit(tableName);
    }

    @Override
    public void visit(Merge merge) {
      if (merge == null) {
        return;
      }
      if (merge.getWithItemsList() != null) {
        for (WithItem item : merge.getWithItemsList()) {
          if (item != null) {
            item.accept(this);
          }
        }
      }
      super.visit(merge);
      if (merge.getOnCondition() != null) {
        merge.getOnCondition().accept(this);
      }
    }

    @Override
    public void visit(UnsupportedStatement unsupportedStatement) {
      // Do not throw UnsupportedOperationException
    }
  }

  private static List<String> extractTablesWithEnhancedRegex(String sql) {
    String stripped = stripCommentsAndNonIdentLiterals(sql);
    String masked = maskFunctionFromClauses(stripped);
    Set<String> cteNames = extractCteNamesFallback(masked);

    List<String> out = new ArrayList<String>();

    // 1. Direct table references: JOIN / UPDATE / INTO / USING
    Matcher direct = DIRECT_TABLE_REF_PATTERN.matcher(masked);
    while (direct.find()) {
      String candidate = direct.group(1);
      if (isValidFallbackTable(candidate, cteNames)) {
        out.add(candidate);
      }
    }

    // 2. FROM clauses including Oracle comma-joins: FROM t_ord o, t_item i, "APP"."T_PAY" p
    Matcher fromMatcher = FROM_KEYWORD_PATTERN.matcher(masked);
    while (fromMatcher.find()) {
      int pos = fromMatcher.end();
      scanFromItemList(masked, pos, cteNames, out);
    }

    return out;
  }

  private static void scanFromItemList(
      String sql, int startPos, Set<String> cteNames, List<String> out) {
    int len = sql.length();
    int pos = startPos;
    while (pos < len) {
      pos = skipWhitespace(sql, pos);
      if (pos >= len) {
        break;
      }
      char c = sql.charAt(pos);
      if (c == ')' || c == ';') {
        break;
      }
      // Subquery or parenthesized join in FROM list: skip balanced parens
      if (c == '(') {
        pos = skipBalancedParens(sql, pos);
        pos = skipOptionalAlias(sql, pos);
      } else {
        // Optional ONLY / LATERAL / TABLE prefix
        String nextWord = peekWord(sql, pos);
        if ("ONLY".equalsIgnoreCase(nextWord)) {
          pos += nextWord.length();
          pos = skipWhitespace(sql, pos);
          nextWord = peekWord(sql, pos);
        }
        if (("LATERAL".equalsIgnoreCase(nextWord) || "TABLE".equalsIgnoreCase(nextWord))) {
          int afterKw = skipWhitespace(sql, pos + nextWord.length());
          if (afterKw < len && sql.charAt(afterKw) == '(') {
            pos = skipBalancedParens(sql, afterKw);
            pos = skipOptionalAlias(sql, pos);
          } else {
            break;
          }
        } else {
          if (nextWord != null && FROM_CLAUSE_STOP_KEYWORDS.contains(nextWord.toUpperCase(Locale.ROOT))) {
            break;
          }
          Matcher identMatcher = QUALIFIED_IDENT_AT_START.matcher(sql.substring(pos));
          if (!identMatcher.find()) {
            break;
          }
          String candidate = identMatcher.group(1);
          pos += identMatcher.end();
          // Skip function calls like FROM my_table_func(...)
          int afterIdent = skipWhitespace(sql, pos);
          if (afterIdent < len && sql.charAt(afterIdent) == '(') {
            pos = skipBalancedParens(sql, afterIdent);
            pos = skipOptionalAlias(sql, pos);
          } else {
            if (isValidFallbackTable(candidate, cteNames)) {
              out.add(candidate);
            }
            pos = skipOptionalAlias(sql, pos);
          }
        }
      }

      pos = skipWhitespace(sql, pos);
      if (pos < len && sql.charAt(pos) == ',') {
        pos++;
        continue;
      }
      break;
    }
  }

  private static int skipOptionalAlias(String sql, int startPos) {
    int len = sql.length();
    int pos = skipWhitespace(sql, startPos);
    if (pos >= len) {
      return pos;
    }
    String w = peekWord(sql, pos);
    if ("AS".equalsIgnoreCase(w)) {
      pos = skipWhitespace(sql, pos + w.length());
      w = peekWord(sql, pos);
      if (w != null && !FROM_CLAUSE_STOP_KEYWORDS.contains(w.toUpperCase(Locale.ROOT))) {
        return pos + w.length();
      }
      return pos;
    }
    if (w != null && !FROM_CLAUSE_STOP_KEYWORDS.contains(w.toUpperCase(Locale.ROOT))) {
      return pos + w.length();
    }
    return pos;
  }

  private static String peekWord(String sql, int pos) {
    int len = sql.length();
    if (pos >= len) {
      return null;
    }
    if (sql.charAt(pos) == '"') {
      int end = sql.indexOf('"', pos + 1);
      return end > pos ? sql.substring(pos, end + 1) : null;
    }
    char c = sql.charAt(pos);
    if (!(Character.isLetter(c) || c == '_')) {
      return null;
    }
    int end = pos + 1;
    while (end < len) {
      char ch = sql.charAt(end);
      if (Character.isLetterOrDigit(ch) || ch == '_' || ch == '$') {
        end++;
      } else {
        break;
      }
    }
    return sql.substring(pos, end);
  }

  private static int skipWhitespace(String sql, int pos) {
    int len = sql.length();
    while (pos < len && Character.isWhitespace(sql.charAt(pos))) {
      pos++;
    }
    return pos;
  }

  private static int skipBalancedParens(String sql, int openPos) {
    int len = sql.length();
    int depth = 0;
    int i = openPos;
    while (i < len) {
      char c = sql.charAt(i);
      if (c == '"') {
        i++;
        while (i < len && sql.charAt(i) != '"') {
          i++;
        }
      } else if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth--;
        if (depth <= 0) {
          return i + 1;
        }
      }
      i++;
    }
    return len;
  }

  private static boolean isValidFallbackTable(String candidate, Set<String> cteNames) {
    if (candidate == null || candidate.trim().isEmpty()) {
      return false;
    }
    String tbl = candidate.trim();
    if (!SAFE_TABLE_PATTERN.matcher(tbl).matches()) {
      return false;
    }
    String shortKey = shortTableKey(tbl);
    if (SQL_NON_TABLE_KEYWORDS.contains(shortKey.toUpperCase(Locale.ROOT))) {
      return false;
    }
    if (findUnquotedDot(tbl) < 0 && cteNames.contains(shortKey)) {
      return false;
    }
    return true;
  }

  /**
   * 剥离 SQL 注释（支持嵌套块注释、行注释）及单引号/美元引号字面量，但保留双引号标识符 "..."。
   */
  private static String stripCommentsAndNonIdentLiterals(String sql) {
    if (sql == null || sql.isEmpty()) {
      return "";
    }
    int len = sql.length();
    StringBuilder out = new StringBuilder(len);
    int i = 0;
    while (i < len) {
      char c = sql.charAt(i);
      if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
        out.append(' ');
        i += 2;
        int depth = 1;
        while (i < len && depth > 0) {
          if (sql.charAt(i) == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
            depth++;
            i += 2;
          } else if (sql.charAt(i) == '*' && i + 1 < len && sql.charAt(i + 1) == '/') {
            depth--;
            i += 2;
          } else {
            i++;
          }
        }
      } else if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
        out.append(' ');
        i += 2;
        while (i < len && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
          i++;
        }
      } else if (c == '\'') {
        out.append("''");
        i++;
        while (i < len) {
          if (sql.charAt(i) == '\'') {
            if (i + 1 < len && sql.charAt(i + 1) == '\'') {
              i += 2;
              continue;
            }
            i++;
            break;
          }
          i++;
        }
      } else if (c == '$') {
        int tagEnd = findDollarQuoteEnd(sql, i);
        if (tagEnd > i) {
          String tag = sql.substring(i, tagEnd + 1);
          int closePos = sql.indexOf(tag, tagEnd + 1);
          if (closePos >= 0) {
            out.append("''");
            i = closePos + tag.length();
          } else {
            out.append(c);
            i++;
          }
        } else {
          out.append(c);
          i++;
        }
      } else if (c == '"') {
        // Preserve double-quoted identifiers verbatim
        int start = i;
        i++;
        while (i < len) {
          if (sql.charAt(i) == '"') {
            if (i + 1 < len && sql.charAt(i + 1) == '"') {
              i += 2;
              continue;
            }
            i++;
            break;
          }
          i++;
        }
        out.append(sql, start, i);
      } else {
        out.append(c);
        i++;
      }
    }
    return out.toString();
  }

  private static int findDollarQuoteEnd(String sql, int start) {
    int len = sql.length();
    int j = start + 1;
    if (j < len && sql.charAt(j) == '$') {
      return j;
    }
    if (j < len && (Character.isLetter(sql.charAt(j)) || sql.charAt(j) == '_')) {
      j++;
      while (j < len
          && (Character.isLetterOrDigit(sql.charAt(j)) || sql.charAt(j) == '_')) {
        j++;
      }
      if (j < len && sql.charAt(j) == '$') {
        return j;
      }
    }
    return -1;
  }

  /**
   * 屏蔽 EXTRACT(... FROM ...)、TRIM(... FROM ...)、SUBSTRING(... FROM ...) 括号内的内容，避免误把字段当表名。
   */
  private static String maskFunctionFromClauses(String sql) {
    if (sql == null || sql.isEmpty()) {
      return "";
    }
    char[] chars = sql.toCharArray();
    Matcher m = FUNC_WITH_FROM_PATTERN.matcher(sql);
    while (m.find()) {
      int openParen = m.end() - 1;
      int endPos = skipBalancedParens(sql, openParen);
      for (int i = openParen + 1; i < endPos - 1 && i < chars.length; i++) {
        chars[i] = ' ';
      }
    }
    return new String(chars);
  }

  /**
   * 从 WITH [RECURSIVE] cte1 [(cols)] AS (...), cte2 AS (...) 提取所有 CTE 名称（小写无引号）。
   */
  private static Set<String> extractCteNamesFallback(String sql) {
    Set<String> ctes = new HashSet<String>();
    if (sql == null || sql.isEmpty()) {
      return ctes;
    }
    int len = sql.length();
    Matcher wm = WITH_KEYWORD_PATTERN.matcher(sql);
    while (wm.find()) {
      int pos = skipWhitespace(sql, wm.end());
      String maybeRec = peekWord(sql, pos);
      if ("RECURSIVE".equalsIgnoreCase(maybeRec)) {
        pos = skipWhitespace(sql, pos + maybeRec.length());
      }
      while (pos < len) {
        String cteWord = peekWord(sql, pos);
        if (cteWord == null) {
          break;
        }
        String unquoted = unquoteIdent(cteWord);
        if (SQL_NON_TABLE_KEYWORDS.contains(unquoted.toUpperCase(Locale.ROOT))) {
          break;
        }
        pos = skipWhitespace(sql, pos + cteWord.length());
        // Optional column list: cte(a, b)
        if (pos < len && sql.charAt(pos) == '(') {
          pos = skipBalancedParens(sql, pos);
          pos = skipWhitespace(sql, pos);
        }
        String asKw = peekWord(sql, pos);
        if (!"AS".equalsIgnoreCase(asKw)) {
          break;
        }
        pos = skipWhitespace(sql, pos + asKw.length());
        // Optional [NOT] MATERIALIZED (PG 12+)
        String matKw = peekWord(sql, pos);
        if ("NOT".equalsIgnoreCase(matKw)) {
          pos = skipWhitespace(sql, pos + matKw.length());
          matKw = peekWord(sql, pos);
        }
        if ("MATERIALIZED".equalsIgnoreCase(matKw)) {
          pos = skipWhitespace(sql, pos + matKw.length());
        }
        if (pos >= len || sql.charAt(pos) != '(') {
          break;
        }
        ctes.add(unquoted.toLowerCase(Locale.ROOT));
        pos = skipBalancedParens(sql, pos);
        pos = skipWhitespace(sql, pos);
        if (pos < len && sql.charAt(pos) == ',') {
          pos = skipWhitespace(sql, pos + 1);
          continue;
        }
        break;
      }
    }
    return ctes;
  }

  static String shortTableKey(String tableSpec) {
    if (tableSpec == null) {
      return "";
    }
    String t = tableSpec.trim();
    int dot = findUnquotedDot(t);
    String shortName = dot >= 0 ? t.substring(dot + 1).trim() : t;
    return unquoteIdent(shortName).toLowerCase(Locale.ROOT);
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

  static String formatOracleType(
      String dataType,
      int dataLen,
      int charLen,
      Integer precision,
      Integer scale,
      String charUsed) {
    String t = dataType == null ? "" : dataType.trim();
    if (t.isEmpty() || t.contains("(")) {
      return t;
    }
    String upper = t.toUpperCase(Locale.ROOT);
    if (upper.equals("NUMBER") || upper.equals("NUMERIC") || upper.equals("DECIMAL")) {
      if (precision != null && precision.intValue() > 0 && precision.intValue() < 65535) {
        if (scale != null && scale.intValue() != 0) {
          return t + "(" + precision + "," + scale + ")";
        }
        return t + "(" + precision + ")";
      }
      if (precision == null && scale != null) {
        return t + "(*," + scale + ")";
      }
      return t;
    }
    if (upper.equals("FLOAT")) {
      if (precision != null && precision.intValue() > 0 && precision.intValue() < 65535) {
        return t + "(" + precision + ")";
      }
      return t;
    }
    if (upper.equals("RAW")) {
      if (dataLen > 0 && dataLen < 65535) {
        return t + "(" + dataLen + ")";
      }
      return t;
    }
    if (upper.equals("TIMESTAMP")) {
      if (scale != null && scale.intValue() >= 0 && scale.intValue() <= 9) {
        return t + "(" + scale + ")";
      }
      return t;
    }
    if (upper.contains("NVARCHAR") || upper.equals("NCHAR")) {
      int size = charLen > 0 ? charLen : dataLen;
      if (size > 0 && size < 65535) {
        return t + "(" + size + ")";
      }
      return t;
    }
    if (upper.contains("CHAR")) {
      int size = charLen > 0 ? charLen : dataLen;
      if (size > 0 && size < 65535) {
        if ("C".equalsIgnoreCase(charUsed)) {
          return t + "(" + size + " CHAR)";
        }
        return t + "(" + size + ")";
      }
      return t;
    }
    return t;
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
        if (scale != 0) {
          return t + "(" + size + "," + scale + ")";
        }
        return t + "(" + size + ")";
      }
      return t;
    }
    if (isChar && size > 0 && size < 65535) {
      return t + "(" + size + ")";
    }
    if (("RAW".equals(upper) || "FLOAT".equals(upper)) && size > 0 && size < 65535) {
      return t + "(" + size + ")";
    }
    return t;
  }

  private static <K, V> void addToMultiMap(Map<K, List<V>> map, K key, V value) {
    List<V> list = map.get(key);
    if (list == null) {
      list = new ArrayList<V>();
      map.put(key, list);
    }
    list.add(value);
  }

  private static List<String> upperList(List<String> in) {
    List<String> out = new ArrayList<String>(in.size());
    for (String x : in) {
      out.add(x == null ? "" : x.toUpperCase(Locale.ROOT));
    }
    return out;
  }

  private static JsonArray toColJsonArray(Iterable<ColMeta> cols, boolean includeComments) {
    JsonArray arr = new JsonArray();
    for (ColMeta cm : cols) {
      arr.add(cm.toJson(includeComments));
    }
    return arr;
  }

  // ==================== Internal Supporting Types ====================

  private enum TypeFamily {
    STRING_VAR,
    STRING_FIXED,
    TEXT_CLOB,
    BINARY_BLOB,
    NUMERIC,
    FLOAT,
    DATE,
    TIMESTAMP,
    TIMESTAMP_TZ,
    BOOLEAN,
    UUID,
    JSON,
    XML,
    INTERVAL,
    OTHER
  }

  enum DiffCategory {
    EXACT("exact"),
    DIALECT_EQUIVALENT("dialectEquivalent"),
    PRECISION_WIDEN("precisionWiden"),
    PRECISION_SHRINK("precisionShrink"),
    INCOMPATIBLE("incompatible");

    final String label;

    DiffCategory(String label) {
      this.label = label;
    }
  }

  private static final class ParsedType {
    final String rawUpper;
    TypeFamily family = TypeFamily.OTHER;
    Integer length;
    Integer precision;
    Integer scale;
    Integer timestampPrecision;
    boolean charSemantics;
    boolean byteSemantics;
    boolean isIntegerType;
    boolean isOracleUnboundedInt;
    boolean unboundedNumeric;
    int floatBits = 64;

    ParsedType(String rawUpper) {
      this.rawUpper = rawUpper;
    }
  }

  static final class TypeCompareResult {
    final DiffCategory category;
    final String severity;
    final String reason;

    TypeCompareResult(DiffCategory category, String severity, String reason) {
      this.category = category;
      this.severity = severity;
      this.reason = reason;
    }
  }

  static final class ColumnDiffResult {
    final DiffCategory typeCategory;
    final boolean nullabilityDiff;
    final boolean defaultDiff;
    final String severity;
    final String reason;

    ColumnDiffResult(
        DiffCategory typeCategory,
        boolean nullabilityDiff,
        boolean defaultDiff,
        String severity,
        String reason) {
      this.typeCategory = typeCategory;
      this.nullabilityDiff = nullabilityDiff;
      this.defaultDiff = defaultDiff;
      this.severity = severity;
      this.reason = reason;
    }

    boolean hasActionableDiff() {
      return typeCategory == DiffCategory.INCOMPATIBLE
          || typeCategory == DiffCategory.PRECISION_SHRINK
          || typeCategory == DiffCategory.PRECISION_WIDEN
          || nullabilityDiff
          || defaultDiff;
    }

    boolean hasAnyDiff() {
      return typeCategory != DiffCategory.EXACT || nullabilityDiff || defaultDiff;
    }

    String primaryCategory() {
      if (typeCategory == DiffCategory.INCOMPATIBLE
          || typeCategory == DiffCategory.PRECISION_SHRINK
          || typeCategory == DiffCategory.PRECISION_WIDEN) {
        return typeCategory.label;
      }
      if (nullabilityDiff) {
        return "nullabilityDiff";
      }
      if (defaultDiff) {
        return "defaultDiff";
      }
      return typeCategory.label;
    }
  }

  private static final class SingleFlightTask extends FutureTask<TableMeta> {
    SingleFlightTask() {
      super(
          new Callable<TableMeta>() {
            @Override
            public TableMeta call() {
              return null;
            }
          });
    }

    void complete(TableMeta meta) {
      set(meta);
    }

    void completeExceptionally(Throwable t) {
      setException(t);
    }
  }

  private static final class SideCancelContext {
    final AtomicReference<Connection> connRef = new AtomicReference<Connection>();
    final AtomicReference<PreparedStatement> stmtRef = new AtomicReference<PreparedStatement>();
    final AtomicBoolean cancelled = new AtomicBoolean(false);

    void setConnection(Connection con) {
      connRef.set(con);
      if (cancelled.get() && con != null) {
        JdbcConnectionManager.markPoisoned(con);
      }
    }

    void clearConnection() {
      connRef.set(null);
    }

    void setStatement(PreparedStatement ps) {
      stmtRef.set(ps);
      if (cancelled.get() && ps != null) {
        try {
          ps.cancel();
        } catch (Throwable ignored) {
        }
      }
    }

    void clearStatement(PreparedStatement ps) {
      stmtRef.compareAndSet(ps, null);
    }

    boolean isCancelled() {
      return cancelled.get();
    }

    void cancelAndPoison() {
      cancelled.set(true);
      PreparedStatement ps = stmtRef.get();
      if (ps != null) {
        try {
          ps.cancel();
        } catch (Throwable ignored) {
        }
      }
      Connection con = connRef.get();
      if (con != null) {
        JdbcConnectionManager.markPoisoned(con);
      }
    }
  }

  private static final class SideLoadOutcome {
    final boolean isSource;
    final Map<String, TableMeta> tables;
    final Throwable error;

    SideLoadOutcome(boolean isSource, Map<String, TableMeta> tables, Throwable error) {
      this.isSource = isSource;
      this.tables = tables;
      this.error = error;
    }
  }

  private static final class OwnedFlight {
    final String key;
    final SingleFlightTask task;
    volatile String aliasKey;

    OwnedFlight(String key, SingleFlightTask task) {
      this.key = key;
      this.task = task;
    }
  }

  private static final class CachedMeta {
    final TableMeta meta;
    final long cachedAt;
    final long ttlAtPutMs;
    final boolean negative;
    volatile long lastAccessAt;

    CachedMeta(TableMeta meta, long cachedAt, long ttlAtPutMs, boolean negative) {
      this.meta = meta;
      this.cachedAt = cachedAt;
      this.ttlAtPutMs = ttlAtPutMs;
      this.negative = negative;
      this.lastAccessAt = cachedAt;
    }
  }

  private static final class CachedSchema {
    final String schemaLower;
    final long cachedAt;

    CachedSchema(String schemaLower, long cachedAt) {
      this.schemaLower = schemaLower;
      this.cachedAt = cachedAt;
    }
  }

  private static final class CachedCompatParams {
    final JsonObject payload;
    final long cachedAt;

    CachedCompatParams(JsonObject payload, long cachedAt) {
      this.payload = payload;
      this.cachedAt = cachedAt;
    }
  }

  private static final class IndexBuilder {
    final String name;
    final boolean unique;
    final List<String> columns = new ArrayList<String>();

    IndexBuilder(String name, boolean unique) {
      this.name = name;
      this.unique = unique;
    }
  }

  private static final class PgIndexCollector {
    final String name;
    final boolean isPrimary;
    final boolean isUnique;
    final Map<Integer, String> byAttnum = new LinkedHashMap<Integer, String>();
    String indkeyText;

    PgIndexCollector(String name, boolean isPrimary, boolean isUnique) {
      this.name = name;
      this.isPrimary = isPrimary;
      this.isUnique = isUnique;
    }
  }

  private static final class OracleSynonymInfo {
    final String owner;
    final String synonymName;
    final String tableOwner;
    final String tableName;
    final String dbLink;
    final boolean isPublic;

    OracleSynonymInfo(
        String owner,
        String synonymName,
        String tableOwner,
        String tableName,
        String dbLink,
        boolean isPublic) {
      this.owner = owner;
      this.synonymName = synonymName;
      this.tableOwner = tableOwner;
      this.tableName = tableName;
      this.dbLink = dbLink;
      this.isPublic = isPublic;
    }
  }

  private static final class SynonymTargetLink {
    final TableRequest originalReq;
    final TableRequest targetReq;
    final OracleSynonymInfo info;

    SynonymTargetLink(TableRequest originalReq, TableRequest targetReq, OracleSynonymInfo info) {
      this.originalReq = originalReq;
      this.targetReq = targetReq;
      this.info = info;
    }
  }

  private static final class PgSynonymInfo {
    final String synName;
    final String objSchema;
    final String objName;

    PgSynonymInfo(String synName, String objSchema, String objName) {
      this.synName = synName;
      this.objSchema = objSchema;
      this.objName = objName;
    }
  }

  private static final class PgSynonymTargetLink {
    final TableRequest originalReq;
    final TableRequest targetReq;
    final PgSynonymInfo info;

    PgSynonymTargetLink(TableRequest originalReq, TableRequest targetReq, PgSynonymInfo info) {
      this.originalReq = originalReq;
      this.targetReq = targetReq;
      this.info = info;
    }
  }

  private static final class TableRequest {
    final String spec;
    final String explicitSchema;
    final boolean schemaQuoted;
    final String rawTable;
    final boolean tableQuoted;
    final String tableLower;
    String resolvedSchemaKey;

    TableRequest(
        String spec,
        String explicitSchema,
        boolean schemaQuoted,
        String rawTable,
        boolean tableQuoted) {
      this.spec = spec;
      this.explicitSchema =
          (explicitSchema != null && !explicitSchema.isEmpty()) ? explicitSchema : null;
      this.schemaQuoted = schemaQuoted;
      this.rawTable = rawTable;
      this.tableQuoted = tableQuoted;
      this.tableLower = rawTable.toLowerCase(Locale.ROOT);
    }

    String schemaCachePart() {
      if (explicitSchema == null) {
        return "";
      }
      return schemaQuoted ? ("q:" + explicitSchema) : explicitSchema.toLowerCase(Locale.ROOT);
    }

    String tableCachePart() {
      return tableQuoted ? ("q:" + rawTable) : tableLower;
    }

    String lookupKey() {
      return schemaCachePart() + "|" + tableCachePart();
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

  public static final class IndexMeta {
    public final String name;
    public final boolean unique;
    public final List<String> columns;

    public IndexMeta(String name, boolean unique, List<String> columns) {
      this.name = name == null ? "" : name;
      this.unique = unique;
      this.columns =
          columns == null
              ? Collections.<String>emptyList()
              : Collections.unmodifiableList(new ArrayList<String>(columns));
    }

    public JsonObject toJson() {
      return jo("name", name, "unique", unique, "columns", columns);
    }

    public String toCompactString() {
      StringBuilder sb = new StringBuilder();
      if (unique) {
        sb.append("UNIQUE ");
      }
      sb.append(name).append('(');
      for (int i = 0; i < columns.size(); i++) {
        if (i > 0) {
          sb.append(',');
        }
        sb.append(columns.get(i));
      }
      sb.append(')');
      return sb.toString();
    }
  }

  public static final class TableMeta {
    public final Map<String, ColMeta> columns = new LinkedHashMap<String, ColMeta>();
    public final List<String> primaryKeys = new ArrayList<String>();
    public final List<IndexMeta> indexes = new ArrayList<IndexMeta>();
    public String tableType = "";
    public Long estimatedRows;
    public String tableComment = "";
    public int totalColumns = 0;
    public String resolvedSchema = "";
    public boolean resolvedFromSynonym = false;
    public String synonymTarget = "";
    public String dbLink = "";
    public boolean notFound = false;
    public boolean commentsLoaded = true;

    public int effectiveTotalColumns() {
      return Math.max(totalColumns, columns.size());
    }

    public boolean isColumnsTruncated() {
      return totalColumns > MAX_META_COLUMNS && columns.size() < totalColumns;
    }
  }

  public static final class ColMeta {
    public final String name;
    public final String type;
    public final String comment;
    public final Boolean nullable;
    public final String defaultValue;
    public final String charUsed;

    public ColMeta(String name, String type, String comment) {
      this(name, type, comment, null, "", "");
    }

    public ColMeta(
        String name,
        String type,
        String comment,
        Boolean nullable,
        String defaultValue,
        String charUsed) {
      this.name = name == null ? "" : name;
      this.type = type == null ? "" : type;
      this.comment = comment == null ? "" : comment.trim();
      this.nullable = nullable;
      this.defaultValue = defaultValue == null ? "" : defaultValue.trim();
      this.charUsed = charUsed == null ? "" : charUsed.trim();
    }

    public JsonObject toJson() {
      return toJson(true);
    }

    public JsonObject toJson(boolean includeComments) {
      JsonObject o = new JsonObject();
      o.addProperty("name", name);
      o.addProperty("type", type);
      if (Boolean.FALSE.equals(nullable)) {
        o.addProperty("nullable", false);
      }
      if (!defaultValue.isEmpty()) {
        o.addProperty("default", defaultValue);
      }
      if (includeComments && !comment.isEmpty()) {
        o.addProperty("comment", comment);
      }
      return o;
    }
  }
}
