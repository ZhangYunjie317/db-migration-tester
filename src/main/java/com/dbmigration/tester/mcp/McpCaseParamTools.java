package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.engine.SqlParameterSampler;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * MCP 用例检索、详情、表元数据、参数采样与参数验证工具集合。
 *
 * <p>包含工具：{@code get_pending_cases}, {@code get_case_detail}, {@code get_table_metadata}, {@code
 * generate_test_parameters}, {@code validate_test_parameters}, {@code sample_test_data}。
 */
final class McpCaseParamTools {

  private static final int DEFAULT_PAGE_LIMIT = McpScanTaskTools.DEFAULT_PAGE_LIMIT;
  private static final int MAX_PAGE_LIMIT = McpScanTaskTools.MAX_PAGE_LIMIT;
  private static final int MAX_BATCH_CASES = McpExecutionTools.MAX_BATCH_CASES;
  private static final long EXEC_DEADLINE_SECONDS = McpExecutionTools.EXEC_DEADLINE_SECONDS;
  private static final long SAMPLE_DEADLINE_SECONDS = 48L;

  private final StateService stateService;
  private final SqlExecutionEngine sqlExecutionEngine;
  private final SqlParameterSampler sqlParameterSampler;
  private final MyBatisSqlRenderer myBatisSqlRenderer;
  private final McpMetadataInspector metadataInspector;
  private final McpExecutionTools executionTools;
  private final ThreadPoolExecutor mcpExecPool;
  private final ThreadPoolExecutor mcpSamplePool;
  private final Object caseValidateLock;
  private final ThreadLocal<Boolean> currentCallCacheHit;

  McpCaseParamTools(
      StateService stateService,
      SqlExecutionEngine sqlExecutionEngine,
      SqlParameterSampler sqlParameterSampler,
      MyBatisSqlRenderer myBatisSqlRenderer,
      McpMetadataInspector metadataInspector,
      McpExecutionTools executionTools,
      ThreadPoolExecutor mcpExecPool,
      ThreadPoolExecutor mcpSamplePool,
      Object caseValidateLock,
      ThreadLocal<Boolean> currentCallCacheHit) {
    this.stateService = stateService;
    this.sqlExecutionEngine = sqlExecutionEngine;
    this.sqlParameterSampler = sqlParameterSampler;
    this.myBatisSqlRenderer = myBatisSqlRenderer;
    this.metadataInspector = metadataInspector;
    this.executionTools = executionTools;
    this.mcpExecPool = mcpExecPool;
    this.mcpSamplePool = mcpSamplePool;
    this.caseValidateLock = caseValidateLock;
    this.currentCallCacheHit = currentCallCacheHit;
  }

  JsonObject handleGetPendingCases(JsonObject q) {
    String service = s(q, "service").trim();
    String scope = s(q, "scope").trim();
    String statusFilter = s(q, "status").trim();
    String keyword = s(q, "keyword").trim();
    String kind = s(q, "kind").trim();
    String format = s(q, "format").trim().toLowerCase(Locale.ROOT);
    if (format.isEmpty()) {
      format = "objects";
    }
    require("objects".equals(format) || "compact".equals(format), "format 仅支持 objects/compact");
    Boolean hasParamsFilter = null;
    if (q.has("hasParams") && !q.get("hasParams").isJsonNull()) {
      hasParamsFilter = Boolean.valueOf(b(q, "hasParams"));
    }
    int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    List<JsonObject> pageSlice = null;
    int total = 0;
    int actualOffset = offset;
    boolean usedSql = false;

    JsonObject sqlPage =
        hasParamsFilter == null
            ? stateService.queryCasesForMcp(
                service, scope, statusFilter, keyword, kind, offset, limit)
            : stateService.queryCasesForMcp(
                service, scope, statusFilter, keyword, kind, hasParamsFilter, offset, limit);
    if (sqlPage != null) {
      usedSql = true;
      JsonArray rawArr = arr(sqlPage, "items");
      total = n(sqlPage, "total", rawArr.size());
      actualOffset = n(sqlPage, "offset", offset);
      pageSlice = new ArrayList<JsonObject>(rawArr.size());
      for (JsonElement el : rawArr) {
        if (el != null && el.isJsonObject()) {
          pageSlice.add(el.getAsJsonObject());
        }
      }
    }

    if (!usedSql) {
      // Fallback for unit tests that mock stateService.listItems("cases") instead of queryCasesForMcp
      String serviceLower = service.toLowerCase(Locale.ROOT);
      String statusLower = statusFilter.toLowerCase(Locale.ROOT);
      String keywordLower = keyword.toLowerCase(Locale.ROOT);
      String kindUpper = kind.toUpperCase(Locale.ROOT);
      List<JsonObject> list = stateService.listItems("cases");
      List<JsonObject> rawMatched = new ArrayList<JsonObject>();
      for (int i = list.size() - 1; i >= 0; i--) {
        JsonObject x = list.get(i);
        if (!serviceLower.isEmpty()
            && !s(x, "service").toLowerCase(Locale.ROOT).contains(serviceLower)) {
          continue;
        }
        boolean isExcluded = StateService.excluded(x);
        boolean ai =
            s(x, "status").startsWith("待 DevAgent") || s(x, "review").startsWith("待 DevAgent");
        boolean isPending = (b(x, "pending") || ai) && !isExcluded;
        if ("ai".equals(scope)) {
          if (!ai || isExcluded) continue;
        } else if ("ready".equals(scope)) {
          if (b(x, "pending") || isExcluded) continue;
        } else if ("excluded".equals(scope)) {
          if (!isExcluded) continue;
        } else if (!"all".equals(scope) && !isPending) {
          continue;
        }
        if (!statusLower.isEmpty()
            && !s(x, "status").toLowerCase(Locale.ROOT).contains(statusLower)) {
          continue;
        }
        if (!keywordLower.isEmpty()
            && !s(x, "name").toLowerCase(Locale.ROOT).contains(keywordLower)
            && !s(x, "path").toLowerCase(Locale.ROOT).contains(keywordLower)) {
          continue;
        }
        if (hasParamsFilter != null
            && (obj(x, "params").size() > 0) != hasParamsFilter.booleanValue()) {
          continue;
        }
        if (!kindUpper.isEmpty()) {
          String kVal = McpMetadataInspector.safeSqlKind(s(x, "oldScript"), s(x, "newScript"));
          boolean kindOk =
              "DML".equals(kindUpper)
                  ? McpExecutionTools.isDmlKind(kVal)
                  : kindUpper.equalsIgnoreCase(kVal);
          if (!kindOk) {
            continue;
          }
        }
        rawMatched.add(x);
      }
      total = rawMatched.size();
      int from = Math.min(offset, total);
      int to = Math.min(from + limit, total);
      actualOffset = from;
      pageSlice = rawMatched.subList(from, to);
    }

    String nextHint =
        total == 0
            ? "请检查服务简称或使用 scope=all"
            : "核对服务名，直接用 generate_test_parameters(caseIds=...) 批量取参并验证";

    JsonObject page = new JsonObject();
    page.addProperty("total", total);
    page.addProperty("offset", actualOffset);
    page.addProperty("limit", limit);
    page.addProperty("hasMore", actualOffset + pageSlice.size() < total);
    page.addProperty("nextHint", nextHint);

    boolean isCompact = "compact".equals(format);
    List<JsonObject> summarizedItems = new ArrayList<JsonObject>(pageSlice.size());
    for (JsonObject x : pageSlice) {
      String oldScript = s(x, "oldScript");
      String newScript = s(x, "newScript");
      Set<String> paramNames = myBatisSqlRenderer.extractParamNames(oldScript + " " + newScript);
      if (isCompact) {
        // compact format does not include tables — skip expensive JSqlParser table extraction
        summarizedItems.add(
            jo(
                "caseId", s(x, "id"),
                "name", s(x, "name"),
                "service", s(x, "service"),
                "status", s(x, "status"),
                "pending", b(x, "pending"),
                "kind", McpMetadataInspector.safeSqlKind(oldScript, newScript),
                "paramCount", paramNames.size()));
      } else {
        summarizedItems.add(
            jo(
                "caseId", s(x, "id"),
                "name", s(x, "name"),
                "service", s(x, "service"),
                "path", s(x, "path"),
                "status", s(x, "status"),
                "pending", b(x, "pending"),
                "origin", s(x, "origin"),
                "kind", McpMetadataInspector.safeSqlKind(oldScript, newScript),
                "tables", McpMetadataInspector.extractTables(oldScript, newScript),
                "params", paramNames));
      }
    }

    if (isCompact) {
      return McpWorkflowHelpers.buildCompactCasesResponse(page, summarizedItems);
    }

    JsonArray items = new JsonArray();
    for (JsonObject item : summarizedItems) {
      items.add(item);
    }
    page.add("items", items);
    return page;
  }

