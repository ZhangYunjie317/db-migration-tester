import com.github.javaparser.*;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.google.gson.*;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import java.util.zip.*;
import javax.crypto.*;
import javax.crypto.spec.*;
import javax.xml.parsers.*;
import javax.xml.transform.*;
import org.apache.ibatis.mapping.*;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.revwalk.*;
import org.eclipse.jgit.treewalk.*;
import org.w3c.dom.*;

class Bridge extends App {

  static final Path conf = ROOT.resolve("mcp.json");
  static final Map<String, String> tools = new LinkedHashMap<>();

  static {
    tools.put("scan_sql_changes", "按网页已有服务名 service 和 before、after 提交哈希发起快速扫描，三项必填。");
    tools.put("manage_scan_task", "传 taskId 和 action=status/stop/resume 查询、取消或续扫。");
    tools.put("get_pending_cases", "查询待 AI 补参用例，或传 scope=all 列出用例标识与状态；可按 service 过滤。");
    tools.put("get_table_metadata", "按 caseId 和关联表 table 获取两端字段、类型、注释和主键。");
    tools.put("sample_test_data", "按 caseId 对已保存的查询用例做只读采样，返回候选草稿摘要。");
    tools.put("generate_test_parameters", "传 caseId 为已保存用例生成并验证参数，写入独立草稿。失败时查看本地 DTO、枚举和调用代码。");
    tools.put("validate_test_parameters", "传 caseId 和 values 验证两库查询或 DML 的目标条件，不写入业务表。");
    tools.put("update_test_cases", "传 caseId 和 values 复制为参数草稿；不修改 SQL，验证后可复测。");
    tools.put("run_select_tests", "按 caseId 执行平台已保存的 SELECT，返回两端结果摘要。");
    tools.put("create_dml_task", "按 caseId 登记增删改申请，需用户在网页审核并手动执行。");
    tools.put("get_test_results", "返回 caseId 或最近批次的脱敏摘要。");
    tools.put("analyze_failed_cases", "获取异常与差异分类；结合本地项目分析原因，用户确认后才可修改项目。");
    tools.put("export_test_report", "按 ids 选定执行记录，format 为 xlsx、html、pdf 或 json，报告仅保存到本机。");
  }

  static JsonObject config;

  static synchronized JsonObject settings(JsonObject q) throws Exception {
    if (config == null)
      config =
          Files.exists(conf)
              ? parse(new String(Files.readAllBytes(conf), StandardCharsets.UTF_8))
              : jo(
                  "enabled",
                  false,
                  "token",
                  id() + id(),
                  "rules",
                  tools,
                  "guide",
                  "结合本地 Mapper、DTO、业务枚举和日期格式分析。未经两端验证的参数保留为草稿。不得自动改代码或确认写入。",
                  "audit",
                  new JsonArray());
    if (q.has("enabled")) config.addProperty("enabled", b(q, "enabled"));
    if (q.has("guide")) config.addProperty("guide", s(q, "guide"));
    if (b(q, "rotate")) config.addProperty("token", id() + id());
    if (q.has("rules"))
      for (String k : tools.keySet())
        if (obj(q, "rules").has(k)) obj(config, "rules").addProperty(k, s(obj(q, "rules"), k));
    if (b(q, "reset")) config.add("rules", G.toJsonTree(tools));
    if (q.size() > 0 || !Files.exists(conf)) Tasks.atomic(conf, config);
    return config.deepCopy();
  }

