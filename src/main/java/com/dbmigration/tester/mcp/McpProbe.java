package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.*;

import com.dbmigration.tester.engine.SqlClassifier;
import com.dbmigration.tester.service.JdbcConnectionManager;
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

/**
 * 自由只读探查查询器：支持任意 SELECT / 只读 WITH ... SELECT，禁止分号多语句及写操作。
 * 可按 caseId（配合 side=source/target）或直接传 sourceId 查源库/目标库。
 */
final class McpProbe {

  static final int DEFAULT_LIMIT = 20;
  static final int MAX_LIMIT = 200;
  private static final int QUERY_TIMEOUT_SECONDS = 15;
  private static final int MAX_LOB_CHARS = 4096;

  private McpProbe() {}

  static JsonObject query(JdbcConnectionManager manager, JsonObject c, JsonObject q)
      throws Exception {
    String side = resolveSide(q);
    String explicitSourceId = s(q, "sourceId").trim();
    String sourceId;
    boolean usedSide = false;
    if (!explicitSourceId.isEmpty()) {
      sourceId = explicitSourceId;
    } else {
      require(c != null && c.size() > 0, "缺少参数 caseId 或 sourceId");
      sourceId = s(c, side).trim();
      require(!sourceId.isEmpty(), "用例未配置 " + side + " 数据源");
      usedSide = true;
    }
    JsonObject result = query(manager, sourceId, q);
    if (usedSide) {
      result.addProperty("side", side);
    }
    return result;
  }

  static JsonObject query(JdbcConnectionManager manager, String sourceId, JsonObject q)
      throws Exception {
    require(sourceId != null && !sourceId.trim().isEmpty(), "缺少数据源 sourceId");
    String sql = s(q, "sql").trim();
    require(!sql.isEmpty(), "缺少参数 sql");

    String kind = SqlClassifier.kind(sql);
    require("SELECT".equals(kind), "仅允许只读 SELECT 查询（支持只读 WITH ... SELECT）");

    require(
        !q.has("args") || q.get("args").isJsonNull() || q.get("args").isJsonArray(),
        "args 必须为数组");
    JsonArray args = arr(q, "args");
    int placeholderCount = countPlaceholders(sql);
    require(
        placeholderCount == args.size(),
        "请按 ? 顺序传入相同数量的 args（SQL 含 " + placeholderCount + " 个 ?，实际传入 " + args.size() + " 个）");
    for (int i = 0; i < args.size(); i++) {
      JsonElement el = args.get(i);
      require(
          el == null || el.isJsonNull() || el.isJsonPrimitive(),
          "args 仅接受字符串、数字、布尔或 null");
    }

    int limit = Math.min(MAX_LIMIT, Math.max(1, n(q, "limit", DEFAULT_LIMIT)));
    JsonArray columns = new JsonArray();
    JsonArray rows = new JsonArray();
    boolean truncated = false;

    try (Connection con = manager.connect(sourceId);
        PreparedStatement ps = con.prepareStatement(sql)) {
      ps.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
      ps.setMaxRows(limit + 1);
      for (int i = 0; i < args.size(); i++) {
        JsonElement el = args.get(i);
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
          JsonObject row = new JsonObject();
          for (int i = 1; i <= colCount; i++) {
            addCellValue(row, colKeys.get(i - 1), rs, i);
          }
          rows.add(row);
        }
      }
    }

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
            "nextHint",
            rows.size() == 0
                ? "未查到数据，请调整条件或切换表/数据源查询"
                : "可直接使用查出的数据组装 values，调用 validate_test_parameters 进行双库验证");
    if (truncated) {
      out.addProperty("truncated", true);
    }
    return out;
  }

  private static String resolveSide(JsonObject q) {
    String side = s(q, "side").trim().toLowerCase(Locale.ROOT);
    if (side.isEmpty()) {
      return "source";
    }
    require("source".equals(side) || "target".equals(side), "side 仅支持 source 或 target");
    return side;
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

  private static void addCellValue(JsonObject row, String key, ResultSet rs, int index)
      throws SQLException {
    Object o = rs.getObject(index);
    if (o == null) {
      row.add(key, JsonNull.INSTANCE);
    } else if (o instanceof Number) {
      if ((o instanceof Double && (((Double) o).isNaN() || ((Double) o).isInfinite()))
          || (o instanceof Float && (((Float) o).isNaN() || ((Float) o).isInfinite()))) {
        row.addProperty(key, o.toString());
      } else {
        row.addProperty(key, (Number) o);
      }
    } else if (o instanceof Boolean) {
      row.addProperty(key, (Boolean) o);
    } else if (o instanceof byte[]) {
      byte[] raw = (byte[]) o;
      byte[] slice = raw.length > MAX_LOB_CHARS ? Arrays.copyOf(raw, MAX_LOB_CHARS) : raw;
      row.addProperty(key, Base64.getEncoder().encodeToString(slice));
    } else if (o instanceof Blob) {
      Blob blob = (Blob) o;
      try {
        long len = blob.length();
        int readLen = (int) Math.min(len, MAX_LOB_CHARS);
        byte[] raw = readLen <= 0 ? new byte[0] : blob.getBytes(1L, readLen);
        row.addProperty(key, Base64.getEncoder().encodeToString(raw));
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
        int readLen = (int) Math.min(len, MAX_LOB_CHARS);
        String text = readLen <= 0 ? "" : clob.getSubString(1L, readLen);
        if (len > MAX_LOB_CHARS) {
          text = text + "...(truncated)";
        }
        row.addProperty(key, text);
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
          row.add(key, JsonNull.INSTANCE);
        } else {
          row.addProperty(
              key, v.length() > MAX_LOB_CHARS ? v.substring(0, MAX_LOB_CHARS) + "...(truncated)" : v);
        }
      } finally {
        try {
          xmlObj.free();
        } catch (Throwable ignored) {
        }
      }
    } else if (o instanceof Timestamp || o instanceof Date || o instanceof Time) {
      row.addProperty(key, o.toString());
    } else {
      String v = rs.getString(index);
      if (v == null) {
        row.add(key, JsonNull.INSTANCE);
      } else {
        row.addProperty(key, v);
      }
    }
  }
}
