package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.jo;

import com.dbmigration.tester.mcp.McpMetadataInspector.ColMeta;
import com.dbmigration.tester.mcp.McpMetadataInspector.ColumnDiffResult;
import com.dbmigration.tester.mcp.McpMetadataInspector.DiffCategory;
import com.dbmigration.tester.mcp.McpMetadataInspector.IndexMeta;
import com.dbmigration.tester.mcp.McpMetadataInspector.TableMeta;
import com.dbmigration.tester.mcp.McpMetadataInspector.TypeCompareResult;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Oracle <-> GaussDB/openGauss 列类型等价性归一化比较与表元数据输出格式化器。
 */
final class ColumnTypeComparator {

  private static final int COMMON_COL_INLINE_LIMIT = 60;
  private static final Pattern NUMBER_TYPE_ARGS_PATTERN =
      Pattern.compile("\\(\\s*(\\d+|\\*)\\s*(?:,\\s*(-?\\d+)\\s*)?\\)");
  private static final Pattern CHAR_TYPE_ARGS_PATTERN =
      Pattern.compile("(?i)\\(\\s*(\\d+)\\s*(CHAR|BYTE)?\\s*\\)");
  private static final Pattern TIMESTAMP_PREC_PATTERN =
      Pattern.compile("(?i)TIMESTAMP\\s*\\(\\s*(\\d+)\\s*\\)");

  private ColumnTypeComparator() {}