  static JsonObject catalog(JsonObject cfg) {
    JsonArray list = new JsonArray();
    for (String k : tools.keySet()) {
      JsonObject props = new JsonObject();
      String names =
          k.equals("scan_sql_changes")
              ? "service before after"
              : k.equals("manage_scan_task")
                  ? "taskId action"
                  : k.equals("get_pending_cases")
                      ? "service scope"
                      : k.equals("get_table_metadata")
                          ? "caseId table"
                          : k.equals("export_test_report")
                              ? "ids format"
                              : k.equals("validate_test_parameters")
                                      || k.equals("update_test_cases")
                                  ? "caseId values"
                                  : "caseId";
      for (String field : names.split(" "))
        props.add(
            field,
            field.equals("ids")
                ? jo("type", "array", "items", jo("type", "string"))
                : jo("type", field.equals("values") ? "object" : "string"));
      JsonArray req = new JsonArray();
      if (!Arrays.asList("get_pending_cases", "get_test_results", "analyze_failed_cases")
          .contains(k)) for (String name : names.split(" ")) req.add(name);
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

  static JsonObject compact(JsonObject r) {
    JsonObject x = Engine.summary(r);
    x.remove("brief");
    x.addProperty("id", s(r, "id"));
    x.addProperty(
        "category",
        !s(r, "error").isEmpty()
            ? classify(s(r, "error"))
            : !s(r, "brief").isEmpty() ? classify(s(r, "brief")) : s(r, "difference"));
    return x;
  }

  static String classify(String msg) {
    String u = msg.toUpperCase(Locale.ROOT);
    if (u.matches("(?s).*(ORA-00904|COLUMN|字段).*")) return "字段或映射";
    if (u.matches("(?s).*(ORA-00942|TABLE|RELATION).*")) return "表、Schema 或权限";
    if (u.matches("(?s).*(ORA-018|DATE|TIMESTAMP).*")) return "日期或时间参数";
    if (u.contains("TIMEOUT")) return "超时";
    return "请在网页查看详细错误";
  }

  static JsonObject call(String k, JsonObject q) throws Exception {
    require(tools.containsKey(k), "工具不存在");
    String cid = s(q, "caseId");
    if (k.equals("scan_sql_changes")) {
      List<JsonObject> matches = new ArrayList<>();
      synchronized (LOCK) {
        for (JsonElement el : arr(state, "repos"))
          if (s(el.getAsJsonObject(), "name").equals(s(q, "service")))
            matches.add(el.getAsJsonObject());
      }
      require(matches.size() == 1, "服务不存在或重名，请在网页确认");
      return Tasks.start(
          "扫描",
          jo(
              "repos",
              Arrays.asList(
                  jo(
                      "id",
                      s(matches.get(0), "id"),
                      "before",
                      s(q, "before"),
                      "after",
                      s(q, "after")))));
    }
    if (k.equals("manage_scan_task")) {
      Tasks.Job j = Tasks.find(s(q, "taskId"));
      require(s(j.snapshot(), "type").equals("扫描"), "仅管理扫描任务");
      String act = s(q, "action");
      if (act.equals("resume")) j.launch();
      else if (act.equals("stop")) j.stop = true;
      return j.snapshot();
    }
    if (k.equals("export_test_report")) {
      require(arr(q, "ids").size() > 0, "请选择记录");
      String fmt = s(q, "format");
      byte[] data = Reports.make(fmt, q);
      Path out = ROOT.resolve("report-" + id() + "." + fmt);
      Files.write(out, data);
      privateFile(out);
      return jo("file", out.getFileName().toString());
    }
    if (k.equals("get_pending_cases")
        || k.equals("get_test_results")
        || k.equals("analyze_failed_cases")) {
      JsonArray rows = new JsonArray();
      boolean pending = k.equals("get_pending_cases");
      synchronized (LOCK) {
        JsonArray list = arr(state, pending ? "cases" : "runs");
        for (int i = list.size() - 1; i >= 0 && rows.size() < 100; i--) {
          JsonObject x = list.get(i).getAsJsonObject();
          if (pending) {
            if (!s(q, "service").isEmpty() && !s(q, "service").equals(s(x, "service"))) continue;
            if (b(x, "pending") || s(q, "scope").equals("all") || s(x, "status").startsWith("待"))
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
                      params(s(x, "oldScript"))));
          } else if (cid.isEmpty() || s(x, "caseId").equals(cid)) {
            if (k.equals("analyze_failed_cases")
                && Arrays.asList("执行通过", "测试通过").contains(s(x, "status"))
                && Arrays.asList("", "一致", "影响行数相同").contains(s(x, "difference"))) continue;
            rows.add(compact(x));
          }
        }
      }
      return jo("items", rows);
    }
    JsonObject c;
    synchronized (LOCK) {
      c = get("cases", cid).deepCopy();
    }
    if (k.equals("get_table_metadata")) {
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
      for (String side : new String[] {"source", "target"})
        try (Connection con = connect(s(c, side))) {
          DatabaseMetaData md = con.getMetaData();
          JsonArray cols = new JsonArray(), pk = new JsonArray();
          String name =
              md.storesLowerCaseIdentifiers()
                  ? table.toLowerCase(Locale.ROOT)
                  : table.toUpperCase(Locale.ROOT);
          String schema = con.getSchema();
          require(schema != null && !schema.isEmpty(), "无法识别当前 Schema");
          try (ResultSet rs = md.getColumns(null, schema, name, null)) {
            while (rs.next() && cols.size() < 200)
              if (name.equalsIgnoreCase(rs.getString("TABLE_NAME")))
                cols.add(
                    jo(
                        "name",
                        rs.getString("COLUMN_NAME"),
                        "type",
                        rs.getString("TYPE_NAME"),
                        "comment",
                        rs.getString("REMARKS")));
          }
          try (ResultSet rs = md.getPrimaryKeys(null, schema, name)) {
            while (rs.next()) pk.add(rs.getString("COLUMN_NAME"));
          }
          ans.add(side, jo("columns", cols, "primaryKey", pk));
        }
      return ans;
    }
    if (k.equals("update_test_cases") || k.equals("validate_test_parameters")) {
      require(q.has("values") && q.get("values").isJsonObject(), "缺少参数");
      c.add("params", obj(q, "values"));
      c.addProperty("origin", "AI 草稿");
      c.addProperty("pending", true);
      c.addProperty("status", "待验证");
      if (k.equals("validate_test_parameters")) {
        try (Connection a = connect(s(c, "source"));
            Connection z = connect(s(c, "target"))) {
          a.setReadOnly(true);
          z.setReadOnly(true);
          a.setAutoCommit(false);
          z.setAutoCommit(false);
          JsonObject valid = Engine.validate(a, z, c, obj(c, "params"));
          if (b(valid, "valid"))
            synchronized (LOCK) {
              JsonObject live = get("cases", cid);
              if (obj(live, "params").equals(obj(q, "values"))
                  && s(live, "oldScript").equals(s(c, "oldScript"))
                  && s(live, "newScript").equals(s(c, "newScript"))) {
                live.addProperty("pending", false);
                live.addProperty("status", "参数已就绪");
                save();
              }
            }
          return valid;
        }
      }
    } else if (k.equals("run_select_tests")) {
      require(Engine.skip(c).isEmpty() && !b(c, "pending"), "请先验证参数");
      for (String field : new String[] {"oldScript", "newScript"})
        require(kind(render(s(c, field), obj(c, "params")).sql).equals("SELECT"), "MCP 仅可执行预存查询");
      c.addProperty("confirmWrite", false);
      return compact(Engine.execute(c));
    } else if (k.equals("create_dml_task")) {
      require(!kind(render(s(c, "oldScript"), obj(c, "params")).sql).equals("SELECT"), "仅用于增删改");
      c.addProperty("status", "待网页确认写入");
      c.addProperty("requested", true);
      c.addProperty("pending", true);
    } else {
      JsonObject gen = Engine.generate(c, 1, null);
      JsonObject row = arr(gen, "candidates").get(0).getAsJsonObject();
      if (k.equals("sample_test_data"))
        return jo(
            "hit",
            b(row, "sampled"),
            "parameters",
            obj(row, "params").keySet(),
            "note",
            "实际值留在网页。用 generate_test_parameters 创建草稿。");
      c.add("params", obj(row, "params"));
      c.addProperty("origin", "MCP 采样");
      c.addProperty("pending", !b(row, "sampled"));
      c.addProperty("status", b(row, "sampled") ? "参数已就绪" : "待 AI / 人工补充");
    }
    c.addProperty("id", id());
    c.remove("confirmWrite");
    c.remove("confirmRisk");
    synchronized (LOCK) {
      upsert("cases", c);
    }
    return jo("draftId", s(c, "id"), "status", s(c, "status"));
  }

