package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.mapper.DataSourceMapper;
import com.dbmigration.tester.mapper.DriverMapper;
import com.dbmigration.tester.model.DataSourceEntity;
import com.dbmigration.tester.model.DriverEntity;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.JdbcExecutionGuard;
import com.dbmigration.tester.util.CryptoService;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * 覆盖元数据模块拆分与加固项（Plan B）：
 * P1.2 DUAL/SYS.DUAL 自动提取过滤与显式指定放行、
 * P1.3 compatParams Single-Flight 合并 + JdbcExecutionGuard 取消与连接标毒、
 * P1.6 Oracle includeComments=false 准确识别 VIEW/MATERIALIZED VIEW 及 safeSqlKind 回退 newSql、
 * P3.1 模块化协作器委托兼容性、
 * P3.2 explainExecutor 线程池收敛至 8。
 */
class McpMetadataModularAndGuardTest {

  @Test
  void dualAndSysDualFilteredFromExtractedTablesButExplicitTableDualStillAllowed()
      throws Exception {
    // 1. JSqlParser path: pure DUAL / SYS.DUAL / quoted DUAL yield empty lists
    assertTrue(McpMetadataInspector.extractTables("SELECT SYSDATE FROM DUAL", "").isEmpty());
    assertTrue(McpMetadataInspector.extractAlignedTables("SELECT 1 FROM SYS.DUAL", "").isEmpty());
    assertTrue(
        SqlTableExtractor.extractTables("SELECT 1 FROM \"SYS\".\"DUAL\"", "SELECT 1 FROM dual")
            .isEmpty());

    // 2. Mixed SQL keeps real tables and drops DUAL/SYS.DUAL
    List<String> mixed =
        McpMetadataInspector.extractTables(
            "SELECT u.id, (SELECT SYSDATE FROM SYS.DUAL) AS dt FROM APP.T_USER u",
            "SELECT u.id, NOW() AS dt FROM app.t_user u");
    assertEquals(1, mixed.size(), "Expected only T_USER, got: " + mixed);
    assertEquals("t_user", SqlTableExtractor.shortTableKey(mixed.get(0)));

    // 3. Regex fallback path (Oracle syntax not parsed by JSqlParser) also excludes DUAL/SYS.DUAL
    List<String> fallbackOnlyDual =
        SqlTableExtractor.extractTables(
            "SELECT LEVEL FROM SYS.DUAL CONNECT BY LEVEL <= 5 MODEL DIMENSION BY (1 d)", "");
    assertTrue(
        fallbackOnlyDual.isEmpty(),
        "Regex fallback must also filter SYS.DUAL: " + fallbackOnlyDual);

    List<String> fallbackWithReal =
        SqlTableExtractor.extractTables(
            "SELECT * FROM DUAL, T_REAL_BIZ MODEL DIMENSION BY (1 d)", "");
    assertEquals(1, fallbackWithReal.size(), "Expected only T_REAL_BIZ: " + fallbackWithReal);
    assertEquals("T_REAL_BIZ", fallbackWithReal.get(0));

    // 4. Explicit table="DUAL" is STILL allowed when caller explicitly requests it
    String h2Url = "jdbc:h2:mem:dual_explicit_" + id() + ";DB_CLOSE_DELAY=-1";
    try (Connection c = DriverManager.getConnection(h2Url);
        Statement st = c.createStatement()) {
      st.execute("CREATE TABLE DUAL(DUMMY VARCHAR(1))");
    }
    JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
    when(mgr.getSourceEpoch(anyString())).thenReturn(0L);
    when(mgr.connect("ora-dual")).thenAnswer(inv -> DriverManager.getConnection(h2Url));

    McpMetadataInspector inspector = new McpMetadataInspector(mgr);
    try {
      // Auto-extraction on SELECT SYSDATE FROM DUAL finds no business tables -> throws without DB connect
      JsonObject dualCase =
          jo(
              "source", "ora-dual",
              "oldScript", "SELECT SYSDATE FROM DUAL",
              "newScript", "SELECT NOW()");
      assertThrows(
          IllegalArgumentException.class, () -> inspector.handleGetTableMetadata(dualCase, jo()));
      verify(mgr, never()).connect("ora-dual");

      // Explicit table="DUAL" on the same case IS allowed and succeeds
      JsonObject explicitCaseRes =
          inspector.handleGetTableMetadata(dualCase, jo("table", "DUAL", "mode", "full"));
      assertEquals(1, arr(obj(explicitCaseRes, "source"), "columns").size());

      // Direct mode without case SQL also allows explicit table="DUAL"
      JsonObject explicitDirectRes =
          inspector.handleGetTableMetadata(
              null, jo("sourceId", "ora-dual", "table", "DUAL", "mode", "diff"));
      assertEquals(1, n(explicitDirectRes, "oracleColCount", -1));
    } finally {
      inspector.shutdown();
    }
  }

