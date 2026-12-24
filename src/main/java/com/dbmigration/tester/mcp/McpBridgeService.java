package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.G;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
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
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import javax.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

@Service
public class McpBridgeService {

  private static final String DEFAULT_GUIDE =
      "结合本地 Mapper、DTO、业务枚举和日期格式分析。未经两端验证的参数保留为草稿。不得自动改代码或确认写入。";
  private static final List<String> SUPPORTED_PROTOCOL_VERSIONS =
      Arrays.asList("2025-03-26", "2025-06-18", "2025-11-25");
  private static final List<String> OPTIONAL_ARG_TOOLS =
      Arrays.asList("get_pending_cases", "get_test_results", "analyze_failed_cases");
  private static final Map<String, String> DEFAULT_TOOLS = new LinkedHashMap<String, String>();

  static {
    DEFAULT_TOOLS.put("scan_sql_changes", "按网页已有服务名 service 和 before、after 提交哈希发起快速扫描，三项必填。");
    DEFAULT_TOOLS.put("manage_scan_task", "传 taskId 和 action=status/stop/resume 查询、取消或续扫。");
    DEFAULT_TOOLS.put("get_pending_cases", "查询待 AI 补参用例，或传 scope=all 列出用例标识与状态；可按 service 过滤。");
    DEFAULT_TOOLS.put("get_table_metadata", "按 caseId 和关联表 table 获取两端字段、类型、注释和主键。");
    DEFAULT_TOOLS.put("sample_test_data", "按 caseId 对已保存的查询用例做只读采样，返回候选草稿摘要。");
    DEFAULT_TOOLS.put(
        "generate_test_parameters", "传 caseId 为已保存用例生成并验证参数，写入独立草稿。失败时查看本地 DTO、枚举和调用代码。");
    DEFAULT_TOOLS.put("validate_test_parameters", "传 caseId 和 values 验证两库查询或 DML 的目标条件，不写入业务表。");
    DEFAULT_TOOLS.put("update_test_cases", "传 caseId 和 values 复制为参数草稿；不修改 SQL，验证后可复测。");
    DEFAULT_TOOLS.put("run_select_tests", "按 caseId 执行平台已保存的 SELECT，返回两端结果摘要。");
    DEFAULT_TOOLS.put("create_dml_task", "按 caseId 登记增删改申请，需用户在网页审核并手动执行。");
    DEFAULT_TOOLS.put("get_test_results", "返回 caseId 或最近批次的脱敏摘要。");
    DEFAULT_TOOLS.put("analyze_failed_cases", "获取异常与差异分类；结合本地项目分析原因，用户确认后才可修改项目。");
    DEFAULT_TOOLS.put("export_test_report", "按 ids 选定执行记录，format 为 xlsx、html、pdf 或 json，报告仅保存到本机。");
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
  private final Object caseValidateLock = new Object();
  private JsonObject config;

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
      if (q != null) {
        if (q.has("enabled")) {
          config.addProperty("enabled", b(q, "enabled"));
        }
        if (q.has("guide")) {
          config.addProperty("guide", s(q, "guide"));
        }
        if (b(q, "rotate")) {
          config.addProperty("token", id() + id());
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
        }
        if (b(q, "reset")) {
          config.add("rules", G.toJsonTree(DEFAULT_TOOLS));
        }
        if (q.size() > 0) {
          persistConfig();
        }
      }
      return config.deepCopy();
    }
  }

  public ResponseEntity<byte[]> handleMcp(HttpServletRequest req, String body) throws Exception {
    if (!isLoopbackRequest(req) || req.getHeader("Origin") != null) {
      return textResponse(HttpStatus.FORBIDDEN, "Local MCP only");
    }
    JsonObject cfg = getOrUpdateSettings(new JsonObject());
    if (!b(cfg, "enabled")) {
      return textResponse(HttpStatus.NOT_FOUND, "Disabled");
    }
    String auth = req.getHeader("Authorization");
    String expected = "Bearer " + s(cfg, "token");
    if (auth == null || !CryptoService.constantTimeEquals(expected, auth)) {
      return textResponse(HttpStatus.UNAUTHORIZED, "Unauthorized");
    }
    if (!"POST".equalsIgnoreCase(req.getMethod())) {
      return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
          .header(HttpHeaders.CONTENT_TYPE, "text/plain;charset=utf-8")
          .body(new byte[0]);
    }

    JsonObject rpc = parse(body);
    String method = s(rpc, "method");
    if (!rpc.has("id")) {
      return ResponseEntity.status(HttpStatus.ACCEPTED).build();
    }

    JsonObject response = jo("jsonrpc", "2.0", "id", rpc.get("id"));
    JsonObject args = obj(rpc, "params");
    JsonObject result = null;

    if ("initialize".equals(method)) {
      String version = s(args, "protocolVersion");
      if (!SUPPORTED_PROTOCOL_VERSIONS.contains(version)) {
        version = "2025-11-25";
      }
      result =
          jo(
              "protocolVersion",
              version,
              "serverInfo",
              jo("name", "migration-tester", "version", migrationProperties.getVersion()),
              "capabilities",
              jo("tools", jo("listChanged", false)),
              "instructions",
              s(cfg, "guide"));
    } else if ("ping".equals(method)) {
      result = jo();
    } else if ("tools/list".equals(method)) {
      result = catalog(cfg);
    } else if ("tools/call".equals(method)) {
      String k = s(args, "name");
      boolean failed = false;
      JsonObject content;
      try {
        content = callTool(k, obj(args, "arguments"));
      } catch (Exception e) {
        failed = true;
        content = jo("error", classify(e.toString()), "kind", e.getClass().getSimpleName());
      }
      recordAudit(k, !failed);
      result =
          jo(
              "content",
              Collections.singletonList(jo("type", "text", "text", G.toJson(content))),
              "isError",
              failed);
    } else {
      response.add("error", jo("code", -32601, "message", "Method not found"));
    }

    if (result != null) {
      response.add("result", result);
    }
    return ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_TYPE, "application/json;charset=utf-8")
        .body(utf(G.toJson(response)));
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
              new JsonArray());
      persistConfig();
      return;
    }

    String token;
    if (entity.getEncryptedToken() != null && !entity.getEncryptedToken().isEmpty()) {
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
        if (storedRules.has(k)) {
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
            audit);

    if (entity.getEncryptedToken() == null || entity.getEncryptedToken().isEmpty()) {
      persistConfig();
    }
  }

  private void persistConfig() {
    String encryptedToken = cryptoService.encrypt(s(config, "token"));
    McpConfigEntity entity =
        new McpConfigEntity(
            1,
            b(config, "enabled"),
            encryptedToken,
            s(config, "guide"),
            G.toJson(obj(config, "rules")),
            G.toJson(arr(config, "audit")));
    if (mcpConfigMapper.update(entity) == 0) {
      mcpConfigMapper.insert(entity);
    }
  }

  private void recordAudit(String tool, boolean ok) {
    synchronized (configLock) {
      ensureConfigLoaded();
      JsonArray log = arr(config, "audit");
      if (!config.has("audit") || !config.get("audit").isJsonArray()) {
        config.add("audit", log);
      }
      log.add(jo("time", now(), "tool", tool, "ok", ok));
      while (log.size() > 100) {
        log.remove(0);
      }
      persistConfig();
    }
  }

  private JsonObject catalog(JsonObject cfg) {
    JsonArray list = new JsonArray();
    for (String k : DEFAULT_TOOLS.keySet()) {
      JsonObject props = new JsonObject();
      String names =
          "scan_sql_changes".equals(k)
              ? "service before after"
              : "manage_scan_task".equals(k)
                  ? "taskId action"
                  : "get_pending_cases".equals(k)
                      ? "service scope"
                      : "get_table_metadata".equals(k)
                          ? "caseId table"
                          : "export_test_report".equals(k)
                              ? "ids format"
                              : ("validate_test_parameters".equals(k)
                                      || "update_test_cases".equals(k))
                                  ? "caseId values"
                                  : "caseId";
      for (String field : names.split(" ")) {
        props.add(
            field,
            "ids".equals(field)
                ? jo("type", "array", "items", jo("type", "string"))
                : jo("type", "values".equals(field) ? "object" : "string"));
      }
      JsonArray req = new JsonArray();
      if (!OPTIONAL_ARG_TOOLS.contains(k)) {
        for (String name : names.split(" ")) {
          req.add(name);
        }
      }
      list.add(
          jo(
              "name",
              k,
              "description",
              s(obj(cfg, "rules"), k),
              "inputSchema",
              jo(
                  "type",
                  "object",
                  "properties",
                  props,
                  "required",
                  req,
                  "additionalProperties",
                  false)));
    }
    return jo("tools", list);
  }

  private JsonObject compact(JsonObject r) {
    JsonObject x = SqlExecutionEngine.summary(r);
    x.remove("brief");
    x.addProperty("id", s(r, "id"));
    x.addProperty(
        "category",
        !s(r, "error").isEmpty()
            ? classify(s(r, "error"))
            : !s(r, "brief").isEmpty() ? classify(s(r, "brief")) : s(r, "difference"));
    return x;
  }

  private String classify(String msg) {
    String u = msg == null ? "" : msg.toUpperCase(Locale.ROOT);
    if (u.matches("(?s).*(ORA-00904|COLUMN|字段).*")) {
      return "字段或映射";
    }
    if (u.matches("(?s).*(ORA-00942|TABLE|RELATION).*")) {
      return "表、Schema 或权限";
    }
    if (u.matches("(?s).*(ORA-018|DATE|TIMESTAMP).*")) {
      return "日期或时间参数";
    }
    if (u.contains("TIMEOUT")) {
      return "超时";
    }
    return "请在网页查看详细错误";
  }

  private JsonObject callTool(String k, JsonObject q) throws Exception {
    require(DEFAULT_TOOLS.containsKey(k), "工具不存在");
    String cid = s(q, "caseId");

    if ("scan_sql_changes".equals(k)) {
      List<JsonObject> matches = new ArrayList<JsonObject>();
      for (JsonObject repo : stateService.listItems("repos")) {
        if (s(repo, "name").equals(s(q, "service"))) {
          matches.add(repo);
        }
      }
      require(matches.size() == 1, "服务不存在或重名，请在网页确认");
      return taskService.startTask(
          "扫描",
          jo(
              "repos",
              Collections.singletonList(
                  jo(
                      "id",
                      s(matches.get(0), "id"),
                      "before",
                      s(q, "before"),
                      "after",
                      s(q, "after")))));
    }

    if ("manage_scan_task".equals(k)) {
      String taskId = s(q, "taskId");
      JsonObject snap = obj(taskService.getLogs(taskId), "task");
      require("扫描".equals(s(snap, "type")), "仅管理扫描任务");
      String act = s(q, "action");
      if ("resume".equals(act)) {
        return taskService.resumeTask(taskId);
      }
      if ("stop".equals(act)) {
        return taskService.stopTask(taskId);
      }
      return snap;
    }

    if ("export_test_report".equals(k)) {
      require(arr(q, "ids").size() > 0, "请选择记录");
      String fmt = s(q, "format");
      byte[] data = reportService.generateReport(fmt, q);
      Path root = migrationProperties.getRootPath();
      Files.createDirectories(root);
      Path out = root.resolve("report-" + id() + "." + fmt);
      Files.write(out, data);
      FileSecurityUtil.restrictToOwner(out);
      return jo("file", out.getFileName().toString());
    }

    if ("get_pending_cases".equals(k)
        || "get_test_results".equals(k)
        || "analyze_failed_cases".equals(k)) {
      JsonArray rows = new JsonArray();
      boolean pending = "get_pending_cases".equals(k);
      List<JsonObject> list = stateService.listItems(pending ? "cases" : "runs");
      for (int i = list.size() - 1; i >= 0 && rows.size() < 100; i--) {
        JsonObject x = list.get(i);
        if (pending) {
          if (!s(q, "service").isEmpty() && !s(q, "service").equals(s(x, "service"))) {
            continue;
          }
          if (b(x, "pending")
              || "all".equals(s(q, "scope"))
              || s(x, "status").startsWith("待")) {
            rows.add(
                jo(
                    "caseId",
                    s(x, "id"),
                    "name",
                    s(x, "name"),
                    "service",
                    s(x, "service"),
                    "status",
                    s(x, "status"),
                    "params",
                    myBatisSqlRenderer.extractParamNames(s(x, "oldScript"))));
          }
        } else if (cid.isEmpty() || s(x, "caseId").equals(cid)) {
          if ("analyze_failed_cases".equals(k)
              && Arrays.asList("执行通过", "测试通过").contains(s(x, "status"))
              && Arrays.asList("", "一致", "影响行数相同").contains(s(x, "difference"))) {
            continue;
          }
          rows.add(compact(x));
        }
      }
      return jo("items", rows);
    }

    JsonObject c = stateService.getItem("cases", cid).deepCopy();

    if ("get_table_metadata".equals(k)) {
      String table = s(q, "table");
      require(
          table.matches("[a-zA-Z_][\\w$]*")
              && Pattern.compile(
                      "(?i)\\b(?:FROM|JOIN|UPDATE|INTO)\\s+(?:\\w+\\.)?"
                          + Pattern.quote(table)
                          + "\\b")
                  .matcher(s(c, "oldScript"))
                  .find(),
          "仅支持用例关联表");
      JsonObject ans = new JsonObject();
      for (String side : new String[] {"source", "target"}) {
        try (Connection con = jdbcConnectionManager.connect(s(c, side))) {
          DatabaseMetaData md = con.getMetaData();
          JsonArray cols = new JsonArray();
          JsonArray pk = new JsonArray();
          String name =
              md.storesLowerCaseIdentifiers()
                  ? table.toLowerCase(Locale.ROOT)
                  : table.toUpperCase(Locale.ROOT);
          String schema = con.getSchema();
          require(schema != null && !schema.isEmpty(), "无法识别当前 Schema");
          try (ResultSet rs = md.getColumns(null, schema, name, null)) {
            while (rs.next() && cols.size() < 200) {
              if (name.equalsIgnoreCase(rs.getString("TABLE_NAME"))) {
                cols.add(
                    jo(
                        "name",
                        rs.getString("COLUMN_NAME"),
                        "type",
                        rs.getString("TYPE_NAME"),
                        "comment",
                        rs.getString("REMARKS")));
              }
            }
          }
          try (ResultSet rs = md.getPrimaryKeys(null, schema, name)) {
            while (rs.next()) {
              pk.add(rs.getString("COLUMN_NAME"));
            }
          }
          ans.add(side, jo("columns", cols, "primaryKey", pk));
        }
      }
      return ans;
    }

    if ("update_test_cases".equals(k) || "validate_test_parameters".equals(k)) {
      require(q.has("values") && q.get("values").isJsonObject(), "缺少参数");
      c.add("params", obj(q, "values"));
      c.addProperty("origin", "AI 草稿");
      c.addProperty("pending", true);
      c.addProperty("status", "待验证");
      if ("validate_test_parameters".equals(k)) {
        try (Connection a = jdbcConnectionManager.connect(s(c, "source"));
            Connection z = jdbcConnectionManager.connect(s(c, "target"))) {
          a.setReadOnly(true);
          z.setReadOnly(true);
          a.setAutoCommit(false);
          z.setAutoCommit(false);
          JsonObject valid = sqlParameterSampler.validate(a, z, c, obj(c, "params"));
          if (b(valid, "valid")) {
            synchronized (caseValidateLock) {
              JsonObject live = stateService.getItem("cases", cid);
              if (obj(live, "params").equals(obj(q, "values"))
                  && s(live, "oldScript").equals(s(c, "oldScript"))
                  && s(live, "newScript").equals(s(c, "newScript"))) {
                live.addProperty("pending", false);
                live.addProperty("status", "参数已就绪");
                stateService.putCaseDirect(live);
              }
            }
          }
          return valid;
        }
      }
    } else if ("run_select_tests".equals(k)) {
      require(sqlExecutionEngine.skipReason(c).isEmpty() && !b(c, "pending"), "请先验证参数");
      for (String field : new String[] {"oldScript", "newScript"}) {
        String sql = myBatisSqlRenderer.render(s(c, field), obj(c, "params")).sql;
        require("SELECT".equals(SqlClassifier.kind(sql)), "MCP 仅可执行预存查询");
      }
      c.addProperty("confirmWrite", false);
      return compact(sqlExecutionEngine.execute(c));
    } else if ("create_dml_task".equals(k)) {
      String sql = myBatisSqlRenderer.render(s(c, "oldScript"), obj(c, "params")).sql;
      require(!"SELECT".equals(SqlClassifier.kind(sql)), "仅用于增删改");
      c.addProperty("status", "待网页确认写入");
      c.addProperty("requested", true);
      c.addProperty("pending", true);
    } else {
      JsonObject gen = sqlParameterSampler.generate(c, 1, null);
      JsonObject row = arr(gen, "candidates").get(0).getAsJsonObject();
      if ("sample_test_data".equals(k)) {
        return jo(
            "hit",
            b(row, "sampled"),
            "parameters",
            obj(row, "params").keySet(),
            "note",
            "实际值留在网页。用 generate_test_parameters 创建草稿。");
      }
      c.add("params", obj(row, "params"));
      c.addProperty("origin", "MCP 采样");
      c.addProperty("pending", !b(row, "sampled"));
      c.addProperty("status", b(row, "sampled") ? "参数已就绪" : "待 AI / 人工补充");
    }

    c.addProperty("id", id());
    c.remove("confirmWrite");
    c.remove("confirmRisk");
    stateService.putCaseDirect(c);
    return jo("draftId", s(c, "id"), "status", s(c, "status"));
  }

  private static boolean isLoopbackRequest(HttpServletRequest req) {
    if (req == null) {
      return false;
    }
    String remote = req.getRemoteAddr();
    if (remote == null || remote.trim().isEmpty()) {
      return false;
    }
    try {
      return InetAddress.getByName(remote.trim()).isLoopbackAddress();
    } catch (Exception e) {
      return false;
    }
  }

  private static ResponseEntity<byte[]> textResponse(HttpStatus status, String text) {
    return ResponseEntity.status(status)
        .header(HttpHeaders.CONTENT_TYPE, "text/plain;charset=utf-8")
        .body(utf(text));
  }
}
