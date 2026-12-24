package com.dbmigration.tester.engine;

import static com.dbmigration.tester.util.JsonUtil.G;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.math.BigDecimal;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Oracle 与 GaussDB 查询结果集比对及主键对齐引擎。
 */
@Component
public class ResultComparator {

  public static String norm(JsonElement e, boolean emptyStringAsNull) {
    if (e == null || e.isJsonNull()) {
      return "N";
    }
    if (e.isJsonPrimitive()) {
      JsonPrimitive p = e.getAsJsonPrimitive();
      if (emptyStringAsNull && p.isString() && p.getAsString().isEmpty()) {
        return "N";
      }
      if (p.isNumber()) {
        String raw = p.getAsString();
        try {
          return "D" + new BigDecimal(raw).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException ex) {
          return "S" + raw;
        }
      }
      return "S" + e.toString();
    }
    if (e.isJsonArray()) {
      List<String> x = new ArrayList<String>();
      for (JsonElement v : e.getAsJsonArray()) {
        x.add(norm(v, emptyStringAsNull));
      }
      return G.toJson(x);
    }
    return "S" + e.toString();
  }

  public static String norm(JsonElement e) {
    return norm(e, false);
  }

  public static int typeCategory(int jdbcType) {
    switch (jdbcType) {
      case Types.INTEGER:
      case Types.BIGINT:
      case Types.DECIMAL:
      case Types.NUMERIC:
      case Types.SMALLINT:
      case Types.FLOAT:
      case Types.DOUBLE:
      case Types.REAL:
      case Types.TINYINT:
        return 1;
      case Types.VARCHAR:
      case Types.CHAR:
      case Types.NVARCHAR:
      case Types.NCHAR:
      case Types.LONGVARCHAR:
      case Types.LONGNVARCHAR:
      case Types.CLOB:
      case Types.NCLOB:
        return 2;
      case Types.DATE:
      case Types.TIMESTAMP:
      case Types.TIMESTAMP_WITH_TIMEZONE:
      case Types.TIME:
      case Types.TIME_WITH_TIMEZONE:
        return 3;
      case Types.BINARY:
      case Types.VARBINARY:
      case Types.LONGVARBINARY:
      case Types.BLOB:
        return 4;
      case Types.BOOLEAN:
      case Types.BIT:
        return 5;
      default:
        return jdbcType + 100;
    }
  }

  private static List<String> rows(
      JsonObject q, boolean ordered, boolean normalized, boolean emptyStringAsNull) {
    List<String> x = new ArrayList<String>();
    for (JsonElement e : arr(q, "rows")) {
      x.add(normalized ? norm(e, emptyStringAsNull) : e.toString());
    }
    if (!ordered) {
      Collections.sort(x);
    }
    return x;
  }

  public JsonObject compare(JsonObject oracleRes, JsonObject gaussRes, boolean ordered) {
    return compare(oracleRes, gaussRes, ordered, false);
  }

  public JsonObject compare(
      JsonObject oracleRes, JsonObject gaussRes, boolean ordered, boolean emptyStringAsNull) {
    JsonArray ac = arr(oracleRes, "columns");
    JsonArray zc = arr(gaussRes, "columns");
    boolean structure = ac.size() == zc.size();
    boolean rawStructure = ac.equals(zc);
    if (structure) {
      for (int i = 0; i < ac.size(); i++) {
        JsonObject x = ac.get(i).getAsJsonObject();
        JsonObject y = zc.get(i).getAsJsonObject();
        if (!s(x, "name").equalsIgnoreCase(s(y, "name"))
            || typeCategory(n(x, "jdbcType", 0)) != typeCategory(n(y, "jdbcType", 0))) {
          structure = false;
        }
      }
    }
    boolean same =
        rows(oracleRes, ordered, true, emptyStringAsNull)
            .equals(rows(gaussRes, ordered, true, emptyStringAsNull));
    boolean raw = rows(oracleRes, true, false, false).equals(rows(gaussRes, true, false, false));
    boolean trunc = b(oracleRes, "truncated") || b(gaussRes, "truncated");
    boolean emptyNullOnly = false;
    if (!same && !emptyStringAsNull) {
      if (rows(oracleRes, ordered, true, true).equals(rows(gaussRes, ordered, true, true))) {
        emptyNullOnly = true;
      }
    }
    String status =
        !structure
            ? "结构差异"
            : !same
                ? "数据差异"
                : trunc ? "部分验证" : n(oracleRes, "count", 0) == 0 ? "空结果待确认" : "测试通过";
    JsonObject res =
        jo(
            "structureEqual",
            structure,
            "rawStructureEqual",
            rawStructure,
            "rowsEqual",
            same,
            "rawRowsEqual",
            raw,
            "countEqual",
            n(oracleRes, "count", 0) == n(gaussRes, "count", 0),
            "truncated",
            trunc,
            "status",
            status);
    if (emptyNullOnly) {
      res.addProperty("emptyNullOnly", true);
    }
    return res;
  }