  static JsonObject formatTableMeta(
      String table,
      TableMeta ora,
      TableMeta gau,
      String mode,
      Set<String> sqlTokens,
      boolean includeComments,
      boolean onlyIncompatible) {
    Set<String> tokens = sqlTokens == null ? Collections.<String>emptySet() : sqlTokens;

    if ("full".equals(mode)) {
      return jo(
          "table",
          table,
          "source",
          formatSingleSideFull(ora, includeComments),
          "target",
          formatSingleSideFull(gau, includeComments));
    }

    if ("referenced".equals(mode)) {
      JsonArray matchedCols = new JsonArray();
      Set<String> allKeys = new LinkedHashSet<String>(ora.columns.keySet());
      allKeys.addAll(gau.columns.keySet());
      int equivalentTypeCount = 0;
      for (String k : allKeys) {
        if (!tokens.contains(k)) {
          continue;
        }
        ColMeta oc = ora.columns.get(k);
        ColMeta gc = gau.columns.get(k);
        JsonObject row = new JsonObject();
        row.addProperty("name", oc != null ? oc.name : gc.name);
        if (oc != null) {
          row.addProperty("oracleType", oc.type);
        }
        if (gc != null) {
          row.addProperty("gaussType", gc.type);
        }
        if (oc != null && gc != null) {
          ColumnDiffResult diff = compareColumnMeta(oc, gc);
          if (diff.typeCategory == DiffCategory.DIALECT_EQUIVALENT) {
            equivalentTypeCount++;
          }
          if (diff.hasActionableDiff() || (!onlyIncompatible && diff.hasAnyDiff())) {
            row.addProperty("category", diff.primaryCategory());
            row.addProperty("severity", diff.severity);
            if (!diff.reason.isEmpty()) {
              row.addProperty("reason", diff.reason);
            }
            if (diff.nullabilityDiff) {
              row.addProperty("oracleNullable", oc.nullable.booleanValue());
              row.addProperty("gaussNullable", gc.nullable.booleanValue());
            }
            if (diff.defaultDiff) {
              row.addProperty("oracleDefault", oc.defaultValue);
              row.addProperty("gaussDefault", gc.defaultValue);
            }
          }
        }
        if (includeComments) {
          String comment =
              (oc != null && !oc.comment.isEmpty())
                  ? oc.comment
                  : (gc != null ? gc.comment : "");
          if (!comment.isEmpty()) {
            row.addProperty("comment", comment);
          }
        }
        matchedCols.add(row);
      }
      JsonObject out =
          jo(
              "table",
              table,
              "oracleColCount",
              ora.columns.size(),
              "gaussColCount",
              gau.columns.size(),
              "oraclePk",
              ora.primaryKeys,
              "gaussPk",
              gau.primaryKeys,
              "equivalentTypeCount",
              equivalentTypeCount,
              "referencedColumns",
              matchedCols);
      appendSideTableSummary(out, ora, gau);
      return out;
    }

    // Default: "diff" mode — Oracle <-> GaussDB equivalence normalization + minimal tokens for 128k models
    JsonArray onlyInOracle = new JsonArray();
    JsonArray onlyInGauss = new JsonArray();
    JsonArray typeDiffs = new JsonArray();
    List<String> commonCompact = new ArrayList<String>();
    List<String> commonRefCompact = new ArrayList<String>();
    int equivalentTypeCount = 0;

    for (Map.Entry<String, ColMeta> e : ora.columns.entrySet()) {
      String k = e.getKey();
      ColMeta oc = e.getValue();
      ColMeta gc = gau.columns.get(k);
      if (gc == null) {
        onlyInOracle.add(oc.toJson(includeComments));
        continue;
      }

      ColumnDiffResult diff = compareColumnMeta(oc, gc);
      if (diff.typeCategory == DiffCategory.DIALECT_EQUIVALENT) {
        equivalentTypeCount++;
      }

      boolean reportDiff =
          diff.hasActionableDiff() || (!onlyIncompatible && diff.hasAnyDiff());
      if (reportDiff) {
        JsonObject diffObj =
            jo(
                "name",
                oc.name,
                "oracleType",
                oc.type,
                "gaussType",
                gc.type,
                "category",
                diff.primaryCategory(),
                "severity",
                diff.severity);
        if (!diff.reason.isEmpty()) {
          diffObj.addProperty("reason", diff.reason);
        }
        if (diff.nullabilityDiff) {
          diffObj.addProperty("oracleNullable", oc.nullable.booleanValue());
          diffObj.addProperty("gaussNullable", gc.nullable.booleanValue());
        }
        if (diff.defaultDiff) {
          diffObj.addProperty("oracleDefault", oc.defaultValue);
          diffObj.addProperty("gaussDefault", gc.defaultValue);
        }
        if (includeComments) {
          if (!oc.comment.isEmpty()) {
            diffObj.addProperty("comment", oc.comment);
          } else if (!gc.comment.isEmpty()) {
            diffObj.addProperty("comment", gc.comment);
          }
        }
        typeDiffs.add(diffObj);
      } else {
        String compactStr = oc.name + ":" + oc.type;
        commonCompact.add(compactStr);
        if (tokens.contains(k)) {
          commonRefCompact.add(compactStr);
        }
      }
    }
    for (Map.Entry<String, ColMeta> e : gau.columns.entrySet()) {
      if (!ora.columns.containsKey(e.getKey())) {
        onlyInGauss.add(e.getValue().toJson(includeComments));
      }
    }

    JsonObject out =
        jo(
            "table",
            table,
            "oracleColCount",
            ora.columns.size(),
            "gaussColCount",
            gau.columns.size(),
            "oraclePk",
            ora.primaryKeys,
            "gaussPk",
            gau.primaryKeys,
            "primaryKeyDiff",
            !upperList(ora.primaryKeys).equals(upperList(gau.primaryKeys)),
            "onlyInOracle",
            onlyInOracle,
            "onlyInGauss",
            onlyInGauss,
            "typeDiffs",
            typeDiffs,
            "commonColCount",
            commonCompact.size(),
            "equivalentTypeCount",
            equivalentTypeCount);

    if (commonCompact.size() <= COMMON_COL_INLINE_LIMIT) {
      out.add("commonColumns", McpBudgetGuard.G_MCP.toJsonTree(commonCompact));
    } else {
      out.add("referencedCommonColumns", McpBudgetGuard.G_MCP.toJsonTree(commonRefCompact));
      out.addProperty("omittedCommonCols", commonCompact.size() - commonRefCompact.size());
      out.addProperty("note", "宽表已自动折叠未引用相同列；如需全量请传 mode='full'");
    }
    appendSideTableSummary(out, ora, gau);
    return out;
  }

  private static JsonObject formatSingleSideFull(TableMeta meta, boolean includeComments) {
    JsonObject side =
        jo(
            "columns",
            toColJsonArray(meta.columns.values(), includeComments),
            "primaryKey",
            meta.primaryKeys);
    if (!meta.tableType.isEmpty()) {
      side.addProperty("tableType", meta.tableType);
    }
    if (meta.estimatedRows != null) {
      side.addProperty("estimatedRows", meta.estimatedRows.longValue());
    }
    if (includeComments && !meta.tableComment.isEmpty()) {
      side.addProperty("tableComment", meta.tableComment);
    }
    if (!meta.indexes.isEmpty()) {
      JsonArray idxArr = new JsonArray();
      for (IndexMeta idx : meta.indexes) {
        idxArr.add(idx.toJson());
      }
      side.add("indexes", idxArr);
    }
    if (meta.isColumnsTruncated()) {
      side.addProperty("columnsTruncated", true);
      side.addProperty("totalColumns", meta.effectiveTotalColumns());
    }
    if (meta.resolvedFromSynonym) {
      side.addProperty("resolvedFromSynonym", true);
      if (!meta.synonymTarget.isEmpty()) {
        side.addProperty("synonymTarget", meta.synonymTarget);
      }
      if (!meta.dbLink.isEmpty()) {
        side.addProperty("dbLink", meta.dbLink);
      }
    }
    if (meta.notFound) {
      side.addProperty("notFound", true);
    }
    return side;
  }

