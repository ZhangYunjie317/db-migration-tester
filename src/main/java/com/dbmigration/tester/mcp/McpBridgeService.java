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
import com.dbmigration.tester.util.CryptoService;
import com.dbmigration.tester.util.FileSecurityUtil;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

@Service
public class McpBridgeService {

  public static final int DEFAULT_MAX_RESPONSE_CHARS = 12000;
  public static final int MIN_RESPONSE_CHARS = 2000;
  public static final int MAX_RESPONSE_CHARS = 60000;
  private static final int DEFAULT_PAGE_LIMIT = 20;
  private static final int MAX_PAGE_LIMIT = 50;
  private static final int MAX_BATCH_CASES = 10;
  private static final int MAX_META_TABLES = 5;
  private static final int COMMON_COL_INLINE_LIMIT = 60;

  // Compact Gson without pretty-printing and without serializing nulls to save 35%~45% tokens on 128k models
  private static final Gson G_MCP = new GsonBuilder().create();

  private static final String DEFAULT_GUIDE =
      "面向128k上下文渐进式排障：先用list_services/get_pending_cases分页定位，再用get_case_detail获取SQL与路径，"
          + "用get_table_metadata(mode=diff)看表结构差异。补参推荐validate_test_parameters(自动保存就绪草稿)后直接run_select_tests。"
          + "严禁自动修改业务代码或执行真实DML写入。";

  private static final List<String> SUPPORTED_PROTOCOL_VERSIONS =
      Arrays.asList("2025-03-26", "2025-06-18", "2025-11-25");

  private static final Pattern TABLE_REF_PATTERN =
      Pattern.compile("(?i)\\b(?:FROM|JOIN|UPDATE|INTO)\\s+([a-zA-Z_][\\w$]*(?:\\.[a-zA-Z_][\\w$]*)?)");
  private static final Pattern SAFE_TABLE_PATTERN =
      Pattern.compile("^[a-zA-Z_][\\w$]*(?:\\.[a-zA-Z_][\\w$]*)?$");
  private static final Pattern ERROR_CODE_PATTERN =
      Pattern.compile("(?i)\\b(ORA-\\d{5}|GAUSS-\\d{5}|OG-\\d{5}|SQLSTATE[:\\s=]*[0-9A-Z]{5})\\b");
  private static final Pattern SQL_STRING_LITERAL = Pattern.compile("'[^']{1,240}'");
  private static final Pattern LONG_DIGITS = Pattern.compile("\\b\\d{6,}\\b");
  private static final Pattern JDBC_URL_PATTERN = Pattern.compile("(?i)jdbc:[^\\s,;)'\"]+");
  private static final Pattern IPV4_PATTERN =
      Pattern.compile("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b");
  private static final List<String> ALLOWED_REPORT_FORMATS =
      Arrays.asList("xlsx", "html", "pdf", "json");

  private static final Map<String, String> DEFAULT_TOOLS = new LinkedHashMap<String, String>();

