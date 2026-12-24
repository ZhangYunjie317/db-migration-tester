import com.github.javaparser.*;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.google.gson.*;
import com.sun.net.httpserver.*;
import java.io.*;
import java.math.BigDecimal;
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

class Engine extends App {

  static ThreadLocal<Integer> limit = new ThreadLocal<>();

  static String brief(JsonObject r) {
    String raw =
        s(r, "error")
            .trim()
            .replaceFirst("^[\\w.]+(?:Exception|Error):\\s*", "")
            .split("(?i)[\\r\\n]|; SQL statement|\\s+at [a-z]+\\.")[0];
    return (s(r, "side").isEmpty() ? "" : s(r, "side") + " · ")
        + (raw.length() > 165 ? raw.substring(0, 165) + "…" : raw);
  }

  static Path detailPath(String id) {
    return ROOT.resolve("records").resolve(UUID.fromString(id).toString() + ".json");
  }

  static JsonObject full(JsonObject r) throws IOException {
    if (!b(r, "stored")) return r.deepCopy();
    return parse(new String(Files.readAllBytes(detailPath(s(r, "id"))), StandardCharsets.UTF_8));
  }

  static void persistRun(JsonObject r) throws IOException {
    Path file = detailPath(s(r, "id"));
    Files.createDirectories(file.getParent());
    Tasks.atomic(file, r);
    JsonObject summary = summary(r);
    summary.addProperty("stored", true);
    synchronized (LOCK) {
      upsert("runs", summary);
    }
  }

  static JsonObject summary(JsonObject r) {
    if (b(r, "stored")) return r.deepCopy();
    JsonObject t = new JsonObject();
    for (String k :
        "id caseId batch name time status type difference oracleAffected gaussAffected oracleCommitted gaussCommitted retryOf retryId retryStatus service mode variant"
            .split(" ")) if (r.has(k)) t.add(k, r.get(k));
    t.addProperty("brief", brief(r));
    for (String side : new String[] {"oracle", "gauss"}) {
      JsonObject x = obj(r, side);
      if (x.has("count"))
        t.addProperty(side + "Count", s(x, "count") + (b(x, "truncated") ? "+" : ""));
      if (x.has("ms")) t.add(side + "Ms", x.get("ms"));
    }
    return t;
  }

  static void record(JsonObject c, JsonObject r) throws Exception {
    if (s(r, "id").isEmpty()) r.addProperty("id", id());
    r.addProperty("caseId", s(c, "id"));
    r.addProperty("name", s(c, "name"));
    r.addProperty("time", now());
    for (String k :
        new String[] {
          "batch",
          "service",
          "retryOf",
          "before",
          "after",
          "path",
          "params",
          "source",
          "target",
          "variant"
        }) if (c.has(k)) r.add(k, c.get(k));
    persistRun(r);
  }

  static JsonObject execute(JsonObject c) throws Exception {
    require(!s(c, "source").isEmpty() && !s(c, "target").isEmpty(), "请先选择两端数据源");
    Bound sql = render(s(c, "oldScript"), obj(c, "params"));
    String typ = kind(sql.sql);
    JsonObject r;
    if (!typ.equals("SELECT")) {
      synchronized (Tasks.writes) {
        r = doRun(c);
      }
    } else r = doRun(c);
    r.addProperty("type", typ);
    boolean retry = false;
    if (typ.equals("SELECT") && r.has("comparison")) {
      JsonObject d = obj(r, "comparison"), a = obj(r, "oracle"), z = obj(r, "gauss");
      int x = n(a, "count", 0), y = n(z, "count", 0);
      retry = (x > 0) != (y > 0);
      r.addProperty(
          "status",
          x == 0 || y == 0
              ? "待确认"
              : !b(d, "structureEqual") ? "结构待确认" : b(d, "truncated") ? "部分验证" : "执行通过");
      String diff =
          x != y
              ? "行数差异 " + x + " / " + y
              : !b(d, "structureEqual")
                  ? "结构差异"
                  : !b(d, "rowsEqual")
                      ? "字段值或顺序差异"
                      : !b(d, "rawRowsEqual") || !b(d, "rawStructureEqual") ? "归一化一致，原始有差异" : "一致";
      r.addProperty("difference", b(d, "truncated") ? "截断 · " + diff : diff);
      r.add("alignment", align(a, z, s(c, "keys")));
    } else if (r.has("oracleAffected"))
      r.addProperty(
          "difference", s(r, "oracleAffected").equals(s(r, "gaussAffected")) ? "影响行数相同" : "影响行数差异");
    record(c, r);
    if (retry && s(c, "retryOf").isEmpty()) {
      JsonObject original = r;
      r = r.deepCopy();
      try {
        JsonObject gen = generate(c, 1, obj(c, "params"));
        r.add("retryTrials", arr(gen, "trials"));
        for (JsonElement it : arr(gen, "candidates")) {
          JsonObject row = it.getAsJsonObject();
          if (!b(row, "sampled")) continue;
          JsonObject alt = c.deepCopy();
          alt.addProperty("retryOf", s(original, "id"));
          alt.addProperty("name", s(c, "name") + " · 替代参数复测");
          alt.add("params", obj(row, "params"));
          JsonObject rr = execute(alt);
          r.addProperty("retryId", s(rr, "id"));
          r.addProperty("retryStatus", s(rr, "status"));
          break;
        }
        if (!r.has("retryId")) r.addProperty("retryStatus", "未找到两端均有效的替代参数");
      } catch (Exception e) {
        r.addProperty("retryStatus", "复测未完成 · " + e.getMessage());
      }
      persistRun(r);
    }
    return r;
  }