  private static int col(JsonObject q, String name) {
    int index = -1;
    JsonArray a = arr(q, "columns");
    for (int i = 0; i < a.size(); i++) {
      if (s(a.get(i).getAsJsonObject(), "name").equalsIgnoreCase(name)) {
        if (index >= 0) {
          return -1;
        }
        index = i;
      }
    }
    return index;
  }

  static Map<String, Integer> keyed(JsonObject q, String names) {
    Map<String, Integer> out = new LinkedHashMap<String, Integer>();
    int i = 0;
    for (JsonElement el : arr(q, "rows")) {
      JsonArray value = new JsonArray();
      JsonArray row = el.getAsJsonArray();
      for (String key : names.split(",", -1)) {
        int ix = col(q, key.trim());
        if (ix < 0 || ix >= row.size() || row.get(ix).isJsonNull()
            || (row.get(ix).isJsonPrimitive() && row.get(ix).getAsJsonPrimitive().isString()
                && row.get(ix).getAsString().trim().isEmpty())) {
          return null;
        }
        value.add(row.get(ix));
      }
      if (out.put(norm(value), i++) != null) {
        return null;
      }
    }
    return out;
  }

  public JsonObject align(JsonObject a, JsonObject z, String manualKeys) {
    String manual = manualKeys == null ? "" : manualKeys;
    JsonArray ac = arr(a, "columns");
    JsonArray zc = arr(z, "columns");
    if (ac.size() != zc.size()) {
      return jo("message", "列数不同，分开展示两侧结果");
    }
    for (int i = 0; i < ac.size(); i++) {
      if (!s(ac.get(i).getAsJsonObject(), "name")
          .equalsIgnoreCase(s(zc.get(i).getAsJsonObject(), "name"))) {
        return jo("message", "列名或顺序不同，分开展示两侧结果");
      }
    }
    List<String> choices = new ArrayList<String>();
    if (!manual.trim().isEmpty()) {
      choices.add(manual.trim());
    } else {
      for (JsonElement e : ac) {
        String k = s(e.getAsJsonObject(), "name");
        if (k.equalsIgnoreCase("id")) {
          choices.add(0, k);
        } else if (k.matches("(?i).+(_id|_no|_code|_key)$") || k.equalsIgnoreCase("code")) {
          choices.add(k);
        }
      }
    }
    for (String k : choices) {
      Map<String, Integer> left = keyed(a, k);
      Map<String, Integer> right = keyed(z, k);
      if (left == null || right == null || (left.isEmpty() && right.isEmpty())) {
        continue;
      }
      JsonArray pairs = new JsonArray();
      Set<String> all = new LinkedHashSet<String>(left.keySet());
      all.addAll(right.keySet());
      int diffs = 0;
      for (String value : all) {
        int i = left.containsKey(value) ? left.get(value) : -1;
        int j = right.containsKey(value) ? right.get(value) : -1;
        JsonArray fields = new JsonArray();
        if (i >= 0 && j >= 0) {
          JsonArray x = arr(a, "rows").get(i).getAsJsonArray();
          JsonArray y = arr(z, "rows").get(j).getAsJsonArray();
          for (int f = 0; f < Math.max(x.size(), y.size()); f++) {
            if (f >= x.size() || f >= y.size() || !norm(x.get(f)).equals(norm(y.get(f)))) {
              fields.add(f);
            }
          }
        }
        if (i < 0 || j < 0 || fields.size() > 0) {
          diffs++;
        }
        pairs.add(jo("a", i, "b", j, "fields", fields));
      }
      return jo("keys", k, "pairs", pairs, "diffs", diffs, "manual", !manual.isEmpty());
    }
    return jo(
        "message",
        manual.isEmpty() ? "无可靠唯一键，原样展示两侧结果" : "字段缺失、含空值或组合不唯一，请重新指定");
  }
}
