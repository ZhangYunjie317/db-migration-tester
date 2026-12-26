package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.GitScanEngine;
import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.report.ReportService;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.service.TaskService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * MCP 扫描、Git 提交、任务编排、批次、报告导出与用例状态标记工具集合。
 *
 * <p>包含工具：{@code list_services}, {@code list_git_commits}, {@code scan_sql_changes}, {@code
 * manage_task}, {@code start_batch_task}, {@code list_batches}, {@code get_scan_results}, {@code
 * import_scan_cases}, {@code export_test_report}, {@code mark_case_status}。
 */
final class McpScanTaskTools {

  static final int DEFAULT_PAGE_LIMIT = 20;
  static final int MAX_PAGE_LIMIT = 50;
  private static final int MAX_MARK_STATUS_CASES = 100;
  private static final int MAX_START_BATCH_CASES = 500;
  private static final int MAX_EXPORT_REPORT_IDS = 200;
  private static final int MAX_EXPORTED_REPORT_FILES = 50;
  private static final long MAX_EXPORTED_REPORT_AGE_MS = TimeUnit.HOURS.toMillis(24L);
  private static final int MAX_GIT_BRANCHES = 15;
  private static final int DEFAULT_GIT_COMMIT_LIMIT = 10;
  private static final int MAX_GIT_COMMIT_LIMIT = 50;
  private static final int DEFAULT_SCAN_WAIT_SECONDS = 5;
  private static final int MAX_SCAN_WAIT_SECONDS = 25;

  private final MigrationProperties migrationProperties;
  private final StateService stateService;
  private final TaskService taskService;
  private final ReportService reportService;
  private final MyBatisSqlRenderer myBatisSqlRenderer;
  private final GitScanEngine gitScanEngine;

  McpScanTaskTools(
      MigrationProperties migrationProperties,
      StateService stateService,
      TaskService taskService,
      ReportService reportService,
      MyBatisSqlRenderer myBatisSqlRenderer,
      GitScanEngine gitScanEngine) {
    this.migrationProperties = migrationProperties;
    this.stateService = stateService;
    this.taskService = taskService;
    this.reportService = reportService;
    this.myBatisSqlRenderer = myBatisSqlRenderer;
    this.gitScanEngine = gitScanEngine;
  }

  JsonObject handleListServices(JsonObject q) {
    String keyword = s(q, "keyword").trim().toLowerCase(Locale.ROOT);
    int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    List<JsonObject> matched = new ArrayList<JsonObject>();
    for (JsonObject repo : stateService.listItems("repos")) {
      String name = s(repo, "name");
      String project = s(repo, "project");
      if (!keyword.isEmpty()
          && !name.toLowerCase(Locale.ROOT).contains(keyword)
          && !project.toLowerCase(Locale.ROOT).contains(keyword)) {
        continue;
      }
      matched.add(
          jo(
              "repoId", s(repo, "id"),
              "service", name,
              "project", project,
              "path", s(repo, "path"),
              "sourceId", s(repo, "source"),
              "targetId", s(repo, "target")));
    }
    return paginate(matched, offset, limit);
  }

  JsonObject handleListGitCommits(JsonObject q) throws Exception {
    require(gitScanEngine != null, "Git 扫描引擎未就绪");
    String service = s(q, "service").trim();
    require(!service.isEmpty(), "缺少参数 service");
    JsonObject repo = findUniqueRepoByService(stateService, service);
    String repoPath = s(repo, "path").trim();
    require(!repoPath.isEmpty(), "服务未配置本地仓库路径");

    String ref = s(q, "ref").trim();
    int limit =
        McpBudgetGuard.clamp(
            n(q, "limit", DEFAULT_GIT_COMMIT_LIMIT), 1, MAX_GIT_COMMIT_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));
    boolean includeBranches = b(q, "includeBranches");

