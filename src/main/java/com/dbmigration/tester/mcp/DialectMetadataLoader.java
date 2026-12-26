package com.dbmigration.tester.mcp;

import com.dbmigration.tester.mcp.McpMetadataInspector.ColMeta;
import com.dbmigration.tester.mcp.McpMetadataInspector.IndexMeta;
import com.dbmigration.tester.mcp.McpMetadataInspector.TableMeta;
import com.dbmigration.tester.mcp.SqlTableExtractor.TableRequest;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.JdbcExecutionGuard;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 多方言数据字典批量加载器（Oracle / PostgreSQL / openGauss / JDBC 通用回退）、
 * 同义词递归解析、兼容参数探查（绑定 JdbcExecutionGuard）与类型格式化辅助。
 */
final class DialectMetadataLoader {

  private static final Logger log = LoggerFactory.getLogger(DialectMetadataLoader.class);

  static final int MAX_META_COLUMNS = 200;
  private static final int MAX_META_INDEXES = 15;
  private static final int MAX_DEFAULT_LEN = 80;
  private static final int DICT_QUERY_TIMEOUT_SEC = 15;
  private static final int DICT_FETCH_SIZE = 200;
  private static final int MAX_SYNONYM_DEPTH = 2;

  static final ThreadLocal<SideCancelContext> ACTIVE_CANCEL_CTX =
      new ThreadLocal<SideCancelContext>();

  private DialectMetadataLoader() {}

  // ==================== Compatibility Parameters Queries ====================

  static boolean isGuardCancelled(JdbcExecutionGuard guard) {
    return (guard != null && guard.isCancelled()) || Thread.currentThread().isInterrupted();
  }

  private static void checkCompatGuardCancelled(Connection con, JdbcExecutionGuard guard)
      throws InterruptedException {
    if (isGuardCancelled(guard)) {
      if (con != null) {
        JdbcConnectionManager.markPoisoned(con);
      }
      throw new InterruptedException("兼容参数探查已取消");
    }
  }

  private static void applyCompatStatementOptions(PreparedStatement ps, JdbcExecutionGuard guard) {
    if (guard != null) {
      guard.bindStatement(ps);
    }
    applyDictStatementOptions(ps);
  }

  private static void clearCompatStatement(PreparedStatement ps, JdbcExecutionGuard guard) {
    clearActiveStatement(ps);
    if (guard != null) {
      guard.clearStatement(ps);
    }
  }

