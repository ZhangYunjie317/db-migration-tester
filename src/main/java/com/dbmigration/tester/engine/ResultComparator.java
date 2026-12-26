package com.dbmigration.tester.engine;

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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Oracle 与 GaussDB 查询结果集比对及主键对齐引擎。
 */
@Component
public class ResultComparator {

  private static final Pattern AUTO_KEY_SUFFIX_PATTERN =
      Pattern.compile("(?i).+(_id|_no|_code|_key)$");
  private static final CompareOptions DEFAULT_OPTS = new CompareOptions();
  private static final CompareOptions EMPTY_AS_NULL_OPTS =
      new CompareOptions().emptyStringAsNull(true);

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

  private static boolean isAsciiDigit(char c) {
    return c >= '0' && c <= '9';
  }

  private static String normalizeMidnight(String raw) {
    if (raw == null) {
      return null;
    }
    int len = raw.length();
    if (len < 19) {
      return raw;
    }
    char sep = raw.charAt(10);
    if (sep != ' ' && sep != 'T') {
      return raw;
    }
    if (raw.charAt(4) != '-'
        || raw.charAt(7) != '-'
        || !raw.startsWith("00:00:00", 11)) {
      return raw;
    }
    if (!isAsciiDigit(raw.charAt(0))
        || !isAsciiDigit(raw.charAt(1))
        || !isAsciiDigit(raw.charAt(2))
        || !isAsciiDigit(raw.charAt(3))
        || !isAsciiDigit(raw.charAt(5))
        || !isAsciiDigit(raw.charAt(6))
        || !isAsciiDigit(raw.charAt(8))
        || !isAsciiDigit(raw.charAt(9))) {
      return raw;
    }
    if (len == 19) {
      return raw.substring(0, 10);
    }
    if (len == 20 || raw.charAt(19) != '.') {
      return raw;
    }
    for (int i = 20; i < len; i++) {
      if (raw.charAt(i) != '0') {
        return raw;
      }
    }
    return raw.substring(0, 10);
  }

  private static boolean isCanonicalNumber(String raw) {
    int len = raw.length();
    if (len == 0) {
      return false;
    }
    int i = 0;
    boolean neg = false;
    if (raw.charAt(0) == '-') {
      neg = true;
      i = 1;
      if (i >= len) {
        return false;
      }
    }
    char first = raw.charAt(i);
    if (first == '0') {
      i++;
      if (i == len) {
        return !neg;
      }
      if (raw.charAt(i) != '.') {
        return false;
      }
    } else if (first >= '1' && first <= '9') {
      i++;
      while (i < len) {
        char c = raw.charAt(i);
        if (c >= '0' && c <= '9') {
          i++;
        } else {
          break;
        }
      }
      if (i == len) {
        return true;
      }
      if (raw.charAt(i) != '.') {
        return false;
      }
    } else {
      return false;
    }
    i++;
    if (i == len) {
      return false;
    }
    char last = 0;
    while (i < len) {
      char c = raw.charAt(i);
      if (c < '0' || c > '9') {
        return false;
      }
      last = c;
      i++;
    }
    return last != '0';
  }

  private static BigDecimal parseBigDecimal(String raw) {
    if (raw == null || raw.isEmpty()) {
      return null;
    }
    char c0 = raw.charAt(0);
    if ((c0 < '0' || c0 > '9') && c0 != '-' && c0 != '+' && c0 != '.') {
      return null;
    }
    try {
      return new BigDecimal(raw);
    } catch (NumberFormatException ex) {
      return null;
    }
  }

  private static String normalizeNumber(String raw) {
    if (isCanonicalNumber(raw)) {
      return raw;
    }
    BigDecimal bd = parseBigDecimal(raw);
    if (bd == null) {
      return null;
    }
    if (bd.compareTo(BigDecimal.ZERO) == 0) {
      return "0";
    }
    return bd.stripTrailingZeros().toPlainString();
  }

  private static boolean isValidNumber(JsonElement e) {
    if (e == null || e.isJsonNull() || !e.isJsonPrimitive()) {
      return false;
    }
    JsonPrimitive p = e.getAsJsonPrimitive();
    if (!p.isNumber()) {
      return false;
    }
    String raw = p.getAsString();
    return isCanonicalNumber(raw) || parseBigDecimal(raw) != null;
  }

