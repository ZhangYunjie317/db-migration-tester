package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class McpSanitizer {

  private static final Pattern ERROR_CODE_PATTERN =
      Pattern.compile("(?i)\\b(ORA-\\d{5}|GAUSS-\\d{5}|OG-\\d{5}|SQLSTATE[:\\s=]*[0-9A-Z]{5})\\b");
  private static final Pattern SQL_STRING_LITERAL = Pattern.compile("'[^']{1,240}'");
  private static final Pattern LONG_DIGITS = Pattern.compile("\\b\\d{6,}\\b");
  private static final Pattern JDBC_URL_PATTERN = Pattern.compile("(?i)jdbc:[^\\s,;)'\"]+");
  private static final Pattern IPV4_PATTERN =
      Pattern.compile("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b");

  private McpSanitizer() {}

  public static String extractErrorCode(String msg) {
    if (msg == null || msg.trim().isEmpty()) {
      return "";
    }
    Matcher m = ERROR_CODE_PATTERN.matcher(msg);
    if (m.find()) {
      return m.group(1).toUpperCase(Locale.ROOT);
    }
    return "";
  }

  public static String sanitizeError(String raw) {
    if (raw == null || raw.trim().isEmpty()) {
      return "";
    }
    String text = raw.trim();
    // Keep first meaningful line before stack trace
    text = text.split("(?i)[\\r\\n]+\\s*at\\s+[a-zA-Z0-9_$.]+\\(")[0];
    text = text.replaceFirst("^[\\w.$]+(?:Exception|Error):\\s*", "");
    text = text.replaceAll("[\\r\\n\\t]+", " ");
    text = JDBC_URL_PATTERN.matcher(text).replaceAll("<JDBC_URL>");
    text = IPV4_PATTERN.matcher(text).replaceAll("<IP>");
    text = SQL_STRING_LITERAL.matcher(text).replaceAll("'<STR>'");
    text = LONG_DIGITS.matcher(text).replaceAll("<NUM>");
    text = text.replaceAll("\\s{2,}", " ").trim();
    if (text.length() > 240) {
      text = text.substring(0, 240) + "...";
    }
    return text;
  }

  public static String sanitizeValidationMessage(String raw) {
    if (raw == null || raw.trim().isEmpty()) {
      return "参数校验失败";
    }
    String text = raw.trim().replaceAll("[\\r\\n\\t]+", " ");
    text = JDBC_URL_PATTERN.matcher(text).replaceAll("<JDBC_URL>");
    text = IPV4_PATTERN.matcher(text).replaceAll("<IP>");
    return text.length() > 240 ? text.substring(0, 240) + "..." : text;
  }

  public static String classify(String msg, String status, String diff) {
    String u = msg == null ? "" : msg.toUpperCase(Locale.ROOT);
    if (!u.isEmpty()) {
      if (u.matches("(?s).*(FUNCTION|PROCEDURE|NO FUNCTION MATCHES).*")) {
        return "函数不兼容";
      }
      if (u.matches(
          "(?s).*(ORA-00942|TABLE OR VIEW|RELATION\\s+\"?\\w+\"?\\s+DOES NOT EXIST|RELATION|SCHEMA|PERMISSION|PRIVILEGE|权限).*")) {
        return "表、Schema 或权限";
      }
      if (u.matches("(?s).*(ORA-00904|COLUMN|UNDEFINED_COLUMN|字段).*")) {
        return "字段或映射";
      }
      if (u.matches("(?s).*(ORA-018|DATE|TIMESTAMP|TO_DATE|INTERVAL|日期|时间).*")) {
        return "日期或时间参数";
      }
      if (u.matches("(?s).*(OPERATOR DOES NOT EXIST|ORA-01722|ORA-00932|TYPE|CAST|NUMERIC|类型).*")) {
        return "数据类型或隐式转换";
      }
      if (u.matches("(?s).*(SYNTAX|ORA-00933|ORA-00907|ORA-00936|语法).*")) {
        return "SQL 语法差异";
      }
      if (u.matches("(?s).*(缺少参数|MISSING|BIND|PARAMETER|参数).*")) {
        return "参数缺失或绑定错误";
      }
      if (u.contains("TIMEOUT") || u.contains("超时")) {
        return "执行超时";
      }
      if (u.matches("(?s).*(CONNECTION|SOCKET|CLOSED|REFUSED|连接).*")) {
        return "数据库连接异常";
      }
      return "SQL 执行异常";
    }
    if ("数据差异".equals(status)
        || (diff != null && !diff.isEmpty() && !"一致".equals(diff) && !"影响行数相同".equals(diff))) {
      return "数据或结构差异";
    }
    return diff == null ? "" : diff;
  }

  public static JsonObject compact(
      JsonObject r, boolean enrichStructuralDiff, StateService stateService) {
    JsonObject x = SqlExecutionEngine.summary(r);
    String rawErr = !s(r, "error").isEmpty() ? s(r, "error") : s(x, "brief");
    x.remove("brief");
    x.addProperty("id", s(r, "id"));

    String status = s(r, "status");
    String diff = s(r, "difference");
    String errorCode = extractErrorCode(rawErr);
    String sanitized = sanitizeError(rawErr);
    String category = classify(rawErr, status, diff);

    if (!category.isEmpty()) {
      x.addProperty("category", category);
    }
    if (!errorCode.isEmpty()) {
      x.addProperty("errorCode", errorCode);
    }
    if (!sanitized.isEmpty()) {
      x.addProperty("sanitizedError", sanitized);
    }

    if (enrichStructuralDiff) {
      attachStructuralDiffHint(x, r, stateService);
    }
    return x;
  }

  public static JsonObject compactTaskSnapshot(JsonObject snap, String nextHint) {
    JsonObject out =
        jo(
            "taskId",
            s(snap, "id"),
            "name",
            s(snap, "name"),
            "type",
            s(snap, "type"),
            "state",
            s(snap, "state"),
            "count",
            n(snap, "count", 0),
            "total",
            n(snap, "total", 0),
            "found",
            n(snap, "found", 0));
    if (!s(snap, "current").isEmpty()) {
      out.addProperty("current", s(snap, "current"));
    }
    if (!s(snap, "error").isEmpty()) {
      out.addProperty("error", sanitizeError(s(snap, "error")));
    }
    if (nextHint != null && !nextHint.isEmpty()) {
      out.addProperty("nextHint", nextHint);
    }
    return out;
  }

  private static void attachStructuralDiffHint(
      JsonObject target, JsonObject runOrSummary, StateService stateService) {
    try {
      JsonObject full = runOrSummary;
      if (stateService != null
          && (b(runOrSummary, "stored")
              || (!runOrSummary.has("oracle") && !s(runOrSummary, "id").isEmpty()))) {
        try {
          full = stateService.getFullRun(s(runOrSummary, "id"));
        } catch (Exception ignored) {
          return;
        }
      }
      if (!s(full, "side").isEmpty()) {
        target.addProperty("failedSide", s(full, "side"));
      }
      if (!s(full, "error").isEmpty()) {
        String code = extractErrorCode(s(full, "error"));
        if (!code.isEmpty()) {
          target.addProperty("errorCode", code);
        }
        String sanitized = sanitizeError(s(full, "error"));
        if (!sanitized.isEmpty()) {
          target.addProperty("sanitizedError", sanitized);
        }
      }
      JsonArray details = arr(obj(full, "comparison"), "columnMetaDiffs");
      if (details.size() > 0) {
        JsonArray first = new JsonArray();
        for (int i = 0; i < Math.min(details.size(), 8); i++) {
          first.add(details.get(i));
        }
        target.addProperty("columnDiffCount", details.size());
        target.add("columnMetaDiffs", first);
      }
      if (b(full, "emptyNullOnly")) {
        target.addProperty("emptyNullOnly", true);
        target.addProperty(
            "diffHint", "仅存在 Oracle 空串与 GaussDB NULL 表达差异，可在网页勾选「Oracle 空串按 NULL 对比」复核");
        return;
      }
      JsonObject ora = obj(full, "oracle");
      JsonObject gau = obj(full, "gauss");
      JsonArray oraCols = arr(ora, "cols");
      JsonArray gauCols = arr(gau, "cols");
      if (oraCols.size() > 0 && gauCols.size() > 0) {
        List<String> oraNames = toUpperStrings(oraCols);
        List<String> gauNames = toUpperStrings(gauCols);
        if (!oraNames.equals(gauNames)) {
          target.addProperty(
              "diffHint",
              "返回列结构不一致(Oracle列数=" + oraNames.size() + ", GaussDB列数=" + gauNames.size() + ")");
          return;
        }
      }
      if (ora.has("count") && gau.has("count")) {
        int oc = n(ora, "count", -1);
        int gc = n(gau, "count", -1);
        if (oc >= 0 && gc >= 0 && oc != gc) {
          target.addProperty("diffHint", "查询返回行数不同(Oracle=" + oc + ", GaussDB=" + gc + ")");
        }
      }
    } catch (Exception ignored) {
    }
  }

  private static List<String> toUpperStrings(JsonArray arr) {
    List<String> out = new ArrayList<String>(arr.size());
    for (JsonElement e : arr) {
      if (e != null && !e.isJsonNull()) {
        out.add(e.getAsString().toUpperCase(Locale.ROOT));
      }
    }
    return out;
  }
}