  JsonObject handleGetCaseDetailEntry(JsonObject q) {
    String cid = s(q, "caseId").trim();
    if (!cid.isEmpty()) {
      return handleGetCaseDetail(cid, q);
    }
    String service = s(q, "service").trim();
    String keyword = s(q, "keyword").trim();
    require(!service.isEmpty() || !keyword.isEmpty(), "缺少参数 caseId（或传 service + keyword 定位用例）");

    JsonObject page = stateService.queryCasesForMcp(service, "all", null, keyword, null, 0, 10);
    List<JsonObject> matches = new ArrayList<JsonObject>();
    if (page != null) {
      for (JsonElement el : arr(page, "items")) {
        if (el != null && el.isJsonObject()) {
          matches.add(el.getAsJsonObject());
        }
      }
    } else {
      String svcLower = service.toLowerCase(Locale.ROOT);
      String kwLower = keyword.toLowerCase(Locale.ROOT);
      for (JsonObject c : stateService.listItems("cases")) {
        if (!svcLower.isEmpty() && !s(c, "service").toLowerCase(Locale.ROOT).contains(svcLower)) {
          continue;
        }
        if (!kwLower.isEmpty()
            && !s(c, "name").toLowerCase(Locale.ROOT).contains(kwLower)
            && !s(c, "path").toLowerCase(Locale.ROOT).contains(kwLower)) {
          continue;
        }
        matches.add(c);
        if (matches.size() >= 10) {
          break;
        }
      }
    }
    require(!matches.isEmpty(), "未找到匹配的用例（请用 get_pending_cases(scope='all') 检索）");
    if (matches.size() == 1) {
      return handleGetCaseDetail(s(matches.get(0), "id"), q);
    }
    JsonArray candidates = new JsonArray();
    for (JsonObject m : matches) {
      candidates.add(
          jo(
              "caseId", s(m, "id"),
              "name", s(m, "name"),
              "service", s(m, "service"),
              "path", s(m, "path"),
              "status", s(m, "status")));
    }
    return jo(
        "ambiguous",
        true,
        "total",
        page != null ? n(page, "total", matches.size()) : matches.size(),
        "candidates",
        candidates,
        "nextHint",
        "命中多条用例，请指定具体 caseId 重调 get_case_detail");
  }

