package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.dbmigration.tester.engine.ResultComparator;
import com.dbmigration.tester.engine.SqlClassifier;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class McpSanitizer {

  private static final int MAX_ERROR_CHARS = 2000;
  private static final int MAX_DIFF_SAMPLES = 5;
  private static final int MAX_DIFF_COLS_PER_ROW = 20;
  private static final int MAX_SAMPLE_CELL_CHARS = 200;
  private static final int MAX_ONLY_IN_PREVIEW_COLS = 6;
  private static final int MAX_RENDERED_SQL_CHARS = 1000;
  private static final int MAX_BIND_VALUES = 20;
  private static final int MAX_HINT_COL_NAMES = 10;
  private static final String TRUNCATED_SUFFIX = "...(truncated)";

  private static final ResultComparator COMPARATOR = new ResultComparator();

  private static final Pattern ERROR_CODE_PATTERN =
      Pattern.compile("(?i)\\b(ORA-\\d{5}|GAUSS-\\d{5}|OG-\\d{5}|SQLSTATE[:\\s=]*[0-9A-Z]{5})\\b");
  private static final Pattern REFERENCED_COLUMN_TAIL =
      Pattern.compile("(?is)(?:\\bwhere\\s*:\\s*)?\\breferenced\\s+column\\s*:.*$");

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
    // Keep full error details before Java stack trace lines without masking literals/IPs/URLs
    text = text.split("(?i)[\\r\\n]+\\s*at\\s+[a-zA-Z0-9_$.]+\\(")[0];
    text = text.replaceFirst("^[\\w.$]+(?:Exception|Error):\\s*", "");
    text = text.replaceAll("[\\r\\n\\t]+", " ");
    text = text.replaceAll("\\s{2,}", " ").trim();
    if (text.length() > MAX_ERROR_CHARS) {
      text = text.substring(0, MAX_ERROR_CHARS) + "...";
    }
    return text;
  }

  public static String sanitizeValidationMessage(String raw) {
    if (raw == null || raw.trim().isEmpty()) {
      return "参数校验失败";
    }
    String text = raw.trim().replaceAll("[\\r\\n\\t]+", " ").replaceAll("\\s{2,}", " ").trim();
    return text.length() > MAX_ERROR_CHARS ? text.substring(0, MAX_ERROR_CHARS) + "..." : text;
  }

  public static boolean isPassDifference(String diff) {
    return diff == null
        || diff.isEmpty()
        || "一致".equals(diff)
        || "影响行数相同".equals(diff)
        || "归一化一致，原始有差异".equals(diff);
  }

  public static String classify(String msg, String status, String diff) {
    String rawUpper = msg == null ? "" : msg.toUpperCase(Locale.ROOT).trim();
    if (!rawUpper.isEmpty()) {
      String u = REFERENCED_COLUMN_TAIL.matcher(rawUpper).replaceAll("").trim();
      if (u.isEmpty()) {
        u = rawUpper;
      }
      if (u.matches("(?s).*(FUNCTION|PROCEDURE|NO FUNCTION MATCHES).*")) {
        return "函数不兼容";
      }
      if (u.matches(
          "(?s).*(ORA-00942|TABLE OR VIEW|RELATION\\s+\"?\\w+\"?\\s+DOES NOT EXIST|RELATION|SCHEMA|PERMISSION|PRIVILEGE|权限).*")) {
        return "表、Schema 或权限";
      }
      if (u.matches(
          "(?s).*(INVALID INPUT SYNTAX|OUT OF RANGE|OPERATOR DOES NOT EXIST|ORA-01722|ORA-00932|\\bDATA\\s*TYPE\\b|\\bTYPE\\b|\\bCAST\\b|\\bNUMERIC\\b|类型).*")) {
        return "数据类型或隐式转换";
      }
      if (u.matches("(?s).*(ORA-00904|COLUMN|UNDEFINED_COLUMN|字段).*")) {
        return "字段或映射";
      }
      if (u.matches("(?s).*(ORA-018|DATE|TIMESTAMP|TO_DATE|INTERVAL|日期|时间).*")) {
        return "日期或时间参数";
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
    if ("数据差异".equals(status) || !isPassDifference(diff)) {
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

  public static JsonObject compactDmlRollback(JsonObject run) {
    JsonObject out = new JsonObject();
    if (run == null) {
      return out;
    }

    String caseId = s(run, "caseId");
    if (!caseId.isEmpty()) {
      out.addProperty("caseId", caseId);
    }
    String name = s(run, "name");
    if (!name.isEmpty()) {
      out.addProperty("name", name);
    }
    String type = s(run, "type");
    if (type.isEmpty()) {
      type = inferSqlKind(run);
    }
    if (!type.isEmpty()) {
      out.addProperty("type", type);
    }
    String mode = s(run, "mode");
    out.addProperty("mode", mode.isEmpty() ? "回滚" : mode);

    String status = s(run, "status");
    if (!status.isEmpty()) {
      out.addProperty("status", status);
    }
    String difference = s(run, "difference");
    if (!difference.isEmpty()) {
      out.addProperty("difference", difference);
    }
    if (run.has("oracleAffected") && !run.get("oracleAffected").isJsonNull()) {
      out.add("oracleAffected", run.get("oracleAffected").deepCopy());
    }
    if (run.has("gaussAffected") && !run.get("gaussAffected").isJsonNull()) {
      out.add("gaussAffected", run.get("gaussAffected").deepCopy());
    }
    out.addProperty("oracleCommitted", b(run, "oracleCommitted"));
    out.addProperty("gaussCommitted", b(run, "gaussCommitted"));

    String verifyKeys = s(run, "verificationKeys");
    ResultComparator.CompareOptions runOpts = ResultComparator.CompareOptions.fromJson(run);
    JsonObject beforeOra = obj(run, "beforeOracle");
    JsonObject beforeGau = obj(run, "beforeGauss");
    JsonObject beforeComp = obj(run, "beforeComparison");
    if ((beforeOra.size() > 0 || beforeGau.size() > 0)
        && hasComparisonDiff(beforeOra, beforeGau, beforeComp)) {
      JsonObject beforeAlign =
          run.has("beforeAlignment") && run.get("beforeAlignment").isJsonObject()
              ? obj(run, "beforeAlignment")
              : safeAlign(beforeOra, beforeGau, verifyKeys);
      JsonArray beforeSamples =
          extractDiffSamples(beforeOra, beforeGau, beforeAlign, MAX_DIFF_SAMPLES, runOpts);
      if (beforeSamples.size() > 0) {
        out.add("beforeDiffSamples", beforeSamples);
      }
    }

    JsonObject afterOra = obj(run, "afterOracle");
    JsonObject afterGau = obj(run, "afterGauss");
    JsonObject afterComp =
        run.has("afterComparison") && run.get("afterComparison").isJsonObject()
            ? obj(run, "afterComparison")
            : ("DELETE".equalsIgnoreCase(type) ? new JsonObject() : obj(run, "comparison"));
    if ((afterOra.size() > 0 || afterGau.size() > 0)
        && hasComparisonDiff(afterOra, afterGau, afterComp)) {
      JsonObject afterAlign =
          run.has("afterAlignment") && run.get("afterAlignment").isJsonObject()
              ? obj(run, "afterAlignment")
              : safeAlign(afterOra, afterGau, verifyKeys);
      JsonArray afterSamples =
          extractDiffSamples(afterOra, afterGau, afterAlign, MAX_DIFF_SAMPLES, runOpts);
      if (afterSamples.size() > 0) {
        out.add("afterDiffSamples", afterSamples);
      }
    }

    String failedSide = s(run, "side");
    if (!failedSide.isEmpty()) {
      out.addProperty("failedSide", failedSide);
    }

    String rawErr = s(run, "error");
    if (!rawErr.isEmpty()) {
      String sanitized = sanitizeError(rawErr);
      String errorCode = extractErrorCode(rawErr);
      String category = classify(rawErr, status, difference);
      if (!sanitized.isEmpty()) {
        out.addProperty("error", sanitized);
      }
      if (!errorCode.isEmpty()) {
        out.addProperty("errorCode", errorCode);
      }
      if (!category.isEmpty()) {
        out.addProperty("category", category);
      }
      attachRenderedSqlOnError(out, run);
    } else {
      String category = classify("", status, difference);
      if (!category.isEmpty()) {
        out.addProperty("category", category);
      }
    }
    return out;
  }

  public static JsonArray extractDiffSamples(
      JsonObject oracle, JsonObject gauss, JsonObject alignment, int maxSamples) {
    return extractDiffSamples(
        oracle, gauss, alignment, maxSamples, ResultComparator.CompareOptions.defaults());
  }

  public static JsonArray extractDiffSamples(
      JsonObject oracle,
      JsonObject gauss,
      JsonObject alignment,
      int maxSamples,
      ResultComparator.CompareOptions opts) {
    ResultComparator.CompareOptions effectiveOpts =
        opts != null ? opts : ResultComparator.CompareOptions.defaults();
    JsonArray samples = new JsonArray();
    if (maxSamples <= 0 || (oracle == null && gauss == null)) {
      return samples;
    }
    JsonObject ora = oracle == null ? new JsonObject() : oracle;
    JsonObject gau = gauss == null ? new JsonObject() : gauss;
    List<String> oraCols = extractColumnNames(ora);
    List<String> gauCols = extractColumnNames(gau);
    JsonArray oraRows = arr(ora, "rows");
    JsonArray gauRows = arr(gau, "rows");

    if (alignment != null
        && alignment.has("pairs")
        && alignment.get("pairs").isJsonArray()) {
      String keysStr = s(alignment, "keys").trim();
      List<Integer> oraKeyIndices = resolveKeyIndices(oraCols, keysStr);
      List<Integer> gauKeyIndices = resolveKeyIndices(gauCols, keysStr);
      JsonArray pairs = arr(alignment, "pairs");
      for (int p = 0; p < pairs.size() && samples.size() < maxSamples; p++) {
        JsonElement pel = pairs.get(p);
        if (pel == null || !pel.isJsonObject()) {
          continue;
        }
        JsonObject pair = pel.getAsJsonObject();
        int aIdx = n(pair, "a", -1);
        int bIdx = n(pair, "b", -1);
        JsonArray fields = arr(pair, "fields");

        if (aIdx >= 0 && bIdx >= 0) {
          if (fields.size() == 0) {
            continue;
          }
          JsonArray rowA = rowAt(oraRows, aIdx);
          JsonArray rowB = rowAt(gauRows, bIdx);
          if (rowA == null || rowB == null) {
            continue;
          }
          String keyLabel = buildKeyLabel(oraCols, oraKeyIndices, rowA, "row#" + (aIdx + 1));
          JsonArray diffs = new JsonArray();
          int limitCols = Math.min(fields.size(), MAX_DIFF_COLS_PER_ROW);
          for (int fi = 0; fi < limitCols; fi++) {
            JsonElement fEl = fields.get(fi);
            if (fEl == null || !fEl.isJsonPrimitive()) {
              continue;
            }
            int colIdx = fEl.getAsInt();
            String colName = resolveColName(oraCols, gauCols, colIdx);
            JsonElement valA = colIdx >= 0 && colIdx < rowA.size() ? rowA.get(colIdx) : JsonNull.INSTANCE;
            JsonElement valB = colIdx >= 0 && colIdx < rowB.size() ? rowB.get(colIdx) : JsonNull.INSTANCE;
            diffs.add(buildColDiff(colName, valA, valB));
          }
          if (diffs.size() > 0) {
            JsonObject sample = new JsonObject();
            sample.addProperty("key", keyLabel);
            sample.add("diffs", diffs);
            samples.add(sample);
          }
        } else if (aIdx >= 0) {
          JsonArray rowA = rowAt(oraRows, aIdx);
          String keyLabel =
              rowA == null
                  ? "oracleRow#" + (aIdx + 1)
                  : buildKeyLabel(oraCols, oraKeyIndices, rowA, "oracleRow#" + (aIdx + 1));
          JsonObject sample = new JsonObject();
          sample.addProperty("key", keyLabel);
          sample.addProperty("onlyIn", "oracle");
          if (rowA != null) {
            sample.add("row", buildCompactRowPreview(oraCols, rowA));
          }
          samples.add(sample);
        } else if (bIdx >= 0) {
          JsonArray rowB = rowAt(gauRows, bIdx);
          String keyLabel =
              rowB == null
                  ? "gaussRow#" + (bIdx + 1)
                  : buildKeyLabel(gauCols, gauKeyIndices, rowB, "gaussRow#" + (bIdx + 1));
          JsonObject sample = new JsonObject();
          sample.addProperty("key", keyLabel);
          sample.addProperty("onlyIn", "gauss");
          if (rowB != null) {
            sample.add("row", buildCompactRowPreview(gauCols, rowB));
          }
          samples.add(sample);
        }
      }
      return samples;
    }

    // Fallback: positional row comparison when no key-based alignment pairs exist
    int maxRows = Math.max(oraRows.size(), gauRows.size());
    for (int r = 0; r < maxRows && samples.size() < maxSamples; r++) {
      JsonArray rowA = rowAt(oraRows, r);
      JsonArray rowB = rowAt(gauRows, r);
      if (rowA != null && rowB != null) {
        int colCount = Math.max(rowA.size(), rowB.size());
        JsonArray diffs = new JsonArray();
        for (int c = 0; c < colCount && diffs.size() < MAX_DIFF_COLS_PER_ROW; c++) {
          String colName = resolveColName(oraCols, gauCols, c);
          if (effectiveOpts.isIgnored(colName)) {
            continue;
          }
          JsonElement valA = c < rowA.size() ? rowA.get(c) : JsonNull.INSTANCE;
          JsonElement valB = c < rowB.size() ? rowB.get(c) : JsonNull.INSTANCE;
          if (!ResultComparator.valuesEqual(valA, valB, effectiveOpts)) {
            diffs.add(buildColDiff(colName, valA, valB));
          }
        }
        if (diffs.size() > 0) {
          JsonObject sample = new JsonObject();
          sample.addProperty("key", "row#" + (r + 1));
          sample.add("diffs", diffs);
          samples.add(sample);
        }
      } else if (rowA != null) {
        JsonObject sample = new JsonObject();
        sample.addProperty("key", "row#" + (r + 1));
        sample.addProperty("onlyIn", "oracle");
        sample.add("row", buildCompactRowPreview(oraCols, rowA));
        samples.add(sample);
      } else if (rowB != null) {
        JsonObject sample = new JsonObject();
        sample.addProperty("key", "row#" + (r + 1));
        sample.addProperty("onlyIn", "gauss");
        sample.add("row", buildCompactRowPreview(gauCols, rowB));
        samples.add(sample);
      }
    }
    return samples;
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
      boolean hasFullDetail =
          runOrSummary.has("oracle")
              || runOrSummary.has("gauss")
              || runOrSummary.has("old")
              || runOrSummary.has("new");
      if (stateService != null
          && (b(runOrSummary, "stored") || !hasFullDetail)
          && !s(runOrSummary, "id").isEmpty()) {
        try {
          JsonObject loaded = stateService.getFullRun(s(runOrSummary, "id"));
          if (loaded != null && loaded.size() > 0) {
            full = loaded;
          }
        } catch (Exception ignored) {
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
        attachRenderedSqlOnError(target, full);
      }

      JsonObject comparison = obj(full, "comparison");
      JsonArray details = arr(comparison, "columnMetaDiffs");
      if (details.size() > 0) {
        JsonArray compactDiffs = compactColumnMetaDiffs(details, 8);
        target.addProperty("columnDiffCount", details.size());
        if (compactDiffs.size() > 0) {
          target.add("columnMetaDiffs", compactDiffs);
        }
      }

      boolean emptyNullOnly = b(full, "emptyNullOnly") || b(comparison, "emptyNullOnly");
      if (emptyNullOnly) {
        target.addProperty("emptyNullOnly", true);
        target.addProperty(
            "diffHint", "仅存在 Oracle 空串与 GaussDB NULL 表达差异，可在网页勾选「Oracle 空串按 NULL 对比」复核");
      }

      JsonObject ora = obj(full, "oracle");
      JsonObject gau = obj(full, "gauss");
      List<String> oraNames = extractColumnNames(ora);
      List<String> gauNames = extractColumnNames(gau);
      boolean colStructureMismatch = false;

      if (!oraNames.isEmpty() && !gauNames.isEmpty()) {
        List<String> oraUpper = toUpperList(oraNames);
        List<String> gauUpper = toUpperList(gauNames);
        if (!oraUpper.equals(gauUpper)) {
          colStructureMismatch = true;
          if (!target.has("diffHint")) {
            target.addProperty("diffHint", buildColumnStructureDiffHint(oraNames, gauNames, oraUpper, gauUpper));
          }
        }
      }

      if (!colStructureMismatch && !target.has("diffHint") && ora.has("count") && gau.has("count")) {
        int oc = n(ora, "count", -1);
        int gc = n(gau, "count", -1);
        if (oc >= 0 && gc >= 0 && oc != gc) {
          target.addProperty("diffHint", "查询返回行数不同(Oracle=" + oc + ", GaussDB=" + gc + ")");
        }
      }

      JsonObject alignment = obj(full, "alignment");
      boolean hasDataDiff =
          n(alignment, "diffs", 0) > 0
              || (comparison.has("rowsEqual") && !b(comparison, "rowsEqual"))
              || (ora.has("count") && gau.has("count") && n(ora, "count", 0) != n(gau, "count", 0));
      if (hasDataDiff && (ora.size() > 0 || gau.size() > 0)) {
        if (!colStructureMismatch || alignment.has("pairs")) {
          ResultComparator.CompareOptions runOpts = ResultComparator.CompareOptions.fromJson(full);
          JsonArray diffSamples =
              extractDiffSamples(ora, gau, alignment, MAX_DIFF_SAMPLES, runOpts);
          if (diffSamples.size() > 0) {
            target.add("diffSamples", diffSamples);
          } else if (alignment.has("pairs")
              && n(alignment, "diffs", 0) == 0
              && comparison.has("rowsEqual")
              && !b(comparison, "rowsEqual")
              && !target.has("diffHint")) {
            target.addProperty(
                "diffHint",
                "按主键对齐后各行字段值一致，仅返回行顺序不同（请检查 ORDER BY / 排序规则 / NULLS FIRST|LAST）");
          }
        }
      }
    } catch (Exception ignored) {
    }
  }

  private static void attachRenderedSqlOnError(JsonObject target, JsonObject full) {
    JsonObject oldBound = obj(full, "old");
    JsonObject newBound = obj(full, "new");
    String oldSql = s(oldBound, "sql").trim();
    String newSql = s(newBound, "sql").trim();
    if (oldSql.isEmpty() && newSql.isEmpty()) {
      return;
    }

    String side = s(full, "side").trim().toLowerCase(Locale.ROOT);
    if (side.isEmpty()) {
      side = s(target, "failedSide").trim().toLowerCase(Locale.ROOT);
    }

    boolean mentionsOra = side.contains("oracle") || "source".equals(side);
    boolean mentionsGau = side.contains("gauss") || "target".equals(side);

    String renderedSql;
    JsonArray rawValues;
    if (mentionsOra && mentionsGau) {
      if (!oldSql.isEmpty() && !newSql.isEmpty() && !oldSql.equals(newSql)) {
        int halfBudget = (MAX_RENDERED_SQL_CHARS - 26) / 2;
        renderedSql =
            "[Oracle] "
                + truncateText(oldSql, halfBudget)
                + " | [GaussDB] "
                + truncateText(newSql, halfBudget);
      } else {
        renderedSql = !newSql.isEmpty() ? newSql : oldSql;
      }
      JsonArray nv = arr(newBound, "values");
      rawValues = nv.size() > 0 ? nv : arr(oldBound, "values");
    } else if (mentionsOra) {
      renderedSql = !oldSql.isEmpty() ? oldSql : newSql;
      rawValues = !oldSql.isEmpty() ? arr(oldBound, "values") : arr(newBound, "values");
    } else if (mentionsGau) {
      renderedSql = !newSql.isEmpty() ? newSql : oldSql;
      rawValues = !newSql.isEmpty() ? arr(newBound, "values") : arr(oldBound, "values");
    } else {
      renderedSql = !newSql.isEmpty() ? newSql : oldSql;
      rawValues = !newSql.isEmpty() ? arr(newBound, "values") : arr(oldBound, "values");
    }

    if (!renderedSql.isEmpty()) {
      target.addProperty("renderedSql", truncateText(renderedSql, MAX_RENDERED_SQL_CHARS));
    }
    if (rawValues.size() > 0) {
      JsonArray bindValues = new JsonArray();
      int count = Math.min(rawValues.size(), MAX_BIND_VALUES);
      for (int i = 0; i < count; i++) {
        bindValues.add(sanitizeSampleCell(rawValues.get(i)));
      }
      target.add("bindValues", bindValues);
    }
  }

  /**
   * 精简列元数据差异项以节省 128k 上下文 Token：优先保留「需复核 / 不兼容」高风险项，
   * 每项压缩为 {column, oracle, gauss, reason} 4 个高信噪比字段（剔除 9 个重复数值/类型键）。
   */
  public static JsonArray compactColumnMetaDiffs(JsonArray raw, int maxItems) {
    JsonArray out = new JsonArray();
    if (raw == null || raw.size() == 0 || maxItems <= 0) {
      return out;
    }
    List<JsonObject> actionable = new ArrayList<JsonObject>();
    List<JsonObject> benign = new ArrayList<JsonObject>();
    for (JsonElement el : raw) {
      if (el == null || !el.isJsonObject()) {
        continue;
      }
      JsonObject item = el.getAsJsonObject();
      JsonObject slim = new JsonObject();
      String col = s(item, "column");
      String ora = s(item, "oracle");
      String gau = s(item, "gauss");
      String reason = s(item, "reason");
      if (!col.isEmpty()) {
        slim.addProperty("column", col);
      }
      if (!ora.isEmpty()) {
        slim.addProperty("oracle", ora);
      }
      if (!gau.isEmpty()) {
        slim.addProperty("gauss", gau);
      }
      if (!reason.isEmpty()) {
        slim.addProperty("reason", reason);
      }
      if (slim.size() == 0) {
        continue;
      }
      if (reason.contains("不兼容") || reason.contains("需复核")) {
        actionable.add(slim);
      } else {
        benign.add(slim);
      }
    }
    // 存在需复核/不兼容项时优先输出全部风险项，避免被良性“同类可比较”挤占 128k 预算
    for (JsonObject a : actionable) {
      if (out.size() >= maxItems) {
        break;
      }
      out.add(a);
    }
    if (actionable.isEmpty()) {
      for (JsonObject bItem : benign) {
        if (out.size() >= Math.min(maxItems, 4)) {
          break;
        }
        out.add(bItem);
      }
    }
    return out;
  }

  private static String buildColumnStructureDiffHint(
      List<String> oraNames,
      List<String> gauNames,
      List<String> oraUpper,
      List<String> gauUpper) {
    Set<String> oraSet = new LinkedHashSet<String>(oraUpper);
    Set<String> gauSet = new LinkedHashSet<String>(gauUpper);
    List<String> missingInGauss = new ArrayList<String>();
    for (int i = 0; i < oraNames.size(); i++) {
      if (!gauSet.contains(oraUpper.get(i))) {
        missingInGauss.add(oraNames.get(i));
      }
    }
    List<String> extraInGauss = new ArrayList<String>();
    for (int i = 0; i < gauNames.size(); i++) {
      if (!oraSet.contains(gauUpper.get(i))) {
        extraInGauss.add(gauNames.get(i));
      }
    }

    StringBuilder sb = new StringBuilder();
    if (!missingInGauss.isEmpty() || !extraInGauss.isEmpty()) {
      sb.append("返回列结构不一致(Oracle列数=")
          .append(oraNames.size())
          .append(", GaussDB列数=")
          .append(gauNames.size());
      if (!missingInGauss.isEmpty()) {
        sb.append("; GaussDB缺列=").append(formatNameList(missingInGauss));
      }
      if (!extraInGauss.isEmpty()) {
        sb.append("; GaussDB多列=").append(formatNameList(extraInGauss));
      }
      sb.append(')');
      return sb.toString();
    }

    // Same column set, different order (or duplicate column count mismatch)
    List<String> orderDiffs = new ArrayList<String>();
    int maxLen = Math.max(oraNames.size(), gauNames.size());
    for (int i = 0; i < maxLen && orderDiffs.size() < MAX_HINT_COL_NAMES; i++) {
      String ou = i < oraUpper.size() ? oraUpper.get(i) : "";
      String gu = i < gauUpper.size() ? gauUpper.get(i) : "";
      if (!ou.equals(gu)) {
        String on = i < oraNames.size() ? oraNames.get(i) : "<缺失>";
        String gn = i < gauNames.size() ? gauNames.get(i) : "<缺失>";
        orderDiffs.add("位置" + (i + 1) + ":" + on + "!=" + gn);
      }
    }
    sb.append("返回列顺序不一致(Oracle列数=")
        .append(oraNames.size())
        .append(", GaussDB列数=")
        .append(gauNames.size());
    if (!orderDiffs.isEmpty()) {
      sb.append("; ").append(joinStrings(orderDiffs, ", "));
    }
    sb.append(')');
    return sb.toString();
  }

  private static String formatNameList(List<String> names) {
    int limit = Math.min(names.size(), MAX_HINT_COL_NAMES);
    StringBuilder sb = new StringBuilder();
    sb.append('[');
    for (int i = 0; i < limit; i++) {
      if (i > 0) {
        sb.append(", ");
      }
      sb.append(names.get(i));
    }
    if (names.size() > limit) {
      sb.append(", ...共").append(names.size()).append("列");
    }
    sb.append(']');
    return sb.toString();
  }

  private static String joinStrings(List<String> items, String sep) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < items.size(); i++) {
      if (i > 0) {
        sb.append(sep);
      }
      sb.append(items.get(i));
    }
    return sb.toString();
  }

  private static List<String> extractColumnNames(JsonObject sideRes) {
    if (sideRes == null) {
      return new ArrayList<String>();
    }
    JsonArray cols = arr(sideRes, "columns");
    if (cols.size() == 0) {
      cols = arr(sideRes, "cols");
    }
    List<String> out = new ArrayList<String>(cols.size());
    for (JsonElement e : cols) {
      if (e == null || e.isJsonNull()) {
        continue;
      }
      if (e.isJsonObject()) {
        String name = s(e.getAsJsonObject(), "name");
        if (!name.isEmpty()) {
          out.add(name);
        }
      } else if (e.isJsonPrimitive()) {
        String name = e.getAsString();
        if (!name.isEmpty()) {
          out.add(name);
        }
      }
    }
    return out;
  }

  private static List<String> toUpperList(List<String> names) {
    List<String> out = new ArrayList<String>(names.size());
    for (String name : names) {
      out.add(name == null ? "" : name.toUpperCase(Locale.ROOT));
    }
    return out;
  }

  private static List<Integer> resolveKeyIndices(List<String> cols, String keysStr) {
    List<Integer> indices = new ArrayList<Integer>();
    if (keysStr == null || keysStr.isEmpty() || cols.isEmpty()) {
      return indices;
    }
    for (String part : keysStr.split(",")) {
      String k = part.trim();
      if (k.isEmpty()) {
        continue;
      }
      int found = -1;
      for (int i = 0; i < cols.size(); i++) {
        if (cols.get(i).equalsIgnoreCase(k)) {
          found = i;
          break;
        }
      }
      if (found < 0) {
        return new ArrayList<Integer>();
      }
      indices.add(Integer.valueOf(found));
    }
    return indices;
  }

  private static String buildKeyLabel(
      List<String> cols, List<Integer> keyIndices, JsonArray row, String fallback) {
    if (keyIndices.isEmpty() || row == null) {
      return fallback;
    }
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < keyIndices.size(); i++) {
      int idx = keyIndices.get(i).intValue();
      if (idx < 0 || idx >= row.size()) {
        return fallback;
      }
      if (i > 0) {
        sb.append(',');
      }
      String colName = idx < cols.size() ? cols.get(idx) : ("col_" + (idx + 1));
      sb.append(colName).append('=').append(formatKeyValue(row.get(idx)));
    }
    return sb.toString();
  }

  private static String formatKeyValue(JsonElement el) {
    if (el == null || el.isJsonNull()) {
      return "null";
    }
    String raw = el.isJsonPrimitive() ? el.getAsString() : el.toString();
    return raw.length() > 64 ? raw.substring(0, 64) + "..." : raw;
  }

  private static String resolveColName(List<String> oraCols, List<String> gauCols, int idx) {
    if (idx >= 0 && idx < oraCols.size()) {
      return oraCols.get(idx);
    }
    if (idx >= 0 && idx < gauCols.size()) {
      return gauCols.get(idx);
    }
    return "col_" + (idx + 1);
  }

  private static JsonObject buildColDiff(String colName, JsonElement oraVal, JsonElement gauVal) {
    JsonObject diff = new JsonObject();
    diff.addProperty("col", colName);
    diff.add("oracle", sanitizeSampleCell(oraVal));
    diff.add("gauss", sanitizeSampleCell(gauVal));
    return diff;
  }

  private static JsonObject buildCompactRowPreview(List<String> cols, JsonArray row) {
    JsonObject preview = new JsonObject();
    int limit = Math.min(row.size(), MAX_ONLY_IN_PREVIEW_COLS);
    for (int i = 0; i < limit; i++) {
      String colName = i < cols.size() ? cols.get(i) : ("col_" + (i + 1));
      preview.add(colName, sanitizeSampleCell(row.get(i)));
    }
    return preview;
  }

  private static JsonArray rowAt(JsonArray rows, int idx) {
    if (rows == null || idx < 0 || idx >= rows.size()) {
      return null;
    }
    JsonElement el = rows.get(idx);
    return (el != null && el.isJsonArray()) ? el.getAsJsonArray() : null;
  }

  private static JsonElement sanitizeSampleCell(JsonElement el) {
    if (el == null || el.isJsonNull()) {
      return JsonNull.INSTANCE;
    }
    if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
      String v = el.getAsString();
      if (v.length() > MAX_SAMPLE_CELL_CHARS) {
        return new JsonPrimitive(truncateText(v, MAX_SAMPLE_CELL_CHARS));
      }
    }
    return el.deepCopy();
  }

  private static String truncateText(String text, int maxChars) {
    if (text == null || text.length() <= maxChars) {
      return text == null ? "" : text;
    }
    if (maxChars <= TRUNCATED_SUFFIX.length()) {
      return text.substring(0, Math.max(0, maxChars));
    }
    return text.substring(0, maxChars - TRUNCATED_SUFFIX.length()) + TRUNCATED_SUFFIX;
  }

  private static boolean hasComparisonDiff(
      JsonObject ora, JsonObject gau, JsonObject comparison) {
    if (comparison != null && comparison.size() > 0) {
      if (comparison.has("rowsEqual") && !b(comparison, "rowsEqual")) {
        return true;
      }
      if (comparison.has("structureEqual") && !b(comparison, "structureEqual")) {
        return true;
      }
      if (comparison.has("rowsEqual") && b(comparison, "rowsEqual")) {
        return false;
      }
    }
    if (ora.has("count") && gau.has("count") && n(ora, "count", -1) != n(gau, "count", -1)) {
      return true;
    }
    return arr(ora, "rows").size() != arr(gau, "rows").size()
        || !arr(ora, "rows").equals(arr(gau, "rows"));
  }

  private static JsonObject safeAlign(JsonObject ora, JsonObject gau, String keys) {
    try {
      return COMPARATOR.align(ora, gau, keys);
    } catch (Exception ignored) {
      return new JsonObject();
    }
  }

  private static String inferSqlKind(JsonObject run) {
    try {
      String sql = s(obj(run, "old"), "sql");
      if (sql.isEmpty()) {
        sql = s(obj(run, "new"), "sql");
      }
      return sql.isEmpty() ? "" : SqlClassifier.kind(sql);
    } catch (Exception ignored) {
      return "";
    }
  }
}
