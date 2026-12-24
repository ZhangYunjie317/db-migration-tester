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
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Oracle 与 GaussDB 查询结果集比对及主键对齐引擎。
 */
@Component
public class ResultComparator {

  private static final Pattern MIDNIGHT_PATTERN =
      Pattern.compile("^(\\d{4}-\\d{2}-\\d{2})[ T]00:00:00(?:\\.0+)?$");

  public static class CompareOptions {
    private boolean emptyStringAsNull;
    private boolean ignoreMidnightTime;
    private BigDecimal numericTolerance;
    private final Set<String> ignoreColumns = new LinkedHashSet<String>();

    public CompareOptions() {}

    public static CompareOptions defaults() {
      return new CompareOptions();
    }

    public boolean isEmptyStringAsNull() {
      return emptyStringAsNull;
    }

    public CompareOptions emptyStringAsNull(boolean emptyStringAsNull) {
      this.emptyStringAsNull = emptyStringAsNull;
      return this;
    }

    public boolean isIgnoreMidnightTime() {
      return ignoreMidnightTime;
    }

    public CompareOptions ignoreMidnightTime(boolean ignoreMidnightTime) {
      this.ignoreMidnightTime = ignoreMidnightTime;
      return this;
    }

    public BigDecimal getNumericTolerance() {
      return numericTolerance;
    }

    public CompareOptions numericTolerance(BigDecimal numericTolerance) {
      if (numericTolerance != null && numericTolerance.compareTo(BigDecimal.ZERO) >= 0) {
        this.numericTolerance = numericTolerance;
      } else {
        this.numericTolerance = null;
      }
      return this;
    }

    public Set<String> getIgnoreColumns() {
      return Collections.unmodifiableSet(ignoreColumns);
    }

    public CompareOptions ignoreColumns(Set<String> cols) {
      this.ignoreColumns.clear();
      if (cols != null) {
        for (String col : cols) {
          addIgnoreColumn(col);
        }
      }
      return this;
    }

    public CompareOptions addIgnoreColumn(String col) {
      if (col != null) {
        String trimmed = col.trim();
        if (!trimmed.isEmpty()) {
          this.ignoreColumns.add(trimmed.toUpperCase(Locale.ROOT));
        }
      }
      return this;
    }

    public boolean isIgnored(String colName) {
      if (colName == null || ignoreColumns.isEmpty()) {
        return false;
      }
      return ignoreColumns.contains(colName.trim().toUpperCase(Locale.ROOT));
    }

    public boolean hasPositiveTolerance() {
      return numericTolerance != null && numericTolerance.compareTo(BigDecimal.ZERO) > 0;
    }

    public CompareOptions copy() {
      CompareOptions c = new CompareOptions();
      c.emptyStringAsNull = this.emptyStringAsNull;
      c.ignoreMidnightTime = this.ignoreMidnightTime;
      c.numericTolerance = this.numericTolerance;
      c.ignoreColumns.addAll(this.ignoreColumns);
      return c;
    }

    public JsonObject toJson() {
      JsonObject o = new JsonObject();
      o.addProperty("emptyStringAsNull", emptyStringAsNull);
      o.addProperty("ignoreMidnightTime", ignoreMidnightTime);
      if (numericTolerance != null) {
        o.addProperty("numericTolerance", numericTolerance.toPlainString());
      }
      if (!ignoreColumns.isEmpty()) {
        JsonArray arr = new JsonArray();
        for (String col : ignoreColumns) {
          arr.add(col);
        }
        o.add("ignoreColumns", arr);
      }
      return o;
    }

    public static CompareOptions fromJson(JsonObject req) {
      CompareOptions opts = new CompareOptions();
      if (req == null) {
        return opts;
      }
      if (req.has("compareOptions") && req.get("compareOptions").isJsonObject()) {
        applyFromJson(opts, req.getAsJsonObject("compareOptions"));
      }
      applyFromJson(opts, req);
      return opts;
    }