  @Test
  void safeSqlKindFallsBackToNewSqlWhenOldSqlEmptyOrFailsAndReusesStaticPatterns() {
    // 1. oldSql empty -> classifies newSql
    assertEquals(
        "SELECT", McpMetadataInspector.safeSqlKind("", "SELECT id FROM t_users WHERE id = 1"));

    // 2. oldSql fails SqlClassifier.kind (multi-statement or unclassifiable) -> falls back to newSql!
    assertEquals(
        "SELECT",
        McpMetadataInspector.safeSqlKind(
            "SELECT 1 FROM dual; DROP TABLE bad_tbl",
            "<select id=\"q\"><!-- comment -->SELECT id FROM t_ok WHERE a &gt; 0</select>"));
    assertEquals(
        "UPDATE",
        McpMetadataInspector.safeSqlKind(
            "/* only comment without statement */",
            "<update id=\"u\">UPDATE t_ok SET status = 1 WHERE id = 1</update>"));

    // 3. Valid oldSql wins over newSql
    assertEquals(
        "DELETE",
        McpMetadataInspector.safeSqlKind(
            "DELETE FROM t_old WHERE id = 1", "SELECT id FROM t_new"));

    // 4. Both invalid -> empty string
    assertEquals(
        "",
        McpMetadataInspector.safeSqlKind(
            "SELECT 1; DROP TABLE x", "SELECT 2; DROP TABLE y"));
  }