  static int col(JsonObject q, String name) {
    int index = -1;
    JsonArray a = arr(q, "columns");
    for (int i = 0; i < a.size(); i++)
      if (s(a.get(i).getAsJsonObject(), "name").equalsIgnoreCase(name)) {
        if (index >= 0) return -1;
        index = i;
      }
    return index;
  }

  static Map<String, Integer> keyed(JsonObject q, String names) {
    Map<String, Integer> out = new LinkedHashMap<>();
    int i = 0;
    for (JsonElement el : arr(q, "rows")) {
      JsonArray value = new JsonArray();
      for (String key : names.split(",")) {
        int ix = col(q, key.trim());
        if (ix < 0 || el.getAsJsonArray().get(ix).isJsonNull()) return null;
        value.add(el.getAsJsonArray().get(ix));
      }
      if (out.put(norm(value), i++) != null) return null;
    }
    return out;
  }

  static JsonObject align(JsonObject a, JsonObject z, String manual) {
    JsonArray ac = arr(a, "columns"), zc = arr(z, "columns");
    if (ac.size() != zc.size()) return jo("message", "列数不同，分开展示两侧结果");
    for (int i = 0; i < ac.size(); i++)
      if (!s(ac.get(i).getAsJsonObject(), "name")
          .equalsIgnoreCase(s(zc.get(i).getAsJsonObject(), "name")))
        return jo("message", "列名或顺序不同，分开展示两侧结果");
    List<String> choices = new ArrayList<>();
    if (!manual.trim().isEmpty()) choices.add(manual.trim());
    else
      for (JsonElement e : arr(a, "columns")) {
        String k = s(e.getAsJsonObject(), "name");
        if (k.equalsIgnoreCase("id")) choices.add(0, k);
        else if (k.matches("(?i).+(_id|_no|_code|_key)$") || k.equalsIgnoreCase("code"))
          choices.add(k);
      }
    for (String k : choices) {
      Map<String, Integer> left = keyed(a, k), right = keyed(z, k);
      if (left == null || right == null || left.isEmpty() && right.isEmpty()) continue;
      JsonArray pairs = new JsonArray();
      Set<String> all = new LinkedHashSet<>(left.keySet());
      all.addAll(right.keySet());
      int diffs = 0;
      for (String value : all) {
        int i = left.getOrDefault(value, -1), j = right.getOrDefault(value, -1);
        JsonArray fields = new JsonArray();
        if (i >= 0 && j >= 0) {
          JsonArray x = arr(a, "rows").get(i).getAsJsonArray(),
              y = arr(z, "rows").get(j).getAsJsonArray();
          for (int f = 0; f < Math.max(x.size(), y.size()); f++)
            if (f >= x.size() || f >= y.size() || !norm(x.get(f)).equals(norm(y.get(f))))
              fields.add(f);
        }
        if (i < 0 || j < 0 || fields.size() > 0) diffs++;
        pairs.add(jo("a", i, "b", j, "fields", fields));
      }
      return jo("keys", k, "pairs", pairs, "diffs", diffs, "manual", !manual.isEmpty());
    }
    return jo("message", manual.isEmpty() ? "无可靠唯一键，原样展示两侧结果" : "字段缺失、含空值或组合不唯一，请重新指定");
  }