  private static void appendSideTableSummary(JsonObject out, TableMeta ora, TableMeta gau) {
    boolean oraTrunc = ora.isColumnsTruncated();
    boolean gauTrunc = gau.isColumnsTruncated();
    if (oraTrunc || gauTrunc) {
      out.addProperty("columnsTruncated", true);
      out.addProperty(
          "totalColumns", Math.max(ora.effectiveTotalColumns(), gau.effectiveTotalColumns()));
      if (oraTrunc) {
        out.addProperty("oracleTotalColumns", ora.effectiveTotalColumns());
      }
      if (gauTrunc) {
        out.addProperty("gaussTotalColumns", gau.effectiveTotalColumns());
      }
    }
    if (!ora.tableType.isEmpty()) {
      out.addProperty("oracleTableType", ora.tableType);
    }
    if (!gau.tableType.isEmpty()) {
      out.addProperty("gaussTableType", gau.tableType);
    }
    if (ora.estimatedRows != null) {
      out.addProperty("oracleEstimatedRows", ora.estimatedRows.longValue());
    }
    if (gau.estimatedRows != null) {
      out.addProperty("gaussEstimatedRows", gau.estimatedRows.longValue());
    }
    if (!ora.indexes.isEmpty()) {
      out.add("oracleIndexes", toCompactIndexArray(ora.indexes));
    }
    if (!gau.indexes.isEmpty()) {
      out.add("gaussIndexes", toCompactIndexArray(gau.indexes));
    }
    if (ora.resolvedFromSynonym) {
      out.addProperty("oracleResolvedFromSynonym", true);
      if (!ora.synonymTarget.isEmpty()) {
        out.addProperty("oracleSynonymTarget", ora.synonymTarget);
      }
      if (!ora.dbLink.isEmpty()) {
        out.addProperty("oracleDbLink", ora.dbLink);
      }
    }
    if (gau.resolvedFromSynonym) {
      out.addProperty("gaussResolvedFromSynonym", true);
      if (!gau.synonymTarget.isEmpty()) {
        out.addProperty("gaussSynonymTarget", gau.synonymTarget);
      }
    }
    if (ora.notFound) {
      out.addProperty("oracleNotFound", true);
    }
    if (gau.notFound) {
      out.addProperty("gaussNotFound", true);
    }
  }

  private static JsonArray toCompactIndexArray(List<IndexMeta> indexes) {
    JsonArray arr = new JsonArray();
    for (IndexMeta idx : indexes) {
      arr.add(idx.toCompactString());
    }
    return arr;
  }

  private static List<String> upperList(List<String> in) {
    List<String> out = new ArrayList<String>(in.size());
    for (String x : in) {
      out.add(x == null ? "" : x.toUpperCase(Locale.ROOT));
    }
    return out;
  }

  private static JsonArray toColJsonArray(Iterable<ColMeta> cols, boolean includeComments) {
    JsonArray arr = new JsonArray();
    for (ColMeta cm : cols) {
      arr.add(cm.toJson(includeComments));
    }
    return arr;
  }

  // ==================== Oracle <-> GaussDB Type Equivalence Normalizer ====================

  static ColumnDiffResult compareColumnMeta(ColMeta ora, ColMeta gau) {
    TypeCompareResult typeRes = compareColumnTypes(ora, gau);
    boolean nullDiff =
        ora.nullable != null && gau.nullable != null && !ora.nullable.equals(gau.nullable);
    boolean defDiff = isDefaultValueDifferent(ora.defaultValue, gau.defaultValue);

    String severity = typeRes.severity;
    StringBuilder reason = new StringBuilder();
    if (!typeRes.reason.isEmpty()) {
      reason.append(typeRes.reason);
    }
    if (nullDiff) {
      if (reason.length() > 0) {
        reason.append("; ");
      }
      reason.append(
          Boolean.FALSE.equals(gau.nullable)
              ? "可空性收紧(Oracle可空->GaussDB非空)"
              : "可空性放宽(Oracle非空->GaussDB可空)");
      severity = maxSeverity(severity, "warning");
    }
    if (defDiff) {
      if (reason.length() > 0) {
        reason.append("; ");
      }
      reason.append("默认值定义不一致");
      severity = maxSeverity(severity, "warning");
    }

    return new ColumnDiffResult(
        typeRes.category, nullDiff, defDiff, severity, reason.toString());
  }