  @Test
  void oracleIncludeCommentsFalseStillAccuratelyPopulatesViewAndMaterializedViewTableType()
      throws Exception {
    Connection oraCon = mock(Connection.class);
    DatabaseMetaData oraMd = mock(DatabaseMetaData.class);
    when(oraCon.getMetaData()).thenReturn(oraMd);
    when(oraCon.getSchema()).thenReturn("APP");
    when(oraMd.getDatabaseProductName()).thenReturn("Oracle");

    List<String> executedSqls = new CopyOnWriteArrayList<String>();
    when(oraCon.prepareStatement(anyString()))
        .thenAnswer(
            inv -> {
              String sql = inv.getArgument(0);
              executedSqls.add(sql);
              PreparedStatement ps = mock(PreparedStatement.class);
              ResultSet rs = mock(ResultSet.class);
              when(ps.executeQuery()).thenReturn(rs);

              if (sql.contains("ALL_TAB_COLUMNS")) {
                when(rs.next()).thenReturn(true, true, true, false);
                when(rs.getString(1)).thenReturn("T_BASE", "V_ORDER_SUM", "MV_SALES_DAILY");
                when(rs.getString(2)).thenReturn("ID", "ORDER_ID", "DAY_KEY");
                when(rs.getString(3)).thenReturn("NUMBER", "NUMBER", "VARCHAR2");
                when(rs.getInt(4)).thenReturn(22, 22, 16);
                when(rs.getInt(5)).thenReturn(0, 0, 16);
                when(rs.getInt(6)).thenReturn(10, 10, 0);
                when(rs.getInt(7)).thenReturn(0, 0, 0);
                when(rs.getString(9)).thenReturn("N", "Y", "N");
                when(rs.getString(12)).thenReturn("TABLE", "VIEW", "MATERIALIZED VIEW");
                when(rs.getInt(14)).thenReturn(0, 0, 0);
              } else {
                when(rs.next()).thenReturn(false);
              }
              return ps;
            });

    JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
    when(mgr.getSourceEpoch(anyString())).thenReturn(0L);
    when(mgr.connect("ora-views")).thenReturn(oraCon);

    McpMetadataInspector inspector = new McpMetadataInspector(mgr);
    try {
      JsonObject res =
          inspector.handleGetTableMetadata(
              null,
              jo(
                  "sourceId", "ora-views",
                  "tables", Arrays.asList("T_BASE", "V_ORDER_SUM", "MV_SALES_DAILY"),
                  "mode", "diff",
                  "includeComments", false));

      assertFalse(executedSqls.isEmpty());
      String mainSql = executedSqls.get(0);
      assertFalse(mainSql.contains("ALL_COL_COMMENTS"), "Must skip ALL_COL_COMMENTS: " + mainSql);
      assertFalse(mainSql.contains("ALL_TAB_COMMENTS"), "Must skip ALL_TAB_COMMENTS: " + mainSql);
      assertFalse(mainSql.contains("ALL_MVIEWS"), "Must not join ALL_MVIEWS in diff mode: " + mainSql);
      assertTrue(
          mainSql.contains("ALL_OBJECTS")
              && mainSql.contains("'VIEW'")
              && mainSql.contains("'MATERIALIZED VIEW'"),
          "Must resolve TABLE/VIEW/MATERIALIZED VIEW via lightweight ALL_OBJECTS: " + mainSql);

      JsonArray tables = arr(res, "tables");
      assertEquals(3, tables.size());
      assertEquals("TABLE", s(tables.get(0).getAsJsonObject(), "oracleTableType"));
      assertEquals("VIEW", s(tables.get(1).getAsJsonObject(), "oracleTableType"));
      assertEquals("MATERIALIZED VIEW", s(tables.get(2).getAsJsonObject(), "oracleTableType"));
    } finally {
      inspector.shutdown();
    }
  }