    private static void applyFromJson(CompareOptions opts, JsonObject src) {
      if (src == null) {
        return;
      }
      if (src.has("emptyStringAsNull")) {
        opts.emptyStringAsNull(b(src, "emptyStringAsNull"));
      }
      if (src.has("ignoreMidnightTime")) {
        opts.ignoreMidnightTime(b(src, "ignoreMidnightTime"));
      }
      if (src.has("numericTolerance") && !src.get("numericTolerance").isJsonNull()) {
        JsonElement el = src.get("numericTolerance");
        if (el.isJsonPrimitive()) {
          String raw = el.getAsString().trim();
          if (!raw.isEmpty()) {
            try {
              BigDecimal tol = new BigDecimal(raw);
              if (tol.compareTo(BigDecimal.ZERO) >= 0) {
                opts.numericTolerance(tol);
              }
            } catch (NumberFormatException ignored) {
            }
          }
        }
      }
      if (src.has("ignoreColumns") && !src.get("ignoreColumns").isJsonNull()) {
        JsonElement el = src.get("ignoreColumns");
        if (el.isJsonArray()) {
          for (JsonElement item : el.getAsJsonArray()) {
            if (item != null && !item.isJsonNull() && item.isJsonPrimitive()) {
              for (String part : item.getAsString().split("[,;\\s]+")) {
                opts.addIgnoreColumn(part);
              }
            }
          }
        } else if (el.isJsonPrimitive()) {
          for (String part : el.getAsString().split("[,;\\s]+")) {
            opts.addIgnoreColumn(part);
          }
        }
      }
    }
  }

  private static String normalizeMidnight(String raw) {
    if (raw == null || raw.length() < 19) {
      return raw;
    }
    Matcher m = MIDNIGHT_PATTERN.matcher(raw);
    return m.matches() ? m.group(1) : raw;
  }

  private static BigDecimal tryNumber(JsonElement e) {
    if (e == null || e.isJsonNull() || !e.isJsonPrimitive()) {
      return null;
    }
    JsonPrimitive p = e.getAsJsonPrimitive();
    if (!p.isNumber()) {
      return null;
    }
    try {
      return new BigDecimal(p.getAsString());
    } catch (NumberFormatException ex) {
      return null;
    }
  }

  public static String norm(JsonElement e, CompareOptions opts) {
    CompareOptions effective = opts == null ? CompareOptions.defaults() : opts;
    if (e == null || e.isJsonNull()) {
      return "N";
    }
    if (e.isJsonPrimitive()) {
      JsonPrimitive p = e.getAsJsonPrimitive();
      if (effective.isEmptyStringAsNull() && p.isString() && p.getAsString().isEmpty()) {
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
      if (p.isString() && effective.isIgnoreMidnightTime()) {
        String raw = p.getAsString();
        String stripped = normalizeMidnight(raw);
        if (!raw.equals(stripped)) {
          return "S" + new JsonPrimitive(stripped).toString();
        }
      }
      return "S" + e.toString();
    }
    if (e.isJsonArray()) {
      List<String> x = new ArrayList<String>();
      for (JsonElement v : e.getAsJsonArray()) {
        x.add(norm(v, effective));
      }
      return G.toJson(x);
    }
    return "S" + e.toString();
  }

  public static String norm(JsonElement e, boolean emptyStringAsNull) {
    return norm(e, CompareOptions.defaults().emptyStringAsNull(emptyStringAsNull));
  }

  public static String norm(JsonElement e) {
    return norm(e, CompareOptions.defaults());
  }

  public static boolean valuesEqual(JsonElement a, JsonElement b, CompareOptions opts) {
    CompareOptions effective = opts == null ? CompareOptions.defaults() : opts;
    if (effective.getNumericTolerance() != null) {
      BigDecimal ba = tryNumber(a);
      BigDecimal bb = tryNumber(b);
      if (ba != null && bb != null) {
        return ba.subtract(bb).abs().compareTo(effective.getNumericTolerance()) <= 0;
      }
    }
    return norm(a, effective).equals(norm(b, effective));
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

  private static List<Integer> activeColumnIndices(JsonArray cols, CompareOptions opts) {
    List<Integer> indices = new ArrayList<Integer>();
    for (int i = 0; i < cols.size(); i++) {
      String name = s(cols.get(i).getAsJsonObject(), "name");
      if (!opts.isIgnored(name)) {
        indices.add(i);
      }
    }
    return indices;
  }

  private static JsonArray projectRow(JsonElement rowEl, List<Integer> indices, boolean filterCols) {
    JsonArray row = rowEl.getAsJsonArray();
    if (!filterCols) {
      return row;
    }
    JsonArray projected = new JsonArray();
    for (int idx : indices) {
      if (idx < row.size()) {
        projected.add(row.get(idx));
      }
    }
    return projected;
  }

  private static List<String> rows(
      JsonObject q,
      boolean ordered,
      boolean normalized,
      CompareOptions opts,
      List<Integer> indices,
      boolean filterCols) {
    List<String> x = new ArrayList<String>();
    for (JsonElement e : arr(q, "rows")) {
      JsonArray projected = projectRow(e, indices, filterCols);
      x.add(normalized ? norm(projected, opts) : projected.toString());
    }
    if (!ordered) {
      Collections.sort(x);
    }
    return x;
  }

  private static boolean rowEqualWithTolerance(JsonArray a, JsonArray b, CompareOptions opts) {
    if (a.size() != b.size()) {
      return false;
    }
    for (int i = 0; i < a.size(); i++) {
      if (!valuesEqual(a.get(i), b.get(i), opts)) {
        return false;
      }
    }
    return true;
  }

  private static String nonNumericBucketKey(JsonArray row, CompareOptions opts) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < row.size(); i++) {
      if (i > 0) {
        sb.append('\u001f');
      }
      JsonElement cell = row.get(i);
      if (tryNumber(cell) != null) {
        sb.append("#N");
      } else {
        sb.append(norm(cell, opts));
      }
    }
    return sb.toString();
  }