  private static String maxSeverity(String a, String b) {
    return severityRank(a) >= severityRank(b) ? a : b;
  }

  private static int severityRank(String s) {
    if ("high".equals(s)) {
      return 3;
    }
    if ("warning".equals(s)) {
      return 2;
    }
    if ("info".equals(s)) {
      return 1;
    }
    return 0;
  }

  private static boolean isDefaultValueDifferent(String oraDef, String gauDef) {
    String a = normalizeDefaultForCompare(oraDef);
    String b = normalizeDefaultForCompare(gauDef);
    return !a.equals(b);
  }

  private static String normalizeDefaultForCompare(String raw) {
    if (raw == null) {
      return "";
    }
    String s = raw.trim();
    if (s.isEmpty()) {
      return "";
    }
    // Strip PG type cast suffix e.g. '0'::character varying, 0::numeric, NULL::text
    s = s.replaceAll("(?i)::[a-z_][\\w\\s()]*$", "").trim();
    while (s.length() >= 2 && s.charAt(0) == '(' && s.charAt(s.length() - 1) == ')') {
      String inner = s.substring(1, s.length() - 1).trim();
      if (hasBalancedParens(inner)) {
        s = inner;
      } else {
        break;
      }
    }
    String lower = s.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    if ("null".equals(lower)) {
      return "";
    }
    if ("sysdate".equals(lower)
        || "systimestamp".equals(lower)
        || "current_timestamp".equals(lower)
        || "now()".equals(lower)
        || "current_date".equals(lower)) {
      return "__NOW__";
    }
    return lower;
  }

