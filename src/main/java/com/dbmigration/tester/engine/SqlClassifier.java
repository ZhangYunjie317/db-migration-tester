package com.dbmigration.tester.engine;

import static com.dbmigration.tester.util.JsonUtil.require;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SQL 安全分类与子句检测工具。
 * 先剥离注释与单引号字符串字面量，避免被注释或字面量绕过或误伤。
 */
public final class SqlClassifier {

  private static final Pattern STMT_PATTERN =
      Pattern.compile("(?i)^(SELECT|INSERT|UPDATE|DELETE|MERGE)\\b");
  private static final Pattern SELECT_START_PATTERN = Pattern.compile("(?i)^SELECT\\b");
  private static final Pattern WITH_CTE_PATTERN = Pattern.compile("(?i)^WITH\\b");
  private static final Pattern WITH_PLSQL_PATTERN =
      Pattern.compile("(?i)\\bWITH\\s+(?:FUNCTION|PROCEDURE)\\b");
  private static final Pattern CTE_WRITE_PATTERN =
      Pattern.compile("(?i)\\b(INSERT|UPDATE|DELETE|MERGE)\\b");
  private static final Pattern SELECT_KEYWORD_PATTERN = Pattern.compile("(?i)\\bSELECT\\b");
  private static final Pattern SELECT_UNSAFE_PATTERN =
      Pattern.compile(
          "(?i)\\bFOR\\s+(?:UPDATE|SHARE|NO\\s+KEY\\s+UPDATE|KEY\\s+SHARE)\\b"
              + "|\\bLOCK\\s+IN\\s+SHARE\\s+MODE\\b"
              + "|\\bSELECT\\b[\\s\\S]*?\\bINTO\\b");
  private static final Pattern PARENTHESIZED_SELECT_TAIL_PATTERN =
      Pattern.compile("(?i)^(?:UNION|INTERSECT|EXCEPT|MINUS|ORDER\\s+BY|LIMIT|OFFSET|FETCH)\\b");
  private static final Pattern DANGEROUS_PROBE_FUNC_PATTERN =
      Pattern.compile(
          "(?i)\\b(pg_sleep|pg_sleep_for|pg_sleep_until|pg_terminate_backend|pg_cancel_backend"
              + "|pg_reload_conf|pg_read_file|pg_read_binary_file|pg_stat_file|pg_ls_dir"
              + "|pg_ls_logdir|pg_ls_waldir|pg_ls_tmpdir|pg_advisory_lock|pg_advisory_xact_lock"
              + "|lo_import|lo_export|dblink|dblink_exec|dblink_connect|dblink_send_query|setval"
              + "|utl_http|utl_inaddr|utl_file|utl_tcp|utl_smtp|utl_url|httpuritype"
              + "|dbms_lock|dbms_session|dbms_scheduler|dbms_pipe)\\b"
              + "|\\.\"?nextval\"?\\b"
              + "|\\b\"?nextval\"?\\s*\\(");
  private static final Pattern EXPLAIN_START_PATTERN = Pattern.compile("(?i)^EXPLAIN\\b");
  private static final Pattern EXPLAIN_UNSAFE_OPTION_PATTERN =
      Pattern.compile("(?i)\\b(?:ANALY[ZS]E|PERFORMANCE)\\b");
  private static final Pattern EXPLAIN_PLAN_FOR_PATTERN =
      Pattern.compile(
          "(?i)^EXPLAIN\\s+PLAN(?:\\s+SET\\s+STATEMENT_ID\\s*=\\s*'[^']*')?"
              + "(?:\\s+INTO\\s+(?:SYS\\.PLAN_TABLE\\$|PLAN_TABLE))?\\s+FOR\\b");
  private static final Pattern EXPLAIN_LEADING_UNSAFE_PATTERN =
      Pattern.compile("(?i)^(?:ANALY[ZS]E|PERFORMANCE)\\b");
  private static final Pattern SUSPICIOUS_POST_ESCAPE_PATTERN =
      Pattern.compile(
          "(?i);|\\b(INSERT|UPDATE|DELETE|MERGE|DROP|ALTER|TRUNCATE|CREATE|GRANT|REVOKE|EXEC|EXECUTE|CALL)\\b");
  private static final Pattern DUAL_ONLY_FROM_PATTERN =
      Pattern.compile("(?i)^(?:SYS\\.)?DUAL(?:\\s+(?:AS\\s+)?[a-zA-Z_][\\w$]*)?$");
  private static final Pattern EXPLAIN_VERBOSE_PATTERN =
      Pattern.compile("(?i)^EXPLAIN\\s+VERBOSE\\b");
  private static final Pattern EXPLAIN_PAREN_PREFIX_PATTERN =
      Pattern.compile("(?i)^EXPLAIN\\s*\\(");
  private static final Pattern SAFE_EXPLAIN_OPTION_TOKEN_PATTERN =
      Pattern.compile(
          "(?i)^[\\s,]*(?:(?:COSTS|VERBOSE|BUFFERS|FORMAT|JSON|TEXT|XML|YAML|TIMING|SUMMARY"
              + "|SETTINGS|NODES|NUM_NODES|CPU|DETAIL|TRUE|FALSE|ON|OFF|0|1)(?:\\s+|\\s*,\\s*|$))*$");
  private static final Pattern WHERE_PATTERN = Pattern.compile("(?i)\\bWHERE\\b");
  private static final Pattern ORDER_BY_PATTERN = Pattern.compile("(?i)\\bORDER\\s+BY\\b");
  private static final String UNCLOSED_MSG = "SQL 包含未闭合的引号或注释";

