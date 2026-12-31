package com.dbmigration.tester;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.*;

import com.dbmigration.tester.config.DataDirInitializer;
import com.dbmigration.tester.mapper.DriverMapper;
import com.dbmigration.tester.mapper.TaskMapper;
import com.dbmigration.tester.model.AsyncTaskEntity;
import com.dbmigration.tester.model.DriverEntity;
import com.dbmigration.tester.model.TaskScanFileEntity;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.service.TaskService;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class CleanupAndPaginationTest {

    private static final DateTimeFormatter RUN_TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @TempDir
    static Path tempDir;

    private static DataSource staticDataSource;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        Path dataDir = tempDir.resolve("data").toAbsolutePath().normalize();
        String forward = dataDir.toString().replace('\\', '/');
        registry.add("migration.data-dir", () -> dataDir.toString());
        registry.add(
                "spring.datasource.url",
                () -> "jdbc:h2:file:" + forward + "/platform;DB_CLOSE_DELAY=0;MODE=Regular");
    }

    @Autowired
    private StateService stateService;

    @Autowired
    private TaskService taskService;

    @Autowired
    private TaskMapper taskMapper;

    @Autowired
    private DriverMapper driverMapper;

    @Autowired
    private DataSource dataSource;

    @BeforeEach
    void captureDataSourceAndCleanTables() {
        staticDataSource = dataSource;
        for (JsonObject run : stateService.listItems("runs")) {
            stateService.deleteItem("runs", s(run, "id"));
        }
        for (JsonObject c : stateService.listItems("cases")) {
            stateService.deleteItem("cases", s(c, "id"));
        }
    }

    @AfterAll
    static void shutdownDbAndReleaseLock() {
        if (staticDataSource != null) {
            try (Connection conn = staticDataSource.getConnection();
                    Statement st = conn.createStatement()) {
                st.execute("SHUTDOWN");
            } catch (Exception ignored) {
            }
        }
        DataDirInitializer.releaseLock();
    }

    private void seedRun(String runId, String caseId, String batchId, String name, String status, String timeStr) {
        JsonObject summary =
                jo(
                        "id", runId,
                        "caseId", caseId,
                        "batch", batchId,
                        "name", name,
                        "status", status,
                        "time", timeStr);
        JsonObject full = summary.deepCopy();
        full.add("old", jo("sql", "SELECT 1"));
        full.add("new", jo("sql", "SELECT 1"));
        stateService.persistRun(full, summary);
    }

    @Test
    void cleanupOldRunsRespectsKeepAndDaysRetentionPolicy() {
        String oldTime = LocalDateTime.now().minusDays(45).format(RUN_TIME_FMT);
        String todayTime = LocalDateTime.now().format(RUN_TIME_FMT);

        // Seed 4 old runs (45 days ago) first, then 7 today's runs (total 11 runs)
        for (int i = 1; i <= 4; i++) {
            seedRun("old-" + i, "case-a", "batch-old", "old-run-" + i, "执行通过", oldTime);
        }
        for (int i = 1; i <= 7; i++) {
            seedRun("today-" + i, "case-a", "batch-new", "today-run-" + i, "执行通过", todayTime);
        }
        assertEquals(11, stateService.listItems("runs").size());

        // keep=5, days=30: MUST keep ALL 7 today's runs even though 7 > 5, and delete the 4 old runs
        int removedWithDays = stateService.cleanupOldRuns(5, 30);
        assertEquals(4, removedWithDays);

        List<JsonObject> afterDaysCleanup = stateService.listItems("runs");
        assertEquals(7, afterDaysCleanup.size());
        Set<String> remainingIds = new HashSet<String>();
        for (JsonObject r : afterDaysCleanup) {
            String rid = s(r, "id");
            remainingIds.add(rid);
            assertTrue(rid.startsWith("today-"), "Old run should have been deleted: " + rid);
        }
        for (int i = 1; i <= 7; i++) {
            assertTrue(remainingIds.contains("today-" + i));
        }

        // keep=3, days=0: MUST keep only the latest 3 regardless of date
        int removedKeepOnly = stateService.cleanupOldRuns(3, 0);
        assertEquals(4, removedKeepOnly);

        List<JsonObject> afterKeepOnly = stateService.listItems("runs");
        assertEquals(3, afterKeepOnly.size());
        Set<String> latestThree = new HashSet<String>();
        for (JsonObject r : afterKeepOnly) {
            latestThree.add(s(r, "id"));
        }
        assertTrue(latestThree.contains("today-5"));
        assertTrue(latestThree.contains("today-6"));
        assertTrue(latestThree.contains("today-7"));
    }

    @Test
    void cleanupOldRunsRetainsOldRunsWithinTopKeepWindow() {
        String oldTime = LocalDateTime.now().minusDays(45).format(RUN_TIME_FMT);
        String todayTime = LocalDateTime.now().format(RUN_TIME_FMT);

        // Seed 6 old runs first, then 2 today's runs (total 8 runs)
        for (int i = 1; i <= 6; i++) {
            seedRun("old-" + i, "case-b", "batch-old", "old-run-" + i, "执行通过", oldTime);
        }
        for (int i = 1; i <= 2; i++) {
            seedRun("today-" + i, "case-b", "batch-new", "today-run-" + i, "执行通过", todayTime);
        }

        // keep=5, days=30: top 5 (today-2, today-1, old-6, old-5, old-4) are protected; old-1..3 deleted
        int removed = stateService.cleanupOldRuns(5, 30);
        assertEquals(3, removed);
        assertEquals(5, stateService.listItems("runs").size());
    }

    @Test
    void queryCasesSupportsFilteringPaginationAndGroupKeyLookup() {
        stateService.saveItem(
                "cases",
                jo(
                        "id", "c-1",
                        "name", "order-select-alpha",
                        "service", "order-svc",
                        "status", "待验证",
                        "pending", true,
                        "group", "grp-orders",
                        "oldScript", "SELECT ALPHA_COL FROM orders",
                        "newScript", "SELECT ALPHA_COL FROM orders"));
        stateService.saveItem(
                "cases",
                jo(
                        "id", "c-2",
                        "name", "order-select-beta",
                        "service", "order-svc",
                        "status", "参数已就绪",
                        "pending", false,
                        "group", "grp-orders",
                        "oldScript", "SELECT BETA_COL FROM orders",
                        "newScript", "SELECT BETA_COL FROM orders"));
        stateService.saveItem(
                "cases",
                jo(
                        "id", "c-3",
                        "name", "order-select-gamma",
                        "service", "order-svc",
                        "status", "待验证",
                        "pending", true,
                        "group", "grp-orders",
                        "oldScript", "SELECT GAMMA_COL FROM orders",
                        "newScript", "SELECT GAMMA_COL FROM orders"));
        stateService.saveItem(
                "cases",
                jo(
                        "id", "c-4",
                        "name", "billing-select-alpha",
                        "service", "billing-svc",
                        "status", "参数已就绪",
                        "pending", false,
                        "group", "grp-billing",
                        "oldScript", "SELECT ALPHA_COL FROM bills",
                        "newScript", "SELECT ALPHA_COL FROM bills"));

        // Filter by service + pending + pagination
        JsonObject page1 = stateService.queryCases("order-svc", null, null, Boolean.TRUE, 0, 1);
        assertEquals(2, n(page1, "total", -1));
        assertEquals(1, arr(page1, "items").size());
        assertTrue(b(page1, "hasMore"));
        assertEquals("c-1", s(arr(page1, "items").get(0).getAsJsonObject(), "id"));

        JsonObject page2 = stateService.queryCases("order-svc", null, null, Boolean.TRUE, 1, 1);
        assertEquals(2, n(page2, "total", -1));
        assertEquals(1, arr(page2, "items").size());
        assertFalse(b(page2, "hasMore"));
        assertEquals("c-3", s(arr(page2, "items").get(0).getAsJsonObject(), "id"));

        // Filter by status + keyword across services
        JsonObject byKeyword = stateService.queryCases(null, "参数已就绪", "ALPHA_COL", Boolean.FALSE, 0, 10);
        assertEquals(1, n(byKeyword, "total", -1));
        assertEquals("c-4", s(arr(byKeyword, "items").get(0).getAsJsonObject(), "id"));

        // findCasesByGroupKey
        List<JsonObject> orderGroup = stateService.findCasesByGroupKey("grp-orders");
        assertEquals(3, orderGroup.size());
        assertEquals("c-1", s(orderGroup.get(0), "id"));
        assertEquals("c-3", s(orderGroup.get(2), "id"));
        assertTrue(stateService.findCasesByGroupKey("non-existent-group").isEmpty());
        assertTrue(stateService.findCasesByGroupKey("  ").isEmpty());
    }

    @Test
    void queryRunsAndLatestAndCaseOrBatchLookupsWorkCorrectly() {
        String nowStr = LocalDateTime.now().format(RUN_TIME_FMT);
        seedRun("r-1", "case-1", "batch-1", "alpha-check", "执行通过", nowStr);
        seedRun("r-2", "case-1", "batch-2", "beta-check", "数据差异", nowStr);
        seedRun("r-3", "case-2", "batch-2", "alpha-check-2", "执行失败", nowStr);
        seedRun("r-4", "case-1", "batch-2", "gamma-check", "执行通过", nowStr);

        // queryRuns pagination & DESC ordering
        JsonObject p1 = stateService.queryRuns("case-1", null, null, 0, 2);
        assertEquals(3, n(p1, "total", -1));
        assertTrue(b(p1, "hasMore"));
        JsonArray p1Items = arr(p1, "items");
        assertEquals(2, p1Items.size());
        assertEquals("r-4", s(p1Items.get(0).getAsJsonObject(), "id"));
        assertEquals("r-2", s(p1Items.get(1).getAsJsonObject(), "id"));

        JsonObject p2 = stateService.queryRuns("case-1", null, null, 2, 2);
        assertEquals(3, n(p2, "total", -1));
        assertFalse(b(p2, "hasMore"));
        assertEquals("r-1", s(arr(p2, "items").get(0).getAsJsonObject(), "id"));

        // queryRuns with batchId + keyword
        JsonObject filtered = stateService.queryRuns(null, "batch-2", "数据差异", 0, 10);
        assertEquals(1, n(filtered, "total", -1));
        assertEquals("r-2", s(arr(filtered, "items").get(0).getAsJsonObject(), "id"));

        // findLatestRunByCaseId
        JsonObject latestCase1 = stateService.findLatestRunByCaseId("case-1");
        assertNotNull(latestCase1);
        assertEquals("r-4", s(latestCase1, "id"));
        assertNull(stateService.findLatestRunByCaseId("case-missing"));
        assertNull(stateService.findLatestRunByCaseId(""));

        // findRunsByCaseOrBatch
        List<JsonObject> byCaseOnly = stateService.findRunsByCaseOrBatch("case-1", null);
        assertEquals(3, byCaseOnly.size());
        assertEquals("r-4", s(byCaseOnly.get(0), "id"));

        List<JsonObject> byBatchOnly = stateService.findRunsByCaseOrBatch(null, "batch-2");
        assertEquals(3, byBatchOnly.size());

        List<JsonObject> byBoth = stateService.findRunsByCaseOrBatch("case-1", "batch-2");
        assertEquals(2, byBoth.size());
        assertEquals("r-4", s(byBoth.get(0), "id"));
        assertEquals("r-2", s(byBoth.get(1), "id"));
    }

    @Test
    void queryCasesAndRunsMatchUnescapedHtmlCharsAndLegacyEscapedRows() throws Exception {
        // 1. Newly saved case stores raw '=', '<', '>', '&', '\'' (disableHtmlEscaping)
        stateService.saveItem(
                "cases",
                jo(
                        "id", "html-new",
                        "name", "html-char-search-new",
                        "service", "search-svc",
                        "status", "参数已就绪",
                        "pending", false,
                        "oldScript",
                                "<script>SELECT * FROM orders WHERE ID=900 AND a = 1 AND x < 10 AND y > 0 AND tag = 'A&B' <foreach collection=\"ids\" item=\"i\">#{i}</foreach></script>",
                        "newScript", "SELECT 1"));

        // 2. Simulate legacy H2 row saved by older Gson with HTML Unicode escapes (\u003d, \u003c, \u003e, \u0026, \u0027)
        String legacyPayload =
                "{\"id\":\"html-legacy\",\"name\":\"html-char-search-legacy\",\"service\":\"search-svc\","
                        + "\"oldScript\":\"SELECT * FROM orders WHERE ID\\u003d900 AND x \\u003c 10 AND y \\u003e 0 AND tag \\u003d \\u0027A\\u0026B\\u0027 \\u003cforeach\\u003e\"}";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps =
                        conn.prepareStatement(
                                "INSERT INTO test_cases (id, payload_json, service, status, pending, group_key, scan_id, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, "html-legacy");
            ps.setString(2, legacyPayload);
            ps.setString(3, "search-svc");
            ps.setString(4, "待验证");
            ps.setBoolean(5, true);
            ps.setString(6, "");
            ps.setString(7, "");
            ps.setString(8, "2026-01-01 00:00:00");
            ps.executeUpdate();
        }

        // All 5 HTML-sensitive tokens must hit BOTH new unescaped row AND legacy escaped row
        for (String kw : new String[] {"ID=900", "x < 10", "y > 0", "<foreach", "A&B", "'A&B'"}) {
            JsonObject res = stateService.queryCases("search-svc", null, kw, null, 0, 20);
            assertEquals(
                    2,
                    n(res, "total", -1),
                    "Keyword '" + kw + "' must match both new and legacy rows: " + res);
        }
        JsonObject whereEq = stateService.queryCases("search-svc", null, "WHERE a = 1", null, 0, 20);
        assertEquals(0, n(whereEq, "total", -1));
        JsonObject andEq = stateService.queryCases("search-svc", null, "AND a = 1", null, 0, 20);
        assertEquals(1, n(andEq, "total", -1));

        // Same check on queryRuns for legacy \u003d in summary_json and new '=' in summary_json
        String nowStr = LocalDateTime.now().format(RUN_TIME_FMT);
        seedRun("run-eq-new", "html-new", "b-eq", "SELECT ID=900 <tag>", "执行通过", nowStr);
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps =
                        conn.prepareStatement(
                                "INSERT INTO test_runs (id, case_id, batch_id, summary_json, detail_json, created_at) VALUES (?, ?, ?, ?, ?, ?)")) {
            String legacyRun = "{\"id\":\"run-eq-legacy\",\"name\":\"SELECT ID\\u003d900 \\u003ctag\\u003e\",\"status\":\"执行通过\"}";
            ps.setString(1, "run-eq-legacy");
            ps.setString(2, "html-legacy");
            ps.setString(3, "b-eq");
            ps.setString(4, legacyRun);
            ps.setString(5, legacyRun);
            ps.setString(6, nowStr);
            ps.executeUpdate();
        }
        JsonObject runHits = stateService.queryRuns(null, "b-eq", "ID=900 <tag>", 0, 10);
        assertEquals(2, n(runHits, "total", -1), "queryRuns must match both new and legacy escaped summaries");
    }

    @Test
    void saveCasesPreventsZombieResurrectionValidatesApisAndSynchronizesScanImport()
            throws Exception {
        // 1. Custom ID creation without updatedAt/expectedVersion still works
        JsonObject created =
                stateService.saveItem(
                        "cases",
                        jo("id", "custom-new-1", "name", "custom-case", "oldScript", "SELECT 1"));
        assertEquals("custom-new-1", s(created, "id"));
        assertFalse(s(created, "updatedAt").isEmpty());

        // 2. Normal update carrying updatedAt succeeds
        JsonObject edited = created.deepCopy();
        edited.addProperty("name", "custom-case-v2");
        JsonObject updated = stateService.saveItem("cases", edited);
        assertEquals("custom-case-v2", s(updated, "name"));

        // 3. Stale expectedVersion rejected
        JsonObject wrongVersion = updated.deepCopy();
        wrongVersion.addProperty("expectedVersion", "1999-01-01 00:00:00");
        assertThrows(
                IllegalArgumentException.class,
                () -> stateService.saveItem("cases", wrongVersion));

        // 4. Delete case, then stale client carrying id + updatedAt MUST NOT resurrect zombie case
        stateService.deleteItem("cases", "custom-new-1");
        assertThrows(
                IllegalArgumentException.class,
                () -> stateService.saveItem("cases", updated));
        assertThrows(
                IllegalArgumentException.class,
                () -> stateService.getItem("cases", "custom-new-1"));

        // 5. Copying from an existing object with empty id creates a fresh case
        JsonObject copy = updated.deepCopy();
        copy.addProperty("id", "");
        copy.addProperty("name", "copied-branch");
        JsonObject copied = stateService.saveItem("cases", copy);
        assertFalse(s(copied, "id").isEmpty());
        assertNotEquals("custom-new-1", s(copied, "id"));

        // 6. Empty API shell rejected; valid API accepted
        assertThrows(
                IllegalArgumentException.class,
                () -> stateService.saveItem("apis", new JsonObject()));
        assertThrows(
                IllegalArgumentException.class,
                () -> stateService.saveItem("apis", jo("method", "GET", "path", "")));
        JsonObject validApi =
                stateService.saveItem(
                        "apis",
                        jo("method", "GET", "path", "/health", "oracleBase", "http://127.0.0.1:8080"));
        assertFalse(s(validApi, "id").isEmpty());
        stateService.deleteItem("apis", s(validApi, "id"));

        // 7. Concurrent addScannedCases with identical IDs commits safely without duplicate/PK failure
        final JsonArray batch = new JsonArray();
        for (int i = 0; i < 10; i++) {
            batch.add(
                    jo(
                            "id", "scan-concurrent-" + i,
                            "name", "scan-case-" + i,
                            "group", "grp-scan",
                            "oldScript", "SELECT " + i));
        }
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<Void>> futures = new ArrayList<Future<Void>>();
            for (int t = 0; t < 4; t++) {
                futures.add(
                        pool.submit(
                                new Callable<Void>() {
                                    @Override
                                    public Void call() {
                                        stateService.addScannedCases(batch);
                                        return null;
                                    }
                                }));
            }
            for (Future<Void> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(10, stateService.findCasesByGroupKey("grp-scan").size());
    }

    @Test
    void batchDeleteTasksRemovesFinishedTasksAndIgnoresUnknownIds() {
        String id1 = "batch-del-1";
        String id2 = "batch-del-2";
        taskMapper.insertTask(
                new AsyncTaskEntity(
                        id1,
                        1000L,
                        "扫描",
                        "完成",
                        jo("id", id1, "epoch", 1000L, "type", "扫描", "state", "完成", "name", "scan-1").toString(),
                        null));
        taskMapper.insertTask(
                new AsyncTaskEntity(
                        id2,
                        2000L,
                        "执行",
                        "失败",
                        jo("id", id2, "epoch", 2000L, "type", "执行", "state", "失败", "name", "exec-2").toString(),
                        null));
        taskService.restoreTasks();

        JsonObject res = taskService.deleteTasks(java.util.Arrays.asList(id1, id2, "non-existent-id", id1));
        assertTrue(b(res, "ok"));
        assertEquals(2, n(res, "deleted", 0));
        assertEquals(0, n(res, "skippedActive", 0));
        assertNull(taskMapper.findTaskById(id1));
        assertNull(taskMapper.findTaskById(id2));
    }

    @Test
    void concurrentBatchDeleteNeverDoubleCountsAndDeletesScanFiles() throws Exception {
        List<String> taskIds = new ArrayList<String>();
        for (int i = 0; i < 6; i++) {
            String tid = "race-del-" + i;
            taskIds.add(tid);
            taskMapper.insertTask(
                    new AsyncTaskEntity(
                            tid,
                            3000L + i,
                            "扫描",
                            "完成",
                            jo("id", tid, "epoch", 3000L + i, "type", "扫描", "state", "完成", "name", "scan-" + i).toString(),
                            null));
            taskMapper.insertScanFile(new TaskScanFileEntity(tid, "file-" + i, null, "{\"changes\":[],\"cases\":[]}"));
        }
        taskService.restoreTasks();

        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Integer>> futures = new ArrayList<Future<Integer>>();
            for (int t = 0; t < threads; t++) {
                futures.add(
                        pool.submit(
                                new Callable<Integer>() {
                                    @Override
                                    public Integer call() throws Exception {
                                        ready.countDown();
                                        start.await();
                                        JsonObject r = taskService.deleteTasks(taskIds);
                                        return n(r, "deleted", 0);
                                    }
                                }));
            }
            ready.await();
            start.countDown();
            int totalDeleted = 0;
            for (Future<Integer> f : futures) {
                totalDeleted += f.get();
            }
            assertEquals(taskIds.size(), totalDeleted, "Concurrent batch delete must never double-count");
        } finally {
            pool.shutdownNow();
        }
        for (String tid : taskIds) {
            assertNull(taskMapper.findTaskById(tid));
            assertTrue(taskMapper.findScanFilesByTaskId(tid).isEmpty());
        }
    }

    @Test
    void scanTaskDeduplicatesReposSetsStartedEpochValidatesJsonAndStateTrimsRepoAndBlocksSourceResurrection()
            throws Exception {
        // 1. Repo trimming on saveItem("repos")
        Path gitDir = tempDir.resolve("dedup-scan-repo");
        Files.createDirectories(gitDir);
        try (Git git = Git.init().setDirectory(gitDir.toFile()).setInitialBranch("main").call()) {
            Path xml = gitDir.resolve("UserMapper.xml");
            Files.write(
                    xml,
                    "<mapper namespace=\"demo.UserMapper\"><select id=\"q\">SELECT 1</select></mapper>"
                            .getBytes(StandardCharsets.UTF_8));
            git.add().addFilepattern(".").call();
            git.commit().setAuthor("Tester", "t@local").setMessage("c1").call();
            Files.write(
                    xml,
                    "<mapper namespace=\"demo.UserMapper\"><select id=\"q\">SELECT 2</select></mapper>"
                            .getBytes(StandardCharsets.UTF_8));
            git.add().addFilepattern(".").call();
            git.commit().setAuthor("Tester", "t@local").setMessage("c2").call();
        }
        JsonObject savedRepo =
                stateService.saveItem(
                        "repos",
                        jo(
                                "name", "  trimmed-svc  ",
                                "project", "  core-proj  ",
                                "path", "  " + gitDir.toAbsolutePath() + "  ",
                                "source", "",
                                "target", ""));
        assertEquals("trimmed-svc", s(savedRepo, "name"));
        assertEquals("core-proj", s(savedRepo, "project"));
        assertEquals(gitDir.toAbsolutePath().toString(), s(savedRepo, "path"));

        // 2. Non-object repos element & non-primitive ids element rejected with IllegalArgumentException
        assertThrows(
                IllegalArgumentException.class,
                () -> taskService.startTask("扫描", jo("repos", Collections.singletonList("bad-item"))));
        assertThrows(
                IllegalArgumentException.class,
                () -> taskService.startTask("执行", jo("ids", Collections.singletonList(jo("x", 1)))));

        // 3. Duplicate repo entries in scan request are deduplicated, and startedEpoch is exposed
        String repoId = s(savedRepo, "id");
        JsonObject scanSnap =
                taskService.startTask(
                        "扫描",
                        jo(
                                "repos",
                                Arrays.asList(
                                        jo("id", repoId, "before", "HEAD~1", "after", "HEAD"),
                                        jo("id", repoId, "before", "HEAD~1", "after", "HEAD"))));
        assertTrue(scanSnap.has("startedEpoch") && scanSnap.get("startedEpoch").getAsLong() > 0L);
        assertEquals(1, arr(scanSnap, "services").size(), "Duplicate repo IDs must be deduplicated");
        String scanTaskId = s(scanSnap, "id");
        for (int i = 0; i < 60; i++) {
            JsonObject task = obj(taskService.getLogs(scanTaskId), "task");
            if ("完成".equals(s(task, "state"))) {
                assertEquals("", s(task, "current"));
                break;
            }
            Thread.sleep(50);
        }
        taskService.deleteTask(scanTaskId);
        stateService.deleteItem("repos", repoId);

        // 4. Updating a deleted source with a non-empty password must NOT resurrect it
        String drvId = "cleanup-h2-drv";
        if (driverMapper.findById(drvId) == null) {
            driverMapper.insert(
                    new DriverEntity(
                            drvId, "H2", "org.h2.Driver", JdbcConnectionManager.BUILTIN_CLASSPATH_FILE, "2026-01-01 00:00:00"));
        }
        JsonObject src =
                stateService.saveItem(
                        "sources",
                        jo("name", "TempSrc", "driver", drvId, "role", "source", "url", "jdbc:h2:mem:ztest", "user", "sa", "password", "p1"));
        String srcId = s(src, "id");
        stateService.deleteItem("sources", srcId);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        stateService.saveItem(
                                "sources",
                                jo(
                                        "id", srcId,
                                        "name", "Resurrected",
                                        "driver", drvId,
                                        "role", "source",
                                        "url", "jdbc:h2:mem:ztest",
                                        "user", "sa",
                                        "password", "new-password")));
    }

    @Autowired
    private com.dbmigration.tester.report.ReportService reports;

    @Test
    void reportFiltersBeforePaginationAndKeepsRetryOnMainRow() throws Exception {
        stateService.saveItem("cases", jo("id", "c1", "name", "sample", "review", "待人工复核"));
        JsonObject main = jo("id", "m", "caseId", "c1", "batch", "b", "status", "存在差异",
                "retryId", "r", "time", "2026-01-01 10:00:00");
        JsonObject retry = jo("id", "r", "caseId", "c1", "batch", "b", "status", "执行通过",
                "retryOf", "m", "time", "2026-01-01 10:16:00", "oracleCount", "12");
        stateService.persistRun(main, main.deepCopy());
        stateService.persistRun(retry, retry.deepCopy());
        seedRun("e", "c2", "b", "empty", "空结果一致", "2026-01-01 11:00:00");
        JsonObject q = jo("latest", true, "category", "存在差异", "reportScope", "filtered");
        JsonObject result = stateService.reportPage(q, 0, 1);
        assertEquals(1, n(result, "total", -1));
        assertEquals(1, n(obj(result, "counts"), "空结果一致", -1));
        JsonObject row = arr(result, "items").get(0).getAsJsonObject();
        assertEquals("m", s(row, "id"));
        assertEquals("12", s(obj(row, "retry"), "oracleCount"));
        String json = new String(reports.generateReport("json", q), StandardCharsets.UTF_8);
        assertTrue(json.contains("retryTime") && json.contains("10:16:00"));
        assertFalse(json.contains("oracleCount") || json.contains("空结果一致"));
        byte[] excel = reports.generateReport("xlsx", q);
        try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(
                new java.io.ByteArrayInputStream(excel))) {
            int sheets = 0;
            for (java.util.zip.ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                if (!entry.getName().startsWith("xl/worksheets/")) continue;
                sheets++;
                String xml = org.springframework.util.StreamUtils.copyToString(zip, StandardCharsets.UTF_8);
                assertTrue(xml.contains("复测结果") && xml.contains("复测时间"));
                assertTrue(xml.contains("执行通过") && xml.contains("10:16:00"));
                assertFalse(xml.contains("空结果一致</t>"));
            }
            assertEquals(1, sheets);
        }
        q.addProperty("manual", true);
        q.addProperty("category", "待人工复核");
        assertEquals(1, n(stateService.reportPage(q, 0, 1), "total", -1));
        q.addProperty("latest", false);
        assertEquals(2, n(stateService.reportPage(q, 1, 1), "total", -1));
        q.addProperty("category", "未人工标注");
        assertEquals(1, n(stateService.reportPage(q, 0, 1), "total", -1));
    }
}