  static void handle(HttpExchange x) throws Exception {
    if (!x.getRemoteAddress().getAddress().isLoopbackAddress()
        || x.getRequestHeaders().getFirst("Origin") != null) {
      send(x, 403, "text/plain", utf("Local MCP only"));
      return;
    }
    JsonObject cfg = settings(new JsonObject());
    if (!b(cfg, "enabled")) {
      send(x, 404, "text/plain", utf("Disabled"));
      return;
    }
    if (!("Bearer " + s(cfg, "token")).equals(x.getRequestHeaders().getFirst("Authorization"))) {
      send(x, 401, "text/plain", utf("Unauthorized"));
      return;
    }
    if (!x.getRequestMethod().equals("POST")) {
      send(x, 405, "text/plain", new byte[0]);
      return;
    }
    JsonObject req = parse(read(x.getRequestBody(), 1024 * 1024));
    String method = s(req, "method");
    if (!req.has("id")) {
      x.sendResponseHeaders(202, -1);
      return;
    }
    JsonObject response = jo("jsonrpc", "2.0", "id", req.get("id")), args = obj(req, "params");
    JsonObject result = null;
    switch (method) {
      case "initialize":
        String version = s(args, "protocolVersion");
        if (!Arrays.asList("2025-03-26", "2025-06-18", "2025-11-25").contains(version))
          version = "2025-11-25";
        result =
            jo(
                "protocolVersion",
                version,
                "serverInfo",
                jo("name", "migration-tester", "version", "0.2.1"),
                "capabilities",
                jo("tools", jo("listChanged", false)),
                "instructions",
                s(cfg, "guide"));
        break;
      case "ping":
        result = jo();
        break;
      case "tools/list":
        result = catalog(cfg);
        break;
      case "tools/call":
        String k = s(args, "name");
        boolean failed = false;
        JsonObject content;
        try {
          content = call(k, obj(args, "arguments"));
        } catch (Exception e) {
          failed = true;
          content = jo("error", classify(e.toString()), "kind", e.getClass().getSimpleName());
        }
        synchronized (Bridge.class) {
          JsonArray log = arr(config, "audit");
          log.add(jo("time", now(), "tool", k, "ok", !failed));
          if (log.size() > 100) log.remove(0);
          Tasks.atomic(conf, config);
        }
        result =
            jo(
                "content",
                Arrays.asList(jo("type", "text", "text", G.toJson(content))),
                "isError",
                failed);
        break;
      default:
        response.add("error", jo("code", -32601, "message", "Method not found"));
    }
    if (result != null) response.add("result", result);
    send(x, 200, "application/json", utf(G.toJson(response)));
  }
}