  JsonObject handleGetCaseDetail(String cid, JsonObject q) {
    JsonObject c = stateService.getItem("cases", cid);
    boolean includeSqlLegacy = !q.has("includeSql") || b(q, "includeSql");
    String sqlView = s(q, "sqlView").trim().toLowerCase(Locale.ROOT);
    if (!includeSqlLegacy) {
      sqlView = "none";
    } else if (sqlView.isEmpty()) {
      sqlView = "diff";
    }
    require(
        "diff".equals(sqlView)
            || "full".equals(sqlView)
            || "old".equals(sqlView)
            || "new".equals(sqlView)
            || "none".equals(sqlView),
        "sqlView 仅支持 diff/full/old/new/none");

    String explicitMetaMode = s(q, "metaMode").trim().toLowerCase(Locale.ROOT);
    String metaMode = explicitMetaMode.isEmpty() ? "referenced" : explicitMetaMode;
    require(
        "referenced".equals(metaMode) || "diff".equals(metaMode) || "none".equals(metaMode),
        "metaMode 仅支持 referenced/diff/none");
    boolean explicitExcludeMeta =
        q.has("includeMeta") && !q.get("includeMeta").isJsonNull() && !b(q, "includeMeta");
    boolean includeMeta = !explicitExcludeMeta && !"none".equals(metaMode);
    boolean refreshMeta = b(q, "refreshMeta");
    boolean includeAttempts = b(q, "includeAttempts");
    boolean includeReviewHistory = b(q, "includeReviewHistory");
    int maxSqlChars = McpBudgetGuard.clamp(n(q, "maxSqlChars", 3000), 300, 8000);

    String oldScript = s(c, "oldScript");
    String newScript = s(c, "newScript");
    Set<String> paramNames = myBatisSqlRenderer.extractParamNames(oldScript + " " + newScript);
    List<String> tables = McpMetadataInspector.extractTables(oldScript, newScript);

    JsonObject out = new JsonObject();
    out.addProperty("caseId", s(c, "id"));
    out.addProperty("name", s(c, "name"));
    out.addProperty("service", s(c, "service"));
    out.addProperty("path", s(c, "path"));
    out.addProperty("status", s(c, "status"));
    out.addProperty("pending", b(c, "pending"));
    if (!s(c, "review").isEmpty()) {
      out.addProperty("review", s(c, "review"));
    }
    JsonArray reviewHistory = arr(c, "reviewHistory");
    if (includeReviewHistory) {
      out.add("reviewHistory", reviewHistory);
    } else if (reviewHistory.size() > 0) {
      out.addProperty("reviewHistoryCount", reviewHistory.size());
    }
    JsonArray trials = arr(c, "trials");
    if (includeAttempts) {
      out.add("attempts", trials);
    } else if (trials.size() > 0) {
      out.addProperty("attemptsCount", trials.size());
    }
    if (oldScript.indexOf('@') >= 0 || newScript.indexOf('@') >= 0) {
      out.addProperty("constantHint", "静态常量通过 values._constants 传入，键为全限定类名@字段；仅接受标量");
    }
    out.addProperty("origin", s(c, "origin"));
    if (!s(c, "baseCaseId").isEmpty()) {
      out.addProperty("baseCaseId", s(c, "baseCaseId"));
    }
    if (!s(c, "updatedAt").isEmpty()) {
      out.addProperty("updatedAt", s(c, "updatedAt"));
    }
    out.addProperty("kind", McpMetadataInspector.safeSqlKind(oldScript, newScript));
    out.add("tables", McpBudgetGuard.G_MCP.toJsonTree(tables));
    out.add("paramNames", McpBudgetGuard.G_MCP.toJsonTree(paramNames));
    out.add("params", obj(c, "params").deepCopy());

    if (!s(c, "keys").isEmpty()) {
      out.addProperty("keys", s(c, "keys"));
    }
    if (!s(c, "oldVerify").isEmpty()) {
      out.addProperty("oldVerify", s(c, "oldVerify"));
    }
    if (!s(c, "newVerify").isEmpty()) {
      out.addProperty("newVerify", s(c, "newVerify"));
    }
    if (c.has("compareOptions") && c.get("compareOptions").isJsonObject()) {
      out.add("compareOptions", obj(c, "compareOptions").deepCopy());
    } else {
      JsonObject extractedOpts = new JsonObject();
      McpExecutionTools.copyCompareOptionFields(c, extractedOpts);
      if (extractedOpts.size() > 0) {
        out.add("compareOptions", extractedOpts);
      }
    }
    if (c.has("endpoints") && !c.get("endpoints").isJsonNull()) {
      out.add("endpoints", c.get("endpoints").deepCopy());
    }
    if (!s(c, "source").isEmpty()) {
      out.addProperty("sourceId", s(c, "source"));
    }
    if (!s(c, "target").isEmpty()) {
      out.addProperty("targetId", s(c, "target"));
    }
    for (String side : new String[] {"source", "target"}) {
      try {
        String schema = s(stateService.getItem("sources", s(c, side)), "schema");
        out.addProperty(side + "Schema", schema.isEmpty() ? "数据库默认" : schema);
      } catch (IllegalArgumentException missing) {
        out.addProperty(side + "Schema", "数据源未配置");
      }
    }
    out.addProperty("historyCount", arr(c, "history").size());
    if (!s(c, "warning").isEmpty()) {
      out.addProperty("warning", s(c, "warning"));
    }

    JsonObject sqlViewObj =
        McpWorkflowHelpers.buildSqlView(oldScript, newScript, sqlView, maxSqlChars);
    for (Map.Entry<String, JsonElement> e : sqlViewObj.entrySet()) {
      out.add(e.getKey(), e.getValue());
    }

    if (includeMeta && !"none".equals(metaMode)) {
      if (hasOnlyDummyOrNoTables(tables)) {
        out.addProperty("tableMetadataSkipped", "SQL 未提取到业务表，已跳过表结构查询");
      } else if (s(c, "source").trim().isEmpty() && s(c, "target").trim().isEmpty()) {
        out.addProperty("tableMetadataSkipped", "用例未配置数据源，已跳过表结构查询");
      } else {
        try {
          JsonObject metaReq = jo("mode", metaMode);
          if (refreshMeta) {
            metaReq.addProperty("refresh", true);
          }
          JsonObject meta = invokeMetadataWithCacheTracking(c, metaReq);
          out.add("tableMetadata", meta);
        } catch (Exception e) {
          String raw = e.getMessage() != null ? e.getMessage() : e.toString();
          out.addProperty("tableMetadataError", McpSanitizer.sanitizeError(raw));
        }
      }
    }

    JsonObject latestRun = stateService.findLatestRunByCaseId(cid);
    if (latestRun != null) {
      JsonObject fullRun = null;
      String runId = s(latestRun, "id");
      String runStatus = s(latestRun, "status");
      boolean needsRendered =
          !runId.isEmpty()
              && ("执行失败".equals(runStatus)
                  || "原 SQL 执行失败".equals(runStatus)
                  || "迁移后 SQL 执行失败".equals(runStatus)
                  || "测试失败".equals(runStatus)
                  || "数据差异".equals(runStatus)
                  || "结构待确认".equals(runStatus)
                  || "空结果一致".equals(runStatus)
                  || "部分验证".equals(runStatus)
                  || "影响行数不同".equals(runStatus)
                  || runStatus.contains("失败")
                  || runStatus.contains("差异")
                  || runStatus.contains("不一致"));
      if (needsRendered) {
        try {
          fullRun = stateService.getFullRun(runId);
        } catch (Exception ignored) {
        }
      }
      JsonObject compactRun =
          fullRun != null
              ? McpSanitizer.compactWithFullRun(latestRun, fullRun, true)
              : McpSanitizer.compactWithFullRun(latestRun, null, false);
      if (fullRun != null && !compactRun.has("renderedSql")) {
        McpSanitizer.attachRenderedSqlOnError(compactRun, fullRun);
      }
      out.add("lastRun", compactRun);
    }
    return out;
  }

