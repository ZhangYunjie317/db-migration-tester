package com.dbmigration.tester.engine;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.has;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.merge;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.put;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.model.BoundSqlResult;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.math.BigDecimal;
import java.sql.Connection;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 基于真实库表数据的联合参数采样、双端预查验证与动态分支生成引擎。
 */
@Component
public class SqlParameterSampler {

  private static final String FIELD_REGEX = "[a-zA-Z_][\\w$]*(?:\\.[a-zA-Z_][\\w$]*)?";
  private static final Pattern UNSUPPORTED_PLAN_PATTERN =
      Pattern.compile("(?i)\\b(UNION|INTERSECT|MINUS|EXCEPT|CONNECT\\s+BY)\\b");
  private static final Pattern UPDATE_SET_PATTERN =
      Pattern.compile("(?is)^UPDATE\\s+([\\w.$@]+)\\s+SET\\s+");
  private static final Pattern FUNC_COL_WRAPPER =
      Pattern.compile(
          "(?i)^(?:TRUNC|UPPER|LOWER|TRIM|LTRIM|RTRIM|NVL|COALESCE|TO_CHAR|TO_DATE)"
              + "\\s*\\(\\s*("
              + FIELD_REGEX
              + ")(?:\\s*,[^()]*)?\\s*\\)$");
  private static final Pattern COND_PATTERN =
      Pattern.compile(
          "(?i)^(.+?)\\s*(=|>=|<=|>|<|LIKE|BETWEEN|IN)\\s*(.*)$");
  private static final Pattern IN_PLACEHOLDERS_PATTERN =
      Pattern.compile("^\\(\\s*\\?(?:\\s*,\\s*\\?)*\\s*\\)$");

  private final MigrationProperties props;
  private final MyBatisSqlRenderer renderer;
  private final DmlVerifier dmlVerifier;
  private final JdbcConnectionManager connectionManager;
  private final StateService stateService;

  public SqlParameterSampler(
      MigrationProperties props,
      MyBatisSqlRenderer renderer,
      DmlVerifier dmlVerifier,
      JdbcConnectionManager connectionManager,
      StateService stateService) {
    this.props = props;
    this.renderer = renderer;
    this.dmlVerifier = dmlVerifier;
    this.connectionManager = connectionManager;
    this.stateService = stateService;
  }

  public static class Plan {
    public BoundSqlResult sample = new BoundSqlResult();
    public List<String> names = new ArrayList<String>();
    public List<String> ops = new ArrayList<String>();
    public List<String> cols = new ArrayList<String>();

    private void add(String col, String op, BoundSqlResult src, int ix) {
      require(ix < src.names.size(), "需具名参数");
      cols.add(col);
      ops.add(op);
      names.add(src.names.get(ix));
    }

    // Only split outer predicates. Keep literals and nested business filters intact.
    private static List<String> conditions(String where) {
      List<String> result = new ArrayList<String>();
      int start = 0;
      while (start < where.length()) {
        int end = DmlVerifier.findTopLevelKeyword(where, start, "AND");
        int between = DmlVerifier.findTopLevelKeyword(where, start, "BETWEEN");
        if (between >= 0 && between < end) {
          end = DmlVerifier.findTopLevelKeyword(where, end + 3, "AND");
        }
        if (end < 0) {
          result.add(where.substring(start));
          break;
        }
        result.add(where.substring(start, end));
        start = end + 3;
      }
      return result;
    }

    private static final String IDENT = "[a-zA-Z_][\\w$]*";
    private static final String ALIASED_TABLE =
        "(" + FIELD_REGEX + ")\\s+(?:AS\\s+)?(" + IDENT + ")";
    private static final Pattern SIMPLE_EXISTS = Pattern.compile(
        "(?is)^EXISTS\\s*\\(\\s*SELECT\\s+1\\s+FROM\\s+" + ALIASED_TABLE
            + "\\s+WHERE\\s+(.+)\\)$");