  private static boolean compareRows(
      JsonObject oracleRes,
      JsonObject gaussRes,
      boolean ordered,
      CompareOptions opts,
      List<Integer> aIndices,
      List<Integer> zIndices,
      boolean filterCols) {
    if (!opts.hasPositiveTolerance()) {
      return rows(oracleRes, ordered, true, opts, aIndices, filterCols)
          .equals(rows(gaussRes, ordered, true, opts, zIndices, filterCols));
    }

    JsonArray aRaw = arr(oracleRes, "rows");
    JsonArray zRaw = arr(gaussRes, "rows");
    if (aRaw.size() != zRaw.size()) {
      return false;
    }
    int count = aRaw.size();
    if (count == 0) {
      return true;
    }

    List<JsonArray> aRows = new ArrayList<JsonArray>(count);
    List<JsonArray> zRows = new ArrayList<JsonArray>(count);
    for (int i = 0; i < count; i++) {
      aRows.add(projectRow(aRaw.get(i), aIndices, filterCols));
      zRows.add(projectRow(zRaw.get(i), zIndices, filterCols));
    }

    if (ordered) {
      for (int i = 0; i < count; i++) {
        if (!rowEqualWithTolerance(aRows.get(i), zRows.get(i), opts)) {
          return false;
        }
      }
      return true;
    }

    Map<String, List<JsonArray>> bucketsA = new LinkedHashMap<String, List<JsonArray>>();
    Map<String, List<JsonArray>> bucketsZ = new LinkedHashMap<String, List<JsonArray>>();
    for (int i = 0; i < count; i++) {
      String ka = nonNumericBucketKey(aRows.get(i), opts);
      List<JsonArray> la = bucketsA.get(ka);
      if (la == null) {
        la = new ArrayList<JsonArray>();
        bucketsA.put(ka, la);
      }
      la.add(aRows.get(i));

      String kz = nonNumericBucketKey(zRows.get(i), opts);
      List<JsonArray> lz = bucketsZ.get(kz);
      if (lz == null) {
        lz = new ArrayList<JsonArray>();
        bucketsZ.put(kz, lz);
      }
      lz.add(zRows.get(i));
    }

    if (bucketsA.size() != bucketsZ.size()) {
      return false;
    }
    for (Map.Entry<String, List<JsonArray>> entry : bucketsA.entrySet()) {
      List<JsonArray> left = entry.getValue();
      List<JsonArray> right = bucketsZ.get(entry.getKey());
      if (right == null || left.size() != right.size()) {
        return false;
      }
      if (!matchBucketWithTolerance(left, right, opts)) {
        return false;
      }
    }
    return true;
  }

