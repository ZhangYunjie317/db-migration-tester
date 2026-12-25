package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.now;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.parse;
import static com.dbmigration.tester.util.JsonUtil.parseElement;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;
import static com.dbmigration.tester.util.JsonUtil.utf;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.SqlClassifier;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.engine.SqlParameterSampler;
import com.dbmigration.tester.mapper.McpConfigMapper;
import com.dbmigration.tester.model.McpConfigEntity;
import com.dbmigration.tester.report.ReportService;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.service.TaskService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

@Service
public class McpBridgeService {

  public static final int DEFAULT_MAX_RESPONSE_CHARS = McpBudgetGuard.DEFAULT_MAX_RESPONSE_CHARS;
  public static final int MIN_RESPONSE_CHARS = McpBudgetGuard.MIN_RESPONSE_CHARS;
  public static final int MAX_RESPONSE_CHARS = McpBudgetGuard.MAX_RESPONSE_CHARS;

  private static final int DEFAULT_PAGE_LIMIT = 20;
  private static final int MAX_PAGE_LIMIT = 50;
  private static final int MAX_BATCH_CASES = 10;

  private static final String DEFAULT_GUIDE =
      "面向128k上下文渐进式排障：先用list_services/get_pending_cases分页定位，再用get_case_detail获取SQL、参数与路径，"
          + "用get_table_metadata(mode=diff)看表结构差异，或直接用query_test_data查源库/目标库探索真实数据。"
          + "补参推荐validate_test_parameters(自动保存就绪草稿)后直接run_select_tests。"
          + "严禁自动修改业务代码或执行真实DML写入。";

  private static final List<String> SUPPORTED_PROTOCOL_VERSIONS =
      Arrays.asList("2025-03-26", "2025-06-18", "2025-11-25");

  private static final List<String> ALLOWED_REPORT_FORMATS =
      Arrays.asList("xlsx", "html", "pdf", "json");

  private static final Map<String, String> DEFAULT_TOOLS = new LinkedHashMap<String, String>();

  static {
    DEFAULT_TOOLS.put(
        "query_test_data",
        "自由只读查询源库或目标库（支持任意 SELECT / 只读 WITH...SELECT、SELECT *、函数、别名、子查询、字面量、OR 等，禁止分号多语句与写操作）。"
            + "可传 caseId（配合 side=source/target）或直接传 sourceId；args 可选，支持字符串/数字/布尔/null 按 ? 顺序绑定；默认返回 20 行，最大 200 行。");
    DEFAULT_TOOLS.put(
        "list_services", "分页列出平台已配置的微服务名、本机仓库路径与数据源绑定状态，供 scan_sql_changes、query_test_data 等使用。");
    DEFAULT_TOOLS.put(
        "scan_sql_changes", "按服务名 service 和 before、after 提交哈希发起扫描，可选 deep=true 深度分析调用链。");
    DEFAULT_TOOLS.put(
        "manage_scan_task", "传 taskId 和 action(status/stop/resume) 查询扫描进度、取消或续扫。");
    DEFAULT_TOOLS.put(
        "get_scan_results", "分页获取扫描任务产出的变更摘要与候选 SQL 列表（不含全量长 SQL），可按 keyword 过滤。");
    DEFAULT_TOOLS.put(
        "import_scan_cases", "将扫描任务结果导入 SQL 用例库；传 scanId 与可选 ids（留空默认导入前 limit 条）。");
    DEFAULT_TOOLS.put(
        "get_pending_cases",
        "分页查询待补参或全部 SQL 用例摘要（含路径、SQL类型、关联表、参数名），支持 service/scope/status/keyword/limit/offset。");
    DEFAULT_TOOLS.put(
        "get_case_detail",
        "按 caseId 获取单条用例详情（完整 Mapper 路径、双端 SQL、关联表、参数名、完整真实 params 与最近执行摘要），支持 maxSqlChars 控长。");
    DEFAULT_TOOLS.put(
        "get_table_metadata",
        "按 caseId 获取关联表双端元数据，默认 mode=diff 仅展开差异列与主键极大省 Token；支持单表 table、多表 tables(≤5) 与 SCHEMA.TABLE。");
    DEFAULT_TOOLS.put(
        "sample_test_data", "按 caseId 对查询用例只读采样并返回真实 params 与候选值（如需落盘草稿可调用 generate_test_parameters）。");
    DEFAULT_TOOLS.put(
        "generate_test_parameters",
        "为单个 caseId 或小批量 caseIds(≤10) 自动采样并验证参数，原位更新用例参数避免重复克隆。");
    DEFAULT_TOOLS.put(
        "validate_test_parameters",
        "传 caseId 和 values 在双库只读验证条件（不写业务表）；默认 saveDraft=true，验证通过自动就地更新用例并返回 draftId。");
    DEFAULT_TOOLS.put(
        "update_test_cases",
        "传 caseId 和 values 原位保存参数草稿（不改 SQL）；可选 validate=true 一步完成双端验证。");
    DEFAULT_TOOLS.put(
        "run_select_tests",
        "按单个 caseId 或小批量 caseIds(≤10) 执行已就绪的 SELECT 用例，返回双端比对摘要与差异诊断。");
    DEFAULT_TOOLS.put(
        "create_dml_task", "按 caseId（可选 values）原位登记增删改申请，需用户在网页审核后手动执行。");
    DEFAULT_TOOLS.put(
        "get_test_results",
        "分页返回执行记录摘要（含错误码与完整报错线索），支持 caseId/batchId/status/limit/offset 过滤。");
    DEFAULT_TOOLS.put(
        "analyze_failed_cases",
        "分页获取失败与数据差异记录，按错误类别聚合统计并附带真实 SQL 报错与结构差异提示。");
    DEFAULT_TOOLS.put(
        "export_test_report", "按 ids 导出测试报告（format: xlsx/html/pdf/json），保存到服务端数据目录并返回实际导出条数。");
  }

  private final MigrationProperties migrationProperties;
  private final McpConfigMapper mcpConfigMapper;
  private final StateService stateService;
  private final TaskService taskService;
  private final ReportService reportService;
  private final JdbcConnectionManager jdbcConnectionManager;
  private final SqlExecutionEngine sqlExecutionEngine;
  private final SqlParameterSampler sqlParameterSampler;
  private final MyBatisSqlRenderer myBatisSqlRenderer;
  private final McpMetadataInspector metadataInspector;

  private final Object configLock = new Object();
  private final Object auditLock = new Object();
  private final Object caseValidateLock = new Object();
  private JsonObject config;

  public McpBridgeService(
      MigrationProperties migrationProperties,
      McpConfigMapper mcpConfigMapper,
      StateService stateService,
      TaskService taskService,
      ReportService reportService,
      JdbcConnectionManager jdbcConnectionManager,
      SqlExecutionEngine sqlExecutionEngine,
      SqlParameterSampler sqlParameterSampler,
      MyBatisSqlRenderer myBatisSqlRenderer) {
    this.migrationProperties = migrationProperties;
    this.mcpConfigMapper = mcpConfigMapper;
    this.stateService = stateService;
    this.taskService = taskService;
    this.reportService = reportService;
    this.jdbcConnectionManager = jdbcConnectionManager;
    this.sqlExecutionEngine = sqlExecutionEngine;
    this.sqlParameterSampler = sqlParameterSampler;
    this.myBatisSqlRenderer = myBatisSqlRenderer;
    this.metadataInspector = new McpMetadataInspector(jdbcConnectionManager);
  }

  // Delegating helpers preserved for unit test backward compatibility
  static String extractErrorCode(String msg) {
    return McpSanitizer.extractErrorCode(msg);
  }

  static String sanitizeError(String raw) {
    return McpSanitizer.sanitizeError(raw);
  }

  static String classify(String msg, String status, String diff) {
    return McpSanitizer.classify(msg, status, diff);
  }