  static {
    DEFAULT_TOOLS.put(
        "list_services", "分页列出平台已配置的微服务名与数据源绑定状态（不含本机路径），供 scan_sql_changes 等使用。");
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
        "按 caseId 获取单条用例详情（Mapper路径、双端SQL、关联表、参数名与最近执行脱敏摘要），支持 maxSqlChars 控长。");
    DEFAULT_TOOLS.put(
        "get_table_metadata",
        "按 caseId 获取关联表双端元数据，默认 mode=diff 仅展开差异列与主键极大省 Token；支持单表 table、多表 tables(≤5) 与 SCHEMA.TABLE。");
    DEFAULT_TOOLS.put(
        "sample_test_data", "按 caseId 对查询用例只读采样返回命中摘要（如需生成草稿建议直接调 generate_test_parameters 避免重复采样）。");
    DEFAULT_TOOLS.put(
        "generate_test_parameters",
        "为单个 caseId 或小批量 caseIds(≤10) 自动采样并验证参数，幂等复用草稿避免重复克隆。");
    DEFAULT_TOOLS.put(
        "validate_test_parameters",
        "传 caseId 和 values 在双库只读验证条件（不写业务表）；默认 saveDraft=true，验证通过自动生成/更新就绪草稿并返回 draftId。");
    DEFAULT_TOOLS.put(
        "update_test_cases",
        "传 caseId 和 values 幂等保存为参数草稿（不改 SQL）；可选 validate=true 一步完成双端验证。");
    DEFAULT_TOOLS.put(
        "run_select_tests",
        "按单个 caseId 或小批量 caseIds(≤10) 执行已就绪的 SELECT 用例，返回双端脱敏比对摘要与差异诊断。");
    DEFAULT_TOOLS.put(
        "create_dml_task", "按 caseId（可选 values）登记增删改申请草稿，需用户在网页审核后手动执行。");
    DEFAULT_TOOLS.put(
        "get_test_results",
        "分页返回执行记录脱敏摘要（含错误码与清洗后报错线索），支持 caseId/batchId/status/limit/offset 过滤。");
    DEFAULT_TOOLS.put(
        "analyze_failed_cases",
        "分页获取失败与数据差异记录，按错误类别聚合统计并附带脱敏 SQL 报错与结构差异提示（不含真实行数据）。");
    DEFAULT_TOOLS.put(
        "export_test_report", "按 ids 导出测试报告（format: xlsx/html/pdf/json），仅保存到服务端数据目录。");
  }

  private final MigrationProperties migrationProperties;
  private final CryptoService cryptoService;
  private final McpConfigMapper mcpConfigMapper;
  private final StateService stateService;
  private final TaskService taskService;
  private final ReportService reportService;
  private final JdbcConnectionManager jdbcConnectionManager;
  private final SqlExecutionEngine sqlExecutionEngine;
  private final SqlParameterSampler sqlParameterSampler;
  private final MyBatisSqlRenderer myBatisSqlRenderer;

  private final Object configLock = new Object();
  private final Object auditLock = new Object();
  private final Object caseValidateLock = new Object();
  private JsonObject config;
  private String cachedEncryptedToken;

  public McpBridgeService(
      MigrationProperties migrationProperties,
      CryptoService cryptoService,
      McpConfigMapper mcpConfigMapper,
      StateService stateService,
      TaskService taskService,
      ReportService reportService,
      JdbcConnectionManager jdbcConnectionManager,
      SqlExecutionEngine sqlExecutionEngine,
      SqlParameterSampler sqlParameterSampler,
      MyBatisSqlRenderer myBatisSqlRenderer) {
    this.migrationProperties = migrationProperties;
    this.cryptoService = cryptoService;
    this.mcpConfigMapper = mcpConfigMapper;
    this.stateService = stateService;
    this.taskService = taskService;
    this.reportService = reportService;
    this.jdbcConnectionManager = jdbcConnectionManager;
    this.sqlExecutionEngine = sqlExecutionEngine;
    this.sqlParameterSampler = sqlParameterSampler;
    this.myBatisSqlRenderer = myBatisSqlRenderer;
  }

  public JsonObject getOrUpdateSettings(JsonObject q) throws Exception {
    synchronized (configLock) {
      ensureConfigLoaded();
      boolean changed = false;
      boolean tokenChanged = false;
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
          int budget = clamp(n(q, "maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS),
              MIN_RESPONSE_CHARS, MAX_RESPONSE_CHARS);
          config.addProperty("maxResponseChars", budget);
          changed = true;
        }
        if (b(q, "rotate")) {
          config.addProperty("token", id() + id());
          tokenChanged = true;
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
          config.add("rules", G_MCP.toJsonTree(DEFAULT_TOOLS));
          config.addProperty("guide", DEFAULT_GUIDE);
          config.addProperty("maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS);
          changed = true;
        }
        if (changed) {
          persistConfig(tokenChanged);
        }
      }
      return config.deepCopy();
    }
  }

  public ResponseEntity<byte[]> handleMcp(HttpServletRequest req, String body) throws Exception {
    if (req.getHeader("Origin") != null) {
      return textResponse(HttpStatus.FORBIDDEN, "Browser Origin not allowed on MCP");
    }
    JsonObject cfg = getOrUpdateSettings(null);
    if (!b(cfg, "enabled")) {
      return textResponse(HttpStatus.NOT_FOUND, "Disabled");
    }
    String auth = req.getHeader("Authorization");
    String expected = "Bearer " + s(cfg, "token");
    if (auth == null || !CryptoService.constantTimeEquals(expected, auth)) {
      return textResponse(HttpStatus.UNAUTHORIZED, "Unauthorized");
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

    String method = s(rpc, "method");
    if (method.isEmpty()) {
      return jsonRpcResponse(
          jsonRpcError(rpc.get("id"), -32600, "Invalid Request: missing method"), responseProto);
    }
    if (!rpc.has("id")) {
      return ResponseEntity.status(HttpStatus.ACCEPTED).build();
    }

    JsonObject response = new JsonObject();
    response.addProperty("jsonrpc", "2.0");
    response.add("id", rpc.get("id"));
    JsonObject args = obj(rpc, "params");
    JsonObject result = null;

    if ("initialize".equals(method)) {
      String version = s(args, "protocolVersion");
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
              s(cfg, "guide") + "\n已知参数用 validate_test_parameters。未知参数优先直接调用 "
                  + "generate_test_parameters（支持 caseIds），无需先采样。按 nextHint 操作，"
                  + "用返回的 draftId 执行查询和查看历史，不重复失败请求，不绕过 MCP 调用 REST。");
    } else if ("ping".equals(method)) {
      result = new JsonObject();
    } else if ("tools/list".equals(method)) {
      result = catalog(cfg);
    } else if ("tools/call".equals(method)) {
      String k = s(args, "name");
      if (k.isEmpty()) {
        response.add("error", jo("code", -32602, "message", "Invalid params: missing tool name"));
      } else {
        long start = System.currentTimeMillis();
        boolean failed = false;
        boolean truncated = false;
        int budget =
            clamp(
                n(cfg, "maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS),
                MIN_RESPONSE_CHARS,
                MAX_RESPONSE_CHARS);
        JsonObject content;
        try {
          content = callTool(k, obj(args, "arguments"));
        } catch (IllegalArgumentException e) {
          failed = true;
          content =
              jo(
                  "error",
                  sanitizeValidationMessage(e.getMessage()),
                  "kind",
                  "ValidationError");
        } catch (Exception e) {
          failed = true;
          String raw = e.getMessage() != null ? e.getMessage() : e.toString();
          content =
              jo(
                  "error",
                  sanitizeError(raw),
                  "errorCode",
                  extractErrorCode(raw),
                  "category",
                  classify(raw, "", ""),
                  "kind",
                  e.getClass().getSimpleName());
        }
        JsonObject cleaned = stripEmptyObject(content);
        BudgetOutcome outcome = enforceBudget(cleaned, budget);
        truncated = outcome.truncated;
        long elapsed = System.currentTimeMillis() - start;
        recordAudit(k, !failed, elapsed, truncated);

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
              "token",
              id() + id(),
              "rules",
              DEFAULT_TOOLS,
              "guide",
              DEFAULT_GUIDE,
              "audit",
              new JsonArray(),
              "maxResponseChars",
              DEFAULT_MAX_RESPONSE_CHARS);
      persistConfig(true);
      return;
    }

    String token;
    if (entity.getEncryptedToken() != null && !entity.getEncryptedToken().isEmpty()) {
      cachedEncryptedToken = entity.getEncryptedToken();
      token = cryptoService.decrypt(entity.getEncryptedToken());
    } else {
      token = id() + id();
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
            : clamp(entity.getMaxResponseChars(), MIN_RESPONSE_CHARS, MAX_RESPONSE_CHARS);

    config =
        jo(
            "enabled",
            Boolean.TRUE.equals(entity.getEnabled()),
            "token",
            token,
            "rules",
            rules,
            "guide",
            entity.getGuide() == null ? DEFAULT_GUIDE : entity.getGuide(),
            "audit",
            audit,
            "maxResponseChars",
            maxChars);

    if (entity.getEncryptedToken() == null || entity.getEncryptedToken().isEmpty()) {
      persistConfig(true);
    }
  }

  private void persistConfig(boolean reEncryptToken) {
    if (reEncryptToken || cachedEncryptedToken == null || cachedEncryptedToken.isEmpty()) {
      cachedEncryptedToken = cryptoService.encrypt(s(config, "token"));
    }
    int maxChars =
        clamp(
            n(config, "maxResponseChars", DEFAULT_MAX_RESPONSE_CHARS),
            MIN_RESPONSE_CHARS,
            MAX_RESPONSE_CHARS);
    McpConfigEntity entity =
        new McpConfigEntity(
            1,
            b(config, "enabled"),
            cachedEncryptedToken,
            s(config, "guide"),
            G_MCP.toJson(obj(config, "rules")),
            G_MCP.toJson(arr(config, "audit")),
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
        auditJson = G_MCP.toJson(log);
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
            propsOf(prop("caseId", "string", "已保存的查询用例 ID")),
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
                propBool("saveDraft", "是否自动保存为幂等草稿并在通过时标记为参数已就绪，默认 true")),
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

    return jo("tools", list);
  }

  private JsonObject compact(JsonObject r, boolean enrichStructuralDiff) {
    JsonObject x = SqlExecutionEngine.summary(r);
    String rawErr = !s(r, "error").isEmpty() ? s(r, "error") : s(x, "brief");
    x.remove("brief");
    x.addProperty("id", s(r, "id"));

    String status = s(r, "status");
    String diff = s(r, "difference");
    String errorCode = extractErrorCode(rawErr);
    String sanitized = sanitizeError(rawErr);
    String category = classify(rawErr, status, diff);

    if (!category.isEmpty()) {
      x.addProperty("category", category);
    }
    if (!errorCode.isEmpty()) {
      x.addProperty("errorCode", errorCode);
    }
    if (!sanitized.isEmpty()) {
      x.addProperty("sanitizedError", sanitized);
    }

    if (enrichStructuralDiff) {
      attachStructuralDiffHint(x, r);
    }
    return x;
  }

  private void attachStructuralDiffHint(JsonObject target, JsonObject runOrSummary) {
    try {
      JsonObject full = runOrSummary;
      if (b(runOrSummary, "stored") || (!runOrSummary.has("oracle") && !s(runOrSummary, "id").isEmpty())) {
        try {
          full = stateService.getFullRun(s(runOrSummary, "id"));
        } catch (Exception ignored) {
          return;
        }
      }
      if (!s(full, "side").isEmpty()) {
        target.addProperty("failedSide", s(full, "side"));
      }
      if (!s(full, "error").isEmpty()) {
        String code = extractErrorCode(s(full, "error"));
        if (!code.isEmpty()) {
          target.addProperty("errorCode", code);
        }
        String sanitized = sanitizeError(s(full, "error"));
        if (!sanitized.isEmpty()) {
          target.addProperty("sanitizedError", sanitized);
        }
      }
      if (b(full, "emptyNullOnly")) {
        target.addProperty("emptyNullOnly", true);
        target.addProperty("diffHint", "仅存在 Oracle 空串与 GaussDB NULL 表达差异，可在网页勾选「Oracle 空串按 NULL 对比」复核");
        return;
      }
      JsonObject ora = obj(full, "oracle");
      JsonObject gau = obj(full, "gauss");
      JsonArray oraCols = arr(ora, "cols");
      JsonArray gauCols = arr(gau, "cols");
      if (oraCols.size() > 0 && gauCols.size() > 0) {
        List<String> oraNames = toUpperStrings(oraCols);
        List<String> gauNames = toUpperStrings(gauCols);
        if (!oraNames.equals(gauNames)) {
          target.addProperty(
              "diffHint",
              "返回列结构不一致(Oracle列数=" + oraNames.size() + ", GaussDB列数=" + gauNames.size() + ")");
          return;
        }
      }
      if (ora.has("count") && gau.has("count")) {
        int oc = n(ora, "count", -1);
        int gc = n(gau, "count", -1);
        if (oc >= 0 && gc >= 0 && oc != gc) {
          target.addProperty("diffHint", "查询返回行数不同(Oracle=" + oc + ", GaussDB=" + gc + ")");
        }
      }
    } catch (Exception ignored) {
    }
  }

  private static List<String> toUpperStrings(JsonArray arr) {
    List<String> out = new ArrayList<String>(arr.size());
    for (JsonElement e : arr) {
      if (e != null && !e.isJsonNull()) {
        out.add(e.getAsString().toUpperCase(Locale.ROOT));
      }
    }
    return out;
  }

  static String extractErrorCode(String msg) {
    if (msg == null || msg.trim().isEmpty()) {
      return "";
    }
    Matcher m = ERROR_CODE_PATTERN.matcher(msg);
    if (m.find()) {
      return m.group(1).toUpperCase(Locale.ROOT);
    }
    return "";
  }

  static String sanitizeError(String raw) {
    if (raw == null || raw.trim().isEmpty()) {
      return "";
    }
    String text = raw.trim();
    // Keep first meaningful line before stack trace
    text = text.split("(?i)[\\r\\n]+\\s*at\\s+[a-zA-Z0-9_$.]+\\(")[0];
    text = text.replaceFirst("^[\\w.$]+(?:Exception|Error):\\s*", "");
    text = text.replaceAll("[\\r\\n\\t]+", " ");
    text = JDBC_URL_PATTERN.matcher(text).replaceAll("<JDBC_URL>");
    text = IPV4_PATTERN.matcher(text).replaceAll("<IP>");
    text = SQL_STRING_LITERAL.matcher(text).replaceAll("'<STR>'");
    text = LONG_DIGITS.matcher(text).replaceAll("<NUM>");
    text = text.replaceAll("\\s{2,}", " ").trim();
    if (text.length() > 240) {
      text = text.substring(0, 240) + "...";
    }
    return text;
  }

  private static String sanitizeValidationMessage(String raw) {
    if (raw == null || raw.trim().isEmpty()) {
      return "参数校验失败";
    }
    String text = raw.trim().replaceAll("[\\r\\n\\t]+", " ");
    text = JDBC_URL_PATTERN.matcher(text).replaceAll("<JDBC_URL>");
    text = IPV4_PATTERN.matcher(text).replaceAll("<IP>");
    return text.length() > 240 ? text.substring(0, 240) + "..." : text;
  }

  static String classify(String msg, String status, String diff) {
    String u = msg == null ? "" : msg.toUpperCase(Locale.ROOT);
    if (!u.isEmpty()) {
      if (u.matches("(?s).*(FUNCTION|PROCEDURE|NO FUNCTION MATCHES).*")) {
        return "函数不兼容";
      }
      if (u.matches("(?s).*(ORA-00942|TABLE OR VIEW|RELATION\\s+\"?\\w+\"?\\s+DOES NOT EXIST|RELATION|SCHEMA|PERMISSION|PRIVILEGE|权限).*")) {
        return "表、Schema 或权限";
      }
      if (u.matches("(?s).*(ORA-00904|COLUMN|UNDEFINED_COLUMN|字段).*")) {
        return "字段或映射";
      }
      if (u.matches("(?s).*(ORA-018|DATE|TIMESTAMP|TO_DATE|INTERVAL|日期|时间).*")) {
        return "日期或时间参数";
      }
      if (u.matches("(?s).*(OPERATOR DOES NOT EXIST|ORA-01722|ORA-00932|TYPE|CAST|NUMERIC|类型).*")) {
        return "数据类型或隐式转换";
      }
      if (u.matches("(?s).*(SYNTAX|ORA-00933|ORA-00907|ORA-00936|语法).*")) {
        return "SQL 语法差异";
      }
      if (u.matches("(?s).*(缺少参数|MISSING|BIND|PARAMETER|参数).*")) {
        return "参数缺失或绑定错误";
      }
      if (u.contains("TIMEOUT") || u.contains("超时")) {
        return "执行超时";
      }
      if (u.matches("(?s).*(CONNECTION|SOCKET|CLOSED|REFUSED|连接).*")) {
        return "数据库连接异常";
      }
      return "SQL 执行异常";
    }
    if ("数据差异".equals(status) || (diff != null && !diff.isEmpty() && !"一致".equals(diff) && !"影响行数相同".equals(diff))) {
      return "数据或结构差异";
    }
    return diff == null ? "" : diff;
  }

  private JsonObject callTool(String k, JsonObject q) throws Exception {
    require(DEFAULT_TOOLS.containsKey(k), "工具不存在: " + k);
    String cid = s(q, "caseId");

    if ("list_services".equals(k)) {
      return handleListServices(q);
    }

    if ("scan_sql_changes".equals(k)) {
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
      return compactTaskSnapshot(snap, "用 manage_scan_task(taskId, action='status') 查询进度，完成后用 get_scan_results 获取摘要");
    }

    if ("manage_scan_task".equals(k)) {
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
      return compactTaskSnapshot(snap, hint);
    }

    if ("get_scan_results".equals(k)) {
      return handleGetScanResults(q);
    }

    if ("import_scan_cases".equals(k)) {
      return handleImportScanCases(q);
    }

    if ("export_test_report".equals(k)) {
      JsonArray ids = arr(q, "ids");
      require(ids.size() > 0, "请选择至少一条执行记录 ids");
      String fmt = s(q, "format").trim().toLowerCase(Locale.ROOT);
      require(ALLOWED_REPORT_FORMATS.contains(fmt), "format 仅支持 xlsx/html/pdf/json");
      byte[] data = reportService.generateReport(fmt, q);
      Path root = migrationProperties.getRootPath();
      Files.createDirectories(root);
      Path out = root.resolve("report-" + id() + "." + fmt);
      Files.write(out, data);
      FileSecurityUtil.restrictToOwner(out);
      return jo("file", out.getFileName().toString(), "format", fmt, "count", ids.size());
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

    require(!cid.isEmpty(), "缺少参数 caseId");
    JsonObject c = stateService.getItem("cases", cid).deepCopy();

    if ("get_table_metadata".equals(k)) {
      return handleGetTableMetadata(c, q);
    }

    if ("validate_test_parameters".equals(k)) {
      return handleValidateTestParameters(cid, c, q);
    }

    if ("update_test_cases".equals(k)) {
      return handleUpdateTestCases(cid, c, q);
    }

    if ("create_dml_task".equals(k)) {
      if (q.has("values") && q.get("values").isJsonObject()) {
        c.add("params", obj(q, "values"));
      }
      String sql = myBatisSqlRenderer.render(s(c, "oldScript"), obj(c, "params")).sql;
      require(!"SELECT".equals(SqlClassifier.kind(sql)), "仅用于增删改 SQL");
      JsonObject draft = prepareIdempotentDraft(c, "AI 草稿");
      draft.addProperty("status", "待网页确认写入");
      draft.addProperty("requested", true);
      draft.addProperty("pending", true);
      draft.remove("confirmWrite");
      draft.remove("confirmRisk");
      stateService.putCaseDirect(draft);
      return jo(
          "draftId",
          s(draft, "id"),
          "status",
          s(draft, "status"),
          "nextHint",
          "已登记 DML 写入申请，请通知用户在网页「SQL 测试」页面审核并手动执行。");
    }

    // sample_test_data
    JsonObject gen = sqlParameterSampler.generate(c, 1, null);
    JsonArray candidates = arr(gen, "candidates");
    JsonObject row = candidates.size() > 0 ? candidates.get(0).getAsJsonObject() : new JsonObject();
    return jo(
        "hit",
        b(row, "sampled"),
        "paramNames",
        arr(gen, "names"),
        "sampledKeys",
        new ArrayList<String>(obj(row, "params").keySet()),
        "note",
        s(row, "note"),
        "nextHint",
        b(row, "sampled")
            ? "采样命中，如需创建可执行草稿请调用 generate_test_parameters"
            : "采样未命中，请用 get_case_detail 结合本地 DTO/枚举推导参数后调 validate_test_parameters");
  }

  private JsonObject handleListServices(JsonObject q) {
    String keyword = s(q, "keyword").trim().toLowerCase(Locale.ROOT);
    int limit = clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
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
    int limit = clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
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
              safeSqlKind(s(c, "oldScript"), s(c, "newScript")),
              "tables",
              extractTables(s(c, "oldScript"), s(c, "newScript")),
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
      int limit = clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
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
    int limit = clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    List<JsonObject> list = stateService.listItems("cases");
    List<JsonObject> matched = new ArrayList<JsonObject>();
    for (int i = list.size() - 1; i >= 0; i--) {
      JsonObject x = list.get(i);
      if (!service.isEmpty() && !s(x, "service").toLowerCase(Locale.ROOT).contains(service.toLowerCase(Locale.ROOT))) {
        continue;
      }
      boolean isPending = b(x, "pending") || s(x, "status").startsWith("待");
      if (!"all".equals(scope) && !isPending) {
        continue;
      }
      if (!statusFilter.isEmpty() && !s(x, "status").toLowerCase(Locale.ROOT).contains(statusFilter)) {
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
              safeSqlKind(s(x, "oldScript"), s(x, "newScript")),
              "tables",
              extractTables(s(x, "oldScript"), s(x, "newScript")),
              "params",
              paramNames));
    }
    JsonObject page = paginate(matched, offset, limit);
    page.addProperty("nextHint", matched.isEmpty() ? "请检查服务简称或使用 scope=all"
        : "核对服务名，直接用 generate_test_parameters(caseId) 取参并验证");
    return page;
  }

  private JsonObject handleGetCaseDetail(String cid, JsonObject q) {
    JsonObject c = stateService.getItem("cases", cid);
    boolean includeSql = !q.has("includeSql") || b(q, "includeSql");
    int maxSqlChars = clamp(n(q, "maxSqlChars", 3000), 300, 8000);

    String oldScript = s(c, "oldScript");
    String newScript = s(c, "newScript");
    Set<String> paramNames = myBatisSqlRenderer.extractParamNames(oldScript + " " + newScript);
    List<String> tables = extractTables(oldScript, newScript);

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
    out.addProperty("kind", safeSqlKind(oldScript, newScript));
    out.add("tables", G_MCP.toJsonTree(tables));
    out.add("paramNames", G_MCP.toJsonTree(paramNames));
    out.add("configuredParamKeys", G_MCP.toJsonTree(new ArrayList<String>(obj(c, "params").keySet())));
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

    // Attach latest run summary for this case if present
    List<JsonObject> runs = stateService.listItems("runs");
    for (int i = runs.size() - 1; i >= 0; i--) {
      JsonObject run = runs.get(i);
      if (cid.equals(s(run, "caseId"))) {
        out.add("lastRun", compact(run, true));
        break;
      }
    }
    return out;
  }

  private JsonObject handleGetTableMetadata(JsonObject c, JsonObject q) throws Exception {
    String combinedSql = s(c, "oldScript") + "\n" + s(c, "newScript");
    List<String> requestedTables = new ArrayList<String>();
    if (q.has("tables") && q.get("tables").isJsonArray()) {
      for (JsonElement el : arr(q, "tables")) {
        if (el != null && !el.isJsonNull()) {
          String t = el.getAsString().trim();
          if (!t.isEmpty() && !requestedTables.contains(t)) {
            requestedTables.add(t);
          }
        }
      }
    }
    String singleTable = s(q, "table").trim();
    if (!singleTable.isEmpty() && !requestedTables.contains(singleTable)) {
      requestedTables.add(singleTable);
    }
    if (requestedTables.isEmpty()) {
      List<String> autoTables = extractTables(s(c, "oldScript"), s(c, "newScript"));
      for (int i = 0; i < autoTables.size() && i < MAX_META_TABLES; i++) {
        requestedTables.add(autoTables.get(i));
      }
    }
    require(!requestedTables.isEmpty(), "未指定表名且未能从 SQL 自动提取关联表");
    require(requestedTables.size() <= MAX_META_TABLES, "单次最多查询 " + MAX_META_TABLES + " 张关联表");

    for (String tbl : requestedTables) {
      require(SAFE_TABLE_PATTERN.matcher(tbl).matches(), "表名格式非法: " + tbl);
      String shortName = tbl.contains(".") ? tbl.substring(tbl.lastIndexOf('.') + 1) : tbl;
      boolean referenced =
          Pattern.compile(
                  "(?i)\\b(?:FROM|JOIN|UPDATE|INTO)\\s+(?:[a-zA-Z_][\\w$]*\\.)?"
                      + Pattern.quote(shortName)
                      + "\\b")
              .matcher(combinedSql)
              .find();
      require(referenced, "仅支持查询当前用例关联表: " + tbl);
    }

    String mode = s(q, "mode").trim().toLowerCase(Locale.ROOT);
    if (mode.isEmpty()) {
      mode = "diff";
    }
    require(
        "diff".equals(mode) || "referenced".equals(mode) || "full".equals(mode),
        "mode 仅支持 diff/referenced/full");

    Set<String> sqlTokens = extractUpperIdentifiers(combinedSql);
    JsonArray tableResults = new JsonArray();
    try (Connection srcCon = jdbcConnectionManager.connect(s(c, "source"));
        Connection tgtCon = jdbcConnectionManager.connect(s(c, "target"))) {
      for (String tbl : requestedTables) {
        TableMeta oraMeta = loadTableMeta(srcCon, tbl);
        TableMeta gauMeta = loadTableMeta(tgtCon, tbl);
        tableResults.add(formatTableMeta(tbl, oraMeta, gauMeta, mode, sqlTokens));
      }
    }

    if (requestedTables.size() == 1 && !q.has("tables")) {
      JsonObject single = tableResults.get(0).getAsJsonObject();
      single.addProperty("mode", mode);
      return single;
    }
    return jo("mode", mode, "tables", tableResults);
  }

  private TableMeta loadTableMeta(Connection con, String tableSpec) throws Exception {
    DatabaseMetaData md = con.getMetaData();
    String explicitSchema = null;
    String rawTable = tableSpec;
    int dot = tableSpec.lastIndexOf('.');
    if (dot > 0) {
      explicitSchema = tableSpec.substring(0, dot);
      rawTable = tableSpec.substring(dot + 1);
    }
    String defaultSchema = con.getSchema();
    String schemaToUse = (explicitSchema != null && !explicitSchema.isEmpty()) ? explicitSchema : defaultSchema;
    if (schemaToUse != null && !schemaToUse.isEmpty()) {
      schemaToUse =
          md.storesLowerCaseIdentifiers()
              ? schemaToUse.toLowerCase(Locale.ROOT)
              : schemaToUse.toUpperCase(Locale.ROOT);
    }
    String tablePattern =
        md.storesLowerCaseIdentifiers()
            ? rawTable.toLowerCase(Locale.ROOT)
            : rawTable.toUpperCase(Locale.ROOT);

    TableMeta meta = new TableMeta();
    try (ResultSet rs = md.getColumns(null, schemaToUse, tablePattern, null)) {
      while (rs.next() && meta.columns.size() < 200) {
        if (rawTable.equalsIgnoreCase(rs.getString("TABLE_NAME"))
            && (schemaToUse == null || schemaToUse.isEmpty()
                || schemaToUse.equalsIgnoreCase(rs.getString("TABLE_SCHEM")))) {
          String colName = rs.getString("COLUMN_NAME");
          String typeName = rs.getString("TYPE_NAME");
          int colSize = rs.getInt("COLUMN_SIZE");
          String remarks = rs.getString("REMARKS");
          meta.columns.put(
              colName.toUpperCase(Locale.ROOT),
              new ColMeta(colName, formatTypeWithSize(typeName, colSize), remarks));
        }
      }
    }
    // Fallback without schema filter if explicit schema had case mismatch and zero columns found
    if (meta.columns.isEmpty() && explicitSchema != null) {
      try (ResultSet rs = md.getColumns(null, null, tablePattern, null)) {
        while (rs.next() && meta.columns.size() < 200) {
          if (rawTable.equalsIgnoreCase(rs.getString("TABLE_NAME"))
              && explicitSchema.equalsIgnoreCase(rs.getString("TABLE_SCHEM"))) {
            String colName = rs.getString("COLUMN_NAME");
            String typeName = rs.getString("TYPE_NAME");
            int colSize = rs.getInt("COLUMN_SIZE");
            String remarks = rs.getString("REMARKS");
            meta.columns.put(
                colName.toUpperCase(Locale.ROOT),
                new ColMeta(colName, formatTypeWithSize(typeName, colSize), remarks));
          }
        }
      }
    }
    try (ResultSet rs = md.getPrimaryKeys(null, schemaToUse, tablePattern)) {
      while (rs.next()) {
        if (rawTable.equalsIgnoreCase(rs.getString("TABLE_NAME"))
            && (schemaToUse == null || schemaToUse.isEmpty()
                || schemaToUse.equalsIgnoreCase(rs.getString("TABLE_SCHEM")))) {
          meta.primaryKeys.add(rs.getString("COLUMN_NAME"));
        }
      }
    }
    return meta;
  }

  private JsonObject formatTableMeta(
      String table,
      TableMeta ora,
      TableMeta gau,
      String mode,
      Set<String> sqlTokens) {
    if ("full".equals(mode)) {
      return jo(
          "table",
          table,
          "source",
          jo("columns", toColJsonArray(ora.columns.values()), "primaryKey", ora.primaryKeys),
          "target",
          jo("columns", toColJsonArray(gau.columns.values()), "primaryKey", gau.primaryKeys));
    }

    if ("referenced".equals(mode)) {
      JsonArray matchedCols = new JsonArray();
      Set<String> allKeys = new LinkedHashSet<String>(ora.columns.keySet());
      allKeys.addAll(gau.columns.keySet());
      for (String k : allKeys) {
        if (!sqlTokens.contains(k)) {
          continue;
        }
        ColMeta oc = ora.columns.get(k);
        ColMeta gc = gau.columns.get(k);
        JsonObject row = new JsonObject();
        row.addProperty("name", oc != null ? oc.name : gc.name);
        if (oc != null) {
          row.addProperty("oracleType", oc.type);
        }
        if (gc != null) {
          row.addProperty("gaussType", gc.type);
        }
        String comment = (oc != null && !oc.comment.isEmpty()) ? oc.comment : (gc != null ? gc.comment : "");
        if (!comment.isEmpty()) {
          row.addProperty("comment", comment);
        }
        matchedCols.add(row);
      }
      return jo(
          "table",
          table,
          "oracleColCount",
          ora.columns.size(),
          "gaussColCount",
          gau.columns.size(),
          "oraclePk",
          ora.primaryKeys,
          "gaussPk",
          gau.primaryKeys,
          "referencedColumns",
          matchedCols);
    }

    // Default: "diff" mode — minimal tokens for 128k models
    JsonArray onlyInOracle = new JsonArray();
    JsonArray onlyInGauss = new JsonArray();
    JsonArray typeDiffs = new JsonArray();
    List<String> commonCompact = new ArrayList<String>();
    List<String> commonRefCompact = new ArrayList<String>();

    for (Map.Entry<String, ColMeta> e : ora.columns.entrySet()) {
      String k = e.getKey();
      ColMeta oc = e.getValue();
      ColMeta gc = gau.columns.get(k);
      if (gc == null) {
        onlyInOracle.add(oc.toJson());
      } else if (!oc.type.equalsIgnoreCase(gc.type)) {
        JsonObject diffObj =
            jo("name", oc.name, "oracleType", oc.type, "gaussType", gc.type);
        if (!oc.comment.isEmpty()) {
          diffObj.addProperty("comment", oc.comment);
        } else if (!gc.comment.isEmpty()) {
          diffObj.addProperty("comment", gc.comment);
        }
        typeDiffs.add(diffObj);
      } else {
        String compactStr = oc.name + ":" + oc.type;
        commonCompact.add(compactStr);
        if (sqlTokens.contains(k)) {
          commonRefCompact.add(compactStr);
        }
      }
    }
    for (Map.Entry<String, ColMeta> e : gau.columns.entrySet()) {
      if (!ora.columns.containsKey(e.getKey())) {
        onlyInGauss.add(e.getValue().toJson());
      }
    }

    JsonObject out =
        jo(
            "table",
            table,
            "oracleColCount",
            ora.columns.size(),
            "gaussColCount",
            gau.columns.size(),
            "oraclePk",
            ora.primaryKeys,
            "gaussPk",
            gau.primaryKeys,
            "primaryKeyDiff",
            !upperList(ora.primaryKeys).equals(upperList(gau.primaryKeys)),
            "onlyInOracle",
            onlyInOracle,
            "onlyInGauss",
            onlyInGauss,
            "typeDiffs",
            typeDiffs,
            "commonColCount",
            commonCompact.size());

    if (commonCompact.size() <= COMMON_COL_INLINE_LIMIT) {
      out.add("commonColumns", G_MCP.toJsonTree(commonCompact));
    } else {
      out.add("referencedCommonColumns", G_MCP.toJsonTree(commonRefCompact));
      out.addProperty("omittedCommonCols", commonCompact.size() - commonRefCompact.size());
      out.addProperty("note", "宽表已自动折叠未引用相同列；如需全量请传 mode='full'");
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
          extractErrorCode(raw),
          "sanitizedError",
          sanitizeError(raw),
          "category",
          classify(raw, "", ""),
          "nextHint",
          "验证执行失败，请根据 sanitizedError 核对参数名、类型或日期格式后重试");
    }

    boolean isValid = b(validRes, "valid");
    if (saveDraft) {
      synchronized (caseValidateLock) {
        JsonObject live = stateService.getItem("cases", cid);
        require(live.equals(c), "用例已变更，请重新获取详情");
        boolean updateInPlace =
            isDraftCase(live)
                || (obj(live, "params").equals(values)
                    && s(live, "oldScript").equals(s(c, "oldScript"))
                    && s(live, "newScript").equals(s(c, "newScript")));
        JsonObject saved;
        if (updateInPlace) {
          saved = live.deepCopy();
          saved.add("params", values.deepCopy());
        } else {
          saved = prepareIdempotentDraft(c, "AI 草稿");
          saved.add("params", values.deepCopy());
        }
        saved.addProperty("pending", !isValid);
        saved.addProperty("status", isValid ? "参数已就绪" : "待验证");
        saved.remove("confirmWrite");
        saved.remove("confirmRisk");
        stateService.putCaseDirect(saved);

        String draftId = s(saved, "id");
        validRes.addProperty("draftId", draftId);
        validRes.addProperty("status", s(saved, "status"));
        validRes.addProperty("readyToRun", isValid);
        validRes.addProperty(
            "nextHint",
            isValid
                ? "验证通过且草稿已就绪，可直接调用 run_select_tests(caseId='" + draftId + "') 执行双端比对"
                : "参数未在双库同时命中数据，请调整 values 后重试验证");
      }
    }
    return validRes;
  }

  private JsonObject handleUpdateTestCases(String cid, JsonObject c, JsonObject q) throws Exception {
    require(q.has("values") && q.get("values").isJsonObject(), "缺少参数对象 values");
    if (b(q, "validate")) {
      JsonObject copyQ = q.deepCopy();
      copyQ.addProperty("saveDraft", true);
      return handleValidateTestParameters(cid, c, copyQ);
    }
    JsonObject draft = prepareIdempotentDraft(c, "AI 草稿");
    draft.add("params", obj(q, "values").deepCopy());
    draft.addProperty("pending", true);
    draft.addProperty("status", "待验证");
    draft.remove("confirmWrite");
    draft.remove("confirmRisk");
    stateService.putCaseDirect(draft);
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
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(38);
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
                sanitizeError(e.getMessage() != null ? e.getMessage() : e.toString())));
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
      JsonObject result = jo("readyToRun", false, "attempts", trials.size(),
          "paramKeys", gen.get("names"), "note", sanitizeError(s(row, "note")),
          "nextHint", "用 get_case_detail 核对 Schema 和参数类型，再用 validate_test_parameters 提交值；不要重复采样");
      if (trials.size() > 0) {
        JsonObject last = trials.get(trials.size() - 1).getAsJsonObject();
        if (last.has("error")) {
          result.addProperty("sanitizedError", sanitizeError(s(last, "error")));
        } else {
          result.addProperty("oracle", b(last, "oracle"));
          result.addProperty("gauss", b(last, "gauss"));
        }
      }
      return result;
    }
    require(stateService.getItem("cases", cid).equals(c), "用例已变更，请重新获取详情");
    JsonObject draft = prepareIdempotentDraft(c, "MCP 采样");
    draft.add("params", obj(row, "params").deepCopy());
    draft.addProperty("pending", false);
    draft.addProperty("status", "参数已就绪");
    draft.remove("confirmWrite");
    draft.remove("confirmRisk");
    stateService.putCaseDirect(draft);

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
        "SELECT".equals(safeSqlKind(s(c, "oldScript"), s(c, "newScript")))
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
            jo("caseId", cid, "status", "跳过", "error", sanitizeValidationMessage(e.getMessage())));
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
                extractErrorCode(raw),
                "sanitizedError",
                sanitizeError(raw),
                "category",
                classify(raw, "执行失败", "")));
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
    require(!s(c, "oldScript").trim().isEmpty() && !s(c, "newScript").trim().isEmpty(),
        "缺少 SQL，请在网页保存两端脚本");
    String skip = sqlExecutionEngine.skipReason(c);
    require(skip.isEmpty() && !b(c, "pending"), "用例未就绪(" + (skip.isEmpty() ? "待验证" : skip) + ")，请先验证参数");
    for (String field : new String[] {"oldScript", "newScript"}) {
      String sql = myBatisSqlRenderer.render(s(c, field), obj(c, "params")).sql;
      require("SELECT".equals(SqlClassifier.kind(sql)), "MCP 仅可执行预存 SELECT 查询");
    }
    c.addProperty("confirmWrite", false);
    JsonObject fullRun = sqlExecutionEngine.execute(c);
    return compact(fullRun, true);
  }

  private JsonObject handleGetTestResults(JsonObject q) {
    String cid = s(q, "caseId").trim();
    String batchId = s(q, "batchId").trim();
    String statusFilter = s(q, "status").trim().toLowerCase(Locale.ROOT);
    int limit = clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    List<JsonObject> list = stateService.listItems("runs");
    List<JsonObject> matched = new ArrayList<JsonObject>();
    for (int i = list.size() - 1; i >= 0; i--) {
      JsonObject x = list.get(i);
      if (!cid.isEmpty() && !cid.equals(s(x, "caseId"))) {
        continue;
      }
      if (!batchId.isEmpty() && !batchId.equals(s(x, "batch"))) {
        continue;
      }
      if (!statusFilter.isEmpty() && !s(x, "status").toLowerCase(Locale.ROOT).contains(statusFilter)) {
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
    int limit = clamp(n(q, "limit", DEFAULT_PAGE_LIMIT), 1, MAX_PAGE_LIMIT);
    int offset = Math.max(0, n(q, "offset", 0));

    List<JsonObject> list = stateService.listItems("runs");
    List<JsonObject> failedRuns = new ArrayList<JsonObject>();
    Map<String, Integer> categoryCounts = new LinkedHashMap<String, Integer>();

    for (int i = list.size() - 1; i >= 0; i--) {
      JsonObject x = list.get(i);
      if (!cid.isEmpty() && !cid.equals(s(x, "caseId"))) {
        continue;
      }
      if (!service.isEmpty() && !s(x, "service").toLowerCase(Locale.ROOT).contains(service.toLowerCase(Locale.ROOT))) {
        continue;
      }
      if (!batchId.isEmpty() && !batchId.equals(s(x, "batch"))) {
        continue;
      }
      if (Arrays.asList("执行通过", "测试通过").contains(s(x, "status"))
          && Arrays.asList("", "一致", "影响行数相同").contains(s(x, "difference"))) {
        continue;
      }
      failedRuns.add(x);
      String rawErr = !s(x, "error").isEmpty() ? s(x, "error") : s(x, "brief");
      String cat = classify(rawErr, s(x, "status"), s(x, "difference"));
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
    page.add("summaryByCategory", G_MCP.toJsonTree(categoryCounts));
    return page;
  }

  private JsonObject paginateSliceRaw(
      List<JsonObject> rawMatched, int offset, int limit, boolean enrichStructuralDiff) {
    int total = rawMatched.size();
    int from = Math.min(offset, total);
    int to = Math.min(from + limit, total);
    JsonArray items = new JsonArray();
    for (int i = from; i < to; i++) {
      items.add(compact(rawMatched.get(i), enrichStructuralDiff));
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

  private JsonObject prepareIdempotentDraft(JsonObject sourceCase, String origin) {
    if (isDraftCase(sourceCase)) {
      JsonObject reused = sourceCase.deepCopy();
      reused.addProperty("origin", origin);
      return reused;
    }
    String baseId = s(sourceCase, "id");
    String oldSql = s(sourceCase, "oldScript");
    String newSql = s(sourceCase, "newScript");
    for (JsonObject existing : stateService.listItems("cases")) {
      if (baseId.equals(s(existing, "baseCaseId"))
          && isDraftCase(existing)
          && s(sourceCase, "source").equals(s(existing, "source"))
          && s(sourceCase, "target").equals(s(existing, "target"))
          && oldSql.equals(s(existing, "oldScript"))
          && newSql.equals(s(existing, "newScript"))) {
        JsonObject reused = existing.deepCopy();
        reused.addProperty("origin", origin);
        return reused;
      }
    }
    JsonObject created = sourceCase.deepCopy();
    created.addProperty("id", id());
    created.addProperty("baseCaseId", baseId);
    created.addProperty("origin", origin);
    return created;
  }

  private static boolean isDraftCase(JsonObject c) {
    String origin = s(c, "origin");
    return "AI 草稿".equals(origin) || "MCP 采样".equals(origin) || !s(c, "baseCaseId").isEmpty();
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

  private static List<String> extractTables(String oldSql, String newSql) {
    Set<String> seen = new LinkedHashSet<String>();
    for (String sql : new String[] {oldSql, newSql}) {
      if (sql == null || sql.isEmpty()) {
        continue;
      }
      String stripped = SqlClassifier.stripCommentsAndLiterals(sql);
      Matcher m = TABLE_REF_PATTERN.matcher(stripped);
      while (m.find()) {
        String tbl = m.group(1);
        if (tbl != null && !tbl.isEmpty()) {
          seen.add(tbl);
        }
      }
    }
    return new ArrayList<String>(seen);
  }

  private static Set<String> extractUpperIdentifiers(String sql) {
    Set<String> tokens = new LinkedHashSet<String>();
    if (sql == null || sql.isEmpty()) {
      return tokens;
    }
    Matcher m = Pattern.compile("\\b([a-zA-Z_][\\w$]*)\\b").matcher(sql);
    while (m.find()) {
      tokens.add(m.group(1).toUpperCase(Locale.ROOT));
    }
    return tokens;
  }

  private static String safeSqlKind(String oldSql, String newSql) {
    try {
      String sample = (oldSql != null && !oldSql.trim().isEmpty()) ? oldSql : newSql;
      if (sample == null || sample.trim().isEmpty()) {
        return "";
      }
      String cleaned = sample.replaceAll("<[^>]+>", " ");
      return SqlClassifier.kind(cleaned);
    } catch (Exception e) {
      return "";
    }
  }

  private static JsonObject compactTaskSnapshot(JsonObject snap, String nextHint) {
    JsonObject out =
        jo(
            "taskId",
            s(snap, "id"),
            "name",
            s(snap, "name"),
            "type",
            s(snap, "type"),
            "state",
            s(snap, "state"),
            "count",
            n(snap, "count", 0),
            "total",
            n(snap, "total", 0),
            "found",
            n(snap, "found", 0));
    if (!s(snap, "current").isEmpty()) {
      out.addProperty("current", s(snap, "current"));
    }
    if (!s(snap, "error").isEmpty()) {
      out.addProperty("error", sanitizeError(s(snap, "error")));
    }
    if (nextHint != null && !nextHint.isEmpty()) {
      out.addProperty("nextHint", nextHint);
    }
    return out;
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

  // ---- Token Budget Guard for 128k Context Models ----

  private static BudgetOutcome enforceBudget(JsonObject payload, int maxChars) {
    String serialized = G_MCP.toJson(payload);
    if (serialized.length() <= maxChars) {
      return new BudgetOutcome(serialized, false);
    }

    JsonObject working = payload.deepCopy();
    int omitted = 0;
    String[] trimmableArrays =
        new String[] {"items", "results", "tables", "columns", "commonColumns", "referencedColumns"};

    // 1. Trim largest array tails progressively while preserving valid JSON structure
    boolean shrunk = true;
    while (G_MCP.toJson(working).length() > maxChars - 180 && shrunk) {
      shrunk = false;
      for (String key : trimmableArrays) {
        if (working.has(key) && working.get(key).isJsonArray()) {
          JsonArray a = working.getAsJsonArray(key);
          if (a.size() > 1) {
            int removeCount = Math.max(1, a.size() / 4);
            for (int i = 0; i < removeCount && a.size() > 1; i++) {
              a.remove(a.size() - 1);
              omitted++;
            }
            shrunk = true;
            break;
          }
        }
      }
    }

    // 2. Truncate long string fields if still over budget
    if (G_MCP.toJson(working).length() > maxChars - 180) {
      for (String key : new String[] {"oldScript", "newScript", "sanitizedError"}) {
        if (working.has(key) && working.get(key).isJsonPrimitive()) {
          String v = working.get(key).getAsString();
          if (v.length() > 600) {
            working.addProperty(key, v.substring(0, 600) + "...(truncated)");
          }
        }
      }
    }

    working.addProperty("truncated", true);
    if (omitted > 0) {
      working.addProperty("omittedItems", omitted);
    }
    working.addProperty("budgetChars", maxChars);
    working.addProperty(
        "nextHint", "响应已按 128k 上下文预算裁剪，请减小 limit、增加过滤条件或翻页查询");

    String finalJson = G_MCP.toJson(working);
    if (finalJson.length() <= maxChars) {
      return new BudgetOutcome(finalJson, true);
    }

    // 3. Hard ceiling fallback — guaranteed never to exceed maxChars
    int previewLen = Math.max(200, maxChars - 220);
    String preview = finalJson.substring(0, Math.min(previewLen, finalJson.length()));
    JsonObject fallback =
        jo(
            "truncated",
            true,
            "budgetChars",
            maxChars,
            "preview",
            preview,
            "nextHint",
            "单条对象超出 128k 响应预算，请缩小查询范围或调大 maxResponseChars");
    return new BudgetOutcome(G_MCP.toJson(fallback), true);
  }

  private static JsonObject stripEmptyObject(JsonObject obj) {
    if (obj == null) {
      return new JsonObject();
    }
    JsonObject cleaned = new JsonObject();
    for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
      JsonElement val = e.getValue();
      if (val == null || val.isJsonNull()) {
        continue;
      }
      if (val.isJsonPrimitive() && val.getAsJsonPrimitive().isString() && val.getAsString().isEmpty()) {
        continue;
      }
      if (val.isJsonObject()) {
        JsonObject sub = stripEmptyObject(val.getAsJsonObject());
        if (sub.size() > 0) {
          cleaned.add(e.getKey(), sub);
        }
      } else if (val.isJsonArray()) {
        JsonArray arrOut = new JsonArray();
        for (JsonElement item : val.getAsJsonArray()) {
          if (item == null || item.isJsonNull()) {
            continue;
          }
          if (item.isJsonObject()) {
            arrOut.add(stripEmptyObject(item.getAsJsonObject()));
          } else {
            arrOut.add(item);
          }
        }
        cleaned.add(e.getKey(), arrOut);
      } else {
        cleaned.add(e.getKey(), val);
      }
    }
    return cleaned;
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
    return new java.util.AbstractMap.SimpleImmutableEntry<String, JsonObject>(
        name, jo("type", type, "description", desc));
  }

  private static Map.Entry<String, JsonObject> propBool(String name, String desc) {
    return new java.util.AbstractMap.SimpleImmutableEntry<String, JsonObject>(
        name, jo("type", "boolean", "description", desc));
  }

  private static Map.Entry<String, JsonObject> propInt(
      String name, String desc, int defaultVal, int maxVal) {
    return new java.util.AbstractMap.SimpleImmutableEntry<String, JsonObject>(
        name, jo("type", "integer", "description", desc, "default", defaultVal, "minimum", 0, "maximum", maxVal));
  }

  private static Map.Entry<String, JsonObject> propEnum(
      String name, String desc, List<String> values) {
    return new java.util.AbstractMap.SimpleImmutableEntry<String, JsonObject>(
        name, jo("type", "string", "description", desc, "enum", values));
  }

  private static Map.Entry<String, JsonObject> propStrArray(String name, String desc) {
    return new java.util.AbstractMap.SimpleImmutableEntry<String, JsonObject>(
        name, jo("type", "array", "description", desc, "items", jo("type", "string")));
  }

  private static Map.Entry<String, JsonObject> propObj(String name, String desc) {
    return new java.util.AbstractMap.SimpleImmutableEntry<String, JsonObject>(
        name, jo("type", "object", "description", desc));
  }

  private static JsonObject jsonRpcError(JsonElement idEl, int code, String message) {
    JsonObject resp = new JsonObject();
    resp.addProperty("jsonrpc", "2.0");
    if (idEl != null) {
      resp.add("id", idEl);
    } else {
      resp.add("id", com.google.gson.JsonNull.INSTANCE);
    }
    resp.add("error", jo("code", code, "message", message));
    return resp;
  }

  private static ResponseEntity<byte[]> jsonRpcResponse(JsonObject payload, String protocolVersion) {
    ResponseEntity.BodyBuilder builder =
        ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "application/json;charset=utf-8");
    if (protocolVersion != null && !protocolVersion.isEmpty()) {
      builder.header("MCP-Protocol-Version", protocolVersion);
    }
    String json =
        payload.has("error")
            ? com.dbmigration.tester.util.JsonUtil.G_COMPACT.toJson(payload)
            : G_MCP.toJson(payload);
    return builder.body(utf(json));
  }

  private static ResponseEntity<byte[]> textResponse(HttpStatus status, String text) {
    return ResponseEntity.status(status)
        .header(HttpHeaders.CONTENT_TYPE, "text/plain;charset=utf-8")
        .body(utf(text));
  }

  private static int clamp(int value, int min, int max) {
    return Math.max(min, Math.min(max, value));
  }

  private static String formatTypeWithSize(String typeName, int size) {
    String t = typeName == null ? "" : typeName.trim();
    if (size > 0
        && size < 65535
        && t.toUpperCase(Locale.ROOT).matches(".*(CHAR|VARCHAR|NUMBER|NUMERIC|DECIMAL).*")) {
      return t + "(" + size + ")";
    }
    return t;
  }

  private static List<String> upperList(List<String> in) {
    List<String> out = new ArrayList<String>(in.size());
    for (String x : in) {
      out.add(x == null ? "" : x.toUpperCase(Locale.ROOT));
    }
    return out;
  }

  private static JsonArray toColJsonArray(Iterable<ColMeta> cols) {
    JsonArray arr = new JsonArray();
    for (ColMeta cm : cols) {
      arr.add(cm.toJson());
    }
    return arr;
  }

  private static final class BudgetOutcome {
    final String serializedJson;
    final boolean truncated;

    BudgetOutcome(String serializedJson, boolean truncated) {
      this.serializedJson = serializedJson;
      this.truncated = truncated;
    }
  }

  private static final class TableMeta {
    final Map<String, ColMeta> columns = new LinkedHashMap<String, ColMeta>();
    final List<String> primaryKeys = new ArrayList<String>();
  }

  private static final class ColMeta {
    final String name;
    final String type;
    final String comment;

    ColMeta(String name, String type, String comment) {
      this.name = name == null ? "" : name;
      this.type = type == null ? "" : type;
      this.comment = comment == null ? "" : comment.trim();
    }

    JsonObject toJson() {
      JsonObject o = new JsonObject();
      o.addProperty("name", name);
      o.addProperty("type", type);
      if (!comment.isEmpty()) {
        o.addProperty("comment", comment);
      }
      return o;
    }
  }
}
