package com.dbmigration.tester;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.*;

import com.dbmigration.tester.config.DataDirInitializer;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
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
}