    // A positive, correlated EXISTS can supply inner values by joining its single
    // table in the probe only. The two original statements always verify the row.
    private static String expandExists(String from, List<String> predicates) {
      Matcher outer = Pattern.compile("(?i)^" + ALIASED_TABLE + "$").matcher(from);
      if (!outer.matches()) {
        return from;
      }
      for (int i = 0; i < predicates.size(); i++) {
        String cond = predicates.get(i).trim();
        Matcher inner = SIMPLE_EXISTS.matcher(cond);
        if (!inner.matches() || DmlVerifier.countPlaceholders(cond) == 0
            || DmlVerifier.findMatchingParen(cond, cond.indexOf('(')) != cond.length() - 1
            || outer.group(2).equalsIgnoreCase(inner.group(2))) {
          continue;
        }
        String body = inner.group(3).trim();
        String clean = SqlClassifier.stripCommentsAndLiterals(body);
        if (Pattern.compile("(?i)\\b(OR|SELECT|ORDER|GROUP|HAVING|LIMIT|OFFSET|FETCH|ROWNUM)\\b")
            .matcher(clean).find()) {
          continue;
        }
        String a = Pattern.quote(outer.group(2)) + "\\." + IDENT;
        String b = Pattern.quote(inner.group(2)) + "\\." + IDENT;
        Pattern link = Pattern.compile("(?i)^(?:" + a + "\\s*=\\s*" + b
            + "|" + b + "\\s*=\\s*" + a + ")$");
        List<String> parts = conditions(body);
        for (String part : parts) {
          if (link.matcher(part.trim()).matches()) {
            predicates.remove(i);
            predicates.addAll(i, parts);
            return from + ", " + inner.group(1) + " " + inner.group(2);
          }
        }
      }
      return from;
    }