  public JsonObject getOrUpdateSettings(JsonObject q) throws Exception {
    synchronized (configLock) {
      ensureConfigLoaded();
      boolean changed = false;
      if (q != null) {
        if (q.has("enabled")) {
          config.addProperty("enabled", b(q, "enabled"));
          changed = true;
        }
        if (q.has("guide")) {
          config.addProperty("guide", s(q, "guide"));
          changed = true;
        }
        if (q.has("maxResponseChars")) {
          int budget =
              McpBudgetGuard.clamp(
                  n(q, "maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS),
                  MIN_RESPONSE_CHARS,
                  MAX_RESPONSE_CHARS);
          config.addProperty("maxResponseChars", budget);
          changed = true;
        }
        if (q.has("rules")) {
          JsonObject reqRules = obj(q, "rules");
          JsonObject curRules = obj(config, "rules");
          for (String k : DEFAULT_TOOLS.keySet()) {
            if (reqRules.has(k)) {
              curRules.addProperty(k, s(reqRules, k));
            }
          }
          config.add("rules", curRules);
          changed = true;
        }
        if (b(q, "reset")) {
          config.add("rules", McpBudgetGuard.G_MCP.toJsonTree(DEFAULT_TOOLS));
          config.addProperty("guide", DEFAULT_GUIDE);
          config.addProperty("maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS);
          changed = true;
        }
        if (changed) {
          persistConfig();
        }
      }
      return config.deepCopy();
    }
  }

  public ResponseEntity<byte[]> handleMcp(HttpServletRequest req, String body) throws Exception {
    JsonObject cfg = getOrUpdateSettings(null);
    if (!b(cfg, "enabled")) {
      return textResponse(HttpStatus.NOT_FOUND, "Disabled");
    }

    String httpMethod = req.getMethod();
    if ("DELETE".equalsIgnoreCase(httpMethod)) {
      return ResponseEntity.ok().build();
    }
    if (!"POST".equalsIgnoreCase(httpMethod)) {
      return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
          .header(HttpHeaders.ALLOW, "POST, DELETE")
          .header(HttpHeaders.CONTENT_TYPE, "text/plain;charset=utf-8")
          .body(new byte[0]);
    }

    String reqProto = req.getHeader("MCP-Protocol-Version");
    String responseProto =
        (reqProto != null && SUPPORTED_PROTOCOL_VERSIONS.contains(reqProto.trim()))
            ? reqProto.trim()
            : null;

    if (body == null || body.trim().isEmpty()) {
      return jsonRpcResponse(
          jsonRpcError(null, -32700, "Parse error: empty request body"), responseProto);
    }

    JsonObject rpc;
    try {
      JsonElement el = parseElement(body);
      if (el == null || !el.isJsonObject()) {
        return jsonRpcResponse(
            jsonRpcError(null, -32600, "Invalid Request: expected JSON object"), responseProto);
      }
      rpc = el.getAsJsonObject();
    } catch (Exception e) {
      return jsonRpcResponse(
          jsonRpcError(null, -32700, "Parse error: malformed JSON"), responseProto);
    }

    JsonElement idEl = rpc.get("id");
    boolean hasId = rpc.has("id");
    if (hasId && !isValidJsonRpcId(idEl)) {
      return jsonRpcResponse(
          jsonRpcError(null, -32600, "Invalid Request: id must be string, number, or null"),
          responseProto);
    }

    JsonElement methodEl = rpc.get("method");
    if (methodEl == null
        || !methodEl.isJsonPrimitive()
        || !methodEl.getAsJsonPrimitive().isString()
        || methodEl.getAsString().trim().isEmpty()) {
      return jsonRpcResponse(
          jsonRpcError(hasId ? idEl : null, -32600, "Invalid Request: method must be a non-empty string"),
          responseProto);
    }
    String method = methodEl.getAsString();

    if (!hasId) {
      return ResponseEntity.status(HttpStatus.ACCEPTED).build();
    }

    JsonObject response = new JsonObject();
    response.addProperty("jsonrpc", "2.0");
    response.add("id", idEl);

    JsonElement paramsEl = rpc.get("params");
    if (paramsEl != null && !paramsEl.isJsonNull() && !paramsEl.isJsonObject()) {
      response.add("error", jo("code", -32602, "message", "Invalid params: params must be an object"));
      return jsonRpcResponse(response, responseProto);
    }
    JsonObject args =
        (paramsEl != null && paramsEl.isJsonObject())
            ? paramsEl.getAsJsonObject()
            : new JsonObject();
    JsonObject result = null;

    if ("initialize".equals(method)) {
      String version = optString(args, "protocolVersion");
      if (!SUPPORTED_PROTOCOL_VERSIONS.contains(version)) {
        version = "2025-11-25";
      }
      responseProto = version;
      result =
          jo(
              "protocolVersion",
              version,
              "serverInfo",
              jo("name", "migration-tester", "version", migrationProperties.getVersion()),
              "capabilities",
              jo("tools", jo("listChanged", false)),
              "instructions",
              s(cfg, "guide")
                  + "\n已知参数用 validate_test_parameters。未知参数优先直接调用 "
                  + "generate_test_parameters（支持 caseIds）或用 query_test_data 直接探查源库/目标库。按 nextHint 操作，"
                  + "参数写回原 caseId，draftId 为同一编号。用返回的 draftId 执行查询和查看历史，不重复失败请求，不绕过 MCP 调用 REST。");
    } else if ("ping".equals(method)) {
      result = new JsonObject();
    } else if ("tools/list".equals(method)) {
      result = catalog(cfg);
    } else if ("tools/call".equals(method)) {
      JsonElement nameEl = args.get("name");
      JsonElement toolArgsEl = args.get("arguments");
      if (nameEl == null
          || !nameEl.isJsonPrimitive()
          || !nameEl.getAsJsonPrimitive().isString()
          || nameEl.getAsString().trim().isEmpty()) {
        response.add(
            "error", jo("code", -32602, "message", "Invalid params: name must be a non-empty string"));
      } else if (toolArgsEl != null && !toolArgsEl.isJsonNull() && !toolArgsEl.isJsonObject()) {
        response.add(
            "error",
            jo("code", -32602, "message", "Invalid params: arguments must be a JSON object"));
      } else {
        String k = nameEl.getAsString();
        JsonObject toolArgs =
            (toolArgsEl != null && toolArgsEl.isJsonObject())
                ? toolArgsEl.getAsJsonObject()
                : new JsonObject();
        long start = System.currentTimeMillis();
        boolean failed = false;
        int budget =
            McpBudgetGuard.clamp(
                n(cfg, "maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS),
                MIN_RESPONSE_CHARS,
                MAX_RESPONSE_CHARS);
        JsonObject content;
        try {
          content = callTool(k, toolArgs);
        } catch (IllegalArgumentException e) {
          failed = true;
          content =
              jo(
                  "error",
                  McpSanitizer.sanitizeValidationMessage(e.getMessage()),
                  "kind",
                  "ValidationError");
        } catch (Exception e) {
          failed = true;
          String raw = e.getMessage() != null ? e.getMessage() : e.toString();
          content =
              jo(
                  "error",
                  McpSanitizer.sanitizeError(raw),
                  "errorCode",
                  McpSanitizer.extractErrorCode(raw),
                  "category",
                  McpSanitizer.classify(raw, "", ""),
                  "kind",
                  e.getClass().getSimpleName());
        }
        JsonObject cleaned = McpBudgetGuard.stripEmptyObject(content);
        McpBudgetGuard.BudgetOutcome outcome = McpBudgetGuard.enforceBudget(cleaned, budget);
        long elapsed = System.currentTimeMillis() - start;
        recordAudit(k, !failed, elapsed, outcome.truncated);

        JsonArray contentArr = new JsonArray();
        JsonObject textItem = new JsonObject();
        textItem.addProperty("type", "text");
        textItem.addProperty("text", outcome.serializedJson);
        contentArr.add(textItem);

        result = new JsonObject();
        result.add("content", contentArr);
        result.addProperty("isError", failed);
      }
    } else {
      response.add("error", jo("code", -32601, "message", "Method not found"));
    }

    if (result != null) {
      response.add("result", result);
    }
    return jsonRpcResponse(response, responseProto);
  }

  private void ensureConfigLoaded() {
    if (config != null) {
      return;
    }
    McpConfigEntity entity = mcpConfigMapper.findDefault();
    if (entity == null) {
      config =
          jo(
              "enabled",
              false,
              "rules",
              DEFAULT_TOOLS,
              "guide",
              DEFAULT_GUIDE,
              "audit",
              new JsonArray(),
              "maxResponseChars",
              DEFAULT_MAX_RESPONSE_CHARS);
      persistConfig();
      return;
    }

    JsonObject rules = new JsonObject();
    for (Map.Entry<String, String> entry : DEFAULT_TOOLS.entrySet()) {
      rules.addProperty(entry.getKey(), entry.getValue());
    }
    if (entity.getRulesJson() != null && !entity.getRulesJson().trim().isEmpty()) {
      JsonObject storedRules = parse(entity.getRulesJson());
      for (String k : DEFAULT_TOOLS.keySet()) {
        if (storedRules.has(k) && !s(storedRules, k).trim().isEmpty()) {
          rules.addProperty(k, s(storedRules, k));
        }
      }
    }

    JsonArray audit = new JsonArray();
    if (entity.getAuditJson() != null && !entity.getAuditJson().trim().isEmpty()) {
      JsonElement parsedAudit = parseElement(entity.getAuditJson());
      if (parsedAudit.isJsonArray()) {
        audit = parsedAudit.getAsJsonArray();
      }
    }

    int maxChars =
        entity.getMaxResponseChars() == null
            ? DEFAULT_MAX_RESPONSE_CHARS
            : McpBudgetGuard.clamp(
                entity.getMaxResponseChars(), MIN_RESPONSE_CHARS, MAX_RESPONSE_CHARS);

    config =
        jo(
            "enabled",
            Boolean.TRUE.equals(entity.getEnabled()),
            "rules",
            rules,
            "guide",
            entity.getGuide() == null ? DEFAULT_GUIDE : entity.getGuide(),
            "audit",
            audit,
            "maxResponseChars",
            maxChars);
  }

  private void persistConfig() {
    int maxChars =
        McpBudgetGuard.clamp(
            n(config, "maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS),
            MIN_RESPONSE_CHARS,
            MAX_RESPONSE_CHARS);
    McpConfigEntity entity =
        new McpConfigEntity(
            1,
            b(config, "enabled"),
            "",
            s(config, "guide"),
            McpBudgetGuard.G_MCP.toJson(obj(config, "rules")),
            McpBudgetGuard.G_MCP.toJson(arr(config, "audit")),
            maxChars);
    if (mcpConfigMapper.update(entity) == 0) {
      mcpConfigMapper.insert(entity);
    }
  }

  private void recordAudit(String tool, boolean ok, long ms, boolean truncated) {
    String auditJson;
    synchronized (auditLock) {
      synchronized (configLock) {
        ensureConfigLoaded();
        JsonArray log = arr(config, "audit");
        if (!config.has("audit") || !config.get("audit").isJsonArray()) {
          config.add("audit", log);
        }
        JsonObject entry = new JsonObject();
        entry.addProperty("time", now());
        entry.addProperty("tool", tool);
        entry.addProperty("ok", ok);
        entry.addProperty("ms", ms);
        if (truncated) {
          entry.addProperty("truncated", true);
        }
        log.add(entry);
        while (log.size() > 100) {
          log.remove(0);
        }
        auditJson = McpBudgetGuard.G_MCP.toJson(log);
      }
      mcpConfigMapper.updateAudit(1, auditJson);
    }
  }

  private JsonObject catalog(JsonObject cfg) {
    JsonObject rules = obj(cfg, "rules");
    JsonArray list = new JsonArray();

    list.add(
        toolDef(
            "list_services",
            ruleDesc(rules, "list_services"),
            propsOf(
                prop("keyword", "string", "按服务名或项目名模糊过滤（可选）"),
                propInt("limit", "返回条数，默认20，最大50", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT),
                propInt("offset", "分页偏移量，默认0", 0, 100000)),
            Collections.<String>emptyList(),
            true,
            true,
            false));

    list.add(
        toolDef(
            "scan_sql_changes",
            ruleDesc(rules, "scan_sql_changes"),
            propsOf(
                prop("service", "string", "平台已配置的微服务名，可先通过 list_services 查询"),
                prop("before", "string", "变更前 Git Commit 哈希（7-40位）"),
                prop("after", "string", "变更后 Git Commit 哈希（7-40位）"),
                propBool("deep", "是否深度分析 Java 调用链，默认 false")),
            Arrays.asList("service", "before", "after"),
            false,
            false,
            false));

    list.add(
        toolDef(
            "manage_scan_task",
            ruleDesc(rules, "manage_scan_task"),
            propsOf(
                prop("taskId", "string", "扫描任务 ID"),
                propEnum("action", "操作类型：查看状态、停止或续扫", Arrays.asList("status", "stop", "resume"))),
            Arrays.asList("taskId", "action"),
            false,
            true,
            false));

    list.add(
        toolDef(
            "get_scan_results",
            ruleDesc(rules, "get_scan_results"),
            propsOf(
                prop("taskId", "string", "已完成的扫描任务 ID"),
                prop("keyword", "string", "按用例名或路径关键字过滤（可选）"),
                propInt("limit", "返回条数，默认20，最大50", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT),
                propInt("offset", "分页偏移量，默认0", 0, 100000)),
            Collections.singletonList("taskId"),
            true,
            true,
            false));

    list.add(
        toolDef(
            "import_scan_cases",
            ruleDesc(rules, "import_scan_cases"),
            propsOf(
                prop("scanId", "string", "扫描任务 ID"),
                propStrArray("ids", "要导入的扫描结果 ID 列表（可选，不传则按 limit 导入）"),
                propInt("limit", "未传 ids 时的导入上限，默认20，最大50", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT)),
            Collections.singletonList("scanId"),
            false,
            true,
            false));

    list.add(
        toolDef(
            "get_pending_cases",
            ruleDesc(rules, "get_pending_cases"),
            propsOf(
                prop("service", "string", "按微服务名片段过滤，忽略大小写（可选）"),
                propEnum("scope", "查询范围：pending=待补参/待验证，all=全部用例", Arrays.asList("pending", "all")),
                prop("status", "string", "按状态关键字过滤（可选）"),
                prop("keyword", "string", "按用例名或路径模糊过滤（可选）"),
                propInt("limit", "返回条数，默认20，最大50", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT),
                propInt("offset", "分页偏移量，默认0", 0, 100000)),
            Collections.<String>emptyList(),
            true,
            true,
            false));

    list.add(
        toolDef(
            "get_case_detail",
            ruleDesc(rules, "get_case_detail"),
            propsOf(
                prop("caseId", "string", "用例 ID"),
                propBool("includeValues", "兼容参数（现已默认直接返回完整真实 params）"),
                propBool("includeSql", "是否返回 oldScript/newScript，默认 true"),
                propInt("maxSqlChars", "单侧 SQL 最大字符数，默认3000，最大8000", 3000, 8000)),
            Collections.singletonList("caseId"),
            true,
            true,
            false));

    list.add(
        toolDef(
            "get_table_metadata",
            ruleDesc(rules, "get_table_metadata"),
            propsOf(
                prop("caseId", "string", "用例 ID"),
                prop("table", "string", "单张关联表名，支持 SCHEMA.TABLE（与 tables 二选一；都不传则自动提取用例关联表）"),
                propStrArray("tables", "批量查询多张关联表名（最多5张，支持 SCHEMA.TABLE）"),
                propEnum(
                    "mode",
                    "返回模式：diff=仅展开差异列与主键(默认最省Token)，referenced=仅返回SQL引用列，full=双端全量列",
                    Arrays.asList("diff", "referenced", "full"))),
            Collections.singletonList("caseId"),
            true,
            true,
            false));

    list.add(
        toolDef(
            "sample_test_data",
            ruleDesc(rules, "sample_test_data"),
            propsOf(
                prop("caseId", "string", "已保存的查询用例 ID"),
                propBool("includeValues", "兼容参数（现已默认直接返回采样得到的真实 params 与候选值）")),
            Collections.singletonList("caseId"),
            true,
            true,
            false));

    list.add(
        toolDef(
            "generate_test_parameters",
            ruleDesc(rules, "generate_test_parameters"),
            propsOf(
                prop("caseId", "string", "单个用例 ID（与 caseIds 二选一）"),
                propStrArray("caseIds", "小批量用例 ID 列表（最多10条）")),
            Collections.<String>emptyList(),
            false,
            true,
            false));

    list.add(
        toolDef(
            "validate_test_parameters",
            ruleDesc(rules, "validate_test_parameters"),
            propsOf(
                prop("caseId", "string", "用例 ID"),
                propObj(
                    "values",
                    "参数键值对；日期可用 {\"$type\":\"date\",\"value\":\"YYYY-MM-DD\"} 或 timestamp/decimal"),
                propBool("saveDraft", "验证通过后是否更新原用例参数，默认 true")),
            Arrays.asList("caseId", "values"),
            false,
            true,
            false));

    list.add(
        toolDef(
            "update_test_cases",
            ruleDesc(rules, "update_test_cases"),
            propsOf(
                prop("caseId", "string", "用例 ID"),
                propObj("values", "参数键值对 JSON 对象"),
                propBool("validate", "保存草稿的同时是否立即执行双库只读验证，默认 false")),
            Arrays.asList("caseId", "values"),
            false,
            true,
            false));

    list.add(
        toolDef(
            "run_select_tests",
            ruleDesc(rules, "run_select_tests"),
            propsOf(
                prop("caseId", "string", "单个已就绪 SELECT 用例/草稿 ID（与 caseIds 二选一）"),
                propStrArray("caseIds", "小批量 SELECT 用例/草稿 ID 列表（最多10条）")),
            Collections.<String>emptyList(),
            true,
            true,
            false));

    list.add(
        toolDef(
            "create_dml_task",
            ruleDesc(rules, "create_dml_task"),
            propsOf(
                prop("caseId", "string", "增删改用例 ID"),
                propObj("values", "可选，附加的参数草稿键值对")),
            Collections.singletonList("caseId"),
            false,
            true,
            false));

    list.add(
        toolDef(
            "get_test_results",
            ruleDesc(rules, "get_test_results"),
            propsOf(
                prop("caseId", "string", "按用例 ID 过滤（可选）"),
                prop("batchId", "string", "按批次 ID 过滤（可选）"),
                prop("status", "string", "按执行状态过滤，如 数据差异/执行失败/执行通过（可选）"),
                propInt("limit", "返回条数，默认20，最大50", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT),
                propInt("offset", "分页偏移量，默认0", 0, 100000)),
            Collections.<String>emptyList(),
            true,
            true,
            false));

    list.add(
        toolDef(
            "analyze_failed_cases",
            ruleDesc(rules, "analyze_failed_cases"),
            propsOf(
                prop("caseId", "string", "按用例 ID 过滤（可选）"),
                prop("service", "string", "按微服务名片段过滤，忽略大小写（可选）"),
                prop("batchId", "string", "按批次 ID 过滤（可选）"),
                propInt("limit", "返回明细条数，默认20，最大50", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT),
                propInt("offset", "分页偏移量，默认0", 0, 100000)),
            Collections.<String>emptyList(),
            true,
            true,
            false));

    list.add(
        toolDef(
            "export_test_report",
            ruleDesc(rules, "export_test_report"),
            propsOf(
                propStrArray("ids", "要导出的执行记录 ID 列表"),
                propEnum("format", "报告导出格式", ALLOWED_REPORT_FORMATS)),
            Arrays.asList("ids", "format"),
            false,
            true,
            false));

    list.add(
        toolDef(
            "query_test_data",
            ruleDesc(rules, "query_test_data"),
            propsOf(
                prop("caseId", "string", "已保存用例编号（与 sourceId 二选一，配合 side 定位源库或目标库）"),
                prop("sourceId", "string", "数据源 ID（与 caseId 二选一，可直接指定任意已配置数据源）"),
                propEnum(
                    "side",
                    "查询哪一侧数据源（传 caseId 时生效）：source=源库(默认)，target=目标库",
                    Arrays.asList("source", "target")),
                prop("sql", "string", "任意只读 SELECT 或 WITH ... SELECT 语句（禁止分号多语句与写操作）"),
                propScalarArray("args", "可选，按 ? 顺序绑定的标量参数（支持字符串/数字/布尔/null）；无 ? 时可省略"),
                propInt("limit", "最多返回行数，默认 20，最大 200", McpProbe.DEFAULT_LIMIT, McpProbe.MAX_LIMIT)),
            Collections.singletonList("sql"),
            true,
            true,
            false));
    return jo("tools", list);
  }

  private JsonObject callTool(String k, JsonObject q) throws Exception {
    require(DEFAULT_TOOLS.containsKey(k), "工具不存在: " + k);
    String cid = s(q, "caseId");

    if ("list_services".equals(k)) {
      return handleListServices(q);
    }

    if ("scan_sql_changes".equals(k)) {
      return handleScanSqlChanges(q);
    }

    if ("manage_scan_task".equals(k)) {
      return handleManageScanTask(q);
    }

    if ("get_scan_results".equals(k)) {
      return handleGetScanResults(q);
    }

    if ("import_scan_cases".equals(k)) {
      return handleImportScanCases(q);
    }

    if ("export_test_report".equals(k)) {
      return handleExportTestReport(q);
    }

    if ("get_pending_cases".equals(k)) {
      return handleGetPendingCases(q);
    }

    if ("get_test_results".equals(k)) {
      return handleGetTestResults(q);
    }

    if ("analyze_failed_cases".equals(k)) {
      return handleAnalyzeFailedCases(q);
    }

    if ("get_case_detail".equals(k)) {
      require(!cid.isEmpty(), "缺少参数 caseId");
      return handleGetCaseDetail(cid, q);
    }

    if ("generate_test_parameters".equals(k)) {
      return handleGenerateTestParameters(q);
    }

    if ("run_select_tests".equals(k)) {
      return handleRunSelectTests(q);
    }

    if ("query_test_data".equals(k)) {
      return handleQueryTestData(q);
    }

    require(!cid.isEmpty(), "缺少参数 caseId");
    JsonObject c = stateService.getItem("cases", cid).deepCopy();

    if ("get_table_metadata".equals(k)) {
      return metadataInspector.handleGetTableMetadata(c, q);
    }

    if ("validate_test_parameters".equals(k)) {
      return handleValidateTestParameters(cid, c, q);
    }

    if ("update_test_cases".equals(k)) {
      return handleUpdateTestCases(cid, c, q);
    }

    if ("create_dml_task".equals(k)) {
      return handleCreateDmlTask(c, q);
    }

    // sample_test_data
    return handleSampleTestData(c);
  }

  private JsonObject handleQueryTestData(JsonObject q) throws Exception {
    String explicitSourceId = s(q, "sourceId").trim();
    JsonObject c = null;
    if (explicitSourceId.isEmpty()) {
      String cid = s(q, "caseId").trim();
      require(!cid.isEmpty(), "缺少参数 caseId 或 sourceId");
      c = stateService.getItem("cases", cid);
    }
    return McpProbe.query(jdbcConnectionManager, c, q);
  }

  private JsonObject handleScanSqlChanges(JsonObject q) throws Exception {
    String service = s(q, "service").trim();
    String before = s(q, "before").trim();
    String after = s(q, "after").trim();
    require(!service.isEmpty() && !before.isEmpty() && !after.isEmpty(), "service、before、after 均为必填项");
    List<JsonObject> matches = new ArrayList<JsonObject>();
    for (JsonObject repo : stateService.listItems("repos")) {
      if (s(repo, "name").equals(service)) {
        matches.add(repo);
      }
    }
    require(matches.size() == 1, "服务不存在或重名，请先调用 list_services 确认");
    JsonObject snap =
        taskService.startTask(
            "扫描",
            jo(
                "deep",
                b(q, "deep"),
                "repos",
                Collections.singletonList(
                    jo(
                        "id",
                        s(matches.get(0), "id"),
                        "before",
                        before,
                        "after",
                        after))));
    return McpSanitizer.compactTaskSnapshot(
        snap, "用 manage_scan_task(taskId, action='status') 查询进度，完成后用 get_scan_results 获取摘要");
  }

  private JsonObject handleManageScanTask(JsonObject q) throws Exception {
    String taskId = s(q, "taskId").trim();
    require(!taskId.isEmpty(), "缺少参数 taskId");
    JsonObject snap = obj(taskService.getLogs(taskId), "task");
    require("扫描".equals(s(snap, "type")), "仅管理扫描任务");
    String act = s(q, "action").trim();
    require(
        "status".equals(act) || "stop".equals(act) || "resume".equals(act),
        "action 仅支持 status/stop/resume");
    if ("resume".equals(act)) {
      snap = taskService.resumeTask(taskId);
    } else if ("stop".equals(act)) {
      snap = taskService.stopTask(taskId);
    }
    String hint =
        "完成".equals(s(snap, "state"))
            ? "扫描已完成，可调用 get_scan_results(taskId) 查看变更摘要或 import_scan_cases 导入用例"
            : "";
    return McpSanitizer.compactTaskSnapshot(snap, hint);
  }

  private JsonObject handleExportTestReport(JsonObject q) throws Exception {
    JsonArray ids = arr(q, "ids");
    require(ids.size() > 0, "请选择至少一条执行记录 ids");
    String fmt = s(q, "format").trim().toLowerCase(Locale.ROOT);
    require(ALLOWED_REPORT_FORMATS.contains(fmt), "format 仅支持 xlsx/html/pdf/json");
    List<String> idList = new ArrayList<String>(ids.size());
    for (JsonElement el : ids) {
      if (el != null && el.isJsonPrimitive()) {
        String v = el.getAsString().trim();
        if (!v.isEmpty()) {
          idList.add(v);
        }
      }
    }
    require(!idList.isEmpty(), "请选择至少一条执行记录 ids");
    List<JsonObject> validRuns = stateService.getFullRunsByIds(idList);
    require(validRuns != null && !validRuns.isEmpty(), "请选择测试记录");
    byte[] data = reportService.generateReport(fmt, q);
    Path root = migrationProperties.getRootPath();
    Files.createDirectories(root);
    Path out = root.resolve("report-" + id() + "." + fmt);
    Files.write(out, data);
    return jo("file", out.getFileName().toString(), "format", fmt, "count", validRuns.size());
  }

  private JsonObject handleCreateDmlTask(JsonObject c, JsonObject q) {
    JsonObject draft = c.deepCopy();
    if (q.has("values") && !q.get("values").isJsonNull()) {
      require(q.get("values").isJsonObject(), "values 必须为 JSON 对象");
      draft.add("params", obj(q, "values").deepCopy());
    }
    require(
        !s(draft, "oldScript").trim().isEmpty() && !s(draft, "newScript").trim().isEmpty(),
        "缺少 SQL，请在网页保存两端脚本");
    for (String field : new String[] {"oldScript", "newScript"}) {
      String sql = myBatisSqlRenderer.render(s(draft, field), obj(draft, "params")).sql;
      require(!"SELECT".equals(SqlClassifier.kind(sql)), "仅用于增删改 SQL（两端脚本均须为非 SELECT 写语句）");
    }
    draft.addProperty("status", "待网页确认写入");
    draft.addProperty("requested", true);
    draft.addProperty("pending", true);
    draft.remove("confirmWrite");
    draft.remove("confirmRisk");
    stateService.updateCaseParams(c, draft);
    return jo(
        "draftId",
        s(draft, "id"),
        "status",
        s(draft, "status"),
        "nextHint",
        "已登记 DML 写入申请，请通知用户在网页「SQL 测试」页面审核并手动执行。");
  }

  private JsonObject handleSampleTestData(JsonObject c) throws Exception {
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

  private JsonObject handleListServices(JsonObject q) {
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
              "repoId",
              s(repo, "id"),
              "service",
              name,
              "project",
              project,
              "path",
              s(repo, "path"),
              "sourceId",
              s(repo, "source"),
              "targetId",
              s(repo, "target"),
              "hasSource",
              !s(repo, "source").isEmpty(),
              "hasTarget",
              !s(repo, "target").isEmpty()));
    }
    return paginate(matched, offset, limit);
  }

  private JsonObject handleGetScanResults(JsonObject q) {
    String taskId = s(q, "taskId").trim();
    require(!taskId.isEmpty(), "缺少参数 taskId");
    String keyword = s(q, "keyword").trim().toLowerCase(Locale.ROOT);
    int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    JsonObject res = taskService.getScanResults(taskId);
    JsonArray rawCases = arr(res, "cases");
    JsonArray rawChanges = arr(res, "changes");

    List<JsonObject> filtered = new ArrayList<JsonObject>();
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
      filtered.add(
          jo(
              "id",
              s(c, "id"),
              "name",
              name,
              "service",
              s(c, "service"),
              "path",
              path,
              "status",
              s(c, "status"),
              "kind",
              McpMetadataInspector.safeSqlKind(s(c, "oldScript"), s(c, "newScript")),
              "tables",
              McpMetadataInspector.extractTables(s(c, "oldScript"), s(c, "newScript")),
              "paramNames",
              myBatisSqlRenderer.extractParamNames(s(c, "oldScript") + " " + s(c, "newScript"))));
    }
    JsonObject page = paginate(filtered, offset, limit);
    page.addProperty("taskId", taskId);
    page.addProperty("totalChanges", rawChanges.size());
    return page;
  }

  private JsonObject handleImportScanCases(JsonObject q) {
    String scanId = s(q, "scanId").trim();
    require(!scanId.isEmpty(), "缺少参数 scanId");
    JsonArray reqIds = arr(q, "ids");
    JsonArray targetIds = new JsonArray();
    if (reqIds.size() > 0) {
      require(reqIds.size() <= MAX_PAGE_LIMIT, "单次最多导入 " + MAX_PAGE_LIMIT + " 条");
      targetIds = reqIds;
    } else {
      int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
      JsonArray scanCases = arr(taskService.getScanResults(scanId), "cases");
      for (int i = 0; i < scanCases.size() && targetIds.size() < limit; i++) {
        String idVal = s(scanCases.get(i).getAsJsonObject(), "id");
        if (!idVal.isEmpty()) {
          targetIds.add(idVal);
        }
      }
    }
    require(targetIds.size() > 0, "未找到可导入的扫描结果");
    taskService.importScanCases(jo("scanId", scanId, "ids", targetIds));
    return jo(
        "scanId",
        scanId,
        "importedCount",
        targetIds.size(),
        "caseIds",
        targetIds,
        "nextHint",
        "已导入用例库，可用 get_pending_cases 或 get_case_detail 查看详情");
  }

  private JsonObject handleGetPendingCases(JsonObject q) {
    String service = s(q, "service").trim();
    String scope = s(q, "scope").trim();
    String statusFilter = s(q, "status").trim().toLowerCase(Locale.ROOT);
    String keyword = s(q, "keyword").trim().toLowerCase(Locale.ROOT);
    int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    List<JsonObject> list = stateService.listItems("cases");
    List<JsonObject> matched = new ArrayList<JsonObject>();
    for (int i = list.size() - 1; i >= 0; i--) {
      JsonObject x = list.get(i);
      if (!service.isEmpty()
          && !s(x, "service").toLowerCase(Locale.ROOT).contains(service.toLowerCase(Locale.ROOT))) {
        continue;
      }
      boolean isPending = b(x, "pending") || s(x, "status").startsWith("待");
      if (!"all".equals(scope) && !isPending) {
        continue;
      }
      if (!statusFilter.isEmpty()
          && !s(x, "status").toLowerCase(Locale.ROOT).contains(statusFilter)) {
        continue;
      }
      if (!keyword.isEmpty()
          && !s(x, "name").toLowerCase(Locale.ROOT).contains(keyword)
          && !s(x, "path").toLowerCase(Locale.ROOT).contains(keyword)) {
        continue;
      }
      Set<String> paramNames =
          myBatisSqlRenderer.extractParamNames(s(x, "oldScript") + " " + s(x, "newScript"));
      matched.add(
          jo(
              "caseId",
              s(x, "id"),
              "name",
              s(x, "name"),
              "service",
              s(x, "service"),
              "path",
              s(x, "path"),
              "status",
              s(x, "status"),
              "pending",
              b(x, "pending"),
              "origin",
              s(x, "origin"),
              "kind",
              McpMetadataInspector.safeSqlKind(s(x, "oldScript"), s(x, "newScript")),
              "tables",
              McpMetadataInspector.extractTables(s(x, "oldScript"), s(x, "newScript")),
              "params",
              paramNames));
    }
    JsonObject page = paginate(matched, offset, limit);
    page.addProperty(
        "nextHint",
        matched.isEmpty()
            ? "请检查服务简称或使用 scope=all"
            : "核对服务名，直接用 generate_test_parameters(caseId) 取参并验证");
    return page;
  }

  private JsonObject handleGetCaseDetail(String cid, JsonObject q) {
    JsonObject c = stateService.getItem("cases", cid);
    boolean includeSql = !q.has("includeSql") || b(q, "includeSql");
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
    out.addProperty("origin", s(c, "origin"));
    if (!s(c, "baseCaseId").isEmpty()) {
      out.addProperty("baseCaseId", s(c, "baseCaseId"));
    }
    out.addProperty("kind", McpMetadataInspector.safeSqlKind(oldScript, newScript));
    out.add("tables", McpBudgetGuard.G_MCP.toJsonTree(tables));
    out.add("paramNames", McpBudgetGuard.G_MCP.toJsonTree(paramNames));
    JsonObject realParams = obj(c, "params").deepCopy();
    out.add("params", realParams);
    out.add(
        "configuredParamKeys",
        McpBudgetGuard.G_MCP.toJsonTree(new ArrayList<String>(realParams.keySet())));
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

    if (includeSql) {
      boolean sqlTruncated = false;
      if (oldScript.length() > maxSqlChars) {
        oldScript = oldScript.substring(0, maxSqlChars) + "...(truncated)";
        sqlTruncated = true;
      }
      if (newScript.length() > maxSqlChars) {
        newScript = newScript.substring(0, maxSqlChars) + "...(truncated)";
        sqlTruncated = true;
      }
      out.addProperty("oldScript", oldScript);
      out.addProperty("newScript", newScript);
      if (sqlTruncated) {
        out.addProperty("sqlTruncated", true);
      }
    }

    // Attach latest run summary for this case via indexed H2 lookup
    JsonObject latestRun = stateService.findLatestRunByCaseId(cid);
    if (latestRun != null) {
      out.add("lastRun", McpSanitizer.compact(latestRun, true, stateService));
    }
    return out;
  }

  private JsonObject handleValidateTestParameters(String cid, JsonObject c, JsonObject q)
      throws Exception {
    require(q.has("values") && q.get("values").isJsonObject(), "缺少参数对象 values");
    require(!s(c, "source").equals(s(c, "target")), "需要不同的两端数据源");
    boolean saveDraft = !q.has("saveDraft") || b(q, "saveDraft");
    JsonObject values = obj(q, "values");

    JsonObject testCopy = c.deepCopy();
    testCopy.add("params", values.deepCopy());

    JsonObject validRes;
    try (Connection a = jdbcConnectionManager.connect(s(c, "source"));
        Connection z = jdbcConnectionManager.connect(s(c, "target"))) {
      a.setReadOnly(true);
      z.setReadOnly(true);
      a.setAutoCommit(false);
      z.setAutoCommit(false);
      validRes = sqlParameterSampler.validate(a, z, testCopy, values);
    } catch (Exception e) {
      String raw = e.getMessage() != null ? e.getMessage() : e.toString();
      return jo(
          "valid",
          false,
          "oracle",
          false,
          "gauss",
          false,
          "errorCode",
          McpSanitizer.extractErrorCode(raw),
          "sanitizedError",
          McpSanitizer.sanitizeError(raw),
          "category",
          McpSanitizer.classify(raw, "", ""),
          "nextHint",
          "验证执行失败，请根据 sanitizedError 核对参数名、类型或日期格式后重试");
    }

    boolean isValid = b(validRes, "valid");
    validRes.addProperty("readyToRun", false);
    if (!isValid) {
      validRes.addProperty("nextHint", "未双端命中，原用例保持不变，请核对参数");
    } else if (!saveDraft) {
      validRes.addProperty(
          "nextHint",
          "参数双端验证通过（因 saveDraft=false 未写入用例）；如需保存并执行测试，请传 saveDraft=true 调用 validate_test_parameters(caseId='"
              + cid
              + "') 或调用 update_test_cases 保存");
    }
    if (saveDraft && isValid) {
      synchronized (caseValidateLock) {
        JsonObject saved = testCopy;
        saved.addProperty("pending", false);
        saved.addProperty("status", "参数已就绪");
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
    }
    return validRes;
  }

  private JsonObject handleUpdateTestCases(String cid, JsonObject c, JsonObject q)
      throws Exception {
    require(q.has("values") && q.get("values").isJsonObject(), "缺少参数对象 values");
    if (b(q, "validate")) {
      JsonObject copyQ = q.deepCopy();
      copyQ.addProperty("saveDraft", true);
      return handleValidateTestParameters(cid, c, copyQ);
    }
    JsonObject draft = c.deepCopy();
    draft.add("params", obj(q, "values").deepCopy());
    draft.addProperty("pending", true);
    draft.addProperty("status", "待验证");
    draft.remove("confirmWrite");
    draft.remove("confirmRisk");
    stateService.updateCaseParams(c, draft);
    String draftId = s(draft, "id");
    return jo(
        "draftId",
        draftId,
        "status",
        "待验证",
        "pending",
        true,
        "readyToRun",
        false,
        "nextHint",
        "草稿已保存，请调用 validate_test_parameters(caseId='" + draftId + "', values=...) 完成验证后再执行测试");
  }

  private JsonObject handleGenerateTestParameters(JsonObject q) throws Exception {
    // Reserve time for the final pair of validation queries inside a 60 s client call.
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(38);
    List<String> ids = extractCaseIds(q, MAX_BATCH_CASES);
    if (ids.size() == 1 && !q.has("caseIds")) {
      return generateForSingleCase(ids.get(0), deadline);
    }
    JsonArray results = new JsonArray();
    int readyCount = 0;
    for (String idVal : ids) {
      try {
        JsonObject single = generateForSingleCase(idVal, deadline);
        single.addProperty("caseId", idVal);
        if (b(single, "readyToRun")) {
          readyCount++;
        }
        results.add(single);
      } catch (Exception e) {
        results.add(
            jo(
                "caseId",
                idVal,
                "readyToRun",
                false,
                "error",
                McpSanitizer.sanitizeError(e.getMessage() != null ? e.getMessage() : e.toString())));
      }
    }
    return jo("total", ids.size(), "readyCount", readyCount, "results", results);
  }

  private JsonObject generateForSingleCase(String cid, long deadline) throws Exception {
    JsonObject c = stateService.getItem("cases", cid).deepCopy();
    if (System.nanoTime() - deadline >= 0) {
      return jo("readyToRun", false, "deferred", true, "nextHint", "时间不足，仅对未处理的编号另起小批次");
    }
    JsonObject gen = sqlParameterSampler.generate(c, 1, null, deadline);
    JsonArray candidates = arr(gen, "candidates");
    JsonObject row = candidates.size() > 0 ? candidates.get(0).getAsJsonObject() : new JsonObject();
    boolean sampled = b(row, "sampled");

    if (!sampled) {
      // Do not overwrite an existing validated draft with an unsuccessful probe.
      JsonArray trials = arr(gen, "trials");
      JsonObject result =
          jo(
              "readyToRun",
              false,
              "attempts",
              trials.size(),
              "paramKeys",
              gen.get("names"),
              "note",
              McpSanitizer.sanitizeError(s(row, "note")),
              "nextHint",
              "用 get_case_detail 核对 Schema 和参数类型，再用 validate_test_parameters 提交值；不要重复采样");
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
    require(stateService.getItem("cases", cid).equals(c), "用例已变更，请重新获取详情");
    JsonObject draft = c.deepCopy();
    draft.add("params", obj(row, "params").deepCopy());
    draft.addProperty("pending", false);
    draft.addProperty("status", "参数已就绪");
    draft.remove("confirmWrite");
    draft.remove("confirmRisk");
    stateService.updateCaseParams(c, draft);

    String draftId = s(draft, "id");
    return jo(
        "draftId",
        draftId,
        "status",
        s(draft, "status"),
        "readyToRun",
        sampled,
        "paramKeys",
        new ArrayList<String>(obj(row, "params").keySet()),
        "note",
        s(row, "note"),
        "nextHint",
        "SELECT".equals(McpMetadataInspector.safeSqlKind(s(c, "oldScript"), s(c, "newScript")))
            ? "参数已就绪，可直接调用 run_select_tests(caseId='" + draftId + "')"
            : "参数已就绪，写操作须在网页审核");
  }

  private JsonObject handleRunSelectTests(JsonObject q) throws Exception {
    List<String> ids = extractCaseIds(q, MAX_BATCH_CASES);
    if (ids.size() == 1 && !q.has("caseIds")) {
      return runSingleSelectCase(ids.get(0));
    }
    JsonArray results = new JsonArray();
    int passed = 0;
    int review = 0;
    int failed = 0;
    int skipped = 0;
    for (String cid : ids) {
      try {
        JsonObject runSummary = runSingleSelectCase(cid);
        String st = s(runSummary, "status");
        if ("执行通过".equals(st) || "测试通过".equals(st)) {
          passed++;
        } else if ("数据差异".equals(st)) {
          review++;
        } else {
          failed++;
        }
        results.add(runSummary);
      } catch (IllegalArgumentException e) {
        skipped++;
        results.add(
            jo(
                "caseId",
                cid,
                "status",
                "跳过",
                "error",
                McpSanitizer.sanitizeValidationMessage(e.getMessage())));
      } catch (Exception e) {
        failed++;
        String raw = e.getMessage() != null ? e.getMessage() : e.toString();
        results.add(
            jo(
                "caseId",
                cid,
                "status",
                "执行失败",
                "errorCode",
                McpSanitizer.extractErrorCode(raw),
                "sanitizedError",
                McpSanitizer.sanitizeError(raw),
                "category",
                McpSanitizer.classify(raw, "执行失败", "")));
      }
    }
    return jo(
        "total",
        ids.size(),
        "passed",
        passed,
        "review",
        review,
        "failed",
        failed,
        "skipped",
        skipped,
        "results",
        results);
  }

  private JsonObject runSingleSelectCase(String cid) throws Exception {
    JsonObject c = stateService.getItem("cases", cid).deepCopy();
    require(
        !s(c, "oldScript").trim().isEmpty() && !s(c, "newScript").trim().isEmpty(),
        "缺少 SQL，请在网页保存两端脚本");
    for (String field : new String[] {"oldScript", "newScript"}) {
      String sqlKind;
      try {
        String renderedSql = myBatisSqlRenderer.render(s(c, field), obj(c, "params")).sql;
        sqlKind = SqlClassifier.kind(renderedSql);
      } catch (IllegalArgumentException e) {
        String fallbackKind = McpMetadataInspector.safeSqlKind(s(c, field), "");
        if (!fallbackKind.isEmpty() && !"SELECT".equals(fallbackKind)) {
          throw new IllegalArgumentException("写操作请使用 create_dml_task 转交网页审核");
        }
        throw e;
      }
      require("SELECT".equals(sqlKind), "写操作请使用 create_dml_task 转交网页审核");
    }
    String skip = sqlExecutionEngine.skipReason(c);
    require(
        skip.isEmpty() && !b(c, "pending"),
        "用例未就绪(" + (skip.isEmpty() ? "待验证" : skip) + ")，请先验证参数");
    c.addProperty("confirmWrite", false);
    JsonObject fullRun = sqlExecutionEngine.execute(c);
    return McpSanitizer.compact(fullRun, true, stateService);
  }

  private JsonObject handleGetTestResults(JsonObject q) {
    String cid = s(q, "caseId").trim();
    String batchId = s(q, "batchId").trim();
    String statusFilter = s(q, "status").trim().toLowerCase(Locale.ROOT);
    int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    List<JsonObject> runs = loadRunsNewestFirst(cid, batchId);
    List<JsonObject> matched = new ArrayList<JsonObject>();
    for (JsonObject x : runs) {
      if (!cid.isEmpty() && !cid.equals(s(x, "caseId"))) {
        continue;
      }
      if (!batchId.isEmpty() && !batchId.equals(s(x, "batch"))) {
        continue;
      }
      if (!statusFilter.isEmpty()
          && !s(x, "status").toLowerCase(Locale.ROOT).contains(statusFilter)) {
        continue;
      }
      matched.add(x);
    }

    JsonObject page = paginateSliceRaw(matched, offset, limit, false);
    if (matched.isEmpty()) {
      page.addProperty("nextHint", "没有匹配记录。请检查筛选条件，查询草稿请用 draftId 执行并查看结果");
    }
    return page;
  }

  private JsonObject handleAnalyzeFailedCases(JsonObject q) {
    String cid = s(q, "caseId").trim();
    String service = s(q, "service").trim();
    String batchId = s(q, "batchId").trim();
    int limit = McpBudgetGuard.clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    List<JsonObject> runs = loadRunsNewestFirst(cid, batchId);
    List<JsonObject> failedRuns = new ArrayList<JsonObject>();
    Map<String, Integer> categoryCounts = new LinkedHashMap<String, Integer>();

    for (JsonObject x : runs) {
      if (!cid.isEmpty() && !cid.equals(s(x, "caseId"))) {
        continue;
      }
      if (!service.isEmpty()
          && !s(x, "service").toLowerCase(Locale.ROOT).contains(service.toLowerCase(Locale.ROOT))) {
        continue;
      }
      if (!batchId.isEmpty() && !batchId.equals(s(x, "batch"))) {
        continue;
      }
      String status = s(x, "status");
      String diff = s(x, "difference");
      String rawErr = !s(x, "error").isEmpty() ? s(x, "error") : s(x, "brief");
      boolean isPassStatus =
          "执行通过".equals(status) || "测试通过".equals(status) || "响应一致".equals(status);
      if (isPassStatus && rawErr.isEmpty() && McpSanitizer.isPassDifference(diff)) {
        continue;
      }
      failedRuns.add(x);
      String cat = McpSanitizer.classify(rawErr, status, diff);
      if (cat.isEmpty()) {
        cat = "其他异常";
      }
      Integer cur = categoryCounts.get(cat);
      categoryCounts.put(cat, cur == null ? 1 : cur + 1);
    }

    JsonObject page = paginateSliceRaw(failedRuns, offset, limit, true);
    if (failedRuns.isEmpty()) {
      page.addProperty("nextHint", "没有匹配的异常记录。可用 get_test_results 查看运行历史");
    }
    page.add("summaryByCategory", McpBudgetGuard.G_MCP.toJsonTree(categoryCounts));
    return page;
  }

  private List<JsonObject> loadRunsNewestFirst(String caseId, String batchId) {
    if ((caseId != null && !caseId.isEmpty()) || (batchId != null && !batchId.isEmpty())) {
      return stateService.findRunsByCaseOrBatch(caseId, batchId);
    }
    List<JsonObject> list = stateService.listItems("runs");
    List<JsonObject> reversed = new ArrayList<JsonObject>(list.size());
    for (int i = list.size() - 1; i >= 0; i--) {
      reversed.add(list.get(i));
    }
    return reversed;
  }

  private JsonObject paginateSliceRaw(
      List<JsonObject> rawMatched, int offset, int limit, boolean enrichStructuralDiff) {
    int total = rawMatched.size();
    int from = Math.min(offset, total);
    int to = Math.min(from + limit, total);
    JsonArray items = new JsonArray();
    for (int i = from; i < to; i++) {
      items.add(McpSanitizer.compact(rawMatched.get(i), enrichStructuralDiff, stateService));
    }
    return jo(
        "total",
        total,
        "offset",
        from,
        "limit",
        limit,
        "hasMore",
        to < total,
        "items",
        items);
  }

  private static List<String> extractCaseIds(JsonObject q, int maxCount) {
    List<String> ids = new ArrayList<String>();
    if (q.has("caseIds") && q.get("caseIds").isJsonArray()) {
      for (JsonElement el : arr(q, "caseIds")) {
        if (el != null && !el.isJsonNull()) {
          String v = el.getAsString().trim();
          if (!v.isEmpty() && !ids.contains(v)) {
            ids.add(v);
          }
        }
      }
    }
    String single = s(q, "caseId").trim();
    if (!single.isEmpty() && !ids.contains(single)) {
      ids.add(single);
    }
    require(!ids.isEmpty(), "缺少参数 caseId 或 caseIds");
    require(ids.size() <= maxCount, "单批最多处理 " + maxCount + " 条用例");
    return ids;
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
        "total",
        total,
        "offset",
        from,
        "limit",
        limit,
        "hasMore",
        to < total,
        "items",
        items);
  }

  // ---- Schema Builder Helpers ----

  private static String ruleDesc(JsonObject rules, String name) {
    String custom = s(rules, name);
    if (!custom.isEmpty()) {
      return custom;
    }
    String def = DEFAULT_TOOLS.get(name);
    return def == null ? name : def;
  }

  private static JsonObject toolDef(
      String name,
      String description,
      JsonObject properties,
      List<String> required,
      boolean readOnlyHint,
      boolean idempotentHint,
      boolean destructiveHint) {
    JsonArray req = new JsonArray();
    for (String r : required) {
      req.add(r);
    }
    JsonObject annotations =
        jo(
            "readOnlyHint",
            readOnlyHint,
            "idempotentHint",
            idempotentHint,
            "destructiveHint",
            destructiveHint,
            "openWorldHint",
            false);
    return jo(
        "name",
        name,
        "description",
        description,
        "annotations",
        annotations,
        "inputSchema",
        jo(
            "type",
            "object",
            "properties",
            properties,
            "required",
            req,
            "additionalProperties",
            false));
  }

  @SafeVarargs
  private static JsonObject propsOf(Map.Entry<String, JsonObject>... entries) {
    JsonObject o = new JsonObject();
    for (Map.Entry<String, JsonObject> e : entries) {
      o.add(e.getKey(), e.getValue());
    }
    return o;
  }

  private static Map.Entry<String, JsonObject> prop(String name, String type, String desc) {
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(
        name, jo("type", type, "description", desc));
  }

  private static Map.Entry<String, JsonObject> propBool(String name, String desc) {
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(
        name, jo("type", "boolean", "description", desc));
  }

  private static Map.Entry<String, JsonObject> propInt(
      String name, String desc, int defaultVal, int maxVal) {
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(
        name,
        jo(
            "type",
            "integer",
            "description",
            desc,
            "default",
            defaultVal,
            "minimum",
            0,
            "maximum",
            maxVal));
  }

  private static Map.Entry<String, JsonObject> propEnum(
      String name, String desc, List<String> values) {
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(
        name, jo("type", "string", "description", desc, "enum", values));
  }

  private static Map.Entry<String, JsonObject> propStrArray(String name, String desc) {
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(
        name, jo("type", "array", "description", desc, "items", jo("type", "string")));
  }

  private static Map.Entry<String, JsonObject> propScalarArray(String name, String desc) {
    JsonArray allowedTypes = new JsonArray();
    allowedTypes.add("string");
    allowedTypes.add("number");
    allowedTypes.add("boolean");
    allowedTypes.add("null");
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(
        name, jo("type", "array", "description", desc, "items", jo("type", allowedTypes)));
  }

  private static Map.Entry<String, JsonObject> propObj(String name, String desc) {
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(
        name, jo("type", "object", "description", desc));
  }

  private static boolean isValidJsonRpcId(JsonElement el) {
    if (el == null || el.isJsonNull()) {
      return true;
    }
    if (!el.isJsonPrimitive()) {
      return false;
    }
    return el.getAsJsonPrimitive().isString() || el.getAsJsonPrimitive().isNumber();
  }

  private static String optString(JsonObject obj, String key) {
    if (obj == null || !obj.has(key)) {
      return "";
    }
    JsonElement el = obj.get(key);
    if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
      return "";
    }
    return el.getAsString();
  }

  private static JsonObject jsonRpcError(JsonElement idEl, int code, String message) {
    JsonObject resp = new JsonObject();
    resp.addProperty("jsonrpc", "2.0");
    if (idEl != null) {
      resp.add("id", idEl);
    } else {
      resp.add("id", JsonNull.INSTANCE);
    }
    resp.add("error", jo("code", code, "message", message));
    return resp;
  }

  private static ResponseEntity<byte[]> jsonRpcResponse(
      JsonObject payload, String protocolVersion) {
    ResponseEntity.BodyBuilder builder =
        ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "application/json;charset=utf-8");
    if (protocolVersion != null && !protocolVersion.isEmpty()) {
      builder.header("MCP-Protocol-Version", protocolVersion);
    }
    String json =
        payload.has("error")
            ? com.dbmigration.tester.util.JsonUtil.G_COMPACT.toJson(payload)
            : McpBudgetGuard.G_MCP.toJson(payload);
    return builder.body(utf(json));
  }

  private static ResponseEntity<byte[]> textResponse(HttpStatus status, String text) {
    return ResponseEntity.status(status)
        .header(HttpHeaders.CONTENT_TYPE, "text/plain;charset=utf-8")
        .body(utf(text));
  }
}
