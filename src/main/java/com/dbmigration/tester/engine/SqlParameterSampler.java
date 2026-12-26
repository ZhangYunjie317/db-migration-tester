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
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.PreDestroy;
import org.springframework.stereotype.Component;

/**
 * 基于真实库表数据的联合参数采样、双端并发预查验证与动态分支生成引擎。
 */
@Component
public class SqlParameterSampler {

  private static final String IDENT = "(?:[a-zA-Z_][\\w$]*|\"[a-zA-Z_][\\w$]*\")";
  private static final String FIELD_REGEX = IDENT + "(?:\\." + IDENT + ")?";
  private static final Pattern UNSUPPORTED_PLAN_PATTERN =
      Pattern.compile("(?i)\\b(UNION|INTERSECT|MINUS|EXCEPT|CONNECT\\s+BY)\\b");
  private static final Pattern UPDATE_SET_PATTERN =
      Pattern.compile(
          "(?is)^UPDATE\\s+([\\w.$@\"]+)(?:\\s+(?:AS\\s+)?(?!SET\\b)([a-zA-Z_][\\w$]*))?\\s+SET\\s+");
  private static final Pattern DELETE_PREFIX_PATTERN =
      Pattern.compile(
          "(?is)^DELETE\\s+(?:FROM\\s+)?([\\w.$@\"]+)(?:\\s+(?:AS\\s+)?(?!WHERE\\b)([a-zA-Z_][\\w$]*))?\\s+(?=WHERE\\b)");
  private static final Pattern FUNC_COL_WRAPPER =
      Pattern.compile(
          "(?i)^(?:TRUNC|UPPER|LOWER|TRIM|LTRIM|RTRIM|NVL|COALESCE|TO_CHAR|TO_DATE)"
              + "\\s*\\(\\s*("
              + FIELD_REGEX
              + ")(?:\\s*,[^()]*)?\\s*\\)$");
  private static final Pattern COND_PATTERN =
      Pattern.compile(
          "(?i)^(.+?)\\s*(>=|<=|=|>|<|(?<=\\s|[)\"])(?:LIKE|BETWEEN|IN)\\b(?=\\s|\\(|'|\\?))\\s*(.*)$");
  private static final Pattern IN_PLACEHOLDERS_PATTERN =
      Pattern.compile("^\\(\\s*\\?(?:\\s*,\\s*\\?)*\\s*\\)$");

  private final ExecutorService validateExecutor = createValidateExecutor();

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

