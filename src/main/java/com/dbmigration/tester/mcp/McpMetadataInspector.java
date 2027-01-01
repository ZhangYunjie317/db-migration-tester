package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.dbmigration.tester.mcp.DialectMetadataLoader.SideCancelContext;
import com.dbmigration.tester.mcp.SqlTableExtractor.TableRequest;
import com.dbmigration.tester.model.DataSourceEntity;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.JdbcExecutionGuard;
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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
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
import javax.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 元数据探查与兼容参数查询统一门面：
 * <ul>
 *   <li>缓存管理（动态 TTL、epoch 失效清理、负缓存、LRU 淘汰与统计）；
 *   <li>表元数据与兼容参数双路 Single-Flight 并发合并与线程池调度（{@code metaExecutor}）；
 *   <li>委托 {@link SqlTableExtractor}、{@link DialectMetadataLoader}、{@link ColumnTypeComparator} 完成核心逻辑。
 * </ul>
 */
@Component
public class McpMetadataInspector {

  private static final Logger log = LoggerFactory.getLogger(McpMetadataInspector.class);

  private static final int MAX_META_TABLES = 5;
  private static final int MAX_META_COLUMNS = DialectMetadataLoader.MAX_META_COLUMNS;
  private static final int POOL_CORE_THREADS = 8;
  private static final int POOL_MAX_THREADS = 16;
  private static final int POOL_QUEUE_CAPACITY = 64;
  private static final long FUTURE_GET_TIMEOUT_SEC = 25L;
  private static final long PARTIAL_DEGRADE_GRACE_MS = 2500L;
  private static final long DEFAULT_CACHE_TTL_MS = 5L * 60L * 1000L;
  private static final long NEGATIVE_CACHE_TTL_MS = 30L * 1000L;
  private static final int MIN_CONFIG_TTL_SECONDS = 30;
  private static final int MAX_CONFIG_TTL_SECONDS = 3600;
  private static final int DEFAULT_MAX_CACHE_ENTRIES = 2000;
  private static final String UNQUALIFIED_GROUP_KEY = "__default__";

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
  private final ConcurrentHashMap<String, FutureTask<JsonObject>> compatInFlight =
      new ConcurrentHashMap<String, FutureTask<JsonObject>>();
  private final AtomicLong globalEpochGen = new AtomicLong(0L);
  private final ConcurrentHashMap<String, Long> localSourceEpochs =
      new ConcurrentHashMap<String, Long>();
  private final ConcurrentHashMap<String, String> lastSeenEpochBySource =
      new ConcurrentHashMap<String, String>();
  private volatile long removedEpochFloor = 0L;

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
   * 消费当前线程最近一次元数据或兼容参数查询的缓存命中状态（true=全部命中，false=发生回源，null=未触发查询）。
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
    for (Iterator<Map.Entry<String, CachedSchema>> it = defaultSchemaCache.entrySet().iterator();
        it.hasNext(); ) {
      Map.Entry<String, CachedSchema> entry = it.next();
      CachedSchema cs = entry.getValue();
      if (cs == null
          || (now - cs.cachedAt >= this.cacheTtlMs)
          || isStaleSourceEpochPairKey(entry.getKey())) {
        defaultSchemaCache.remove(entry.getKey(), cs);
      }
    }
    for (Iterator<Map.Entry<String, CachedCompatParams>> it =
            compatParamsCache.entrySet().iterator();
        it.hasNext(); ) {
      Map.Entry<String, CachedCompatParams> entry = it.next();
      CachedCompatParams cc = entry.getValue();
      if (cc == null
          || (now - cc.cachedAt >= this.cacheTtlMs)
          || isStaleSourceEpochPairKey(entry.getKey())) {
        compatParamsCache.remove(entry.getKey(), cc);
      }
    }
  }

  private boolean isStaleSourceEpochPairKey(String key) {
    int bar = key.indexOf('|');
    if (bar <= 0 || bar + 1 >= key.length()) {
      return false;
    }
    String sourceId = key.substring(0, bar);
    String embeddedEpoch = key.substring(bar + 1);
    return !embeddedEpoch.equals(effectiveEpochKey(sourceId));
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
    if (!SqlTableExtractor.isSafeTableIdentifier(tbl)) {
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
   * 只读探查数据库兼容性关键参数（Oracle NLS_* 或 GaussDB/openGauss sql_compatibility/search_path 等），带缓存与 Single-Flight。
   */
  public JsonObject inspectCompatParams(DataSourceEntity source) {
    if (source == null || source.getId() == null || source.getId().trim().isEmpty()) {
      return jo("ok", false, "error", "数据源为空");
    }
    return inspectCompatParams(source.getId().trim(), null);
  }

  public JsonObject inspectCompatParams(String sourceId) {
    return inspectCompatParams(sourceId, null);
  }

  public JsonObject inspectCompatParams(String sourceId, JdbcExecutionGuard guard) {
    if (sourceId == null || sourceId.trim().isEmpty()) {
      return jo("ok", false, "error", "缺少 sourceId");
    }
    String sid = sourceId.trim();
    if (DialectMetadataLoader.isGuardCancelled(guard)) {
      return jo("ok", false, "sourceId", sid, "error", "兼容参数探查已取消");
    }

    String epochKey = effectiveEpochKey(sid);
    trackAndPurgeEpochChange(sid, epochKey);
    String cacheKey = sid + "|" + epochKey;

    JsonObject cachedHit = getCachedCompatParams(cacheKey);
    if (cachedHit != null) {
      recordCacheHit(null);
      lastCallCacheHit.set(Boolean.TRUE);
      return cachedHit;
    }

    for (int attempt = 0; attempt < 2; attempt++) {
      if (DialectMetadataLoader.isGuardCancelled(guard)) {
        return jo("ok", false, "sourceId", sid, "error", "兼容参数探查已取消");
      }
      cachedHit = getCachedCompatParams(cacheKey);
      if (cachedHit != null) {
        recordCacheHit(null);
        lastCallCacheHit.set(Boolean.TRUE);
        return cachedHit;
      }

      CompatFlightTask newTask = new CompatFlightTask();
      FutureTask<JsonObject> existing = compatInFlight.putIfAbsent(cacheKey, newTask);
      if (existing == null) {
        JsonObject result = null;
        boolean leaderCancelled = false;
        try {
          cachedHit = getCachedCompatParams(cacheKey);
          if (cachedHit != null) {
            recordCacheHit(null);
            lastCallCacheHit.set(Boolean.TRUE);
            result = cachedHit;
            return result;
          }
          recordCacheMisses(1, null);
          lastCallCacheHit.set(Boolean.FALSE);
          result = loadCompatParamsFromDb(sid, cacheKey, guard);
          leaderCancelled =
              result != null && !b(result, "ok") && DialectMetadataLoader.isGuardCancelled(guard);
          return result;
        } finally {
          compatInFlight.remove(cacheKey, newTask);
          if (leaderCancelled) {
            newTask.completeExceptionally(new CancellationException("兼容参数探查已取消"));
          } else if (result != null) {
            newTask.complete(result);
          } else {
            newTask.complete(jo("ok", false, "sourceId", sid, "error", "兼容参数探查失败"));
          }
        }
      }

      // Follower: join active Single-Flight request without triggering duplicate DB round-trip
      try {
        JsonObject shared = existing.get(FUTURE_GET_TIMEOUT_SEC, TimeUnit.SECONDS);
        if (shared == null) {
          return jo("ok", false, "sourceId", sid, "error", "兼容参数探查失败");
        }
        JsonObject copy = shared.deepCopy();
        if (b(copy, "ok")) {
          copy.addProperty("cached", true);
          recordCacheHit(null);
          lastCallCacheHit.set(Boolean.TRUE);
        }
        return copy;
      } catch (ExecutionException ee) {
        Throwable cause = ee.getCause();
        if (cause instanceof CancellationException
            && !DialectMetadataLoader.isGuardCancelled(guard)
            && attempt == 0) {
          continue;
        }
        String rawErr =
            cause != null && cause.getMessage() != null
                ? cause.getMessage()
                : (ee.getMessage() != null ? ee.getMessage() : ee.toString());
        return jo("ok", false, "sourceId", sid, "error", McpSanitizer.sanitizeError(rawErr));
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        return jo("ok", false, "sourceId", sid, "error", "兼容参数探查已取消");
      } catch (TimeoutException te) {
        return jo("ok", false, "sourceId", sid, "error", "等待并发兼容参数探查超时");
      }
    }
    return jo("ok", false, "sourceId", sid, "error", "兼容参数探查已取消");
  }

  private JsonObject getCachedCompatParams(String cacheKey) {
    CachedCompatParams cached = compatParamsCache.get(cacheKey);
    if (cached == null) {
      return null;
    }
    long now = System.currentTimeMillis();
    if (now - cached.cachedAt < this.cacheTtlMs) {
      JsonObject copy = cached.payload.deepCopy();
      copy.addProperty("cached", true);
      return copy;
    }
    compatParamsCache.remove(cacheKey, cached);
    return null;
  }

  private JsonObject loadCompatParamsFromDb(
      String sid, String cacheKey, JdbcExecutionGuard guard) {
    if (DialectMetadataLoader.isGuardCancelled(guard)) {
      return jo("ok", false, "sourceId", sid, "error", "兼容参数探查已取消");
    }

    JsonObject out = new JsonObject();
    out.addProperty("ok", true);
    out.addProperty("sourceId", sid);
    JsonObject params = new JsonObject();
    JsonArray hints = new JsonArray();

    try (Connection con = jdbcConnectionManager.connect(sid)) {
      if (guard != null) {
        guard.bindConnection(con);
      }
      if (DialectMetadataLoader.isGuardCancelled(guard)) {
        JdbcConnectionManager.markPoisoned(con);
        return jo("ok", false, "sourceId", sid, "error", "兼容参数探查已取消");
      }
      try {
        DatabaseMetaData md = con.getMetaData();
        String productName = md.getDatabaseProductName() == null ? "" : md.getDatabaseProductName();
        String productVersion =
            md.getDatabaseProductVersion() == null ? "" : md.getDatabaseProductVersion();
        String productLower = productName.toLowerCase(Locale.ROOT);
        String urlLower = (md.getURL() == null ? "" : md.getURL()).toLowerCase(Locale.ROOT);
        String currentSchema = DialectMetadataLoader.safeGetSchema(con, productLower);

        out.addProperty("productName", productName);
        out.addProperty("productVersion", productVersion);
        if (!currentSchema.isEmpty()) {
          out.addProperty("currentSchema", currentSchema);
        }

        if (productLower.contains("oracle")) {
          out.addProperty("dialect", "oracle");
          DialectMetadataLoader.queryOracleCompatParams(con, params, hints, out, guard);
        } else if (isDmDialect(productLower, urlLower)) {
          out.addProperty("dialect", "dm");
          queryDmCompatParams(con, params, hints, out, guard);
        } else if (productLower.contains("gauss") || productLower.contains("postgre")) {
          out.addProperty("dialect", productLower.contains("gauss") ? "gaussdb" : "postgresql");
          DialectMetadataLoader.queryPostgresOrGaussCompatParams(con, params, hints, out, guard);
        } else if (productLower.contains("h2")) {
          out.addProperty("dialect", "h2");
        } else {
          out.addProperty("dialect", "other");
        }

        if (DialectMetadataLoader.isGuardCancelled(guard)) {
          JdbcConnectionManager.markPoisoned(con);
          return jo("ok", false, "sourceId", sid, "error", "兼容参数探查已取消");
        }

        out.add("params", params);
        if (hints.size() > 0) {
          out.add("hints", hints);
        }

        if (compatParamsCache.size() > 500) {
          compatParamsCache.clear();
        }
        compatParamsCache.put(
            cacheKey, new CachedCompatParams(out.deepCopy(), System.currentTimeMillis()));
        out.addProperty("cached", false);
        return out;
      } finally {
        if (DialectMetadataLoader.isGuardCancelled(guard)) {
          JdbcConnectionManager.markPoisoned(con);
        }
        if (guard != null) {
          guard.clearStatement(null);
          guard.clearConnection();
        }
      }
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
      return jo("ok", false, "sourceId", sid, "error", "兼容参数探查已取消");
    } catch (Exception e) {
      if (DialectMetadataLoader.isGuardCancelled(guard)) {
        return jo("ok", false, "sourceId", sid, "error", "兼容参数探查已取消");
      }
      String rawErr = e.getMessage() == null ? e.toString() : e.getMessage();
      return jo("ok", false, "sourceId", sid, "error", McpSanitizer.sanitizeError(rawErr));
    }
  }

  private static boolean isDmDialect(String productLower, String urlLower) {
    return productLower.contains("dm dbms")
        || productLower.contains("dameng")
        || "dm".equals(productLower)
        || urlLower.startsWith("jdbc:dm:");
  }

  private static void queryDmCompatParams(
      Connection con, JsonObject params, JsonArray hints, JsonObject out, JdbcExecutionGuard guard)
      throws InterruptedException {
    Map<String, String> values = new LinkedHashMap<String, String>();
    if (DialectMetadataLoader.isGuardCancelled(guard)) {
      JdbcConnectionManager.markPoisoned(con);
      throw new InterruptedException("兼容参数探查已取消");
    }

    String iniSql =
        "SELECT PARA_NAME, PARA_VALUE FROM V$DM_INI "
            + "WHERE PARA_NAME IN ('COMPATIBLE_MODE', 'CASE_SENSITIVE', 'BLANK_PAD_MODE', "
            + "'LENGTH_IN_CHAR', 'CALC_AS_DECIMAL', 'EXCLUDE_RESERVED_WORDS', "
            + "'ENABLE_BACKSLASH_ESCAPE')";
    try (PreparedStatement ps = con.prepareStatement(iniSql)) {
      if (guard != null) {
        guard.bindStatement(ps);
      }
      try {
        ps.setQueryTimeout(15);
      } catch (Throwable ignored) {
      }
      try {
        ps.setFetchSize(200);
      } catch (Throwable ignored) {
      }
      try {
        if (DialectMetadataLoader.isGuardCancelled(guard)) {
          JdbcConnectionManager.markPoisoned(con);
          throw new InterruptedException("兼容参数探查已取消");
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String k = rs.getString(1);
            String v = rs.getString(2);
            if (k != null && v != null) {
              values.put(k.trim(), v.trim());
            }
          }
        }
      } finally {
        if (guard != null) {
          guard.clearStatement(ps);
        }
      }
    } catch (InterruptedException ie) {
      throw ie;
    } catch (Exception e) {
      if (DialectMetadataLoader.isGuardCancelled(guard)) {
        JdbcConnectionManager.markPoisoned(con);
        throw new InterruptedException("兼容参数探查已取消");
      }
      log.debug("DM8 V$DM_INI query skipped: {}", e.getMessage());
    }

    if (DialectMetadataLoader.isGuardCancelled(guard)) {
      JdbcConnectionManager.markPoisoned(con);
      throw new InterruptedException("兼容参数探查已取消");
    }

    if (!values.containsKey("CASE_SENSITIVE")) {
      try (PreparedStatement ps =
          con.prepareStatement("SELECT SF_GET_CASE_SENSITIVE_FLAG() FROM DUAL")) {
        if (guard != null) {
          guard.bindStatement(ps);
        }
        try {
          ps.setQueryTimeout(15);
        } catch (Throwable ignored) {
        }
        try {
          if (DialectMetadataLoader.isGuardCancelled(guard)) {
            JdbcConnectionManager.markPoisoned(con);
            throw new InterruptedException("兼容参数探查已取消");
          }
          try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
              String flag = rs.getString(1);
              if (flag != null && !flag.trim().isEmpty()) {
                values.put("CASE_SENSITIVE", flag.trim());
              }
            }
          }
        } finally {
          if (guard != null) {
            guard.clearStatement(ps);
          }
        }
      } catch (InterruptedException ie) {
        throw ie;
      } catch (Exception e) {
        if (DialectMetadataLoader.isGuardCancelled(guard)) {
          JdbcConnectionManager.markPoisoned(con);
          throw new InterruptedException("兼容参数探查已取消");
        }
        log.debug("DM8 SF_GET_CASE_SENSITIVE_FLAG query skipped: {}", e.getMessage());
      }
    }

    if (DialectMetadataLoader.isGuardCancelled(guard)) {
      JdbcConnectionManager.markPoisoned(con);
      throw new InterruptedException("兼容参数探查已取消");
    }

    if (!out.has("currentSchema")) {
      try (PreparedStatement ps =
          con.prepareStatement("SELECT SYS_CONTEXT('USERENV','CURRENT_SCHEMA') FROM DUAL")) {
        if (guard != null) {
          guard.bindStatement(ps);
        }
        try {
          ps.setQueryTimeout(15);
        } catch (Throwable ignored) {
        }
        try {
          if (DialectMetadataLoader.isGuardCancelled(guard)) {
            JdbcConnectionManager.markPoisoned(con);
            throw new InterruptedException("兼容参数探查已取消");
          }
          try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
              String cs = rs.getString(1);
              if (cs != null && !cs.trim().isEmpty()) {
                out.addProperty("currentSchema", cs.trim());
              }
            }
          }
        } finally {
          if (guard != null) {
            guard.clearStatement(ps);
          }
        }
      } catch (InterruptedException ie) {
        throw ie;
      } catch (Exception e) {
        if (DialectMetadataLoader.isGuardCancelled(guard)) {
          JdbcConnectionManager.markPoisoned(con);
          throw new InterruptedException("兼容参数探查已取消");
        }
      }
    }

    for (Map.Entry<String, String> entry : values.entrySet()) {
      params.addProperty(entry.getKey(), entry.getValue());
    }
    String compatMode = values.get("COMPATIBLE_MODE");
    if (compatMode != null && !compatMode.isEmpty() && !"2".equals(compatMode)) {
      hints.add("DM8 COMPATIBLE_MODE=" + compatMode + "（非 Oracle 兼容模式 2），空串/日期/函数语义可能存在差异");
    }
    if ("1".equals(values.get("LENGTH_IN_CHAR"))) {
      hints.add("DM8 LENGTH_IN_CHAR=1（按字符计长），迁移至目标库需关注多字节字符长度截断风险");
    }
    if ("0".equals(values.get("CASE_SENSITIVE"))) {
      hints.add("DM8 CASE_SENSITIVE=0（大小写不敏感），迁移至大小写敏感目标库需关注标识符与字符串匹配差异");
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
              matched != null || SqlTableExtractor.isTableReferencedInSql(key, combinedSql);
          if (referenced) {
            if (!addedKeys.add(key)) {
              continue;
            }
            requestedPairs.add(SqlTableExtractor.resolveRequestedPair(tbl, key, matched));
          } else {
            require(allowExtraTables, "仅支持查询当前用例关联表: " + tbl);
            TableRequest parsed = SqlTableExtractor.parseTableRequest(tbl);
            String dedupKey = parsed.schemaCachePart() + "." + parsed.tableCachePart();
            if (!addedKeys.add(dedupKey)) {
              continue;
            }
            requestedPairs.add(new TablePair(key, tbl, tbl, tbl));
          }
        } else {
          TableRequest parsed = SqlTableExtractor.parseTableRequest(tbl);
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
    String modeFallbackNote = null;
    if ("referenced".equals(mode) && !hasCaseSql) {
      mode = "diff";
      modeFallbackNote = "未提供 caseId/SQL，mode='referenced' 已自动切换为 diff 模式";
    }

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
                    DialectMetadataLoader.ACTIVE_CANCEL_CTX.set(srcCancelCtx);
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
                      DialectMetadataLoader.ACTIVE_CANCEL_CTX.remove();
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
                    DialectMetadataLoader.ACTIVE_CANCEL_CTX.set(tgtCancelCtx);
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
                      DialectMetadataLoader.ACTIVE_CANCEL_CTX.remove();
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
        boolean graceExpired = siblingGraceDeadlineNanos > 0L && siblingGraceDeadlineNanos < deadlineNanos;
        String timeoutDetail =
            graceExpired
                ? ("单侧已失败，等待另一侧宽限超时（" + PARTIAL_DEGRADE_GRACE_MS + "ms）")
                : ("超过 " + FUTURE_GET_TIMEOUT_SEC + " 秒");
        if (srcFuture != null && !srcDone) {
          srcCancelCtx.cancelAndPoison();
          srcFuture.cancel(true);
          srcErr = new RuntimeException("源库元数据查询超时（" + timeoutDetail + "）");
        }
        if (tgtFuture != null && !tgtDone) {
          tgtCancelCtx.cancelAndPoison();
          tgtFuture.cancel(true);
          tgtErr = new RuntimeException("目标库元数据查询超时（" + timeoutDetail + "）");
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
    if (modeFallbackNote != null && !out.has("note")) {
      out.addProperty("note", modeFallbackNote);
    }
    return out;
  }

  private static String sanitizeThrowableMessage(Throwable t) {
    if (t == null) {
      return "未知元数据查询错误";
    }
    String raw =
        t.getMessage() != null && !t.getMessage().trim().isEmpty() ? t.getMessage() : t.toString();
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
        uniqueRequests.add(SqlTableExtractor.parseTableRequest(spec));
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

    if (!joinedFlights.isEmpty()) {
      long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(FUTURE_GET_TIMEOUT_SEC);
      List<String> retrySpecs = null;
      SideCancelContext myCancelCtx = DialectMetadataLoader.ACTIVE_CANCEL_CTX.get();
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
          boolean leaderCancelled =
              (cause instanceof CancellationException || cause instanceof InterruptedException)
                  && (myCancelCtx == null || !myCancelCtx.isCancelled())
                  && !Thread.currentThread().isInterrupted();
          if (leaderCancelled) {
            if (retrySpecs == null) {
              retrySpecs = new ArrayList<String>();
            }
            retrySpecs.add(req.spec);
            continue;
          }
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
      if (retrySpecs != null && !retrySpecs.isEmpty()) {
        Map<String, TableMeta> retried =
            loadSideTablesSinglePass(
                sourceId, retrySpecs, refresh, includeComments, callHits, callMisses);
        results.putAll(retried);
      }
    }

    return results;
  }

  private Map<String, TableMeta> loadSideTablesSinglePass(
      String sourceId,
      List<String> tableSpecs,
      boolean refresh,
      boolean includeComments,
      AtomicInteger callHits,
      AtomicInteger callMisses)
      throws Exception {
    String epochKey = effectiveEpochKey(sourceId);
    String schemaEpochKey = sourceId + "|" + epochKey;
    Map<String, TableMeta> retryResults = new LinkedHashMap<String, TableMeta>();
    Map<TableRequest, OwnedFlight> retryOwned = new LinkedHashMap<TableRequest, OwnedFlight>();
    String cachedDefaultSchema = refresh ? null : getCachedDefaultSchema(schemaEpochKey);
    for (String spec : tableSpecs) {
      TableRequest req = SqlTableExtractor.parseTableRequest(spec);
      String scopeForFlight =
          req.explicitSchema != null
              ? req.schemaCachePart()
              : (cachedDefaultSchema != null ? cachedDefaultSchema : UNQUALIFIED_GROUP_KEY);
      String flightKey =
          buildFlightKey(
              sourceId, epochKey, scopeForFlight, req.tableCachePart(), refresh, includeComments);
      SingleFlightTask newTask = new SingleFlightTask();
      inFlight.putIfAbsent(flightKey, newTask);
      retryOwned.put(req, new OwnedFlight(flightKey, newTask));
    }
    executeOwnedFlights(
        sourceId,
        epochKey,
        schemaEpochKey,
        refresh,
        includeComments,
        callHits,
        callMisses,
        retryOwned,
        retryResults);
    return retryResults;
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

      SideCancelContext cancelCtx = DialectMetadataLoader.ACTIVE_CANCEL_CTX.get();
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
            String defaultSchema = DialectMetadataLoader.safeGetSchema(con, product);
            defaultSchemaLower = defaultSchema.toLowerCase(Locale.ROOT);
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

          Map<String, List<TableRequest>> byGroup =
              new LinkedHashMap<String, List<TableRequest>>();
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
                    DialectMetadataLoader.batchLoadOracle(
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
                    DialectMetadataLoader.batchLoadPostgresOrGauss(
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

  void evictCacheIfNeeded(long now) {
    if (!evicting.compareAndSet(false, true)) {
      return;
    }
    try {
      purgeExpiredAndStaleMetaEntries(now);
      if (metaCache.size() < maxCacheEntries) {
        return;
      }
      List<EvictionCandidate> candidates = new ArrayList<EvictionCandidate>(metaCache.size());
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

  // ==================== Facade Delegations (100% Backward Compatible) ====================

  public TableMeta loadTableMeta(Connection con, String tableSpec) throws Exception {
    return DialectMetadataLoader.loadTableMeta(con, tableSpec);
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
    return ColumnTypeComparator.formatTableMeta(
        table, ora, gau, mode, sqlTokens, includeComments, onlyIncompatible);
  }

  static ColumnDiffResult compareColumns(ColMeta ora, ColMeta gau) {
    return ColumnTypeComparator.compareColumnMeta(ora, gau);
  }

  static TypeCompareResult compareTypes(ColMeta oraCol, ColMeta gauCol) {
    return ColumnTypeComparator.compareColumnTypes(oraCol, gauCol);
  }

  public static List<TablePair> extractAlignedTables(String oldSql, String newSql) {
    return SqlTableExtractor.extractAlignedTables(oldSql, newSql);
  }

  public static List<String> extractTables(String oldSql, String newSql) {
    return SqlTableExtractor.extractTables(oldSql, newSql);
  }

  public static Set<String> extractUpperIdentifiers(String sql) {
    return SqlTableExtractor.extractUpperIdentifiers(sql);
  }

  public static String safeSqlKind(String oldSql, String newSql) {
    return SqlTableExtractor.safeSqlKind(oldSql, newSql);
  }

  static Map<String, String> extractTablesByShortName(String sql) {
    return SqlTableExtractor.extractTablesByShortName(sql);
  }

  static String preprocessMyBatisForTableExtraction(String sql) {
    return SqlTableExtractor.preprocessMyBatisForTableExtraction(sql);
  }

  static boolean isSafeTableIdentifier(String tableSpec) {
    return SqlTableExtractor.isSafeTableIdentifier(tableSpec);
  }

  static String shortTableKey(String tableSpec) {
    return SqlTableExtractor.shortTableKey(tableSpec);
  }

  static String escapeJdbcPattern(String literal, String escape) {
    return DialectMetadataLoader.escapeJdbcPattern(literal, escape);
  }

  static String formatOracleType(
      String dataType,
      int dataLen,
      int charLen,
      Integer precision,
      Integer scale,
      String charUsed) {
    return DialectMetadataLoader.formatOracleType(
        dataType, dataLen, charLen, precision, scale, charUsed);
  }

  static String formatTypeWithSize(String typeName, int size, int scale) {
    return DialectMetadataLoader.formatTypeWithSize(typeName, size, scale);
  }

  // ==================== Public & Package-Private Supporting Types ====================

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

  private static final class CompatFlightTask extends FutureTask<JsonObject> {
    CompatFlightTask() {
      super(
          new Callable<JsonObject>() {
            @Override
            public JsonObject call() {
              return null;
            }
          });
    }

    void complete(JsonObject payload) {
      set(payload);
    }

    void completeExceptionally(Throwable t) {
      setException(t);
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
