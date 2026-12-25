package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.*;

import com.dbmigration.tester.engine.SqlClassifier;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.Date;
import java.sql.NClob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 自由只读探查查询器：支持任意 SELECT / 只读 WITH ... SELECT，禁止分号多语句及写操作。
 * 可按 caseId（配合 side=source/target/both）或直接传 sourceId（及 targetId）查源库/目标库，
 * 默认返回紧凑二维数组（format=compact），支持 format=objects 兼容旧格式。
 */
final class McpProbe {

  static final int DEFAULT_LIMIT = 20;
  static final int MAX_LIMIT = 200;
  private static final int MAX_FETCH_SIZE = 200;
  private static final int QUERY_TIMEOUT_SECONDS = 15;
  private static final int MAX_LOB_CHARS = 4096;

  private static final Object EXECUTOR_LOCK = new Object();
  private static volatile ThreadPoolExecutor probeExecutor;

  private McpProbe() {}

  private static ThreadPoolExecutor getExecutor() {
    ThreadPoolExecutor pool = probeExecutor;
    if (pool != null && !pool.isShutdown()) {
      return pool;
    }
    synchronized (EXECUTOR_LOCK) {
      pool = probeExecutor;
      if (pool == null || pool.isShutdown()) {
        pool = createProbeExecutor();
        probeExecutor = pool;
      }
      return pool;
    }
  }

  public static void shutdown() {
    ThreadPoolExecutor pool;
    synchronized (EXECUTOR_LOCK) {
      pool = probeExecutor;
      probeExecutor = null;
    }
    if (pool != null) {
      pool.shutdown();
      try {
        if (!pool.awaitTermination(2L, TimeUnit.SECONDS)) {
          pool.shutdownNow();
        }
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        pool.shutdownNow();
      }
    }
  }

