package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.G_COMPACT;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.DmlVerifier;
import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.ResultComparator;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.engine.SqlParameterSampler;
import com.dbmigration.tester.mapper.ApiCaseMapper;
import com.dbmigration.tester.mapper.BatchMapper;
import com.dbmigration.tester.mapper.DataSourceMapper;
import com.dbmigration.tester.mapper.DriverMapper;
import com.dbmigration.tester.mapper.PresetMapper;
import com.dbmigration.tester.mapper.RepoMapper;
import com.dbmigration.tester.mapper.TestCaseMapper;
import com.dbmigration.tester.mapper.TestRunMapper;
import com.dbmigration.tester.model.BoundSqlResult;
import com.dbmigration.tester.model.DataSourceEntity;
import com.dbmigration.tester.model.DriverEntity;
import com.dbmigration.tester.model.TestCaseEntity;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.util.CryptoService;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.lang.reflect.Constructor;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Properties;
import java.util.logging.Logger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 覆盖元数据探查、工作流助手、SQL 引擎与用例查询性能优化项：
 * #2/#7 预渲染 DML 回滚重载、#4 hasParams 单遍下推、#5 Oracle 字典无 LONG 预取与按需注释、
 * #6 EXPLAIN 线程池懒初始化与停机重入、#8 跨子线程单次缓存命中追踪、#10 Spring @Component 注册、
 * #12 allowExtraTables、#13 单侧优雅降级与取消毒化、#15a 流式分批失败聚类、#15b 精度扩宽分级修正。
 */
class McpPerfAndMetadataFixTest {

  @Test
  void metadataInspectorIsSpringComponentWithAutowiredConstructor() throws Exception {
    assertNotNull(
        McpMetadataInspector.class.getAnnotation(Component.class),
        "McpMetadataInspector must be annotated with @Component");
    Constructor<McpMetadataInspector> ctor =
        McpMetadataInspector.class.getConstructor(JdbcConnectionManager.class);
    assertNotNull(
        ctor.getAnnotation(Autowired.class),
        "Single-arg JdbcConnectionManager constructor must be annotated with @Autowired");
  }

  @Test
  void threadLocalCallCacheHitTracksCrossThreadHitsMissesAndResetsOnEntry() throws Exception {
    String h2Url = "jdbc:h2:mem:meta_tl_hit_" + id() + ";DB_CLOSE_DELAY=-1";
    try (Connection c = DriverManager.getConnection(h2Url);
        Statement st = c.createStatement()) {
      st.execute("CREATE TABLE T_HIT(ID INT PRIMARY KEY, NAME VARCHAR(32))");
    }

    AtomicLong srcEpoch = new AtomicLong(0L);
    AtomicLong tgtEpoch = new AtomicLong(0L);
    JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
    when(mgr.getSourceEpoch("s1")).thenAnswer(inv -> srcEpoch.get());
    when(mgr.getSourceEpoch("t1")).thenAnswer(inv -> tgtEpoch.get());
    when(mgr.connect(anyString())).thenAnswer(inv -> DriverManager.getConnection(h2Url));

    McpMetadataInspector inspector = new McpMetadataInspector(mgr);
    try {
      // Cold dual-side fetch -> misses > 0 -> FALSE
      inspector.handleGetTableMetadata(
          null, jo("sourceId", "s1", "targetId", "t1", "table", "T_HIT"));
      assertEquals(Boolean.FALSE, inspector.consumeLastCallCacheHit());
      assertNull(inspector.consumeLastCallCacheHit(), "consume must clear ThreadLocal");

      // Warm dual-side fetch -> hits > 0, misses == 0 -> TRUE
      inspector.handleGetTableMetadata(
          null, jo("sourceId", "s1", "targetId", "t1", "table", "T_HIT"));
      assertEquals(Boolean.TRUE, inspector.consumeLastCallCacheHit());

      // Bump target epoch only -> 1 hit + 1 miss -> FALSE
      tgtEpoch.incrementAndGet();
      inspector.handleGetTableMetadata(
          null, jo("sourceId", "s1", "targetId", "t1", "table", "T_HIT"));
      assertEquals(Boolean.FALSE, inspector.consumeLastCallCacheHit());

      // Validation failure on next call auto-resets previous unconsumed state
      inspector.handleGetTableMetadata(
          null, jo("sourceId", "s1", "targetId", "t1", "table", "T_HIT"));
      assertThrows(
          IllegalArgumentException.class,
          () -> inspector.handleGetTableMetadata(null, jo()));
      assertNull(
          inspector.consumeLastCallCacheHit(),
          "handleGetTableMetadata entry must reset lastCallCacheHit before validation");
    } finally {
      inspector.shutdown();
    }
  }