  private SqlClassifier() {}

  /**
   * 剥离块注释（含 PG/openGauss 嵌套块注释）、行注释以及多方言字符串字面量（'...'、E'...'、
   * $$...$$/$tag$...$tag$、Oracle q'...'），同时完整扫描双引号标识符 "..." 防引号错位。
   */
  public static String stripCommentsAndLiterals(String sql) {
    return strip(sql, true);
  }

  static String stripComments(String sql) {
    return strip(sql, false);
  }

  private static String strip(String sql, boolean maskLiterals) {
    return strip(sql, maskLiterals, false);
  }

  private static String stripForKindCheck(String sql) {
    return strip(sql, true, true);
  }

  private static String strip(String sql, boolean maskLiterals, boolean maskQuotedIdentifiers) {
    if (sql == null || sql.isEmpty()) {
      return "";
    }
    if (sql.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("SQL 禁止包含非法空字符");
    }
    int len = sql.length();
    StringBuilder out = new StringBuilder(len);
    int i = 0;
    while (i < len) {
      char c = sql.charAt(i);
      if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
        // Reject nested block comments to prevent Oracle/H2/MySQL vs PG/openGauss lexical differential
        out.append(' ');
        i += 2;
        boolean closed = false;
        while (i < len) {
          char cur = sql.charAt(i);
          if (cur == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
            throw new IllegalArgumentException(
                "安全拦截：SQL 禁止包含嵌套块注释 /* ... /* ... */");
          } else if (cur == '*' && i + 1 < len && sql.charAt(i + 1) == '/') {
            i += 2;
            closed = true;
            break;
          } else {
            i++;
          }
        }
        if (!closed) {
          throw new IllegalArgumentException(UNCLOSED_MSG);
        }
      } else if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
        // Line comment -- ...
        out.append(' ');
        i += 2;
        while (i < len && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
          i++;
        }
      } else if (c == '"') {
        // Double-quoted identifier "..." with "" escape
        int start = i;
        i++;
        boolean closed = false;
        while (i < len) {
          if (sql.charAt(i) == '"') {
            if (i + 1 < len && sql.charAt(i + 1) == '"') {
              i += 2;
              continue;
            }
            i++;
            closed = true;
            break;
          }
          i++;
        }
        if (!closed) {
          throw new IllegalArgumentException(UNCLOSED_MSG);
        }
        out.append(maskQuotedIdentifiers ? "\"_\"" : sql.substring(start, i));
      } else if (c == '$' && (i == 0 || !isIdentChar(sql.charAt(i - 1)))) {
        // PG/openGauss dollar-quoted string $$...$$ or $tag$...$tag$
        int tagEnd = matchDollarQuoteTagEnd(sql, i);
        if (tagEnd > i) {
          int start = i;
          String tag = sql.substring(i, tagEnd + 1);
          int closeIdx = sql.indexOf(tag, tagEnd + 1);
          if (closeIdx < 0) {
            throw new IllegalArgumentException(UNCLOSED_MSG);
          }
          i = closeIdx + tag.length();
          out.append(maskLiterals ? "''" : sql.substring(start, i));
        } else {
          out.append(c);
          i++;
        }
      } else if ((c == 'E' || c == 'e')
          && i + 1 < len
          && sql.charAt(i + 1) == '\''
          && (i == 0 || !isIdentChar(sql.charAt(i - 1)))) {
        // PG/openGauss escape string E'...' with \' and \\ and ''
        int start = i;
        i += 2;
        boolean closed = false;
        while (i < len) {
          char cur = sql.charAt(i);
          if (cur == '\\') {
            if (i + 1 >= len) {
              break;
            }
            i += 2;
            continue;
          }
          if (cur == '\'') {
            if (i + 1 < len && sql.charAt(i + 1) == '\'') {
              i += 2;
              continue;
            }
            i++;
            closed = true;
            break;
          }
          i++;
        }
        if (!closed) {
          throw new IllegalArgumentException(UNCLOSED_MSG);
        }
        out.append(maskLiterals ? "''" : sql.substring(start, i));
      } else if (isOracleAltQuoteStart(sql, i)) {
        // Oracle alternative quoting [nN]?[qQ]'<delim>...<delim>'
        int start = i;
        int prefixLen = (c == 'n' || c == 'N') ? 3 : 2;
        if (i + prefixLen >= len) {
          throw new IllegalArgumentException(UNCLOSED_MSG);
        }
        char openDelim = sql.charAt(i + prefixLen);
        if (Character.isWhitespace(openDelim)) {
          out.append(c);
          i++;
        } else {
          char closeDelim = matchingOracleDelim(openDelim);
          int j = i + prefixLen + 1;
          boolean closed = false;
          while (j < len) {
            if (sql.charAt(j) == closeDelim && j + 1 < len && sql.charAt(j + 1) == '\'') {
              i = j + 2;
              closed = true;
              break;
            }
            j++;
          }
          if (!closed) {
            throw new IllegalArgumentException(UNCLOSED_MSG);
          }
          out.append(maskLiterals ? "''" : sql.substring(start, i));
        }
      } else if (c == '\'') {
        // Standard SQL single-quoted string '...' with '' escape;
        // guard against backslash-quote lexical differential (e.g. '\''; DELETE FROM t -- ')
        int start = i;
        i++;
        boolean closed = false;
        int consecutiveBackslashes = 0;
        while (i < len) {
          char cur = sql.charAt(i);
          if (cur == '\\') {
            consecutiveBackslashes++;
            i++;
            continue;
          }
          if (cur == '\'') {
            if (i + 1 < len && sql.charAt(i + 1) == '\'') {
              if ((consecutiveBackslashes & 1) == 1) {
                throw new IllegalArgumentException(
                    "安全拦截：SQL 字符串字面量包含可疑的反斜杠引号转义序列");
              }
              consecutiveBackslashes = 0;
              i += 2;
              continue;
            }
            if ((consecutiveBackslashes & 1) == 1) {
              String literalText = sql.substring(start, i + 1);
              boolean safeEscapeLiteral =
                  "'\\'".equals(literalText)
                      && endsWithKeyword(out, "ESCAPE")
                      && !hasSuspiciousPostEscapeSql(sql, i + 1);
              if (!safeEscapeLiteral) {
                throw new IllegalArgumentException(
                    "安全拦截：SQL 字符串字面量包含可疑的反斜杠引号转义序列");
              }
            }
            i++;
            closed = true;
            break;
          }
          consecutiveBackslashes = 0;
          i++;
        }
        if (!closed) {
          throw new IllegalArgumentException(UNCLOSED_MSG);
        }
        out.append(maskLiterals ? "''" : sql.substring(start, i));
      } else {
        out.append(c);
        i++;
      }
    }
    return out.toString();
  }

  private static boolean endsWithKeyword(StringBuilder sb, String keyword) {
    int end = sb.length();
    while (end > 0 && Character.isWhitespace(sb.charAt(end - 1))) {
      end--;
    }
    int kLen = keyword.length();
    if (end < kLen) {
      return false;
    }
    int start = end - kLen;
    if (start > 0 && isIdentChar(sb.charAt(start - 1))) {
      return false;
    }
    for (int j = 0; j < kLen; j++) {
      if (Character.toUpperCase(sb.charAt(start + j)) != Character.toUpperCase(keyword.charAt(j))) {
        return false;
      }
    }
    return true;
  }

  private static boolean hasSuspiciousPostEscapeSql(String sql, int fromIdx) {
    if (fromIdx >= sql.length()) {
      return false;
    }
    return SUSPICIOUS_POST_ESCAPE_PATTERN.matcher(sql.substring(fromIdx)).find();
  }

  private static boolean isIdentChar(char c) {
    return (c >= 'a' && c <= 'z')
        || (c >= 'A' && c <= 'Z')
        || (c >= '0' && c <= '9')
        || c == '_'
        || c == '$';
  }

  private static boolean isDollarTagStart(char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
  }

  private static boolean isDollarTagPart(char c) {
    return isDollarTagStart(c) || (c >= '0' && c <= '9');
  }

  private static int matchDollarQuoteTagEnd(String sql, int start) {
    int len = sql.length();
    if (start + 1 >= len) {
      return -1;
    }
    char next = sql.charAt(start + 1);
    if (next == '$') {
      return start + 1;
    }
    if (!isDollarTagStart(next)) {
      return -1;
    }
    int j = start + 2;
    while (j < len && isDollarTagPart(sql.charAt(j))) {
      j++;
    }
    return (j < len && sql.charAt(j) == '$') ? j : -1;
  }

  private static boolean isOracleAltQuoteStart(String sql, int i) {
    if (i > 0 && isIdentChar(sql.charAt(i - 1))) {
      return false;
    }
    int len = sql.length();
    char c = sql.charAt(i);
    if ((c == 'q' || c == 'Q') && i + 1 < len && sql.charAt(i + 1) == '\'') {
      return true;
    }
    if ((c == 'n' || c == 'N')
        && i + 2 < len
        && (sql.charAt(i + 1) == 'q' || sql.charAt(i + 1) == 'Q')
        && sql.charAt(i + 2) == '\'') {
      return true;
    }
    return false;
  }

  private static char matchingOracleDelim(char open) {
    switch (open) {
      case '[':
        return ']';
      case '{':
        return '}';
      case '(':
        return ')';
      case '<':
        return '>';
      default:
        return open;
    }
  }

  private static boolean hasBalancedParens(String s) {
    int depth = 0;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth--;
        if (depth < 0) {
          return false;
        }
      }
    }
    return depth == 0;
  }

  private static int findMatchingParen(String s, int openIdx) {
    if (openIdx < 0 || openIdx >= s.length() || s.charAt(openIdx) != '(') {
      return -1;
    }
    int depth = 0;
    for (int i = openIdx; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth--;
        if (depth == 0) {
          return i;
        }
      }
    }
    return -1;
  }

  private static String unwrapFullOuterParens(String s) {
    String cur = s.trim();
    while (cur.startsWith("(") && findMatchingParen(cur, 0) == cur.length() - 1) {
      cur = cur.substring(1, cur.length() - 1).trim();
    }
    return cur;
  }

  /**
   * 识别单条 SQL 语句类型（SELECT / INSERT / UPDATE / DELETE / MERGE），并校验安全边界。
   */
  public static String kind(String sql) {
    require(sql != null && !sql.trim().isEmpty(), "缺少 SQL");
    String stripped = stripForKindCheck(sql).trim();
    require(!stripped.isEmpty(), "缺少 SQL");
    if (stripped.endsWith(";")) {
      stripped = stripped.substring(0, stripped.length() - 1).trim();
    }
    require(!stripped.isEmpty(), "缺少 SQL");
    require(!stripped.contains(";"), "禁止多语句或分号，请手动整理");

    String k;
    if (stripped.startsWith("(")) {
      require(hasBalancedParens(stripped), "括号不匹配，请检查 SQL 语法");
      String unwrapped = unwrapFullOuterParens(stripped);
      String lead = unwrapped.replaceFirst("^(?:\\(\\s*)+", "");
      require(
          !WITH_PLSQL_PATTERN.matcher(stripped).find(),
          "禁止包含 WITH FUNCTION / WITH PROCEDURE 的 PL/SQL 声明");
      require(
          (SELECT_START_PATTERN.matcher(lead).find() || WITH_CTE_PATTERN.matcher(lead).find())
              && !CTE_WRITE_PATTERN.matcher(stripped).find()
              && SELECT_KEYWORD_PATTERN.matcher(stripped).find(),
          "仅允许单条 SELECT / INSERT / UPDATE / DELETE / MERGE（括号包裹仅支持只读 SELECT）");
      if (unwrapped.startsWith("(")) {
        int closeIdx = findMatchingParen(unwrapped, 0);
        require(closeIdx > 0, "括号不匹配，请检查 SQL 语法");
        String tail = unwrapped.substring(closeIdx + 1).trim();
        require(
            tail.isEmpty() || PARENTHESIZED_SELECT_TAIL_PATTERN.matcher(tail).find(),
            "仅允许单条 SELECT / INSERT / UPDATE / DELETE / MERGE（括号包裹仅支持只读 SELECT）");
      }
      k = "SELECT";
    } else if (WITH_CTE_PATTERN.matcher(stripped).find()) {
      require(
          !WITH_PLSQL_PATTERN.matcher(stripped).find(),
          "禁止包含 WITH FUNCTION / WITH PROCEDURE 的 PL/SQL 声明");
      require(
          !CTE_WRITE_PATTERN.matcher(stripped).find()
              && SELECT_KEYWORD_PATTERN.matcher(stripped).find(),
          "仅允许单条 SELECT / INSERT / UPDATE / DELETE / MERGE（只读 WITH ... SELECT 禁止包含写入操作）");
      k = "SELECT";
    } else {
      Matcher m = STMT_PATTERN.matcher(stripped);
      require(m.find(), "仅允许单条 SELECT / INSERT / UPDATE / DELETE / MERGE（CTE 等需人工处理）");
      k = m.group(1).toUpperCase(Locale.ROOT);
    }

    if ("SELECT".equals(k)) {
      require(
          !WITH_PLSQL_PATTERN.matcher(stripped).find(),
          "禁止包含 WITH FUNCTION / WITH PROCEDURE 的 PL/SQL 声明");
      require(!SELECT_UNSAFE_PATTERN.matcher(stripped).find(), "不允许带锁或写入的 SELECT");
    }
    return k;
  }

  /**
   * 严格校验只读探查 SQL：必须为单条安全 SELECT，且剥离注释与字面量后不含高危副作用/DoS 函数或序列递增调用。
   */
  public static void assertReadOnlyProbeSafe(String sql) {
    String k = kind(sql);
    require("SELECT".equals(k), "仅允许只读 SELECT 查询（支持只读 WITH ... SELECT）");
    String strippedKeepIdents = stripCommentsAndLiterals(sql);
    Matcher dm = DANGEROUS_PROBE_FUNC_PATTERN.matcher(strippedKeepIdents);
    if (dm.find()) {
      throw new IllegalArgumentException(
          "只读探查禁止调用具有副作用或高危风险的函数/序列: " + dm.group().trim());
    }
  }

  /**
   * 判断 SQL 是否为安全的只读 EXPLAIN 语句（禁止 ANALYZE / PERFORMANCE，且内部主体满足 assertReadOnlyProbeSafe）。
   */
  public static boolean isSafeExplain(String sql) {
    if (sql == null || sql.trim().isEmpty()) {
      return false;
    }
    try {
      String strippedForCheck = stripForKindCheck(sql).trim();
      if (strippedForCheck.endsWith(";")) {
        strippedForCheck = strippedForCheck.substring(0, strippedForCheck.length() - 1).trim();
      }
      if (strippedForCheck.isEmpty() || strippedForCheck.contains(";")) {
        return false;
      }
      if (!EXPLAIN_START_PATTERN.matcher(strippedForCheck).find()) {
        return false;
      }

      String noComments = stripComments(sql).trim();
      if (noComments.endsWith(";")) {
        noComments = noComments.substring(0, noComments.length() - 1).trim();
      }
      String body;
      Matcher planFor = EXPLAIN_PLAN_FOR_PATTERN.matcher(noComments);
      Matcher verbose = EXPLAIN_VERBOSE_PATTERN.matcher(noComments);
      Matcher parenPrefix = EXPLAIN_PAREN_PREFIX_PATTERN.matcher(noComments);
      if (planFor.find()) {
        String prefix = stripForKindCheck(noComments.substring(0, planFor.end()));
        if (EXPLAIN_UNSAFE_OPTION_PATTERN.matcher(prefix).find()) {
          return false;
        }
        body = noComments.substring(planFor.end()).trim();
      } else if (parenPrefix.find()) {
        int openParen = noComments.indexOf('(', parenPrefix.start());
        int closeParen = findMatchingParen(noComments, openParen);
        if (closeParen < 0) {
          return false;
        }
        String optsText = noComments.substring(openParen + 1, closeParen).trim();
        if (EXPLAIN_UNSAFE_OPTION_PATTERN.matcher(optsText).find()
            || (!optsText.isEmpty()
                && !SAFE_EXPLAIN_OPTION_TOKEN_PATTERN.matcher(optsText).matches())) {
          return false;
        }
        body = noComments.substring(closeParen + 1).trim();
      } else if (verbose.find()) {
        body = noComments.substring(verbose.end()).trim();
      } else {
        Matcher plain = EXPLAIN_START_PATTERN.matcher(noComments);
        if (!plain.find()) {
          return false;
        }
        body = noComments.substring(plain.end()).trim();
      }
      if (body.isEmpty() || EXPLAIN_LEADING_UNSAFE_PATTERN.matcher(body).find()) {
        return false;
      }
      assertReadOnlyProbeSafe(body);
      return true;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /**
   * 判断 SQL（剥离注释与字面量后）在顶层括号深度 0 是否包含独立 WHERE 子句。
   */
  public static boolean hasWhereClause(String sql) {
    if (sql == null || sql.isEmpty()) {
      return false;
    }
    return findTopLevelKeyword(stripForKindCheck(sql), 0, "WHERE") >= 0;
  }

  /**
   * 判断 SQL（剥离注释与字面量后）在顶层括号深度 0 是否包含独立 ORDER BY 子句。
   */
  public static boolean hasOrderBy(String sql) {
    if (sql == null || sql.isEmpty()) {
      return false;
    }
    return findTopLevelKeywordSequence(stripForKindCheck(sql), 0, "ORDER", "BY") >= 0;
  }

  /**
   * 判断 MERGE 语句是否具备明确的有界过滤条件（防止无条件全表 MERGE）：
   * 1) USING 来源为有界子查询（含顶层 WHERE/LIMIT/FETCH）、单行 DUAL/无 FROM 投影或 VALUES；
   * 2) 无 USING 时为 VALUES 形式（如 H2 MERGE INTO ... KEY(...) VALUES(...)）或含顶层 WHERE；
   * 3) 否则必须具备顶层 WHERE，且若含 WHEN NOT MATCHED 分支也必须具备过滤条件。
   */
  public static boolean hasBoundedMergeFilter(String sql) {
    if (sql == null || sql.trim().isEmpty()) {
      return false;
    }
    String stripped = stripForKindCheck(sql).trim();
    if (stripped.endsWith(";")) {
      stripped = stripped.substring(0, stripped.length() - 1).trim();
    }
    int usingIdx = findTopLevelKeyword(stripped, 0, "USING");
    if (usingIdx < 0) {
      return findTopLevelKeyword(stripped, 0, "VALUES") >= 0
          || findTopLevelKeyword(stripped, 0, "WHERE") >= 0;
    }
    int pos = usingIdx + 5;
    while (pos < stripped.length() && Character.isWhitespace(stripped.charAt(pos))) {
      pos++;
    }
    int afterUsing = pos;
    if (pos < stripped.length() && stripped.charAt(pos) == '(') {
      int closeParen = findMatchingParen(stripped, pos);
      if (closeParen < 0) {
        return false;
      }
      afterUsing = closeParen + 1;
      String usingBody = unwrapFullOuterParens(stripped.substring(pos + 1, closeParen));
      if (isBoundedUsingSource(usingBody)) {
        return true;
      }
    }
    int whereAfterUsing = findTopLevelKeyword(stripped, afterUsing, "WHERE");
    if (whereAfterUsing < 0) {
      return false;
    }
    int whenNotMatched =
        findTopLevelKeywordSequence(stripped, afterUsing, "WHEN", "NOT", "MATCHED");
    if (whenNotMatched < 0) {
      return true;
    }
    return findTopLevelKeyword(stripped, whenNotMatched, "WHERE") >= 0;
  }

  private static boolean isBoundedUsingSource(String usingBody) {
    if (usingBody == null || usingBody.isEmpty()) {
      return false;
    }
    if (findTopLevelKeyword(usingBody, 0, "VALUES") == 0) {
      return true;
    }
    if (SELECT_START_PATTERN.matcher(usingBody).find()) {
      if (findTopLevelKeyword(usingBody, 0, "WHERE") >= 0
          || findTopLevelKeyword(usingBody, 0, "LIMIT") >= 0
          || findTopLevelKeyword(usingBody, 0, "FETCH") >= 0) {
        return true;
      }
      int fromIdx = findTopLevelKeyword(usingBody, 0, "FROM");
      if (fromIdx < 0) {
        return true;
      }
      String fromTail = usingBody.substring(fromIdx + 4).trim();
      return DUAL_ONLY_FROM_PATTERN.matcher(fromTail).matches();
    }
    return false;
  }

  private static int findTopLevelKeyword(String stripped, int fromIdx, String keyword) {
    if (stripped == null || stripped.isEmpty()) {
      return -1;
    }
    int len = stripped.length();
    int kLen = keyword.length();
    int depth = 0;
    for (int i = Math.max(0, fromIdx); i < len; i++) {
      char c = stripped.charAt(i);
      if (c == '(') {
        depth++;
      } else if (c == ')') {
        if (depth > 0) {
          depth--;
        }
      } else if (depth == 0 && i + kLen <= len) {
        if (stripped.regionMatches(true, i, keyword, 0, kLen)) {
          boolean leftOk = (i == 0) || !isIdentChar(stripped.charAt(i - 1));
          boolean rightOk = (i + kLen == len) || !isIdentChar(stripped.charAt(i + kLen));
          if (leftOk && rightOk) {
            return i;
          }
        }
      }
    }
    return -1;
  }

  private static int findTopLevelKeywordSequence(
      String stripped, int fromIdx, String... keywords) {
    if (stripped == null || stripped.isEmpty() || keywords == null || keywords.length == 0) {
      return -1;
    }
    int searchPos = Math.max(0, fromIdx);
    int len = stripped.length();
    while (searchPos < len) {
      int firstPos = findTopLevelKeyword(stripped, searchPos, keywords[0]);
      if (firstPos < 0) {
        return -1;
      }
      int cur = firstPos + keywords[0].length();
      boolean allMatched = true;
      for (int k = 1; k < keywords.length; k++) {
        int wsStart = cur;
        while (cur < len && Character.isWhitespace(stripped.charAt(cur))) {
          cur++;
        }
        if (cur == wsStart) {
          allMatched = false;
          break;
        }
        String kw = keywords[k];
        int kwLen = kw.length();
        if (cur + kwLen > len
            || !stripped.regionMatches(true, cur, kw, 0, kwLen)
            || (cur + kwLen < len && isIdentChar(stripped.charAt(cur + kwLen)))) {
          allMatched = false;
          break;
        }
        cur += kwLen;
      }
      if (allMatched) {
        return firstPos;
      }
      searchPos = firstPos + keywords[0].length();
    }
    return -1;
  }
}
