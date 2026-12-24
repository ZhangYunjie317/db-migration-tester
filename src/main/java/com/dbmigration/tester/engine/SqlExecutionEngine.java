package com.dbmigration.tester.engine;

import static com.dbmigration.tester.util.JsonUtil.G;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.now;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.model.BoundSqlResult;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.Date;
import java.sql.NClob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLXML;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * 双端 SQL 执行、结果比对、单边命中复测、DML 事务保护与数据源推导引擎。
 */
@Service
public class SqlExecutionEngine {

  public static final ThreadLocal<Integer> QUERY_LIMIT = new ThreadLocal<Integer>();

  private static final Pattern TABLE_EXTRACT_PATTERN =
      Pattern.compile("(?i)\\b(?:FROM|JOIN|UPDATE|INTO)\\s+([a-zA-Z_][\\w.$]*(?:@[\\w.$]+)?)");
  private static final String[] SUMMARY_KEYS =
      "id caseId batch name time status type difference oracleAffected gaussAffected oracleCommitted gaussCommitted retryOf retryId retryStatus service mode variant"
          .split(" ");
  private static final String[] RECORD_COPY_KEYS =
      new String[] {
        "batch",
        "service",
        "retryOf",
        "before",
        "after",
        "path",
        "params",
        "source",
        "target",
        "variant"
      };

  private final Object writeLock = new Object();

  private final MigrationProperties props;
  private final MyBatisSqlRenderer renderer;
  private final ResultComparator resultComparator;
  private final DmlVerifier dmlVerifier;
  private final JdbcConnectionManager connectionManager;
  private final StateService stateService;
  private final SqlParameterSampler sampler;

  public SqlExecutionEngine(
      MigrationProperties props,
      MyBatisSqlRenderer renderer,
      ResultComparator resultComparator,
      DmlVerifier dmlVerifier,
      JdbcConnectionManager connectionManager,
      StateService stateService,
      SqlParameterSampler sampler) {
    this.props = props;
    this.renderer = renderer;
    this.resultComparator = resultComparator;
    this.dmlVerifier = dmlVerifier;
    this.connectionManager = connectionManager;
    this.stateService = stateService;
    this.sampler = sampler;
  }

  public static PreparedStatement prepare(
      Connection c, BoundSqlResult b, MigrationProperties props) throws Exception {
    PreparedStatement p = c.prepareStatement(b.sql);
    int timeout =
        QUERY_LIMIT.get() == null
            ? props.getQueryTimeoutSeconds()
            : props.getSampleTimeoutSeconds();
    p.setQueryTimeout(timeout);
    for (int i = 0; i < b.values.size(); i++) {
      Object v = b.values.get(i);
      if (v == null) {
        p.setNull(i + 1, i < b.types.size() ? b.types.get(i) : Types.VARCHAR);
      } else {
        p.setObject(i + 1, v);
      }
    }
    return p;
  }