  JsonObject handleGetTableMetadataEntry(JsonObject q) throws Exception {
    String cid = s(q, "caseId").trim();
    String service = s(q, "service").trim();
    JsonObject queryCopy = q.deepCopy();
    JsonObject c = null;

    if (!cid.isEmpty()) {
      c = stateService.getItem("cases", cid).deepCopy();
      // Relaxed caseId behavior: if explicit table/tables requested and any table is NOT in
      // case SQL, allow querying extra related tables on the same source/target datasources!
      boolean hasExplicitTables =
          !s(queryCopy, "table").trim().isEmpty() || arr(queryCopy, "tables").size() > 0;
      if (hasExplicitTables) {
        String combined = (s(c, "oldScript") + "\n" + s(c, "newScript")).trim();
        if (!combined.isEmpty()) {
          List<McpMetadataInspector.TablePair> aligned =
              McpMetadataInspector.extractAlignedTables(s(c, "oldScript"), s(c, "newScript"));
          Set<String> sqlTableKeys = new HashSet<String>();
          for (McpMetadataInspector.TablePair p : aligned) {
            sqlTableKeys.add(p.canonicalName.toUpperCase(Locale.ROOT));
          }
          boolean allInCase = true;
          List<String> requested = new ArrayList<String>();
          if (!s(queryCopy, "table").trim().isEmpty()) {
            requested.add(s(queryCopy, "table").trim());
          }
          for (JsonElement el : arr(queryCopy, "tables")) {
            if (el != null && el.isJsonPrimitive() && !el.getAsString().trim().isEmpty()) {
              requested.add(el.getAsString().trim());
            }
          }
          for (String tbl : requested) {
            int dot = tbl.lastIndexOf('.');
            String shortName = (dot >= 0 ? tbl.substring(dot + 1) : tbl).replace("\"", "");
            if (!sqlTableKeys.contains(shortName.toUpperCase(Locale.ROOT))) {
              allInCase = false;
              break;
            }
          }
          if (!allInCase) {
            queryCopy.addProperty("allowExtraTables", true);
            if (s(queryCopy, "sourceId").trim().isEmpty() && !s(c, "source").trim().isEmpty()) {
              queryCopy.addProperty("sourceId", s(c, "source").trim());
            }
            if (s(queryCopy, "targetId").trim().isEmpty() && !s(c, "target").trim().isEmpty()) {
              queryCopy.addProperty("targetId", s(c, "target").trim());
            }
          }
        }
      }
    } else if (!service.isEmpty()) {
      JsonObject repo = McpScanTaskTools.findUniqueRepoByService(stateService, service);
      if (s(queryCopy, "sourceId").trim().isEmpty() && !s(repo, "source").trim().isEmpty()) {
        queryCopy.addProperty("sourceId", s(repo, "source").trim());
      }
      if (s(queryCopy, "targetId").trim().isEmpty() && !s(repo, "target").trim().isEmpty()) {
        queryCopy.addProperty("targetId", s(repo, "target").trim());
      }
    }

    if (c == null) {
      require(
          !s(queryCopy, "sourceId").trim().isEmpty() || !s(queryCopy, "targetId").trim().isEmpty(),
          "缺少参数 caseId（或传 service / sourceId / targetId 至少其一）");
    }

    return invokeMetadataWithCacheTracking(c, queryCopy);
  }

  JsonObject handleSampleTestData(JsonObject c) throws Exception {
    JsonObject gen = sqlParameterSampler.generate(c, 1, null);
    JsonArray candidates = arr(gen, "candidates");
    JsonObject row = candidates.size() > 0 ? candidates.get(0).getAsJsonObject() : new JsonObject();
    JsonObject sampledParams = obj(row, "params").deepCopy();
    return jo(
        "hit",
        b(row, "sampled"),
        "paramNames",
        arr(gen, "names"),
        "sampledKeys",
        new ArrayList<String>(sampledParams.keySet()),
        "params",
        sampledParams,
        "candidates",
        candidates,
        "note",
        s(row, "note"),
        "nextHint",
        b(row, "sampled")
            ? "采样命中，可直接将 params 传给 validate_test_parameters 或调用 generate_test_parameters 自动落盘"
            : "采样未命中，可用 query_test_data 查库探索候选数据后调 validate_test_parameters");
  }

  JsonObject handleGenerateTestParameters(JsonObject q) throws Exception {
    return handleGenerateTestParameters(q, TimeUnit.SECONDS.toMillis(SAMPLE_DEADLINE_SECONDS));
  }

