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
  private static final int MAX_HTTP_FIELD_DIFFS = 10;
  private static final int MAX_SAMPLE_CELL_CHARS = 200;
  private static final int MAX_ONLY_IN_PREVIEW_COLS = 6;
  private static final int MAX_RENDERED_SQL_CHARS = 1000;
  private static final int MAX_BIND_VALUES = 20;
  private static final int MAX_HINT_COL_NAMES = 10;
  private static final int MAX_FINGERPRINT_CHARS = 120;
  private static final int MAX_PG_ERROR_CODE_CHARS = 64;
  private static final String TRUNCATED_SUFFIX = "...(truncated)";

  private static final ResultComparator COMPARATOR = new ResultComparator();

  // Structured DB error codes (ORA / GAUSS / OG / PLS / SQLSTATE)
  private static final Pattern STRUCTURED_ERROR_CODE_PATTERN =
      Pattern.compile(
          "(?i)\\b(ORA-\\d{5}|GAUSS-\\d{5}|OG-\\d{5}|PLS-\\d{5})\\b"
              + "|\\bSQLSTATE\\s*[:=]?\\s*([0-9A-Z]{5})\\b");
  private static final Pattern PG_ERROR_PREFIX_PATTERN =
      Pattern.compile("(?i)\\bERROR\\s*:\\s*([^\\r\\n;]+)");
  private static final Pattern GAUSS_DISTRIBUTED_PREFIX_PATTERN =
      Pattern.compile(
          "(?i)^\\s*(?:\\[[^\\]]+\\]\\s*)?(?:(?:dn|cn|gtm|cm)_[a-z0-9_]+\\s*:\\s*)+");
  private static final Pattern GAUSS_BRACKET_ONLY_PREFIX_PATTERN =
      Pattern.compile("^\\s*\\[[^\\]]+\\]\\s*");
  private static final Pattern PG_ERROR_CLAUSE_SPLIT =
      Pattern.compile("(?i)\\s+(?:Detail|Hint|Where|Position|Line|Context)\\s*:");
  private static final Pattern REFERENCED_COLUMN_TAIL =
      Pattern.compile("(?is)(?:\\bwhere\\s*:\\s*)?\\breferenced\\s+column\\s*:.*$");

  // Credential-only redaction (business data / IPs / hosts / literals remain intact for intranet)
  private static final Pattern ORACLE_URL_CRED_PATTERN =
      Pattern.compile(
          "(?i)(jdbc:oracle:(?:thin|oci\\d*|kprb):[^/@\\s;,'\")}\\]]+)/([^\\s;,'\")}\\]]+)(@)");
  private static final Pattern URL_USERINFO_CRED_PATTERN =
      Pattern.compile(
          "(?i)((?:jdbc:[a-z0-9_+.-]+:|https?:)?//[^/\\s:@;,'\")}\\]]+:)([^/\\s;,'\")}\\]]+)(@)");
  private static final Pattern KV_SECRET_DOUBLE_QUOTED_PATTERN =
      Pattern.compile(
          "(?i)([\"']?\\b(?:password|passwd|pwd|access_token|refresh_token|api_key|apikey|client_secret)\\b[\"']?\\s*[:=]\\s*)\"(?:\\\\.|[^\"\\\\])*\"");
  private static final Pattern KV_SECRET_SINGLE_QUOTED_PATTERN =
      Pattern.compile(
          "(?i)([\"']?\\b(?:password|passwd|pwd|access_token|refresh_token|api_key|apikey|client_secret)\\b[\"']?\\s*[:=]\\s*)'(?:\\\\.|[^'\\\\])*'");
  private static final Pattern KV_SECRET_UNQUOTED_PATTERN =
      Pattern.compile(
          "(?i)(\\b(?:password|passwd|pwd|access_token|refresh_token|api_key|apikey|client_secret)\\b\\s*[:=]\\s*)[^\\s&;,\"')}\\]]+");
  private static final Pattern AUTH_HEADER_PATTERN =
      Pattern.compile(
          "(?i)\\b(authorization\\s*[:=]\\s*)(?:(?:bearer|basic|token)\\s+)?[^\\s;,\"')}\\]]+");
  private static final Pattern STANDALONE_BEARER_PATTERN =
      Pattern.compile("(?i)\\b(bearer\\s+)[A-Za-z0-9._~+/=-]{4,}");
  private static final Pattern COOKIE_QUOTED_PATTERN =
      Pattern.compile("(?i)([\"']?\\b(?:set-)?cookie\\b[\"']?\\s*[:=]\\s*)\"(?:\\\\.|[^\"\\\\])*\"");
  private static final Pattern COOKIE_HEADER_PATTERN =
      Pattern.compile("(?i)(\\b(?:set-)?cookie\\s*:\\s*)[^\\r\\n\"'}]+");

  // Error fingerprint normalization patterns for root-cause clustering
  private static final Pattern UUID_PATTERN =
      Pattern.compile(
          "(?i)\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b");
  private static final Pattern SINGLE_QUOTED_LITERAL_PATTERN =
      Pattern.compile("'(?:''|[^'])*'");
  private static final Pattern TEMP_TABLE_PATTERN =
      Pattern.compile("(?i)\\b(?:pg_temp_\\d+|tmp_[a-z0-9_]+|temp_[a-z0-9_]+|dmt_tmp_[a-z0-9_]+)\\b");
  private static final Pattern SUFFIXED_TEMP_IDENT_PATTERN =
      Pattern.compile("(?i)\\b([a-z][a-z0-9_]*?)_(?:\\d{4,}|[0-9a-f]{8,})\\b");
  private static final Pattern POSITION_LINE_PATTERN =
      Pattern.compile("(?i)\\b(position|line|character|col|column)\\s*[:=#]?\\s*\\d+\\b");
  private static final Pattern NUMBER_OR_CODE_PATTERN =
      Pattern.compile(
          "(?i)(?:ORA|GAUSS|OG|PLS)-\\d{4,5}|SQLSTATE[:\\s=]*[0-9A-Z]{5}|\\b\\d+(?:\\.\\d+)?\\b");
  private static final Pattern DOUBLE_QUOTED_VALUE_IN_ERROR_CODE =
      Pattern.compile("\"[^\"]*\"|'[^']*'");

  private McpSanitizer() {}

  /**
   * 仅脱敏 JDBC URL 内嵌密码（含 thin/oci 及含 @ 的密码）、password/passwd/pwd/access_token/api_key 键值
   * （含引号与 JSON/冒号语法）、Authorization/Bearer 令牌与 Cookie 头，
   * 绝不脱敏业务表数据、IP、主机名或 SQL 参数字面量（纯内网排障需要原值）。
   */
  public static String maskCredentials(String text) {
    if (text == null || text.isEmpty()) {
      return "";
    }
    String out = ORACLE_URL_CRED_PATTERN.matcher(text).replaceAll("$1/***@");
    out = URL_USERINFO_CRED_PATTERN.matcher(out).replaceAll("$1***$3");
    out = KV_SECRET_DOUBLE_QUOTED_PATTERN.matcher(out).replaceAll("$1\"***\"");
    out = KV_SECRET_SINGLE_QUOTED_PATTERN.matcher(out).replaceAll("$1'***'");
    out = KV_SECRET_UNQUOTED_PATTERN.matcher(out).replaceAll("$1***");
    out = AUTH_HEADER_PATTERN.matcher(out).replaceAll("$1***");
    out = STANDALONE_BEARER_PATTERN.matcher(out).replaceAll("$1***");
    out = COOKIE_QUOTED_PATTERN.matcher(out).replaceAll("$1\"***\"");
    out = COOKIE_HEADER_PATTERN.matcher(out).replaceAll("$1***");
    return out;
  }

  /**
   * 提取规范错误码：优先 ORA-xxxxx / GAUSS-xxxxx / OG-xxxxx / PLS-xxxxx / SQLSTATE:XXXXX，
   * 其次提取 openGauss/PG/华为 GaussDB 分布式规范 `ERROR: ...` 摘要头供聚类与审计使用。
   */
  public static String extractErrorCode(String error) {
    if (error == null || error.trim().isEmpty()) {
      return "";
    }
    Matcher m = STRUCTURED_ERROR_CODE_PATTERN.matcher(error);
    if (m.find()) {
      String code = m.group(1);
      if (code != null && !code.isEmpty()) {
        return code.toUpperCase(Locale.ROOT);
      }
      String sqlState = m.group(2);
      if (sqlState != null && !sqlState.isEmpty()) {
        return "SQLSTATE:" + sqlState.toUpperCase(Locale.ROOT);
      }
    }
    Matcher pg = PG_ERROR_PREFIX_PATTERN.matcher(error);
    if (pg.find()) {
      String body = pg.group(1);
      if (body != null) {
        body = PG_ERROR_CLAUSE_SPLIT.split(body)[0];
        // Strip Huawei GaussDB distributed prefix like "[10.0.0.1:5432/10.0.0.2:12345] dn_6001: "
        body = GAUSS_DISTRIBUTED_PREFIX_PATTERN.matcher(body).replaceFirst("");
        body = GAUSS_BRACKET_ONLY_PREFIX_PATTERN.matcher(body).replaceFirst("");
        int detailColon = body.indexOf(':');
        if (detailColon > 0) {
          body = body.substring(0, detailColon);
        }
        body = DOUBLE_QUOTED_VALUE_IN_ERROR_CODE.matcher(body).replaceAll("");
        body = body.replaceAll("\\s{2,}", " ").trim();
        if (!body.isEmpty()) {
          String prefix = "ERROR: " + body;
          if (prefix.length() > MAX_PG_ERROR_CODE_CHARS) {
            int cut = MAX_PG_ERROR_CODE_CHARS;
            int lastSpace = prefix.lastIndexOf(' ', cut);
            if (lastSpace > 24) {
              cut = lastSpace;
            }
            return prefix.substring(0, cut).trim();
          }
          return prefix;
        }
      }
    }
    return "";
  }

  /**
   * 归一化报错文本为稳定聚类指纹（前 120 字符），将具体数字字面量、单引号值、UUID、行号/位置号、
   * 临时表名归一化为 &lt;N&gt;/&lt;STR&gt;/&lt;UUID&gt;/&lt;TMP_TBL&gt;，同时保留 ORA/GAUSS/SQLSTATE 错误码。
   */
  public static String normalizeErrorFingerprint(String error) {
    if (error == null || error.trim().isEmpty()) {
      return "";
    }
    String text = sanitizeError(error);
    if (text.isEmpty()) {
      return "";
    }
    text = UUID_PATTERN.matcher(text).replaceAll("<UUID>");
    text = SINGLE_QUOTED_LITERAL_PATTERN.matcher(text).replaceAll("'<STR>'");
    text = TEMP_TABLE_PATTERN.matcher(text).replaceAll("<TMP_TBL>");
    text = SUFFIXED_TEMP_IDENT_PATTERN.matcher(text).replaceAll("$1_<N>");
    text = POSITION_LINE_PATTERN.matcher(text).replaceAll("$1:<N>");

    Matcher m = NUMBER_OR_CODE_PATTERN.matcher(text);
    StringBuffer sb = new StringBuffer(text.length());
    while (m.find()) {
      String tok = m.group();
      String upper = tok.toUpperCase(Locale.ROOT);
      if (upper.startsWith("ORA-")
          || upper.startsWith("GAUSS-")
          || upper.startsWith("OG-")
          || upper.startsWith("PLS-")
          || upper.startsWith("SQLSTATE")) {
        m.appendReplacement(sb, Matcher.quoteReplacement(tok));
      } else {
        m.appendReplacement(sb, "<N>");
      }
    }
    m.appendTail(sb);

    String normalized = sb.toString().replaceAll("\\s{2,}", " ").trim();
    if (normalized.length() > MAX_FINGERPRINT_CHARS) {
      normalized = normalized.substring(0, MAX_FINGERPRINT_CHARS).trim();
    }
    return normalized;
  }

  public static String sanitizeError(String raw) {
    if (raw == null || raw.trim().isEmpty()) {
      return "";
    }
    String text = raw.trim();
    // Keep full error details before Java stack trace lines without masking business data/IPs
    text = text.split("(?i)[\\r\\n]+\\s*at\\s+[a-zA-Z0-9_$.]+\\(")[0];
    text = text.replaceFirst("^[\\w.$]+(?:Exception|Error):\\s*", "");
    text = text.replaceAll("[\\r\\n\\t]+", " ");
    text = text.replaceAll("\\s{2,}", " ").trim();
    text = maskCredentials(text);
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
    text = maskCredentials(text);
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
    String sanitizedMsg = sanitizeError(msg);
    String rawUpper = sanitizedMsg.toUpperCase(Locale.ROOT).trim();
    if (!rawUpper.isEmpty()) {
      String u = REFERENCED_COLUMN_TAIL.matcher(rawUpper).replaceAll("").trim();
      if (u.isEmpty()) {
        u = rawUpper;
      }
      // 1. Specific DB error codes & SQLStates BEFORE generic English words
      if (u.matches("(?s).*(ORA-00904|UNDEFINED_COLUMN|SQLSTATE[:=\\s]*42703).*")) {
        return "字段或映射";
      }
      if (u.matches("(?s).*(ORA-00942|SQLSTATE[:=\\s]*(?:42P01|42501)).*")) {
        return "表、Schema 或权限";
      }
      if (u.matches("(?s).*(ORA-01722|ORA-00932|SQLSTATE[:=\\s]*(?:22P02|22003|42804)).*")) {
        return "数据类型或隐式转换";
      }
      if (u.matches("(?s).*(ORA-018\\d{2}|SQLSTATE[:=\\s]*(?:22007|22008)).*")) {
        return "日期或时间参数";
      }
      if (u.matches("(?s).*(ORA-00933|ORA-00907|ORA-00936|SQLSTATE[:=\\s]*42601).*")) {
        return "SQL 语法差异";
      }
      // 2. Specific diagnostic phrases BEFORE generic tokens (FUNCTION / RELATION / SCHEMA / TYPE)
      if (u.matches("(?s).*\\bCOLUMN\\s+\"?[^\"\\s]+\"?\\s+DOES NOT EXIST.*")) {
        return "字段或映射";
      }
      if (u.matches("(?s).*(NO FUNCTION MATCHES|\\bFUNCTION\\s+[^\\r\\n]+\\s+DOES NOT EXIST).*")) {
        return "函数不兼容";
      }
      if (u.matches(
          "(?s).*(TABLE OR VIEW|\\bRELATION\\s+\"?[^\"\\s]+\"?\\s+DOES NOT EXIST|\\bSCHEMA\\s+\"?[^\"\\s]+\"?\\s+DOES NOT EXIST).*")) {
        return "表、Schema 或权限";
      }
      if (u.matches(
          "(?s).*(INVALID INPUT SYNTAX|OUT OF RANGE|OPERATOR DOES NOT EXIST|IS OF TYPE|CANNOT CAST).*")) {
        return "数据类型或隐式转换";
      }
      if (u.matches("(?s).*SYNTAX\\s+ERROR.*")) {
        return "SQL 语法差异";
      }
      // 3. Generic keyword fallbacks
      if (u.matches("(?s).*(FUNCTION|PROCEDURE).*")) {
        return "函数不兼容";
      }
      if (u.matches("(?s).*(RELATION|SCHEMA|PERMISSION|PRIVILEGE|权限).*")) {
        return "表、Schema 或权限";
      }
      if (u.matches("(?s).*(\\bDATA\\s*TYPE\\b|\\bTYPE\\b|\\bCAST\\b|\\bNUMERIC\\b|类型).*")) {
        return "数据类型或隐式转换";
      }
      if (u.matches("(?s).*(COLUMN|字段).*")) {
        return "字段或映射";
      }
      if (u.matches("(?s).*(ORA-018|DATE|TIMESTAMP|TO_DATE|INTERVAL|日期|时间).*")) {
        return "日期或时间参数";
      }
      if (u.matches("(?s).*(SYNTAX|语法).*")) {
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
    if ("响应差异".equals(status) || "相同错误响应，待确认".equals(status)) {
      return "HTTP 响应差异";
    }
    if ("数据差异".equals(status) || !isPassDifference(diff)) {
      return "数据或结构差异";
    }
    return diff == null ? "" : diff;
  }

  public static JsonObject compact(
      JsonObject r, boolean enrichStructuralDiff, StateService stateService) {
    return compactInternal(r, null, enrichStructuralDiff, stateService);
  }

  /**
   * 配合批量预取的 fullRun（如 StateService.getFullRunsByIds）压缩单条执行记录，避免 N+1 CLOB 查询。
   */
  public static JsonObject compactWithFullRun(
      JsonObject summaryOrRun, JsonObject preloadedFullRun, boolean enrichStructuralDiff) {
    return compactInternal(summaryOrRun, preloadedFullRun, enrichStructuralDiff, null);
  }

  private static JsonObject compactInternal(
      JsonObject r,
      JsonObject preloadedFullRun,
      boolean enrichStructuralDiff,
      StateService stateService) {
    JsonObject x = SqlExecutionEngine.summary(r);
    String rawErr = !s(r, "error").isEmpty() ? s(r, "error") : s(x, "brief");
    x.remove("brief");
    x.addProperty("id", s(r, "id"));

    String status = s(r, "status");
    String diff = s(r, "difference");
    String errorCode = extractErrorCode(rawErr);
    String sanitized = sanitizeError(rawErr);
    String category = classify(sanitized, status, diff);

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
      attachStructuralDiffHint(x, r, preloadedFullRun, stateService);
    } else if ("HTTP".equalsIgnoreCase(s(r, "type"))
        && (r.has("oracle") || r.has("gauss") || r.has("comparison"))) {
      attachHttpDiffHint(x, r);
    }
    return x;
  }

  /**
   * 统一 DML 回滚摘要（供 McpBridgeService.run_dml_rollback 直接调用）：
   * 保留 verificationStage / verificationHint / beforeComparison / afterComparison /
   * customComparison / oracleRollbackError / gaussRollbackError，并确保 diffSamples 与 bindValues
   * 均经过 sanitizeSampleCell(200) 截断，杜绝大字段泄露。
   */
  public static JsonObject compactDmlRollbackSummary(
      String caseId,
      String dmlKind,
      JsonObject run,
      ResultComparator.CompareOptions opts,
      String keys) {
    JsonObject out = new JsonObject();
    if (run == null) {
      return out;
    }
    ResultComparator.CompareOptions effectiveOpts =
        opts != null ? opts : ResultComparator.CompareOptions.fromJson(run);
    String resolvedCaseId = (caseId != null && !caseId.isEmpty()) ? caseId : s(run, "caseId");
    if (!resolvedCaseId.isEmpty()) {
      out.addProperty("caseId", resolvedCaseId);
    }
    if (!s(run, "name").isEmpty()) {
      out.addProperty("name", s(run, "name"));
    }
    String kind = (dmlKind != null && !dmlKind.isEmpty()) ? dmlKind : s(run, "type");
    if (kind.isEmpty()) {
      kind = inferSqlKind(run);
    }
    if (!kind.isEmpty()) {
      out.addProperty("type", kind);
    }
    String stage = s(run, "verificationStage");
    if (!stage.isEmpty()) {
      out.addProperty("verificationStage", stage);
    }
    String hint = s(run, "verificationHint");
    if (!hint.isEmpty()) {
      out.addProperty("verificationHint", hint);
    }
    String mode = s(run, "mode");
    out.addProperty("mode", mode.isEmpty() ? "回滚" : mode);

    String status = s(run, "status");
    String diff = s(run, "difference");
    if (!status.isEmpty()) {
      out.addProperty("status", status);
    }
    if (!diff.isEmpty()) {
      out.addProperty("difference", diff);
    }
    if (run.has("oracleAffected") && !run.get("oracleAffected").isJsonNull()) {
      out.add("oracleAffected", run.get("oracleAffected").deepCopy());
    }
    if (run.has("gaussAffected") && !run.get("gaussAffected").isJsonNull()) {
      out.add("gaussAffected", run.get("gaussAffected").deepCopy());
    }
    out.addProperty("oracleCommitted", b(run, "oracleCommitted"));
    out.addProperty("gaussCommitted", b(run, "gaussCommitted"));

    String oraRbErr = sanitizeError(s(run, "oracleRollbackError"));
    if (!oraRbErr.isEmpty()) {
      out.addProperty("oracleRollbackError", oraRbErr);
    }
    String gauRbErr = sanitizeError(s(run, "gaussRollbackError"));
    if (!gauRbErr.isEmpty()) {
      out.addProperty("gaussRollbackError", gauRbErr);
    }

    String verifyKeys =
        (keys != null && !keys.trim().isEmpty()) ? keys.trim() : s(run, "verificationKeys");
    if (!verifyKeys.isEmpty()) {
      out.addProperty("verificationKeys", verifyKeys);
    }

    if (run.has("beforeComparison") && run.get("beforeComparison").isJsonObject()) {
      JsonObject beforeComp = obj(run, "beforeComparison");
      JsonObject compactBefore = compactComparisonSummary(beforeComp);
      if (!b(beforeComp, "rowsEqual")
          && run.has("beforeOracle")
          && run.get("beforeOracle").isJsonObject()
          && run.has("beforeGauss")
          && run.get("beforeGauss").isJsonObject()) {
        JsonObject bo = obj(run, "beforeOracle");
        JsonObject bg = obj(run, "beforeGauss");
        JsonObject align =
            run.has("beforeAlignment") && run.get("beforeAlignment").isJsonObject()
                ? obj(run, "beforeAlignment")
                : safeAlign(bo, bg, verifyKeys, effectiveOpts);
        JsonArray samples = extractDiffSamples(bo, bg, align, MAX_DIFF_SAMPLES, effectiveOpts);
        if (samples.size() > 0) {
          compactBefore.add("diffSamples", samples);
        }
      }
      out.add("beforeComparison", compactBefore);
    }

    JsonObject afterComp = null;
    if (run.has("afterComparison") && run.get("afterComparison").isJsonObject()) {
      afterComp = obj(run, "afterComparison");
    } else if ("DELETE".equalsIgnoreCase(kind)) {
      if (run.has("afterOracle")
          && run.get("afterOracle").isJsonObject()
          && run.has("afterGauss")
          && run.get("afterGauss").isJsonObject()) {
        afterComp =
            COMPARATOR.compare(obj(run, "afterOracle"), obj(run, "afterGauss"), false, effectiveOpts);
      }
    } else if (run.has("comparison") && run.get("comparison").isJsonObject()) {
      afterComp = obj(run, "comparison");
    }
    if (afterComp != null) {
      JsonObject compactAfter = compactComparisonSummary(afterComp);
      if (!b(afterComp, "rowsEqual")
          && run.has("afterOracle")
          && run.get("afterOracle").isJsonObject()
          && run.has("afterGauss")
          && run.get("afterGauss").isJsonObject()) {
        JsonObject ao = obj(run, "afterOracle");
        JsonObject ag = obj(run, "afterGauss");
        JsonObject align =
            run.has("afterAlignment") && run.get("afterAlignment").isJsonObject()
                ? obj(run, "afterAlignment")
                : safeAlign(ao, ag, verifyKeys, effectiveOpts);
        JsonArray samples = extractDiffSamples(ao, ag, align, MAX_DIFF_SAMPLES, effectiveOpts);
        if (samples.size() > 0) {
          compactAfter.add("diffSamples", samples);
        }
      }
      out.add("afterComparison", compactAfter);
    }

    if (run.has("customBeforeComparison") && run.get("customBeforeComparison").isJsonObject()) {
      JsonObject customBeforeComp = obj(run, "customBeforeComparison");
      JsonObject compactCustomBefore = compactComparisonSummary(customBeforeComp);
      if (!b(customBeforeComp, "rowsEqual")
          && run.has("customBeforeOracle")
          && run.get("customBeforeOracle").isJsonObject()
          && run.has("customBeforeGauss")
          && run.get("customBeforeGauss").isJsonObject()) {
        JsonObject cbo = obj(run, "customBeforeOracle");
        JsonObject cbg = obj(run, "customBeforeGauss");
        JsonObject align = safeAlign(cbo, cbg, verifyKeys, effectiveOpts);
        JsonArray samples = extractDiffSamples(cbo, cbg, align, MAX_DIFF_SAMPLES, effectiveOpts);
        if (samples.size() > 0) {
          compactCustomBefore.add("diffSamples", samples);
        }
      }
      out.add("customBeforeComparison", compactCustomBefore);
    }

    if (run.has("customComparison") && run.get("customComparison").isJsonObject()) {
      JsonObject customComp = obj(run, "customComparison");
      JsonObject compactCustom = compactComparisonSummary(customComp);
      JsonObject co =
          (run.has("customAfterOracle") && run.get("customAfterOracle").isJsonObject())
              ? obj(run, "customAfterOracle")
              : ((run.has("customOracle") && run.get("customOracle").isJsonObject())
                  ? obj(run, "customOracle")
                  : null);
      JsonObject cg =
          (run.has("customAfterGauss") && run.get("customAfterGauss").isJsonObject())
              ? obj(run, "customAfterGauss")
              : ((run.has("customGauss") && run.get("customGauss").isJsonObject())
                  ? obj(run, "customGauss")
                  : null);
      if (!b(customComp, "rowsEqual") && co != null && cg != null) {
        JsonObject align = safeAlign(co, cg, verifyKeys, effectiveOpts);
        JsonArray samples = extractDiffSamples(co, cg, align, MAX_DIFF_SAMPLES, effectiveOpts);
        if (samples.size() > 0) {
          compactCustom.add("diffSamples", samples);
        }
      }
      out.add("customComparison", compactCustom);
    }

    String rawErr = s(run, "error");
    if (!rawErr.isEmpty()) {
      String failedSide = s(run, "side");
      if (!failedSide.isEmpty()) {
        out.addProperty("failedSide", failedSide);
      }
      String code = extractErrorCode(rawErr);
      if (!code.isEmpty()) {
        out.addProperty("errorCode", code);
      }
      String sanitized = sanitizeError(rawErr);
      if (!sanitized.isEmpty()) {
        out.addProperty("sanitizedError", sanitized);
      }
      String category = classify(sanitized, status, diff);
      if (!category.isEmpty()) {
        out.addProperty("category", category);
      }
      attachRenderedSqlOnError(out, run);
    } else if ("测试通过".equals(status)) {
      out.addProperty(
          "nextHint", "双库回滚验证通过（0 提交未修改业务库）；如需正式落库请调 create_dml_task 转交网页人工审核");
    } else {
      out.addProperty("nextHint", "回滚验证存在差异或待确认项（均已自动回滚未写库），请核查 beforeComparison/afterComparison");
    }
    return out;
  }

  public static JsonObject compactComparisonSummary(JsonObject comp) {
    JsonObject out =
        jo(
            "status",
            s(comp, "status"),
            "structureEqual",
            b(comp, "structureEqual"),
            "rowsEqual",
            b(comp, "rowsEqual"),
            "countEqual",
            b(comp, "countEqual"));
    if (b(comp, "truncated")) {
      out.addProperty("truncated", true);
    }
    if (b(comp, "emptyNullOnly")) {
      out.addProperty("emptyNullOnly", true);
    }
    if (b(comp, "midnightTimeOnly")) {
      out.addProperty("midnightTimeOnly", true);
    }
    if (b(comp, "unorderedTruncated")) {
      out.addProperty("unorderedTruncated", true);
      String warn = s(comp, "warning");
      if (!warn.isEmpty()) {
        out.addProperty("warning", warn);
      }
    }
    JsonArray diffs = arr(comp, "columnMetaDiffs");
    if (diffs.size() > 0) {
      JsonArray capped = compactColumnMetaDiffs(diffs, 8);
      out.addProperty("columnDiffCount", diffs.size());
      if (capped.size() > 0) {
        out.add("columnMetaDiffs", capped);
      }
    }
    return out;
  }

  /**
   * 向后兼容的 DML 回滚精简摘要（保留 beforeDiffSamples / afterDiffSamples 扁平字段结构）。
   */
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
              : safeAlign(beforeOra, beforeGau, verifyKeys, runOpts);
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
              : safeAlign(afterOra, afterGau, verifyKeys, runOpts);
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
      String category = classify(sanitized, status, difference);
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
            JsonElement valA =
                colIdx >= 0 && colIdx < rowA.size() ? rowA.get(colIdx) : JsonNull.INSTANCE;
            JsonElement valB =
                colIdx >= 0 && colIdx < rowB.size() ? rowB.get(colIdx) : JsonNull.INSTANCE;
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
      JsonObject target,
      JsonObject runOrSummary,
      JsonObject preloadedFullRun,
      StateService stateService) {
    try {
      JsonObject full =
          (preloadedFullRun != null && preloadedFullRun.size() > 0)
              ? preloadedFullRun
              : runOrSummary;
      boolean hasFullDetail =
          full.has("oracle")
              || full.has("gauss")
              || full.has("old")
              || full.has("new");
      if (preloadedFullRun == null
          && stateService != null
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

      if ("HTTP".equalsIgnoreCase(s(full, "type"))
          || "HTTP".equalsIgnoreCase(s(runOrSummary, "type"))) {
        attachHttpDiffHint(target, full);
        return;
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
      boolean midnightTimeOnly = b(full, "midnightTimeOnly") || b(comparison, "midnightTimeOnly");
      if (emptyNullOnly) {
        target.addProperty("emptyNullOnly", true);
      }
      if (midnightTimeOnly) {
        target.addProperty("midnightTimeOnly", true);
      }
      if (emptyNullOnly && midnightTimeOnly) {
        target.addProperty(
            "diffHint",
            "仅存在空串/NULL 及日期 00:00:00 尾缀差异，可传 compareOptions:{\"emptyStringAsNull\":true,\"ignoreMidnightTime\":true} 复核");
      } else if (emptyNullOnly) {
        target.addProperty(
            "diffHint",
            "仅存在 Oracle 空串与 GaussDB NULL 表达差异，可传 compareOptions:{\"emptyStringAsNull\":true} 复核");
      } else if (midnightTimeOnly) {
        target.addProperty(
            "diffHint",
            "仅日期 00:00:00 尾缀差异，可传 compareOptions:{\"ignoreMidnightTime\":true} 复核");
      }

      boolean unorderedTruncated =
          b(full, "unorderedTruncated") || b(comparison, "unorderedTruncated");
      if (unorderedTruncated) {
        target.addProperty("unorderedTruncated", true);
        String warn = s(comparison, "warning");
        if (warn.isEmpty()) {
          warn = "结果集达到行数上限且未包含 ORDER BY，两侧截断子集可能不同；建议补充 ORDER BY 或传 keys 对齐";
        }
        target.addProperty("warning", warn);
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
            target.addProperty(
                "diffHint", buildColumnStructureDiffHint(oraNames, gauNames, oraUpper, gauUpper));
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

  /**
   * 识别 HTTP 执行记录：提取 oracle.code / gauss.code、oracle.error / gauss.error 与
   * comparison.fieldDiffs（复用 sanitizeSampleCell 截断），消除 HTTP 观测黑洞。
   */
  private static void attachHttpDiffHint(JsonObject target, JsonObject full) {
    JsonObject ora = obj(full, "oracle");
    JsonObject gau = obj(full, "gauss");

    if (ora.has("code") && !ora.get("code").isJsonNull()) {
      target.add("oracleCode", ora.get("code").deepCopy());
    }
    if (gau.has("code") && !gau.get("code").isJsonNull()) {
      target.add("gaussCode", gau.get("code").deepCopy());
    }

    String oraErrRaw = s(ora, "error").trim();
    String gauErrRaw = s(gau, "error").trim();
    String oraErr = sanitizeError(oraErrRaw);
    String gauErr = sanitizeError(gauErrRaw);

    if (!oraErr.isEmpty() || !gauErr.isEmpty()) {
      if (!oraErr.isEmpty()) {
        target.addProperty("oracleError", oraErr);
      }
      if (!gauErr.isEmpty()) {
        target.addProperty("gaussError", gauErr);
      }
      String failedSide;
      String combinedRaw;
      String combinedSanitized;
      if (!oraErr.isEmpty() && !gauErr.isEmpty()) {
        failedSide = "Oracle / GaussDB";
        combinedRaw = "[Oracle] " + oraErrRaw + " | [GaussDB] " + gauErrRaw;
        combinedSanitized = "[Oracle] " + oraErr + " | [GaussDB] " + gauErr;
      } else if (!oraErr.isEmpty()) {
        failedSide = "Oracle";
        combinedRaw = oraErrRaw;
        combinedSanitized = oraErr;
      } else {
        failedSide = "GaussDB";
        combinedRaw = gauErrRaw;
        combinedSanitized = gauErr;
      }
      target.addProperty("failedSide", failedSide);
      if (!target.has("sanitizedError")) {
        target.addProperty("sanitizedError", combinedSanitized);
      }
      String code = extractErrorCode(combinedRaw);
      if (!code.isEmpty() && !target.has("errorCode")) {
        target.addProperty("errorCode", code);
      }
      String category = classify(combinedSanitized, s(full, "status"), "");
      if ("SQL 执行异常".equals(category)) {
        category = "HTTP 执行异常";
      }
      if (!category.isEmpty()) {
        target.addProperty("category", category);
      }
    }

    JsonObject comparison = obj(full, "comparison");
    JsonArray rawFieldDiffs = arr(comparison, "fieldDiffs");
    if (rawFieldDiffs.size() > 0) {
      JsonArray compactDiffs = new JsonArray();
      int cap = Math.min(rawFieldDiffs.size(), MAX_HTTP_FIELD_DIFFS);
      for (int i = 0; i < cap; i++) {
        JsonElement el = rawFieldDiffs.get(i);
        if (el == null || !el.isJsonObject()) {
          continue;
        }
        JsonObject fd = el.getAsJsonObject();
        JsonObject slim = new JsonObject();
        String path = s(fd, "path");
        if (!path.isEmpty()) {
          slim.addProperty("path", path);
        }
        if (fd.has("oracle")) {
          slim.add("oracle", sanitizeSampleCell(fd.get("oracle")));
        }
        if (fd.has("gauss")) {
          slim.add("gauss", sanitizeSampleCell(fd.get("gauss")));
        }
        if (slim.size() > 0) {
          compactDiffs.add(slim);
        }
      }
      target.addProperty("fieldDiffCount", rawFieldDiffs.size());
      if (compactDiffs.size() > 0) {
        target.add("fieldDiffs", compactDiffs);
      }
    }

    if (!target.has("diffHint")) {
      int oc = n(ora, "code", -1);
      int gc = n(gau, "code", -1);
      if (oc >= 0 && gc >= 0 && oc != gc) {
        target.addProperty("diffHint", "HTTP 状态码不同(Oracle=" + oc + ", GaussDB=" + gc + ")");
      } else if (rawFieldDiffs.size() > 0) {
        target.addProperty("diffHint", "HTTP 响应存在 " + rawFieldDiffs.size() + " 处字段差异");
      }
    }
  }

  public static void attachRenderedSqlOnError(JsonObject target, JsonObject full) {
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

  public static JsonElement sanitizeSampleCell(JsonElement el) {
    return sanitizeSampleCell(el, MAX_SAMPLE_CELL_CHARS);
  }

  public static JsonElement sanitizeSampleCell(JsonElement el, int maxChars) {
    if (el == null || el.isJsonNull()) {
      return JsonNull.INSTANCE;
    }
    int cap = Math.max(16, maxChars);
    if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
      String v = el.getAsString();
      if (v.length() > cap) {
        return new JsonPrimitive(truncateText(v, cap));
      }
      return el.deepCopy();
    }
    if (el.isJsonObject() || el.isJsonArray()) {
      String serialized = McpBudgetGuard.G_MCP.toJson(el);
      if (serialized.length() > cap) {
        return new JsonPrimitive(truncateText(serialized, cap));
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

  private static JsonObject safeAlign(
      JsonObject ora, JsonObject gau, String keys, ResultComparator.CompareOptions opts) {
    try {
      return COMPARATOR.align(ora, gau, keys, opts);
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