    public Plan(BoundSqlResult v) {
      String sql = SqlClassifier.stripComments(v.sql).trim();
      String type = SqlClassifier.kind(sql);
      require(!"INSERT".equals(type), "新增值须按业务规则提供");
      String stripped = SqlClassifier.stripCommentsAndLiterals(sql);
      require(!UNSUPPORTED_PLAN_PATTERN.matcher(stripped).find()
          && !sql.contains("\""),
          "集合、注释或带引号标识符需辅助分析");
      require(!Pattern.compile("(?i)\\(\\s*SELECT\\b").matcher(stripped).find()
          || "SELECT".equals(type), "写操作子查询需人工确认");

      int offset = 0;
      String from;
      if ("SELECT".equals(type)) {
        int fromIndex = DmlVerifier.findTopLevelKeyword(sql, 0, "FROM");
        require(sql.regionMatches(true, 0, "SELECT", 0, 6) && fromIndex > 0
            && DmlVerifier.countPlaceholders(sql.substring(0, fromIndex)) == 0,
            "不支持的投影参数");
        from = sql.substring(fromIndex + 4).trim();
      } else if ("UPDATE".equals(type)) {
        Matcher m = UPDATE_SET_PATTERN.matcher(sql);
        require(m.find(), "更新条件不明确");
        int setStart = m.end();
        int whereIdx = DmlVerifier.findTopLevelKeyword(sql, setStart, "WHERE");
        require(whereIdx > setStart, "更新条件不明确");
        String setPart = sql.substring(setStart, whereIdx).trim();
        String wherePart = sql.substring(whereIdx + 5).trim();
        offset = DmlVerifier.countPlaceholders(setPart);
        from = m.group(1) + " WHERE " + wherePart;
      } else {
        from = sql.replaceFirst("(?i)^DELETE\\s+FROM\\s+", "");
      }

      int wherePos = DmlVerifier.findTopLevelKeyword(from, 0, "WHERE");
      require(wherePos > 0, "缺少可采样的 WHERE 或关联条件带参");
      String fromPart = from.substring(0, wherePos).trim();
      String whereAll = from.substring(wherePos + 5).trim();
      require(DmlVerifier.countPlaceholders(fromPart) == 0, "缺少可采样的 WHERE 或关联条件带参");

      int end = whereAll.length();
      for (String word : new String[] {"ORDER", "GROUP", "HAVING", "FETCH", "LIMIT", "OFFSET"}) {
        int pos = DmlVerifier.findTopLevelKeyword(whereAll, 0, word);
        if (pos >= 0) {
          end = Math.min(end, pos);
        }
      }
      String where = whereAll.substring(0, end).trim();
      require(DmlVerifier.findTopLevelKeyword(where, 0, "OR") < 0, "外层 OR 需人工确认");
      List<String> keep = new ArrayList<String>();
      List<String> predicates = conditions(where);
      if ("SELECT".equals(type)) {
        fromPart = expandExists(fromPart, predicates);
      }
      for (String rawCond : predicates) {
        String cond = rawCond.trim();
        if (cond.isEmpty()) {
          continue;
        }
        if (DmlVerifier.countPlaceholders(cond) == 0) {
          keep.add(cond);
          continue;
        }
        require(!Pattern.compile("(?i)\\(\\s*SELECT\\b")
            .matcher(SqlClassifier.stripCommentsAndLiterals(cond)).find(),
            "子查询含绑定参数，需提供参数");
        Matcher m = COND_PATTERN.matcher(cond.replaceAll("\\s+", " "));
        require(m.matches(), "需辅助分析的表达式");
        String col = extractColumn(m.group(1).trim());
        require(col != null, "需辅助分析的表达式");
        String op = m.group(2).toUpperCase(Locale.ROOT);
        String rhs = m.group(3).trim();

        if ("BETWEEN".equals(op) && rhs.matches("(?i)\\?\\s+AND\\s+\\?")) {
          add(col, ">=", v, offset++);
          add(col, "<=", v, offset++);
        } else if ("IN".equals(op)) {
          require(IN_PLACEHOLDERS_PATTERN.matcher(rhs).matches(), "函数表达式需要人工确认");
          int count = DmlVerifier.countPlaceholders(rhs);
          for (int k = 0; k < count; k++) {
            add(col, "=", v, offset++);
          }
        } else {
          require(
              "?".equals(rhs)
                  || ("LIKE".equals(op) && DmlVerifier.countPlaceholders(rhs) == 1)
                  || rhs.matches("(?i)TO_DATE\\s*\\(\\s*\\?.+"),
              "函数表达式需要人工确认");
          if (rhs.toUpperCase(Locale.ROOT).startsWith("TO_DATE")) {
            op = "dateText";
          }
          add(col, "LIKE".equals(op) && !"?".equals(rhs) ? "substring" : op, v, offset++);
        }
        keep.add(col + " IS NOT NULL");
      }

      require(!cols.isEmpty(), "无可推导参数");
      sample.sql =
          "SELECT "
              + String.join(",", cols)
              + " FROM "
              + fromPart
              + " WHERE "
              + String.join(" AND ", keep);
      require("SELECT".equals(SqlClassifier.kind(sample.sql)), "采样仅限查询");
    }

    private static String extractColumn(String lhs) {
      if (lhs.matches("^" + FIELD_REGEX + "$")) {
        return lhs;
      }
      Matcher fm = FUNC_COL_WRAPPER.matcher(lhs);
      if (fm.matches()) {
        return fm.group(1);
      }
      return null;
    }

    public JsonObject fill(JsonArray row, JsonObject base, JsonObject fixed) {
      return fill(row, new JsonArray(), base, fixed);
    }