  static boolean has(JsonObject p, String name) {
    String[] parts = name.split("\\.");
    for (int i = 0; i < parts.length; i++) {
      if (!p.has(parts[i])) return false;
      if (i < parts.length - 1) {
        if (!p.get(parts[i]).isJsonObject()) return false;
        p = obj(p, parts[i]);
      }
    }
    return true;
  }

  static void merge(JsonObject dst, JsonObject src) {
    for (Map.Entry<String, JsonElement> e : src.entrySet()) {
      if (e.getValue().isJsonObject() && dst.has(e.getKey()) && dst.get(e.getKey()).isJsonObject())
        merge(obj(dst, e.getKey()), e.getValue().getAsJsonObject());
      else dst.add(e.getKey(), e.getValue().deepCopy());
    }
  }

  static JsonObject defaults(JsonObject c) {
    JsonObject o = new JsonObject();
    synchronized (LOCK) {
      String project = "";
      for (JsonElement el : arr(state, "repos"))
        if (s(el.getAsJsonObject(), "id").equals(s(c, "repoId")))
          project = s(el.getAsJsonObject(), "project");
      for (String scope : new String[] {"global", "project:" + project, "repo:" + s(c, "repoId")})
        for (JsonElement el : arr(state, "presets"))
          if (s(el.getAsJsonObject(), "scope").equals(scope))
            merge(o, obj(el.getAsJsonObject(), "params"));
    }
    return o;
  }

  static void required(Bound... bounds) {
    Set<String> missing = new LinkedHashSet<>();
    for (Bound b : bounds) missing.addAll(b.missing);
    require(
        missing.isEmpty(),
        "缺少绑定参数 " + String.join(", ", missing) + "，如需传空值请在 JSON 中显式填写 null");
  }

  static String skip(JsonObject c) {
    try {
      require(!b(c, "pending") && !s(c, "status").startsWith("历史参数"), "参数待验证");
      for (String key : new String[] {"oldScript", "newScript"}) {
        Bound v = render(s(c, key), obj(c, "params"));
        String type = kind(v.sql);
        if (!type.equals("SELECT")) require(b(c, "confirmWrite"), "未授权写入");
        required(v);
      }
      return "";
    } catch (Exception e) {
      return e.getMessage() == null ? "待人工处理" : e.getMessage();
    }
  }

  static String field = "[a-zA-Z_][\\w$]*(?:\\.[a-zA-Z_][\\w$]*)?";

  static class Plan {
    Bound sample = new Bound();
    List<String> names = new ArrayList<>(), ops = new ArrayList<>();
    List<String> cols = new ArrayList<>();

    void add(String col, String op, Bound src, int ix) {
      require(ix < src.names.size(), "需具名参数");
      cols.add(col);
      ops.add(op);
      names.add(src.names.get(ix));
    }

