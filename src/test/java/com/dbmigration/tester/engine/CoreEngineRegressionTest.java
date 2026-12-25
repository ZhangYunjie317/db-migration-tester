package com.dbmigration.tester.engine;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.SqlParameterSampler.Plan;
import com.dbmigration.tester.model.BoundSqlResult;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Repository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Targeted regression tests for the 5 Core Engine fixes:
 * 1. SqlExecutionEngine.connectPair connection leak prevention on interruption/peer failure
 * 2. MyBatisSqlRenderer standalone CDATA wrapping
 * 3. SqlParameterSampler TO_DATE datetime format masks
 * 4. SqlParameterSampler Oracle inline-view ROWNUM pagination unwrapping
 * 5. GitScanEngine localized MissingObjectException handling
 */
class CoreEngineRegressionTest {

  @TempDir Path tempDir;

  // --- Defect 1: connectPair connection leak on interruption / peer failure ---

  @Test
  void connectPairClosesLateConnectionWhenPeerFailsFast() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      final CountDownLatch targetStarted = new CountDownLatch(1);
      final CountDownLatch releaseTarget = new CountDownLatch(1);
      final CountDownLatch targetClosed = new CountDownLatch(1);
      final AtomicBoolean closedFlag = new AtomicBoolean(false);

      final Connection targetConn = mock(Connection.class);
      doAnswer(
              inv -> {
                closedFlag.set(true);
                targetClosed.countDown();
                return null;
              })
          .when(targetConn)
          .close();

      JdbcConnectionManager cm = mock(JdbcConnectionManager.class);
      when(cm.connect("src"))
          .thenAnswer(
              inv -> {
                targetStarted.await(5, TimeUnit.SECONDS);
                throw new SQLException("Oracle connection refused");
              });
      when(cm.connect("tgt"))
          .thenAnswer(
              inv -> {
                targetStarted.countDown();
                // Simulate JDBC connect ignoring thread interrupt and returning later
                try {
                  releaseTarget.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                  releaseTarget.await(5, TimeUnit.SECONDS);
                }
                return targetConn;
              });

      SQLException ex =
          assertThrows(
              SQLException.class,
              () -> SqlExecutionEngine.connectPair(pool, cm, "src", "tgt", false));
      assertTrue(ex.getMessage().contains("Oracle connection refused"));

      releaseTarget.countDown();
      assertTrue(
          targetClosed.await(5, TimeUnit.SECONDS),
          "Abandoned peer connection opened after failure must be closed immediately");
      assertTrue(closedFlag.get());
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void connectPairClosesBothConnectionsWhenCallerInterrupted() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      final CountDownLatch bothConnecting = new CountDownLatch(2);
      final CountDownLatch releaseConnects = new CountDownLatch(1);
      final CountDownLatch bothClosed = new CountDownLatch(2);
      final AtomicBoolean closedA = new AtomicBoolean(false);
      final AtomicBoolean closedZ = new AtomicBoolean(false);

      final Connection connA = mock(Connection.class);
      final Connection connZ = mock(Connection.class);
      doAnswer(
              inv -> {
                if (closedA.compareAndSet(false, true)) {
                  bothClosed.countDown();
                }
                return null;
              })
          .when(connA)
          .close();
      doAnswer(
              inv -> {
                if (closedZ.compareAndSet(false, true)) {
                  bothClosed.countDown();
                }
                return null;
              })
          .when(connZ)
          .close();

      JdbcConnectionManager cm = mock(JdbcConnectionManager.class);
      when(cm.connect("src"))
          .thenAnswer(
              inv -> {
                bothConnecting.countDown();
                try {
                  releaseConnects.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                  releaseConnects.await(5, TimeUnit.SECONDS);
                }
                return connA;
              });
      when(cm.connect("tgt"))
          .thenAnswer(
              inv -> {
                bothConnecting.countDown();
                try {
                  releaseConnects.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                  releaseConnects.await(5, TimeUnit.SECONDS);
                }
                return connZ;
              });

