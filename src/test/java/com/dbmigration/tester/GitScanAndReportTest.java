package com.dbmigration.tester;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.parseElement;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.CallIndex;
import com.dbmigration.tester.engine.GitScanEngine;
import com.dbmigration.tester.report.ReportService;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitScanAndReportTest {
    @Test
    void reportCountsEmptyMatchesOnceAndExcludesSkipped() throws Exception {
        StateService state = mock(StateService.class);
        ReportService service = new ReportService(new MigrationProperties(), state);
        JsonObject skip = jo("id", "s", "status", "跳过");
        when(state.getFullRunsByIds(anyCollection())).thenReturn(
                Arrays.asList(skip, jo("id", "m", "status", "空结果一致"),
                        jo("id", "r", "status", "数据差异"), jo("id", "f", "status", "执行失败")),
                Arrays.asList(skip));
        String html = new String(service.generateReport("html", jo()), StandardCharsets.UTF_8);
        assertTrue(html.contains("通过率 33.3%（含空结果一致 1 条"));
        assertTrue(html.contains("badge-pass\">空结果一致"));
        assertTrue(new String(service.generateReport("html", jo()), StandardCharsets.UTF_8)
                .contains("通过率 —"));
    }

    @TempDir
    Path tempDir;

    @Test
    void gitScanBranchesCommitsAndDeepAstCacheWorkEndToEnd() throws Exception {
        Path repoDir = tempDir.resolve("order-service");
        Files.createDirectories(repoDir);

        Path mapperXml = repoDir.resolve("src/main/resources/mapper/OrderMapper.xml");
        Path mapperJava = repoDir.resolve("src/main/java/com/demo/mapper/OrderMapper.java");
        Path serviceJava = repoDir.resolve("src/main/java/com/demo/service/OrderService.java");
        Path controllerJava = repoDir.resolve("src/main/java/com/demo/web/OrderController.java");

        Files.createDirectories(mapperXml.getParent());
        Files.createDirectories(mapperJava.getParent());
        Files.createDirectories(serviceJava.getParent());
        Files.createDirectories(controllerJava.getParent());

        String xmlV1 =
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                        + "<mapper namespace=\"com.demo.mapper.OrderMapper\">\n"
                        + "  <sql id=\"baseCols\">id, order_no, NVL(amount, 0) AS amount</sql>\n"
                        + "  <select id=\"findOrder\">\n"
                        + "    SELECT <include refid=\"baseCols\"/> FROM orders WHERE id = #{id}\n"
                        + "  </select>\n"
                        + "</mapper>\n";
        String mapperSrc =
                "package com.demo.mapper;\n"
                        + "public interface OrderMapper {\n"
                        + "  Object findOrder(Long id);\n"
                        + "}\n";
        String serviceSrc =
                "package com.demo.service;\n"
                        + "import com.demo.mapper.OrderMapper;\n"
                        + "public class OrderService {\n"
                        + "  private OrderMapper orderMapper;\n"
                        + "  public Object loadOrder(Long id) {\n"
                        + "    return orderMapper.findOrder(id);\n"
                        + "  }\n"
                        + "}\n";
        String controllerSrc =
                "package com.demo.web;\n"
                        + "import com.demo.service.OrderService;\n"
                        + "import org.springframework.web.bind.annotation.*;\n"
                        + "@RestController\n"
                        + "@RequestMapping(\"/api/orders\")\n"
                        + "public class OrderController {\n"
                        + "  private OrderService orderService;\n"
                        + "  @GetMapping(\"/{id}\")\n"
                        + "  public Object getOrder(Long id) {\n"
                        + "    return orderService.loadOrder(id);\n"
                        + "  }\n"
                        + "}\n";

        try (Git git = Git.init().setDirectory(repoDir.toFile()).setInitialBranch("main").call()) {
            writeUtf8(mapperXml, xmlV1);
            writeUtf8(mapperJava, mapperSrc);
            writeUtf8(serviceJava, serviceSrc);
            writeUtf8(controllerJava, controllerSrc);

            git.add().addFilepattern(".").call();
            git.commit().setAuthor("Tester", "tester@corp.local").setMessage("feat: initial oracle mapper").call();
            git.tag().setName("v1.0").call();

            git.checkout().setCreateBranch(true).setName("feat/gauss").call();
            String xmlV2 =
                    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                            + "<mapper namespace=\"com.demo.mapper.OrderMapper\">\n"
                            + "  <sql id=\"baseCols\">id, order_no, COALESCE(amount, 0) AS amount</sql>\n"
                            + "  <select id=\"findOrder\">\n"
                            + "    SELECT <include refid=\"baseCols\"/> FROM orders WHERE id = #{id}\n"
                            + "  </select>\n"
                            + "</mapper>\n";
            writeUtf8(mapperXml, xmlV2);
            git.add().addFilepattern(".").call();
            git.commit().setAuthor("Tester", "tester@corp.local").setMessage("fix: migrate nvl to coalesce").call();
        }

        GitScanEngine engine = new GitScanEngine(new MigrationProperties());
        String repoPath = repoDir.toAbsolutePath().toString();

        // 1. branches() lists feat/gauss (current), main, and tag v1.0
        JsonArray branches = engine.branches(repoPath);
        boolean foundMain = false;
        boolean foundFeat = false;
        boolean foundTag = false;
        for (int i = 0; i < branches.size(); i++) {
            JsonObject item = branches.get(i).getAsJsonObject();
            String name = s(item, "name");
            String type = s(item, "type");
            if ("main".equals(name) && "branch".equals(type)) {
                foundMain = true;
            }
            if ("feat/gauss".equals(name) && "branch".equals(type)) {
                foundFeat = true;
                assertTrue(b(item, "current"));
            }
            if ("v1.0".equals(name) && "tag".equals(type)) {
                foundTag = true;
            }
        }
        assertTrue(foundMain, "Expected main branch in " + branches);
        assertTrue(foundFeat, "Expected feat/gauss branch in " + branches);
        assertTrue(foundTag, "Expected v1.0 tag in " + branches);
        for (int i = 0; i < branches.size(); i++) {
            String cid = s(branches.get(i).getAsJsonObject(), "commitId");
            assertTrue(cid.matches("[a-f0-9]{40}"), "Expected 40-char commitId on branch/tag item: " + branches.get(i));
        }

        // 1.5 resolveCommitId() supports branch names, tags, relative refs, and short SHAs
        String headSha = engine.resolveCommitId(repoPath, "HEAD");
        String featSha = engine.resolveCommitId(repoPath, "feat/gauss");
        String mainSha = engine.resolveCommitId(repoPath, "main");
        String tagSha = engine.resolveCommitId(repoPath, "v1.0");
        String parentSha = engine.resolveCommitId(repoPath, "HEAD~1");
        assertEquals(headSha, featSha);
        assertEquals(mainSha, tagSha);
        assertEquals(mainSha, parentSha);
        assertEquals(headSha, engine.resolveCommitId(repoPath, headSha.substring(0, 8)));
        assertThrows(IllegalArgumentException.class, () -> engine.resolveCommitId(repoPath, "non-existent-branch"));
        assertThrows(IllegalArgumentException.class, () -> engine.resolveCommitId(repoPath, "bad ref with space"));
        assertThrows(IllegalArgumentException.class, () -> engine.resolveCommitId(repoPath, "main\n\nfoo"));
        assertThrows(IllegalArgumentException.class, () -> engine.resolveCommitId(repoPath, "main\u0007"));
        assertThrows(IllegalArgumentException.class, () -> engine.resolveCommitId(repoPath, "--flag"));

        // 2. commits() on feat/gauss returns 2 commits with ISO-8601 UTC timestamps, on v1.0 returns 1 commit
        JsonArray gaussCommits = engine.commits(repoPath, "feat/gauss");
        assertEquals(2, gaussCommits.size());
        assertEquals("fix: migrate nvl to coalesce", s(gaussCommits.get(0).getAsJsonObject(), "message"));
        assertEquals(1, n(gaussCommits.get(0).getAsJsonObject(), "parents", -1));
        String commitIsoTime = s(gaussCommits.get(0).getAsJsonObject(), "time");
        assertTrue(commitIsoTime.endsWith("Z"), "Commit time must be ISO-8601 UTC: " + commitIsoTime);
        assertNotNull(Instant.parse(commitIsoTime));
        assertEquals("feat: initial oracle mapper", s(gaussCommits.get(1).getAsJsonObject(), "message"));
        assertEquals(0, n(gaussCommits.get(1).getAsJsonObject(), "parents", -1));

        IllegalArgumentException badRefEx =
                assertThrows(IllegalArgumentException.class, () -> engine.commits(repoPath, "HEAD~abc"));
        assertTrue(badRefEx.getMessage().contains("无法解析分支或标签"), badRefEx.getMessage());
        assertFalse(badRefEx.getMessage().contains("RevisionSyntaxException"), badRefEx.getMessage());

        JsonArray tagCommits = engine.commits(repoPath, "v1.0");
        assertEquals(1, tagCommits.size());

        // 3. openSnapshot(..., deep=true, ...) populates CallIndex AST cache and second scan reuses it
        CallIndex.clearAstCache();
        assertEquals(0, CallIndex.astCacheSize());

        try (Git git = engine.openGit(repoPath)) {
            List<String> firstScanProgress = new ArrayList<String>();
            GitScanEngine.Snapshot snap1 =
                    engine.openSnapshot(
                            git.getRepository(),
                            "feat/gauss",
                            true,
                            null,
                            msg -> firstScanProgress.add(msg),
                            null);

            assertTrue(snap1.fragments.containsKey("com.demo.mapper.OrderMapper.baseCols"));
            assertTrue(snap1.includePaths.contains("src/main/resources/mapper/OrderMapper.xml"));
            assertTrue(snap1.sqlFragmentPaths.contains("src/main/resources/mapper/OrderMapper.xml"));
            assertTrue(CallIndex.astCacheSize() >= 3, "AST cache should hold parsed Java files");
            assertEquals(3, firstScanProgress.size(), "First scan should parse all 3 Java files");

            JsonArray endpoints1 = snap1.javaFiles.candidates("com.demo.mapper.OrderMapper.findOrder");
            assertEquals(1, endpoints1.size(), "Expected GET /api/orders/{id}: " + endpoints1);
            JsonObject ep1 = endpoints1.get(0).getAsJsonObject();
            assertEquals("GET", s(ep1, "method"));
            assertEquals("/api/orders/{id}", s(ep1, "path"));
            assertEquals("OrderController.getOrder", s(ep1, "controller"));

            // Second deep scan hits AST cache (zero re-parse progress events) and yields identical endpoints
            List<String> secondScanProgress = new ArrayList<String>();
            GitScanEngine.Snapshot snap2 =
                    engine.openSnapshot(
                            git.getRepository(),
                            "feat/gauss",
                            true,
                            null,
                            msg -> secondScanProgress.add(msg),
                            null);
            assertTrue(secondScanProgress.isEmpty(), "Cached second scan should not re-parse Java AST");
            JsonArray endpoints2 = snap2.javaFiles.candidates("com.demo.mapper.OrderMapper.findOrder");
            assertEquals(endpoints1, endpoints2);

            // Also verify analyze() expands <include> fragments across main -> feat/gauss
            GitScanEngine.Snapshot mainSnap =
                    engine.openSnapshot(git.getRepository(), "main", false, null, null, null);
            String xmlRelPath = "src/main/resources/mapper/OrderMapper.xml";
            JsonObject analyzed =
                    engine.analyze(
                            jo("path", repoPath, "before", "main", "after", "feat/gauss"),
                            mainSnap.one(xmlRelPath),
                            snap2.one(xmlRelPath),
                            mainSnap.fragments,
                            snap2.fragments,
                            snap2.javaFiles);
            JsonArray cases = arr(analyzed, "cases");
            assertEquals(1, cases.size());
            JsonObject c0 = cases.get(0).getAsJsonObject();
            assertEquals("SELECT", s(c0, "type"));
            assertTrue(s(c0, "oldScript").contains("NVL(amount, 0)"));
            assertTrue(s(c0, "newScript").contains("COALESCE(amount, 0)"));
            assertEquals(1, arr(c0, "endpoints").size());
        }
    }

    @Test
    void branchesSkipsNonCommitBlobTagsAndAnalyzePreservesWrapperRawAndType() throws Exception {
        Path repoDir = tempDir.resolve("blob-tag-repo");
        Files.createDirectories(repoDir);
        Path readme = repoDir.resolve("README.md");
        writeUtf8(readme, "blob content\n");

        try (Git git = Git.init().setDirectory(repoDir.toFile()).setInitialBranch("main").call()) {
            git.add().addFilepattern(".").call();
            git.commit().setAuthor("Tester", "tester@corp.local").setMessage("init").call();
            git.tag().setName("v1.0-ann").setAnnotated(true).setMessage("annotated").call();

            org.eclipse.jgit.lib.Repository repo = git.getRepository();
            org.eclipse.jgit.lib.ObjectId blobId = repo.resolve("HEAD:README.md");
            assertNotNull(blobId);
            org.eclipse.jgit.lib.RefUpdate ru = repo.updateRef("refs/tags/blob-only-tag");
            ru.setNewObjectId(blobId);
            ru.update();
        }

        GitScanEngine engine = new GitScanEngine(new MigrationProperties());
        JsonArray branches = engine.branches(repoDir.toAbsolutePath().toString());
        assertEquals(2, branches.size(), "Non-commit blob tag should be skipped cleanly: " + branches);
        for (int i = 0; i < branches.size(); i++) {
            JsonObject item = branches.get(i).getAsJsonObject();
            assertNotEquals("blob-only-tag", s(item, "name"));
            assertTrue(s(item, "commitId").matches("[a-f0-9]{40}"));
        }

        Map<String, String> beforeFiles = new HashMap<String, String>();
        Map<String, String> afterFiles = new HashMap<String, String>();
        beforeFiles.put("src/DemoDao.java", "class DemoDao { void q() { new QueryWrapper<String>().eq(\"a\", 1); } }");
        afterFiles.put("src/DemoDao.java", "class DemoDao { void q() { new QueryWrapper<String>().eq(\"a\", 2); } }");
        JsonObject analyzed =
                engine.analyze(
                        jo("path", repoDir.toString(), "before", "a", "after", "b"),
                        beforeFiles,
                        afterFiles,
                        new HashMap<String, org.w3c.dom.Element>(),
                        new HashMap<String, org.w3c.dom.Element>(),
                        null);
        JsonArray cases = arr(analyzed, "cases");
        assertEquals(1, cases.size());
        JsonObject wrapperCase = cases.get(0).getAsJsonObject();
        assertEquals("JAVA", s(wrapperCase, "type"));
        assertTrue(s(wrapperCase, "oldRaw").contains("eq(\"a\", 1)"));
        assertTrue(s(wrapperCase, "newRaw").contains("eq(\"a\", 2)"));
    }

    @Test
    void reportServiceExcelColNameAndAllFormatsWorkProperly() throws Exception {
        // 1. Verify excelColName via reflection
        Method excelColName = ReportService.class.getDeclaredMethod("excelColName", int.class);
        excelColName.setAccessible(true);
        assertEquals("A", excelColName.invoke(null, 0));
        assertEquals("Z", excelColName.invoke(null, 25));
        assertEquals("AA", excelColName.invoke(null, 26));
        assertEquals("AB", excelColName.invoke(null, 27));
        assertEquals("AZ", excelColName.invoke(null, 51));
        assertEquals("BA", excelColName.invoke(null, 52));

        // 2. Build ReportService with mocked StateService returning sample runs
        StateService mockState = mock(StateService.class);
        when(mockState.getBatchLabel(anyString())).thenReturn("回归批次-01");

        JsonObject run1 =
                jo(
                        "id", "run-1",
                        "name", "OrderMapper.findOrder",
                        "service", "order-svc",
                        "status", "执行通过",
                        "difference", "一致",
                        "time", "2026-01-15 10:00:00",
                        "batch", "b-1",
                        "old", jo("sql", "SELECT NVL(amount,0) FROM orders WHERE id=1"),
                        "new", jo("sql", "SELECT COALESCE(amount,0) FROM orders WHERE id=1"),
                        "oracle", jo("count", 1),
                        "gauss", jo("count", 1));
        JsonObject run2 =
                jo(
                        "id", "run-2",
                        "name", "OrderMapper.listOrders",
                        "service", "order-svc",
                        "status", "数据差异",
                        "difference", "行数不同",
                        "time", "2026-01-15 10:01:00",
                        "batch", "b-1",
                        "old", jo("sql", "SELECT id FROM orders"),
                        "new", jo("sql", "SELECT id FROM orders WHERE status=1"),
                        "oracle", jo("count", 10),
                        "gauss", jo("count", 8));
        when(mockState.getFullRunsByIds(anyCollection())).thenReturn(Arrays.asList(run1, run2));

        ReportService reportService = new ReportService(new MigrationProperties(), mockState);
        JsonArray ids = new JsonArray();
        ids.add("run-1");
        ids.add("run-2");

        // XLSX: valid ZIP containing workbook & worksheet XML
        byte[] xlsxBytes = reportService.generateReport("xlsx", jo("ids", ids));
        assertTrue(xlsxBytes.length > 200);
        Map<String, String> zipEntries = readZipEntries(xlsxBytes);
        assertTrue(zipEntries.containsKey("[Content_Types].xml"));
        assertTrue(zipEntries.containsKey("xl/workbook.xml"));
        assertTrue(zipEntries.containsKey("xl/worksheets/sheet1.xml"));
        String sheetXml = zipEntries.get("xl/worksheets/sheet1.xml");
        assertTrue(sheetXml.contains("r=\"A1\""));
        assertTrue(sheetXml.contains("OrderMapper.findOrder"));

        // PDF: valid PDF header & parseable by PDFBox
        byte[] pdfBytes = reportService.generateReport("pdf", jo("ids", ids));
        assertTrue(pdfBytes.length > 200);
        assertTrue(new String(pdfBytes, 0, 5, StandardCharsets.ISO_8859_1).startsWith("%PDF-"));
        try (PDDocument doc = PDDocument.load(pdfBytes)) {
            assertTrue(doc.getNumberOfPages() >= 1);
        }

        // HTML with includeRaw=true vs includeRaw=false
        String htmlWithRaw =
                new String(
                        reportService.generateReport("html", jo("ids", ids, "includeRaw", true)),
                        StandardCharsets.UTF_8);
        assertTrue(htmlWithRaw.contains("<!doctype html>"));
        assertTrue(htmlWithRaw.contains("OrderMapper.findOrder"));
        assertTrue(htmlWithRaw.contains("<details><summary>完整记录</summary>"));

        String htmlWithoutRaw =
                new String(
                        reportService.generateReport("html", jo("ids", ids, "includeRaw", false)),
                        StandardCharsets.UTF_8);
        assertTrue(htmlWithoutRaw.contains("<!doctype html>"));
        assertTrue(htmlWithoutRaw.contains("OrderMapper.findOrder"));
        assertFalse(
                htmlWithoutRaw.contains("<details><summary>完整记录</summary>"),
                "includeRaw=false must omit the raw JSON <details> block");

        // JSON export
        String jsonText =
                new String(
                        reportService.generateReport("json", jo("ids", ids)),
                        StandardCharsets.UTF_8);
        JsonArray exported = parseElement(jsonText).getAsJsonArray();
        assertEquals(2, exported.size());
        assertEquals("回归批次-01", s(exported.get(0).getAsJsonObject(), "batchName"));
        assertTrue(s(exported.get(0).getAsJsonObject(), "sqlDiff").contains("COALESCE"));
    }

    @Test
    void reportServiceValidatesFormatFirstCountsHttpPassEliminatesBatchNPlusOneAndSetsUtf8()
            throws Exception {
        StateService mockState = mock(StateService.class);
        ReportService reportService = new ReportService(new MigrationProperties(), mockState);

        // 1. Invalid format MUST fail BEFORE loading runs from DB
        IllegalArgumentException badFmt =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> reportService.generateReport("csv", jo()));
        assertEquals("格式不支持", badFmt.getMessage());
        verify(mockState, never()).listItems(anyString());
        verify(mockState, never()).getFullRunsByIds(anyCollection());

        // 2. contentType("json") includes charset=utf-8 and handles uppercase formats
        assertEquals("application/json;charset=utf-8", reportService.contentType("json"));
        assertEquals("application/json;charset=utf-8", reportService.contentType("JSON"));
        assertEquals("text/html;charset=utf-8", reportService.contentType("HTML"));
        assertEquals("application/pdf", reportService.contentType("PDF"));

        // 3. Batch N+1 elimination & "响应一致" counted as passed with badge-pass
        when(mockState.listItems("batches"))
                .thenReturn(Arrays.asList(jo("id", "b-1", "name", "批次元数据", "note", "全量回归")));
        JsonObject sqlPass =
                jo(
                        "id", "r-sql",
                        "name", "SqlCase",
                        "status", "执行通过",
                        "difference", "一致",
                        "time", "2026-01-15 10:00:00",
                        "batch", "b-1",
                        "old", jo("sql", "SELECT 1"),
                        "new", jo("sql", "SELECT 1"));
        JsonObject httpPass =
                jo(
                        "id", "r-http",
                        "name", "GET /api/meta",
                        "status", "响应一致",
                        "difference", "",
                        "time", "2026-01-15 10:01:00",
                        "batch", "b-1",
                        "type", "HTTP");
        JsonObject sqlDiff =
                jo(
                        "id", "r-diff",
                        "name", "DiffCase",
                        "status", "数据差异",
                        "difference", "行数不同",
                        "time", "2026-01-15 10:02:00",
                        "batch", "b-1");
        when(mockState.getFullRunsByIds(anyCollection()))
                .thenReturn(Arrays.asList(sqlPass, httpPass, sqlDiff));

        JsonArray ids = new JsonArray();
        ids.add("r-sql");
        ids.add("r-http");
        ids.add("r-diff");

        // Uppercase "HTML" works and counts both 执行通过 and 响应一致 as passed (= 2), review (= 1)
        String html =
                new String(
                        reportService.generateReport("HTML", jo("ids", ids, "includeRaw", false)),
                        StandardCharsets.UTF_8);
        assertTrue(
                html.contains("<div class=\"kpi kpi-pass\"><div class=\"kpi-label\">通过</div><div class=\"kpi-val\">2</div></div>"),
                "HTML KPI must count 响应一致 in passed: " + html);
        assertTrue(
                html.contains("<div class=\"kpi kpi-review\"><div class=\"kpi-label\">需复核 / 差异</div><div class=\"kpi-val\">1</div></div>"),
                "HTML KPI review count should be 1: " + html);
        assertTrue(
                html.contains("<span class=\"badge badge-pass\">响应一致</span>"),
                "响应一致 must render with badge-pass");
        assertTrue(html.contains("批次元数据 全量回归"));

        // Verify N+1 batch lookup is eliminated: listItems("batches") called once, getBatchLabel never called
        verify(mockState, times(1)).listItems("batches");
        verify(mockState, never()).getBatchLabel(anyString());

        // Repeat PDF export twice to confirm cached font byte[] works safely across repeated loads
        byte[] pdf1 = reportService.generateReport("PDF", jo("ids", ids));
        byte[] pdf2 = reportService.generateReport("pdf", jo("ids", ids));
        try (PDDocument d1 = PDDocument.load(pdf1);
                PDDocument d2 = PDDocument.load(pdf2)) {
            assertTrue(d1.getNumberOfPages() >= 1);
            assertTrue(d2.getNumberOfPages() >= 1);
        }

        // Invalid element type in ids throws IllegalArgumentException instead of UnsupportedOperationException
        JsonArray badIds = new JsonArray();
        badIds.add(new JsonObject());
        assertThrows(
                IllegalArgumentException.class,
                () -> reportService.generateReport("json", jo("ids", badIds)));
    }

    private static void writeUtf8(Path path, String content) throws Exception {
        Files.write(path, content.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, String> readZipEntries(byte[] zipBytes) throws Exception {
        Map<String, String> entries = new HashMap<String, String>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            byte[] buf = new byte[4096];
            while ((entry = zis.getNextEntry()) != null) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                int len;
                while ((len = zis.read(buf)) != -1) {
                    baos.write(buf, 0, len);
                }
                entries.put(entry.getName(), new String(baos.toByteArray(), StandardCharsets.UTF_8));
            }
        }
        return entries;
    }
}