    Plan(Bound v) {
      String sql =
          v.sql
              .trim()
              .replaceAll("(?s)/\\*.*?\\*/", " ")
              .replaceAll("(?m)--[^\\n]*", " ")
              .replaceAll("\\s+", " ");
      String type = kind(sql);
      require(!type.equals("INSERT"), "新增值须按业务规则提供");
      require(
          !Pattern.compile("(?i)\\b(UNION|OR|INTERSECT|MINUS|CONNECT BY)\\b|\\(\\s*SELECT\\b")
              .matcher(sql)
              .find(),
          "包含集合、OR 或子查询，请辅助分析");
      int offset = 0;
      String from;
      if (type.equals("SELECT")) {
        Matcher m = Pattern.compile("(?i)^SELECT (.+?) FROM (.+)$").matcher(sql);
        require(m.matches() && !m.group(1).contains("?"), "不支持的投影参数");
        from = m.group(2);
      } else if (type.equals("UPDATE")) {
        Matcher m = Pattern.compile("(?i)^UPDATE ([\\w.$@]+) SET (.+?) WHERE (.+)$").matcher(sql);
        require(m.matches(), "更新条件不明确");
        offset = (int) m.group(2).chars().filter(ch -> ch == '?').count();
        from = m.group(1) + " WHERE " + m.group(3);
      } else from = sql.replaceFirst("(?i)^DELETE FROM ", "");
      String[] pieces = from.split("(?i) WHERE ", 2);
      require(pieces.length == 2 && !pieces[0].contains("?"), "缺少可采样的 WHERE 或关联条件带参");
      String[] tail = pieces[1].split("(?i) (?:ORDER BY|GROUP BY|HAVING|FETCH|LIMIT|OFFSET) ", 2);
      String where = tail[0].replaceAll("(?i)BETWEEN \\? AND \\?", "BETWEEN ? ~ ?");
      List<String> keep = new ArrayList<>();
      for (String cond : where.split("(?i) AND ")) {
        cond = cond.trim();
        if (!cond.contains("?")) {
          keep.add(cond);
          continue;
        }
        Matcher m =
            Pattern.compile("(?i)^(" + field + ")\\s*(=|>=|<=|>|<|LIKE|BETWEEN)\\s*(.*)$")
                .matcher(cond);
        require(m.matches(), "需辅助分析的表达式");
        String col = m.group(1), op = m.group(2).toUpperCase(Locale.ROOT), rhs = m.group(3).trim();
        if (op.equals("BETWEEN") && rhs.equals("? ~ ?")) {
          add(col, ">=", v, offset++);
          add(col, "<=", v, offset++);
        } else {
          require(
              rhs.equals("?")
                  || op.equals("LIKE") && rhs.chars().filter(ch -> ch == '?').count() == 1
                  || rhs.matches("(?i)TO_DATE\\s*\\(\\s*\\?.+"),
              "函数表达式需要人工确认");
          add(col, op.equals("LIKE") && !rhs.equals("?") ? "substring" : op, v, offset++);
        }
        keep.add(col + " IS NOT NULL");
      }
      require(!cols.isEmpty(), "无可推导参数");
      sample.sql =
          "SELECT "
              + String.join(",", cols)
              + " FROM "
              + pieces[0]
              + " WHERE "
              + String.join(" AND ", keep);
      require(kind(sample.sql).equals("SELECT"), "采样仅限查询");
    }

    JsonObject fill(JsonArray row, JsonObject base, JsonObject fixed) {
      JsonObject p = base.deepCopy();
      for (int i = 0; i < names.size(); i++) {
        String name = names.get(i);
        if (has(fixed, name)) continue;
        JsonElement v = row.get(i);
        String op = ops.get(i);
        if (v.isJsonNull()) continue;
        String str = v.getAsString();
        if (op.equals("LIKE") || op.equals("substring")) {
          String part = str.substring(0, Math.min(4, str.length()));
          v = new JsonPrimitive(op.equals("LIKE") ? "%" + part + "%" : part);
        } else if (str.matches("\\d{4}-\\d\\d-\\d\\d(?:[ T].*)?") && !op.equals("=")) {
          java.time.LocalDate day =
              java.time.LocalDate.parse(str.substring(0, 10)).plusDays(op.startsWith(">") ? -1 : 1);
          v = jo("$type", "date", "value", day.toString());
        } else if (v.isJsonPrimitive()
            && v.getAsJsonPrimitive().isNumber()
            && (op.equals(">") || op.equals("<")))
          v =
              new JsonPrimitive(
                  v.getAsBigDecimal().add(BigDecimal.valueOf(op.equals(">") ? -1 : 1)));
        put(p, name, v);
      }
      return p;
    }
  }

  static JsonObject validate(Connection a, Connection z, JsonObject c, JsonObject p)
      throws Exception {
    Bound x = render(s(c, "oldScript"), p), y = render(s(c, "newScript"), p);
    String kind = kind(x.sql);
    require(kind.equals(kind(y.sql)), "两端操作类型不同");
    required(x, y);
    if (!kind.equals("SELECT")) {
      require(!kind.equals("INSERT"), "INSERT 需人工审核新增值");
      x = verifyBound(x);
      y = verifyBound(y);
      require(x != null && y != null, "无法安全推导预查条件");
    }
    require(kind(x.sql).equals("SELECT") && kind(y.sql).equals("SELECT"), "仅预查");
    limit.set(1);
    try {
      int nx = n(query(a, x), "count", 0), ny = n(query(z, y), "count", 0);
      return jo("oracle", nx > 0, "gauss", ny > 0, "valid", nx > 0 && ny > 0);
    } finally {
      limit.remove();
      try {
        a.rollback();
      } finally {
        z.rollback();
      }
    }
  }