  private static ThreadPoolExecutor createProbeExecutor() {
    final AtomicInteger seq = new AtomicInteger(1);
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            8,
            16,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(),
            new ThreadFactory() {
              @Override
              public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "dmt-mcp-probe-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
              }
            });
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  static JsonObject query(JdbcConnectionManager manager, JsonObject c, JsonObject q)
      throws Exception {
    JsonObject query = q == null ? new JsonObject() : q;
    String side = resolveSide(query);
    if ("both".equals(side)) {
      return queryBoth(manager, c, query);
    }

    String explicitSourceId = s(query, "sourceId").trim();
    String sourceId;
    boolean usedSide = false;
    if (!explicitSourceId.isEmpty()) {
      sourceId = explicitSourceId;
    } else if ((c == null || c.size() == 0)
        && "target".equals(side)
        && !s(query, "targetId").trim().isEmpty()) {
      sourceId = s(query, "targetId").trim();
      usedSide = true;
    } else {
      require(c != null && c.size() > 0, "缺少参数 caseId 或 sourceId");
      sourceId = s(c, side).trim();
      require(!sourceId.isEmpty(), "用例未配置 " + side + " 数据源");
      usedSide = true;
    }
    JsonObject result = query(manager, sourceId, query);
    if (usedSide) {
      result.addProperty("side", side);
    }
    return result;
  }

  static JsonObject query(JdbcConnectionManager manager, String sourceId, JsonObject q)
      throws Exception {
    JsonObject query = q == null ? new JsonObject() : q;
    require(sourceId != null && !sourceId.trim().isEmpty(), "缺少数据源 sourceId");
    String format = resolveFormat(query);
    QuerySpec spec = validateQuerySpec(s(query, "sql"), query.get("args"), "sql", "args");
    int limit = Math.min(MAX_LIMIT, Math.max(1, n(query, "limit", DEFAULT_LIMIT)));
    return executeSingle(manager, sourceId.trim(), spec, limit, format, true);
  }

  private static JsonObject queryBoth(
      final JdbcConnectionManager manager, JsonObject c, JsonObject query) throws Exception {
    final String format = resolveFormat(query);
    String sourceId = s(query, "sourceId").trim();
    if (sourceId.isEmpty() && c != null) {
      sourceId = s(c, "source").trim();
    }
    String targetId = s(query, "targetId").trim();
    if (targetId.isEmpty() && c != null) {
      targetId = s(c, "target").trim();
    }
    require(!sourceId.isEmpty(), "side=both 缺少源库数据源（请传 caseId 或 sourceId）");
    require(!targetId.isEmpty(), "side=both 缺少目标库数据源（请传 caseId 或 targetId）");

    final QuerySpec srcSpec = validateQuerySpec(s(query, "sql"), query.get("args"), "sql", "args");
    String explicitTargetSql =
        query.has("targetSql") && !query.get("targetSql").isJsonNull()
            ? s(query, "targetSql").trim()
            : "";
    String targetSql = explicitTargetSql.isEmpty() ? srcSpec.sql : explicitTargetSql;

    JsonElement targetArgsEl;
    if (query.has("targetArgs") && !query.get("targetArgs").isJsonNull()) {
      targetArgsEl = query.get("targetArgs");
    } else if (explicitTargetSql.isEmpty()) {
      targetArgsEl = srcSpec.args;
    } else {
      int tgtPlaceholders = countPlaceholders(targetSql);
      if (tgtPlaceholders == srcSpec.args.size()) {
        targetArgsEl = srcSpec.args;
      } else {
        targetArgsEl = new JsonArray();
      }
    }
    final QuerySpec tgtSpec =
        validateQuerySpec(targetSql, targetArgsEl, "targetSql", "targetArgs");
    final int limit = Math.min(MAX_LIMIT, Math.max(1, n(query, "limit", DEFAULT_LIMIT)));
    final String finalSrcId = sourceId;
    final String finalTgtId = targetId;

    ThreadPoolExecutor executor = getExecutor();
    Future<JsonObject> srcFuture =
        executor.submit(
            new Callable<JsonObject>() {
              @Override
              public JsonObject call() {
                return executeSideIsolated(manager, finalSrcId, srcSpec, limit, format);
              }
            });
    Future<JsonObject> tgtFuture =
        executor.submit(
            new Callable<JsonObject>() {
              @Override
              public JsonObject call() {
                return executeSideIsolated(manager, finalTgtId, tgtSpec, limit, format);
              }
            });

    JsonObject srcRes = awaitSide(srcFuture, finalSrcId);
    JsonObject tgtRes = awaitSide(tgtFuture, finalTgtId);

    JsonObject out =
        jo(
            "side",
            "both",
            "format",
            format,
            "source",
            srcRes,
            "target",
            tgtRes);
    boolean srcErr = srcRes.has("error");
    boolean tgtErr = tgtRes.has("error");
    if (srcErr && tgtErr) {
      out.addProperty("nextHint", "双端查询均执行失败，请检查 source.error 与 target.error 排查表名/Schema/语法差异");
    } else if (srcErr || tgtErr) {
      out.addProperty("nextHint", "单侧查询失败但已保留另一侧数据，请对照两侧结果定位 Schema/语法差异");
    } else if (n(srcRes, "count", 0) == 0 && n(tgtRes, "count", 0) == 0) {
      out.addProperty("nextHint", "双端均未查到数据，请调整条件或切换表/数据源查询");
    } else {
      out.addProperty("nextHint", "可直接使用双端查出的数据组装 values，调用 validate_test_parameters 进行双库验证");
    }
    return out;
  }

  private static JsonObject executeSideIsolated(
      JdbcConnectionManager manager,
      String sourceId,
      QuerySpec spec,
      int limit,
      String format) {
    long start = System.nanoTime();
    try {
      return executeSingle(manager, sourceId, spec, limit, format, false);
    } catch (Exception e) {
      long ms = (System.nanoTime() - start) / 1000000L;
      String raw = e.getMessage() != null ? e.getMessage() : e.toString();
      JsonObject errObj = new JsonObject();
      errObj.addProperty("sourceId", sourceId);
      errObj.addProperty("error", McpSanitizer.sanitizeError(raw));
      String code = McpSanitizer.extractErrorCode(raw);
      if (!code.isEmpty()) {
        errObj.addProperty("errorCode", code);
      }
      errObj.addProperty("ms", ms);
      return errObj;
    }
  }

  private static JsonObject awaitSide(Future<JsonObject> future, String sourceId) {
    try {
      return future.get();
    } catch (ExecutionException ee) {
      Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
      String raw = cause.getMessage() != null ? cause.getMessage() : cause.toString();
      return jo("sourceId", sourceId, "error", McpSanitizer.sanitizeError(raw));
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
      return jo("sourceId", sourceId, "error", "查询被中断");
    }
  }

  private static JsonObject executeSingle(
      JdbcConnectionManager manager,
      String sourceId,
      QuerySpec spec,
      int limit,
      String format,
      boolean includeTopMeta)
      throws Exception {
    long start = System.nanoTime();
    JsonArray columns = new JsonArray();
    JsonArray rows = new JsonArray();
    boolean truncated = false;
    boolean objectFormat = "objects".equals(format);

    try (Connection con = manager.connect(sourceId);
        PreparedStatement ps = con.prepareStatement(spec.sql)) {
      ps.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
      ps.setMaxRows(limit + 1);
      try {
        ps.setFetchSize(Math.max(1, Math.min(limit + 1, MAX_FETCH_SIZE)));
      } catch (Throwable ignored) {
      }
      for (int i = 0; i < spec.args.size(); i++) {
        JsonElement el = spec.args.get(i);
        if (el == null || el.isJsonNull()) {
          try {
            ps.setObject(i + 1, null);
          } catch (SQLException fallbackEx) {
            ps.setNull(i + 1, Types.VARCHAR);
          }
        } else {
          ps.setObject(i + 1, value(el));
        }
      }
      try (ResultSet rs = ps.executeQuery()) {
        ResultSetMetaData md = rs.getMetaData();
        int colCount = md.getColumnCount();
        List<String> colKeys = resolveColumnKeys(md, colCount);
        for (String colKey : colKeys) {
          columns.add(colKey);
        }
        while (rs.next()) {
          if (rows.size() >= limit) {
            truncated = true;
            break;
          }
          if (objectFormat) {
            JsonObject row = new JsonObject();
            for (int i = 1; i <= colCount; i++) {
              row.add(colKeys.get(i - 1), readCellValue(rs, i));
            }
            rows.add(row);
          } else {
            JsonArray row = new JsonArray();
            for (int i = 1; i <= colCount; i++) {
              row.add(readCellValue(rs, i));
            }
            rows.add(row);
          }
        }
      }
    }

    long ms = (System.nanoTime() - start) / 1000000L;
    JsonObject out =
        jo(
            "sourceId",
            sourceId,
            "columns",
            columns,
            "rows",
            rows,
            "count",
            rows.size(),
            "ms",
            ms);
    if (truncated) {
      out.addProperty("truncated", true);
    }
    if (includeTopMeta) {
      out.addProperty("format", format);
      out.addProperty(
          "nextHint",
          rows.size() == 0
              ? "未查到数据，请调整条件或切换表/数据源查询"
              : "可直接使用查出的数据组装 values，调用 validate_test_parameters 进行双库验证");
    }
    return out;
  }

  private static QuerySpec validateQuerySpec(
      String rawSql, JsonElement argsEl, String sqlField, String argsField) {
    String sql = rawSql == null ? "" : rawSql.trim();
    require(!sql.isEmpty(), "缺少参数 " + sqlField);

    String kind = SqlClassifier.kind(sql);
    require("SELECT".equals(kind), "仅允许只读 SELECT 查询（支持只读 WITH ... SELECT）");

    require(argsEl == null || argsEl.isJsonNull() || argsEl.isJsonArray(), argsField + " 必须为数组");
    JsonArray args =
        (argsEl != null && argsEl.isJsonArray()) ? argsEl.getAsJsonArray() : new JsonArray();
    int placeholderCount = countPlaceholders(sql);
    require(
        placeholderCount == args.size(),
        "请按 ? 顺序传入相同数量的 "
            + argsField
            + "（SQL 含 "
            + placeholderCount
            + " 个 ?，实际传入 "
            + args.size()
            + " 个）");
    for (int i = 0; i < args.size(); i++) {
      JsonElement el = args.get(i);
      require(
          el == null || el.isJsonNull() || el.isJsonPrimitive(),
          argsField + " 仅接受字符串、数字、布尔或 null");
    }
    return new QuerySpec(sql, args);
  }

  private static String resolveSide(JsonObject q) {
    String side = s(q, "side").trim().toLowerCase(Locale.ROOT);
    if (side.isEmpty()) {
      return "source";
    }
    require(
        "source".equals(side) || "target".equals(side) || "both".equals(side),
        "side 仅支持 source、target 或 both");
    return side;
  }

  private static String resolveFormat(JsonObject q) {
    String fmt = s(q, "format").trim().toLowerCase(Locale.ROOT);
    if (fmt.isEmpty()) {
      return "compact";
    }
    require("compact".equals(fmt) || "objects".equals(fmt), "format 仅支持 compact 或 objects");
    return fmt;
  }

  private static int countPlaceholders(String sql) {
    String stripped = SqlClassifier.stripCommentsAndLiterals(sql);
    int count = 0;
    for (int i = 0; i < stripped.length(); i++) {
      if (stripped.charAt(i) == '?') {
        count++;
      }
    }
    return count;
  }

  private static List<String> resolveColumnKeys(ResultSetMetaData md, int colCount)
      throws SQLException {
    List<String> keys = new ArrayList<String>(colCount);
    Set<String> used = new HashSet<String>();
    for (int i = 1; i <= colCount; i++) {
      String label = md.getColumnLabel(i);
      if (label == null || label.trim().isEmpty()) {
        label = md.getColumnName(i);
      }
      if (label == null || label.trim().isEmpty()) {
        label = "col_" + i;
      }
      String key = label;
      int suffix = 2;
      while (used.contains(key)) {
        key = label + "_" + suffix++;
      }
      used.add(key);
      keys.add(key);
    }
    return keys;
  }

  private static JsonElement readCellValue(ResultSet rs, int index) throws SQLException {
    Object o = rs.getObject(index);
    if (o == null) {
      return JsonNull.INSTANCE;
    }
    if (o instanceof Number) {
      if ((o instanceof Double && (((Double) o).isNaN() || ((Double) o).isInfinite()))
          || (o instanceof Float && (((Float) o).isNaN() || ((Float) o).isInfinite()))) {
        return new JsonPrimitive(o.toString());
      }
      return new JsonPrimitive((Number) o);
    }
    if (o instanceof Boolean) {
      return new JsonPrimitive((Boolean) o);
    }
    if (o instanceof byte[]) {
      byte[] raw = (byte[]) o;
      byte[] slice = raw.length > MAX_LOB_CHARS ? Arrays.copyOf(raw, MAX_LOB_CHARS) : raw;
      return new JsonPrimitive(Base64.getEncoder().encodeToString(slice));
    }
    if (o instanceof Blob) {
      Blob blob = (Blob) o;
      try {
        long len = blob.length();
        int readLen = (int) Math.min(len, MAX_LOB_CHARS);
        byte[] raw = readLen <= 0 ? new byte[0] : blob.getBytes(1L, readLen);
        return new JsonPrimitive(Base64.getEncoder().encodeToString(raw));
      } finally {
        try {
          blob.free();
        } catch (Throwable ignored) {
        }
      }
    }
    if (o instanceof NClob || o instanceof Clob) {
      Clob clob = (Clob) o;
      try {
        long len = clob.length();
        int readLen = (int) Math.min(len, MAX_LOB_CHARS);
        String text = readLen <= 0 ? "" : clob.getSubString(1L, readLen);
        if (len > MAX_LOB_CHARS) {
          text = text + "...(truncated)";
        }
        return new JsonPrimitive(text);
      } finally {
        try {
          clob.free();
        } catch (Throwable ignored) {
        }
      }
    }
    if (o instanceof SQLXML) {
      SQLXML xmlObj = (SQLXML) o;
      try {
        String v = xmlObj.getString();
        if (v == null) {
          return JsonNull.INSTANCE;
        }
        return new JsonPrimitive(
            v.length() > MAX_LOB_CHARS ? v.substring(0, MAX_LOB_CHARS) + "...(truncated)" : v);
      } finally {
        try {
          xmlObj.free();
        } catch (Throwable ignored) {
        }
      }
    }
    if (o instanceof Timestamp || o instanceof Date || o instanceof Time) {
      return new JsonPrimitive(o.toString());
    }
    String v = rs.getString(index);
    return v == null ? JsonNull.INSTANCE : new JsonPrimitive(v);
  }

  private static final class QuerySpec {
    final String sql;
    final JsonArray args;

    QuerySpec(String sql, JsonArray args) {
      this.sql = sql;
      this.args = args;
    }
  }
}