  public static JsonObject executeQuery(
      Connection c, BoundSqlResult b, MigrationProperties props) throws Exception {
    int maxRows = QUERY_LIMIT.get() == null ? props.getMaxRows() : QUERY_LIMIT.get();
    int maxCellChars = props.getMaxCellChars();
    long start = System.nanoTime();
    try (PreparedStatement p = prepare(c, b, props)) {
      p.setMaxRows(maxRows + 1);
      try (ResultSet r = p.executeQuery()) {
        ResultSetMetaData md = r.getMetaData();
        int colCount = md.getColumnCount();
        JsonArray cols = new JsonArray();
        JsonArray rows = new JsonArray();
        for (int i = 1; i <= colCount; i++) {
          cols.add(
              jo(
                  "name",
                  md.getColumnLabel(i),
                  "type",
                  md.getColumnTypeName(i),
                  "jdbcType",
                  md.getColumnType(i)));
        }
        boolean truncated = false;
        while (r.next()) {
          if (rows.size() >= maxRows) {
            truncated = true;
            break;
          }
          JsonArray row = new JsonArray();
          for (int i = 1; i <= colCount; i++) {
            Object o = r.getObject(i);
            if (o == null) {
              row.add(JsonNull.INSTANCE);
            } else if (o instanceof Number) {
              if ((o instanceof Double && (((Double) o).isNaN() || ((Double) o).isInfinite()))
                  || (o instanceof Float && (((Float) o).isNaN() || ((Float) o).isInfinite()))) {
                row.add(o.toString());
              } else {
                row.add((Number) o);
              }
            } else if (o instanceof Boolean) {
              row.add((Boolean) o);
            } else if (o instanceof byte[]) {
              byte[] raw = (byte[]) o;
              if (raw.length > maxCellChars) {
                truncated = true;
              }
              row.add(
                  Base64.getEncoder()
                      .encodeToString(Arrays.copyOf(raw, Math.min(maxCellChars, raw.length))));
            } else if (o instanceof Blob) {
              Blob blob = (Blob) o;
              try {
                long len = blob.length();
                if (len > maxCellChars) {
                  truncated = true;
                }
                int readLen = (int) Math.min(len, maxCellChars);
                byte[] raw = readLen <= 0 ? new byte[0] : blob.getBytes(1L, readLen);
                row.add(Base64.getEncoder().encodeToString(raw));
              } finally {
                try {
                  blob.free();
                } catch (Throwable ignored) {
                }
              }
            } else if (o instanceof NClob || o instanceof Clob) {
              Clob clob = (Clob) o;
              try {
                long len = clob.length();
                if (len > maxCellChars) {
                  truncated = true;
                }
                int readLen = (int) Math.min(len, maxCellChars);
                row.add(readLen <= 0 ? "" : clob.getSubString(1L, readLen));
              } finally {
                try {
                  clob.free();
                } catch (Throwable ignored) {
                }
              }
            } else if (o instanceof SQLXML) {
              SQLXML xmlObj = (SQLXML) o;
              try {
                String v = xmlObj.getString();
                if (v == null) {
                  row.add(JsonNull.INSTANCE);
                } else {
                  if (v.length() > maxCellChars) {
                    truncated = true;
                    v = v.substring(0, maxCellChars) + "…";
                  }
                  row.add(v);
                }
              } finally {
                try {
                  xmlObj.free();
                } catch (Throwable ignored) {
                }
              }
            } else if (o instanceof Timestamp) {
              row.add(formatTimestamp((Timestamp) o));
            } else if (o instanceof Date) {
              row.add(o.toString());
            } else if (o instanceof Time) {
              row.add(o.toString());
            } else {
              String v = r.getString(i);
              if (v == null) {
                row.add(JsonNull.INSTANCE);
              } else {
                if (v.length() > maxCellChars) {
                  truncated = true;
                  v = v.substring(0, maxCellChars) + "…";
                }
                row.add(v);
              }
            }
          }
          rows.add(row);
        }
        return jo(
            "columns",
            cols,
            "rows",
            rows,
            "count",
            rows.size(),
            "truncated",
            truncated,
            "ms",
            (System.nanoTime() - start) / 1000000L);
      }
    }
  }

  private static String formatTimestamp(Timestamp ts) {
    String raw = ts.toString();
    if (ts.getNanos() == 0) {
      int dot = raw.indexOf('.');
      return dot > 0 ? raw.substring(0, dot) : raw;
    }
    int dot = raw.indexOf('.');
    if (dot > 0) {
      int end = raw.length();
      while (end > dot + 1 && raw.charAt(end - 1) == '0') {
        end--;
      }
      return raw.substring(0, end);
    }
    return raw;
  }

  public JsonObject query(Connection c, BoundSqlResult b) throws Exception {
    return executeQuery(c, b, props);
  }