  JsonObject handleGenerateTestParameters(JsonObject q, long deadlineMs) throws Exception {
    final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, deadlineMs));
    final boolean dryRun = b(q, "dryRun");
    final boolean onlyNonPass = b(q, "onlyNonPass");
    List<String> ids = McpExecutionTools.extractCaseIds(q, MAX_BATCH_CASES);
    if (ids.size() == 1 && !McpExecutionTools.hasNonEmptyCaseIdsArray(q)) {
      String singleId = ids.get(0);
      McpProgressSink.report(0, 1, "开始采样生成参数: " + singleId);
      JsonObject res =
          dryRun
              ? handleSampleTestData(stateService.getItem("cases", singleId).deepCopy())
              : generateForSingleCase(singleId, deadline);
      McpProgressSink.report(1, 1, "参数采样完成: " + singleId);
      return res;
    }

    final int total = ids.size();
    final McpProgressSink.Listener progressListener = McpProgressSink.current();
    final AtomicInteger completedCounter = new AtomicInteger(0);
    final Object progressLock = new Object();
    final boolean[] progressReported = new boolean[total];
    final AtomicBoolean batchFinished = new AtomicBoolean(false);
    McpProgressSink.reportTo(
        progressListener, 0.0, Double.valueOf((double) total), "开始批量采样 " + total + " 条用例参数");

    List<Future<JsonObject>> futures = new ArrayList<Future<JsonObject>>(total);
    for (int idx = 0; idx < total; idx++) {
      final int taskIndex = idx;
      final String idVal = ids.get(idx);
      try {
        futures.add(
            mcpSamplePool.submit(
                new Callable<JsonObject>() {
                  @Override
                  public JsonObject call() {
                    JsonObject single = null;
                    try {
                      single =
                          dryRun
                              ? handleSampleTestData(stateService.getItem("cases", idVal).deepCopy())
                              : generateForSingleCase(idVal, deadline);
                      single.addProperty("caseId", idVal);
                      return single;
                    } catch (Exception e) {
                      single =
                          jo(
                              "caseId", idVal,
                              "readyToRun", false,
                              "error",
                                  McpSanitizer.sanitizeError(
                                      e.getMessage() != null ? e.getMessage() : e.toString()));
                      return single;
                    } finally {
                      boolean ready =
                          single != null && (dryRun ? b(single, "hit") : b(single, "readyToRun"));
                      McpExecutionTools.reportBatchProgressOnce(
                          progressListener,
                          progressLock,
                          progressReported,
                          batchFinished,
                          completedCounter,
                          taskIndex,
                          total,
                          "参数采样完成",
                          idVal,
                          ready ? "ready" : "pending");
                    }
                  }
                }));
      } catch (RejectedExecutionException ree) {
        synchronized (progressLock) {
          batchFinished.set(true);
        }
        McpExecutionTools.cancelAll(futures, 0);
        throw ree;
      }
    }

    JsonArray results = new JsonArray();
    JsonArray passedCaseIds = new JsonArray();
    JsonArray deferred = new JsonArray();
    int readyCount = 0;
    boolean timedOut = false;

    try {
      for (int i = 0; i < futures.size(); i++) {
        Future<JsonObject> f = futures.get(i);
        String idVal = ids.get(i);
        JsonObject single;
        if (timedOut) {
          if (f.isDone() && !f.isCancelled()) {
            try {
              single = f.get(0L, TimeUnit.MILLISECONDS);
            } catch (ExecutionException ee) {
              Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
              single =
                  jo(
                      "caseId", idVal,
                      "readyToRun", false,
                      "error",
                          McpSanitizer.sanitizeError(
                              cause.getMessage() != null ? cause.getMessage() : cause.toString()));
            } catch (CancellationException ce) {
              deferred.add(idVal);
              single =
                  jo("caseId", idVal, "readyToRun", false, "deferred", true, "note", "时间不足待续跑");
            } catch (TimeoutException te) {
              f.cancel(true);
              deferred.add(idVal);
              single =
                  jo("caseId", idVal, "readyToRun", false, "deferred", true, "note", "时间不足待续跑");
            } catch (InterruptedException ie) {
              Thread.currentThread().interrupt();
              McpExecutionTools.cancelAll(futures, i);
              throw ie;
            }
          } else {
            f.cancel(true);
            deferred.add(idVal);
            single = jo("caseId", idVal, "readyToRun", false, "deferred", true, "note", "时间不足待续跑");
          }
          boolean readyStatus = dryRun ? b(single, "hit") : b(single, "readyToRun");
          McpExecutionTools.reportBatchProgressOnce(
              progressListener,
              progressLock,
              progressReported,
              batchFinished,
              completedCounter,
              i,
              total,
              "参数采样完成",
              idVal,
              b(single, "deferred") ? "deferred" : (readyStatus ? "ready" : "pending"));
        } else {
          long remainMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
          try {
            single = f.get(remainMs, TimeUnit.MILLISECONDS);
          } catch (TimeoutException te) {
            timedOut = true;
            f.cancel(true);
            deferred.add(idVal);
            single = jo("caseId", idVal, "readyToRun", false, "deferred", true, "note", "时间不足待续跑");
            McpExecutionTools.reportBatchProgressOnce(
                progressListener,
                progressLock,
                progressReported,
                batchFinished,
                completedCounter,
                i,
                total,
                "参数采样完成",
                idVal,
                "deferred");
          } catch (ExecutionException ee) {
            Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
            single =
                jo(
                    "caseId", idVal,
                    "readyToRun", false,
                    "error",
                        McpSanitizer.sanitizeError(
                            cause.getMessage() != null ? cause.getMessage() : cause.toString()));
            McpExecutionTools.reportBatchProgressOnce(
                progressListener,
                progressLock,
                progressReported,
                batchFinished,
                completedCounter,
                i,
                total,
                "参数采样完成",
                idVal,
                "pending");
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            McpExecutionTools.cancelAll(futures, i);
            throw ie;
          }
        }
        boolean ready = dryRun ? b(single, "hit") : b(single, "readyToRun");
        if (ready) {
          readyCount++;
        }
        if (b(single, "deferred") && !McpExecutionTools.containsString(deferred, idVal)) {
          deferred.add(idVal);
        }
        boolean runPass =
            !single.has("run") || McpWorkflowHelpers.isPassStatus(s(obj(single, "run"), "status"));
        if (onlyNonPass && ready && runPass && !b(single, "deferred")) {
          passedCaseIds.add(idVal);
        } else {
          results.add(single);
        }
      }
    } finally {
      synchronized (progressLock) {
        batchFinished.set(true);
      }
    }
    JsonObject out = jo("total", total, "readyCount", readyCount, "results", results);
    if (dryRun) {
      out.addProperty("dryRun", true);
    }
    if (passedCaseIds.size() > 0) {
      out.add("passedCaseIds", passedCaseIds);
      out.addProperty("omittedPassCount", passedCaseIds.size());
    }
    if (deferred.size() > 0) {
      out.add("deferred", deferred);
      out.addProperty("nextHint", "部分用例采样超时，请仅对 deferred 清单重试，或使用 start_batch_task(type='param')");
    }
    return out;
  }

  JsonObject handleValidateTestParameters(final JsonObject q) throws Exception {
    return handleValidateTestParameters(q, TimeUnit.SECONDS.toMillis(EXEC_DEADLINE_SECONDS));
  }

  JsonObject handleValidateTestParameters(final JsonObject q, final long deadlineMs)
      throws Exception {
    McpExecutionTools.validateCompareOptionsShape(q);
    if (q.has("items") && !q.get("items").isJsonNull()) {
      require(q.get("items").isJsonArray(), "items 必须为数组");
      JsonArray items = arr(q, "items");
      require(items.size() > 0, "items 不能为空");
      require(items.size() <= MAX_BATCH_CASES, "单批最多验证 " + MAX_BATCH_CASES + " 条用例");

      final int total = items.size();
      final McpProgressSink.Listener progressListener = McpProgressSink.current();
      final AtomicInteger completedCounter = new AtomicInteger(0);
      final Object progressLock = new Object();
      final boolean[] progressReported = new boolean[total];
      final AtomicBoolean batchFinished = new AtomicBoolean(false);
      McpProgressSink.reportTo(
          progressListener, 0.0, Double.valueOf((double) total), "开始批量验证 " + total + " 条用例参数");

      final boolean defaultValidate = !q.has("validate") || b(q, "validate");
      final boolean defaultSaveDraft = !q.has("saveDraft") || b(q, "saveDraft");
      final boolean defaultRunImmediately = b(q, "runImmediately");
      final boolean onlyNonPass = b(q, "onlyNonPass");
      final JsonElement defaultCompareOpts =
          q.has("compareOptions") && !q.get("compareOptions").isJsonNull()
              ? q.get("compareOptions").deepCopy()
              : null;

      List<Future<JsonObject>> futures = new ArrayList<Future<JsonObject>>(total);
      List<String> itemIds = new ArrayList<String>(total);
      for (int i = 0; i < total; i++) {
        final int taskIndex = i;
        final JsonElement el = items.get(i);
        final String preCid =
            (el != null && el.isJsonObject()) ? s(el.getAsJsonObject(), "caseId").trim() : "";
        itemIds.add(preCid);
        try {
          futures.add(
              mcpExecPool.submit(
                  new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                      String itemCid = preCid;
                      JsonObject single = null;
                      try {
                        require(el != null && el.isJsonObject(), "items 元素必须为 JSON 对象");
                        JsonObject itemReq = el.getAsJsonObject().deepCopy();
                        itemCid = s(itemReq, "caseId").trim();
                        require(!itemCid.isEmpty(), "缺少参数 caseId");
                        if (!itemReq.has("validate")) {
                          itemReq.addProperty("validate", defaultValidate);
                        }
                        if (!itemReq.has("allowEmpty")) {
                          itemReq.addProperty("allowEmpty", b(q, "allowEmpty"));
                        }
                        if (!itemReq.has("saveDraft")) {
                          itemReq.addProperty("saveDraft", defaultSaveDraft);
                        }
                        if (!itemReq.has("runImmediately")) {
                          itemReq.addProperty("runImmediately", defaultRunImmediately);
                        }
                        if (!itemReq.has("compareOptions") && defaultCompareOpts != null) {
                          itemReq.add("compareOptions", defaultCompareOpts.deepCopy());
                        }
                        JsonObject c = stateService.getItem("cases", itemCid).deepCopy();
                        single =
                            b(itemReq, "validate")
                                ? validateSingleCase(itemCid, c, itemReq)
                                : saveDraftWithoutValidation(itemCid, c, itemReq);
                        single.addProperty("caseId", itemCid);
                        return single;
                      } catch (IllegalArgumentException e) {
                        single =
                            jo(
                                "caseId", itemCid,
                                "valid", false,
                                "readyToRun", false,
                                "error", McpSanitizer.sanitizeValidationMessage(e.getMessage()));
                        return single;
                      } catch (Exception e) {
                        String raw = e.getMessage() != null ? e.getMessage() : e.toString();
                        single =
                            jo(
                                "caseId", itemCid,
                                "valid", false,
                                "readyToRun", false,
                                "errorCode", McpSanitizer.extractErrorCode(raw),
                                "sanitizedError", McpSanitizer.sanitizeError(raw),
                                "category", McpSanitizer.classify(raw, "", ""));
                        return single;
                      } finally {
                        boolean valid = single != null && b(single, "valid");
                        boolean draftSaved = single != null && b(single, "draftSaved");
                        String label = valid ? "valid" : (draftSaved ? "saved" : "invalid");
                        McpExecutionTools.reportBatchProgressOnce(
                            progressListener,
                            progressLock,
                            progressReported,
                            batchFinished,
                            completedCounter,
                            taskIndex,
                            total,
                            "参数验证完成",
                            itemCid,
                            label);
                      }
                    }
                  }));
        } catch (RejectedExecutionException ree) {
          synchronized (progressLock) {
            batchFinished.set(true);
          }
          McpExecutionTools.cancelAll(futures, 0);
          throw ree;
        }
      }

      long deadlineNanos =
          System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, deadlineMs));
      JsonArray results = new JsonArray();
      JsonArray passedCaseIds = new JsonArray();
      JsonArray deferred = new JsonArray();
      int validCount = 0;
      int draftSavedCount = 0;
      int readyCount = 0;
      boolean timedOut = false;

      try {
        for (int i = 0; i < futures.size(); i++) {
          Future<JsonObject> f = futures.get(i);
          JsonObject res;
          if (timedOut) {
            if (f.isDone() && !f.isCancelled()) {
              try {
                res = f.get(0L, TimeUnit.MILLISECONDS);
              } catch (ExecutionException ee) {
                Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
                String raw = cause.getMessage() != null ? cause.getMessage() : cause.toString();
                res =
                    jo(
                        "caseId", itemIds.get(i),
                        "valid", false,
                        "readyToRun", false,
                        "sanitizedError", McpSanitizer.sanitizeError(raw));
              } catch (CancellationException ce) {
                String cid = itemIds.get(i);
                if (!cid.isEmpty()) {
                  deferred.add(cid);
                }
                res =
                    jo(
                        "caseId", cid,
                        "valid", false,
                        "readyToRun", false,
                        "deferred", true,
                        "status", "超时待续跑");
              } catch (TimeoutException te) {
                f.cancel(true);
                String cid = itemIds.get(i);
                if (!cid.isEmpty()) {
                  deferred.add(cid);
                }
                res =
                    jo(
                        "caseId", cid,
                        "valid", false,
                        "readyToRun", false,
                        "deferred", true,
                        "status", "超时待续跑");
              } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                McpExecutionTools.cancelAll(futures, i);
                throw ie;
              }
            } else {
              f.cancel(true);
              String cid = itemIds.get(i);
              if (!cid.isEmpty()) {
                deferred.add(cid);
              }
              res =
                  jo(
                      "caseId", cid,
                      "valid", false,
                      "readyToRun", false,
                      "deferred", true,
                      "status", "超时待续跑");
            }
            McpExecutionTools.reportBatchProgressOnce(
                progressListener,
                progressLock,
                progressReported,
                batchFinished,
                completedCounter,
                i,
                total,
                "参数验证完成",
                itemIds.get(i),
                b(res, "deferred") ? "deferred" : (b(res, "valid") ? "valid" : "invalid"));
          } else {
            long remainMs =
                Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            try {
              res = f.get(remainMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException te) {
              timedOut = true;
              f.cancel(true);
              String cid = itemIds.get(i);
              if (!cid.isEmpty()) {
                deferred.add(cid);
              }
              res =
                  jo(
                      "caseId", cid,
                      "valid", false,
                      "readyToRun", false,
                      "deferred", true,
                      "status", "超时待续跑");
              McpExecutionTools.reportBatchProgressOnce(
                  progressListener,
                  progressLock,
                  progressReported,
                  batchFinished,
                  completedCounter,
                  i,
                  total,
                  "参数验证完成",
                  cid,
                  "deferred");
            } catch (ExecutionException ee) {
              Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
              String raw = cause.getMessage() != null ? cause.getMessage() : cause.toString();
              res =
                  jo(
                      "caseId", itemIds.get(i),
                      "valid", false,
                      "readyToRun", false,
                      "sanitizedError", McpSanitizer.sanitizeError(raw));
              McpExecutionTools.reportBatchProgressOnce(
                  progressListener,
                  progressLock,
                  progressReported,
                  batchFinished,
                  completedCounter,
                  i,
                  total,
                  "参数验证完成",
                  itemIds.get(i),
                  "invalid");
            } catch (InterruptedException ie) {
              Thread.currentThread().interrupt();
              McpExecutionTools.cancelAll(futures, i);
              throw ie;
            }
          }
          boolean itemValid = b(res, "valid");
          boolean itemDraftSaved = b(res, "draftSaved");
          if (itemValid) {
            validCount++;
          } else if (itemDraftSaved) {
            draftSavedCount++;
          }
          if (b(res, "readyToRun")) {
            readyCount++;
          }
          boolean itemRunPass =
              !res.has("run") || McpWorkflowHelpers.isPassStatus(s(obj(res, "run"), "status"));
          boolean itemSucceeded = (itemValid && itemRunPass) || itemDraftSaved;
          if (onlyNonPass && itemSucceeded && !b(res, "deferred")) {
            passedCaseIds.add(McpExecutionTools.firstNonEmpty(s(res, "caseId"), itemIds.get(i)));
          } else {
            results.add(res);
          }
        }
      } finally {
        synchronized (progressLock) {
          batchFinished.set(true);
        }
      }
      JsonObject out =
          jo(
              "total", total,
              "validCount", validCount,
              "readyCount", readyCount,
              "results", results);
      if (draftSavedCount > 0) {
        out.addProperty("draftSavedCount", draftSavedCount);
      }
      if (passedCaseIds.size() > 0) {
        out.add("passedCaseIds", passedCaseIds);
        out.addProperty("omittedPassCount", passedCaseIds.size());
      }
      if (deferred.size() > 0) {
        out.add("deferred", deferred);
        out.addProperty("nextHint", "部分验证超时，请仅对 deferred 清单另起小批次重试");
      }
      return out;
    }

    String cid = s(q, "caseId").trim();
    require(!cid.isEmpty(), "缺少参数 caseId 或 items");
    JsonObject c = stateService.getItem("cases", cid).deepCopy();
    boolean doValidate = !q.has("validate") || b(q, "validate");
    McpProgressSink.report(0, 1, "开始验证用例参数: " + cid);
    JsonObject res =
        doValidate ? validateSingleCase(cid, c, q) : saveDraftWithoutValidation(cid, c, q);
    McpProgressSink.report(1, 1, "完成用例参数验证: " + cid);
    return res;
  }

  // ---- Internal Helpers ----

  private JsonObject invokeMetadataWithCacheTracking(JsonObject c, JsonObject query)
      throws Exception {
    JsonObject res = metadataInspector.handleGetTableMetadata(c, query);
    Boolean hit = metadataInspector.consumeLastCallCacheHit();
    if (hit != null) {
      currentCallCacheHit.set(hit);
    }
    return res;
  }

  private JsonObject saveDraftWithoutValidation(String cid, JsonObject c, JsonObject q) {
    JsonElement valEl = McpExecutionTools.resolveValuesElement(q);
    require(valEl != null && valEl.isJsonObject(), "缺少参数对象 values");
    McpExecutionTools.checkExpectedVersion(c, q);
    JsonObject draft = c.deepCopy();
    draft.add("params", valEl.getAsJsonObject().deepCopy());
    draft.addProperty("pending", true);
    draft.addProperty("status", "待验证");
    draft.remove("confirmWrite");
    draft.remove("confirmRisk");
    synchronized (caseValidateLock) {
      stateService.updateCaseParams(c, draft);
    }
    String draftId = s(draft, "id");
    return jo(
        "draftId", draftId,
        "draftSaved", true,
        "status", "待验证",
        "pending", true,
        "readyToRun", false,
        "nextHint", "草稿已保存，请调用 validate_test_parameters(caseId='" + draftId + "', values=...) 完成验证后再执行测试");
  }

  private JsonObject validateSingleCase(String cid, JsonObject c, JsonObject q) throws Exception {
    JsonElement valEl = McpExecutionTools.resolveValuesElement(q);
    require(valEl != null && valEl.isJsonObject(), "缺少参数对象 values");
    McpExecutionTools.checkExpectedVersion(c, q);
    require(!s(c, "source").equals(s(c, "target")), "需要不同的两端数据源");
    boolean saveDraft = !q.has("saveDraft") || b(q, "saveDraft");
    boolean runImmediately = b(q, "runImmediately");
    JsonObject values = valEl.getAsJsonObject();

    JsonObject testCopy = c.deepCopy();
    testCopy.add("params", values.deepCopy());

    JsonObject validRes;
    try {
      Connection[] pair = executionTools.connectPairParallel(s(c, "source"), s(c, "target"));
      try (Connection a = pair[0];
          Connection z = pair[1]) {
        JsonObject rawValid = sqlParameterSampler.validate(a, z, testCopy, values);
        validRes = rawValid == null ? new JsonObject() : rawValid.deepCopy();
        if (b(validRes, "bothEmpty")) {
          validRes.addProperty("diagnosis", sqlParameterSampler.diagnoseEmpty(a, testCopy, values));
          validRes.addProperty("valid", b(q, "allowEmpty"));
        }
      }
    } catch (Exception e) {
      String raw = e.getMessage() != null ? e.getMessage() : e.toString();
      return jo(
          "valid", false,
          "oracle", false,
          "gauss", false,
          "errorCode", McpSanitizer.extractErrorCode(raw),
          "sanitizedError", McpSanitizer.sanitizeError(raw),
          "category", McpSanitizer.classify(raw, "", ""),
          "nextHint", "验证执行失败，请根据 sanitizedError 核对参数名、类型或日期格式后重试");
    }

    boolean isValid = b(validRes, "valid");
    validRes.addProperty("readyToRun", false);
    if (!isValid) {
      validRes.addProperty(
          "nextHint",
          b(validRes, "bothEmpty")
              ? "双端均为空，未覆盖有效数据，原参数保留。核对 diagnosis；接受空结果可传 allowEmpty=true"
              : "未双端命中，原参数保留，请检查两库数据和条件");
      return validRes;
    }

    JsonObject saved = testCopy;
    if (saveDraft) {
      synchronized (caseValidateLock) {
        saved.addProperty("pending", false);
        saved.addProperty("status", "参数已就绪");
        saved.addProperty(
            "origin", b(validRes, "bothEmpty") ? "已接受双空，未覆盖有效数据" : "DevAgent 双端验证通过");
        if (s(saved, "review").startsWith("待 DevAgent")) {
          saved.remove("review");
        }
        saved.remove("confirmWrite");
        saved.remove("confirmRisk");
        stateService.updateCaseParams(c, saved);

        String draftId = s(saved, "id");
        validRes.addProperty("draftId", draftId);
        validRes.addProperty("status", s(saved, "status"));
        validRes.addProperty("readyToRun", true);
        validRes.addProperty(
            "nextHint",
            "验证通过且草稿已就绪，可直接调用 run_select_tests(caseId='" + draftId + "') 执行双端比对");
      }
    } else {
      validRes.addProperty(
          "nextHint",
          "参数双端验证通过（因 saveDraft=false 未写入用例）；如需保存并执行测试，请传 saveDraft=true 调用 validate_test_parameters(caseId='"
              + cid
              + "')");
    }

    if (runImmediately) {
      if (executionTools.isBothSidesSelect(saved)) {
        JsonObject execCopy = saved.deepCopy();
        execCopy.addProperty("pending", false);
        execCopy.addProperty("confirmWrite", false);
        McpExecutionTools.applyCompareOptions(execCopy, q);
        try {
          JsonObject fullRun = sqlExecutionEngine.execute(execCopy);
          JsonObject runSummary = McpSanitizer.compact(fullRun, true, stateService);
          validRes.add("run", runSummary);
          validRes.addProperty(
              "nextHint", "验证通过并已完成双端查询比对，状态：" + s(runSummary, "status"));
        } catch (Exception runEx) {
          String raw = runEx.getMessage() != null ? runEx.getMessage() : runEx.toString();
          validRes.add(
              "run",
              jo(
                  "status", "执行失败",
                  "errorCode", McpSanitizer.extractErrorCode(raw),
                  "sanitizedError", McpSanitizer.sanitizeError(raw),
                  "category", McpSanitizer.classify(raw, "执行失败", "")));
          validRes.addProperty("nextHint", "参数验证通过，但立即执行失败，请查看 run.sanitizedError");
        }
      } else {
        validRes.addProperty(
            "runSkipped", "写操作不支持 runImmediately，请使用 run_dml_rollback 回滚实测或 create_dml_task 转交网页审核");
      }
    }

    return validRes;
  }

  private JsonObject generateForSingleCase(String cid, long deadline) throws Exception {
    JsonObject c = stateService.getItem("cases", cid).deepCopy();
    if (System.nanoTime() - deadline >= 0) {
      return jo("readyToRun", false, "deferred", true, "nextHint", "时间不足，仅对未处理的编号另起小批次");
    }
    require(!StateService.excluded(c), "用例已处理，恢复后再取参");
    if (!StateService.needsParameters(c) && executionTools.isBothSidesSelect(c)) {
      JsonObject run = executionTools.runSingleSelectCase(cid, jo());
      String runStatus = s(run, "status");
      boolean passed = McpWorkflowHelpers.isPassStatus(runStatus);
      return jo(
          "draftId", cid,
          "readyToRun", passed,
          "run", run,
          "status", runStatus,
          "nextHint",
          passed
              ? "无参查询已执行通过，无需再次执行"
              : "无参查询已执行但状态为「" + runStatus + "」，请查看 run 详情排查原因");
    }
    JsonObject gen = sqlParameterSampler.generate(c, 1, null, deadline);
    JsonArray candidates = arr(gen, "candidates");
    JsonObject row = candidates.size() > 0 ? candidates.get(0).getAsJsonObject() : new JsonObject();
    boolean sampled = b(row, "sampled");

    if (!sampled) {
      JsonArray trials = arr(gen, "trials");
      JsonObject result =
          jo(
              "readyToRun", false,
              "attempts", trials.size(),
              "paramKeys", gen.get("names"),
              "note", McpSanitizer.sanitizeError(s(row, "note")),
              "nextHint", "用 get_case_detail 核对 Schema 和参数类型，再用 validate_test_parameters 提交值；不要重复采样");
      if (trials.size() > 0) {
        JsonObject last = trials.get(trials.size() - 1).getAsJsonObject();
        if (last.has("error")) {
          result.addProperty("sanitizedError", McpSanitizer.sanitizeError(s(last, "error")));
        } else {
          result.addProperty("oracle", b(last, "oracle"));
          result.addProperty("gauss", b(last, "gauss"));
        }
      }
      return result;
    }
    String draftId;
    String draftStatus;
    synchronized (caseValidateLock) {
      require(stateService.getItem("cases", cid).equals(c), "用例已变更，请重新获取详情");
      JsonObject draft = c.deepCopy();
      draft.add("params", obj(row, "params").deepCopy());
      draft.addProperty("pending", false);
      draft.addProperty("status", "参数已就绪");
      draft.addProperty("origin", s(row, "note"));
      draft.add("trials", arr(gen, "trials"));
      if (s(draft, "review").startsWith("待 DevAgent")) {
        draft.remove("review");
      }
      draft.remove("confirmWrite");
      draft.remove("confirmRisk");
      stateService.updateCaseParams(c, draft);
      draftId = s(draft, "id");
      draftStatus = s(draft, "status");
    }

    return jo(
        "draftId", draftId,
        "status", draftStatus,
        "readyToRun", sampled,
        "paramKeys", new ArrayList<String>(obj(row, "params").keySet()),
        "note", s(row, "note"),
        "nextHint",
            "SELECT".equals(McpMetadataInspector.safeSqlKind(s(c, "oldScript"), s(c, "newScript")))
                ? "参数已就绪，可直接调用 run_select_tests(caseId='" + draftId + "')"
                : "参数已就绪，可用 run_dml_rollback 回滚实测，正式写入须在网页审核");
  }

  private static boolean hasOnlyDummyOrNoTables(List<String> tables) {
    if (tables == null || tables.isEmpty()) {
      return true;
    }
    for (String t : tables) {
      if (t == null) {
        continue;
      }
      String normalized = t.trim().replace("\"", "").toUpperCase(Locale.ROOT);
      if (normalized.isEmpty()) {
        continue;
      }
      if (!"DUAL".equals(normalized) && !"SYS.DUAL".equals(normalized)) {
        return false;
      }
    }
    return true;
  }
}