    JsonObject fill(JsonArray row, JsonArray columns, JsonObject base, JsonObject fixed) {
      JsonObject p = base.deepCopy();
      for (int i = 0; i < names.size(); i++) {
        String name = names.get(i);
        if (has(fixed, name)) {
          continue;
        }
        JsonElement v = row.get(i);
        String op = ops.get(i);
        if (v == null || v.isJsonNull()) {
          continue;
        }
        String str = v.getAsString();
        int jdbcType = i < columns.size() ? n(columns.get(i).getAsJsonObject(), "jdbcType", 0) : 0;
        if ("dateText".equals(op)) {
          // TO_DATE takes character input. Keep the original candidate for validation.
        } else if ("=".equals(op) && jdbcType == java.sql.Types.DATE && str.length() == 10) {
          v = jo("$type", "date", "value", str);
        } else if ("=".equals(op) && (jdbcType == java.sql.Types.TIMESTAMP
            || jdbcType == java.sql.Types.DATE) && str.length() >= 19) {
          v = jo("$type", "timestamp", "value", str.replace('T', ' '));
        } else if ("LIKE".equals(op) || "substring".equals(op)) {
          String part = str.substring(0, Math.min(4, str.length()));
          v = new JsonPrimitive("LIKE".equals(op) ? "%" + part + "%" : part);
        } else if (str.matches("\\d{4}-\\d\\d-\\d\\d(?:[ T].*)?") && !"=".equals(op)) {
          LocalDate day =
              LocalDate.parse(str.substring(0, 10)).plusDays(op.startsWith(">") ? -1 : 1);
          v = jo("$type", "date", "value", day.toString());
        } else if (v.isJsonPrimitive()
            && v.getAsJsonPrimitive().isNumber()
            && (">".equals(op) || "<".equals(op))) {
          v =
              new JsonPrimitive(
                  v.getAsBigDecimal().add(BigDecimal.valueOf(">".equals(op) ? -1 : 1)));
        }
        put(p, name, v);
      }
      return p;
    }
  }

  public JsonObject validate(Connection a, Connection z, JsonObject c, JsonObject p)
      throws Exception {
    BoundSqlResult x = renderer.render(s(c, "oldScript"), p);
    BoundSqlResult y = renderer.render(s(c, "newScript"), p);
    String kind = SqlClassifier.kind(x.sql);
    require(kind.equals(SqlClassifier.kind(y.sql)), "两端操作类型不同");
    renderer.checkRequired(x, y);
    if (!"SELECT".equals(kind)) {
      require(!"INSERT".equals(kind), "INSERT 需人工审核新增值");
      x = dmlVerifier.verifyBound(x);
      y = dmlVerifier.verifyBound(y);
      require(x != null && y != null, "无法安全推导预查条件");
    }
    require(
        "SELECT".equals(SqlClassifier.kind(x.sql)) && "SELECT".equals(SqlClassifier.kind(y.sql)),
        "仅预查");
    SqlExecutionEngine.QUERY_LIMIT.set(1);
    try {
      int nx = n(SqlExecutionEngine.executeQuery(a, x, props), "count", 0);
      int ny = n(SqlExecutionEngine.executeQuery(z, y, props), "count", 0);
      return jo("oracle", nx > 0, "gauss", ny > 0, "valid", nx > 0 && ny > 0);
    } finally {
      SqlExecutionEngine.QUERY_LIMIT.remove();
      try {
        a.rollback();
      } finally {
        z.rollback();
      }
    }
  }

  public JsonObject generate(JsonObject c, int max, JsonObject exclude) throws Exception {
    return generate(c, max, exclude, Long.MAX_VALUE);
  }