  private static ExecutorService createValidateExecutor() {
    final AtomicInteger seq = new AtomicInteger(1);
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            16,
            16,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(),
            new ThreadFactory() {
              @Override
              public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "dmt-param-val-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
              }
            });
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  @PreDestroy
  public void shutdown() {
    validateExecutor.shutdownNow();
  }

  public static class Plan {
    public BoundSqlResult sample = new BoundSqlResult();
    public List<String> names = new ArrayList<String>();
    public List<String> ops = new ArrayList<String>();
    public List<String> cols = new ArrayList<String>();
    public Map<String, JsonElement> defaults = new LinkedHashMap<String, JsonElement>();

    private final Map<String, String> arrayNames = new LinkedHashMap<String, String>();

    void mapCollections(Map<String, String> aliases) {
      for (String name : names) {
        if (!name.startsWith("__frch_")) {
          continue;
        }
        String alias = name.substring(7).replaceFirst("_\\d+$", "");
        String collection = aliases.get(alias);
        require(collection != null && !collection.isEmpty(),
            "无法识别 foreach 元素 " + alias + "，请为每个集合使用独立 item 名并传入数组");
        arrayNames.put(name, collection);
      }
    }

    private int offset = 0;

    private void add(String col, String op, BoundSqlResult src, int ix) {
      require(ix < src.names.size(), "需具名参数");
      cols.add(col);
      ops.add(op);
      names.add(src.names.get(ix));
    }

    private void addDefault(BoundSqlResult src, int ix, JsonElement value) {
      require(ix < src.names.size(), "需具名参数");
      defaults.put(src.names.get(ix), value);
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

    private static List<String> splitTopLevelOr(String expr) {
      List<String> result = new ArrayList<String>();
      int start = 0;
      while (start < expr.length()) {
        int end = DmlVerifier.findTopLevelKeyword(expr, start, "OR");
        if (end < 0) {
          result.add(expr.substring(start));
          break;
        }
        result.add(expr.substring(start, end));
        start = end + 2;
      }
      return result;
    }

    private static boolean hasSafeQuotedIdentifiersOnly(String stripped) {
      int idx = 0;
      int len = stripped.length();
      while (idx < len) {
        int open = stripped.indexOf('"', idx);
        if (open < 0) {
          return true;
        }
        int close = stripped.indexOf('"', open + 1);
        if (close < 0) {
          return false;
        }
        String ident = stripped.substring(open + 1, close);
        if (!ident.matches("[a-zA-Z_][\\w$]*")) {
          return false;
        }
        idx = close + 1;
      }
      return true;
    }

    private static String unwrapParens(String expr) {
      String cur = expr.trim();
      while (cur.startsWith("(")
          && DmlVerifier.findMatchingParen(cur, 0) == cur.length() - 1) {
        cur = cur.substring(1, cur.length() - 1).trim();
      }
      return cur;
    }

    private static final DateTimeFormatter SLASH_DATE_FMT =
        DateTimeFormatter.ofPattern("yyyy/MM/dd");
    private static final DateTimeFormatter ISO_DATETIME_FMT =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter SLASH_DATETIME_FMT =
        DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss");
    private static final DateTimeFormatter COMPACT_DATETIME_FMT =
        DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final Pattern ROWNUM_ALIAS_PATTERN =
        Pattern.compile("(?i)\\bROWNUM\\s+(?:AS\\s+)?(?:\"([a-zA-Z_][\\w$]*)\"|([a-zA-Z_][\\w$]*))");

    private static String detectToDateFormat(String upperNormalizedRhs) {
      if (upperNormalizedRhs.contains("'YYYY-MM-DD HH24:MI:SS'")) {
        return "isoDateTime";
      }
      if (upperNormalizedRhs.contains("'YYYY/MM/DD HH24:MI:SS'")) {
        return "slashDateTime";
      }
      if (upperNormalizedRhs.contains("'YYYYMMDDHH24MISS'")) {
        return "compactDateTime";
      }
      if (upperNormalizedRhs.contains("'YYYYMMDD'")) {
        return "compactDate";
      }
      if (upperNormalizedRhs.contains("'YYYY-MM-DD'")) {
        return "isoDate";
      }
      if (upperNormalizedRhs.contains("'YYYY/MM/DD'")) {
        return "slashDate";
      }
      return null;
    }

    private static LocalDateTime parseSampleDateTime(String str) {
      if (str == null) {
        return null;
      }
      String s = str.trim();
      if (s.matches("\\d{14}")) {
        return LocalDateTime.parse(s, COMPACT_DATETIME_FMT);
      }
      if (s.matches("\\d{8}")) {
        return LocalDate.parse(s, DateTimeFormatter.BASIC_ISO_DATE).atStartOfDay();
      }
      if (s.matches("\\d{4}[-/]\\d{2}[-/]\\d{2}")) {
        return LocalDate.parse(s.replace('/', '-')).atStartOfDay();
      }
      if (s.matches("\\d{4}[-/]\\d{2}[-/]\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?")) {
        String normalized = s.substring(0, 19).replace('/', '-').replace('T', ' ');
        return LocalDateTime.parse(normalized, ISO_DATETIME_FMT);
      }
      return null;
    }

    private static String formatSampleDateTime(LocalDateTime dt, String formatTag) {
      if ("isoDateTime".equals(formatTag)) {
        return dt.format(ISO_DATETIME_FMT);
      }
      if ("slashDateTime".equals(formatTag)) {
        return dt.format(SLASH_DATETIME_FMT);
      }
      if ("compactDateTime".equals(formatTag)) {
        return dt.format(COMPACT_DATETIME_FMT);
      }
      if ("slashDate".equals(formatTag)) {
        return dt.toLocalDate().format(SLASH_DATE_FMT);
      }
      if ("isoDate".equals(formatTag)) {
        return dt.toLocalDate().toString();
      }
      return dt.toLocalDate().format(DateTimeFormatter.BASIC_ISO_DATE);
    }

    private static boolean isRownumCol(String col) {
      return isRownumCol(col, null);
    }

    private static boolean isRownumCol(String col, String rownumAlias) {
      if (col == null) {
        return false;
      }
      String clean = col.replace("\"", "").trim();
      int dot = clean.lastIndexOf('.');
      if (dot >= 0) {
        clean = clean.substring(dot + 1);
      }
      return "ROWNUM".equalsIgnoreCase(clean)
          || (rownumAlias != null && !rownumAlias.isEmpty() && rownumAlias.equalsIgnoreCase(clean));
    }

    private static String extractRownumAlias(String selectSql) {
      int fromIdx = DmlVerifier.findTopLevelKeyword(selectSql, 0, "FROM");
      if (fromIdx <= 6) {
        return null;
      }
      String projection = selectSql.substring(6, fromIdx);
      Matcher m = ROWNUM_ALIAS_PATTERN.matcher(projection);
      if (m.find()) {
        return m.group(1) != null ? m.group(1) : m.group(2);
      }
      return null;
    }

    private static String extractInlineViewSelect(String fromPart) {
      String trimmed = fromPart.trim();
      if (!trimmed.startsWith("(")) {
        return null;
      }
      int closeIdx = DmlVerifier.findMatchingParen(trimmed, 0);
      if (closeIdx <= 1) {
        return null;
      }
      String afterParen = trimmed.substring(closeIdx + 1).trim();
      if (!afterParen.isEmpty()
          && !afterParen.matches("(?i)^(?:AS\\s+)?(?:" + IDENT + ")$")) {
        return null;
      }
      String inner = trimmed.substring(1, closeIdx).trim();
      if (!inner.regionMatches(true, 0, "SELECT", 0, 6)
          || inner.length() <= 6
          || !Character.isWhitespace(inner.charAt(6))) {
        return null;
      }
      return inner;
    }

    private static boolean isRownumPaginationWhere(String where, String rownumAlias) {
      if (where == null || where.trim().isEmpty()) {
        return false;
      }
      if (DmlVerifier.findTopLevelKeyword(where, 0, "OR") >= 0) {
        return false;
      }
      boolean hasRownumPredicate = false;
      for (String rawCond : conditions(where)) {
        String cond = unwrapParens(rawCond.trim());
        if (cond.isEmpty()) {
          continue;
        }
        Matcher m = COND_PATTERN.matcher(cond.replaceAll("\\s+", " "));
        if (m.matches()) {
          String col = extractColumn(m.group(1).trim());
          if (isRownumCol(col, rownumAlias)) {
            hasRownumPredicate = true;
            continue;
          }
        }
        if (DmlVerifier.countPlaceholders(cond) > 0) {
          return false;
        }
      }
      return hasRownumPredicate;
    }

    private void addRownumDefaults(
        String op, String rhs, BoundSqlResult v, String cond) {
      if ("BETWEEN".equals(op) && rhs.matches("(?i)\\?\\s+AND\\s+\\?")) {
        addDefault(v, offset++, new JsonPrimitive(1));
        addDefault(v, offset++, new JsonPrimitive(20));
      } else {
        require("?".equals(rhs), bindingHint(v, cond));
        int defaultVal = ">".equals(op) ? 0 : (">=".equals(op) ? 1 : 20);
        addDefault(v, offset++, new JsonPrimitive(defaultVal));
      }
    }

    private void processRownumPaginationWhere(
        String where, BoundSqlResult v, String rownumAlias) {
      for (String rawCond : conditions(where)) {
        String cond = unwrapParens(rawCond.trim());
        if (cond.isEmpty() || DmlVerifier.countPlaceholders(cond) == 0) {
          continue;
        }
        Matcher m = COND_PATTERN.matcher(cond.replaceAll("\\s+", " "));
        if (!m.matches()) {
          throw new IllegalArgumentException(bindingHint(v, cond));
        }
        String col = extractColumn(m.group(1).trim());
        if (!isRownumCol(col, rownumAlias)) {
          throw new IllegalArgumentException(bindingHint(v, cond));
        }
        String op = m.group(2).toUpperCase(Locale.ROOT);
        String rhs = m.group(3).trim();
        addRownumDefaults(op, rhs, v, cond);
      }
    }

    private static final String SIMPLE_IDENT = "[a-zA-Z_][\\w$]*";
    private static final String ALIASED_TABLE =
        "(" + FIELD_REGEX + ")\\s+(?:AS\\s+)?(" + SIMPLE_IDENT + ")";
    private static final Pattern SIMPLE_EXISTS =
        Pattern.compile(
            "(?is)^EXISTS\\s*\\(\\s*SELECT\\s+1\\s+FROM\\s+"
                + ALIASED_TABLE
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
        if (!inner.matches()
            || DmlVerifier.countPlaceholders(cond) == 0
            || DmlVerifier.findMatchingParen(cond, cond.indexOf('(')) != cond.length() - 1
            || outer.group(2).equalsIgnoreCase(inner.group(2))) {
          continue;
        }
        String body = inner.group(3).trim();
        String clean = SqlClassifier.stripCommentsAndLiterals(body);
        if (Pattern.compile("(?i)\\b(OR|SELECT|ORDER|GROUP|HAVING|LIMIT|OFFSET|FETCH|ROWNUM)\\b")
            .matcher(clean)
            .find()) {
          continue;
        }
        String a = Pattern.quote(outer.group(2)) + "\\." + IDENT;
        String b = Pattern.quote(inner.group(2)) + "\\." + IDENT;
        Pattern link =
            Pattern.compile("(?i)^(?:" + a + "\\s*=\\s*" + b + "|" + b + "\\s*=\\s*" + a + ")$");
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

    private void processPredicateList(List<String> predicates, BoundSqlResult v, List<String> keep) {
      for (String rawCond : predicates) {
        String cond = rawCond.trim();
        if (cond.isEmpty()) {
          continue;
        }
        if (DmlVerifier.countPlaceholders(cond) == 0) {
          keep.add(cond);
          continue;
        }
        // Handle parenthesized compound predicates: e.g. (a = ? OR b = ?) or (a = ? AND b = ?)
        String unwrapped = unwrapParens(cond);
        if (!unwrapped.equals(cond)) {
          if (DmlVerifier.findTopLevelKeyword(unwrapped, 0, "OR") >= 0) {
            processOrGroup(unwrapped, v, keep, false);
            continue;
          }
          if (DmlVerifier.findTopLevelKeyword(unwrapped, 0, "AND") >= 0) {
            processPredicateList(conditions(unwrapped), v, keep);
            continue;
          }
          cond = unwrapped;
        }

        require(
            !Pattern.compile("(?i)\\(\\s*SELECT\\b")
                .matcher(SqlClassifier.stripCommentsAndLiterals(cond))
                .find(),
            "子查询含绑定参数，需提供参数");
        int binds = DmlVerifier.countPlaceholders(cond);
        if (offset + binds <= v.names.size() && v.names.subList(offset, offset + binds)
            .stream().allMatch(name -> name.startsWith("__dbmtConstant"))) {
          keep.add(cond);
          for (int i = 0; i < binds; i++) {
            sample.values.add(v.values.get(offset));
            sample.types.add(v.types.get(offset++));
          }
          continue;
        }
        Matcher m = COND_PATTERN.matcher(cond.replaceAll("\\s+", " "));
        if (!m.matches()) throw new IllegalArgumentException(bindingHint(v, cond));
        String col = extractColumn(m.group(1).trim());
        if (col == null) throw new IllegalArgumentException(bindingHint(v, cond));
        String op = m.group(2).toUpperCase(Locale.ROOT);
        String rhs = m.group(3).trim();

        if (isRownumCol(col)) {
          addRownumDefaults(op, rhs, v, cond);
          continue;
        }

        if ("BETWEEN".equals(op) && rhs.matches("(?i)\\?\\s+AND\\s+\\?")) {
          add(col, ">=", v, offset++);
          add(col, "<=", v, offset++);
        } else if ("IN".equals(op)) {
          require(IN_PLACEHOLDERS_PATTERN.matcher(rhs).matches(), bindingHint(v, cond));
          int count = DmlVerifier.countPlaceholders(rhs);
          for (int k = 0; k < count; k++) {
            add(col, "=", v, offset++);
          }
        } else {
          require(
              "?".equals(rhs)
                  || ("LIKE".equals(op) && DmlVerifier.countPlaceholders(rhs) == 1)
                  || rhs.matches("(?i)TO_DATE\\s*\\(\\s*\\?.+"),
              bindingHint(v, cond));
          if (rhs.toUpperCase(Locale.ROOT).startsWith("TO_DATE")) {
            String mask = rhs.toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
            String formatTag = detectToDateFormat(mask);
            require(formatTag != null, "TO_DATE 日期格式需明确，请按 SQL 格式提供字符串");
            op = formatTag + ":" + op;
          }
          add(col, "LIKE".equals(op) && !"?".equals(rhs) ? "substring" : op, v, offset++);
        }
        keep.add(col + " IS NOT NULL");
      }
    }

    private void processOrGroup(
        String expr, BoundSqlResult v, List<String> keep, boolean topLevel) {
      List<String> branches = splitTopLevelOr(expr);
      if (topLevel) {
        // Reject ambiguous unparenthesized outer OR when any branch has no placeholder
        // (e.g. "WHERE a=? OR b=1").
        for (String br : branches) {
          require(DmlVerifier.countPlaceholders(br) > 0, "外层 OR 需人工确认");
        }
      }
      List<String> paramBranchFilters = new ArrayList<String>();
      for (String rawBranch : branches) {
        String br = rawBranch.trim();
        if (br.isEmpty()) {
          continue;
        }
        if (DmlVerifier.countPlaceholders(br) == 0) {
          // Non-parameterized branch inside a parenthesized OR: skip adding to sampling filter
          // so the probe selects rows that actually populate the parameterized columns.
          continue;
        }
        List<String> subKeep = new ArrayList<String>();
        processPredicateList(conditions(unwrapParens(br)), v, subKeep);
        if (!subKeep.isEmpty()) {
          paramBranchFilters.add(
              subKeep.size() == 1 ? subKeep.get(0) : "(" + String.join(" AND ", subKeep) + ")");
        }
      }
      if (!paramBranchFilters.isEmpty()) {
        // Combine parameterized branches with OR so mutually exclusive branch filters
        // (e.g. (type=1 AND a=?) OR (type=2 AND b=?)) do not contradict each other.
        keep.add(
            paramBranchFilters.size() == 1
                ? paramBranchFilters.get(0)
                : "(" + String.join(" OR ", paramBranchFilters) + ")");
      }
    }

    private String bindingHint(BoundSqlResult bound, String condition) {
      String name = offset < bound.names.size() ? bound.names.get(offset) : "_args";
      String shape = SqlClassifier.stripCommentsAndLiterals(condition)
          .replaceAll("\\b\\d+\\b", "?").replaceAll("\\s+", " ");
      return "参数 " + name + " 无法推导：" + shape.substring(0, Math.min(96, shape.length()))
          + "；请手动填写参数值 values，IN 集合传数组，日期按 SQL 格式传入";
    }

    public Plan(BoundSqlResult v) {
      String sql = SqlClassifier.stripComments(v.sql).trim();
      String type = SqlClassifier.kind(sql);
      require(!"MERGE".equals(type), "MERGE 请核对关联条件并使用回滚测试");
      require(!"INSERT".equals(type), "新增值须按业务规则提供");
      String stripped = SqlClassifier.stripCommentsAndLiterals(sql);
      require(
          hasSafeQuotedIdentifiersOnly(stripped),
          "带引号标识符超出支持范围，需根据原 SQL 手动提供 values");
      Matcher unsupported = UNSUPPORTED_PLAN_PATTERN.matcher(stripped);
      if (unsupported.find()) {
        throw new IllegalArgumentException("不自动改写 " + unsupported.group()
            + "，请按各分支的绑定参数提供 values：" + v.names);
      }
      require(
          !Pattern.compile("(?i)\\(\\s*SELECT\\b").matcher(stripped).find()
              || "SELECT".equals(type),
          "写操作子查询需人工确认");

      String ctePrefix = "";
      if ("SELECT".equals(type)) {
        String mainSelect = sql;
        if (sql.regionMatches(true, 0, "WITH", 0, 4)
            && sql.length() > 4
            && Character.isWhitespace(sql.charAt(4))) {
          int mainSelectIdx = DmlVerifier.findTopLevelKeyword(sql, 4, "SELECT");
          require(mainSelectIdx > 4, "无法识别 CTE 主查询");
          ctePrefix = sql.substring(0, mainSelectIdx).trim();
          require(DmlVerifier.countPlaceholders(ctePrefix) == 0, "CTE 内部含绑定参数，需人工确认");
          mainSelect = sql.substring(mainSelectIdx).trim();
        }
        parseSelect(mainSelect, v, ctePrefix);
      } else {
        String from;
        if ("UPDATE".equals(type)) {
          Matcher m = UPDATE_SET_PATTERN.matcher(sql);
          require(m.find(), "更新条件不明确");
          int setStart = m.end();
          int whereIdx = DmlVerifier.findTopLevelKeyword(sql, setStart, "WHERE");
          require(whereIdx > setStart, "更新条件不明确");
          String setPart = sql.substring(setStart, whereIdx).trim();
          String wherePart = sql.substring(whereIdx + 5).trim();
          offset = DmlVerifier.countPlaceholders(setPart);
          String tableTarget = m.group(1) + (m.group(2) != null ? " " + m.group(2) : "");
          from = tableTarget + " WHERE " + wherePart;
        } else {
          Matcher dm = DELETE_PREFIX_PATTERN.matcher(sql);
          if (dm.find()) {
            String tableTarget = dm.group(1) + (dm.group(2) != null ? " " + dm.group(2) : "");
            from = tableTarget + " " + sql.substring(dm.end()).trim();
          } else {
            from = sql.replaceFirst("(?i)^DELETE\\s+(?:FROM\\s+)?", "");
          }
        }
        buildSampleFromClause(from, type, v, ctePrefix);
      }
      require(!cols.isEmpty() || !defaults.isEmpty(), "无可推导参数");
      require("SELECT".equals(SqlClassifier.kind(sample.sql)), "采样仅限查询");
    }

    private void parseSelect(String mainSelect, BoundSqlResult v, String ctePrefix) {
      int fromIndex = DmlVerifier.findTopLevelKeyword(mainSelect, 0, "FROM");
      require(
          mainSelect.regionMatches(true, 0, "SELECT", 0, 6)
              && fromIndex > 0
              && DmlVerifier.countPlaceholders(mainSelect.substring(0, fromIndex)) == 0,
          "不支持的投影参数");
      String from = mainSelect.substring(fromIndex + 4).trim();
      int wherePos = DmlVerifier.findTopLevelKeyword(from, 0, "WHERE");
      require(wherePos > 0, "缺少可采样的 WHERE 或关联条件带参");
      String fromPart = from.substring(0, wherePos).trim();
      String whereAll = from.substring(wherePos + 5).trim();
      String where = trimWhereTail(whereAll);

      String innerSelect = extractInlineViewSelect(fromPart);
      if (innerSelect != null && DmlVerifier.countPlaceholders(innerSelect) > 0) {
        String rownumAlias = extractRownumAlias(innerSelect);
        if (isRownumPaginationWhere(where, rownumAlias)) {
          parseSelect(innerSelect, v, ctePrefix);
          processRownumPaginationWhere(where, v, rownumAlias);
          return;
        }
      }
      buildSampleFromClause(from, "SELECT", v, ctePrefix);
    }

    private static String trimWhereTail(String whereAll) {
      int end = whereAll.length();
      for (String word : new String[] {"ORDER", "GROUP", "HAVING", "FETCH", "LIMIT", "OFFSET"}) {
        int pos = DmlVerifier.findTopLevelKeyword(whereAll, 0, word);
        if (pos >= 0) {
          end = Math.min(end, pos);
        }
      }
      return whereAll.substring(0, end).trim();
    }

    private void buildSampleFromClause(
        String from, String type, BoundSqlResult v, String ctePrefix) {
      int wherePos = DmlVerifier.findTopLevelKeyword(from, 0, "WHERE");
      require(wherePos > 0, "缺少可采样的 WHERE 或关联条件带参");
      String fromPart = from.substring(0, wherePos).trim();
      String whereAll = from.substring(wherePos + 5).trim();
      require(DmlVerifier.countPlaceholders(fromPart) == 0, "缺少可采样的 WHERE 或关联条件带参");

      String where = trimWhereTail(whereAll);
      List<String> keep = new ArrayList<String>();
      if (DmlVerifier.findTopLevelKeyword(where, 0, "OR") >= 0) {
        processOrGroup(where, v, keep, true);
      } else {
        List<String> predicates = conditions(where);
        if ("SELECT".equals(type)) {
          fromPart = expandExists(fromPart, predicates);
        }
        processPredicateList(predicates, v, keep);
      }

      String selectCols = cols.isEmpty() ? "1" : String.join(",", cols);
      String whereClause = keep.isEmpty() ? "" : " WHERE " + String.join(" AND ", keep);
      sample.sql =
          (ctePrefix.isEmpty() ? "" : ctePrefix + " ")
              + "SELECT "
              + selectCols
              + " FROM "
              + fromPart
              + whereClause;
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
      for (Map.Entry<String, JsonElement> def : defaults.entrySet()) {
        if (!has(fixed, def.getKey())) {
          put(p, def.getKey(), def.getValue().deepCopy());
        }
      }
      for (int i = 0; i < names.size(); i++) {
        String bound = names.get(i);
        String name = arrayNames.getOrDefault(bound, bound);
        if (has(fixed, name) && !arrayNames.containsKey(bound)) {
          continue;
        }
        JsonElement v = row.get(i);
        String op = ops.get(i);
        if (v == null || v.isJsonNull()) {
          continue;
        }
        String str = v.getAsString();
        int jdbcType = i < columns.size() ? n(columns.get(i).getAsJsonObject(), "jdbcType", 0) : 0;
        int colonIdx = op.indexOf(':');
        String formatTag = colonIdx > 0 ? op.substring(0, colonIdx) : null;
        boolean formatted = formatTag != null;
        String relation = formatted ? op.substring(colonIdx + 1) : op;
        boolean range = relation.startsWith(">") || relation.startsWith("<");
        boolean calendarKey = name.matches("(?i).*(date|day|dt)(?:_?(min|max|from|to|start|end))?$");
        LocalDateTime parsedDt =
            (formatted || (range && calendarKey && str.matches("\\d{8}")))
                ? parseSampleDateTime(str)
                : null;
        if (parsedDt != null) {
          // Probe a narrow window around a real matching row, retaining other filters.
          if (range) {
            parsedDt = parsedDt.plusDays(relation.startsWith(">") ? -1 : 1);
          }
          String text = formatSampleDateTime(parsedDt, formatted ? formatTag : "compactDate");
          v = !formatted && v.getAsJsonPrimitive().isNumber()
              ? new JsonPrimitive(Integer.parseInt(text)) : new JsonPrimitive(text);
        } else if ("=".equals(op) && jdbcType == java.sql.Types.DATE && str.length() == 10) {
          v = jo("$type", "date", "value", str);
        } else if ("=".equals(op)
            && (jdbcType == java.sql.Types.TIMESTAMP || jdbcType == java.sql.Types.DATE)
            && str.length() >= 19) {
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
        if (arrayNames.containsKey(bound)) {
          JsonArray one = new JsonArray();
          one.add(v);
          v = one;
        }
        put(p, name, v);
      }
      return p;
    }
  }

  // Probe only mandatory top-level literal equalities on one simple table.
  private String fixedCondition(Connection db, String sql) {
    try {
      if (!"SELECT".equals(SqlClassifier.kind(sql)) || sql.contains("--") || sql.contains("/*")) return "";
      int from = DmlVerifier.findTopLevelKeyword(sql, 0, "FROM");
      int where = DmlVerifier.findTopLevelKeyword(sql, 0, "WHERE");
      if (from < 0 || where <= from) return "";
      String table = sql.substring(from + 4, where).trim();
      String filter = sql.substring(where + 5);
      if (!table.matches("[a-zA-Z_]\\w*(?:\\.\\w+)?(?:\\s+\\w+)?")
          || DmlVerifier.findTopLevelKeyword(filter, 0, "OR") >= 0
          || Pattern.compile("(?i)\\b(UNION|INTERSECT|MINUS|EXCEPT)\\b").matcher(filter).find()) return "";
      int probes = 0;
      for (String part : Plan.conditions(filter)) {
        String term = part.trim();
        if (!term.matches("[a-zA-Z_]\\w*(?:\\.\\w+)?\\s*=\\s*'[\\w -]{1,64}'")) continue;
        if (++probes > 4) break;
        try (java.sql.PreparedStatement st = db.prepareStatement("SELECT 1 FROM " + table + " WHERE " + term)) {
          st.setMaxRows(1);
          st.setQueryTimeout(2);
          try (java.sql.ResultSet rs = st.executeQuery()) {
            if (!rs.next()) return "源库固定条件 " + term + " 无记录，调整绑定值无法命中";
          }
        }
      }
    } catch (Exception ignored) {
      // A failed probe is never evidence of an empty table.
    }
    return "";
  }

  public String diagnoseEmpty(Connection db, JsonObject c, JsonObject values) {
    return fixedCondition(db, renderer.render(s(c, "oldScript"), values).sql);
  }

  private long resolveValidateTimeoutMs() {
    int baseTimeout =
        (props != null && props.getSampleTimeoutSeconds() > 0)
            ? props.getSampleTimeoutSeconds()
            : 8;
    return Math.max(30_000L, (baseTimeout + 20L) * 1000L);
  }

  public JsonObject validate(
      final Connection a, final Connection z, JsonObject c, JsonObject p) throws Exception {
    return validate(a, z, c, p, resolveValidateTimeoutMs());
  }

  JsonObject validate(
      final Connection a, final Connection z, JsonObject c, JsonObject p, long timeoutMs)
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

    final BoundSqlResult fx = x;
    final BoundSqlResult fy = y;
    final AtomicBoolean oracleDone = new AtomicBoolean(false);
    final AtomicBoolean gaussDone = new AtomicBoolean(false);
    final AtomicReference<java.sql.Statement> oracleStmtRef =
        new AtomicReference<java.sql.Statement>();
    final AtomicReference<java.sql.Statement> gaussStmtRef =
        new AtomicReference<java.sql.Statement>();
    final long effectiveTimeoutMs = Math.max(50L, timeoutMs);
    final long deadlineNanos =
        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveTimeoutMs);

    Future<Integer> oracleFuture = null;
    Future<Integer> gaussFuture = null;
    try {
      oracleFuture =
          validateExecutor.submit(
              new Callable<Integer>() {
                @Override
                public Integer call() throws Exception {
                  SqlExecutionEngine.QUERY_LIMIT.set(1);
                  SqlExecutionEngine.setActiveStatementHolder(oracleStmtRef);
                  try {
                    return n(SqlExecutionEngine.executeQuery(a, fx, props), "count", 0);
                  } finally {
                    oracleStmtRef.set(null);
                    SqlExecutionEngine.clearActiveStatementHolder();
                    SqlExecutionEngine.QUERY_LIMIT.remove();
                    oracleDone.set(true);
                  }
                }
              });
      gaussFuture =
          validateExecutor.submit(
              new Callable<Integer>() {
                @Override
                public Integer call() throws Exception {
                  SqlExecutionEngine.QUERY_LIMIT.set(1);
                  SqlExecutionEngine.setActiveStatementHolder(gaussStmtRef);
                  try {
                    return n(SqlExecutionEngine.executeQuery(z, fy, props), "count", 0);
                  } finally {
                    gaussStmtRef.set(null);
                    SqlExecutionEngine.clearActiveStatementHolder();
                    SqlExecutionEngine.QUERY_LIMIT.remove();
                    gaussDone.set(true);
                  }
                }
              });

      Integer nx = null;
      Integer ny = null;
      Exception firstErr = null;
      try {
        long remain = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
        nx = oracleFuture.get(remain, TimeUnit.MILLISECONDS);
      } catch (TimeoutException te) {
        firstErr =
            new TimeoutException("参数预查验证超时（超过 " + effectiveTimeoutMs + " ms）");
      } catch (ExecutionException ee) {
        firstErr =
            ee.getCause() instanceof Exception
                ? (Exception) ee.getCause()
                : new RuntimeException(ee.getCause());
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        firstErr = ie;
      }

      if (firstErr == null) {
        try {
          long remain =
              Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
          ny = gaussFuture.get(remain, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
          firstErr =
              new TimeoutException("参数预查验证超时（超过 " + effectiveTimeoutMs + " ms）");
        } catch (ExecutionException ee) {
          firstErr =
              ee.getCause() instanceof Exception
                  ? (Exception) ee.getCause()
                  : new RuntimeException(ee.getCause());
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          firstErr = ie;
        }
      }

      if (firstErr != null) {
        if (!oracleDone.get()) {
          oracleFuture.cancel(true);
          SqlExecutionEngine.cancelStatementQuietly(oracleStmtRef.get());
        }
        if (!gaussDone.get()) {
          gaussFuture.cancel(true);
          SqlExecutionEngine.cancelStatementQuietly(gaussStmtRef.get());
        }
        if (!oracleDone.get()) {
          JdbcConnectionManager.markPoisoned(a);
        }
        if (!gaussDone.get()) {
          JdbcConnectionManager.markPoisoned(z);
        }
        throw firstErr;
      }
      int leftCount = nx == null ? 0 : nx;
      int rightCount = ny == null ? 0 : ny;
      return jo("oracle", leftCount > 0, "gauss", rightCount > 0,
          "bothEmpty", "SELECT".equals(kind) && leftCount == 0 && rightCount == 0,
          "valid", leftCount > 0 && rightCount > 0);
    } finally {
      if (oracleFuture != null && !oracleDone.get()) {
        oracleFuture.cancel(true);
        SqlExecutionEngine.cancelStatementQuietly(oracleStmtRef.get());
        JdbcConnectionManager.markPoisoned(a);
      }
      if (gaussFuture != null && !gaussDone.get()) {
        gaussFuture.cancel(true);
        SqlExecutionEngine.cancelStatementQuietly(gaussStmtRef.get());
        JdbcConnectionManager.markPoisoned(z);
      }
      try {
        if (!JdbcConnectionManager.isPoisoned(a) && !a.getAutoCommit()) {
          a.rollback();
        }
      } finally {
        if (!JdbcConnectionManager.isPoisoned(z) && !z.getAutoCommit()) {
          z.rollback();
        }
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
    if (exclude == null && !b(c, "pending")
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
    if (complete && (!names.isEmpty() || !base.entrySet().isEmpty())) {
      pool.put(base.deepCopy(), "当前参数 / 预设");
    }
    for (JsonElement h : arr(c, "history")) {
      JsonObject copy = h.getAsJsonObject().deepCopy();
      merge(copy, fixed);
      pool.put(copy, "历史复用");
    }

    // Render one placeholder per foreach. MyBatis calls these __frch_<item>_<index>.
    Map<String, String> collections = new LinkedHashMap<String, String>();
    String duplicateForeachAlias = null;
    Matcher tags = Pattern.compile("(?is)<foreach\\b[^>]*>").matcher(s(c, "oldScript"));
    while (tags.find()) {
      Matcher attrs = Pattern.compile("(?i)\\b(collection|item)\\s*=\\s*['\"]([\\w.]+)['\"]")
          .matcher(tags.group());
      Map<String, String> attributes = new LinkedHashMap<String, String>();
      while (attrs.find()) {
        attributes.put(attrs.group(1).toLowerCase(Locale.ROOT), attrs.group(2));
      }
      String key = attributes.get("collection");
      String alias = attributes.get("item");
      if (key != null && alias != null) {
        String prev = collections.get(alias);
        if (prev == null) {
          collections.put(alias, key);
        } else if (!prev.equals(key)) {
          collections.put(alias, "");
          if (duplicateForeachAlias == null) {
            duplicateForeachAlias = alias;
          }
        }
      }
    }
    JsonObject seed = base.deepCopy();
    for (String name : names) {
      if (!has(seed, name) || (seed.has(name) && seed.get(name).isJsonNull())) {
        put(seed, name, new JsonPrimitive("候选"));
      }
    }

    for (String key : collections.values()) {
      if (!key.isEmpty()) {
        JsonArray probe = new JsonArray();
        probe.add("候选");
        put(seed, key, probe);
      }
    }
    String reason = "";
    require(!s(c, "source").equals(s(c, "target")), "需要不同的两端数据源");
    Connection[] pair =
        SqlExecutionEngine.connectPair(
            validateExecutor, connectionManager, s(c, "source"), s(c, "target"), false);
    try (Connection a = pair[0];
        Connection z = pair[1]) {
      try {
        if (duplicateForeachAlias != null) {
          throw new IllegalArgumentException(
              "无法识别 foreach 元素 "
                  + duplicateForeachAlias
                  + "，请为每个集合使用独立 item 名并传入数组");
        }
        Plan plan = new Plan(renderer.render(s(c, "oldScript"), seed));
        plan.mapCollections(collections);
        SqlExecutionEngine.QUERY_LIMIT.set(36);
        JsonObject sampled = SqlExecutionEngine.executeQuery(a, plan.sample, props);
        if (!a.getAutoCommit()) {
          a.rollback();
        }
        for (JsonElement row : arr(sampled, "rows")) {
          pool.putIfAbsent(
              plan.fill(row.getAsJsonArray(), arr(sampled, "columns"), base, fixed), "联合采样");
        }
        if (n(sampled, "count", 0) == 0) {
          reason = "源库联合采样为 0 行，请核对固定条件及关联关系，勿反复尝试同一参数";
        }
      } catch (Exception e) {
        reason = e.getMessage();
        try {
          if (!a.getAutoCommit()) {
            a.rollback();
          }
        } catch (Exception ignored) {
        }
      } finally {
        SqlExecutionEngine.QUERY_LIMIT.remove();
      }

      if (!reason.isEmpty() && pool.isEmpty() && System.nanoTime() < deadlineNanos) {
        try {
          String fixedReason = diagnoseEmpty(a, c, seed);
          if (!fixedReason.isEmpty()) reason = fixedReason;
        } catch (RuntimeException ignored) {
          // Preserve the original rendering failure.
        }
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
        String firstSql = renderer.render(s(c, "oldScript"), first).sql;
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
            if (firstSql.equals(renderer.render(s(c, "oldScript"), p).sql)) {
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
                "待 DevAgent 补充 · "
                    + (reason == null || reason.isEmpty() ? "未找到双方有效的组合，查看验证记录" : reason)));
      }
    }
    return jo("names", names, "candidates", choices, "trials", trials);
  }
}