  public JsonObject doRun(JsonObject req) throws Exception {
    JsonObject c = req;
    JsonObject params = obj(c, "params");
    BoundSqlResult old = renderer.render(s(c, "oldScript"), params);
    BoundSqlResult ne = renderer.render(s(c, "newScript"), params);
    String k = SqlClassifier.kind(old.sql);
    String kk = SqlClassifier.kind(ne.sql);
    require(k.equals(kk), "两端 SQL 操作类型不同");
    renderer.checkRequired(old, ne);

    boolean write = !"SELECT".equals(k);
    require(!write || b(req, "confirmWrite"), "写入必须确认");
    boolean commit = b(req, "commit");

    JsonObject result =
        jo(
            "id",
            id(),
            "caseId",
            s(c, "id"),
            "name",
            s(c, "name"),
            "time",
            now(),
            "old",
            old.toJson(),
            "new",
            ne.toJson(),
            "mode",
            !write ? "查询" : commit ? "真实写入" : "回滚",
            "status",
            "测试失败");

    require(!s(c, "source").equals(s(c, "target")), "两个数据源必须不同");
    if (write) {
      JsonObject sa = stateService.getItem("sources", s(c, "source"));
      JsonObject sz = stateService.getItem("sources", s(c, "target"));
      require(
          !(s(sa, "url").equals(s(sz, "url")) && s(sa, "user").equals(s(sz, "user"))),
          "禁止对同一 JDBC URL 和用户执行双端写入");
    }

    Connection a = null;
    Connection z = null;
    boolean ca = false;
    boolean cz = false;
    try {
      a = connectionManager.connect(s(c, "source"));
      z = connectionManager.connect(s(c, "target"));
      a.setAutoCommit(false);
      z.setAutoCommit(false);

      if (!write) {
        a.setReadOnly(true);
        z.setReadOnly(true);
        result.addProperty("side", "Oracle");
        JsonObject x = query(a, old);
        result.add("oracle", x);
        result.addProperty("side", "GaussDB");
        JsonObject y = query(z, ne);
        result.add("gauss", y);
        result.remove("side");

        boolean ordered = SqlClassifier.hasOrderBy(old.sql) && SqlClassifier.hasOrderBy(ne.sql);
        boolean emptyStringAsNull = b(req, "emptyStringAsNull");
        JsonObject d = resultComparator.compare(x, y, ordered, emptyStringAsNull);
        result.add("comparison", d);
        result.addProperty("status", s(d, "status"));
      } else {
        BoundSqlResult va =
            s(c, "oldVerify").isEmpty()
                ? dmlVerifier.verifyBound(old)
                : renderer.render(s(c, "oldVerify"), params);
        BoundSqlResult vz =
            s(c, "newVerify").isEmpty()
                ? dmlVerifier.verifyBound(ne)
                : renderer.render(s(c, "newVerify"), params);
        if (va != null) {
          renderer.checkRequired(va);
          require("SELECT".equals(SqlClassifier.kind(va.sql)), "验证语句必须为 SELECT");
        }
        if (vz != null) {
          renderer.checkRequired(vz);
          require("SELECT".equals(SqlClassifier.kind(vz.sql)), "验证语句必须为 SELECT");
        }

        JsonObject preA = va == null ? null : query(a, va);
        JsonObject preZ = vz == null ? null : query(z, vz);
        result.add("beforeOracle", G.toJsonTree(preA));
        result.add("beforeGauss", G.toJsonTree(preZ));

        boolean risk =
            (!s(c, "oldVerify").isEmpty()
                || !s(c, "newVerify").isEmpty()
                || va == null
                || vz == null
                || b(preA, "truncated")
                || b(preZ, "truncated")
                || n(preA, "count", 0) > 100
                || n(preZ, "count", 0) > 100
                || (("UPDATE".equals(k) || "DELETE".equals(k))
                    && (!SqlClassifier.hasWhereClause(old.sql)
                        || !SqlClassifier.hasWhereClause(ne.sql))));
        require(!risk || b(req, "confirmRisk"), "高风险或无法估算影响范围：需二次确认");

        int x;
        int y;
        try (PreparedStatement p = prepare(a, old, props)) {
          x = p.executeUpdate();
        }
        result.addProperty("oracleAffected", x);
        try (PreparedStatement p = prepare(z, ne, props)) {
          y = p.executeUpdate();
        }
        result.addProperty("gaussAffected", y);

        JsonObject postA = va == null ? null : query(a, va);
        JsonObject postZ = vz == null ? null : query(z, vz);
        result.add("afterOracle", G.toJsonTree(postA));
        result.add("afterGauss", G.toJsonTree(postZ));

        String status = "待人工确认";
        if (x != y) {
          status = "影响行数差异";
        } else if (x == 0) {
          status = "零影响待确认";
        } else if ("DELETE".equals(k)
            && preA != null
            && preZ != null
            && postA != null
            && postZ != null
            && n(postA, "count", -1) == 0
            && n(postZ, "count", -1) == 0
            && n(preA, "count", -1) == x
            && n(preZ, "count", -1) == y) {
          status = "测试通过";
        } else if ("UPDATE".equals(k)
            && s(c, "oldVerify").isEmpty()
            && s(c, "newVerify").isEmpty()
            && dmlVerifier.updateVerified(old, preA, postA, x)
            && dmlVerifier.updateVerified(ne, preZ, postZ, y)) {
          status = "测试通过";
        } else if ("INSERT".equals(k)
            && s(c, "oldVerify").isEmpty()
            && s(c, "newVerify").isEmpty()
            && preA != null
            && preZ != null
            && postA != null
            && postZ != null
            && !b(preA, "truncated")
            && !b(preZ, "truncated")
            && !b(postA, "truncated")
            && !b(postZ, "truncated")
            && n(postA, "count", 0) - n(preA, "count", 0) == x
            && n(postZ, "count", 0) - n(preZ, "count", 0) == y) {
          status = "测试通过";
        } else if (postA != null && postZ != null) {
          JsonObject d = resultComparator.compare(postA, postZ, false, b(req, "emptyStringAsNull"));
          result.add("comparison", d);
          status = "数据差异".equals(s(d, "status")) ? "数据差异" : "执行成功，需确认预期值";
        }
        result.addProperty("status", status);

        if (commit && (x != y || x == 0)) {
          result.addProperty("mode", "影响行数不一致或为零，已请求回滚");
          result.addProperty("status", status + " · 已回滚");
        } else if (commit) {
          result.addProperty("commitStarted", true);
          a.commit();
          ca = true;
          z.commit();
          cz = true;
        }
      }
    } catch (Exception e) {
      result.addProperty("error", e.getClass().getSimpleName() + ": " + e.getMessage());
      result.addProperty(
          "status", ca && !cz ? "单边提交警告" : b(result, "commitStarted") ? "提交状态待确认" : "测试失败");
    } finally {
      if (a != null) {
        try {
          if (!ca) {
            a.rollback();
          }
        } catch (Exception e) {
          result.addProperty("oracleRollbackError", e.toString());
        }
        try {
          a.close();
        } catch (Exception ignored) {
        }
      }
      if (z != null) {
        try {
          if (!cz) {
            z.rollback();
          }
        } catch (Exception e) {
          result.addProperty("gaussRollbackError", e.toString());
        }
        try {
          z.close();
        } catch (Exception ignored) {
        }
      }
      if (result.has("oracleRollbackError") || result.has("gaussRollbackError")) {
        if (!ca && !cz) {
          result.addProperty("status", "回滚状态待确认");
        }
        result.addProperty("error", s(result, "error") + " 回滚异常，请核查两库");
      }
      result.addProperty("oracleCommitted", ca);
      result.addProperty("gaussCommitted", cz);
    }
    return result;
  }