  static JsonObject generate(JsonObject c, int max, JsonObject exclude) throws Exception {
    max = Math.min(10, Math.max(1, max));
    JsonObject fixed = defaults(c), base = fixed.deepCopy();
    if (exclude == null
        && !s(c, "status").startsWith("历史")
        && (s(c, "origin").isEmpty() || s(c, "origin").equals("人工填写")))
      merge(fixed, obj(c, "params"));
    merge(base, obj(c, "params"));
    if (exclude != null) merge(base, fixed);
    Set<String> names = params(s(c, "oldScript") + " " + s(c, "newScript"));
    JsonArray choices = new JsonArray(), trials = new JsonArray();
    LinkedHashMap<JsonObject, String> pool = new LinkedHashMap<>();
    boolean complete = true;
    for (String name : names)
      if (!has(base, name)) {
        complete = false;
        break;
      }
    if (complete) pool.put(base.deepCopy(), "当前参数 / 预设");
    for (JsonElement h : arr(c, "history")) {
      JsonObject copy = h.getAsJsonObject().deepCopy();
      merge(copy, fixed);
      pool.put(copy, "历史复用");
    }
    JsonObject seed = base.deepCopy();
    for (String name : names)
      if (!has(seed, name) || seed.has(name) && seed.get(name).isJsonNull())
        put(seed, name, new JsonPrimitive("候选"));
    String reason = "";
    require(!s(c, "source").equals(s(c, "target")), "需要不同的两端数据源");
    try (Connection a = connect(s(c, "source"));
        Connection z = connect(s(c, "target"))) {
      a.setReadOnly(true);
      z.setReadOnly(true);
      a.setAutoCommit(false);
      z.setAutoCommit(false);
      try {
        Plan plan = new Plan(render(s(c, "oldScript"), seed));
        limit.set(36);
        JsonObject sampled = query(a, plan.sample);
        a.rollback();
        for (JsonElement row : arr(sampled, "rows"))
          pool.putIfAbsent(plan.fill(row.getAsJsonArray(), base, fixed), "联合采样");
        if (n(sampled, "count", 0) == 0) reason = "未采到目标数据";
      } catch (Exception e) {
        reason = e.getMessage();
        a.rollback();
      } finally {
        limit.remove();
      }
      JsonObject rule = base.deepCopy();
      for (String name : names)
        if (!has(rule, name)) {
          if (name.matches("(?i).*(pageSize|limit)$")) put(rule, name, new JsonPrimitive(20));
          else if (name.matches("(?i).*(pageNum|pageNo)$")) put(rule, name, new JsonPrimitive(1));
          else if (name.matches("(?i).*offset$")) put(rule, name, new JsonPrimitive(0));
        }
      if (names.isEmpty() || (rule.size() > 0 && names.stream().anyMatch(x -> has(rule, x))))
        pool.putIfAbsent(rule, "分页规则");
      int attempts = 0;
      for (Map.Entry<JsonObject, String> entry : pool.entrySet()) {
        JsonObject p = entry.getKey();
        if (exclude != null && (p.equals(exclude) || p.size() == 0)) continue;
        if (attempts++ >= 14 || choices.size() >= max) break;
        try {
          JsonObject test = validate(a, z, c, p);
          test.add("params", p.deepCopy());
          trials.add(test);
          if (b(test, "valid")) {
            choices.add(
                jo(
                    "params",
                    p,
                    "note",
                    entry.getValue() + " · 两端命中（写操作仅预查 WHERE）",
                    "sampled",
                    true));
            break;
          }
        } catch (Exception e) {
          trials.add(jo("error", e.getMessage(), "params", p));
        }
      }
      if (choices.size() > 0 && max > 1) {
        JsonObject first = obj(choices.get(0).getAsJsonObject(), "params");
        for (String name : names) {
          if (choices.size() >= max || attempts++ > 20) break;
          if (has(fixed, name) || !has(first, name)) continue;
          JsonObject p = first.deepCopy();
          put(p, name, JsonNull.INSTANCE);
          try {
            if (render(s(c, "oldScript"), first).sql.equals(render(s(c, "oldScript"), p).sql))
              continue;
            JsonObject t = validate(a, z, c, p);
            t.add("params", p);
            trials.add(t);
            if (b(t, "valid"))
              choices.add(jo("params", p, "note", "动态分支 · " + name + " 为空，两端已命中", "sampled", true));
          } catch (Exception ignored) {
          }
        }
      }
      if (choices.size() == 0)
        choices.add(
            jo(
                "params",
                rule,
                "sampled",
                false,
                "note",
                "待 AI / 人工补充 · "
                    + (reason == null || reason.isEmpty() ? "未找到双方有效的组合，查看验证记录" : reason)));
    }
    return jo("names", names, "candidates", choices, "trials", trials);
  }
}