  private static boolean matchBucketWithTolerance(
      List<JsonArray> left, List<JsonArray> right, CompareOptions opts) {
    // Fast path: eliminate exact normalized matches first.
    Map<String, List<Integer>> rightByNorm = new LinkedHashMap<String, List<Integer>>();
    boolean[] rightUsed = new boolean[right.size()];
    for (int j = 0; j < right.size(); j++) {
      String key = norm(right.get(j), opts);
      List<Integer> list = rightByNorm.get(key);
      if (list == null) {
        list = new ArrayList<Integer>();
        rightByNorm.put(key, list);
      }
      list.add(j);
    }

    List<JsonArray> remLeft = new ArrayList<JsonArray>();
    for (JsonArray lRow : left) {
      String key = norm(lRow, opts);
      List<Integer> list = rightByNorm.get(key);
      if (list != null && !list.isEmpty()) {
        int matchedIdx = list.remove(list.size() - 1);
        rightUsed[matchedIdx] = true;
      } else {
        remLeft.add(lRow);
      }
    }
    if (remLeft.isEmpty()) {
      return true;
    }

    List<JsonArray> remRight = new ArrayList<JsonArray>();
    for (int j = 0; j < right.size(); j++) {
      if (!rightUsed[j]) {
        remRight.add(right.get(j));
      }
    }
    int m = remLeft.size();
    if (m != remRight.size()) {
      return false;
    }

    // Exact bipartite matching (Kuhn's algorithm) for tolerance-compatible rows.
    int[] matchRight = new int[m];
    Arrays.fill(matchRight, -1);
    for (int u = 0; u < m; u++) {
      boolean[] visited = new boolean[m];
      if (!kuhnDfs(u, remLeft, remRight, opts, visited, matchRight)) {
        return false;
      }
    }
    return true;
  }

  private static boolean kuhnDfs(
      int u,
      List<JsonArray> left,
      List<JsonArray> right,
      CompareOptions opts,
      boolean[] visited,
      int[] matchRight) {
    JsonArray lu = left.get(u);
    for (int v = 0; v < right.size(); v++) {
      if (visited[v]) {
        continue;
      }
      if (rowEqualWithTolerance(lu, right.get(v), opts)) {
        visited[v] = true;
        if (matchRight[v] < 0
            || kuhnDfs(matchRight[v], left, right, opts, visited, matchRight)) {
          matchRight[v] = u;
          return true;
        }
      }
    }
    return false;
  }

  public JsonObject compare(JsonObject oracleRes, JsonObject gaussRes, boolean ordered) {
    return compare(oracleRes, gaussRes, ordered, CompareOptions.defaults());
  }

  public JsonObject compare(
      JsonObject oracleRes, JsonObject gaussRes, boolean ordered, boolean emptyStringAsNull) {
    return compare(
        oracleRes,
        gaussRes,
        ordered,
        CompareOptions.defaults().emptyStringAsNull(emptyStringAsNull));
  }