  private static void appendLengthPrefixedCell(
      StringBuilder sb, JsonElement e, CompareOptions opts) {
    if (e == null || e.isJsonNull()) {
      sb.append("1:N|");
      return;
    }
    if (e.isJsonPrimitive()) {
      JsonPrimitive p = e.getAsJsonPrimitive();
      if (p.isString()) {
        String raw = p.getAsString();
        if (opts.isEmptyStringAsNull() && raw.isEmpty()) {
          sb.append("1:N|");
          return;
        }
        if (opts.isIgnoreMidnightTime()) {
          raw = normalizeMidnight(raw);
        }
        sb.append(raw.length() + 1).append(":T").append(raw).append('|');
        return;
      }
      if (p.isNumber()) {
        String raw = p.getAsString();
        String normalized = normalizeNumber(raw);
        if (normalized != null) {
          sb.append(normalized.length() + 1).append(":D").append(normalized).append('|');
        } else {
          sb.append(raw.length() + 1).append(":X").append(raw).append('|');
        }
        return;
      }
      if (p.isBoolean()) {
        sb.append(p.getAsBoolean() ? "5:Btrue|" : "6:Bfalse|");
        return;
      }
    }
    String nested = norm(e, opts);
    sb.append(nested.length()).append(':').append(nested).append('|');
  }

  private static void appendNormArray(
      StringBuilder sb, JsonArray arr, int[] keepCols, CompareOptions opts) {
    if (keepCols == null) {
      int size = arr.size();
      sb.append('A').append(size).append('[');
      for (int i = 0; i < size; i++) {
        appendLengthPrefixedCell(sb, arr.get(i), opts);
      }
    } else {
      int count = projectedSize(arr, keepCols);
      sb.append('A').append(count).append('[');
      for (int i = 0; i < count; i++) {
        appendLengthPrefixedCell(sb, arr.get(keepCols[i]), opts);
      }
    }
  }

  private static String normRow(
      JsonArray row, int[] keepCols, CompareOptions opts, StringBuilder reusableSb) {
    reusableSb.setLength(0);
    appendNormArray(reusableSb, row, keepCols, opts);
    return reusableSb.toString();
  }

  public static String norm(JsonElement e, CompareOptions opts) {
    CompareOptions effective = opts == null ? DEFAULT_OPTS : opts;
    if (e == null || e.isJsonNull()) {
      return "N";
    }
    if (e.isJsonPrimitive()) {
      JsonPrimitive p = e.getAsJsonPrimitive();
      if (p.isString()) {
        String raw = p.getAsString();
        if (effective.isEmptyStringAsNull() && raw.isEmpty()) {
          return "N";
        }
        if (effective.isIgnoreMidnightTime()) {
          raw = normalizeMidnight(raw);
        }
        return "T" + raw;
      }
      if (p.isNumber()) {
        String raw = p.getAsString();
        String normalized = normalizeNumber(raw);
        return normalized != null ? "D" + normalized : "X" + raw;
      }
      if (p.isBoolean()) {
        return p.getAsBoolean() ? "Btrue" : "Bfalse";
      }
      return "O" + e.toString();
    }
    if (e.isJsonArray()) {
      JsonArray arr = e.getAsJsonArray();
      StringBuilder sb = new StringBuilder(Math.max(32, arr.size() * 16));
      appendNormArray(sb, arr, null, effective);
      return sb.toString();
    }
    return "O" + e.toString();
  }

  public static String norm(JsonElement e, boolean emptyStringAsNull) {
    return norm(e, emptyStringAsNull ? EMPTY_AS_NULL_OPTS : DEFAULT_OPTS);
  }

  public static String norm(JsonElement e) {
    return norm(e, DEFAULT_OPTS);
  }