  public JsonObject execute(JsonObject c) throws Exception {
    require(!s(c, "source").isEmpty() && !s(c, "target").isEmpty(), "请先选择两端数据源");
    BoundSqlResult sql = renderer.render(s(c, "oldScript"), obj(c, "params"));
    String typ = SqlClassifier.kind(sql.sql);
    JsonObject r;
    if (!"SELECT".equals(typ)) {
      synchronized (writeLock) {
        r = doRun(c);
      }
    } else {
      r = doRun(c);
    }
    r.addProperty("type", typ);
    boolean retry = false;

    if ("SELECT".equals(typ) && r.has("comparison")) {
      JsonObject d = obj(r, "comparison");
      JsonObject a = obj(r, "oracle");
      JsonObject z = obj(r, "gauss");
      int x = n(a, "count", 0);
      int y = n(z, "count", 0);
      retry = (x > 0) != (y > 0);

      String status;
      if (x == 0 || y == 0) {
        status = "待确认";
      } else if (!b(d, "structureEqual")) {
        status = "结构待确认";
      } else if (x != y || !b(d, "rowsEqual")) {
        status = "数据差异";
      } else if (b(d, "truncated")) {
        status = "部分验证";
      } else {
        status = "执行通过";
      }
      r.addProperty("status", status);

      String diff =
          x != y
              ? "行数差异 " + x + " / " + y
              : !b(d, "structureEqual")
                  ? "结构差异"
                  : !b(d, "rowsEqual")
                      ? (b(d, "emptyNullOnly") ? "仅空字符串与 NULL 差异" : "字段值或顺序差异")
                      : !b(d, "rawRowsEqual") || !b(d, "rawStructureEqual")
                          ? "归一化一致，原始有差异"
                          : "一致";
      r.addProperty("difference", b(d, "truncated") ? "截断 · " + diff : diff);
      r.add("alignment", resultComparator.align(a, z, s(c, "keys")));
    } else if (r.has("oracleAffected")) {
      r.addProperty(
          "difference",
          s(r, "oracleAffected").equals(s(r, "gaussAffected")) ? "影响行数相同" : "影响行数差异");
    }

    record(c, r);

    if (retry && s(c, "retryOf").isEmpty()) {
      JsonObject original = r;
      r = r.deepCopy();
      try {
        JsonObject gen = sampler.generate(c, 1, obj(c, "params"));
        r.add("retryTrials", arr(gen, "trials"));
        for (JsonElement it : arr(gen, "candidates")) {
          JsonObject row = it.getAsJsonObject();
          if (!b(row, "sampled")) {
            continue;
          }
          JsonObject alt = c.deepCopy();
          alt.addProperty("retryOf", s(original, "id"));
          alt.addProperty("name", s(c, "name") + " · 替代参数复测");
          alt.add("params", obj(row, "params"));
          JsonObject rr = execute(alt);
          r.addProperty("retryId", s(rr, "id"));
          r.addProperty("retryStatus", s(rr, "status"));
          break;
        }
        if (!r.has("retryId")) {
          r.addProperty("retryStatus", "未找到两端均有效的替代参数");
        }
      } catch (Exception e) {
        r.addProperty("retryStatus", "复测未完成 · " + e.getMessage());
      }
      stateService.persistRun(r, summary(r));
    }
    return r;
  }