  @Test
  void allowExtraTablesPreservesCaseAlignmentAndReferencedSqlTokens() throws Exception {
    String oraUrl = "jdbc:h2:mem:meta_extra_ora_" + id() + ";DB_CLOSE_DELAY=-1";
    String gauUrl = "jdbc:h2:mem:meta_extra_gau_" + id() + ";DB_CLOSE_DELAY=-1";
    try (Connection c1 = DriverManager.getConnection(oraUrl);
        Statement st = c1.createStatement()) {
      st.execute("CREATE SCHEMA SRC_APP");
      st.execute("CREATE TABLE SRC_APP.T_USER(ID INT PRIMARY KEY, NAME VARCHAR(32), UNUSED_COL VARCHAR(16))");
      st.execute("CREATE TABLE T_EXTRA(ID INT PRIMARY KEY, EXTRA_FLAG VARCHAR(8))");
    }
    try (Connection c2 = DriverManager.getConnection(gauUrl);
        Statement st = c2.createStatement()) {
      st.execute("CREATE SCHEMA TGT_APP");
      st.execute("CREATE TABLE TGT_APP.T_USER(ID INT PRIMARY KEY, NAME VARCHAR(32), UNUSED_COL VARCHAR(16))");
      st.execute("CREATE TABLE T_EXTRA(ID INT PRIMARY KEY, EXTRA_FLAG VARCHAR(8))");
    }

    JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
    when(mgr.getSourceEpoch(anyString())).thenReturn(0L);
    when(mgr.connect("ora")).thenAnswer(inv -> DriverManager.getConnection(oraUrl));
    when(mgr.connect("gau")).thenAnswer(inv -> DriverManager.getConnection(gauUrl));

    McpMetadataInspector inspector = new McpMetadataInspector(mgr);
    try {
      JsonObject testCase =
          jo(
              "source", "ora",
              "target", "gau",
              "oldScript", "SELECT id, name FROM SRC_APP.T_USER WHERE id = #{id}",
              "newScript", "SELECT id, name FROM tgt_app.t_user WHERE id = #{id}");

      // Default (allowExtraTables=false) blocks extra table
      IllegalArgumentException ex =
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  inspector.handleGetTableMetadata(
                      testCase, jo("tables", Arrays.asList("SRC_APP.T_USER", "T_EXTRA"))));
      assertTrue(ex.getMessage().contains("仅支持查询当前用例关联表"), ex.getMessage());

      // allowExtraTables=true allows T_EXTRA while keeping T_USER cross-schema alignment & SQL tokens!
      JsonObject res =
          inspector.handleGetTableMetadata(
              testCase,
              jo(
                  "tables", Arrays.asList("SRC_APP.T_USER", "T_EXTRA"),
                  "allowExtraTables", true,
                  "mode", "referenced"));
      JsonArray tables = arr(res, "tables");
      assertEquals(2, tables.size());

      JsonObject userMeta = tables.get(0).getAsJsonObject();
      assertEquals("SRC_APP.T_USER", s(userMeta, "sourceTable"));
      assertEquals("tgt_app.t_user", s(userMeta, "targetTable"));
      assertEquals(3, n(userMeta, "oracleColCount", -1));
      assertEquals(3, n(userMeta, "gaussColCount", -1));
      // Only ID and NAME appear in combinedSql (UNUSED_COL must be excluded in mode="referenced")
      JsonArray refCols = arr(userMeta, "referencedColumns");
      assertEquals(2, refCols.size(), "Must preserve case combinedSql tokens: " + refCols);

      JsonObject extraMeta = tables.get(1).getAsJsonObject();
      assertEquals("T_EXTRA", s(extraMeta, "table"));
      assertEquals(2, n(extraMeta, "oracleColCount", -1));
      assertEquals(2, n(extraMeta, "gaussColCount", -1));
    } finally {
      inspector.shutdown();
    }
  }

  @Test
  void singleSideFailureGracefullyDegradesAndInterruptCancelsStatementAndPoisonsConnection()
      throws Exception {
    String h2Url = "jdbc:h2:mem:meta_degrade_" + id() + ";DB_CLOSE_DELAY=-1";
    try (Connection c = DriverManager.getConnection(h2Url);
        Statement st = c.createStatement()) {
      st.execute("CREATE TABLE T_OK(ID INT PRIMARY KEY, VAL VARCHAR(32))");
    }

    // 1. Source fails (with sensitive password), Target healthy -> partialMetadata=true + sanitized oracleError
    JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
    when(mgr.getSourceEpoch(anyString())).thenReturn(0L);
    when(mgr.connect("ora-bad"))
        .thenThrow(
            new SQLException("ORA-01017 invalid username/password password='topSecret123'"));
    when(mgr.connect("gau-ok")).thenAnswer(inv -> DriverManager.getConnection(h2Url));

    McpMetadataInspector inspector = new McpMetadataInspector(mgr);
    try {
      JsonObject degradedSrc =
          inspector.handleGetTableMetadata(
              null,
              jo("sourceId", "ora-bad", "targetId", "gau-ok", "table", "T_OK", "mode", "diff"));
      assertTrue(b(degradedSrc, "partialMetadata"), "Must flag partialMetadata=true: " + degradedSrc);
      assertTrue(degradedSrc.has("oracleError"), "Must include oracleError: " + degradedSrc);
      assertFalse(degradedSrc.has("gaussError"));
      assertFalse(
          s(degradedSrc, "oracleError").contains("topSecret123"),
          "oracleError must be sanitized: " + s(degradedSrc, "oracleError"));
      assertEquals(0, n(degradedSrc, "oracleColCount", -1));
      assertEquals(2, n(degradedSrc, "gaussColCount", -1));

      // 2. Target fails, Source healthy -> partialMetadata=true + gaussError
      JsonObject degradedTgt =
          inspector.handleGetTableMetadata(
              null,
              jo("sourceId", "gau-ok", "targetId", "ora-bad", "table", "T_OK", "mode", "full"));
      assertTrue(b(degradedTgt, "partialMetadata"));
      assertTrue(degradedTgt.has("gaussError"));
      assertFalse(degradedTgt.has("oracleError"));
      assertEquals(2, arr(obj(degradedTgt, "source"), "columns").size());

      // 3. Single-side failure still throws
      assertThrows(
          Exception.class,
          () -> inspector.handleGetTableMetadata(null, jo("sourceId", "ora-bad", "table", "T_OK")));

      // 4. Both-side failure throws
      assertThrows(
          Exception.class,
          () ->
              inspector.handleGetTableMetadata(
                  null, jo("sourceId", "ora-bad", "targetId", "ora-bad", "table", "T_OK")));
    } finally {
      inspector.shutdown();
    }

    // 5. Caller thread interruption cancels active PreparedStatement and marks pooled Connection poisoned
    final CountDownLatch inExecute = new CountDownLatch(1);
    final AtomicBoolean stmtCancelled = new AtomicBoolean(false);
    final AtomicReference<Connection> pooledConnRef = new AtomicReference<Connection>();

    Connection physicalMockCon = mock(Connection.class);
    DatabaseMetaData fakeMd = mock(DatabaseMetaData.class);
    when(physicalMockCon.getMetaData()).thenReturn(fakeMd);
    when(physicalMockCon.getSchema()).thenReturn("APP");
    when(physicalMockCon.isValid(anyInt())).thenReturn(true);
    when(physicalMockCon.isClosed()).thenReturn(false);
    when(fakeMd.getDatabaseProductName()).thenReturn("Oracle");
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
              inExecute.countDown();
              try {
                Thread.sleep(15_000L);
              } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
              }
              throw new SQLException("cancelled");
            });
    when(physicalMockCon.prepareStatement(anyString())).thenReturn(slowPs);

    SlowOracleTestDriver.NEXT_CONNECTION.set(physicalMockCon);
    DataSourceMapper dsMapper = mock(DataSourceMapper.class);
    DriverMapper drvMapper = mock(DriverMapper.class);
    when(drvMapper.findById("drv-slow"))
        .thenReturn(
            new DriverEntity(
                "drv-slow",
                "SlowOracleTest",
                SlowOracleTestDriver.class.getName(),
                JdbcConnectionManager.BUILTIN_CLASSPATH_FILE,
                "now"));
    when(dsMapper.findById("slow-ora"))
        .thenReturn(
            new DataSourceEntity(
                "slow-ora", "SlowOra", "drv-slow", "source", "jdbc:slowora:test", "sa", "", "now"));

    JdbcConnectionManager realPoolMgr =
        new JdbcConnectionManager(
            dsMapper, drvMapper, mock(CryptoService.class), new MigrationProperties());
    JdbcConnectionManager spyingMgr = mock(JdbcConnectionManager.class);
    when(spyingMgr.getSourceEpoch(anyString())).thenReturn(0L);
    when(spyingMgr.connect("slow-ora"))
        .thenAnswer(
            inv -> {
              Connection realPooled = realPoolMgr.connect("slow-ora");
              pooledConnRef.set(realPooled);
              return realPooled;
            });

    McpMetadataInspector cancelInspector = new McpMetadataInspector(spyingMgr);
    try {
      AtomicReference<Throwable> threadErr = new AtomicReference<Throwable>();
      Thread caller =
          new Thread(
              () -> {
                try {
                  cancelInspector.handleGetTableMetadata(
                      null, jo("sourceId", "slow-ora", "table", "T_SLOW"));
                } catch (Throwable t) {
                  threadErr.set(t);
                }
              });
      caller.start();
      assertTrue(inExecute.await(5, TimeUnit.SECONDS), "Worker must enter executeQuery");
      caller.interrupt();
      caller.join(5000L);
      assertNotNull(threadErr.get(), "Interrupted metadata lookup must abort");
      assertTrue(stmtCancelled.get(), "Must call PreparedStatement.cancel() on interruption");
      assertNotNull(pooledConnRef.get());
      assertTrue(
          JdbcConnectionManager.isPoisoned(pooledConnRef.get()),
          "Must mark active pooled Connection poisoned on interruption");
      assertEquals(
          0,
          realPoolMgr.getIdleCount("slow-ora"),
          "Poisoned connection must not return to idle pool");
    } finally {
      SlowOracleTestDriver.NEXT_CONNECTION.set(null);
      cancelInspector.shutdown();
      realPoolMgr.shutdown();
    }
  }

  @Test
  void oracleDictionarySkipsCommentsAndLongInDiffModeLoadsDefaultsOnDemandAndUpgradesCacheForFullMode()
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

              if (sql.contains("DATA_DEFAULT")) {
                // Supplemental lightweight query for DEFAULT_LENGTH IS NOT NULL
                when(rs.next()).thenReturn(true, false);
                when(rs.getString(1)).thenReturn("T_OPT");
                when(rs.getString(2)).thenReturn("STATUS");
                when(rs.getString(3)).thenReturn("'ACTIVE'");
              } else if (sql.contains("ALL_TAB_COLUMNS")) {
                boolean hasCommentsJoin = sql.contains("ALL_COL_COMMENTS");
                when(rs.next()).thenReturn(true, true, false);
                when(rs.getString(1)).thenReturn("T_OPT", "T_OPT");
                when(rs.getString(2)).thenReturn("ID", "STATUS");
                when(rs.getString(3)).thenReturn("NUMBER", "VARCHAR2");
                when(rs.getInt(4)).thenReturn(22, 16);
                when(rs.getInt(5)).thenReturn(0, 16);
                when(rs.getInt(6)).thenReturn(10, 0);
                when(rs.getInt(7)).thenReturn(0, 0);
                if (hasCommentsJoin) {
                  when(rs.getString(8)).thenReturn("主键ID", "状态编码");
                }
                when(rs.getString(9)).thenReturn("N", "Y");
                // Column 14 is DEFAULT_LENGTH: 0 for ID, 8 for STATUS
                when(rs.getInt(14)).thenReturn(0, 8);
              } else {
                when(rs.next()).thenReturn(true, false);
                when(rs.getString(1)).thenReturn("T_OPT");
                when(rs.getString(2)).thenReturn("ID");
                when(rs.getString(3)).thenReturn("P");
              }
              return ps;
            });

    JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
    when(mgr.getSourceEpoch(anyString())).thenReturn(0L);
    when(mgr.connect("ora-opt")).thenReturn(oraCon);

    McpMetadataInspector inspector = new McpMetadataInspector(mgr);
    try {
      // 1. mode="diff" (includeComments=false): NO ALL_COL_COMMENTS/ALL_TAB_COMMENTS/ALL_MVIEWS/DATA_DEFAULT in main SQL
      JsonObject diffRes =
          inspector.handleGetTableMetadata(
              null, jo("sourceId", "ora-opt", "table", "T_OPT", "mode", "diff"));
      assertEquals(2, n(diffRes, "oracleColCount", -1));
      assertEquals(Boolean.FALSE, inspector.consumeLastCallCacheHit());

      assertTrue(executedSqls.size() >= 3, "Expected main + DATA_DEFAULT + PK/IDX SQLs: " + executedSqls);
      String mainDiffSql = executedSqls.get(0);
      assertFalse(mainDiffSql.contains("ALL_COL_COMMENTS"), "diff mode must skip ALL_COL_COMMENTS: " + mainDiffSql);
      assertFalse(mainDiffSql.contains("ALL_TAB_COMMENTS"), "diff mode must skip ALL_TAB_COMMENTS: " + mainDiffSql);
      assertFalse(mainDiffSql.contains("ALL_MVIEWS"), "diff mode must skip ALL_MVIEWS: " + mainDiffSql);
      assertFalse(mainDiffSql.contains("DATA_DEFAULT"), "main query must never SELECT LONG DATA_DEFAULT: " + mainDiffSql);
      assertTrue(mainDiffSql.contains("DEFAULT_LENGTH"), "main query must check DEFAULT_LENGTH: " + mainDiffSql);

      // Verify supplemental DATA_DEFAULT query populated STATUS default value
      JsonArray onlyInOra = arr(diffRes, "onlyInOracle");
      assertEquals("'ACTIVE'", s(onlyInOra.get(1).getAsJsonObject(), "default"));

      // 2. Second diff call hits cache (0 extra SQL)
      int sqlCountAfterDiff1 = executedSqls.size();
      inspector.handleGetTableMetadata(
          null, jo("sourceId", "ora-opt", "table", "T_OPT", "mode", "diff"));
      assertEquals(sqlCountAfterDiff1, executedSqls.size(), "2nd diff call must hit cache");
      assertEquals(Boolean.TRUE, inspector.consumeLastCallCacheHit());

      // 3. Subsequent mode="full" (includeComments=true) sees commentsLoaded==false -> reloads WITH comments!
      JsonObject fullRes =
          inspector.handleGetTableMetadata(
              null, jo("sourceId", "ora-opt", "table", "T_OPT", "mode", "full"));
      assertEquals(Boolean.FALSE, inspector.consumeLastCallCacheHit());
      assertTrue(executedSqls.size() > sqlCountAfterDiff1, "Must reload Oracle metadata when includeComments=true");
      String fullMainSql = executedSqls.get(sqlCountAfterDiff1);
      assertTrue(fullMainSql.contains("ALL_COL_COMMENTS"), "full mode must join ALL_COL_COMMENTS: " + fullMainSql);
      assertFalse(fullMainSql.contains("DATA_DEFAULT"), "full mode main query must still avoid LONG DATA_DEFAULT");

      JsonArray fullCols = arr(obj(fullRes, "source"), "columns");
      assertEquals("主键ID", s(fullCols.get(0).getAsJsonObject(), "comment"));
      assertEquals("状态编码", s(fullCols.get(1).getAsJsonObject(), "comment"));
      assertEquals("'ACTIVE'", s(fullCols.get(1).getAsJsonObject(), "default"));

      // 4. Subsequent mode="full" hits upgraded cache (commentsLoaded==true -> 0 extra SQL!)
      int sqlCountAfterFull1 = executedSqls.size();
      inspector.handleGetTableMetadata(
          null, jo("sourceId", "ora-opt", "table", "T_OPT", "mode", "full"));
      assertEquals(sqlCountAfterFull1, executedSqls.size(), "2nd full call must hit upgraded cache");
      assertEquals(Boolean.TRUE, inspector.consumeLastCallCacheHit());
    } finally {
      inspector.shutdown();
    }
  }

  @Test
  void compareTypesDowngradesTimestampAndNumericScaleWidening() {
    // 1. TIMESTAMP(3) -> timestamp(6): safe widening -> DIALECT_EQUIVALENT / info
    McpMetadataInspector.TypeCompareResult tsWiden =
        McpMetadataInspector.compareTypes(
            new McpMetadataInspector.ColMeta("C", "TIMESTAMP(3)", ""),
            new McpMetadataInspector.ColMeta("c", "timestamp(6) without time zone", ""));
    assertEquals(McpMetadataInspector.DiffCategory.DIALECT_EQUIVALENT, tsWiden.category);
    assertEquals("info", tsWiden.severity);

    // 2. TIMESTAMP(6) -> timestamp(3): still PRECISION_SHRINK / warning
    McpMetadataInspector.TypeCompareResult tsShrink =
        McpMetadataInspector.compareTypes(
            new McpMetadataInspector.ColMeta("C", "TIMESTAMP(6)", ""),
            new McpMetadataInspector.ColMeta("c", "timestamp(3)", ""));
    assertEquals(McpMetadataInspector.DiffCategory.PRECISION_SHRINK, tsShrink.category);
    assertEquals("warning", tsShrink.severity);

    // 3. TIMESTAMPTZ(2) -> timestamptz(6): safe widening -> DIALECT_EQUIVALENT / info
    McpMetadataInspector.TypeCompareResult tzWiden =
        McpMetadataInspector.compareTypes(
            new McpMetadataInspector.ColMeta("C", "TIMESTAMP(2) WITH TIME ZONE", ""),
            new McpMetadataInspector.ColMeta("c", "timestamp(6) with time zone", ""));
    assertEquals(McpMetadataInspector.DiffCategory.DIALECT_EQUIVALENT, tzWiden.category);
    assertEquals("info", tzWiden.severity);

    // 4. NUMBER(10,2) -> numeric(14,4) (scale widened, int digits 8 -> 10): PRECISION_WIDEN / warning (not high!)
    McpMetadataInspector.TypeCompareResult numWiden =
        McpMetadataInspector.compareTypes(
            new McpMetadataInspector.ColMeta("AMT", "NUMBER(10,2)", ""),
            new McpMetadataInspector.ColMeta("amt", "numeric(14,4)", ""));
    assertEquals(McpMetadataInspector.DiffCategory.PRECISION_WIDEN, numWiden.category);
    assertEquals("warning", numWiden.severity);

    // 5. NUMBER(10,2) -> numeric(10,4) (int digits shrank 8 -> 6): PRECISION_SHRINK / warning
    McpMetadataInspector.TypeCompareResult numIntShrink =
        McpMetadataInspector.compareTypes(
            new McpMetadataInspector.ColMeta("AMT", "NUMBER(10,2)", ""),
            new McpMetadataInspector.ColMeta("amt", "numeric(10,4)", ""));
    assertEquals(McpMetadataInspector.DiffCategory.PRECISION_SHRINK, numIntShrink.category);
    assertEquals("warning", numIntShrink.severity);

    // 6. NUMBER(10,4) -> numeric(10,2) (scale shrank 4 -> 2): PRECISION_SHRINK / warning
    McpMetadataInspector.TypeCompareResult numScaleShrink =
        McpMetadataInspector.compareTypes(
            new McpMetadataInspector.ColMeta("AMT", "NUMBER(10,4)", ""),
            new McpMetadataInspector.ColMeta("amt", "numeric(10,2)", ""));
    assertEquals(McpMetadataInspector.DiffCategory.PRECISION_SHRINK, numScaleShrink.category);
    assertEquals("warning", numScaleShrink.severity);
  }

  @Test
  void workflowHelpersShutdownIsCleanAndReentrant() throws Exception {
    String h2Url = "jdbc:h2:mem:wf_shut_" + id() + ";DB_CLOSE_DELAY=-1";
    JdbcConnectionManager mgr = mock(JdbcConnectionManager.class);
    when(mgr.connect("s1")).thenAnswer(inv -> DriverManager.getConnection(h2Url));
    MyBatisSqlRenderer renderer = new MyBatisSqlRenderer();

    JsonObject first =
        McpWorkflowHelpers.renderAndExplain(
            renderer,
            mgr,
            null,
            null,
            jo("side", "source", "sourceId", "s1", "sql", "SELECT 1", "explain", true));
    assertTrue(first.has("oracleExplain"), first.toString());

    // Shutdown pool cleanly
    McpWorkflowHelpers.shutdown();

    // Subsequent call lazily re-initializes executor without RejectedExecutionException
    JsonObject second =
        McpWorkflowHelpers.renderAndExplain(
            renderer,
            mgr,
            null,
            null,
            jo("side", "source", "sourceId", "s1", "sql", "SELECT 1", "explain", true));
    assertTrue(second.has("oracleExplain"), second.toString());
    McpWorkflowHelpers.shutdown();
  }

  @Test
  void analyzeFailedRunsStreams50ItemBatchesAndFindsFilteredTargetsBeyond500() {
    List<JsonObject> summaries = new ArrayList<JsonObject>(700);
    final Map<String, JsonObject> fullStore = new LinkedHashMap<String, JsonObject>(700 * 2);

    // First 550 runs: Oracle ORA-00942
    for (int i = 1; i <= 550; i++) {
      String rid = "run-ora-" + i;
      String err = "ORA-00942: table or view does not exist at line " + i;
      JsonObject summary =
          jo(
              "id", rid,
              "caseId", "case-ora-" + i,
              "service", "svc-stream",
              "status", "执行失败",
              "side", "Oracle",
              "stored", true,
              "brief", "Oracle · " + err);
      JsonObject full = summary.deepCopy();
      full.addProperty("error", err);
      summaries.add(summary);
      fullStore.put(rid, full);
    }

    // Runs 551..690: GaussDB function incompatibility (beyond old 500 cap!), with summary MISSING side field on 10 of them
    for (int i = 1; i <= 140; i++) {
      String rid = "run-gau-" + i;
      String err =
          "org.opengauss.util.PSQLException: ERROR: function nvl2(text, text, text) does not exist Position: "
              + i;
      JsonObject summary =
          jo(
              "id", rid,
              "caseId", "case-gau-" + i,
              "service", "svc-stream",
              "status", "执行失败",
              "stored", true,
              "brief", err);
      if (i > 10) {
        summary.addProperty("side", "GaussDB");
      }
      JsonObject full = summary.deepCopy();
      full.addProperty("side", "GaussDB");
      full.addProperty("error", err);
      summaries.add(summary);
      fullStore.put(rid, full);
    }

    final AtomicInteger maxBatchSeen = new AtomicInteger(0);
    final AtomicInteger batchCalls = new AtomicInteger(0);
    StateService mockState = mock(StateService.class);
    when(mockState.getFullRunMapByIds(anyCollection()))
        .thenAnswer(
            inv -> {
              @SuppressWarnings("unchecked")
              Collection<String> ids = (Collection<String>) inv.getArgument(0);
              batchCalls.incrementAndGet();
              maxBatchSeen.accumulateAndGet(ids.size(), Math::max);
              Map<String, JsonObject> chunk = new LinkedHashMap<String, JsonObject>();
              for (String rid : ids) {
                JsonObject found = fullStore.get(rid);
                if (found != null) {
                  chunk.put(rid, found);
                }
              }
              return chunk;
            });

    // 1. Category filter scans past 500 (up to 1500) in <=50-item streaming batches and finds ALL 140 targets!
    JsonObject catFiltered =
        McpWorkflowHelpers.analyzeFailedRuns(
            summaries,
            mockState,
            "svc-stream",
            "",
            "函数不兼容",
            "",
            "",
            "",
            "",
            "clusters",
            false,
            20,
            0);
    assertEquals(140, n(catFiltered, "totalFailed", -1), "Must find all 140 matches beyond index 500");
    assertTrue(maxBatchSeen.get() <= 50, "Each batch must load <= 50 full runs, saw " + maxBatchSeen.get());
    assertTrue(batchCalls.get() >= 14, "Expected streaming batches of 50 across 690 runs, calls=" + batchCalls.get());

    // 2. failedSide="gauss" pre-filters Oracle-known summaries while NOT dropping summaries missing side!
    batchCalls.set(0);
    maxBatchSeen.set(0);
    JsonObject sideFiltered =
        McpWorkflowHelpers.analyzeFailedRuns(
            summaries,
            mockState,
            "svc-stream",
            "",
            "",
            "",
            "gauss",
            "",
            "",
            "clusters",
            false,
            20,
            0);
    assertEquals(
        140,
        n(sideFiltered, "totalFailed", -1),
        "Must keep all 140 GaussDB runs including 10 whose summary lacked side field");
    assertEquals(3, batchCalls.get(), "Pre-filtering 550 known-Oracle runs leaves 140 -> 3 batches of 50");
    assertTrue(maxBatchSeen.get() <= 50);
  }

  @Test
  void runDmlRollbackStrictPreRenderedOverloadAvoidsDoubleRenderAndStillEnforcesGuards()
      throws Exception {
    String dbA = "jdbc:h2:mem:dml_pre_a_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    String dbZ = "jdbc:h2:mem:dml_pre_z_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    try (Connection cA = DriverManager.getConnection(dbA, "sa", "");
        Connection cZ = DriverManager.getConnection(dbZ, "sa", "")) {
      for (Connection c : new Connection[] {cA, cZ}) {
        try (Statement st = c.createStatement()) {
          st.execute("CREATE TABLE t_rb(id INT PRIMARY KEY, val VARCHAR(32))");
          st.execute("INSERT INTO t_rb VALUES (1, 'orig')");
        }
      }
    }

    JdbcConnectionManager connMgr = mock(JdbcConnectionManager.class);
    StateService stateSvc = mock(StateService.class);
    when(connMgr.connect("src")).thenAnswer(inv -> DriverManager.getConnection(dbA, "sa", ""));
    when(connMgr.connect("tgt")).thenAnswer(inv -> DriverManager.getConnection(dbZ, "sa", ""));
    when(stateSvc.getItem("sources", "src")).thenReturn(jo("id", "src", "url", dbA, "user", "sa"));
    when(stateSvc.getItem("sources", "tgt")).thenReturn(jo("id", "tgt", "url", dbZ, "user", "sa"));

    MyBatisSqlRenderer realRenderer = new MyBatisSqlRenderer();
    MyBatisSqlRenderer spyRenderer = spy(realRenderer);
    BoundSqlResult preOld =
        realRenderer.render("UPDATE t_rb SET val = #{v} WHERE id = #{id}", jo("v", "changed", "id", 1), false);
    BoundSqlResult preNew =
        realRenderer.render("UPDATE t_rb SET val = #{v} WHERE id = #{id}", jo("v", "changed", "id", 1), false);

    SqlExecutionEngine engine =
        new SqlExecutionEngine(
            new MigrationProperties(),
            spyRenderer,
            new ResultComparator(),
            new DmlVerifier(),
            connMgr,
            stateSvc,
            mock(SqlParameterSampler.class));
    try {
      JsonObject req =
          jo(
              "source", "src",
              "target", "tgt",
              "keys", "id",
              "oldScript", "UPDATE t_rb SET val = #{v} WHERE id = #{id}",
              "newScript", "UPDATE t_rb SET val = #{v} WHERE id = #{id}",
              "params", jo("v", "changed", "id", 1),
              "commit", true); // must be forced to false!

      JsonObject res = engine.runDmlRollbackStrict(req, preOld, preNew);
      assertEquals("测试通过", s(res, "status"), res.toString());
      assertFalse(b(res, "oracleCommitted"));
      assertFalse(b(res, "gaussCommitted"));
      // Zero render calls inside engine!
      verify(spyRenderer, never()).render(anyString(), any(JsonObject.class));
      verify(spyRenderer, never()).render(anyString(), any(JsonObject.class), anyBoolean());

      // Verify DB stayed rolled back ('orig')
      try (Connection cA = DriverManager.getConnection(dbA, "sa", "");
          Statement st = cA.createStatement();
          ResultSet rs = st.executeQuery("SELECT val FROM t_rb WHERE id = 1")) {
        assertTrue(rs.next());
        assertEquals("orig", rs.getString(1));
      }

      // WHERE-less pre-rendered UPDATE is still hard-blocked
      BoundSqlResult unsafeOld = realRenderer.render("UPDATE t_rb SET val = 'bad'", jo(), false);
      BoundSqlResult unsafeNew = realRenderer.render("UPDATE t_rb SET val = 'bad'", jo(), false);
      IllegalArgumentException ex =
          assertThrows(
              IllegalArgumentException.class,
              () -> engine.runDmlRollbackStrict(req, unsafeOld, unsafeNew));
      assertTrue(ex.getMessage().contains("WHERE"), ex.getMessage());
    } finally {
      engine.shutdown();
    }
  }

  @Test
  void queryCasesForMcpPushesDownHasParamsSinglePassAndHandlesEdgeCases() {
    TestCaseMapper tcMapper = mock(TestCaseMapper.class);
    List<TestCaseEntity> rows = new ArrayList<TestCaseEntity>();

    // Ordered oldest -> newest; queryCasesForMcp returns newest -> oldest
    rows.add(makeCaseEntity("c1", "svc-a", "待验证", true, "SELECT * FROM t WHERE id = #{id}", jo("id", 1)));
    rows.add(makeCaseEntity("c2", "svc-a", "待验证", true, "SELECT * FROM t", jo()));
    rows.add(makeCaseEntity("c3", "svc-a", "参数已就绪", false, "UPDATE t SET x = #{x} WHERE id = 1", jo("x", 9)));
    // Missing "params" field altogether
    JsonObject noParamsPayload =
        jo("id", "c4", "name", "case-c4", "service", "svc-a", "status", "待验证", "pending", true, "oldScript", "SELECT 1", "newScript", "SELECT 1");
    rows.add(new TestCaseEntity("c4", 4L, G_COMPACT.toJson(noParamsPayload), "svc-a", "待验证", true, "", "", "now"));
    // Adversarial nested {"params":{"params":{}}} -> non-empty outer params!
    JsonObject nestedParams = jo("params", jo());
    rows.add(makeCaseEntity("c5", "svc-a", "待验证", true, "SELECT * FROM t WHERE a = #{a}", nestedParams));

    when(tcMapper.queryCasesAll("svc-a", null, null, null)).thenReturn(rows);

    StateService stateService =
        new StateService(
            mock(DriverMapper.class),
            mock(DataSourceMapper.class),
            mock(RepoMapper.class),
            tcMapper,
            mock(TestRunMapper.class),
            mock(ApiCaseMapper.class),
            mock(BatchMapper.class),
            mock(PresetMapper.class),
            mock(CryptoService.class),
            mock(JdbcConnectionManager.class),
            new MigrationProperties());

    // 1. scope="all", hasParams=true -> [c5, c3, c1] (3 total, single queryCasesAll call!)
    JsonObject allWithParams =
        stateService.queryCasesForMcp("svc-a", "all", null, null, null, Boolean.TRUE, 0, 2);
    assertEquals(3, n(allWithParams, "total", -1));
    assertTrue(b(allWithParams, "hasMore"));
    assertEquals(2, arr(allWithParams, "items").size());
    assertEquals("c5", s(arr(allWithParams, "items").get(0).getAsJsonObject(), "id"));
    assertEquals("c3", s(arr(allWithParams, "items").get(1).getAsJsonObject(), "id"));

    // Page 2
    JsonObject allWithParamsP2 =
        stateService.queryCasesForMcp("svc-a", "all", null, null, null, Boolean.TRUE, 2, 2);
    assertEquals(3, n(allWithParamsP2, "total", -1));
    assertFalse(b(allWithParamsP2, "hasMore"));
    assertEquals(1, arr(allWithParamsP2, "items").size());
    assertEquals("c1", s(arr(allWithParamsP2, "items").get(0).getAsJsonObject(), "id"));

    // 2. scope="pending", hasParams=false -> [c4, c2]
    JsonObject pendingNoParams =
        stateService.queryCasesForMcp("svc-a", "pending", null, null, null, Boolean.FALSE, 0, 10);
    assertEquals(2, n(pendingNoParams, "total", -1));
    assertEquals("c4", s(arr(pendingNoParams, "items").get(0).getAsJsonObject(), "id"));
    assertEquals("c2", s(arr(pendingNoParams, "items").get(1).getAsJsonObject(), "id"));

    // 3. scope="all", kind="DML", hasParams=true -> [c3]
    JsonObject dmlWithParams =
        stateService.queryCasesForMcp("svc-a", "all", null, null, "DML", Boolean.TRUE, 0, 10);
    assertEquals(1, n(dmlWithParams, "total", -1));
    assertEquals("c3", s(arr(dmlWithParams, "items").get(0).getAsJsonObject(), "id"));

    // 4. Backward-compatible 7-arg overload delegates cleanly
    JsonObject legacyPending =
        stateService.queryCasesForMcp("svc-a", "pending", null, null, null, 0, 10);
    assertEquals(4, n(legacyPending, "total", -1));
  }

  private static TestCaseEntity makeCaseEntity(
      String idVal,
      String service,
      String status,
      boolean pending,
      String sql,
      JsonObject params) {
    JsonObject payload =
        jo(
            "id", idVal,
            "name", "case-" + idVal,
            "service", service,
            "status", status,
            "pending", pending,
            "oldScript", sql,
            "newScript", sql,
            "params", params);
    return new TestCaseEntity(
        idVal, null, G_COMPACT.toJson(payload), service, status, pending, "", "", "now");
  }

  public static class SlowOracleTestDriver implements Driver {
    static final AtomicReference<Connection> NEXT_CONNECTION = new AtomicReference<Connection>();

    @Override
    public Connection connect(String url, Properties info) throws SQLException {
      if (!acceptsURL(url)) {
        return null;
      }
      return NEXT_CONNECTION.get();
    }

    @Override
    public boolean acceptsURL(String url) {
      return url != null && url.startsWith("jdbc:slowora:");
    }

    @Override
    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
      return new DriverPropertyInfo[0];
    }

    @Override
    public int getMajorVersion() {
      return 1;
    }

    @Override
    public int getMinorVersion() {
      return 0;
    }

    @Override
    public boolean jdbcCompliant() {
      return false;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
      throw new SQLFeatureNotSupportedException();
    }
  }
}
