package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.dbmigration.tester.engine.SqlClassifier;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class McpMetadataInspector {

  private static final int MAX_META_TABLES = 5;
  private static final int COMMON_COL_INLINE_LIMIT = 60;

  private static final Pattern TABLE_REF_PATTERN =
      Pattern.compile("(?i)\\b(?:FROM|JOIN|UPDATE|INTO)\\s+([a-zA-Z_][\\w$]*(?:\\.[a-zA-Z_][\\w$]*)?)");
  private static final Pattern SAFE_TABLE_PATTERN =
      Pattern.compile("^[a-zA-Z_][\\w$]*(?:\\.[a-zA-Z_][\\w$]*)?$");
  private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("\\b([a-zA-Z_][\\w$]*)\\b");

  private final JdbcConnectionManager jdbcConnectionManager;

  public McpMetadataInspector(JdbcConnectionManager jdbcConnectionManager) {
    this.jdbcConnectionManager = jdbcConnectionManager;
  }

  public JsonObject handleGetTableMetadata(JsonObject c, JsonObject q) throws Exception {
    String oldScript = s(c, "oldScript");
    String newScript = s(c, "newScript");
    String combinedSql = oldScript + "\n" + newScript;

    List<TablePair> alignedAll = extractAlignedTables(oldScript, newScript);
    Map<String, TablePair> alignedByKey = new LinkedHashMap<String, TablePair>();
    for (TablePair pair : alignedAll) {
      alignedByKey.put(pair.canonicalName, pair);
    }

    List<TablePair> requestedPairs = new ArrayList<TablePair>();
    Set<String> addedKeys = new LinkedHashSet<String>();
    List<String> rawRequested = new ArrayList<String>();
    if (q.has("tables") && q.get("tables").isJsonArray()) {
      for (JsonElement el : arr(q, "tables")) {
        if (el != null && el.isJsonPrimitive()) {
          String t = el.getAsString().trim();
          if (!t.isEmpty()) {
            rawRequested.add(t);
          }
        }
      }
    }
    String singleTable = s(q, "table").trim();
    if (!singleTable.isEmpty()) {
      rawRequested.add(singleTable);
    }

    if (rawRequested.isEmpty()) {
      for (int i = 0; i < alignedAll.size() && i < MAX_META_TABLES; i++) {
        requestedPairs.add(alignedAll.get(i));
      }
    } else {
      for (String tbl : rawRequested) {
        require(SAFE_TABLE_PATTERN.matcher(tbl).matches(), "表名格式非法: " + tbl);
        String key = shortTableKey(tbl);
        TablePair matched = alignedByKey.get(key);
        boolean referenced =
            matched != null
                || Pattern.compile(
                        "(?i)\\b(?:FROM|JOIN|UPDATE|INTO)\\s+(?:[a-zA-Z_][\\w$]*\\.)?"
                            + Pattern.quote(key)
                            + "\\b")
                    .matcher(combinedSql)
                    .find();
        require(referenced, "仅支持查询当前用例关联表: " + tbl);
        if (!addedKeys.add(key)) {
          continue;
        }
        requestedPairs.add(resolveRequestedPair(tbl, key, matched));
      }
    }

    require(!requestedPairs.isEmpty(), "未指定表名且未能从 SQL 自动提取关联表");
    require(requestedPairs.size() <= MAX_META_TABLES, "单次最多查询 " + MAX_META_TABLES + " 张关联表");

    String mode = s(q, "mode").trim().toLowerCase(Locale.ROOT);
    if (mode.isEmpty()) {
      mode = "diff";
    }
    require(
        "diff".equals(mode) || "referenced".equals(mode) || "full".equals(mode),
        "mode 仅支持 diff/referenced/full");

    Set<String> sqlTokens = extractUpperIdentifiers(combinedSql);
    JsonArray tableResults = new JsonArray();
    try (Connection srcCon = jdbcConnectionManager.connect(s(c, "source"));
        Connection tgtCon = jdbcConnectionManager.connect(s(c, "target"))) {
      for (TablePair pair : requestedPairs) {
        TableMeta oraMeta = loadTableMeta(srcCon, pair.sourceSpec);
        TableMeta gauMeta = loadTableMeta(tgtCon, pair.targetSpec);
        JsonObject formatted =
            formatTableMeta(pair.displayName, oraMeta, gauMeta, mode, sqlTokens);
        if (!pair.sourceSpec.equalsIgnoreCase(pair.targetSpec)) {
          formatted.addProperty("sourceTable", pair.sourceSpec);
          formatted.addProperty("targetTable", pair.targetSpec);
        }
        tableResults.add(formatted);
      }
    }

    if (requestedPairs.size() == 1 && !q.has("tables")) {
      JsonObject single = tableResults.get(0).getAsJsonObject();
      single.addProperty("mode", mode);
      return single;
    }
    return jo("mode", mode, "tables", tableResults);
  }

  private static TablePair resolveRequestedPair(String tbl, String key, TablePair matched) {
    if (matched == null) {
      return new TablePair(key, tbl, tbl, tbl);
    }
    if (!tbl.contains(".")) {
      return new TablePair(key, matched.sourceSpec, matched.targetSpec, tbl);
    }
    boolean matchesSrc = tbl.equalsIgnoreCase(matched.sourceSpec);
    boolean matchesTgt = tbl.equalsIgnoreCase(matched.targetSpec);
    if (matchesSrc && !matchesTgt) {
      return new TablePair(key, tbl, matched.targetSpec, matched.displayName);
    }
    if (matchesTgt && !matchesSrc) {
      return new TablePair(key, matched.sourceSpec, tbl, matched.displayName);
    }
    return new TablePair(key, tbl, tbl, tbl);
  }

  public TableMeta loadTableMeta(Connection con, String tableSpec) throws Exception {
    DatabaseMetaData md = con.getMetaData();
    String explicitSchema = null;
    String rawTable = tableSpec;
    int dot = tableSpec.lastIndexOf('.');
    if (dot > 0) {
      explicitSchema = tableSpec.substring(0, dot);
      rawTable = tableSpec.substring(dot + 1);
    }
    String defaultSchema = con.getSchema();
    String schemaToUse =
        (explicitSchema != null && !explicitSchema.isEmpty()) ? explicitSchema : defaultSchema;
    if (schemaToUse != null && !schemaToUse.isEmpty()) {
      schemaToUse =
          md.storesLowerCaseIdentifiers()
              ? schemaToUse.toLowerCase(Locale.ROOT)
              : schemaToUse.toUpperCase(Locale.ROOT);
    }
    String tablePattern =
        md.storesLowerCaseIdentifiers()
            ? rawTable.toLowerCase(Locale.ROOT)
            : rawTable.toUpperCase(Locale.ROOT);

    TableMeta meta = new TableMeta();
    try (ResultSet rs = md.getColumns(null, schemaToUse, tablePattern, null)) {
      while (rs.next() && meta.columns.size() < 200) {
        if (rawTable.equalsIgnoreCase(rs.getString("TABLE_NAME"))
            && (schemaToUse == null
                || schemaToUse.isEmpty()
                || schemaToUse.equalsIgnoreCase(rs.getString("TABLE_SCHEM")))) {
          String colName = rs.getString("COLUMN_NAME");
          String typeName = rs.getString("TYPE_NAME");
          int colSize = rs.getInt("COLUMN_SIZE");
          String remarks = rs.getString("REMARKS");
          meta.columns.put(
              colName.toUpperCase(Locale.ROOT),
              new ColMeta(colName, formatTypeWithSize(typeName, colSize), remarks));
        }
      }
    }
    // Fallback without schema filter if explicit schema had case mismatch and zero columns found
    if (meta.columns.isEmpty() && explicitSchema != null) {
      try (ResultSet rs = md.getColumns(null, null, tablePattern, null)) {
        while (rs.next() && meta.columns.size() < 200) {
          if (rawTable.equalsIgnoreCase(rs.getString("TABLE_NAME"))
              && explicitSchema.equalsIgnoreCase(rs.getString("TABLE_SCHEM"))) {
            String colName = rs.getString("COLUMN_NAME");
            String typeName = rs.getString("TYPE_NAME");
            int colSize = rs.getInt("COLUMN_SIZE");
            String remarks = rs.getString("REMARKS");
            meta.columns.put(
                colName.toUpperCase(Locale.ROOT),
                new ColMeta(colName, formatTypeWithSize(typeName, colSize), remarks));
          }
        }
      }
    }
    try (ResultSet rs = md.getPrimaryKeys(null, schemaToUse, tablePattern)) {
      while (rs.next()) {
        if (rawTable.equalsIgnoreCase(rs.getString("TABLE_NAME"))
            && (schemaToUse == null
                || schemaToUse.isEmpty()
                || schemaToUse.equalsIgnoreCase(rs.getString("TABLE_SCHEM")))) {
          meta.primaryKeys.add(rs.getString("COLUMN_NAME"));
        }
      }
    }
    return meta;
  }

  public JsonObject formatTableMeta(
      String table, TableMeta ora, TableMeta gau, String mode, Set<String> sqlTokens) {
    if ("full".equals(mode)) {
      return jo(
          "table",
          table,
          "source",
          jo("columns", toColJsonArray(ora.columns.values()), "primaryKey", ora.primaryKeys),
          "target",
          jo("columns", toColJsonArray(gau.columns.values()), "primaryKey", gau.primaryKeys));
    }

    if ("referenced".equals(mode)) {
      JsonArray matchedCols = new JsonArray();
      Set<String> allKeys = new LinkedHashSet<String>(ora.columns.keySet());
      allKeys.addAll(gau.columns.keySet());
      for (String k : allKeys) {
        if (!sqlTokens.contains(k)) {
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
        String comment =
            (oc != null && !oc.comment.isEmpty())
                ? oc.comment
                : (gc != null ? gc.comment : "");
        if (!comment.isEmpty()) {
          row.addProperty("comment", comment);
        }
        matchedCols.add(row);
      }
      return jo(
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
          "referencedColumns",
          matchedCols);
    }

    // Default: "diff" mode — minimal tokens for 128k models
    JsonArray onlyInOracle = new JsonArray();
    JsonArray onlyInGauss = new JsonArray();
    JsonArray typeDiffs = new JsonArray();
    List<String> commonCompact = new ArrayList<String>();
    List<String> commonRefCompact = new ArrayList<String>();

    for (Map.Entry<String, ColMeta> e : ora.columns.entrySet()) {
      String k = e.getKey();
      ColMeta oc = e.getValue();
      ColMeta gc = gau.columns.get(k);
      if (gc == null) {
        onlyInOracle.add(oc.toJson());
      } else if (!oc.type.equalsIgnoreCase(gc.type)) {
        JsonObject diffObj = jo("name", oc.name, "oracleType", oc.type, "gaussType", gc.type);
        if (!oc.comment.isEmpty()) {
          diffObj.addProperty("comment", oc.comment);
        } else if (!gc.comment.isEmpty()) {
          diffObj.addProperty("comment", gc.comment);
        }
        typeDiffs.add(diffObj);
      } else {
        String compactStr = oc.name + ":" + oc.type;
        commonCompact.add(compactStr);
        if (sqlTokens.contains(k)) {
          commonRefCompact.add(compactStr);
        }
      }
    }
    for (Map.Entry<String, ColMeta> e : gau.columns.entrySet()) {
      if (!ora.columns.containsKey(e.getKey())) {
        onlyInGauss.add(e.getValue().toJson());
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
            commonCompact.size());

    if (commonCompact.size() <= COMMON_COL_INLINE_LIMIT) {
      out.add("commonColumns", McpBudgetGuard.G_MCP.toJsonTree(commonCompact));
    } else {
      out.add("referencedCommonColumns", McpBudgetGuard.G_MCP.toJsonTree(commonRefCompact));
      out.addProperty("omittedCommonCols", commonCompact.size() - commonRefCompact.size());
      out.addProperty("note", "宽表已自动折叠未引用相同列；如需全量请传 mode='full'");
    }
    return out;
  }

  /**
   * 分别提取源端与目标端表清单（各自保留显式 Schema），按去 Schema 后的小写表名归并对齐，
   * 消除大小写重复查表及跨库 Schema 错配。
   */
  public static List<TablePair> extractAlignedTables(String oldSql, String newSql) {
    Map<String, String> srcMap = extractTablesByShortName(oldSql);
    Map<String, String> tgtMap = extractTablesByShortName(newSql);
    Set<String> allKeys = new LinkedHashSet<String>(srcMap.keySet());
    allKeys.addAll(tgtMap.keySet());

    List<TablePair> pairs = new ArrayList<TablePair>(allKeys.size());
    for (String key : allKeys) {
      String srcSpec = srcMap.get(key);
      String tgtSpec = tgtMap.get(key);
      String resolvedSrc = srcSpec != null ? srcSpec : key;
      String resolvedTgt = tgtSpec != null ? tgtSpec : key;
      String display;
      if (srcSpec != null && tgtSpec != null) {
        if (srcSpec.equalsIgnoreCase(tgtSpec)) {
          display = srcSpec;
        } else if (!srcSpec.contains(".")) {
          display = srcSpec;
        } else if (!tgtSpec.contains(".")) {
          display = tgtSpec;
        } else {
          display = key;
        }
      } else if (srcSpec != null) {
        display = srcSpec;
      } else {
        display = tgtSpec;
      }
      pairs.add(new TablePair(key, resolvedSrc, resolvedTgt, display));
    }
    return pairs;
  }

  static Map<String, String> extractTablesByShortName(String sql) {
    Map<String, String> map = new LinkedHashMap<String, String>();
    if (sql == null || sql.isEmpty()) {
      return map;
    }
    String stripped = SqlClassifier.stripCommentsAndLiterals(sql);
    Matcher m = TABLE_REF_PATTERN.matcher(stripped);
    while (m.find()) {
      String tbl = m.group(1);
      if (tbl == null || tbl.isEmpty()) {
        continue;
      }
      String key = shortTableKey(tbl);
      if (key.isEmpty()) {
        continue;
      }
      String existing = map.get(key);
      if (existing == null || (!existing.contains(".") && tbl.contains("."))) {
        map.put(key, tbl);
      }
    }
    return map;
  }

  static String shortTableKey(String tableSpec) {
    if (tableSpec == null) {
      return "";
    }
    String t = tableSpec.trim();
    int dot = t.lastIndexOf('.');
    String shortName = dot >= 0 ? t.substring(dot + 1) : t;
    return shortName.toLowerCase(Locale.ROOT);
  }

  public static List<String> extractTables(String oldSql, String newSql) {
    List<TablePair> pairs = extractAlignedTables(oldSql, newSql);
    List<String> out = new ArrayList<String>(pairs.size());
    for (TablePair pair : pairs) {
      out.add(pair.displayName);
    }
    return out;
  }

  public static Set<String> extractUpperIdentifiers(String sql) {
    Set<String> tokens = new LinkedHashSet<String>();
    if (sql == null || sql.isEmpty()) {
      return tokens;
    }
    Matcher m = IDENTIFIER_PATTERN.matcher(sql);
    while (m.find()) {
      tokens.add(m.group(1).toUpperCase(Locale.ROOT));
    }
    return tokens;
  }

  public static String safeSqlKind(String oldSql, String newSql) {
    try {
      String sample = (oldSql != null && !oldSql.trim().isEmpty()) ? oldSql : newSql;
      if (sample == null || sample.trim().isEmpty()) {
        return "";
      }
      String cleaned = sample.replaceAll("<[^>]+>", " ");
      return SqlClassifier.kind(cleaned);
    } catch (Exception e) {
      return "";
    }
  }

  private static String formatTypeWithSize(String typeName, int size) {
    String t = typeName == null ? "" : typeName.trim();
    if (size > 0
        && size < 65535
        && t.toUpperCase(Locale.ROOT).matches(".*(CHAR|VARCHAR|NUMBER|NUMERIC|DECIMAL).*")) {
      return t + "(" + size + ")";
    }
    return t;
  }

  private static List<String> upperList(List<String> in) {
    List<String> out = new ArrayList<String>(in.size());
    for (String x : in) {
      out.add(x == null ? "" : x.toUpperCase(Locale.ROOT));
    }
    return out;
  }

  private static JsonArray toColJsonArray(Iterable<ColMeta> cols) {
    JsonArray arr = new JsonArray();
    for (ColMeta cm : cols) {
      arr.add(cm.toJson());
    }
    return arr;
  }

  public static final class TablePair {
    public final String canonicalName;
    public final String sourceSpec;
    public final String targetSpec;
    public final String displayName;

    public TablePair(
        String canonicalName, String sourceSpec, String targetSpec, String displayName) {
      this.canonicalName = canonicalName;
      this.sourceSpec = sourceSpec;
      this.targetSpec = targetSpec;
      this.displayName = displayName;
    }
  }

  public static final class TableMeta {
    public final Map<String, ColMeta> columns = new LinkedHashMap<String, ColMeta>();
    public final List<String> primaryKeys = new ArrayList<String>();
  }

  public static final class ColMeta {
    public final String name;
    public final String type;
    public final String comment;

    public ColMeta(String name, String type, String comment) {
      this.name = name == null ? "" : name;
      this.type = type == null ? "" : type;
      this.comment = comment == null ? "" : comment.trim();
    }

    public JsonObject toJson() {
      JsonObject o = new JsonObject();
      o.addProperty("name", name);
      o.addProperty("type", type);
      if (!comment.isEmpty()) {
        o.addProperty("comment", comment);
      }
      return o;
    }
  }
}