  @Test
  void inspectCompatParamsDeduplicatesConcurrentColdCallsWithSingleFlightAndTracksCacheStats()
      throws Exception {
    CountDownLatch enteredDb = new CountDownLatch(1);
    CountDownLatch releaseDb = new CountDownLatch(1);
    AtomicInteger connectCount = new AtomicInteger(0);

    Connection pgCon = mock(Connection.class);
    DatabaseMetaData md = mock(DatabaseMetaData.class);
    when(pgCon.getMetaData()).thenReturn(md);
    when(md.getDatabaseProductName()).thenReturn("openGauss");
    when(md.getDatabaseProductVersion()).thenReturn("5.0.0");
    when(pgCon.getSchema()).thenReturn("public");

    when(pgCon.prepareStatement(anyString()))
        .thenAnswer(
            inv -> {
              String sql = inv.getArgument(0);
              PreparedStatement ps = mock(PreparedStatement.class);
              ResultSet rs = mock(ResultSet.class);
              when(ps.executeQuery())
                  .thenAnswer(
                      qInv -> {
                        if (sql.contains("pg_settings")) {
                          enteredDb.countDown();
                          assertTrue(releaseDb.await(5, TimeUnit.SECONDS));
                        }
                        return rs;
                      });
              if (sql.contains("pg_settings")) {
                when(rs.next()).thenReturn(true, false);
                when(rs.getString(1)).thenReturn("sql_compatibility");
                when(rs.getString(2)).thenReturn("A");
              } else {
                when(rs.next()).thenReturn(true, false);
                when(rs.getString(1)).thenReturn("app_schema");
                when(rs.getString(2)).thenReturn("app_schema,public");
              }
              return ps;
            });

    JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
    when(mgr.getSourceEpoch("sf-gauss")).thenReturn(0L);
    when(mgr.connect("sf-gauss"))
        .thenAnswer(
            inv -> {
              connectCount.incrementAndGet();
              return pgCon;
            });

    final McpMetadataInspector inspector = new McpMetadataInspector(mgr);
    ExecutorService pool = Executors.newFixedThreadPool(3);
    try {
      Future<JsonObject> f1 = pool.submit(() -> inspector.inspectCompatParams("sf-gauss", null));
      assertTrue(enteredDb.await(5, TimeUnit.SECONDS), "Leader must enter DB query");

      // Launch 2 concurrent followers while leader is in-flight
      Future<JsonObject> f2 = pool.submit(() -> inspector.inspectCompatParams("sf-gauss", null));
      Future<JsonObject> f3 = pool.submit(() -> inspector.inspectCompatParams("sf-gauss", null));
      Thread.sleep(60L);
      releaseDb.countDown();

      List<JsonObject> results =
          Arrays.asList(
              f1.get(5, TimeUnit.SECONDS),
              f2.get(5, TimeUnit.SECONDS),
              f3.get(5, TimeUnit.SECONDS));

      assertEquals(
          1,
          connectCount.get(),
          "Single-Flight must coalesce 3 concurrent cold compatParams calls into 1 DB round-trip");

      int cachedTrueCount = 0;
      for (JsonObject r : results) {
        assertTrue(b(r, "ok"), "Result must succeed: " + r);
        assertEquals("gaussdb", s(r, "dialect"));
        assertEquals("A", s(obj(r, "params"), "sql_compatibility"));
        if (b(r, "cached")) {
          cachedTrueCount++;
        }
      }
      assertEquals(2, cachedTrueCount, "Leader cached=false, 2 followers cached=true");

      // Warm cache hit
      JsonObject warm = inspector.inspectCompatParams("sf-gauss");
      assertTrue(b(warm, "ok"));
      assertTrue(b(warm, "cached"));
      assertEquals(Boolean.TRUE, inspector.consumeLastCallCacheHit());
      assertEquals(1, connectCount.get(), "Warm cache hit must not reconnect");

      JsonObject stats = inspector.cacheStats();
      assertEquals(1, n(stats, "misses", -1), "Exactly 1 DB miss expected");
      assertTrue(n(stats, "hits", 0) >= 3, "Expected >=3 cache/single-flight hits, got: " + stats);
    } finally {
      pool.shutdownNow();
      inspector.shutdown();
    }
  }