    JsonArray allCommits = gitScanEngine.commits(repoPath, ref);
    int totalCommits = allCommits.size();
    int from = Math.min(offset, totalCommits);
    int to = Math.min(from + limit, totalCommits);
    JsonArray commitsOut = new JsonArray();
    for (int i = from; i < to; i++) {
      JsonElement el = allCommits.get(i);
      if (el == null || !el.isJsonObject()) {
        continue;
      }
      JsonObject cm = el.getAsJsonObject();
      String fullId = s(cm, "id");
      String shortId = fullId.length() > 8 ? fullId.substring(0, 8) : fullId;
      commitsOut.add(
          jo(
              "id", fullId,
              "shortId", shortId,
              "parent", s(cm, "parent"),
              "message", s(cm, "message"),
              "time", s(cm, "time")));
    }

    JsonObject out = new JsonObject();
    out.addProperty("service", service);
    out.addProperty("ref", ref.isEmpty() ? "HEAD" : ref);
    out.addProperty("totalCommits", totalCommits);
    out.addProperty("offset", from);
    out.addProperty("limit", limit);
    out.addProperty("hasMore", to < totalCommits);
    out.add("commits", commitsOut);

    if (includeBranches) {
      JsonArray allBranches = gitScanEngine.branches(repoPath);
      JsonArray branchesOut = new JsonArray();
      for (int i = 0; i < allBranches.size() && i < MAX_GIT_BRANCHES; i++) {
        JsonElement el = allBranches.get(i);
        if (el == null || !el.isJsonObject()) {
          continue;
        }
        JsonObject br = el.getAsJsonObject();
        JsonObject item = jo("name", s(br, "name"), "type", s(br, "type"));
        if (b(br, "current")) {
          item.addProperty("current", true);
        }
        branchesOut.add(item);
      }
      out.addProperty("totalBranches", allBranches.size());
      out.add("branches", branchesOut);
    }