  static void queryOracleCompatParams(
      Connection con, JsonObject params, JsonArray hints, JsonObject out, JdbcExecutionGuard guard)
      throws InterruptedException {
    Map<String, String> values = new LinkedHashMap<String, String>();
    checkCompatGuardCancelled(con, guard);

    // 1. Database-level NLS parameters (for NLS_CHARACTERSET and fallback values)
    String dbSql =
        "SELECT PARAMETER, VALUE FROM NLS_DATABASE_PARAMETERS "
            + "WHERE PARAMETER IN ('NLS_CHARACTERSET', 'NLS_NCHAR_CHARACTERSET', "
            + "'NLS_LENGTH_SEMANTICS', 'NLS_DATE_FORMAT')";
    try (PreparedStatement ps = con.prepareStatement(dbSql)) {
      applyCompatStatementOptions(ps, guard);
      try {
        checkCompatGuardCancelled(con, guard);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String k = rs.getString(1);
            String v = rs.getString(2);
            if (k != null && v != null) {
              values.put(k.trim(), v.trim());
            }
          }
        }
      } finally {
        clearCompatStatement(ps, guard);
      }
    } catch (InterruptedException ie) {
      throw ie;
    } catch (Exception e) {
      checkCompatGuardCancelled(con, guard);
      log.debug("Oracle NLS_DATABASE_PARAMETERS query skipped: {}", e.getMessage());
    }

    checkCompatGuardCancelled(con, guard);

    // 2. Session-level NLS parameters override database defaults
    String sessSql =
        "SELECT PARAMETER, VALUE FROM NLS_SESSION_PARAMETERS "
            + "WHERE PARAMETER IN ('NLS_DATE_FORMAT', 'NLS_TIMESTAMP_FORMAT', "
            + "'NLS_LENGTH_SEMANTICS', 'NLS_SORT', 'NLS_COMP')";
    try (PreparedStatement ps = con.prepareStatement(sessSql)) {
      applyCompatStatementOptions(ps, guard);
      try {
        checkCompatGuardCancelled(con, guard);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String k = rs.getString(1);
            String v = rs.getString(2);
            if (k != null && v != null) {
              values.put(k.trim(), v.trim());
            }
          }
        }
      } finally {
        clearCompatStatement(ps, guard);
      }
    } catch (InterruptedException ie) {
      throw ie;
    } catch (Exception e) {
      checkCompatGuardCancelled(con, guard);
      log.debug("Oracle NLS_SESSION_PARAMETERS query skipped: {}", e.getMessage());
    }

    checkCompatGuardCancelled(con, guard);

    // 3. Current schema via SYS_CONTEXT
    try (PreparedStatement ps =
        con.prepareStatement("SELECT SYS_CONTEXT('USERENV','CURRENT_SCHEMA') FROM DUAL")) {
      applyCompatStatementOptions(ps, guard);
      try {
        checkCompatGuardCancelled(con, guard);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            String cs = rs.getString(1);
            if (cs != null && !cs.trim().isEmpty()) {
              out.addProperty("currentSchema", cs.trim());
            }
          }
        }
      } finally {
        clearCompatStatement(ps, guard);
      }
    } catch (InterruptedException ie) {
      throw ie;
    } catch (Exception e) {
      checkCompatGuardCancelled(con, guard);
    }

    for (Map.Entry<String, String> e : values.entrySet()) {
      params.addProperty(e.getKey(), e.getValue());
    }
    if ("CHAR".equalsIgnoreCase(values.get("NLS_LENGTH_SEMANTICS"))) {
      hints.add("Oracle 会话/库级 NLS_LENGTH_SEMANTICS=CHAR，迁移至 GaussDB 需关注多字节字符长度截断风险");
    }
  }

  static void queryPostgresOrGaussCompatParams(
      Connection con, JsonObject params, JsonArray hints, JsonObject out, JdbcExecutionGuard guard)
      throws InterruptedException {
    Map<String, String> values = new LinkedHashMap<String, String>();
    checkCompatGuardCancelled(con, guard);

    String settingsSql =
        "SELECT name, setting FROM pg_catalog.pg_settings "
            + "WHERE name IN ('sql_compatibility', 'behavior_compat_options', 'search_path', "
            + "'standard_conforming_strings', 'DateStyle', 'TimeZone', 'server_encoding')";
    try (PreparedStatement ps = con.prepareStatement(settingsSql)) {
      applyCompatStatementOptions(ps, guard);
      try {
        checkCompatGuardCancelled(con, guard);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String k = rs.getString(1);
            String v = rs.getString(2);
            if (k != null && v != null) {
              values.put(k.trim(), v.trim());
            }
          }
        }
      } finally {
        clearCompatStatement(ps, guard);
      }
    } catch (InterruptedException ie) {
      throw ie;
    } catch (Exception e) {
      checkCompatGuardCancelled(con, guard);
      log.debug("PG/Gauss pg_settings query skipped: {}", e.getMessage());
    }

    checkCompatGuardCancelled(con, guard);

    try (PreparedStatement ps =
        con.prepareStatement(
            "SELECT current_schema(), array_to_string(current_schemas(false), ',')")) {
      applyCompatStatementOptions(ps, guard);
      try {
        checkCompatGuardCancelled(con, guard);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            String cs = rs.getString(1);
            String sp = rs.getString(2);
            if (cs != null && !cs.trim().isEmpty()) {
              out.addProperty("currentSchema", cs.trim());
            }
            if (sp != null && !sp.trim().isEmpty()) {
              out.addProperty("resolvedSearchPath", sp.trim());
            }
          }
        }
      } finally {
        clearCompatStatement(ps, guard);
      }
    } catch (InterruptedException ie) {
      throw ie;
    } catch (Exception e) {
      checkCompatGuardCancelled(con, guard);
    }

    for (Map.Entry<String, String> e : values.entrySet()) {
      params.addProperty(e.getKey(), e.getValue());
    }
    String compat = values.get("sql_compatibility");
    if (compat != null && !compat.isEmpty()) {
      out.addProperty("dialect", "gaussdb");
      if (!"A".equalsIgnoreCase(compat) && !"ORA".equalsIgnoreCase(compat)) {
        hints.add("GaussDB/openGauss sql_compatibility=" + compat + "（非 A/Oracle 兼容模式），空串/DATE/函数语义可能存在差异");
      }
    }
    if ("off".equalsIgnoreCase(values.get("standard_conforming_strings"))) {
      hints.add("standard_conforming_strings=off，反斜杠转义行为不同于标准 SQL");
    }
  }

  // ==================== Oracle Batch Dictionary Loader ====================

  static Map<String, TableMeta> batchLoadOracle(
      Connection con,
      String explicitSchema,
      boolean schemaQuoted,
      String defaultSchemaLower,
      List<TableRequest> group,
      int synonymDepth,
      boolean includeComments)
      throws Exception {
    Map<String, TableMeta> out = new LinkedHashMap<String, TableMeta>();
    if (group.isEmpty()) {
      return out;
    }

    String ownerParam = null;
    if (explicitSchema != null && !explicitSchema.isEmpty()) {
      ownerParam = schemaQuoted ? explicitSchema : explicitSchema.toUpperCase(Locale.ROOT);
    } else if (defaultSchemaLower != null && !defaultSchemaLower.isEmpty()) {
      ownerParam = defaultSchemaLower.toUpperCase(Locale.ROOT);
    }
    boolean hasOwnerParam = ownerParam != null && !ownerParam.isEmpty();
    String ownerExpr = hasOwnerParam ? "?" : "SYS_CONTEXT('USERENV','CURRENT_SCHEMA')";
    String placeholders = buildPlaceholders(group.size());

    Map<String, List<TableRequest>> reqsByExactOraName =
        new LinkedHashMap<String, List<TableRequest>>();
    Map<String, List<TableRequest>> reqsByLowerOraName =
        new LinkedHashMap<String, List<TableRequest>>();
    List<String> queryTableNames = new ArrayList<String>(group.size());
    for (TableRequest req : group) {
      String oraName = req.tableQuoted ? req.rawTable : req.rawTable.toUpperCase(Locale.ROOT);
      queryTableNames.add(oraName);
      addToMultiMap(reqsByExactOraName, oraName, req);
      if (!req.tableQuoted) {
        addToMultiMap(reqsByLowerOraName, oraName.toLowerCase(Locale.ROOT), req);
      }
    }

    // Query #1: Never SELECT LONG column c.DATA_DEFAULT in the main query (preserves ojdbc8 fetchSize=200 prefetch).
    // When includeComments=false, skip ALL_COL_COMMENTS / ALL_TAB_COMMENTS while still accurately resolving
    // TABLE / VIEW / MATERIALIZED VIEW via a single lightweight filtered ALL_OBJECTS subquery.
    String colSql;
    if (includeComments) {
      colSql =
          "SELECT c.TABLE_NAME, c.COLUMN_NAME, c.DATA_TYPE, c.DATA_LENGTH, c.CHAR_LENGTH, "
              + "c.DATA_PRECISION, c.DATA_SCALE, cc.COMMENTS, "
              + "c.NULLABLE, c.CHAR_USED, t.NUM_ROWS, "
              + "CASE WHEN mv.MVIEW_NAME IS NOT NULL THEN 'MATERIALIZED VIEW' ELSE tc.TABLE_TYPE END AS TABLE_TYPE, "
              + "tc.COMMENTS AS TABLE_COMMENTS, "
              + "c.DEFAULT_LENGTH "
              + "FROM ALL_TAB_COLUMNS c "
              + "LEFT JOIN ALL_COL_COMMENTS cc "
              + "ON cc.OWNER = c.OWNER AND cc.TABLE_NAME = c.TABLE_NAME AND cc.COLUMN_NAME = c.COLUMN_NAME "
              + "LEFT JOIN ALL_TABLES t "
              + "ON t.OWNER = c.OWNER AND t.TABLE_NAME = c.TABLE_NAME "
              + "LEFT JOIN ALL_TAB_COMMENTS tc "
              + "ON tc.OWNER = c.OWNER AND tc.TABLE_NAME = c.TABLE_NAME "
              + "LEFT JOIN ALL_MVIEWS mv "
              + "ON mv.OWNER = c.OWNER AND mv.MVIEW_NAME = c.TABLE_NAME "
              + "WHERE c.OWNER = "
              + ownerExpr
              + " AND c.TABLE_NAME IN ("
              + placeholders
              + ") "
              + "ORDER BY c.TABLE_NAME, c.COLUMN_ID";
    } else {
      colSql =
          "SELECT c.TABLE_NAME, c.COLUMN_NAME, c.DATA_TYPE, c.DATA_LENGTH, c.CHAR_LENGTH, "
              + "c.DATA_PRECISION, c.DATA_SCALE, NULL AS COMMENTS, "
              + "c.NULLABLE, c.CHAR_USED, t.NUM_ROWS, "
              + "CASE WHEN o.OBJ_TYPE IS NOT NULL THEN o.OBJ_TYPE "
              + "WHEN t.TABLE_NAME IS NOT NULL THEN 'TABLE' ELSE NULL END AS TABLE_TYPE, "
              + "NULL AS TABLE_COMMENTS, "
              + "c.DEFAULT_LENGTH "
              + "FROM ALL_TAB_COLUMNS c "
              + "LEFT JOIN ALL_TABLES t "
              + "ON t.OWNER = c.OWNER AND t.TABLE_NAME = c.TABLE_NAME "
              + "LEFT JOIN ("
              + "SELECT OWNER, OBJECT_NAME, "
              + "CASE WHEN MAX(CASE WHEN OBJECT_TYPE = 'MATERIALIZED VIEW' THEN 1 ELSE 0 END) = 1 "
              + "THEN 'MATERIALIZED VIEW' ELSE MAX(OBJECT_TYPE) END AS OBJ_TYPE "
              + "FROM ALL_OBJECTS "
              + "WHERE OWNER = "
              + ownerExpr
              + " AND OBJECT_NAME IN ("
              + placeholders
              + ") "
              + "AND OBJECT_TYPE IN ('TABLE', 'VIEW', 'MATERIALIZED VIEW') "
              + "GROUP BY OWNER, OBJECT_NAME"
              + ") o "
              + "ON o.OWNER = c.OWNER AND o.OBJECT_NAME = c.TABLE_NAME "
              + "WHERE c.OWNER = "
              + ownerExpr
              + " AND c.TABLE_NAME IN ("
              + placeholders
              + ") "
              + "ORDER BY c.TABLE_NAME, c.COLUMN_ID";
    }

    Map<String, TableMeta> metaByRawTbl = new LinkedHashMap<String, TableMeta>();
    Set<String> tablesWithDefaults = new LinkedHashSet<String>();
    try (PreparedStatement ps = con.prepareStatement(colSql)) {
      applyDictStatementOptions(ps);
      try {
        int idx = 1;
        if (!includeComments) {
          if (hasOwnerParam) {
            ps.setString(idx++, ownerParam);
          }
          for (String tblName : queryTableNames) {
            ps.setString(idx++, tblName);
          }
        }
        if (hasOwnerParam) {
          ps.setString(idx++, ownerParam);
        }
        for (String tblName : queryTableNames) {
          ps.setString(idx++, tblName);
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String tbl = rs.getString(1);
            if (tbl == null || tbl.isEmpty()) {
              continue;
            }
            String colName = rs.getString(2);
            String dataType = rs.getString(3);
            int dataLen = getNullableInt(rs, 4, 0);
            int charLen = getNullableInt(rs, 5, 0);
            Integer precision = getNullableInteger(rs, 6);
            Integer scale = getNullableInteger(rs, 7);
            String remarks = includeComments ? rs.getString(8) : null;
            String nullableFlag = safeGetString(rs, 9);
            String charUsed = safeGetString(rs, 10);
            Long numRows = getNullableLong(rs, 11);
            String tableType = safeGetString(rs, 12);
            String tableComment = includeComments ? safeGetString(rs, 13) : null;
            int defaultLen = getNullableInt(rs, 14, 0);

            if (colName == null || colName.isEmpty()) {
              continue;
            }

            TableMeta meta = metaByRawTbl.get(tbl);
            if (meta == null) {
              meta = new TableMeta();
              meta.commentsLoaded = includeComments;
              if (hasOwnerParam) {
                meta.resolvedSchema = ownerParam;
              }
              metaByRawTbl.put(tbl, meta);
            }
            if (meta.tableType.isEmpty() && tableType != null && !tableType.trim().isEmpty()) {
              meta.tableType = tableType.trim().toUpperCase(Locale.ROOT);
            }
            if (meta.estimatedRows == null && numRows != null && numRows.longValue() >= 0L) {
              meta.estimatedRows = numRows;
            }
            if (meta.tableComment.isEmpty()
                && tableComment != null
                && !tableComment.trim().isEmpty()) {
              meta.tableComment = tableComment.trim();
            }

            meta.totalColumns++;
            if (meta.columns.size() >= MAX_META_COLUMNS) {
              continue;
            }

            if (defaultLen > 0) {
              tablesWithDefaults.add(tbl);
            }

            Boolean nullable = null;
            if (nullableFlag != null && !nullableFlag.trim().isEmpty()) {
              nullable = Boolean.valueOf(!"N".equalsIgnoreCase(nullableFlag.trim()));
            }
            String normalizedCharUsed =
                charUsed == null ? "" : charUsed.trim().toUpperCase(Locale.ROOT);
            String formattedType =
                formatOracleType(dataType, dataLen, charLen, precision, scale, normalizedCharUsed);

            meta.columns.put(
                colName.toUpperCase(Locale.ROOT),
                new ColMeta(colName, formattedType, remarks, nullable, "", normalizedCharUsed));
          }
        }
      } finally {
        clearActiveStatement(ps);
      }
    }

    // Map found tables back to requested TableRequests
    Map<String, TableMeta> foundByLowerTbl = new LinkedHashMap<String, TableMeta>();
    for (Map.Entry<String, TableMeta> e : metaByRawTbl.entrySet()) {
      String rawTbl = e.getKey();
      TableMeta meta = e.getValue();
      foundByLowerTbl.put(rawTbl.toLowerCase(Locale.ROOT), meta);
      List<TableRequest> matchedReqs = reqsByExactOraName.get(rawTbl);
      if (matchedReqs == null) {
        matchedReqs = reqsByLowerOraName.get(rawTbl.toLowerCase(Locale.ROOT));
      }
      if (matchedReqs != null) {
        for (TableRequest req : matchedReqs) {
          out.put(req.lookupKey(), meta);
        }
      }
    }

    // Query #1b: Fetch LONG DATA_DEFAULT ONLY for tables that actually have DEFAULT_LENGTH > 0
    if (!tablesWithDefaults.isEmpty()) {
      List<String> defTables = new ArrayList<String>(tablesWithDefaults);
      String defSql =
          "SELECT TABLE_NAME, COLUMN_NAME, DATA_DEFAULT "
              + "FROM ALL_TAB_COLUMNS "
              + "WHERE OWNER = "
              + ownerExpr
              + " AND TABLE_NAME IN ("
              + buildPlaceholders(defTables.size())
              + ") "
              + "AND DEFAULT_LENGTH IS NOT NULL";
      try (PreparedStatement ps = con.prepareStatement(defSql)) {
        applyDictStatementOptions(ps);
        try {
          int idx = 1;
          if (hasOwnerParam) {
            ps.setString(idx++, ownerParam);
          }
          for (String tblName : defTables) {
            ps.setString(idx++, tblName);
          }
          try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
              String tbl = rs.getString(1);
              String colName = rs.getString(2);
              String dataDefault = safeGetString(rs, 3);
              if (tbl == null || colName == null || dataDefault == null) {
                continue;
              }
              String formattedDefault = normalizeDefaultSnippet(dataDefault);
              if (formattedDefault.isEmpty()) {
                continue;
              }
              TableMeta meta = metaByRawTbl.get(tbl);
              if (meta == null) {
                meta = foundByLowerTbl.get(tbl.toLowerCase(Locale.ROOT));
              }
              if (meta == null) {
                continue;
              }
              String colKey = colName.toUpperCase(Locale.ROOT);
              ColMeta existing = meta.columns.get(colKey);
              if (existing != null) {
                meta.columns.put(
                    colKey,
                    new ColMeta(
                        existing.name,
                        existing.type,
                        existing.comment,
                        existing.nullable,
                        formattedDefault,
                        existing.charUsed));
              }
            }
          }
        } finally {
          clearActiveStatement(ps);
        }
      } catch (Exception e) {
        log.debug("Oracle DATA_DEFAULT supplemental lookup skipped: {}", e.getMessage());
      }
    }

    // Query #2: Primary keys + Indexes in ONE UNION ALL statement
    if (!metaByRawTbl.isEmpty()) {
      List<String> foundNames = new ArrayList<String>(metaByRawTbl.keySet());
      String foundPlaceholders = buildPlaceholders(foundNames.size());
      String pkAndIdxSql =
          "SELECT acc.TABLE_NAME, acc.COLUMN_NAME, 'P' AS ROW_KIND, "
              + "acc.CONSTRAINT_NAME AS OBJ_NAME, 'UNIQUE' AS UNIQUENESS, acc.POSITION AS COL_POS "
              + "FROM ALL_CONSTRAINTS ac "
              + "JOIN ALL_CONS_COLUMNS acc "
              + "ON ac.OWNER = acc.OWNER AND ac.TABLE_NAME = acc.TABLE_NAME AND ac.CONSTRAINT_NAME = acc.CONSTRAINT_NAME "
              + "WHERE ac.OWNER = "
              + ownerExpr
              + " AND acc.OWNER = "
              + ownerExpr
              + " AND ac.CONSTRAINT_TYPE = 'P' "
              + "AND ac.TABLE_NAME IN ("
              + foundPlaceholders
              + ") "
              + "UNION ALL "
              + "SELECT ic.TABLE_NAME, ic.COLUMN_NAME, 'I' AS ROW_KIND, "
              + "i.INDEX_NAME AS OBJ_NAME, i.UNIQUENESS, ic.COLUMN_POSITION AS COL_POS "
              + "FROM ALL_INDEXES i "
              + "JOIN ALL_IND_COLUMNS ic "
              + "ON i.OWNER = ic.INDEX_OWNER AND i.INDEX_NAME = ic.INDEX_NAME "
              + "AND i.TABLE_OWNER = ic.TABLE_OWNER AND i.TABLE_NAME = ic.TABLE_NAME "
              + "WHERE i.TABLE_OWNER = "
              + ownerExpr
              + " AND ic.TABLE_OWNER = "
              + ownerExpr
              + " AND i.TABLE_NAME IN ("
              + foundPlaceholders
              + ") "
              + "ORDER BY 3 DESC, 1, 4, 6";

      Map<TableMeta, Map<String, IndexBuilder>> idxBuilders =
          new LinkedHashMap<TableMeta, Map<String, IndexBuilder>>();

      try (PreparedStatement ps = con.prepareStatement(pkAndIdxSql)) {
        applyDictStatementOptions(ps);
        try {
          int idx = 1;
          if (hasOwnerParam) {
            ps.setString(idx++, ownerParam);
            ps.setString(idx++, ownerParam);
          }
          for (String tblName : foundNames) {
            ps.setString(idx++, tblName);
          }
          if (hasOwnerParam) {
            ps.setString(idx++, ownerParam);
            ps.setString(idx++, ownerParam);
          }
          for (String tblName : foundNames) {
            ps.setString(idx++, tblName);
          }

          try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
              String tbl = rs.getString(1);
              String col = rs.getString(2);
              if (tbl == null || col == null) {
                continue;
              }
              String rowKind = safeGetString(rs, 3);
              String objName = safeGetString(rs, 4);
              String uniqueness = safeGetString(rs, 5);

              TableMeta meta = metaByRawTbl.get(tbl);
              if (meta == null) {
                meta = foundByLowerTbl.get(tbl.toLowerCase(Locale.ROOT));
              }
              if (meta == null) {
                continue;
              }

              if (rowKind == null || "P".equalsIgnoreCase(rowKind.trim())) {
                if (!meta.primaryKeys.contains(col)) {
                  meta.primaryKeys.add(col);
                }
              } else if ("I".equalsIgnoreCase(rowKind.trim())
                  && objName != null
                  && !objName.trim().isEmpty()) {
                Map<String, IndexBuilder> byIdx = idxBuilders.get(meta);
                if (byIdx == null) {
                  byIdx = new LinkedHashMap<String, IndexBuilder>();
                  idxBuilders.put(meta, byIdx);
                }
                IndexBuilder ib = byIdx.get(objName);
                if (ib == null) {
                  if (byIdx.size() >= MAX_META_INDEXES) {
                    continue;
                  }
                  ib = new IndexBuilder(objName, "UNIQUE".equalsIgnoreCase(uniqueness));
                  byIdx.put(objName, ib);
                }
                if (!ib.columns.contains(col)) {
                  ib.columns.add(col);
                }
              }
            }
          }
        } finally {
          clearActiveStatement(ps);
        }
      }

      for (Map.Entry<TableMeta, Map<String, IndexBuilder>> e : idxBuilders.entrySet()) {
        TableMeta meta = e.getKey();
        for (IndexBuilder ib : e.getValue().values()) {
          if (!ib.columns.isEmpty() && meta.indexes.size() < MAX_META_INDEXES) {
            meta.indexes.add(new IndexMeta(ib.name, ib.unique, ib.columns));
          }
        }
      }
    }

    // Synonym Resolution (ONLY executed if some requested tables were NOT found in ALL_TAB_COLUMNS)
    List<TableRequest> missingReqs = new ArrayList<TableRequest>();
    for (TableRequest req : group) {
      if (!out.containsKey(req.lookupKey())) {
        missingReqs.add(req);
      }
    }
    if (!missingReqs.isEmpty() && synonymDepth < MAX_SYNONYM_DEPTH) {
      resolveOracleSynonyms(
          con,
          explicitSchema,
          ownerParam,
          hasOwnerParam,
          missingReqs,
          out,
          synonymDepth,
          includeComments);
    }

    return out;
  }

  private static void resolveOracleSynonyms(
      Connection con,
      String explicitSchema,
      String ownerParam,
      boolean hasOwnerParam,
      List<TableRequest> missingReqs,
      Map<String, TableMeta> out,
      int synonymDepth,
      boolean includeComments) {
    boolean allowPublic = explicitSchema == null || explicitSchema.isEmpty();
    String ownerExpr = hasOwnerParam ? "?" : "SYS_CONTEXT('USERENV','CURRENT_SCHEMA')";
    String placeholders = buildPlaceholders(missingReqs.size());
    String synSql =
        "SELECT OWNER, SYNONYM_NAME, TABLE_OWNER, TABLE_NAME, DB_LINK "
            + "FROM ALL_SYNONYMS "
            + "WHERE "
            + (allowPublic ? "OWNER IN (" + ownerExpr + ", 'PUBLIC')" : "OWNER = " + ownerExpr)
            + " AND SYNONYM_NAME IN ("
            + placeholders
            + ")";

    Map<String, OracleSynonymInfo> bestBySynName = new LinkedHashMap<String, OracleSynonymInfo>();
    try (PreparedStatement ps = con.prepareStatement(synSql)) {
      applyDictStatementOptions(ps);
      try {
        int idx = 1;
        if (hasOwnerParam) {
          ps.setString(idx++, ownerParam);
        }
        for (TableRequest req : missingReqs) {
          ps.setString(
              idx++, req.tableQuoted ? req.rawTable : req.rawTable.toUpperCase(Locale.ROOT));
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String synOwner = rs.getString(1);
            String synName = rs.getString(2);
            String tblOwner = rs.getString(3);
            String tblName = rs.getString(4);
            String dbLink = rs.getString(5);
            if (synName == null || tblName == null || tblName.trim().isEmpty()) {
              continue;
            }
            boolean isPublic = "PUBLIC".equalsIgnoreCase(synOwner);
            OracleSynonymInfo existing = bestBySynName.get(synName);
            if (existing == null || (existing.isPublic && !isPublic)) {
              bestBySynName.put(
                  synName,
                  new OracleSynonymInfo(
                      synOwner,
                      synName,
                      tblOwner == null ? "" : tblOwner.trim(),
                      tblName.trim(),
                      dbLink == null ? "" : dbLink.trim(),
                      isPublic));
            }
          }
        }
      } finally {
        clearActiveStatement(ps);
      }
    } catch (Exception e) {
      log.debug("Oracle ALL_SYNONYMS lookup skipped: {}", e.getMessage());
      return;
    }

    if (bestBySynName.isEmpty()) {
      return;
    }

    Map<String, List<SynonymTargetLink>> localByTargetOwner =
        new LinkedHashMap<String, List<SynonymTargetLink>>();

    for (TableRequest req : missingReqs) {
      String lookupName = req.tableQuoted ? req.rawTable : req.rawTable.toUpperCase(Locale.ROOT);
      OracleSynonymInfo info = bestBySynName.get(lookupName);
      if (info == null) {
        continue;
      }
      if (!info.dbLink.isEmpty()) {
        TableMeta remoteMeta = new TableMeta();
        remoteMeta.resolvedFromSynonym = true;
        remoteMeta.dbLink = info.dbLink;
        remoteMeta.synonymTarget =
            (info.tableOwner.isEmpty() ? info.tableName : info.tableOwner + "." + info.tableName)
                + "@"
                + info.dbLink;
        remoteMeta.tableType = "SYNONYM(DBLINK)";
        out.put(req.lookupKey(), remoteMeta);
      } else {
        String targetOwner =
            info.tableOwner.isEmpty() ? (ownerParam == null ? "" : ownerParam) : info.tableOwner;
        List<SynonymTargetLink> list = localByTargetOwner.get(targetOwner);
        if (list == null) {
          list = new ArrayList<SynonymTargetLink>();
          localByTargetOwner.put(targetOwner, list);
        }
        TableRequest targetReq =
            new TableRequest(
                targetOwner.isEmpty() ? info.tableName : targetOwner + "." + info.tableName,
                targetOwner.isEmpty() ? null : targetOwner,
                true,
                info.tableName,
                true);
        list.add(new SynonymTargetLink(req, targetReq, info));
      }
    }

    for (Map.Entry<String, List<SynonymTargetLink>> entry : localByTargetOwner.entrySet()) {
      String targetOwner = entry.getKey();
      List<SynonymTargetLink> links = entry.getValue();
      List<TableRequest> targetReqs = new ArrayList<TableRequest>(links.size());
      for (SynonymTargetLink link : links) {
        targetReqs.add(link.targetReq);
      }
      try {
        Map<String, TableMeta> resolved =
            batchLoadOracle(
                con, targetOwner, true, null, targetReqs, synonymDepth + 1, includeComments);
        for (SynonymTargetLink link : links) {
          TableMeta targetMeta = resolved.get(link.targetReq.lookupKey());
          if (targetMeta != null) {
            targetMeta.resolvedFromSynonym = true;
            if (targetMeta.synonymTarget.isEmpty()) {
              targetMeta.synonymTarget =
                  link.info.tableOwner.isEmpty()
                      ? link.info.tableName
                      : link.info.tableOwner + "." + link.info.tableName;
            }
            out.put(link.originalReq.lookupKey(), targetMeta);
          }
        }
      } catch (Exception e) {
        log.debug(
            "Oracle synonym target load failed for owner={}: {}", targetOwner, e.getMessage());
      }
    }
  }

  // ==================== PostgreSQL / openGauss Batch Dictionary Loader ====================

  static Map<String, TableMeta> batchLoadPostgresOrGauss(
      Connection con,
      String explicitSchema,
      boolean schemaQuoted,
      String defaultSchemaLower,
      List<TableRequest> group,
      int synonymDepth,
      boolean includeComments)
      throws Exception {
    Map<String, TableMeta> out = new LinkedHashMap<String, TableMeta>();
    if (group.isEmpty()) {
      return out;
    }

    boolean hasExplicitSchema = explicitSchema != null && !explicitSchema.isEmpty();
    String schemaParam =
        hasExplicitSchema
            ? (schemaQuoted ? explicitSchema : explicitSchema.toLowerCase(Locale.ROOT))
            : null;
    String schemaPredicate =
        hasExplicitSchema ? "n.nspname = ?" : "n.nspname = ANY(current_schemas(false))";
    String placeholders = buildPlaceholders(group.size());

    Map<String, List<TableRequest>> reqsByExactName =
        new LinkedHashMap<String, List<TableRequest>>();
    Map<String, List<TableRequest>> reqsByLowerName =
        new LinkedHashMap<String, List<TableRequest>>();
    List<String> queryTableNames = new ArrayList<String>(group.size());
    for (TableRequest req : group) {
      String pgName = req.tableQuoted ? req.rawTable : req.rawTable.toLowerCase(Locale.ROOT);
      queryTableNames.add(pgName);
      addToMultiMap(reqsByExactName, pgName, req);
      if (!req.tableQuoted) {
        addToMultiMap(reqsByLowerName, pgName.toLowerCase(Locale.ROOT), req);
      }
    }

    // Query #1: Direct pg_catalog query (covers ordinary tables r, views v, MVs m, partitioned p, foreign f)
    // Skip pg_description double-JOIN when includeComments=false to reduce catalog scan cost on large DBs.
    String colSql;
    if (includeComments) {
      colSql =
          "/* pg_catalog metadata (replaces information_schema.columns) */ "
              + "SELECT c.relname AS table_name, "
              + "a.attname AS column_name, "
              + "t.typname AS udt_name, "
              + "pg_catalog.format_type(a.atttypid, a.atttypmod) AS formatted_type, "
              + "NULL::integer AS legacy_char_len, "
              + "NULL::integer AS legacy_num_prec, "
              + "NULL::integer AS legacy_num_scale, "
              + "dc.description AS remarks, "
              + "NOT a.attnotnull AS is_nullable, "
              + "pg_catalog.pg_get_expr(d.adbin, d.adrelid) AS col_default, "
              + "c.relkind::text AS relkind, "
              + "c.reltuples::bigint AS est_rows, "
              + "n.nspname AS schema_name, "
              + "dt.description AS table_comment, "
              + "array_to_string(current_schemas(false), ',') AS search_path_schemas "
              + "FROM pg_catalog.pg_class c "
              + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
              + "JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid "
              + "JOIN pg_catalog.pg_type t ON t.oid = a.atttypid "
              + "LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid = c.oid AND d.adnum = a.attnum "
              + "LEFT JOIN pg_catalog.pg_description dc "
              + "ON dc.classoid = 'pg_catalog.pg_class'::regclass AND dc.objoid = c.oid AND dc.objsubid = a.attnum "
              + "LEFT JOIN pg_catalog.pg_description dt "
              + "ON dt.classoid = 'pg_catalog.pg_class'::regclass AND dt.objoid = c.oid AND dt.objsubid = 0 "
              + "WHERE c.relkind IN ('r', 'v', 'm', 'p', 'f') "
              + "AND a.attnum > 0 AND NOT a.attisdropped "
              + "AND "
              + schemaPredicate
              + " AND c.relname IN ("
              + placeholders
              + ") "
              + "ORDER BY n.nspname, c.relname, a.attnum";
    } else {
      colSql =
          "/* pg_catalog metadata (replaces information_schema.columns) */ "
              + "SELECT c.relname AS table_name, "
              + "a.attname AS column_name, "
              + "t.typname AS udt_name, "
              + "pg_catalog.format_type(a.atttypid, a.atttypmod) AS formatted_type, "
              + "NULL::integer AS legacy_char_len, "
              + "NULL::integer AS legacy_num_prec, "
              + "NULL::integer AS legacy_num_scale, "
              + "NULL::text AS remarks, "
              + "NOT a.attnotnull AS is_nullable, "
              + "pg_catalog.pg_get_expr(d.adbin, d.adrelid) AS col_default, "
              + "c.relkind::text AS relkind, "
              + "c.reltuples::bigint AS est_rows, "
              + "n.nspname AS schema_name, "
              + "NULL::text AS table_comment, "
              + "array_to_string(current_schemas(false), ',') AS search_path_schemas "
              + "FROM pg_catalog.pg_class c "
              + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
              + "JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid "
              + "JOIN pg_catalog.pg_type t ON t.oid = a.atttypid "
              + "LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid = c.oid AND d.adnum = a.attnum "
              + "WHERE c.relkind IN ('r', 'v', 'm', 'p', 'f') "
              + "AND a.attnum > 0 AND NOT a.attisdropped "
              + "AND "
              + schemaPredicate
              + " AND c.relname IN ("
              + placeholders
              + ") "
              + "ORDER BY n.nspname, c.relname, a.attnum";
    }

    Map<String, Map<String, TableMeta>> bySchemaAndTable =
        new LinkedHashMap<String, Map<String, TableMeta>>();
    Map<String, Integer> searchPathRanks = new HashMap<String, Integer>();
    boolean legacyMockMode = false;

    try (PreparedStatement ps = con.prepareStatement(colSql)) {
      applyDictStatementOptions(ps);
      try {
        int idx = 1;
        if (hasExplicitSchema) {
          ps.setString(idx++, schemaParam);
        }
        for (String tblName : queryTableNames) {
          ps.setString(idx++, tblName);
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String tbl = rs.getString(1);
            if (tbl == null || tbl.isEmpty()) {
              continue;
            }
            String colName = rs.getString(2);
            if (colName == null || colName.isEmpty()) {
              continue;
            }
            String udtName = rs.getString(3);
            String formattedTypeOrDataType = rs.getString(4);
            int legacyCharLen = getNullableInt(rs, 5, 0);
            int legacyNumPrec = getNullableInt(rs, 6, 0);
            int legacyNumScale = getNullableInt(rs, 7, 0);
            String remarks = rs.getString(8);
            Boolean isNullable = getNullableBoolean(rs, 9);
            String colDefault = safeGetString(rs, 10);
            String relkind = safeGetString(rs, 11);
            Long estRows = getNullableLong(rs, 12);
            String schemaName = safeGetString(rs, 13);
            String tableComment = safeGetString(rs, 14);
            String searchPathCsv = safeGetString(rs, 15);

            if (searchPathRanks.isEmpty()
                && searchPathCsv != null
                && !searchPathCsv.trim().isEmpty()) {
              String[] spParts = searchPathCsv.split(",");
              for (int r = 0; r < spParts.length; r++) {
                String sp = spParts[r].trim();
                if (!sp.isEmpty() && !searchPathRanks.containsKey(sp)) {
                  searchPathRanks.put(sp, Integer.valueOf(r));
                }
              }
            }

            boolean isPgCatalogRow = (relkind != null || schemaName != null);
            if (!isPgCatalogRow) {
              legacyMockMode = true;
            }
            String effectiveSchema =
                schemaName != null
                    ? schemaName
                    : (hasExplicitSchema
                        ? schemaParam
                        : (defaultSchemaLower == null ? "" : defaultSchemaLower));

            Map<String, TableMeta> tablesInSchema = bySchemaAndTable.get(effectiveSchema);
            if (tablesInSchema == null) {
              tablesInSchema = new LinkedHashMap<String, TableMeta>();
              bySchemaAndTable.put(effectiveSchema, tablesInSchema);
            }
            TableMeta meta = tablesInSchema.get(tbl);
            if (meta == null) {
              meta = new TableMeta();
              meta.commentsLoaded = includeComments;
              meta.resolvedSchema = effectiveSchema;
              if (relkind != null) {
                meta.tableType = mapPgRelkind(relkind);
              }
              if (estRows != null && estRows.longValue() >= 0L) {
                meta.estimatedRows = estRows;
              }
              if (tableComment != null && !tableComment.trim().isEmpty()) {
                meta.tableComment = tableComment.trim();
              }
              tablesInSchema.put(tbl, meta);
            }

            meta.totalColumns++;
            if (meta.columns.size() >= MAX_META_COLUMNS) {
              continue;
            }

            String finalType;
            if (isPgCatalogRow
                && formattedTypeOrDataType != null
                && !formattedTypeOrDataType.trim().isEmpty()) {
              finalType = formattedTypeOrDataType.trim();
            } else {
              String effectiveType =
                  (udtName != null && !udtName.trim().isEmpty())
                      ? udtName
                      : formattedTypeOrDataType;
              String upperType =
                  effectiveType == null ? "" : effectiveType.trim().toUpperCase(Locale.ROOT);
              int size =
                  (upperType.contains("NUMBER")
                          || upperType.contains("NUMERIC")
                          || upperType.contains("DECIMAL"))
                      ? legacyNumPrec
                      : legacyCharLen;
              finalType = formatTypeWithSize(effectiveType, size, legacyNumScale);
            }

            String formattedDefault = normalizeDefaultSnippet(colDefault);
            meta.columns.put(
                colName.toUpperCase(Locale.ROOT),
                new ColMeta(colName, finalType, remarks, isNullable, formattedDefault, ""));
          }
        }
      } finally {
        clearActiveStatement(ps);
      }
    }

    // Pick winning TableMeta per table name according to search_path order
    Map<String, TableMeta> winningByExactTable = new LinkedHashMap<String, TableMeta>();
    Map<String, Integer> winningRankByExactTable = new HashMap<String, Integer>();
    Set<String> matchedSchemas = new LinkedHashSet<String>();
    Set<String> matchedTables = new LinkedHashSet<String>();

    for (Map.Entry<String, Map<String, TableMeta>> se : bySchemaAndTable.entrySet()) {
      String sch = se.getKey();
      int rank = searchPathRanks.containsKey(sch) ? searchPathRanks.get(sch).intValue() : 999999;
      for (Map.Entry<String, TableMeta> te : se.getValue().entrySet()) {
        String tbl = te.getKey();
        TableMeta candidate = te.getValue();
        Integer curRank = winningRankByExactTable.get(tbl);
        if (curRank == null || rank < curRank.intValue()) {
          winningRankByExactTable.put(tbl, Integer.valueOf(rank));
          winningByExactTable.put(tbl, candidate);
        }
      }
    }

    Map<String, TableMeta> winningByLowerTable = new LinkedHashMap<String, TableMeta>();
    for (Map.Entry<String, TableMeta> e : winningByExactTable.entrySet()) {
      String tbl = e.getKey();
      TableMeta meta = e.getValue();
      winningByLowerTable.put(tbl.toLowerCase(Locale.ROOT), meta);
      if (meta.resolvedSchema != null && !meta.resolvedSchema.isEmpty()) {
        matchedSchemas.add(meta.resolvedSchema);
      }
      matchedTables.add(tbl);

      List<TableRequest> matchedReqs = reqsByExactName.get(tbl);
      if (matchedReqs == null) {
        matchedReqs = reqsByLowerName.get(tbl.toLowerCase(Locale.ROOT));
      }
      if (matchedReqs != null) {
        for (TableRequest req : matchedReqs) {
          out.put(req.lookupKey(), meta);
        }
      }
    }

    // Query #2: Primary keys + all indexes in ONE pg_index query (openGauss PG 9.2 compatible)
    if (!winningByExactTable.isEmpty()) {
      boolean filterByMatchedSchemas = !matchedSchemas.isEmpty();
      String idxSchemaPredicate =
          filterByMatchedSchemas
              ? "ns.nspname IN (" + buildPlaceholders(matchedSchemas.size()) + ")"
              : (hasExplicitSchema
                  ? "ns.nspname = ?"
                  : "ns.nspname = ANY(current_schemas(false))");
      String idxTablePlaceholders = buildPlaceholders(matchedTables.size());

      String pkAndIdxSql =
          "SELECT cls.relname AS table_name, a.attname AS column_name, a.attnum, "
              + "i.indkey::text AS indkey_text, i.indisprimary, i.indisunique, "
              + "ic.relname AS index_name, ns.nspname AS schema_name "
              + "FROM pg_catalog.pg_index i "
              + "JOIN pg_catalog.pg_class cls ON cls.oid = i.indrelid "
              + "JOIN pg_catalog.pg_class ic ON ic.oid = i.indexrelid "
              + "JOIN pg_catalog.pg_namespace ns ON ns.oid = cls.relnamespace "
              + "JOIN pg_catalog.pg_attribute a ON a.attrelid = cls.oid AND a.attnum = ANY(i.indkey) "
              + "WHERE "
              + idxSchemaPredicate
              + " AND cls.relname IN ("
              + idxTablePlaceholders
              + ") "
              + "ORDER BY cls.relname, i.indisprimary DESC, ic.relname, a.attnum";

      Map<TableMeta, Map<String, PgIndexCollector>> collectors =
          new LinkedHashMap<TableMeta, Map<String, PgIndexCollector>>();

      try (PreparedStatement ps = con.prepareStatement(pkAndIdxSql)) {
        applyDictStatementOptions(ps);
        try {
          int idx = 1;
          if (filterByMatchedSchemas) {
            for (String sch : matchedSchemas) {
              ps.setString(idx++, sch);
            }
          } else if (hasExplicitSchema) {
            ps.setString(idx++, schemaParam);
          }
          for (String tbl : matchedTables) {
            ps.setString(idx++, tbl);
          }
          try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
              String tbl = rs.getString(1);
              String col = rs.getString(2);
              int attnum = rs.getInt(3);
              String indkeyText = rs.getString(4);
              Boolean isPrimaryObj = getNullableBoolean(rs, 5);
              Boolean isUniqueObj = getNullableBoolean(rs, 6);
              String indexName = safeGetString(rs, 7);
              String schemaName = safeGetString(rs, 8);
              if (tbl == null || col == null) {
                continue;
              }
              TableMeta meta = winningByExactTable.get(tbl);
              if (meta == null) {
                meta = winningByLowerTable.get(tbl.toLowerCase(Locale.ROOT));
              }
              if (meta == null) {
                continue;
              }
              if (!legacyMockMode
                  && schemaName != null
                  && !schemaName.isEmpty()
                  && meta.resolvedSchema != null
                  && !meta.resolvedSchema.isEmpty()
                  && !meta.resolvedSchema.equals(schemaName)) {
                continue;
              }

              boolean isPrimary =
                  isPrimaryObj != null ? isPrimaryObj.booleanValue() : (indexName == null);
              boolean isUnique = isUniqueObj != null ? isUniqueObj.booleanValue() : isPrimary;
              String collectorKey =
                  isPrimary
                      ? "__PRIMARY__"
                      : (indexName == null || indexName.isEmpty() ? "__IDX__" : indexName);

              Map<String, PgIndexCollector> byIndex = collectors.get(meta);
              if (byIndex == null) {
                byIndex = new LinkedHashMap<String, PgIndexCollector>();
                collectors.put(meta, byIndex);
              }
              PgIndexCollector collector = byIndex.get(collectorKey);
              if (collector == null) {
                collector =
                    new PgIndexCollector(
                        indexName == null ? "" : indexName, isPrimary, isUnique);
                byIndex.put(collectorKey, collector);
              }
              collector.byAttnum.put(Integer.valueOf(attnum), col);
              if (indkeyText != null && collector.indkeyText == null) {
                collector.indkeyText = indkeyText;
              }
            }
          }
        } finally {
          clearActiveStatement(ps);
        }
      }

      for (Map.Entry<TableMeta, Map<String, PgIndexCollector>> e : collectors.entrySet()) {
        TableMeta meta = e.getKey();
        for (PgIndexCollector collector : e.getValue().values()) {
          List<String> orderedCols = decodePgIndkeyOrder(collector.byAttnum, collector.indkeyText);
          if (orderedCols.isEmpty()) {
            continue;
          }
          if (collector.isPrimary) {
            for (String c : orderedCols) {
              if (!meta.primaryKeys.contains(c)) {
                meta.primaryKeys.add(c);
              }
            }
          } else if (!collector.name.isEmpty() && meta.indexes.size() < MAX_META_INDEXES) {
            meta.indexes.add(new IndexMeta(collector.name, collector.isUnique, orderedCols));
          }
        }
      }
    }

    // openGauss pg_catalog.pg_synonym resolution (ONLY if some tables are still missing)
    List<TableRequest> missingReqs = new ArrayList<TableRequest>();
    for (TableRequest req : group) {
      if (!out.containsKey(req.lookupKey())) {
        missingReqs.add(req);
      }
    }
    if (!missingReqs.isEmpty() && synonymDepth < MAX_SYNONYM_DEPTH) {
      resolveOpenGaussSynonyms(
          con, hasExplicitSchema, schemaParam, missingReqs, out, synonymDepth, includeComments);
    }

    return out;
  }

  private static void resolveOpenGaussSynonyms(
      Connection con,
      boolean hasExplicitSchema,
      String schemaParam,
      List<TableRequest> missingReqs,
      Map<String, TableMeta> out,
      int synonymDepth,
      boolean includeComments) {
    String schemaPredicate =
        hasExplicitSchema ? "n.nspname = ?" : "n.nspname = ANY(current_schemas(false))";
    String placeholders = buildPlaceholders(missingReqs.size());
    String synSql =
        "SELECT s.synname, n.nspname AS syn_schema, s.synobjschema, s.synobjname, "
            + "array_to_string(current_schemas(false), ',') AS search_path_schemas "
            + "FROM pg_catalog.pg_synonym s "
            + "JOIN pg_catalog.pg_namespace n ON n.oid = s.synnamespace "
            + "WHERE "
            + schemaPredicate
            + " AND s.synname IN ("
            + placeholders
            + ")";

    Savepoint sp = null;
    boolean inTx = false;
    try {
      inTx = !con.getAutoCommit();
      if (inTx) {
        sp = con.setSavepoint("dmt_pg_syn");
      }
    } catch (Throwable ignored) {
    }

    Map<String, PgSynonymInfo> bestBySyn = new LinkedHashMap<String, PgSynonymInfo>();
    Map<String, Integer> bestRankBySyn = new HashMap<String, Integer>();
    Map<String, Integer> spRanks = new HashMap<String, Integer>();

    try (PreparedStatement ps = con.prepareStatement(synSql)) {
      applyDictStatementOptions(ps);
      try {
        int idx = 1;
        if (hasExplicitSchema) {
          ps.setString(idx++, schemaParam);
        }
        for (TableRequest req : missingReqs) {
          ps.setString(
              idx++, req.tableQuoted ? req.rawTable : req.rawTable.toLowerCase(Locale.ROOT));
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String synName = rs.getString(1);
            String synSchema = rs.getString(2);
            String objSchema = rs.getString(3);
            String objName = rs.getString(4);
            String spCsv = safeGetString(rs, 5);
            if (synName == null || objName == null || objName.trim().isEmpty()) {
              continue;
            }
            if (spRanks.isEmpty() && spCsv != null && !spCsv.trim().isEmpty()) {
              String[] parts = spCsv.split(",");
              for (int r = 0; r < parts.length; r++) {
                String p = parts[r].trim();
                if (!p.isEmpty() && !spRanks.containsKey(p)) {
                  spRanks.put(p, Integer.valueOf(r));
                }
              }
            }
            int rank =
                synSchema != null && spRanks.containsKey(synSchema)
                    ? spRanks.get(synSchema).intValue()
                    : 999999;
            Integer cur = bestRankBySyn.get(synName);
            if (cur == null || rank < cur.intValue()) {
              bestRankBySyn.put(synName, Integer.valueOf(rank));
              bestBySyn.put(
                  synName,
                  new PgSynonymInfo(
                      synName, objSchema == null ? "" : objSchema.trim(), objName.trim()));
            }
          }
        }
      } finally {
        clearActiveStatement(ps);
      }
      if (inTx && sp != null) {
        try {
          con.releaseSavepoint(sp);
        } catch (Throwable ignored) {
        }
      }
    } catch (Exception e) {
      if (inTx && sp != null) {
        try {
          con.rollback(sp);
        } catch (Throwable ignored) {
        }
      }
      log.debug(
          "pg_catalog.pg_synonym query skipped (non-openGauss or unsupported): {}",
          e.getMessage());
      return;
    }

    if (bestBySyn.isEmpty()) {
      return;
    }

    Map<String, List<PgSynonymTargetLink>> byTargetSchema =
        new LinkedHashMap<String, List<PgSynonymTargetLink>>();
    for (TableRequest req : missingReqs) {
      String keyName = req.tableQuoted ? req.rawTable : req.rawTable.toLowerCase(Locale.ROOT);
      PgSynonymInfo info = bestBySyn.get(keyName);
      if (info == null) {
        continue;
      }
      String tgtSchema = info.objSchema;
      List<PgSynonymTargetLink> list = byTargetSchema.get(tgtSchema);
      if (list == null) {
        list = new ArrayList<PgSynonymTargetLink>();
        byTargetSchema.put(tgtSchema, list);
      }
      TableRequest targetReq =
          new TableRequest(
              tgtSchema.isEmpty() ? info.objName : tgtSchema + "." + info.objName,
              tgtSchema.isEmpty() ? null : tgtSchema,
              true,
              info.objName,
              true);
      list.add(new PgSynonymTargetLink(req, targetReq, info));
    }

    for (Map.Entry<String, List<PgSynonymTargetLink>> e : byTargetSchema.entrySet()) {
      String tgtSchema = e.getKey();
      List<PgSynonymTargetLink> links = e.getValue();
      List<TableRequest> targetReqs = new ArrayList<TableRequest>(links.size());
      for (PgSynonymTargetLink link : links) {
        targetReqs.add(link.targetReq);
      }
      try {
        Map<String, TableMeta> resolved =
            batchLoadPostgresOrGauss(
                con,
                tgtSchema.isEmpty() ? null : tgtSchema,
                true,
                "",
                targetReqs,
                synonymDepth + 1,
                includeComments);
        for (PgSynonymTargetLink link : links) {
          TableMeta targetMeta = resolved.get(link.targetReq.lookupKey());
          if (targetMeta != null) {
            targetMeta.resolvedFromSynonym = true;
            if (targetMeta.synonymTarget.isEmpty()) {
              targetMeta.synonymTarget =
                  link.info.objSchema.isEmpty()
                      ? link.info.objName
                      : link.info.objSchema + "." + link.info.objName;
            }
            out.put(link.originalReq.lookupKey(), targetMeta);
          }
        }
      } catch (Exception ex) {
        log.debug(
            "openGauss synonym target load failed for schema={}: {}", tgtSchema, ex.getMessage());
      }
    }
  }

  // ==================== JDBC Fallback Metadata Loader ====================

  static TableMeta loadTableMeta(Connection con, String tableSpec) throws Exception {
    DatabaseMetaData md = con.getMetaData();
    String product =
        md.getDatabaseProductName() == null
            ? ""
            : md.getDatabaseProductName().toLowerCase(Locale.ROOT);
    TableRequest req = SqlTableExtractor.parseTableRequest(tableSpec);
    String defaultSchema = safeGetSchema(con, product);
    boolean storesLower = safeStoresLowerCase(md);

    String schemaToUse;
    if (req.explicitSchema != null && !req.explicitSchema.isEmpty()) {
      schemaToUse =
          req.schemaQuoted
              ? req.explicitSchema
              : (storesLower
                  ? req.explicitSchema.toLowerCase(Locale.ROOT)
                  : req.explicitSchema.toUpperCase(Locale.ROOT));
    } else if (!defaultSchema.isEmpty()) {
      schemaToUse =
          storesLower
              ? defaultSchema.toLowerCase(Locale.ROOT)
              : defaultSchema.toUpperCase(Locale.ROOT);
    } else {
      schemaToUse = null;
    }

    String tableToUse =
        req.tableQuoted
            ? req.rawTable
            : (storesLower
                ? req.rawTable.toLowerCase(Locale.ROOT)
                : req.rawTable.toUpperCase(Locale.ROOT));

    String escape = safeGetSearchStringEscape(md);
    TableMeta meta = new TableMeta();
    loadColumnsJdbc(md, schemaToUse, tableToUse, req, escape, meta);

    if (meta.columns.isEmpty()
        && req.explicitSchema != null
        && !req.schemaQuoted
        && schemaToUse != null
        && !schemaToUse.isEmpty()) {
      String altSchema =
          schemaToUse.equals(req.explicitSchema.toUpperCase(Locale.ROOT))
              ? req.explicitSchema.toLowerCase(Locale.ROOT)
              : req.explicitSchema.toUpperCase(Locale.ROOT);
      String altTable =
          req.tableQuoted
              ? req.rawTable
              : (tableToUse.equals(req.rawTable.toUpperCase(Locale.ROOT))
                  ? req.rawTable.toLowerCase(Locale.ROOT)
                  : req.rawTable.toUpperCase(Locale.ROOT));
      if (!altSchema.equals(schemaToUse)) {
        loadColumnsJdbc(md, altSchema, altTable, req, escape, meta);
        if (!meta.columns.isEmpty()) {
          schemaToUse = altSchema;
          tableToUse = altTable;
        }
      }
    }

    if (schemaToUse != null && !schemaToUse.isEmpty()) {
      meta.resolvedSchema = schemaToUse;
    }
    loadPrimaryKeysJdbc(md, schemaToUse, tableToUse, req, meta);
    return meta;
  }

  private static void loadColumnsJdbc(
      DatabaseMetaData md,
      String schemaExact,
      String tableExact,
      TableRequest req,
      String escape,
      TableMeta meta)
      throws Exception {
    String schemaPattern =
        (schemaExact == null || schemaExact.isEmpty())
            ? null
            : escapeJdbcPattern(schemaExact, escape);
    String tablePattern = escapeJdbcPattern(tableExact, escape);

    try (ResultSet rs = md.getColumns(null, schemaPattern, tablePattern, null)) {
      while (rs.next()) {
        String rsTable = rs.getString("TABLE_NAME");
        String rsSchema = rs.getString("TABLE_SCHEM");
        if (!matchesIdentifier(req.rawTable, rsTable, req.tableQuoted)) {
          continue;
        }
        if (schemaExact != null
            && !schemaExact.isEmpty()
            && !matchesIdentifier(schemaExact, rsSchema, req.schemaQuoted)) {
          continue;
        }
        meta.totalColumns++;
        if (meta.columns.size() >= MAX_META_COLUMNS) {
          continue;
        }
        String colName = rs.getString("COLUMN_NAME");
        if (colName == null || colName.isEmpty()) {
          continue;
        }
        String typeName = rs.getString("TYPE_NAME");
        int colSize = rs.getInt("COLUMN_SIZE");
        int scale = safeGetDecimalDigits(rs);
        String remarks = rs.getString("REMARKS");
        Boolean nullable = safeGetJdbcNullable(rs);
        String colDef = normalizeDefaultSnippet(safeGetColumnDef(rs));
        meta.columns.put(
            colName.toUpperCase(Locale.ROOT),
            new ColMeta(
                colName,
                formatTypeWithSize(typeName, colSize, scale),
                remarks,
                nullable,
                colDef,
                ""));
      }
    }
  }

  private static void loadPrimaryKeysJdbc(
      DatabaseMetaData md,
      String schemaExact,
      String tableExact,
      TableRequest req,
      TableMeta meta)
      throws Exception {
    TreeMap<Integer, String> orderedPks = new TreeMap<Integer, String>();
    try (ResultSet rs = md.getPrimaryKeys(null, schemaExact, tableExact)) {
      int fallbackSeq = 1000;
      while (rs.next()) {
        if (matchesIdentifier(req.rawTable, rs.getString("TABLE_NAME"), req.tableQuoted)
            && (schemaExact == null
                || schemaExact.isEmpty()
                || matchesIdentifier(schemaExact, rs.getString("TABLE_SCHEM"), req.schemaQuoted))) {
          int seq;
          try {
            seq = rs.getShort("KEY_SEQ");
            if (seq <= 0) {
              seq = fallbackSeq++;
            }
          } catch (Exception ignored) {
            seq = fallbackSeq++;
          }
          orderedPks.put(Integer.valueOf(seq), rs.getString("COLUMN_NAME"));
        }
      }
    }
    for (String pkCol : orderedPks.values()) {
      if (pkCol != null && !meta.primaryKeys.contains(pkCol)) {
        meta.primaryKeys.add(pkCol);
      }
    }
  }

  // ==================== Type Formatting & Shared JDBC Helpers ====================

  static String formatOracleType(
      String dataType,
      int dataLen,
      int charLen,
      Integer precision,
      Integer scale,
      String charUsed) {
    String t = dataType == null ? "" : dataType.trim();
    if (t.isEmpty() || t.contains("(")) {
      return t;
    }
    String upper = t.toUpperCase(Locale.ROOT);
    if (upper.equals("NUMBER") || upper.equals("NUMERIC") || upper.equals("DECIMAL")) {
      if (precision != null && precision.intValue() > 0 && precision.intValue() < 65535) {
        if (scale != null && scale.intValue() != 0) {
          return t + "(" + precision + "," + scale + ")";
        }
        return t + "(" + precision + ")";
      }
      if (precision == null && scale != null) {
        return t + "(*," + scale + ")";
      }
      return t;
    }
    if (upper.equals("FLOAT")) {
      if (precision != null && precision.intValue() > 0 && precision.intValue() < 65535) {
        return t + "(" + precision + ")";
      }
      return t;
    }
    if (upper.equals("RAW")) {
      if (dataLen > 0 && dataLen < 65535) {
        return t + "(" + dataLen + ")";
      }
      return t;
    }
    if (upper.equals("TIMESTAMP")) {
      if (scale != null && scale.intValue() >= 0 && scale.intValue() <= 9) {
        return t + "(" + scale + ")";
      }
      return t;
    }
    if (upper.contains("NVARCHAR") || upper.equals("NCHAR")) {
      int size = charLen > 0 ? charLen : dataLen;
      if (size > 0 && size < 65535) {
        return t + "(" + size + ")";
      }
      return t;
    }
    if (upper.contains("CHAR")) {
      int size = charLen > 0 ? charLen : dataLen;
      if (size > 0 && size < 65535) {
        if ("C".equalsIgnoreCase(charUsed)) {
          return t + "(" + size + " CHAR)";
        }
        return t + "(" + size + ")";
      }
      return t;
    }
    return t;
  }

  static String formatTypeWithSize(String typeName, int size, int scale) {
    String t = typeName == null ? "" : typeName.trim();
    if (t.isEmpty() || t.contains("(")) {
      return t;
    }
    String upper = t.toUpperCase(Locale.ROOT);
    boolean isNumeric = upper.matches(".*(NUMBER|NUMERIC|DECIMAL).*");
    boolean isChar = upper.matches(".*(CHAR|VARCHAR).*");
    if (isNumeric) {
      if (size > 0 && size < 65535) {
        if (scale != 0) {
          return t + "(" + size + "," + scale + ")";
        }
        return t + "(" + size + ")";
      }
      return t;
    }
    if (isChar && size > 0 && size < 65535) {
      return t + "(" + size + ")";
    }
    if (("RAW".equals(upper) || "FLOAT".equals(upper)) && size > 0 && size < 65535) {
      return t + "(" + size + ")";
    }
    return t;
  }

  static String safeGetSchema(Connection con, String productLower) {
    try {
      String schema = con.getSchema();
      if (schema != null && !schema.trim().isEmpty()) {
        return schema.trim();
      }
    } catch (Throwable ignored) {
    }
    if (productLower != null && productLower.contains("oracle")) {
      try {
        String user = con.getMetaData().getUserName();
        if (user != null && !user.trim().isEmpty()) {
          return user.trim();
        }
      } catch (Throwable ignored) {
      }
    }
    return "";
  }

  static String escapeJdbcPattern(String literal, String escape) {
    if (literal == null || literal.isEmpty() || escape == null || escape.isEmpty()) {
      return literal;
    }
    StringBuilder sb = new StringBuilder(literal.length() + 4);
    for (int i = 0; i < literal.length(); i++) {
      if (literal.startsWith(escape, i)) {
        sb.append(escape).append(escape);
        i += escape.length() - 1;
      } else {
        char c = literal.charAt(i);
        if (c == '_' || c == '%') {
          sb.append(escape).append(c);
        } else {
          sb.append(c);
        }
      }
    }
    return sb.toString();
  }

  private static List<String> decodePgIndkeyOrder(
      Map<Integer, String> byAttnum, String orderText) {
    List<String> out = new ArrayList<String>();
    Set<String> added = new LinkedHashSet<String>();
    if (orderText != null && !orderText.trim().isEmpty()) {
      String cleaned = orderText.replace("{", " ").replace("}", " ").replace(",", " ").trim();
      for (String tok : cleaned.split("\\s+")) {
        if (tok.isEmpty()) {
          continue;
        }
        try {
          int att = Integer.parseInt(tok);
          String colName = byAttnum.get(Integer.valueOf(att));
          if (colName != null && added.add(colName)) {
            out.add(colName);
          }
        } catch (NumberFormatException ignored) {
        }
      }
    }
    for (String colName : byAttnum.values()) {
      if (added.add(colName)) {
        out.add(colName);
      }
    }
    return out;
  }

  private static String mapPgRelkind(String relkind) {
    if (relkind == null) {
      return "";
    }
    String rk = relkind.trim().toLowerCase(Locale.ROOT);
    if ("r".equals(rk)) {
      return "TABLE";
    }
    if ("p".equals(rk)) {
      return "PARTITIONED TABLE";
    }
    if ("v".equals(rk)) {
      return "VIEW";
    }
    if ("m".equals(rk)) {
      return "MATERIALIZED VIEW";
    }
    if ("f".equals(rk)) {
      return "FOREIGN TABLE";
    }
    return rk.toUpperCase(Locale.ROOT);
  }

  private static void applyDictStatementOptions(PreparedStatement ps) {
    SideCancelContext cancelCtx = ACTIVE_CANCEL_CTX.get();
    if (cancelCtx != null) {
      cancelCtx.setStatement(ps);
    }
    try {
      ps.setQueryTimeout(DICT_QUERY_TIMEOUT_SEC);
    } catch (Throwable ignored) {
    }
    try {
      ps.setFetchSize(DICT_FETCH_SIZE);
    } catch (Throwable ignored) {
    }
  }

  private static void clearActiveStatement(PreparedStatement ps) {
    SideCancelContext cancelCtx = ACTIVE_CANCEL_CTX.get();
    if (cancelCtx != null) {
      cancelCtx.clearStatement(ps);
    }
  }

  private static String safeGetString(ResultSet rs, int columnIndex) {
    try {
      return rs.getString(columnIndex);
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static int getNullableInt(ResultSet rs, int columnIndex, int defaultVal) {
    try {
      int v = rs.getInt(columnIndex);
      return rs.wasNull() ? defaultVal : v;
    } catch (Exception ignored) {
      return defaultVal;
    }
  }

  private static Integer getNullableInteger(ResultSet rs, int columnIndex) {
    try {
      int v = rs.getInt(columnIndex);
      return rs.wasNull() ? null : Integer.valueOf(v);
    } catch (Exception ignored) {
      return null;
    }
  }

  private static Long getNullableLong(ResultSet rs, int columnIndex) {
    try {
      Object o = rs.getObject(columnIndex);
      if (o == null) {
        return null;
      }
      if (o instanceof Number) {
        return Long.valueOf(((Number) o).longValue());
      }
      return Long.valueOf(Long.parseLong(o.toString().trim()));
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static Boolean getNullableBoolean(ResultSet rs, int columnIndex) {
    try {
      Object o = rs.getObject(columnIndex);
      if (o == null) {
        return null;
      }
      if (o instanceof Boolean) {
        return (Boolean) o;
      }
      String s = o.toString().trim().toLowerCase(Locale.ROOT);
      if ("true".equals(s) || "t".equals(s) || "1".equals(s) || "y".equals(s) || "yes".equals(s)) {
        return Boolean.TRUE;
      }
      if ("false".equals(s) || "f".equals(s) || "0".equals(s) || "n".equals(s) || "no".equals(s)) {
        return Boolean.FALSE;
      }
      return null;
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static String normalizeDefaultSnippet(String raw) {
    if (raw == null) {
      return "";
    }
    String trimmed = raw.trim().replaceAll("\\s+", " ");
    if (trimmed.isEmpty()) {
      return "";
    }
    if (trimmed.length() > MAX_DEFAULT_LEN) {
      return trimmed.substring(0, MAX_DEFAULT_LEN - 3) + "...";
    }
    return trimmed;
  }

  private static String buildPlaceholders(int count) {
    StringBuilder sb = new StringBuilder(count * 2);
    for (int i = 0; i < count; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append('?');
    }
    return sb.toString();
  }

  private static boolean matchesIdentifier(String expected, String actual, boolean caseSensitive) {
    if (expected == null || actual == null) {
      return false;
    }
    return caseSensitive ? expected.equals(actual) : expected.equalsIgnoreCase(actual);
  }

  private static boolean safeStoresLowerCase(DatabaseMetaData md) {
    try {
      return md.storesLowerCaseIdentifiers();
    } catch (Throwable ignored) {
      return false;
    }
  }

  private static String safeGetSearchStringEscape(DatabaseMetaData md) {
    try {
      String esc = md.getSearchStringEscape();
      return esc == null ? "" : esc;
    } catch (Throwable ignored) {
      return "";
    }
  }

  private static int safeGetDecimalDigits(ResultSet rs) {
    try {
      int scale = rs.getInt("DECIMAL_DIGITS");
      return rs.wasNull() ? 0 : scale;
    } catch (Exception ignored) {
      return 0;
    }
  }

  private static Boolean safeGetJdbcNullable(ResultSet rs) {
    try {
      String isNullable = rs.getString("IS_NULLABLE");
      if (isNullable != null && !isNullable.trim().isEmpty()) {
        if ("YES".equalsIgnoreCase(isNullable.trim())) {
          return Boolean.TRUE;
        }
        if ("NO".equalsIgnoreCase(isNullable.trim())) {
          return Boolean.FALSE;
        }
      }
      int nullable = rs.getInt("NULLABLE");
      if (!rs.wasNull()) {
        if (nullable == DatabaseMetaData.columnNoNulls) {
          return Boolean.FALSE;
        }
        if (nullable == DatabaseMetaData.columnNullable) {
          return Boolean.TRUE;
        }
      }
    } catch (Throwable ignored) {
    }
    return null;
  }

  private static String safeGetColumnDef(ResultSet rs) {
    try {
      return rs.getString("COLUMN_DEF");
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static <K, V> void addToMultiMap(Map<K, List<V>> map, K key, V value) {
    List<V> list = map.get(key);
    if (list == null) {
      list = new ArrayList<V>();
      map.put(key, list);
    }
    list.add(value);
  }

  // ==================== Supporting Context & Collector Types ====================

  static final class SideCancelContext {
    final AtomicReference<Connection> connRef = new AtomicReference<Connection>();
    final AtomicReference<PreparedStatement> stmtRef = new AtomicReference<PreparedStatement>();
    final AtomicBoolean cancelled = new AtomicBoolean(false);

    void setConnection(Connection con) {
      connRef.set(con);
      if (cancelled.get() && con != null) {
        JdbcConnectionManager.markPoisoned(con);
      }
    }

    void clearConnection() {
      connRef.set(null);
    }

    void setStatement(PreparedStatement ps) {
      stmtRef.set(ps);
      if (cancelled.get() && ps != null) {
        try {
          ps.cancel();
        } catch (Throwable ignored) {
        }
      }
    }

    void clearStatement(PreparedStatement ps) {
      stmtRef.compareAndSet(ps, null);
    }

    boolean isCancelled() {
      return cancelled.get();
    }

    void cancelAndPoison() {
      cancelled.set(true);
      PreparedStatement ps = stmtRef.get();
      if (ps != null) {
        try {
          ps.cancel();
        } catch (Throwable ignored) {
        }
      }
      Connection con = connRef.get();
      if (con != null) {
        JdbcConnectionManager.markPoisoned(con);
      }
    }
  }

  private static final class IndexBuilder {
    final String name;
    final boolean unique;
    final List<String> columns = new ArrayList<String>();

    IndexBuilder(String name, boolean unique) {
      this.name = name;
      this.unique = unique;
    }
  }

  private static final class PgIndexCollector {
    final String name;
    final boolean isPrimary;
    final boolean isUnique;
    final Map<Integer, String> byAttnum = new LinkedHashMap<Integer, String>();
    String indkeyText;

    PgIndexCollector(String name, boolean isPrimary, boolean isUnique) {
      this.name = name;
      this.isPrimary = isPrimary;
      this.isUnique = isUnique;
    }
  }

  private static final class OracleSynonymInfo {
    final String owner;
    final String synonymName;
    final String tableOwner;
    final String tableName;
    final String dbLink;
    final boolean isPublic;

    OracleSynonymInfo(
        String owner,
        String synonymName,
        String tableOwner,
        String tableName,
        String dbLink,
        boolean isPublic) {
      this.owner = owner;
      this.synonymName = synonymName;
      this.tableOwner = tableOwner;
      this.tableName = tableName;
      this.dbLink = dbLink;
      this.isPublic = isPublic;
    }
  }

  private static final class SynonymTargetLink {
    final TableRequest originalReq;
    final TableRequest targetReq;
    final OracleSynonymInfo info;

    SynonymTargetLink(TableRequest originalReq, TableRequest targetReq, OracleSynonymInfo info) {
      this.originalReq = originalReq;
      this.targetReq = targetReq;
      this.info = info;
    }
  }

  private static final class PgSynonymInfo {
    final String synName;
    final String objSchema;
    final String objName;

    PgSynonymInfo(String synName, String objSchema, String objName) {
      this.synName = synName;
      this.objSchema = objSchema;
      this.objName = objName;
    }
  }

  private static final class PgSynonymTargetLink {
    final TableRequest originalReq;
    final TableRequest targetReq;
    final PgSynonymInfo info;

    PgSynonymTargetLink(TableRequest originalReq, TableRequest targetReq, PgSynonymInfo info) {
      this.originalReq = originalReq;
      this.targetReq = targetReq;
      this.info = info;
    }
  }
}