  public void record(JsonObject c, JsonObject r) throws Exception {
    if (s(r, "id").isEmpty()) {
      r.addProperty("id", id());
    }
    r.addProperty("caseId", s(c, "id"));
    r.addProperty("name", s(c, "name"));
    r.addProperty("time", now());
    for (String k : RECORD_COPY_KEYS) {
      if (c.has(k)) {
        r.add(k, c.get(k));
      }
    }
    stateService.persistRun(r, summary(r));
  }

  public static String brief(JsonObject r) {
    String raw =
        s(r, "error")
            .trim()
            .replaceFirst("^[\\w.]+(?:Exception|Error):\\s*", "")
            .split("(?i)[\\r\\n]|; SQL statement|\\s+at [a-z]+\\.")[0];
    return (s(r, "side").isEmpty() ? "" : s(r, "side") + " · ")
        + (raw.length() > 165 ? raw.substring(0, 165) + "…" : raw);
  }

  public static JsonObject summary(JsonObject r) {
    if (b(r, "stored")) {
      return r.deepCopy();
    }
    JsonObject t = new JsonObject();
    for (String k : SUMMARY_KEYS) {
      if (r.has(k)) {
        t.add(k, r.get(k));
      }
    }
    t.addProperty("brief", brief(r));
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

  public String skipReason(JsonObject c) {
    try {
      require(!b(c, "pending") && !s(c, "status").startsWith("历史参数"), "参数待验证");
      for (String key : new String[] {"oldScript", "newScript"}) {
        BoundSqlResult v = renderer.render(s(c, key), obj(c, "params"));
        String type = SqlClassifier.kind(v.sql);
        if (!"SELECT".equals(type)) {
          require(b(c, "confirmWrite"), "未授权写入");
        }
        renderer.checkRequired(v);
      }
      return "";
    } catch (Exception e) {
      return e.getMessage() == null ? "待人工处理" : e.getMessage();
    }
  }

  public JsonObject inferDatasources(JsonObject c) throws Exception {
    JsonObject result = new JsonObject();
    List<JsonObject> sources = stateService.listItems("sources");
    for (String side : new String[] {"source", "target"}) {
      String script = s(c, "source".equals(side) ? "oldScript" : "newScript");
      Set<String> tables = new LinkedHashSet<String>();
      Matcher m = TABLE_EXTRACT_PATTERN.matcher(script);
      while (m.find()) {
        tables.add(m.group(1));
      }
      JsonArray matched = new JsonArray();
      JsonArray errors = new JsonArray();
      for (JsonObject ds : sources) {
        String role = s(ds, "role");
        if (!role.isEmpty() && !role.equals(side)) {
          continue;
        }
        if (tables.isEmpty()) {
          continue;
        }
        try (Connection conn = connectionManager.connect(s(ds, "id"))) {
          boolean ok = true;
          for (String table : tables) {
            if (table.contains("@")) {
              ok = false;
              break;
            }
            String[] parts = table.split("\\.");
            String name = parts[parts.length - 1];
            String schema = parts.length > 1 ? parts[parts.length - 2] : null;
            boolean found = false;
            for (String variant :
                new String[] {
                  name, name.toUpperCase(Locale.ROOT), name.toLowerCase(Locale.ROOT)
                }) {
              try (ResultSet rs =
                  conn.getMetaData()
                      .getTables(
                          null, schema, variant, new String[] {"TABLE", "VIEW", "SYNONYM"})) {
                while (rs.next()) {
                  if (name.equalsIgnoreCase(rs.getString("TABLE_NAME"))
                      && (schema == null
                          || schema.equalsIgnoreCase(rs.getString("TABLE_SCHEM")))) {
                    found = true;
                    break;
                  }
                }
              }
              if (found) {
                break;
              }
            }
            if (!found) {
              ok = false;
              break;
            }
          }
          if (ok) {
            matched.add(jo("id", s(ds, "id"), "name", s(ds, "name")));
          }
        } catch (Exception e) {
          errors.add(jo("name", s(ds, "name"), "error", e.getClass().getSimpleName()));
        }
      }
      result.add(side, jo("tables", tables, "matches", matched, "errors", errors));
    }
    return result;
  }
}