  public JsonObject compare(
      JsonObject oracleRes, JsonObject gaussRes, boolean ordered, CompareOptions options) {
    CompareOptions opts = options == null ? CompareOptions.defaults() : options;
    JsonArray ac = arr(oracleRes, "columns");
    JsonArray zc = arr(gaussRes, "columns");
    boolean filterCols = !opts.getIgnoreColumns().isEmpty();
    List<Integer> aIndices = activeColumnIndices(ac, opts);
    List<Integer> zIndices = activeColumnIndices(zc, opts);

    boolean structure = aIndices.size() == zIndices.size();
    boolean rawStructure = ac.equals(zc);
    JsonArray columnMetaDiffs = new JsonArray();
    if (structure) {
      for (int i = 0; i < aIndices.size(); i++) {
        JsonObject x = ac.get(aIndices.get(i)).getAsJsonObject();
        JsonObject y = zc.get(zIndices.get(i)).getAsJsonObject();
        int xJdbc = n(x, "jdbcType", 0);
        int yJdbc = n(y, "jdbcType", 0);
        if (!s(x, "name").equalsIgnoreCase(s(y, "name"))
            || typeCategory(xJdbc) != typeCategory(yJdbc)) {
          structure = false;
        } else {
          boolean typeDiff = !s(x, "type").equalsIgnoreCase(s(y, "type"));
          boolean jdbcDiff = xJdbc != yJdbc;
          boolean precDiff =
              (x.has("precision") || y.has("precision"))
                  && n(x, "precision", 0) != n(y, "precision", 0);
          boolean scaleDiff =
              (x.has("scale") || y.has("scale")) && n(x, "scale", 0) != n(y, "scale", 0);
          if (typeDiff || jdbcDiff || precDiff || scaleDiff) {
            JsonObject diff =
                jo(
                    "column",
                    s(x, "name"),
                    "oracleType",
                    s(x, "type"),
                    "gaussType",
                    s(y, "type"),
                    "oracleJdbcType",
                    xJdbc,
                    "gaussJdbcType",
                    yJdbc);
            if (precDiff) {
              diff.addProperty("oraclePrecision", n(x, "precision", 0));
              diff.addProperty("gaussPrecision", n(y, "precision", 0));
            }
            if (scaleDiff) {
              diff.addProperty("oracleScale", n(x, "scale", 0));
              diff.addProperty("gaussScale", n(y, "scale", 0));
            }
            columnMetaDiffs.add(diff);
          }
        }
      }
    }

    boolean same = compareRows(oracleRes, gaussRes, ordered, opts, aIndices, zIndices, filterCols);
    boolean raw =
        rows(oracleRes, true, false, CompareOptions.defaults(), aIndices, false)
            .equals(rows(gaussRes, true, false, CompareOptions.defaults(), zIndices, false));
    boolean trunc = b(oracleRes, "truncated") || b(gaussRes, "truncated");
    boolean unorderedTruncated = trunc && !ordered;

    boolean emptyNullOnly = false;
    if (!same && !opts.isEmptyStringAsNull()) {
      CompareOptions withEmptyNull = opts.copy().emptyStringAsNull(true);
      if (compareRows(oracleRes, gaussRes, ordered, withEmptyNull, aIndices, zIndices, filterCols)) {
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
            status,
            "columnMetaDiffs",
            columnMetaDiffs);
    if (emptyNullOnly) {
      res.addProperty("emptyNullOnly", true);
    }
    if (unorderedTruncated) {
      res.addProperty("unorderedTruncated", true);
      res.addProperty(
          "warning",
          "结果集达到行数上限且未包含 ORDER BY，两侧截断子集可能不同，存在误报数据差异风险；建议补充 ORDER BY 或缩小查询条件");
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
    return keyed(q, names, CompareOptions.defaults());
  }

  static Map<String, Integer> keyed(JsonObject q, String names, CompareOptions opts) {
    CompareOptions effective = opts == null ? CompareOptions.defaults() : opts;
    Map<String, Integer> out = new LinkedHashMap<String, Integer>();
    int i = 0;
    for (JsonElement el : arr(q, "rows")) {
      JsonArray value = new JsonArray();
      JsonArray row = el.getAsJsonArray();
      for (String key : names.split(",", -1)) {
        int ix = col(q, key.trim());
        if (ix < 0
            || ix >= row.size()
            || row.get(ix).isJsonNull()
            || (row.get(ix).isJsonPrimitive()
                && row.get(ix).getAsJsonPrimitive().isString()
                && row.get(ix).getAsString().trim().isEmpty())) {
          return null;
        }
        value.add(row.get(ix));
      }
      if (out.put(norm(value, effective), i++) != null) {
        return null;
      }
    }
    return out;
  }

  public JsonObject align(JsonObject a, JsonObject z, String manualKeys) {
    return align(a, z, manualKeys, CompareOptions.defaults());
  }

  public JsonObject align(
      JsonObject a, JsonObject z, String manualKeys, CompareOptions options) {
    CompareOptions opts = options == null ? CompareOptions.defaults() : options;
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
        if (opts.isIgnored(k)) {
          continue;
        }
        if (k.equalsIgnoreCase("id")) {
          choices.add(0, k);
        } else if (k.matches("(?i).+(_id|_no|_code|_key)$") || k.equalsIgnoreCase("code")) {
          choices.add(k);
        }
      }
    }
    for (String k : choices) {
      Map<String, Integer> left = keyed(a, k, opts);
      Map<String, Integer> right = keyed(z, k, opts);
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
          int maxCols = Math.max(x.size(), y.size());
          for (int f = 0; f < maxCols; f++) {
            String colName = f < ac.size() ? s(ac.get(f).getAsJsonObject(), "name") : "";
            if (!colName.isEmpty() && opts.isIgnored(colName)) {
              continue;
            }
            if (f >= x.size() || f >= y.size() || !valuesEqual(x.get(f), y.get(f), opts)) {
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