  public static boolean valuesEqual(JsonElement a, JsonElement b, CompareOptions opts) {
    if (a == b) {
      return true;
    }
    CompareOptions effective = opts == null ? DEFAULT_OPTS : opts;
    boolean aNull = a == null || a.isJsonNull();
    boolean bNull = b == null || b.isJsonNull();
    if (aNull || bNull) {
      if (aNull && bNull) {
        return true;
      }
      if (!effective.isEmptyStringAsNull()) {
        return false;
      }
      JsonElement other = aNull ? b : a;
      return other.isJsonPrimitive()
          && other.getAsJsonPrimitive().isString()
          && other.getAsString().isEmpty();
    }
    if (a.isJsonPrimitive() && b.isJsonPrimitive()) {
      JsonPrimitive pa = a.getAsJsonPrimitive();
      JsonPrimitive pb = b.getAsJsonPrimitive();
      if (pa.isString() && pb.isString()) {
        String sa = pa.getAsString();
        String sb = pb.getAsString();
        if (sa.equals(sb)) {
          return true;
        }
        return effective.isIgnoreMidnightTime()
            && normalizeMidnight(sa).equals(normalizeMidnight(sb));
      }
      if (pa.isNumber() && pb.isNumber()) {
        String ra = pa.getAsString();
        String rb = pb.getAsString();
        if (ra.equals(rb)) {
          return true;
        }
        BigDecimal tol = effective.getNumericTolerance();
        if (tol != null) {
          BigDecimal ba = parseBigDecimal(ra);
          BigDecimal bb = parseBigDecimal(rb);
          if (ba != null && bb != null) {
            return ba.subtract(bb).abs().compareTo(tol) <= 0;
          }
          return false;
        }
        if (isCanonicalNumber(ra) && isCanonicalNumber(rb)) {
          return false;
        }
        BigDecimal ba = parseBigDecimal(ra);
        BigDecimal bb = parseBigDecimal(rb);
        if (ba != null && bb != null) {
          return ba.compareTo(bb) == 0;
        }
        return false;
      }
      if (pa.isBoolean() && pb.isBoolean()) {
        return pa.getAsBoolean() == pb.getAsBoolean();
      }
      return false;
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

  private static int[] activeColumnIndices(JsonArray cols, CompareOptions opts) {
    int total = cols.size();
    if (opts.getIgnoreColumns().isEmpty()) {
      int[] all = new int[total];
      for (int i = 0; i < total; i++) {
        all[i] = i;
      }
      return all;
    }
    int[] tmp = new int[total];
    int count = 0;
    for (int i = 0; i < total; i++) {
      String name = s(cols.get(i).getAsJsonObject(), "name");
      if (!opts.isIgnored(name)) {
        tmp[count++] = i;
      }
    }
    return count == total ? tmp : Arrays.copyOf(tmp, count);
  }

  private static int projectedSize(JsonArray row, int[] keepCols) {
    if (keepCols == null) {
      return row.size();
    }
    int rSize = row.size();
    int kLen = keepCols.length;
    if (kLen == 0 || keepCols[kLen - 1] < rSize) {
      return kLen;
    }
    int count = 0;
    while (count < kLen && keepCols[count] < rSize) {
      count++;
    }
    return count;
  }

  private static JsonArray projectRow(JsonArray row, int[] keepCols) {
    if (keepCols == null) {
      return row;
    }
    int count = projectedSize(row, keepCols);
    JsonArray projected = new JsonArray();
    for (int i = 0; i < count; i++) {
      projected.add(row.get(keepCols[i]));
    }
    return projected;
  }

  private static boolean rowEqual(
      JsonArray a, JsonArray b, int[] aKeep, int[] zKeep, CompareOptions opts) {
    if (aKeep == null && zKeep == null) {
      int len = a.size();
      if (len != b.size()) {
        return false;
      }
      for (int i = 0; i < len; i++) {
        if (!valuesEqual(a.get(i), b.get(i), opts)) {
          return false;
        }
      }
      return true;
    }
    int aLen = projectedSize(a, aKeep);
    int zLen = projectedSize(b, zKeep);
    if (aLen != zLen) {
      return false;
    }
    for (int i = 0; i < aLen; i++) {
      JsonElement ea = aKeep == null ? a.get(i) : a.get(aKeep[i]);
      JsonElement ez = zKeep == null ? b.get(i) : b.get(zKeep[i]);
      if (!valuesEqual(ea, ez, opts)) {
        return false;
      }
    }
    return true;
  }

  private static boolean rowEqualWithTolerance(JsonArray a, JsonArray b, CompareOptions opts) {
    int len = a.size();
    if (len != b.size()) {
      return false;
    }
    for (int i = 0; i < len; i++) {
      if (!valuesEqual(a.get(i), b.get(i), opts)) {
        return false;
      }
    }
    return true;
  }

  private static boolean rowsRawEqual(JsonArray oracleRows, JsonArray gaussRows) {
    int size = oracleRows.size();
    if (size != gaussRows.size()) {
      return false;
    }
    for (int i = 0; i < size; i++) {
      if (!oracleRows.get(i).equals(gaussRows.get(i))) {
        return false;
      }
    }
    return true;
  }

  private static String nonNumericBucketKey(
      JsonArray row, CompareOptions opts, StringBuilder reusableSb) {
    reusableSb.setLength(0);
    int size = row.size();
    reusableSb.append('B').append(size).append('[');
    for (int i = 0; i < size; i++) {
      JsonElement cell = row.get(i);
      if (isValidNumber(cell)) {
        reusableSb.append("#N|");
      } else {
        appendLengthPrefixedCell(reusableSb, cell, opts);
      }
    }
    return reusableSb.toString();
  }

  private static boolean compareRows(
      JsonArray oracleRows,
      JsonArray gaussRows,
      boolean ordered,
      CompareOptions opts,
      int[] aKeep,
      int[] zKeep) {
    int count = oracleRows.size();
    if (count != gaussRows.size()) {
      return false;
    }
    if (count == 0) {
      return true;
    }

    if (ordered) {
      for (int i = 0; i < count; i++) {
        JsonArray aRow = oracleRows.get(i).getAsJsonArray();
        JsonArray zRow = gaussRows.get(i).getAsJsonArray();
        if (!rowEqual(aRow, zRow, aKeep, zKeep, opts)) {
          return false;
        }
      }
      return true;
    }

    int estColCount = Math.max(8, oracleRows.get(0).getAsJsonArray().size());
    StringBuilder sb = new StringBuilder(estColCount * 16);

    if (!opts.hasPositiveTolerance()) {
      Map<String, Integer> counts = new HashMap<String, Integer>((int) (count / 0.75f) + 1);
      for (int i = 0; i < count; i++) {
        String key = normRow(oracleRows.get(i).getAsJsonArray(), aKeep, opts, sb);
        Integer prev = counts.get(key);
        counts.put(key, prev == null ? Integer.valueOf(1) : Integer.valueOf(prev.intValue() + 1));
      }
      for (int i = 0; i < count; i++) {
        String key = normRow(gaussRows.get(i).getAsJsonArray(), zKeep, opts, sb);
        Integer prev = counts.get(key);
        if (prev == null) {
          return false;
        }
        int next = prev.intValue() - 1;
        if (next == 0) {
          counts.remove(key);
        } else {
          counts.put(key, Integer.valueOf(next));
        }
      }
      return counts.isEmpty();
    }

    Map<String, List<JsonArray>> bucketsA =
        new HashMap<String, List<JsonArray>>((int) (count / 0.75f) + 1);
    Map<String, List<JsonArray>> bucketsZ =
        new HashMap<String, List<JsonArray>>((int) (count / 0.75f) + 1);
    for (int i = 0; i < count; i++) {
      JsonArray aRow = projectRow(oracleRows.get(i).getAsJsonArray(), aKeep);
      String ka = nonNumericBucketKey(aRow, opts, sb);
      List<JsonArray> la = bucketsA.get(ka);
      if (la == null) {
        la = new ArrayList<JsonArray>(2);
        bucketsA.put(ka, la);
      }
      la.add(aRow);

      JsonArray zRow = projectRow(gaussRows.get(i).getAsJsonArray(), zKeep);
      String kz = nonNumericBucketKey(zRow, opts, sb);
      List<JsonArray> lz = bucketsZ.get(kz);
      if (lz == null) {
        lz = new ArrayList<JsonArray>(2);
        bucketsZ.put(kz, lz);
      }
      lz.add(zRow);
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
      if (!matchBucketWithTolerance(left, right, opts, sb)) {
        return false;
      }
    }
    return true;
  }

  private static boolean matchBucketWithTolerance(
      List<JsonArray> left, List<JsonArray> right, CompareOptions opts, StringBuilder reusableSb) {
    if (left.size() == 1) {
      return rowEqualWithTolerance(left.get(0), right.get(0), opts);
    }

    // Fast path: eliminate exact normalized matches first.
    Map<String, List<Integer>> rightByNorm =
        new HashMap<String, List<Integer>>((int) (right.size() / 0.75f) + 1);
    boolean[] rightUsed = new boolean[right.size()];
    for (int j = 0; j < right.size(); j++) {
      String key = normRow(right.get(j), null, opts, reusableSb);
      List<Integer> list = rightByNorm.get(key);
      if (list == null) {
        list = new ArrayList<Integer>(2);
        rightByNorm.put(key, list);
      }
      list.add(j);
    }

    List<JsonArray> remLeft = new ArrayList<JsonArray>();
    for (JsonArray lRow : left) {
      String key = normRow(lRow, null, opts, reusableSb);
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

    List<JsonArray> remRight = new ArrayList<JsonArray>(remLeft.size());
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
    return compare(oracleRes, gaussRes, ordered, DEFAULT_OPTS);
  }

  public JsonObject compare(
      JsonObject oracleRes, JsonObject gaussRes, boolean ordered, boolean emptyStringAsNull) {
    return compare(
        oracleRes,
        gaussRes,
        ordered,
        emptyStringAsNull ? EMPTY_AS_NULL_OPTS : DEFAULT_OPTS);
  }

  public JsonObject compare(
      JsonObject oracleRes, JsonObject gaussRes, boolean ordered, CompareOptions options) {
    CompareOptions opts = options == null ? DEFAULT_OPTS : options;
    return compareQuery(oracleRes, gaussRes, ordered, opts, false);
  }

  static boolean anonymousExpression(String sql) {
    try {
      net.sf.jsqlparser.statement.select.Select select =
          (net.sf.jsqlparser.statement.select.Select) net.sf.jsqlparser.parser.CCJSqlParserUtil.parse(sql);
      net.sf.jsqlparser.statement.select.PlainSelect body =
          (net.sf.jsqlparser.statement.select.PlainSelect) select.getSelectBody();
      if (body.getSelectItems().size() != 1) return false;
      net.sf.jsqlparser.statement.select.SelectExpressionItem item =
          (net.sf.jsqlparser.statement.select.SelectExpressionItem) body.getSelectItems().get(0);
      return item.getAlias() == null && (item.getExpression() instanceof net.sf.jsqlparser.expression.Function
          || item.getExpression() instanceof net.sf.jsqlparser.expression.BinaryExpression);
    } catch (Exception unsupported) {
      return false;
    }
  }

  public JsonObject compareQuery(JsonObject oracleRes, JsonObject gaussRes, boolean ordered,
      CompareOptions opts, boolean anonymous) {
    JsonArray ac = arr(oracleRes, "columns");
    JsonArray zc = arr(gaussRes, "columns");
    boolean filterCols = !opts.getIgnoreColumns().isEmpty();
    int[] aIndices = activeColumnIndices(ac, opts);
    int[] zIndices = activeColumnIndices(zc, opts);
    int[] aKeep = filterCols ? aIndices : null;
    int[] zKeep = filterCols ? zIndices : null;

    boolean structure = aIndices.length == zIndices.length;
    boolean rawStructure = ac.equals(zc);
    JsonArray columnMetaDiffs = new JsonArray();
    for (int i = 0; i < Math.max(aIndices.length, zIndices.length); i++) {
      JsonObject x = i < aIndices.length ? ac.get(aIndices[i]).getAsJsonObject() : new JsonObject();
      JsonObject y = i < zIndices.length ? zc.get(zIndices[i]).getAsJsonObject() : new JsonObject();
      int xt = n(x, "jdbcType", 0), yt = n(y, "jdbcType", 0);
      int xp = n(x, "precision", 0), yp = n(y, "precision", 0);
      int xs = n(x, "scale", 0), ys = n(y, "scale", 0);
      String reason;
      if (anonymous && ac.size() == 1 && zc.size() == 1 && xt != 0 && yt != 0
          && typeCategory(xt) == typeCategory(yt) && !s(x, "name").equalsIgnoreCase(s(y, "name"))) {
        reason = "无别名单列表达式，数据库自动列名不同，已按位置比较";
      } else if (!x.has("name") || !y.has("name") || !s(x, "name").equalsIgnoreCase(s(y, "name"))) {
        reason = "不兼容：缺列或列名、顺序不一致";
        structure = false;
      } else if (typeCategory(xt) != typeCategory(yt)) {
        reason = "不兼容：类型类别不同";
        structure = false;
      } else if (xp != yp || xs != ys) {
        reason = typeCategory(xt) == 1 && xp > 0 && yp > 0 && xs >= 0 && ys >= 0
                && (yp - ys < xp - xs || ys < xs)
            ? "需复核：目标整数位或小数位减少" : "需复核：精度、长度或小数位有变化";
      } else if (xt != yt || !s(x, "type").equalsIgnoreCase(s(y, "type"))) {
        reason = "同类可比较，仍需核对取值范围";
      } else {
        continue;
      }
      columnMetaDiffs.add(jo("index", i, "column", s(x, "name").equalsIgnoreCase(s(y, "name")) ? s(x, "name") : s(x, "name") + " / " + s(y, "name"),
          "oracleType", s(x, "type"), "gaussType", s(y, "type"),
          "oracleJdbcType", xt, "gaussJdbcType", yt, "oraclePrecision", xp,
          "gaussPrecision", yp, "oracleScale", xs, "gaussScale", ys,
          "oracle", x.has("name") ? s(x, "type") + "(" + xp + "," + xs + ")" : "缺列",
          "gauss", y.has("name") ? s(y, "type") + "(" + yp + "," + ys + ")" : "缺列",
          "reason", reason));
    }

    JsonArray oracleRows = arr(oracleRes, "rows");
    JsonArray gaussRows = arr(gaussRes, "rows");
    boolean same = compareRows(oracleRows, gaussRows, ordered, opts, aKeep, zKeep);
    boolean raw = rowsRawEqual(oracleRows, gaussRows);
    boolean trunc = b(oracleRes, "truncated") || b(gaussRes, "truncated");
    boolean unorderedTruncated = trunc && !ordered;

    boolean emptyNullOnly = false;
    if (!same && !opts.isEmptyStringAsNull() && oracleRows.size() == gaussRows.size()) {
      CompareOptions withEmptyNull = opts.copy().emptyStringAsNull(true);
      if (compareRows(oracleRows, gaussRows, ordered, withEmptyNull, aKeep, zKeep)) {
        emptyNullOnly = true;
      }
    }

    boolean midnightTimeOnly = false;
    if (!same
        && !emptyNullOnly
        && !opts.isIgnoreMidnightTime()
        && oracleRows.size() == gaussRows.size()) {
      CompareOptions withMidnight = opts.copy().ignoreMidnightTime(true);
      if (compareRows(oracleRows, gaussRows, ordered, withMidnight, aKeep, zKeep)) {
        midnightTimeOnly = true;
      }
    }

    String status =
        !structure
            ? "结构差异"
            : !same
                ? "数据差异"
                : trunc ? "部分验证" : n(oracleRes, "count", 0) == 0 ? "空结果待确认" : "测试通过";

    JsonObject res = new JsonObject();
    res.addProperty("structureEqual", structure);
    res.addProperty("rawStructureEqual", rawStructure);
    res.addProperty("rowsEqual", same);
    res.addProperty("rawRowsEqual", raw);
    res.addProperty("countEqual", n(oracleRes, "count", 0) == n(gaussRes, "count", 0));
    res.addProperty("truncated", trunc);
    res.addProperty("status", status);
    res.add("columnMetaDiffs", columnMetaDiffs);
    if (emptyNullOnly) {
      res.addProperty("emptyNullOnly", true);
    }
    if (midnightTimeOnly) {
      res.addProperty("midnightTimeOnly", true);
    }
    if (unorderedTruncated) {
      res.addProperty("unorderedTruncated", true);
      res.addProperty(
          "warning",
          "结果集达到行数上限且未包含 ORDER BY，两侧截断子集可能不同，存在误报数据差异风险；建议补充 ORDER BY 或缩小查询条件");
    }
    return res;
  }

  private static int col(JsonArray columns, String name) {
    int index = -1;
    int size = columns.size();
    for (int i = 0; i < size; i++) {
      if (s(columns.get(i).getAsJsonObject(), "name").equalsIgnoreCase(name)) {
        if (index >= 0) {
          return -1;
        }
        index = i;
      }
    }
    return index;
  }

  static Map<String, Integer> keyed(JsonObject q, String names) {
    return keyed(q, names, DEFAULT_OPTS);
  }

  static Map<String, Integer> keyed(JsonObject q, String names, CompareOptions opts) {
    CompareOptions effective = opts == null ? DEFAULT_OPTS : opts;
    JsonArray rows = arr(q, "rows");
    int rowCount = rows.size();
    if (rowCount == 0) {
      return new LinkedHashMap<String, Integer>();
    }

    String[] keyNames = names.split(",", -1);
    int keyLen = keyNames.length;
    int[] keyIndices = new int[keyLen];
    JsonArray cols = arr(q, "columns");
    for (int k = 0; k < keyLen; k++) {
      int ix = col(cols, keyNames[k].trim());
      if (ix < 0) {
        return null;
      }
      keyIndices[k] = ix;
    }

    Map<String, Integer> out = new LinkedHashMap<String, Integer>((int) (rowCount / 0.75f) + 1);
    StringBuilder sb = new StringBuilder(Math.max(32, keyLen * 16));
    for (int i = 0; i < rowCount; i++) {
      JsonArray row = rows.get(i).getAsJsonArray();
      int rowSize = row.size();
      sb.setLength(0);
      sb.append('A').append(keyLen).append('[');
      for (int k = 0; k < keyLen; k++) {
        int ix = keyIndices[k];
        if (ix >= rowSize) {
          return null;
        }
        JsonElement cell = row.get(ix);
        if (cell.isJsonNull()
            || (cell.isJsonPrimitive()
                && cell.getAsJsonPrimitive().isString()
                && cell.getAsString().trim().isEmpty())) {
          return null;
        }
        appendLengthPrefixedCell(sb, cell, effective);
      }
      if (out.put(sb.toString(), Integer.valueOf(i)) != null) {
        return null;
      }
    }
    return out;
  }

  public JsonObject align(JsonObject a, JsonObject z, String manualKeys) {
    return align(a, z, manualKeys, DEFAULT_OPTS);
  }

  public JsonObject align(
      JsonObject a, JsonObject z, String manualKeys, CompareOptions options) {
    CompareOptions opts = options == null ? DEFAULT_OPTS : options;
    String manual = manualKeys == null ? "" : manualKeys;
    JsonArray ac = arr(a, "columns");
    JsonArray zc = arr(z, "columns");
    int colCount = ac.size();
    if (colCount != zc.size()) {
      return jo("message", "列数不同，分开展示两侧结果");
    }
    boolean hasIgnoredCols = !opts.getIgnoreColumns().isEmpty();
    boolean[] ignoredCol = new boolean[colCount];
    String[] colNames = new String[colCount];
    for (int i = 0; i < colCount; i++) {
      String name = s(ac.get(i).getAsJsonObject(), "name");
      if (!name.equalsIgnoreCase(s(zc.get(i).getAsJsonObject(), "name"))) {
        return jo("message", "列名或顺序不同，分开展示两侧结果");
      }
      colNames[i] = name;
      if (hasIgnoredCols && !name.isEmpty() && opts.isIgnored(name)) {
        ignoredCol[i] = true;
      }
    }
    List<String> choices = new ArrayList<String>();
    if (!manual.trim().isEmpty()) {
      choices.add(manual.trim());
    } else {
      for (int i = 0; i < colCount; i++) {
        if (ignoredCol[i]) {
          continue;
        }
        String k = colNames[i];
        if (k.equalsIgnoreCase("id")) {
          choices.add(0, k);
        } else if (AUTO_KEY_SUFFIX_PATTERN.matcher(k).matches() || k.equalsIgnoreCase("code")) {
          choices.add(k);
        }
      }
    }
    JsonArray aRows = arr(a, "rows");
    JsonArray zRows = arr(z, "rows");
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
        Integer li = left.get(value);
        Integer ri = right.get(value);
        int i = li != null ? li.intValue() : -1;
        int j = ri != null ? ri.intValue() : -1;
        JsonArray fields = new JsonArray();
        if (i >= 0 && j >= 0) {
          JsonArray x = aRows.get(i).getAsJsonArray();
          JsonArray y = zRows.get(j).getAsJsonArray();
          int xSize = x.size();
          int ySize = y.size();
          int maxCols = Math.max(xSize, ySize);
          for (int f = 0; f < maxCols; f++) {
            if (f < colCount && ignoredCol[f]) {
              continue;
            }
            if (f >= xSize || f >= ySize || !valuesEqual(x.get(f), y.get(f), opts)) {
              fields.add(f);
            }
          }
        }
        if (i < 0 || j < 0 || fields.size() > 0) {
          diffs++;
        }
        JsonObject pair = new JsonObject();
        pair.addProperty("a", i);
        pair.addProperty("b", j);
        pair.add("fields", fields);
        pairs.add(pair);
      }
      JsonObject res = new JsonObject();
      res.addProperty("keys", k);
      res.add("pairs", pairs);
      res.addProperty("diffs", diffs);
      res.addProperty("manual", !manual.isEmpty());
      return res;
    }
    return jo(
        "message",
        manual.isEmpty() ? "无可靠唯一键，原样展示两侧结果" : "字段缺失、含空值或组合不唯一，请重新指定");
  }
}