  @Test
  void inspectCompatParamsGuardCancelsStatementPoisonsConnectionAndWorksInRenderAndExplain()
      throws Exception {
    final CountDownLatch inQuery = new CountDownLatch(1);
    final AtomicBoolean stmtCancelled = new AtomicBoolean(false);
    final AtomicBoolean allowNormal = new AtomicBoolean(false);
    final AtomicReference<Connection> pooledConnRef = new AtomicReference<Connection>();

    Connection physicalMockCon = mock(Connection.class);
    DatabaseMetaData fakeMd = mock(DatabaseMetaData.class);
    when(physicalMockCon.getMetaData()).thenReturn(fakeMd);
    when(physicalMockCon.getSchema()).thenReturn("APP");
    when(physicalMockCon.isValid(anyInt())).thenReturn(true);
    when(physicalMockCon.isClosed()).thenReturn(false);
    when(fakeMd.getDatabaseProductName()).thenReturn("Oracle");
    when(fakeMd.getDatabaseProductVersion()).thenReturn("19c");

    PreparedStatement slowPs = mock(PreparedStatement.class);
    doAnswer(
            cInv -> {
              stmtCancelled.set(true);
              return null;
            })
        .when(slowPs)
        .cancel();
    when(slowPs.executeQuery())
        .thenAnswer(
            qInv -> {
              if (!allowNormal.get()) {
                inQuery.countDown();
                try {
                  Thread.sleep(15_000L);
                } catch (InterruptedException ie) {
                  Thread.currentThread().interrupt();
                }
                throw new SQLException("ORA-01013: user requested cancel of current operation");
              }
              ResultSet okRs = mock(ResultSet.class);
              when(okRs.next()).thenReturn(false);
              return okRs;
            });
    when(physicalMockCon.prepareStatement(anyString())).thenReturn(slowPs);

    McpPerfAndMetadataFixTest.SlowOracleTestDriver.NEXT_CONNECTION.set(physicalMockCon);
    DataSourceMapper dsMapper = mock(DataSourceMapper.class);
    DriverMapper drvMapper = mock(DriverMapper.class);
    when(drvMapper.findById("drv-compat-slow"))
        .thenReturn(
            new DriverEntity(
                "drv-compat-slow",
                "SlowCompatOracle",
                McpPerfAndMetadataFixTest.SlowOracleTestDriver.class.getName(),
                JdbcConnectionManager.BUILTIN_CLASSPATH_FILE,
                "now"));
    when(dsMapper.findById("slow-compat-ora"))
        .thenReturn(
            new DataSourceEntity(
                "slow-compat-ora",
                "SlowCompatOra",
                "drv-compat-slow",
                "source",
                "jdbc:slowora:compat",
                "sa",
                "",
                "now"));

    JdbcConnectionManager realPoolMgr =
        new JdbcConnectionManager(
            dsMapper, drvMapper, mock(CryptoService.class), new MigrationProperties());
    JdbcConnectionManager spyingMgr = mock(JdbcConnectionManager.class);
    when(spyingMgr.getSourceEpoch(anyString())).thenReturn(0L);
    when(spyingMgr.connect("slow-compat-ora"))
        .thenAnswer(
            inv -> {
              Connection realPooled = realPoolMgr.connect("slow-compat-ora");
              pooledConnRef.set(realPooled);
              return realPooled;
            });

    McpMetadataInspector inspector = new McpMetadataInspector(spyingMgr);
    try {
      // Part A: Direct inspectCompatParams(sourceId, guard) + guard.abort()
      final JdbcExecutionGuard guard = new JdbcExecutionGuard();
      final AtomicReference<JsonObject> directOut = new AtomicReference<JsonObject>();
      Thread worker =
          new Thread(
              () -> directOut.set(inspector.inspectCompatParams("slow-compat-ora", guard)));
      worker.start();
      assertTrue(inQuery.await(5, TimeUnit.SECONDS), "Must enter executeQuery");
      guard.abort();
      worker.interrupt();
      worker.join(5000L);

      assertNotNull(directOut.get());
      assertFalse(b(directOut.get(), "ok"), "Cancelled compatParams must return ok=false");
      assertTrue(stmtCancelled.get(), "Guard abort must call PreparedStatement.cancel()");
      assertNotNull(pooledConnRef.get());
      assertTrue(
          JdbcConnectionManager.isPoisoned(pooledConnRef.get()),
          "Guard abort must poison active pooled Connection");
      assertEquals(
          0,
          realPoolMgr.getIdleCount("slow-compat-ora"),
          "Poisoned connection must not be returned to idle pool");

      // Cancelled response must NOT be cached -> subsequent healthy call succeeds
      allowNormal.set(true);
      Connection healthyMockCon = mock(Connection.class);
      when(healthyMockCon.getMetaData()).thenReturn(fakeMd);
      when(healthyMockCon.getSchema()).thenReturn("APP");
      when(healthyMockCon.isValid(anyInt())).thenReturn(true);
      when(healthyMockCon.isClosed()).thenReturn(false);
      when(healthyMockCon.prepareStatement(anyString())).thenReturn(slowPs);
      McpPerfAndMetadataFixTest.SlowOracleTestDriver.NEXT_CONNECTION.set(healthyMockCon);

      JsonObject recovered = inspector.inspectCompatParams("slow-compat-ora", null);
      assertTrue(b(recovered, "ok"), "Recovered call must succeed: " + recovered);
      assertFalse(b(recovered, "cached"));

      // Part B: End-to-end cancellation through McpWorkflowHelpers.renderAndExplain
      inspector.clearCache();
      realPoolMgr.evictSource("slow-compat-ora");
      allowNormal.set(false);
      stmtCancelled.set(false);
      pooledConnRef.set(null);
      final CountDownLatch inExplainCompat = new CountDownLatch(1);
      Connection slowCon2 = mock(Connection.class);
      when(slowCon2.getMetaData()).thenReturn(fakeMd);
      when(slowCon2.getSchema()).thenReturn("APP");
      when(slowCon2.isValid(anyInt())).thenReturn(true);
      when(slowCon2.isClosed()).thenReturn(false);
      PreparedStatement slowPs2 = mock(PreparedStatement.class);
      doAnswer(
              cInv -> {
                stmtCancelled.set(true);
                return null;
              })
          .when(slowPs2)
          .cancel();
      when(slowPs2.executeQuery())
          .thenAnswer(
              qInv -> {
                inExplainCompat.countDown();
                try {
                  Thread.sleep(15_000L);
                } catch (InterruptedException ie) {
                  Thread.currentThread().interrupt();
                }
                throw new SQLException("cancelled");
              });
      when(slowCon2.prepareStatement(anyString())).thenReturn(slowPs2);
      McpPerfAndMetadataFixTest.SlowOracleTestDriver.NEXT_CONNECTION.set(slowCon2);

      final AtomicReference<JsonObject> wfOut = new AtomicReference<JsonObject>();
      Thread caller =
          new Thread(
              () ->
                  wfOut.set(
                      McpWorkflowHelpers.renderAndExplain(
                          new MyBatisSqlRenderer(),
                          spyingMgr,
                          inspector,
                          null,
                          jo(
                              "side", "source",
                              "sourceId", "slow-compat-ora",
                              "sql", "SELECT 1",
                              "explain", false,
                              "includeCompatParams", true))));
      caller.start();
      assertTrue(inExplainCompat.await(5, TimeUnit.SECONDS), "renderAndExplain must invoke compat");
      caller.interrupt();
      caller.join(5000L);

      assertNotNull(wfOut.get());
      JsonObject srcCompat = obj(obj(wfOut.get(), "compatParams"), "source");
      assertFalse(b(srcCompat, "ok"), "Interrupted renderAndExplain compat must report ok=false");
      assertTrue(
          stmtCancelled.get(),
          "renderAndExplain interrupt must abort compatGuard and cancel PreparedStatement");
      assertNotNull(pooledConnRef.get());
      assertTrue(
          JdbcConnectionManager.isPoisoned(pooledConnRef.get()),
          "renderAndExplain interrupt must poison dirty compat Connection");
    } finally {
      McpPerfAndMetadataFixTest.SlowOracleTestDriver.NEXT_CONNECTION.set(null);
      inspector.shutdown();
      realPoolMgr.shutdown();
      McpWorkflowHelpers.shutdown();
    }
  }