  public JsonObject generate(JsonObject c, int max, JsonObject exclude, long deadlineNanos)
      throws Exception {
    max = Math.min(10, Math.max(1, max));
    JsonObject fixed = stateService.getPresetDefaults(c);
    JsonObject base = fixed.deepCopy();
    if (exclude == null
        && !s(c, "status").startsWith("历史")
        && (s(c, "origin").isEmpty() || "人工填写".equals(s(c, "origin")))) {
      merge(fixed, obj(c, "params"));
    }
    merge(base, obj(c, "params"));
    if (exclude != null) {
      merge(base, fixed);
    }

    Set<String> names = renderer.extractParamNames(s(c, "oldScript") + " " + s(c, "newScript"));
    JsonArray choices = new JsonArray();
    JsonArray trials = new JsonArray();
    LinkedHashMap<JsonObject, String> pool = new LinkedHashMap<JsonObject, String>();

    boolean complete = true;
    for (String name : names) {
      if (!has(base, name)) {
        complete = false;
        break;
      }
    }
    if (complete) {
      pool.put(base.deepCopy(), "当前参数 / 预设");
    }
    for (JsonElement h : arr(c, "history")) {
      JsonObject copy = h.getAsJsonObject().deepCopy();
      merge(copy, fixed);
      pool.put(copy, "历史复用");
    }

    JsonObject seed = base.deepCopy();
    for (String name : names) {
      if (!has(seed, name) || (seed.has(name) && seed.get(name).isJsonNull())) {
        put(seed, name, new JsonPrimitive("候选"));
      }
    }

    String reason = "";
    require(!s(c, "source").equals(s(c, "target")), "需要不同的两端数据源");
    try (Connection a = connectionManager.connect(s(c, "source"));
        Connection z = connectionManager.connect(s(c, "target"))) {
      a.setReadOnly(true);
      z.setReadOnly(true);
      a.setAutoCommit(false);
      z.setAutoCommit(false);

      try {
        Plan plan = new Plan(renderer.render(s(c, "oldScript"), seed));
        SqlExecutionEngine.QUERY_LIMIT.set(36);
        JsonObject sampled = SqlExecutionEngine.executeQuery(a, plan.sample, props);
        a.rollback();
        for (JsonElement row : arr(sampled, "rows")) {
          pool.putIfAbsent(plan.fill(row.getAsJsonArray(), arr(sampled, "columns"), base, fixed), "联合采样");
        }
        if (n(sampled, "count", 0) == 0) {
          reason = "未采到目标数据";
        }
      } catch (Exception e) {
        reason = e.getMessage();
        try {
          a.rollback();
        } catch (Exception ignored) {
        }
      } finally {
        SqlExecutionEngine.QUERY_LIMIT.remove();
      }

      JsonObject rule = base.deepCopy();
      for (String name : names) {
        if (!has(rule, name)) {
          if (name.matches("(?i).*(pageSize|limit)$")) {
            put(rule, name, new JsonPrimitive(20));
          } else if (name.matches("(?i).*(pageNum|pageNo)$")) {
            put(rule, name, new JsonPrimitive(1));
          } else if (name.matches("(?i).*offset$")) {
            put(rule, name, new JsonPrimitive(0));
          }
        }
      }
      boolean anyRuleMatch = false;
      for (String x : names) {
        if (has(rule, x)) {
          anyRuleMatch = true;
          break;
        }
      }
      if (names.isEmpty() || (rule.size() > 0 && anyRuleMatch)) {
        pool.putIfAbsent(rule, "分页规则");
      }

      int attempts = 0;
      for (Map.Entry<JsonObject, String> entry : pool.entrySet()) {
        JsonObject p = entry.getKey();
        if (exclude != null && (p.equals(exclude) || p.size() == 0)) {
          continue;
        }
        if (deadlineNanos != Long.MAX_VALUE && System.nanoTime() - deadlineNanos >= 0) {
          reason = "采样时间已用完";
          break;
        }
        if (attempts++ >= 14 || choices.size() >= max) {
          break;
        }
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
          if (choices.size() >= max || attempts++ > 20) {
            break;
          }
          if (has(fixed, name) || !has(first, name)) {
            continue;
          }
          JsonObject p = first.deepCopy();
          put(p, name, JsonNull.INSTANCE);
          try {
            if (renderer
                .render(s(c, "oldScript"), first)
                .sql
                .equals(renderer.render(s(c, "oldScript"), p).sql)) {
              continue;
            }
            JsonObject t = validate(a, z, c, p);
            t.add("params", p);
            trials.add(t);
            if (b(t, "valid")) {
              choices.add(
                  jo("params", p, "note", "动态分支 · " + name + " 为空，两端已命中", "sampled", true));
            }
          } catch (Exception ignored) {
          }
        }
      }

      if (choices.size() == 0) {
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
    }
    return jo("names", names, "candidates", choices, "trials", trials);
  }
}