  private static boolean hasBalancedParens(String s) {
    int depth = 0;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth--;
        if (depth < 0) {
          return false;
        }
      }
    }
    return depth == 0;
  }

  static TypeCompareResult compareColumnTypes(ColMeta oraCol, ColMeta gauCol) {
    String oraRaw = oraCol.type == null ? "" : oraCol.type.trim();
    String gauRaw = gauCol.type == null ? "" : gauCol.type.trim();
    if (oraRaw.equalsIgnoreCase(gauRaw)) {
      return new TypeCompareResult(DiffCategory.EXACT, "none", "");
    }

    ParsedType ora = parseType(oraRaw, oraCol.charUsed);
    ParsedType gau = parseType(gauRaw, gauCol.charUsed);

    // 1. Variable-length string family
    if (ora.family == TypeFamily.STRING_VAR && gau.family == TypeFamily.STRING_VAR) {
      if (ora.length != null && gau.length != null) {
        if (gau.length.intValue() < ora.length.intValue()) {
          return new TypeCompareResult(
              DiffCategory.PRECISION_SHRINK,
              "warning",
              "字符串长度变小(" + ora.length + "->" + gau.length + ")");
        }
        // Oracle CHAR semantics vs target BYTE semantics / GaussDB A-mode varchar2 byte semantics
        boolean targetByteSemantics =
            gau.byteSemantics || (gau.rawUpper.startsWith("VARCHAR2") && !gau.charSemantics);
        if (ora.charSemantics
            && targetByteSemantics
            && gau.length.intValue() < ora.length.intValue() * 3) {
          return new TypeCompareResult(
              DiffCategory.PRECISION_SHRINK,
              "warning",
              "Oracle CHAR 语义遇字节长度(" + gauRaw + ")可能发生多字节字符截断");
        }
      }
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价字符串类型");
    }

    // VARCHAR2 -> TEXT/CLOB is safe widening
    if (ora.family == TypeFamily.STRING_VAR && gau.family == TypeFamily.TEXT_CLOB) {
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "变长串平滑扩宽为文本类型");
    }
    // CLOB -> VARCHAR(n) is precision shrink
    if (ora.family == TypeFamily.TEXT_CLOB && gau.family == TypeFamily.STRING_VAR) {
      return new TypeCompareResult(DiffCategory.PRECISION_SHRINK, "warning", "CLOB 缩窄为有界字符串");
    }

    // 2. Fixed-length string family (CHAR/NCHAR <-> bpchar/character)
    if (ora.family == TypeFamily.STRING_FIXED && gau.family == TypeFamily.STRING_FIXED) {
      if (ora.length != null && gau.length != null) {
        if (gau.length.intValue() < ora.length.intValue()) {
          return new TypeCompareResult(
              DiffCategory.PRECISION_SHRINK,
              "warning",
              "定长字符长度变小(" + ora.length + "->" + gau.length + ")");
        }
        if (ora.charSemantics
            && gau.byteSemantics
            && gau.length.intValue() < ora.length.intValue() * 3) {
          return new TypeCompareResult(
              DiffCategory.PRECISION_SHRINK,
              "warning",
              "Oracle CHAR 语义遇字节定长可能截断多字节字符");
        }
      }
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价定长字符类型");
    }

    // 3. CLOB / TEXT family
    if (ora.family == TypeFamily.TEXT_CLOB && gau.family == TypeFamily.TEXT_CLOB) {
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价大文本类型");
    }

    // 4. BLOB / BYTEA / RAW family
    if (ora.family == TypeFamily.BINARY_BLOB && gau.family == TypeFamily.BINARY_BLOB) {
      if (ora.length != null
          && gau.length != null
          && gau.length.intValue() < ora.length.intValue()) {
        return new TypeCompareResult(
            DiffCategory.PRECISION_SHRINK,
            "warning",
            "二进制长度变小(" + ora.length + "->" + gau.length + ")");
      }
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价二进制类型");
    }

    // 5. Numeric family (NUMBER / NUMERIC / DECIMAL / INTEGER / BIGINT / SMALLINT)
    if (ora.family == TypeFamily.NUMERIC && gau.family == TypeFamily.NUMERIC) {
      return compareNumericTypes(ora, gau);
    }

    // 6. Floating point family
    if (ora.family == TypeFamily.FLOAT && gau.family == TypeFamily.FLOAT) {
      if (ora.floatBits > gau.floatBits) {
        return new TypeCompareResult(DiffCategory.PRECISION_SHRINK, "warning", "浮点精度变小");
      }
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价浮点类型");
    }
    // Oracle FLOAT(126)/FLOAT <-> GaussDB numeric is safe numeric representation
    if (ora.family == TypeFamily.FLOAT
        && gau.family == TypeFamily.NUMERIC
        && gau.unboundedNumeric) {
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "浮点映射为无界数值");
    }

    // 7. DATE family (Oracle DATE <-> GaussDB date or timestamp(0) without time zone)
    if (ora.family == TypeFamily.DATE && gau.family == TypeFamily.DATE) {
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价日期类型");
    }
    if (ora.family == TypeFamily.DATE
        && gau.family == TypeFamily.TIMESTAMP
        && (gau.timestampPrecision == null || gau.timestampPrecision.intValue() == 0)) {
      return new TypeCompareResult(
          DiffCategory.DIALECT_EQUIVALENT, "info", "Oracle DATE 与 timestamp(0) 等价");
    }

    // 8. TIMESTAMP family (without time zone)
    if (ora.family == TypeFamily.TIMESTAMP && gau.family == TypeFamily.TIMESTAMP) {
      int oraP = ora.timestampPrecision != null ? ora.timestampPrecision.intValue() : 6;
      int gauP = gau.timestampPrecision != null ? gau.timestampPrecision.intValue() : 6;
      if (oraP == gauP) {
        return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价时间戳类型");
      }
      if (gauP < oraP) {
        return new TypeCompareResult(
            DiffCategory.PRECISION_SHRINK,
            "warning",
            "TIMESTAMP 小数秒精度变小(" + oraP + "->" + gauP + ")");
      }
      return new TypeCompareResult(
          DiffCategory.DIALECT_EQUIVALENT,
          "info",
          "TIMESTAMP 小数秒精度安全扩宽(" + oraP + "->" + gauP + ")");
    }

    // 9. TIMESTAMP WITH TIME ZONE family
    if (ora.family == TypeFamily.TIMESTAMP_TZ && gau.family == TypeFamily.TIMESTAMP_TZ) {
      int oraP = ora.timestampPrecision != null ? ora.timestampPrecision.intValue() : 6;
      int gauP = gau.timestampPrecision != null ? gau.timestampPrecision.intValue() : 6;
      if (oraP == gauP) {
        return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价带时区时间戳");
      }
      if (gauP < oraP) {
        return new TypeCompareResult(
            DiffCategory.PRECISION_SHRINK,
            "warning",
            "TIMESTAMPTZ 精度变小(" + oraP + "->" + gauP + ")");
      }
      return new TypeCompareResult(
          DiffCategory.DIALECT_EQUIVALENT,
          "info",
          "TIMESTAMPTZ 精度安全扩宽(" + oraP + "->" + gauP + ")");
    }

    // 10. BOOLEAN / UUID / JSON / XML
    if (ora.family != TypeFamily.OTHER && ora.family == gau.family) {
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价类型");
    }

    // Cross-family incompatibility
    return new TypeCompareResult(
        DiffCategory.INCOMPATIBLE,
        "high",
        "类型跨大类不兼容(" + oraRaw + " vs " + gauRaw + ")");
  }

  private static TypeCompareResult compareNumericTypes(ParsedType ora, ParsedType gau) {
    if (ora.unboundedNumeric && gau.unboundedNumeric) {
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价无界数值类型");
    }
    if (ora.unboundedNumeric && !gau.unboundedNumeric) {
      if (gau.isIntegerType) {
        return new TypeCompareResult(
            DiffCategory.PRECISION_SHRINK, "warning", "无界 NUMBER 映射为整型可能丢失小数或溢出");
      }
      if (gau.scale != null && gau.scale.intValue() == 0) {
        return new TypeCompareResult(
            DiffCategory.PRECISION_SHRINK, "warning", "无界 NUMBER 映射为定点数可能截断精度");
      }
      return new TypeCompareResult(
          DiffCategory.PRECISION_SHRINK, "warning", "无界 NUMBER 映射为有界数值需复核范围");
    }
    if (!ora.unboundedNumeric && gau.unboundedNumeric) {
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "数值平滑映射为无界 numeric");
    }

    if (ora.isOracleUnboundedInt) {
      int gauScale = gau.scale == null ? 0 : gau.scale.intValue();
      if (gauScale == 0 && gau.precision != null && gau.precision.intValue() >= 10) {
        return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价整型");
      }
      if (gauScale != 0) {
        return new TypeCompareResult(
            DiffCategory.INCOMPATIBLE, "high", "整型与带小数数值标度不一致");
      }
      return new TypeCompareResult(DiffCategory.PRECISION_SHRINK, "warning", "目标整数精度变小");
    }

    int oraScale = ora.scale == null ? 0 : ora.scale.intValue();
    int gauScale = gau.scale == null ? 0 : gau.scale.intValue();

    if (oraScale > 0 && gau.isIntegerType) {
      return new TypeCompareResult(
          DiffCategory.PRECISION_SHRINK,
          "warning",
          "小数类型(" + ora.rawUpper + ")映射为整型将丢失小数位");
    }
    if (oraScale != gauScale) {
      if (gauScale < oraScale) {
        return new TypeCompareResult(
            DiffCategory.PRECISION_SHRINK,
            "warning",
            "小数标度变小(scale " + oraScale + "->" + gauScale + ")");
      }
      if (ora.precision != null && gau.precision != null) {
        int oraIntDigits = ora.precision.intValue() - oraScale;
        int gauIntDigits = gau.precision.intValue() - gauScale;
        if (gauIntDigits >= oraIntDigits) {
          return new TypeCompareResult(
              DiffCategory.PRECISION_WIDEN,
              "warning",
              "小数标度扩宽(scale " + oraScale + "->" + gauScale + "，整数位未缩窄)");
        }
        return new TypeCompareResult(
            DiffCategory.PRECISION_SHRINK,
            "warning",
            "整数位宽变小("
                + oraIntDigits
                + "->"
                + gauIntDigits
                + ")且小数标度变化(scale "
                + oraScale
                + "->"
                + gauScale
                + ")");
      }
      return new TypeCompareResult(
          DiffCategory.PRECISION_WIDEN,
          "warning",
          "小数标度扩宽(scale " + oraScale + "->" + gauScale + ")");
    }

    if (ora.precision != null && gau.precision != null) {
      if (ora.isIntegerType && gau.isIntegerType) {
        if (gau.precision.intValue() < ora.precision.intValue()) {
          return new TypeCompareResult(
              DiffCategory.PRECISION_SHRINK,
              "warning",
              "整型位宽变小(" + ora.rawUpper + "->" + gau.rawUpper + ")");
        }
        return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价整型");
      }
      if (gau.precision.intValue() < ora.precision.intValue()) {
        return new TypeCompareResult(
            DiffCategory.PRECISION_SHRINK,
            "warning",
            "数值精度变小(" + ora.precision + "->" + gau.precision + ")");
      }
      return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价数值类型");
    }

    return new TypeCompareResult(DiffCategory.DIALECT_EQUIVALENT, "info", "方言等价数值类型");
  }

  static ParsedType parseType(String raw, String charUsedHint) {
    String upper = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
    ParsedType pt = new ParsedType(upper);

    if (upper.isEmpty()) {
      pt.family = TypeFamily.OTHER;
      return pt;
    }

    if (upper.startsWith("TIMESTAMP") || upper.equals("TIMESTAMPTZ")) {
      boolean hasTz =
          upper.contains("WITH TIME ZONE")
              || upper.contains("WITH LOCAL TIME ZONE")
              || upper.equals("TIMESTAMPTZ");
      pt.family = hasTz ? TypeFamily.TIMESTAMP_TZ : TypeFamily.TIMESTAMP;
      Matcher m = TIMESTAMP_PREC_PATTERN.matcher(upper);
      if (m.find()) {
        try {
          pt.timestampPrecision = Integer.valueOf(Integer.parseInt(m.group(1)));
        } catch (NumberFormatException ignored) {
        }
      }
      return pt;
    }

    if (upper.equals("DATE")) {
      pt.family = TypeFamily.DATE;
      return pt;
    }

    if (upper.startsWith("VARCHAR2")
        || upper.startsWith("NVARCHAR2")
        || upper.startsWith("NVARCHAR")
        || upper.startsWith("VARCHAR")
        || upper.startsWith("CHARACTER VARYING")) {
      pt.family = TypeFamily.STRING_VAR;
      parseCharArgs(upper, charUsedHint, pt);
      return pt;
    }

    if (upper.equals("CHAR")
        || upper.startsWith("CHAR(")
        || upper.equals("NCHAR")
        || upper.startsWith("NCHAR(")
        || upper.equals("BPCHAR")
        || upper.startsWith("BPCHAR(")
        || upper.equals("CHARACTER")
        || upper.startsWith("CHARACTER(")) {
      pt.family = TypeFamily.STRING_FIXED;
      parseCharArgs(upper, charUsedHint, pt);
      return pt;
    }

    if (upper.equals("CLOB")
        || upper.equals("NCLOB")
        || upper.equals("TEXT")
        || upper.equals("LONG")) {
      pt.family = TypeFamily.TEXT_CLOB;
      return pt;
    }

    if (upper.equals("BLOB")
        || upper.equals("BYTEA")
        || upper.equals("LONG RAW")
        || upper.startsWith("RAW")
        || upper.startsWith("VARBINARY")
        || upper.startsWith("BINARY VARYING")
        || upper.equals("BINARY")
        || upper.startsWith("BINARY(")) {
      pt.family = TypeFamily.BINARY_BLOB;
      Matcher m = CHAR_TYPE_ARGS_PATTERN.matcher(upper);
      if (m.find()) {
        try {
          pt.length = Integer.valueOf(Integer.parseInt(m.group(1)));
        } catch (NumberFormatException ignored) {
        }
      }
      return pt;
    }

    if (upper.equals("BINARY_FLOAT") || upper.equals("REAL") || upper.equals("FLOAT4")) {
      pt.family = TypeFamily.FLOAT;
      pt.floatBits = 32;
      return pt;
    }
    if (upper.equals("BINARY_DOUBLE")
        || upper.equals("DOUBLE PRECISION")
        || upper.equals("DOUBLE")
        || upper.equals("FLOAT8")
        || upper.startsWith("FLOAT")) {
      pt.family = TypeFamily.FLOAT;
      pt.floatBits = 64;
      Matcher m = CHAR_TYPE_ARGS_PATTERN.matcher(upper);
      if (m.find()) {
        try {
          int bits = Integer.parseInt(m.group(1));
          pt.floatBits = bits <= 24 ? 32 : 64;
        } catch (NumberFormatException ignored) {
        }
      }
      return pt;
    }

    if (upper.equals("TINYINT") || upper.equals("INT1")) {
      pt.family = TypeFamily.NUMERIC;
      pt.isIntegerType = true;
      pt.precision = Integer.valueOf(3);
      pt.scale = Integer.valueOf(0);
      return pt;
    }
    if (upper.equals("SMALLINT") || upper.equals("INT2")) {
      pt.family = TypeFamily.NUMERIC;
      pt.isIntegerType = true;
      pt.precision = Integer.valueOf(5);
      pt.scale = Integer.valueOf(0);
      return pt;
    }
    if (upper.equals("INT")
        || upper.equals("INTEGER")
        || upper.equals("INT4")
        || upper.equals("SERIAL")) {
      pt.family = TypeFamily.NUMERIC;
      pt.isIntegerType = true;
      pt.isOracleUnboundedInt = upper.equals("INTEGER");
      pt.precision = Integer.valueOf(10);
      pt.scale = Integer.valueOf(0);
      return pt;
    }
    if (upper.equals("BIGINT") || upper.equals("INT8") || upper.equals("BIGSERIAL")) {
      pt.family = TypeFamily.NUMERIC;
      pt.isIntegerType = true;
      pt.precision = Integer.valueOf(19);
      pt.scale = Integer.valueOf(0);
      return pt;
    }

    if (upper.startsWith("NUMBER")
        || upper.startsWith("NUMERIC")
        || upper.startsWith("DECIMAL")
        || upper.equals("DEC")
        || upper.startsWith("DEC(")) {
      pt.family = TypeFamily.NUMERIC;
      Matcher m = NUMBER_TYPE_ARGS_PATTERN.matcher(upper);
      if (m.find()) {
        String pStr = m.group(1);
        String sStr = m.group(2);
        int sc = 0;
        if (sStr != null && !sStr.isEmpty()) {
          try {
            sc = Integer.parseInt(sStr);
          } catch (NumberFormatException ignored) {
          }
        }
        pt.scale = Integer.valueOf(sc);
        if ("*".equals(pStr)) {
          pt.precision = Integer.valueOf(38);
          if (sc == 0) {
            pt.isOracleUnboundedInt = true;
          }
        } else {
          try {
            pt.precision = Integer.valueOf(Integer.parseInt(pStr));
          } catch (NumberFormatException ignored) {
          }
        }
      } else {
        pt.unboundedNumeric = true;
      }
      return pt;
    }

    if (upper.equals("BOOLEAN") || upper.equals("BOOL")) {
      pt.family = TypeFamily.BOOLEAN;
      return pt;
    }
    if (upper.equals("UUID")) {
      pt.family = TypeFamily.UUID;
      return pt;
    }
    if (upper.equals("JSON") || upper.equals("JSONB")) {
      pt.family = TypeFamily.JSON;
      return pt;
    }
    if (upper.equals("XML") || upper.equals("XMLTYPE")) {
      pt.family = TypeFamily.XML;
      return pt;
    }
    if (upper.startsWith("INTERVAL")) {
      pt.family = TypeFamily.INTERVAL;
      return pt;
    }

    pt.family = TypeFamily.OTHER;
    return pt;
  }

  private static void parseCharArgs(String upper, String charUsedHint, ParsedType pt) {
    Matcher m = CHAR_TYPE_ARGS_PATTERN.matcher(upper);
    if (m.find()) {
      try {
        pt.length = Integer.valueOf(Integer.parseInt(m.group(1)));
      } catch (NumberFormatException ignored) {
      }
      String unit = m.group(2);
      if ("CHAR".equalsIgnoreCase(unit)) {
        pt.charSemantics = true;
      } else if ("BYTE".equalsIgnoreCase(unit)) {
        pt.byteSemantics = true;
      }
    }
    if (!pt.charSemantics && !pt.byteSemantics && charUsedHint != null) {
      if ("C".equalsIgnoreCase(charUsedHint)) {
        pt.charSemantics = true;
      } else if ("B".equalsIgnoreCase(charUsedHint)) {
        pt.byteSemantics = true;
      }
    }
  }

  enum TypeFamily {
    STRING_VAR,
    STRING_FIXED,
    TEXT_CLOB,
    BINARY_BLOB,
    NUMERIC,
    FLOAT,
    DATE,
    TIMESTAMP,
    TIMESTAMP_TZ,
    BOOLEAN,
    UUID,
    JSON,
    XML,
    INTERVAL,
    OTHER
  }

  static final class ParsedType {
    final String rawUpper;
    TypeFamily family = TypeFamily.OTHER;
    Integer length;
    Integer precision;
    Integer scale;
    Integer timestampPrecision;
    boolean charSemantics;
    boolean byteSemantics;
    boolean isIntegerType;
    boolean isOracleUnboundedInt;
    boolean unboundedNumeric;
    int floatBits = 64;

    ParsedType(String rawUpper) {
      this.rawUpper = rawUpper;
    }
  }
}