  @Test
  void explainExecutorMaxPoolSizeIsConvergedToEightBeforeAndAfterInit() throws Exception {
    // Before lazy initialization (after shutdown)
    McpWorkflowHelpers.shutdown();
    JsonObject coldMetrics = McpWorkflowHelpers.getPoolMetrics();
    assertEquals("mcp-explain", s(coldMetrics, "name"));
    assertEquals(8, n(coldMetrics, "maxPoolSize", -1), "Uninit explain pool maxPoolSize must be 8");

    // Trigger lazy pool creation via renderAndExplain
    String h2Url = "jdbc:h2:mem:explain_pool8_" + id() + ";DB_CLOSE_DELAY=-1";
    JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
    when(mgr.connect("h2-exp")).thenAnswer(inv -> DriverManager.getConnection(h2Url));

    JsonObject out =
        McpWorkflowHelpers.renderAndExplain(
            new MyBatisSqlRenderer(),
            mgr,
            null,
            null,
            jo("side", "source", "sourceId", "h2-exp", "sql", "SELECT 1", "explain", true));
    assertTrue(out.has("oracleExplain"), out.toString());

    JsonObject activeMetrics = McpWorkflowHelpers.getPoolMetrics();
    assertEquals("mcp-explain", s(activeMetrics, "name"));
    assertEquals(
        8, n(activeMetrics, "maxPoolSize", -1), "Active explain pool maxPoolSize must be 8");
    McpWorkflowHelpers.shutdown();
  }
}
