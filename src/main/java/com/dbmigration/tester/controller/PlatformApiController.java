package com.dbmigration.tester.controller;

import static com.dbmigration.tester.util.JsonUtil.G_COMPACT;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.parse;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;
import static com.dbmigration.tester.util.JsonUtil.utf;

import com.dbmigration.tester.engine.GitScanEngine;
import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.ResultComparator;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.engine.SqlParameterSampler;
import com.dbmigration.tester.mcp.McpBridgeService;
import com.dbmigration.tester.report.ReportService;
import com.dbmigration.tester.service.HttpTestService;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.service.TaskService;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import javax.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PlatformApiController {

    private static final int MAX_JSON_BYTES = 8 * 1024 * 1024;
    private static final int MAX_UPLOAD_BYTES = 80 * 1024 * 1024;
    private static final String JSON_CONTENT_TYPE = "application/json;charset=utf-8";
    private static final Pattern REPORT_FORMAT_PATTERN = Pattern.compile("^[a-zA-Z0-9]+$");

    private final StateService stateService;
    private final JdbcConnectionManager jdbcConnectionManager;
    private final TaskService taskService;
    private final HttpTestService httpTestService;
    private final GitScanEngine gitScanEngine;
    private final MyBatisSqlRenderer renderer;
    private final SqlExecutionEngine sqlExecutionEngine;
    private final SqlParameterSampler sampler;
    private final ResultComparator comparator;
    private final ReportService reportService;
    private final McpBridgeService mcpBridgeService;

    public PlatformApiController(
            StateService stateService,
            JdbcConnectionManager jdbcConnectionManager,
            TaskService taskService,
            HttpTestService httpTestService,
            GitScanEngine gitScanEngine,
            MyBatisSqlRenderer renderer,
            SqlExecutionEngine sqlExecutionEngine,
            SqlParameterSampler sampler,
            ResultComparator comparator,
            ReportService reportService,
            McpBridgeService mcpBridgeService) {
        this.stateService = stateService;
        this.jdbcConnectionManager = jdbcConnectionManager;
        this.taskService = taskService;
        this.httpTestService = httpTestService;
        this.gitScanEngine = gitScanEngine;
        this.renderer = renderer;
        this.sqlExecutionEngine = sqlExecutionEngine;
        this.sampler = sampler;
        this.comparator = comparator;
        this.reportService = reportService;
        this.mcpBridgeService = mcpBridgeService;
    }

    @PostMapping("/api/state")
    public ResponseEntity<byte[]> state() throws Exception {
        return json(stateService.publicState());
    }

    @PostMapping("/api/meta")
    public ResponseEntity<byte[]> meta() throws Exception {
        return json(stateService.publicMeta());
    }

    @PostMapping("/api/save")
    public ResponseEntity<byte[]> save(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        stateService.saveItem(s(q, "type"), obj(q, "item"));
        return json(b(q, "compact") ? stateService.publicMeta() : stateService.publicState());
    }

    @PostMapping("/api/cases/review")
    public ResponseEntity<byte[]> reviewCases(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        require(!q.has("ids") || q.get("ids").isJsonArray(), "字段类型无效: ids");
        return json(stateService.reviewCases(com.dbmigration.tester.util.JsonUtil.arr(q, "ids"),
                s(q, "decision"), s(q, "note"), false));
    }

    @PostMapping("/api/cases/delete")
    public ResponseEntity<byte[]> deleteCases(HttpServletRequest request) throws Exception {
        stateService.deleteCases(com.dbmigration.tester.util.JsonUtil.arr(parseBody(request), "ids"));
        return json(stateService.publicMeta());
    }

    @PostMapping("/api/delete")
    public ResponseEntity<byte[]> delete(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        stateService.deleteItem(s(q, "type"), s(q, "id"));
        return json(b(q, "compact") ? stateService.publicMeta() : stateService.publicState());
    }

    @PostMapping("/api/upload")
    public ResponseEntity<byte[]> upload(HttpServletRequest request) throws Exception {
        byte[] bytes = readBytes(request.getInputStream(), MAX_UPLOAD_BYTES);
        String name = request.getHeader("X-Driver-Name");
        String clazz = request.getHeader("X-Driver-Class");
        String nameEncoding = request.getHeader("X-Name-Encoding");
        return json(stateService.uploadDriver(name, clazz, nameEncoding, true, bytes));
    }

    @PostMapping("/api/testConnection")
    public ResponseEntity<byte[]> testConnection(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        boolean hasId = q.has("id") && !s(q, "id").trim().isEmpty();
        boolean isDraft =
                (q.has("url") && !s(q, "url").trim().isEmpty())
                        || (q.has("driver") && !s(q, "driver").trim().isEmpty())
                        || !hasId;
        long startedAt = System.currentTimeMillis();
        try (Connection c =
                isDraft
                        ? jdbcConnectionManager.connectDraft(
                                s(q, "id"),
                                s(q, "driver"),
                                s(q, "url"),
                                s(q, "user"),
                                s(q, "password"),
                                s(q, "schema"))
                        : jdbcConnectionManager.verifyConnection(s(q, "id"))) {
            long latencyMs = Math.max(1L, System.currentTimeMillis() - startedAt);
            return json(
                    jo(
                            "message",
                            "连接成功",
                            "product",
                            c.getMetaData().getDatabaseProductName(),
                            "version",
                            c.getMetaData().getDatabaseProductVersion(),
                            "latencyMs",
                            latencyMs));
        }
    }

    @PostMapping("/api/discover")
    public ResponseEntity<byte[]> discover(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        return json(gitScanEngine.discover(s(q, "path")));
    }

    @PostMapping("/api/branches")
    public ResponseEntity<byte[]> branches(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        return json(gitScanEngine.branches(s(q, "path")));
    }

    @PostMapping("/api/commits")
    public ResponseEntity<byte[]> commits(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        return json(gitScanEngine.commits(s(q, "path"), s(q, "ref")));
    }

    @PostMapping("/api/infer")
    public ResponseEntity<byte[]> infer(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        return json(sqlExecutionEngine.inferDatasources(q));
    }

    @PostMapping("/api/render")
    public ResponseEntity<byte[]> render(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        return json(
                jo(
                        "oracle",
                        renderer.render(s(q, "oldScript"), obj(q, "params")).toJson(),
                        "gauss",
                        renderer.render(s(q, "newScript"), obj(q, "params")).toJson()));
    }

    @PostMapping("/api/generate")
    public ResponseEntity<byte[]> generate(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        return json(sampler.generate(q, n(q, "max", 3), null));
    }

    @PostMapping("/api/run")
    public ResponseEntity<byte[]> run(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        if (!b(q, "allowFullTableDml")) {
            q.addProperty("requireWhereClause", true);
        }
        return json(sqlExecutionEngine.execute(q));
    }

    @PostMapping("/api/record")
    public ResponseEntity<byte[]> record(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        return json(stateService.getFullRun(s(q, "id")));
    }

    @PostMapping("/api/align")
    public ResponseEntity<byte[]> align(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        JsonObject r = stateService.getFullRun(s(q, "id"));
        JsonObject merged = r.deepCopy();
        for (String optKey :
                new String[] {
                    "emptyStringAsNull",
                    "ignoreMidnightTime",
                    "numericTolerance",
                    "ignoreColumns",
                    "compareOptions"
                }) {
            if (q.has(optKey)) {
                merged.add(optKey, q.get(optKey));
            }
        }
        ResultComparator.CompareOptions opts = ResultComparator.CompareOptions.fromJson(merged);
        return json(comparator.align(obj(r, "oracle"), obj(r, "gauss"), s(q, "keys"), opts));
    }

    @PostMapping("/api/batchName")
    public ResponseEntity<byte[]> batchName(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        stateService.updateBatch(s(q, "id"), s(q, "name"), s(q, "note"));
        return json(b(q, "compact") ? stateService.publicMeta() : stateService.publicState());
    }

    @PostMapping("/api/apiRun")
    public ResponseEntity<byte[]> apiRun(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        return json(httpTestService.apiRun(q));
    }

    @PostMapping("/api/apiBatchRun")
    public ResponseEntity<byte[]> apiBatchRun(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        return json(httpTestService.apiBatchRun(q));
    }

    @PostMapping("/api/cases/query")
    public ResponseEntity<byte[]> queryCases(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        Boolean pending = null;
        if (q.has("pending") && !q.get("pending").isJsonNull()) {
            JsonElement pendingEl = q.get("pending");
            require(pendingEl.isJsonPrimitive(), "字段类型无效: pending");
            com.google.gson.JsonPrimitive prim = pendingEl.getAsJsonPrimitive();
            if (prim.isBoolean()) {
                pending = Boolean.valueOf(prim.getAsBoolean());
            } else if (prim.isString()) {
                String trimmed = prim.getAsString().trim();
                if ("true".equalsIgnoreCase(trimmed)) {
                    pending = Boolean.TRUE;
                } else if ("false".equalsIgnoreCase(trimmed)) {
                    pending = Boolean.FALSE;
                } else if (!trimmed.isEmpty()) {
                    throw new IllegalArgumentException("字段类型无效: pending");
                }
            } else {
                throw new IllegalArgumentException("字段类型无效: pending");
            }
        }
        int offset = Math.max(0, n(q, "offset", 0));
        int limit = Math.max(1, Math.min(500, n(q, "limit", 25)));
        return json(
                stateService.queryCases(
                        s(q, "service"),
                        s(q, "status"),
                        s(q, "keyword"),
                        pending,
                        s(q, "filter"),
                        offset,
                        limit, arr(q, "importedIds")));
    }

    @PostMapping("/api/runs/query")
    public ResponseEntity<byte[]> queryRuns(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        int offset = Math.max(0, n(q, "offset", 0));
        int limit = Math.max(1, Math.min(200, n(q, "limit", 25)));
        if (q.has("previewIds")) {
            require(q.get("previewIds").isJsonArray(), "字段类型无效: previewIds");
            return json(stateService.previewRuns(arr(q, "previewIds")));
        }
        if (q.has("latest")) return json(stateService.reportPage(q, offset, limit));
        return json(
                stateService.queryRuns(
                        s(q, "caseId"), s(q, "batchId"), s(q, "keyword"), offset, limit));
    }

    @PostMapping("/api/tasks")
    public ResponseEntity<byte[]> tasks() throws Exception {
        return json(taskService.listTasks());
    }

    @PostMapping("/api/start")
    public ResponseEntity<byte[]> start(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        return json(taskService.startTask(s(q, "type"), q));
    }

    @PostMapping("/api/logs")
    public ResponseEntity<byte[]> logs(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        return json(taskService.getLogs(s(q, "id")));
    }

    @PostMapping("/api/stop")
    public ResponseEntity<byte[]> stop(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        return json(taskService.stopTask(s(q, "id")));
    }

    @PostMapping("/api/resume")
    public ResponseEntity<byte[]> resume(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        return json(taskService.resumeTask(s(q, "id")));
    }

    @PostMapping("/api/results")
    public ResponseEntity<byte[]> results(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        return json(taskService.getScanResults(s(q, "id")));
    }

    @PostMapping("/api/import")
    public ResponseEntity<byte[]> importCases(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        return json(jo("ok", true, "insertedIds", taskService.importScanCases(q)));
    }

    @PostMapping("/api/task/delete")
    public ResponseEntity<byte[]> deleteTask(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        taskService.deleteTask(s(q, "id"));
        return json(jo("ok", true));
    }

    @PostMapping("/api/tasks/delete")
    public ResponseEntity<byte[]> deleteTasks(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        List<String> ids = new ArrayList<String>();
        for (JsonElement el : arr(q, "ids")) {
            if (el != null && el.isJsonPrimitive()) {
                ids.add(el.getAsString());
            }
        }
        return json(taskService.deleteTasks(ids));
    }

    @PostMapping("/api/cleanup")
    public ResponseEntity<byte[]> cleanup(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        int keep = n(q, "keep", n(q, "keepCount", 200));
        int days = n(q, "days", n(q, "keepDays", 0));
        int removed = stateService.cleanupOldRuns(keep, days);
        if (b(q, "compact")) {
            return json(jo("removed", removed, "meta", stateService.publicMeta()));
        }
        return json(jo("removed", removed, "state", stateService.publicState()));
    }

    @GetMapping("/api/mcp/settings")
    public ResponseEntity<byte[]> getMcpSettings(
            @RequestParam(value = "includeSchemas", required = false) Boolean includeSchemas,
            @RequestParam(value = "includeAudit", required = false) Boolean includeAudit)
            throws Exception {
        JsonObject q = null;
        if (includeSchemas != null || includeAudit != null) {
            q = new JsonObject();
            if (includeSchemas != null) {
                q.addProperty("includeSchemas", includeSchemas.booleanValue());
            }
            if (includeAudit != null) {
                q.addProperty("includeAudit", includeAudit.booleanValue());
            }
        }
        return json(mcpBridgeService.getOrUpdateSettings(q));
    }

    @PostMapping("/api/mcp/settings")
    public ResponseEntity<byte[]> mcpSettings(HttpServletRequest request) throws Exception {
        JsonObject q = parseBody(request);
        String incParam = request.getParameter("includeSchemas");
        if (!q.has("includeSchemas") && incParam != null && !incParam.trim().isEmpty()) {
            q.addProperty("includeSchemas", Boolean.parseBoolean(incParam.trim()));
        }
        String incAuditParam = request.getParameter("includeAudit");
        if (!q.has("includeAudit") && incAuditParam != null && !incAuditParam.trim().isEmpty()) {
            q.addProperty("includeAudit", Boolean.parseBoolean(incAuditParam.trim()));
        }
        return json(mcpBridgeService.getOrUpdateSettings(q));
    }

    @RequestMapping(
            value = "/api/mcp/audit",
            method = {RequestMethod.GET, RequestMethod.POST})
    public ResponseEntity<byte[]> mcpAudit(HttpServletRequest request) throws Exception {
        JsonObject q =
                "POST".equalsIgnoreCase(request.getMethod())
                        ? parseBody(request)
                        : new JsonObject();
        String tool = firstNonBlank(request.getParameter("tool"), s(q, "tool"));
        String status = firstNonBlank(request.getParameter("status"), s(q, "status"));
        String keyword = firstNonBlank(request.getParameter("keyword"), s(q, "keyword"));
        Long minMs = parseOptionalLong(request.getParameter("minMs"), q, "minMs");
        Boolean truncatedOnly =
                parseOptionalBoolean(request.getParameter("truncatedOnly"), q, "truncatedOnly");
        String sortBy = firstNonBlank(request.getParameter("sortBy"), s(q, "sortBy"));
        String sortDir = firstNonBlank(request.getParameter("sortDir"), s(q, "sortDir"));
        int limit = parseOptionalInt(request.getParameter("limit"), q, "limit", 50);
        int offset = parseOptionalInt(request.getParameter("offset"), q, "offset", 0);
        return json(
                mcpBridgeService.queryAudit(
                        tool, status, keyword, minMs, truncatedOnly, sortBy, sortDir, limit, offset));
    }

    @PostMapping("/api/mcp/audit/clear")
    public ResponseEntity<byte[]> clearMcpAudit() {
        return json(mcpBridgeService.clearAuditAndGetSummary());
    }

    @PostMapping("/api/report/{format}")
    public ResponseEntity<byte[]> report(
            @PathVariable("format") String format, HttpServletRequest request) throws Exception {
        require(
                format != null && REPORT_FORMAT_PATTERN.matcher(format).matches(),
                "格式不支持");
        String normalizedFormat = ReportService.normalizeFormat(format);
        JsonObject q = parseBody(request);
        byte[] data = reportService.generateReport(normalizedFormat, q);
        String contentType = reportService.contentType(normalizedFormat);
        return ResponseEntity.ok()
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=migration-report." + normalizedFormat)
                .header(HttpHeaders.CONTENT_TYPE, contentType)
                .body(data);
    }

    private ResponseEntity<byte[]> json(Object payload) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, JSON_CONTENT_TYPE)
                .body(utf(G_COMPACT.toJson(payload)));
    }

    private JsonObject parseBody(HttpServletRequest request) throws IOException {
        byte[] raw = readBytes(request.getInputStream(), MAX_JSON_BYTES);
        if (raw.length == 0) {
            return new JsonObject();
        }
        String text = new String(raw, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) {
            return new JsonObject();
        }
        return parse(text);
    }

    private static String firstNonBlank(String param, String fallback) {
        if (param != null && !param.trim().isEmpty()) {
            return param.trim();
        }
        return fallback == null ? "" : fallback.trim();
    }

    private static Long parseOptionalLong(String param, JsonObject q, String key) {
        if (param != null && !param.trim().isEmpty()) {
            try {
                return Long.valueOf(Long.parseLong(param.trim()));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("字段类型无效: " + key);
            }
        }
        if (q != null && q.has(key) && !q.get(key).isJsonNull()) {
            JsonElement el = q.get(key);
            require(el.isJsonPrimitive(), "字段类型无效: " + key);
            try {
                return Long.valueOf(el.getAsLong());
            } catch (Exception e) {
                throw new IllegalArgumentException("字段类型无效: " + key);
            }
        }
        return null;
    }

    private static Boolean parseOptionalBoolean(String param, JsonObject q, String key) {
        if (param != null && !param.trim().isEmpty()) {
            String trimmed = param.trim().toLowerCase(java.util.Locale.ROOT);
            if ("true".equals(trimmed) || "1".equals(trimmed)) {
                return Boolean.TRUE;
            }
            if ("false".equals(trimmed) || "0".equals(trimmed)) {
                return Boolean.FALSE;
            }
            throw new IllegalArgumentException("字段类型无效: " + key);
        }
        if (q != null && q.has(key) && !q.get(key).isJsonNull()) {
            JsonElement el = q.get(key);
            require(el.isJsonPrimitive(), "字段类型无效: " + key);
            com.google.gson.JsonPrimitive prim = el.getAsJsonPrimitive();
            if (prim.isBoolean()) {
                return Boolean.valueOf(prim.getAsBoolean());
            }
            if (prim.isString()) {
                String trimmed = prim.getAsString().trim().toLowerCase(java.util.Locale.ROOT);
                if ("true".equals(trimmed) || "1".equals(trimmed)) {
                    return Boolean.TRUE;
                }
                if ("false".equals(trimmed) || "0".equals(trimmed)) {
                    return Boolean.FALSE;
                }
                throw new IllegalArgumentException("字段类型无效: " + key);
            }
            throw new IllegalArgumentException("字段类型无效: " + key);
        }
        return null;
    }

    private static int parseOptionalInt(
            String param, JsonObject q, String key, int defaultValue) {
        if (param != null && !param.trim().isEmpty()) {
            try {
                return Integer.parseInt(param.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("字段类型无效: " + key);
            }
        }
        return n(q, key, defaultValue);
    }

    private static byte[] readBytes(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int len;
        while ((len = in.read(buf)) != -1) {
            if (out.size() + len > maxBytes) {
                throw new IOException("内容超过限制");
            }
            out.write(buf, 0, len);
        }
        return out.toByteArray();
    }
}