      final AtomicReference<Throwable> thrown = new AtomicReference<Throwable>();
      Thread caller =
          new Thread(
              new Runnable() {
                @Override
                public void run() {
                  try {
                    SqlExecutionEngine.connectPair(pool, cm, "src", "tgt", false);
                  } catch (Throwable t) {
                    thrown.set(t);
                  }
                }
              });
      caller.start();
      assertTrue(bothConnecting.await(5, TimeUnit.SECONDS));
      caller.interrupt();
      caller.join(5000);
      assertFalse(caller.isAlive(), "Caller should return promptly upon interruption");
      assertTrue(thrown.get() instanceof InterruptedException);

      releaseConnects.countDown();
      assertTrue(
          bothClosed.await(5, TimeUnit.SECONDS),
          "Both abandoned connections must be closed after caller interruption");
      assertTrue(closedA.get());
      assertTrue(closedZ.get());
    } finally {
      pool.shutdownNow();
    }
  }

  // --- Defect 2: Standalone <![CDATA[ ... ]]> MyBatis rendering ---

  @Test
  void rendersStandaloneCdataWithoutOtherMyBatisTags() {
    MyBatisSqlRenderer renderer = new MyBatisSqlRenderer();
    String sqlWithParam = "SELECT ID FROM T WHERE AMT <![CDATA[ <= ]]> #{maxAmt}";

    String wrapped = MyBatisSqlRenderer.ensureScriptWrapper(sqlWithParam);
    assertTrue(wrapped.startsWith("<script>") && wrapped.endsWith("</script>"), wrapped);

    BoundSqlResult bound = renderer.render(sqlWithParam, jo("maxAmt", 500));
    assertFalse(bound.sql.contains("CDATA"), bound.sql);
    assertEquals("SELECT ID FROM T WHERE AMT <= ?", bound.sql.replaceAll("\\s+", " "));
    assertEquals(Collections.singletonList("maxAmt"), bound.names);
    assertEquals(1, bound.values.size());
    assertEquals(500, ((Number) bound.values.get(0)).intValue());
    assertTrue(bound.missing.isEmpty());

    BoundSqlResult literalOnly =
        renderer.render("SELECT ID FROM T WHERE AMT <![CDATA[ <= ]]> 100", new JsonObject());
    assertFalse(literalOnly.sql.contains("CDATA"), literalOnly.sql);
    assertEquals("SELECT ID FROM T WHERE AMT <= 100", literalOnly.sql.replaceAll("\\s+", " "));
    assertTrue(literalOnly.missing.isEmpty());
  }

  // --- Defect 3: TO_DATE datetime format masks in SqlParameterSampler ---

  @Test
  void samplerSupportsAllToDateDatetimeFormatMasksAndRangeShifts() {
    MyBatisSqlRenderer renderer = new MyBatisSqlRenderer();
    JsonObject seed =
        jo(
            "t1", "x",
            "t2", "x",
            "d1", "x",
            "t3", "x",
            "t4", "x");
    String sql =
        "SELECT ID FROM T WHERE "
            + "C1 >= TO_DATE(#{t1}, 'YYYY-MM-DD HH24:MI:SS') "
            + "AND C2 = TO_DATE(#{t2}, 'YYYY-MM-DD HH24:MI:SS') "
            + "AND C3 <= TO_DATE(#{d1}, 'YYYY/MM/DD') "
            + "AND C4 = TO_DATE(#{t3}, 'YYYY/MM/DD HH24:MI:SS') "
            + "AND C5 >= TO_DATE(#{t4}, 'YYYYMMDDHH24MISS')";
    Plan plan = new Plan(renderer.render(sql, seed));

    JsonArray row = new JsonArray();
    row.add("2026-04-10 14:30:45");
    row.add("2026-04-10 14:30:45.123");
    row.add("2026-04-10");
    row.add("2026-04-10 08:05:09");
    row.add("2026-04-10 23:59:59");

    JsonObject filled = plan.fill(row, new JsonObject(), new JsonObject());
    assertEquals("2026-04-09 14:30:45", s(filled, "t1"));
    assertEquals("2026-04-10 14:30:45", s(filled, "t2"));
    assertEquals("2026/04/11", s(filled, "d1"));
    assertEquals("2026/04/10 08:05:09", s(filled, "t3"));
    assertEquals("20260409235959", s(filled, "t4"));

    // Unsupported format mask must still fail clearly
    BoundSqlResult unsupported =
        renderer.render(
            "SELECT ID FROM T WHERE C1 = TO_DATE(#{d}, 'DD-MON-YYYY')", jo("d", "x"));
    assertThrows(IllegalArgumentException.class, () -> new Plan(unsupported));
  }

  // --- Defect 4: Oracle inline-view ROWNUM pagination in SqlParameterSampler ---

  @Test
  void samplerUnwrapsOracleInlineViewRownumPaginationAndSamplesInnerAndOuterParams()
      throws Exception {
    MyBatisSqlRenderer renderer = new MyBatisSqlRenderer();
    String oracleSql =
        "SELECT * FROM (SELECT ID, KIND FROM T WHERE KIND = #{kind} ORDER BY ID) "
            + "WHERE ROWNUM <= #{limit}";
    BoundSqlResult seedBound = renderer.render(oracleSql, jo("kind", "x", "limit", 1));
    Plan plan = new Plan(seedBound);

    assertEquals(Collections.singletonList("kind"), plan.names);
    assertTrue(plan.defaults.containsKey("limit"));
    assertEquals(20, plan.defaults.get("limit").getAsInt());
    assertTrue(plan.sample.sql.toUpperCase().contains("FROM T"), plan.sample.sql);

    JsonArray sampleRow = new JsonArray();
    sampleRow.add("VIP");
    JsonObject filled = plan.fill(sampleRow, new JsonObject(), new JsonObject());
    assertEquals("VIP", s(filled, "kind"));
    assertEquals(20, filled.get("limit").getAsInt());

    // 3-level Oracle ROWNUM pagination (ROWNUM rn + rn > #{startRow})
    String threeLevelSql =
        "SELECT * FROM ("
            + "SELECT t.*, ROWNUM rn FROM ("
            + "SELECT ID, KIND FROM T WHERE KIND = #{kind} ORDER BY ID"
            + ") t WHERE ROWNUM <= #{endRow}"
            + ") WHERE rn > #{startRow}";
    Plan threeLevelPlan =
        new Plan(renderer.render(threeLevelSql, jo("kind", "x", "endRow", 1, "startRow", 0)));
    assertEquals(Collections.singletonList("kind"), threeLevelPlan.names);
    assertEquals(20, threeLevelPlan.defaults.get("endRow").getAsInt());
    assertEquals(0, threeLevelPlan.defaults.get("startRow").getAsInt());

    // End-to-end verification against H2 (Oracle mode)
    String dbA = "jdbc:h2:mem:rn_a_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=Oracle;DB_CLOSE_DELAY=-1";
    String dbZ = "jdbc:h2:mem:rn_z_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=Oracle;DB_CLOSE_DELAY=-1";
    try (Connection ca = DriverManager.getConnection(dbA, "sa", "");
        Connection cz = DriverManager.getConnection(dbZ, "sa", "");
        Statement sa = ca.createStatement();
        Statement sz = cz.createStatement()) {
      sa.execute("CREATE TABLE T (ID INT PRIMARY KEY, KIND VARCHAR(32))");
      sa.execute("INSERT INTO T VALUES (1, 'GOLD'), (2, 'SILVER')");
      sz.execute("CREATE TABLE T (ID INT PRIMARY KEY, KIND VARCHAR(32))");
      sz.execute("INSERT INTO T VALUES (1, 'GOLD'), (2, 'SILVER')");

      JdbcConnectionManager cm = mock(JdbcConnectionManager.class);
      when(cm.connect("ora")).thenAnswer(inv -> DriverManager.getConnection(dbA, "sa", ""));
      when(cm.connect("gs")).thenAnswer(inv -> DriverManager.getConnection(dbZ, "sa", ""));

      StateService stateService = mock(StateService.class);
      when(stateService.getPresetDefaults(any(JsonObject.class))).thenReturn(new JsonObject());

      SqlParameterSampler sampler =
          new SqlParameterSampler(
              new MigrationProperties(), renderer, new DmlVerifier(), cm, stateService);
      try {
        JsonObject caseObj =
            jo(
                "source", "ora",
                "target", "gs",
                "oldScript", oracleSql,
                "newScript", oracleSql,
                "params", new JsonObject());
        JsonObject generated = sampler.generate(caseObj, 1, null);
        JsonArray candidates = arr(generated, "candidates");
        assertFalse(candidates.isEmpty());
        JsonObject first = candidates.get(0).getAsJsonObject();
        assertTrue(b(first, "sampled"), "Expected sampled=true, got: " + generated);
        JsonObject params = obj(first, "params");
        assertTrue(params.has("kind") && !s(params, "kind").isEmpty(), "Missing kind: " + params);
        assertEquals(20, params.get("limit").getAsInt());
      } finally {
        sampler.shutdown();
      }
    }
  }

  // --- Defect 5: Localized MissingObjectException in GitScanEngine ---

  @Test
  void gitScanEngineLocalizesMissingCommitObjectException() throws Exception {
    Path repoDir = tempDir.resolve("missing-commit-repo");
    Files.createDirectories(repoDir);
    Path sampleFile = repoDir.resolve("src/main/resources/DemoMapper.xml");
    Files.createDirectories(sampleFile.getParent());
    Files.write(
        sampleFile,
        "<mapper namespace=\"demo\"><select id=\"q\">SELECT 1</select></mapper>"
            .getBytes(StandardCharsets.UTF_8));

    String missingSha = "deadbeefdeadbeefdeadbeefdeadbeefdeadbeef";
    GitScanEngine engine = new GitScanEngine(new MigrationProperties());
    try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
      git.add().addFilepattern(".").call();
      git.commit().setAuthor("Tester", "t@corp.local").setMessage("init").call();

      Repository repo = git.getRepository();

      // 1. openSnapshot
      IllegalArgumentException e1 =
          assertThrows(
              IllegalArgumentException.class,
              () -> engine.openSnapshot(repo, missingSha, false, null, null, null));
      assertEquals("无法解析 Commit " + missingSha, e1.getMessage());

      // 2. diffChangedBlobs (via diffChangedPaths)
      IllegalArgumentException e2 =
          assertThrows(
              IllegalArgumentException.class,
              () -> engine.diffChangedPaths(repo, missingSha, "HEAD"));
      assertEquals("无法解析 Commit " + missingSha, e2.getMessage());

      // 3. openDualSnapshot (direct invocation via reflection)
      Method openDual =
          GitScanEngine.class.getDeclaredMethod(
              "openDualSnapshot",
              Repository.class,
              String.class,
              String.class,
              boolean.class,
              Set.class,
              BooleanSupplier.class,
              Consumer.class,
              Consumer.class);
      openDual.setAccessible(true);
      InvocationTargetException ite =
          assertThrows(
              InvocationTargetException.class,
              () ->
                  openDual.invoke(
                      engine,
                      repo,
                      "HEAD",
                      missingSha,
                      false,
                      Collections.<String>emptySet(),
                      null,
                      null,
                      null));
      assertTrue(ite.getCause() instanceof IllegalArgumentException);
      assertEquals("无法解析 Commit " + missingSha, ite.getCause().getMessage());
    } finally {
      engine.shutdown();
    }
  }
}