    out.addProperty(
        "nextHint",
        commitsOut.size() > 0
            ? "可选相邻提交直接调 scan_sql_changes(service='"
                + service
                + "', before=parent, after=id, waitSeconds=10, autoImport=true)"
            : "当前分支或偏移范围无提交记录");
    return out;
  }

  JsonObject handleScanSqlChanges(JsonObject q) throws Exception {
    String service = s(q, "service").trim();
    String before = s(q, "before").trim();
    String after = s(q, "after").trim();
    require(!service.isEmpty() && !before.isEmpty() && !after.isEmpty(), "service、before、after 均为必填项");
    int waitSeconds =
        McpBudgetGuard.clamp(
            n(q, "waitSeconds", DEFAULT_SCAN_WAIT_SECONDS), 0, MAX_SCAN_WAIT_SECONDS);
    boolean autoImport = b(q, "autoImport");

    JsonObject repo = findUniqueRepoByService(stateService, service);
    McpProgressSink.report(0, 1, "启动 SQL 变更扫描: " + service);
    JsonObject snap =
        taskService.startTask(
            "扫描",
            jo(
                "deep",
                b(q, "deep"),
                "repos",
                Collections.singletonList(
                    jo("id", s(repo, "id"), "before", before, "after", after))));

    String taskId = s(snap, "id");
    snap = waitTaskEventDriven(taskId, waitSeconds, snap);
    JsonObject response = buildScanTaskResponse(taskId, snap, autoImport);
    McpProgressSink.report(1, 1, "扫描任务 " + taskId + " 当前状态: " + s(snap, "state"));
    return response;
  }

  JsonObject handleManageTask(JsonObject q) throws Exception {
    String act = s(q, "action").trim().toLowerCase(Locale.ROOT);
    require(
        "status".equals(act)
            || "wait".equals(act)
            || "logs".equals(act)
            || "stop".equals(act)
            || "resume".equals(act)
            || "list".equals(act)
            || "scan_results".equals(act)
            || "import_cases".equals(act),
        "action 仅支持 status/wait/logs/stop/resume/list/scan_results/import_cases");

    if ("list".equals(act)) {
      String type = s(q, "type").trim();
      int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
      JsonObject res = taskService.listTasksSummary(type, limit);
      res.addProperty("nextHint", "可用 manage_task(taskId=..., action='status'|'wait'|'logs') 查看单个任务详情");
      return res;
    }

    if ("scan_results".equals(act)) {
      return handleGetScanResults(q);
    }
    if ("import_cases".equals(act)) {
      return handleImportScanCases(q);
    }

    String taskId = resolveTaskOrScanId(q);
    require(!taskId.isEmpty(), "缺少参数 taskId");

    if ("logs".equals(act)) {
      int cursor = Math.max(0, n(q, "logCursor", 0));
      JsonObject logPage = taskService.getTaskLogsSince(taskId, cursor);
      JsonObject snap = fetchTaskSnapshot(taskId);
      JsonObject out = logPage != null ? logPage.deepCopy() : new JsonObject();
      out.addProperty("taskId", taskId);
      if (snap != null) {
        out.addProperty("type", s(snap, "type"));
        out.addProperty("state", s(snap, "state"));
        out.addProperty("count", n(snap, "count", 0));
        out.addProperty("total", n(snap, "total", 0));
        if (!s(snap, "current").isEmpty()) {
          out.addProperty("current", s(snap, "current"));
        }
      }
      return out;
    }

    if ("stop".equals(act)) {
      JsonObject snap = taskService.stopTask(taskId);
      return McpSanitizer.compactTaskSnapshot(snap, "已发送停止信号，可稍后调 status 确认终态");
    }

    if ("resume".equals(act)) {
      JsonObject snap = taskService.resumeTask(taskId);
      return McpSanitizer.compactTaskSnapshot(
          snap, "任务已恢复运行，可调 manage_task(taskId='" + taskId + "', action='wait', waitSeconds=15) 等待完成");
    }

    // status or wait
    int defaultWait = "wait".equals(act) ? 10 : 0;
    int waitSeconds = McpBudgetGuard.clamp(n(q, "waitSeconds", defaultWait), 0, MAX_SCAN_WAIT_SECONDS);
    JsonObject snap = fetchTaskSnapshot(taskId);
    boolean isWaitPhase = "wait".equals(act) || waitSeconds > 0;
    if (isWaitPhase) {
      int curCount = Math.max(0, n(snap, "count", 0));
      int curTotal = Math.max(1, n(snap, "total", 1));
      McpProgressSink.report(curCount, curTotal, "等待任务 " + taskId + " (" + s(snap, "state") + ")");
    }
    if (waitSeconds > 0 && !isTerminalTaskState(s(snap, "state"))) {
      snap = waitTaskEventDriven(taskId, waitSeconds, snap);
    }
    if (isWaitPhase) {
      int finalTotal = Math.max(1, n(snap, "total", 1));
      int finalCount =
          isTerminalTaskState(s(snap, "state"))
              ? finalTotal
              : Math.min(finalTotal, Math.max(0, n(snap, "count", 0)));
      McpProgressSink.report(finalCount, finalTotal, "任务 " + taskId + " 当前状态: " + s(snap, "state"));
    }
    if ("扫描".equals(s(snap, "type")) && "完成".equals(s(snap, "state"))) {
      return buildScanTaskResponse(taskId, snap, b(q, "autoImport"));
    }
    String state = s(snap, "state");
    String type = s(snap, "type");
    String hint;
    if ("完成".equals(state)) {
      hint =
          "执行".equals(type)
              ? "批量执行已完成，可调 analyze_failed_cases(batchId='" + taskId + "') 聚因分析失败与差异"
              : "任务已完成";
    } else if (isTerminalTaskState(state)) {
      hint = "任务已结束(" + state + ")，可调 action='logs' 查看日志";
    } else {
      hint = "任务仍在运行，可调 manage_task(taskId='" + taskId + "', action='wait', waitSeconds=15) 继续等待";
    }
    return McpSanitizer.compactTaskSnapshot(snap, hint);
  }

  JsonObject handleStartBatchTask(JsonObject q) throws Exception {
    McpExecutionTools.validateCompareOptionsShape(q);
    String type = s(q, "type").trim();
    require(!type.isEmpty(), "缺少参数 type（exec/param）");
    JsonArray rawIds = arr(q, "caseIds");
    if (rawIds.size() == 0) {
      rawIds = arr(q, "ids");
    }
    require(rawIds.size() > 0, "缺少参数 caseIds");
    require(rawIds.size() <= MAX_START_BATCH_CASES, "单次异步批任务最多支持 " + MAX_START_BATCH_CASES + " 条用例");

    JsonObject req = new JsonObject();
    req.add("caseIds", rawIds.deepCopy());
    if (!s(q, "batchName").trim().isEmpty()) {
      req.addProperty("batchName", s(q, "batchName").trim());
    }
    if (!s(q, "note").trim().isEmpty()) {
      req.addProperty("note", s(q, "note").trim());
    }
    if (q.has("autoSample") && !q.get("autoSample").isJsonNull()) {
      req.addProperty("autoSample", b(q, "autoSample"));
    }
    McpExecutionTools.applyCompareOptions(req, q);
    req.addProperty("confirmWrite", false);
    req.addProperty("commit", false);

    JsonObject started = taskService.startMcpBatchTask(type, req);
    String tid = s(started, "taskId");
    String bid = s(started, "batchId");
    started.addProperty(
        "nextHint",
        "异步批任务已启动，请用 manage_task(taskId='"
            + tid
            + "', action='wait', waitSeconds=15) 等待完成"
            + (!bid.isEmpty()
                ? "；完成后调 analyze_failed_cases(batchId='" + bid + "') 聚因分析"
                : ""));
    return started;
  }

  JsonObject handleListBatches(JsonObject q) {
    String keyword = s(q, "keyword").trim();
    int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));
    JsonObject page = stateService.queryBatches(keyword, offset, limit);
    if (page == null) {
      page = jo("total", 0, "offset", offset, "limit", limit, "hasMore", false, "items", new JsonArray());
    }
    page.addProperty(
        "nextHint",
        n(page, "total", 0) == 0
            ? "尚无执行批次记录"
            : "可用 analyze_failed_cases(batchId=...) 或 get_test_results(batchId=...) 查看批次结果");
    return page;
  }

  JsonObject handleGetScanResults(JsonObject q) {
    String taskId = resolveTaskOrScanId(q);
    require(!taskId.isEmpty(), "缺少参数 taskId");
    String keyword = s(q, "keyword").trim().toLowerCase(Locale.ROOT);
    int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    JsonObject res = taskService.getScanResults(taskId);
    JsonArray rawCases = arr(res, "cases");
    JsonArray rawChanges = arr(res, "changes");

    List<JsonObject> rawMatched = new ArrayList<JsonObject>();
    for (JsonElement el : rawCases) {
      if (el == null || !el.isJsonObject()) {
        continue;
      }
      JsonObject c = el.getAsJsonObject();
      String name = s(c, "name");
      String path = s(c, "path");
      if (!keyword.isEmpty()
          && !name.toLowerCase(Locale.ROOT).contains(keyword)
          && !path.toLowerCase(Locale.ROOT).contains(keyword)) {
        continue;
      }
      rawMatched.add(c);
    }

    int total = rawMatched.size();
    int from = Math.min(offset, total);
    int to = Math.min(from + limit, total);
    JsonArray items = new JsonArray();
    for (int i = from; i < to; i++) {
      items.add(summarizeScanCase(rawMatched.get(i)));
    }
    return jo(
        "taskId", taskId,
        "totalChanges", rawChanges.size(),
        "total", total,
        "offset", from,
        "limit", limit,
        "hasMore", to < total,
        "items", items);
  }

  JsonObject handleImportScanCases(JsonObject q) {
    String scanId = resolveTaskOrScanId(q);
    require(!scanId.isEmpty(), "缺少参数 scanId（或 taskId）");
    JsonArray reqIds = arr(q, "ids");
    JsonArray targetIds = new JsonArray();
    int offset = Math.max(0, n(q, "offset", 0));
    int totalCandidates = 0;

    if (reqIds.size() > 0) {
      require(reqIds.size() <= MAX_PAGE_LIMIT, "单次最多导入 " + MAX_PAGE_LIMIT + " 条");
      targetIds = reqIds;
      totalCandidates = reqIds.size();
    } else {
      int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
      JsonArray scanCases = arr(taskService.getScanResults(scanId), "cases");
      totalCandidates = scanCases.size();
      int from = Math.min(offset, totalCandidates);
      for (int i = from; i < totalCandidates && targetIds.size() < limit; i++) {
        String idVal = s(scanCases.get(i).getAsJsonObject(), "id");
        if (!idVal.isEmpty()) {
          targetIds.add(idVal);
        }
      }
    }
    require(targetIds.size() > 0, "未找到可导入的扫描结果");
    taskService.importScanCases(jo("scanId", scanId, "ids", targetIds));
    int remaining =
        reqIds.size() > 0 ? 0 : Math.max(0, totalCandidates - (offset + targetIds.size()));
    JsonObject out =
        jo(
            "scanId", scanId,
            "importedCount", targetIds.size(),
            "offset", offset,
            "caseIds", targetIds);
    if (remaining > 0) {
      out.addProperty("remainingCandidates", remaining);
      out.addProperty("hasMore", true);
      out.addProperty(
          "nextHint",
          "已导入 "
              + targetIds.size()
              + " 条，剩余 "
              + remaining
              + " 条可传 offset="
              + (offset + targetIds.size())
              + " 继续导入");
    } else {
      out.addProperty("nextHint", "已导入用例库，可用 get_pending_cases 或 generate_test_parameters 批量取参");
    }
    return out;
  }

  JsonObject handleExportTestReport(JsonObject q) throws Exception {
    JsonArray ids = arr(q, "ids");
    require(ids.size() > 0, "请选择至少一条执行记录 ids");
    require(ids.size() <= MAX_EXPORT_REPORT_IDS, "单次最多导出 " + MAX_EXPORT_REPORT_IDS + " 条执行记录");
    String fmt = s(q, "format").trim().toLowerCase(Locale.ROOT);
    require(McpCatalogSupport.ALLOWED_REPORT_FORMATS.contains(fmt), "format 仅支持 xlsx/html/pdf/json");
    LinkedHashSet<String> uniqueTrimmed = new LinkedHashSet<String>();
    for (JsonElement el : ids) {
      if (el != null && !el.isJsonNull()) {
        require(el.isJsonPrimitive(), "字段类型无效: ids");
        String v = el.getAsString().trim();
        if (!v.isEmpty()) {
          uniqueTrimmed.add(v);
        }
      }
    }
    require(!uniqueTrimmed.isEmpty(), "请选择至少一条执行记录 ids");

    // Avoid full-table scan and double detail_json CLOB load: prefer lightweight ID existence check.
    List<String> validIds = new ArrayList<String>();
    JsonObject checkedSql = stateService.checkExistingRunIds(uniqueTrimmed);
    if (checkedSql != null && checkedSql.has("ids") && checkedSql.get("ids").isJsonArray()) {
      Set<String> existingSet = new HashSet<String>();
      for (JsonElement el : arr(checkedSql, "ids")) {
        if (el != null && el.isJsonPrimitive()) {
          existingSet.add(el.getAsString());
        }
      }
      for (String candidate : uniqueTrimmed) {
        if (existingSet.contains(candidate)) {
          validIds.add(candidate);
        }
      }
    } else {
      Set<String> existingBySql = stateService.findExistingRunIds(uniqueTrimmed);
      if (existingBySql != null && !existingBySql.isEmpty()) {
        for (String candidate : uniqueTrimmed) {
          if (existingBySql.contains(candidate)) {
            validIds.add(candidate);
          }
        }
      } else {
        List<JsonObject> runSummaries = stateService.listItems("runs");
        if (runSummaries != null && !runSummaries.isEmpty()) {
          Set<String> existingSet = new HashSet<String>(runSummaries.size() * 2);
          for (JsonObject r : runSummaries) {
            String rid = s(r, "id").trim();
            if (!rid.isEmpty()) {
              existingSet.add(rid);
            }
          }
          for (String candidate : uniqueTrimmed) {
            if (existingSet.contains(candidate)) {
              validIds.add(candidate);
            }
          }
        } else {
          List<JsonObject> validRuns =
              stateService.getFullRunsByIds(new ArrayList<String>(uniqueTrimmed));
          if (validRuns != null) {
            for (JsonObject r : validRuns) {
              String rid = s(r, "id").trim();
              if (!rid.isEmpty()) {
                validIds.add(rid);
              }
            }
          }
        }
      }
    }
    require(!validIds.isEmpty(), "请选择测试记录");

    JsonArray cleanIdsArr = new JsonArray();
    for (String vid : validIds) {
      cleanIdsArr.add(vid);
    }
    JsonObject cleanReq = q.deepCopy();
    cleanReq.add("ids", cleanIdsArr);
    byte[] data = reportService.generateReport(fmt, cleanReq);
    Path root = migrationProperties.getRootPath();
    Files.createDirectories(root);
    Path out = root.resolve("report-" + id() + "." + fmt);
    Files.write(out, data);
    cleanupOldExportedReports(root, out);
    String normalizedPath = out.toAbsolutePath().normalize().toString().replace('\\', '/');
    return jo(
        "file", out.getFileName().toString(),
        "path", normalizedPath,
        "format", fmt,
        "count", validIds.size());
  }

  JsonObject handleMarkCaseStatus(JsonObject q) {
    JsonArray ids = new JsonArray();
    Set<String> seen = new LinkedHashSet<String>();
    if (q.has("caseIds") && q.get("caseIds").isJsonArray()) {
      for (JsonElement el : arr(q, "caseIds")) {
        if (el != null && el.isJsonPrimitive()) {
          String v = el.getAsString().trim();
          if (!v.isEmpty() && seen.add(v)) {
            ids.add(v);
          }
        }
      }
    }
    String single = s(q, "caseId").trim();
    if (!single.isEmpty() && seen.add(single)) {
      ids.add(single);
    }
    require(ids.size() > 0, "缺少参数 caseId 或 caseIds");
    require(ids.size() <= MAX_MARK_STATUS_CASES, "单次最多标记 " + MAX_MARK_STATUS_CASES + " 条用例");
    require(!s(q, "note").trim().isEmpty(), "请提供处理依据");
    return stateService.reviewCases(ids, s(q, "decision"), s(q, "note"), true);
  }

  // ---- Internal Helpers ----

  static JsonObject findUniqueRepoByService(StateService stateService, String service) {
    List<JsonObject> matches = new ArrayList<JsonObject>();
    List<String> available = new ArrayList<String>();
    for (JsonObject repo : stateService.listItems("repos")) {
      String name = s(repo, "name");
      if (!name.isEmpty() && available.size() < 15) {
        available.add(name);
      }
      if (name.equals(service)) {
        matches.add(repo);
      }
    }
    if (matches.size() != 1) {
      String availHint =
          available.isEmpty() ? "当前尚无已配置微服务" : "可用服务: " + available;
      throw new IllegalArgumentException(
          "服务不存在或重名: " + service + "（" + availHint + "，请先调用 list_services 确认）");
    }
    return matches.get(0);
  }

  private static boolean isTerminalTaskState(String state) {
    return "完成".equals(state)
        || "失败".equals(state)
        || "已中止".equals(state)
        || "保存失败".equals(state);
  }

  private JsonObject waitTaskEventDriven(String taskId, int waitSeconds, JsonObject initialSnap) {
    JsonObject snap = initialSnap;
    if (waitSeconds <= 0
        || taskId == null
        || taskId.isEmpty()
        || isTerminalTaskState(s(snap, "state"))) {
      return snap;
    }
    JsonObject waited = null;
    if (McpProgressSink.isBound()) {
      final McpProgressSink.Listener listener = McpProgressSink.current();
      waited =
          taskService.waitForTask(
              taskId,
              waitSeconds * 1000L,
              new java.util.function.Consumer<JsonObject>() {
                @Override
                public void accept(JsonObject cur) {
                  if (cur == null) {
                    return;
                  }
                  int count = Math.max(0, n(cur, "count", 0));
                  int total = Math.max(1, n(cur, "total", 1));
                  String curName = s(cur, "current");
                  String msg =
                      "任务 "
                          + taskId
                          + " 进度 "
                          + count
                          + "/"
                          + total
                          + (curName.isEmpty() ? "" : " (" + curName + ")");
                  McpProgressSink.reportTo(listener, (double) count, Double.valueOf((double) total), msg);
                }
              });
    }
    if (waited == null) {
      waited = taskService.waitForTask(taskId, waitSeconds * 1000L);
    }
    if (waited != null) {
      return waited;
    }
    // Compatibility fallback for unstubbed Mockito mocks in legacy unit tests
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(waitSeconds);
    while (System.nanoTime() < deadline) {
      try {
        Thread.sleep(100L);
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        break;
      }
      JsonObject logsRes = taskService.getLogs(taskId);
      if (logsRes != null && logsRes.has("task") && logsRes.get("task").isJsonObject()) {
        snap = obj(logsRes, "task");
      }
      if (isTerminalTaskState(s(snap, "state"))) {
        break;
      }
    }
    return snap;
  }

  private JsonObject buildScanTaskResponse(String taskId, JsonObject snap, boolean autoImport) {
    String state = s(snap, "state");
    if ("完成".equals(state)) {
      JsonObject scanRes = taskService.getScanResults(taskId);
      JsonArray rawCases = arr(scanRes, "cases");
      JsonArray rawChanges = arr(scanRes, "changes");

      int previewLimit = Math.min(DEFAULT_PAGE_LIMIT, rawCases.size());
      JsonArray summaryItems = new JsonArray();
      for (int i = 0; i < previewLimit; i++) {
        JsonElement el = rawCases.get(i);
        if (el != null && el.isJsonObject()) {
          summaryItems.add(summarizeScanCase(el.getAsJsonObject()));
        }
      }
      JsonObject scanSummary =
          jo(
              "totalCases", rawCases.size(),
              "totalChanges", rawChanges.size(),
              "hasMore", rawCases.size() > previewLimit,
              "items", summaryItems);

      int importedCount = 0;
      JsonArray importedCaseIds = null;
      boolean importTruncated = false;
      int remainingCandidates = 0;
      if (autoImport) {
        importedCaseIds = new JsonArray();
        for (int i = 0; i < rawCases.size() && importedCaseIds.size() < MAX_PAGE_LIMIT; i++) {
          JsonElement el = rawCases.get(i);
          if (el != null && el.isJsonObject()) {
            String cidVal = s(el.getAsJsonObject(), "id");
            if (!cidVal.isEmpty()) {
              importedCaseIds.add(cidVal);
            }
          }
        }
        if (importedCaseIds.size() > 0) {
          taskService.importScanCases(jo("scanId", taskId, "ids", importedCaseIds));
          importedCount = importedCaseIds.size();
        }
        if (rawCases.size() > importedCount) {
          importTruncated = true;
          remainingCandidates = rawCases.size() - importedCount;
        }
      }

      String hint;
      if (autoImport && importedCount > 0) {
        hint =
            importTruncated
                ? "扫描完成并自动导入前 "
                    + importedCount
                    + " 条用例，剩余 "
                    + remainingCandidates
                    + " 条可调 manage_task(taskId='"
                    + taskId
                    + "', action='import_cases', offset="
                    + importedCount
                    + ") 分批导入"
                : "扫描已完成并自动导入 "
                    + importedCount
                    + " 条用例，可直接调用 generate_test_parameters(caseIds=...) 批量取参";
      } else if (rawCases.size() == 0) {
        hint = "扫描已完成，指定提交区间未发现 SQL 变更";
      } else {
        hint =
            "扫描已完成，可调用 manage_task(taskId='"
                + taskId
                + "', action='import_cases') 导入用例，或 action='scan_results' 翻页查看";
      }
      JsonObject out = McpSanitizer.compactTaskSnapshot(snap, hint);
      out.add("scanSummary", scanSummary);
      if (autoImport) {
        out.addProperty("importedCount", importedCount);
        out.add("importedCaseIds", importedCaseIds);
        if (importTruncated) {
          out.addProperty("importTruncated", true);
          out.addProperty("remainingCandidates", remainingCandidates);
        }
      }
      return out;
    }

    String hint =
        isTerminalTaskState(state)
            ? "扫描已结束(" + state + ")，可用 manage_task(taskId='" + taskId + "', action='logs') 查看日志或 resume 续扫"
            : "扫描仍在后台进行中，请用 manage_task(taskId='" + taskId + "', action='wait', waitSeconds=15) 等待完成";
    return McpSanitizer.compactTaskSnapshot(snap, hint);
  }

  private JsonObject fetchTaskSnapshot(String taskId) {
    JsonObject snap = taskService.getTask(taskId);
    if (snap != null) {
      return snap;
    }
    JsonObject logs = taskService.getLogs(taskId);
    return (logs != null && logs.has("task") && logs.get("task").isJsonObject())
        ? obj(logs, "task")
        : new JsonObject();
  }

  private static String resolveTaskOrScanId(JsonObject q) {
    String tid = s(q, "taskId").trim();
    if (!tid.isEmpty()) {
      return tid;
    }
    return s(q, "scanId").trim();
  }

  private JsonObject summarizeScanCase(JsonObject c) {
    String oldScript = s(c, "oldScript");
    String newScript = s(c, "newScript");
    return jo(
        "id", s(c, "id"),
        "name", s(c, "name"),
        "service", s(c, "service"),
        "path", s(c, "path"),
        "status", s(c, "status"),
        "kind", McpMetadataInspector.safeSqlKind(oldScript, newScript),
        "tables", McpMetadataInspector.extractTables(oldScript, newScript),
        "paramNames", myBatisSqlRenderer.extractParamNames(oldScript + " " + newScript));
  }

  private static void cleanupOldExportedReports(Path root, Path justWritten) {
    try {
      List<Path> reports = new ArrayList<Path>();
      try (DirectoryStream<Path> ds = Files.newDirectoryStream(root, "report-*")) {
        for (Path p : ds) {
          if (Files.isRegularFile(p)) {
            reports.add(p);
          }
        }
      }
      long cutoffMs = System.currentTimeMillis() - MAX_EXPORTED_REPORT_AGE_MS;
      List<Path> kept = new ArrayList<Path>();
      for (Path p : reports) {
        if (justWritten != null && p.equals(justWritten)) {
          kept.add(p);
          continue;
        }
        long modMs = Files.getLastModifiedTime(p).toMillis();
        if (modMs < cutoffMs) {
          Files.deleteIfExists(p);
        } else {
          kept.add(p);
        }
      }
      if (kept.size() > MAX_EXPORTED_REPORT_FILES) {
        Collections.sort(
            kept,
            new Comparator<Path>() {
              @Override
              public int compare(Path a, Path b) {
                try {
                  return Long.compare(
                      Files.getLastModifiedTime(b).toMillis(),
                      Files.getLastModifiedTime(a).toMillis());
                } catch (Exception e) {
                  return 0;
                }
              }
            });
        for (int i = MAX_EXPORTED_REPORT_FILES; i < kept.size(); i++) {
          Path p = kept.get(i);
          if (justWritten == null || !p.equals(justWritten)) {
            Files.deleteIfExists(p);
          }
        }
      }
    } catch (Throwable ignored) {
    }
  }

  private static JsonObject paginate(List<JsonObject> all, int offset, int limit) {
    int total = all.size();
    int from = Math.min(offset, total);
    int to = Math.min(from + limit, total);
    JsonArray items = new JsonArray();
    for (int i = from; i < to; i++) {
      items.add(all.get(i));
    }
    return jo(
        "total", total,
        "offset", from,
        "limit", limit,
        "hasMore", to < total,
        "items", items);
  }
}
