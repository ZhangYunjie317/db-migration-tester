package com.dbmigration.tester.mcp;

import com.dbmigration.tester.engine.SqlClassifier;
import com.dbmigration.tester.mcp.McpMetadataInspector.TablePair;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.UnsupportedStatement;
import net.sf.jsqlparser.statement.merge.Merge;
import net.sf.jsqlparser.statement.select.WithItem;
import net.sf.jsqlparser.util.TablesNamesFinder;

/**
 * SQL 表名提取、标识符解析、MyBatis 动态标签预处理与 SQL 类型安全分类器。
 */
final class SqlTableExtractor {

  static final String SAFE_IDENT_PART = "(?:\"[A-Za-z_][\\w$]*\"|[A-Za-z_][\\w$]*)";
  static final Pattern SAFE_TABLE_PATTERN =
      Pattern.compile("^" + SAFE_IDENT_PART + "(?:\\." + SAFE_IDENT_PART + ")?$");
  private static final Pattern DIRECT_TABLE_REF_PATTERN =
      Pattern.compile(
          "(?i)\\b(?:JOIN|UPDATE|INTO|USING)\\s+(?:ONLY\\s+)?("
              + SAFE_IDENT_PART
              + "(?:\\."
              + SAFE_IDENT_PART
              + ")?)");
  private static final Pattern QUALIFIED_IDENT_AT_START =
      Pattern.compile("^(" + SAFE_IDENT_PART + "(?:\\." + SAFE_IDENT_PART + ")?)");
  private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("\\b([a-zA-Z_][\\w$]*)\\b");
  private static final Pattern FROM_KEYWORD_PATTERN = Pattern.compile("(?i)\\bFROM\\b");
  private static final Pattern WITH_KEYWORD_PATTERN = Pattern.compile("(?i)\\bWITH\\b");
  private static final Pattern FUNC_WITH_FROM_PATTERN =
      Pattern.compile("(?i)\\b(?:EXTRACT|TRIM|SUBSTRING|OVERLAY|POSITION)\\s*\\(");
  private static final Pattern MYBATIS_PARAM_PATTERN = Pattern.compile("[#$]\\{[^}]*\\}");
  static final Pattern XML_COMMENT_PATTERN = Pattern.compile("(?s)<!--.*?-->");
  static final Pattern XML_TAG_PATTERN =
      Pattern.compile("</?[a-zA-Z_][\\w:.-]*(?:\\s[^>]*)?/?>");
  private static final Pattern FOREACH_BLOCK_PATTERN =
      Pattern.compile("(?is)<foreach\\b([^>]*)>(.*?)</foreach\\s*>");
  private static final Pattern WHERE_TAG_OPEN_PATTERN = Pattern.compile("(?i)<where\\s*>");
  private static final Pattern SET_TAG_OPEN_PATTERN = Pattern.compile("(?i)<set\\s*>");
  private static final Pattern WHERE_LEADING_LOGIC_PATTERN =
      Pattern.compile("(?i)\\bWHERE\\s+(?:AND|OR)\\b");
  private static final Pattern SET_LEADING_COMMA_PATTERN = Pattern.compile("(?i)\\bSET\\s*,");
  private static final Pattern COMMA_BEFORE_WHERE_PATTERN =
      Pattern.compile(",\\s*(?=(?i)\\bWHERE\\b)");

  private static final Set<String> SQL_NON_TABLE_KEYWORDS =
      Collections.unmodifiableSet(
          new HashSet<String>(
              Arrays.asList(
                  "SELECT",
                  "FROM",
                  "WHERE",
                  "JOIN",
                  "INNER",
                  "LEFT",
                  "RIGHT",
                  "FULL",
                  "OUTER",
                  "CROSS",
                  "NATURAL",
                  "ON",
                  "USING",
                  "GROUP",
                  "ORDER",
                  "HAVING",
                  "UNION",
                  "INTERSECT",
                  "EXCEPT",
                  "MINUS",
                  "LIMIT",
                  "OFFSET",
                  "FETCH",
                  "CONNECT",
                  "START",
                  "MODEL",
                  "FOR",
                  "WINDOW",
                  "QUALIFY",
                  "SET",
                  "INTO",
                  "VALUES",
                  "WHEN",
                  "THEN",
                  "ELSE",
                  "END",
                  "AS",
                  "AND",
                  "OR",
                  "NOT",
                  "NULL",
                  "TRUE",
                  "FALSE",
                  "LATERAL",
                  "ONLY",
                  "TABLE",
                  "UNNEST",
                  "RETURNING",
                  "BY",
                  "WITH",
                  "RECURSIVE",
                  "CASE")));

  private static final Set<String> FROM_CLAUSE_STOP_KEYWORDS =
      Collections.unmodifiableSet(
          new HashSet<String>(
              Arrays.asList(
                  "WHERE",
                  "JOIN",
                  "INNER",
                  "LEFT",
                  "RIGHT",
                  "FULL",
                  "CROSS",
                  "NATURAL",
                  "ON",
                  "GROUP",
                  "ORDER",
                  "HAVING",
                  "UNION",
                  "INTERSECT",
                  "EXCEPT",
                  "MINUS",
                  "LIMIT",
                  "OFFSET",
                  "FETCH",
                  "CONNECT",
                  "START",
                  "MODEL",
                  "FOR",
                  "WINDOW",
                  "QUALIFY",
                  "SET",
                  "INTO",
                  "WHEN",
                  "RETURNING",
                  "VALUES")));

  private SqlTableExtractor() {}

  /**
   * 分别提取源端与目标端表清单（各自保留显式 Schema 与双引号精确大小写），
   * 按去 Schema 与去引号后的小写表名归并对齐，消除大小写重复查表及跨库 Schema 错配，并过滤 Oracle 哑表 DUAL/SYS.DUAL。
   */
  static List<TablePair> extractAlignedTables(String oldSql, String newSql) {
    Map<String, String> srcMap = extractTablesByShortName(oldSql);
    Map<String, String> tgtMap = extractTablesByShortName(newSql);
    Set<String> allKeys = new LinkedHashSet<String>(srcMap.keySet());
    allKeys.addAll(tgtMap.keySet());

    List<TablePair> pairs = new ArrayList<TablePair>(allKeys.size());
    for (String key : allKeys) {
      String srcSpec = srcMap.get(key);
      String tgtSpec = tgtMap.get(key);
      String resolvedSrc = srcSpec != null ? srcSpec : key;
      String resolvedTgt = tgtSpec != null ? tgtSpec : key;
      String display;
      if (srcSpec != null && tgtSpec != null) {
        if (srcSpec.equalsIgnoreCase(tgtSpec)) {
          display = srcSpec;
        } else if (findUnquotedDot(srcSpec) < 0) {
          display = srcSpec;
        } else if (findUnquotedDot(tgtSpec) < 0) {
          display = tgtSpec;
        } else {
          display = key;
        }
      } else if (srcSpec != null) {
        display = srcSpec;
      } else {
        display = tgtSpec;
      }
      pairs.add(new TablePair(key, resolvedSrc, resolvedTgt, display));
    }
    return pairs;
  }

  static List<String> extractTables(String oldSql, String newSql) {
    List<TablePair> pairs = extractAlignedTables(oldSql, newSql);
    List<String> out = new ArrayList<String>(pairs.size());
    for (TablePair pair : pairs) {
      out.add(pair.displayName);
    }
    return out;
  }

  static Map<String, String> extractTablesByShortName(String sql) {
    Map<String, String> map = new LinkedHashMap<String, String>();
    if (sql == null || sql.trim().isEmpty()) {
      return map;
    }

    String preprocessed = preprocessMyBatisForTableExtraction(sql);
    if (preprocessed.isEmpty()) {
      return map;
    }

    // Primary extractor: JSqlParser + SafeTablesNamesFinder
    List<String> parsedTables = tryExtractTablesWithJSqlParser(preprocessed);
    if (parsedTables != null) {
      for (String rawTbl : parsedTables) {
        addExtractedTable(map, rawTbl);
      }
      return map;
    }

    // Fallback extractor: Enhanced multi-dialect regex (supports comma joins, MERGE USING,
    // quoted identifiers, excludes CTEs and EXTRACT/TRIM/SUBSTRING(... FROM ...))
    List<String> fallbackTables = extractTablesWithEnhancedRegex(preprocessed);
    for (String rawTbl : fallbackTables) {
      addExtractedTable(map, rawTbl);
    }
    return map;
  }

  static boolean isDummyTable(String rawTbl) {
    if (rawTbl == null) {
      return false;
    }
    String tbl = rawTbl.trim();
    if (tbl.isEmpty()) {
      return false;
    }
    int dot = findUnquotedDot(tbl);
    if (dot < 0) {
      return "DUAL".equalsIgnoreCase(unquoteIdent(tbl));
    }
    String schema = unquoteIdent(tbl.substring(0, dot).trim());
    String name = unquoteIdent(tbl.substring(dot + 1).trim());
    return "DUAL".equalsIgnoreCase(name)
        && ("SYS".equalsIgnoreCase(schema) || "PUBLIC".equalsIgnoreCase(schema));
  }

  private static void addExtractedTable(Map<String, String> map, String rawTbl) {
    if (rawTbl == null) {
      return;
    }
    String tbl = rawTbl.trim();
    if (tbl.isEmpty() || !SAFE_TABLE_PATTERN.matcher(tbl).matches()) {
      return;
    }
    if (isDummyTable(tbl)) {
      return;
    }
    String key = shortTableKey(tbl);
    if (key.isEmpty() || SQL_NON_TABLE_KEYWORDS.contains(key.toUpperCase(Locale.ROOT))) {
      return;
    }
    String existing = map.get(key);
    if (existing == null || (findUnquotedDot(existing) < 0 && findUnquotedDot(tbl) >= 0)) {
      map.put(key, tbl);
    }
  }

  static String preprocessMyBatisForTableExtraction(String sql) {
    if (sql == null || sql.trim().isEmpty()) {
      return "";
    }
    String s = sql.replace("<![CDATA[", " ").replace("]]>", " ");
    s = XML_COMMENT_PATTERN.matcher(s).replaceAll(" ");
    // Preserve WHERE/SET semantics for MyBatis <where> / <set> tags so JSqlParser parses cleanly
    s = WHERE_TAG_OPEN_PATTERN.matcher(s).replaceAll(" WHERE ");
    s = SET_TAG_OPEN_PATTERN.matcher(s).replaceAll(" SET ");
    // Handle <foreach open="(" close=")" ...>...</foreach> with balanced parens
    Matcher fm = FOREACH_BLOCK_PATTERN.matcher(s);
    StringBuffer fsb = new StringBuffer();
    while (fm.find()) {
      String attrs = fm.group(1) == null ? "" : fm.group(1);
      String body = fm.group(2) == null ? "" : fm.group(2);
      boolean hasOpenParen = attrs.contains("open=\"(\"") || attrs.contains("open='('");
      boolean hasCloseParen = attrs.contains("close=\")\"") || attrs.contains("close=')'");
      String replacement = (hasOpenParen ? " ( " : " ") + body + (hasCloseParen ? " ) " : " ");
      fm.appendReplacement(fsb, Matcher.quoteReplacement(replacement));
    }
    fm.appendTail(fsb);
    s = fsb.toString();
    // Strip all remaining MyBatis XML tags BEFORE unescaping &lt;/&gt; so comparison expressions
    // like "a &lt;b ... c &gt;0" are never misidentified and deleted as XML tags.
    s = XML_TAG_PATTERN.matcher(s).replaceAll(" ");
    s =
        s.replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&");
    // Replace #{...} and ${...} placeholders with literal 1
    s = MYBATIS_PARAM_PATTERN.matcher(s).replaceAll(" 1 ");
    // Clean up dangling leading AND/OR right after WHERE, or comma right after SET / before WHERE
    s = WHERE_LEADING_LOGIC_PATTERN.matcher(s).replaceAll("WHERE ");
    s = SET_LEADING_COMMA_PATTERN.matcher(s).replaceAll("SET ");
    s = COMMA_BEFORE_WHERE_PATTERN.matcher(s).replaceAll(" ");
    s = s.trim();
    if (s.endsWith(";")) {
      s = s.substring(0, s.length() - 1).trim();
    }
    return s;
  }

  private static List<String> tryExtractTablesWithJSqlParser(String cleanedSql) {
    try {
      Statement stmt = CCJSqlParserUtil.parse(cleanedSql);
      if (stmt == null) {
        return null;
      }
      SafeTablesNamesFinder finder = new SafeTablesNamesFinder();
      List<String> found = finder.getTableList(stmt);
      return found == null ? Collections.<String>emptyList() : found;
    } catch (Throwable t) {
      if (t instanceof OutOfMemoryError || t instanceof ThreadDeath) {
        throw (Error) t;
      }
      return null;
    }
  }

  private static final class SafeTablesNamesFinder extends TablesNamesFinder {
    private final Set<String> normalizedCteNames = new HashSet<String>();

    @Override
    public void visit(WithItem withItem) {
      if (withItem == null) {
        return;
      }
      String name = withItem.getName();
      if (name != null && !name.trim().isEmpty()) {
        normalizedCteNames.add(unquoteIdent(name).toLowerCase(Locale.ROOT));
      }
      if (withItem.getSubSelect() != null) {
        super.visit(withItem);
      }
    }

    @Override
    public void visit(Table tableName) {
      if (tableName == null) {
        return;
      }
      String fq = extractTableName(tableName);
      if (fq == null || fq.trim().isEmpty()) {
        return;
      }
      if (findUnquotedDot(fq) < 0
          && normalizedCteNames.contains(unquoteIdent(fq).toLowerCase(Locale.ROOT))) {
        return;
      }
      super.visit(tableName);
    }

    @Override
    public void visit(Merge merge) {
      if (merge == null) {
        return;
      }
      if (merge.getWithItemsList() != null) {
        for (WithItem item : merge.getWithItemsList()) {
          if (item != null) {
            item.accept(this);
          }
        }
      }
      super.visit(merge);
      if (merge.getOnCondition() != null) {
        merge.getOnCondition().accept(this);
      }
    }

    @Override
    public void visit(UnsupportedStatement unsupportedStatement) {
      // Do not throw UnsupportedOperationException
    }
  }

  private static List<String> extractTablesWithEnhancedRegex(String sql) {
    String stripped = stripCommentsAndNonIdentLiterals(sql);
    String masked = maskFunctionFromClauses(stripped);
    Set<String> cteNames = extractCteNamesFallback(masked);

    List<String> out = new ArrayList<String>();

    // 1. Direct table references: JOIN / UPDATE / INTO / USING
    Matcher direct = DIRECT_TABLE_REF_PATTERN.matcher(masked);
    while (direct.find()) {
      String candidate = direct.group(1);
      if (isValidFallbackTable(candidate, cteNames)) {
        out.add(candidate);
      }
    }

    // 2. FROM clauses including Oracle comma-joins: FROM t_ord o, t_item i, "APP"."T_PAY" p
    Matcher fromMatcher = FROM_KEYWORD_PATTERN.matcher(masked);
    while (fromMatcher.find()) {
      int pos = fromMatcher.end();
      scanFromItemList(masked, pos, cteNames, out);
    }

    return out;
  }

  private static void scanFromItemList(
      String sql, int startPos, Set<String> cteNames, List<String> out) {
    int len = sql.length();
    int pos = startPos;
    while (pos < len) {
      pos = skipWhitespace(sql, pos);
      if (pos >= len) {
        break;
      }
      char c = sql.charAt(pos);
      if (c == ')' || c == ';') {
        break;
      }
      // Subquery or parenthesized join in FROM list: skip balanced parens
      if (c == '(') {
        pos = skipBalancedParens(sql, pos);
        pos = skipOptionalAlias(sql, pos);
      } else {
        // Optional ONLY / LATERAL / TABLE prefix
        String nextWord = peekWord(sql, pos);
        if ("ONLY".equalsIgnoreCase(nextWord)) {
          pos += nextWord.length();
          pos = skipWhitespace(sql, pos);
          nextWord = peekWord(sql, pos);
        }
        if (("LATERAL".equalsIgnoreCase(nextWord) || "TABLE".equalsIgnoreCase(nextWord))) {
          int afterKw = skipWhitespace(sql, pos + nextWord.length());
          if (afterKw < len && sql.charAt(afterKw) == '(') {
            pos = skipBalancedParens(sql, afterKw);
            pos = skipOptionalAlias(sql, pos);
          } else {
            break;
          }
        } else {
          if (nextWord != null
              && FROM_CLAUSE_STOP_KEYWORDS.contains(nextWord.toUpperCase(Locale.ROOT))) {
            break;
          }
          Matcher identMatcher = QUALIFIED_IDENT_AT_START.matcher(sql.substring(pos));
          if (!identMatcher.find()) {
            break;
          }
          String candidate = identMatcher.group(1);
          pos += identMatcher.end();
          // Skip function calls like FROM my_table_func(...)
          int afterIdent = skipWhitespace(sql, pos);
          if (afterIdent < len && sql.charAt(afterIdent) == '(') {
            pos = skipBalancedParens(sql, afterIdent);
            pos = skipOptionalAlias(sql, pos);
          } else {
            if (isValidFallbackTable(candidate, cteNames)) {
              out.add(candidate);
            }
            pos = skipOptionalAlias(sql, pos);
          }
        }
      }

      pos = skipWhitespace(sql, pos);
      if (pos < len && sql.charAt(pos) == ',') {
        pos++;
        continue;
      }
      break;
    }
  }

  private static int skipOptionalAlias(String sql, int startPos) {
    int len = sql.length();
    int pos = skipWhitespace(sql, startPos);
    if (pos >= len) {
      return pos;
    }
    String w = peekWord(sql, pos);
    if ("AS".equalsIgnoreCase(w)) {
      pos = skipWhitespace(sql, pos + w.length());
      w = peekWord(sql, pos);
      if (w != null && !FROM_CLAUSE_STOP_KEYWORDS.contains(w.toUpperCase(Locale.ROOT))) {
        return pos + w.length();
      }
      return pos;
    }
    if (w != null && !FROM_CLAUSE_STOP_KEYWORDS.contains(w.toUpperCase(Locale.ROOT))) {
      return pos + w.length();
    }
    return pos;
  }

  private static String peekWord(String sql, int pos) {
    int len = sql.length();
    if (pos >= len) {
      return null;
    }
    if (sql.charAt(pos) == '"') {
      int end = sql.indexOf('"', pos + 1);
      return end > pos ? sql.substring(pos, end + 1) : null;
    }
    char c = sql.charAt(pos);
    if (!(Character.isLetter(c) || c == '_')) {
      return null;
    }
    int end = pos + 1;
    while (end < len) {
      char ch = sql.charAt(end);
      if (Character.isLetterOrDigit(ch) || ch == '_' || ch == '$') {
        end++;
      } else {
        break;
      }
    }
    return sql.substring(pos, end);
  }

  private static int skipWhitespace(String sql, int pos) {
    int len = sql.length();
    while (pos < len && Character.isWhitespace(sql.charAt(pos))) {
      pos++;
    }
    return pos;
  }

  private static int skipBalancedParens(String sql, int openPos) {
    int len = sql.length();
    int depth = 0;
    int i = openPos;
    while (i < len) {
      char c = sql.charAt(i);
      if (c == '"') {
        i++;
        while (i < len && sql.charAt(i) != '"') {
          i++;
        }
      } else if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth--;
        if (depth <= 0) {
          return i + 1;
        }
      }
      i++;
    }
    return len;
  }

  private static boolean isValidFallbackTable(String candidate, Set<String> cteNames) {
    if (candidate == null || candidate.trim().isEmpty()) {
      return false;
    }
    String tbl = candidate.trim();
    if (!SAFE_TABLE_PATTERN.matcher(tbl).matches()) {
      return false;
    }
    if (isDummyTable(tbl)) {
      return false;
    }
    String shortKey = shortTableKey(tbl);
    if (SQL_NON_TABLE_KEYWORDS.contains(shortKey.toUpperCase(Locale.ROOT))) {
      return false;
    }
    if (findUnquotedDot(tbl) < 0 && cteNames.contains(shortKey)) {
      return false;
    }
    return true;
  }

  /**
   * 剥离 SQL 注释（支持嵌套块注释、行注释）及单引号/美元引号字面量，但保留双引号标识符 "..."。
   */
  private static String stripCommentsAndNonIdentLiterals(String sql) {
    if (sql == null || sql.isEmpty()) {
      return "";
    }
    int len = sql.length();
    StringBuilder out = new StringBuilder(len);
    int i = 0;
    while (i < len) {
      char c = sql.charAt(i);
      if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
        out.append(' ');
        i += 2;
        int depth = 1;
        while (i < len && depth > 0) {
          if (sql.charAt(i) == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
            depth++;
            i += 2;
          } else if (sql.charAt(i) == '*' && i + 1 < len && sql.charAt(i + 1) == '/') {
            depth--;
            i += 2;
          } else {
            i++;
          }
        }
      } else if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
        out.append(' ');
        i += 2;
        while (i < len && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
          i++;
        }
      } else if (c == '\'') {
        out.append("''");
        i++;
        while (i < len) {
          if (sql.charAt(i) == '\'') {
            if (i + 1 < len && sql.charAt(i + 1) == '\'') {
              i += 2;
              continue;
            }
            i++;
            break;
          }
          i++;
        }
      } else if (c == '$') {
        int tagEnd = findDollarQuoteEnd(sql, i);
        if (tagEnd > i) {
          String tag = sql.substring(i, tagEnd + 1);
          int closePos = sql.indexOf(tag, tagEnd + 1);
          if (closePos >= 0) {
            out.append("''");
            i = closePos + tag.length();
          } else {
            out.append(c);
            i++;
          }
        } else {
          out.append(c);
          i++;
        }
      } else if (c == '"') {
        // Preserve double-quoted identifiers verbatim
        int start = i;
        i++;
        while (i < len) {
          if (sql.charAt(i) == '"') {
            if (i + 1 < len && sql.charAt(i + 1) == '"') {
              i += 2;
              continue;
            }
            i++;
            break;
          }
          i++;
        }
        out.append(sql, start, i);
      } else {
        out.append(c);
        i++;
      }
    }
    return out.toString();
  }

  private static int findDollarQuoteEnd(String sql, int start) {
    int len = sql.length();
    int j = start + 1;
    if (j < len && sql.charAt(j) == '$') {
      return j;
    }
    if (j < len && (Character.isLetter(sql.charAt(j)) || sql.charAt(j) == '_')) {
      j++;
      while (j < len && (Character.isLetterOrDigit(sql.charAt(j)) || sql.charAt(j) == '_')) {
        j++;
      }
      if (j < len && sql.charAt(j) == '$') {
        return j;
      }
    }
    return -1;
  }

  /**
   * 屏蔽 EXTRACT(... FROM ...)、TRIM(... FROM ...)、SUBSTRING(... FROM ...) 括号内的内容，避免误把字段当表名。
   */
  private static String maskFunctionFromClauses(String sql) {
    if (sql == null || sql.isEmpty()) {
      return "";
    }
    char[] chars = sql.toCharArray();
    Matcher m = FUNC_WITH_FROM_PATTERN.matcher(sql);
    while (m.find()) {
      int openParen = m.end() - 1;
      int endPos = skipBalancedParens(sql, openParen);
      for (int i = openParen + 1; i < endPos - 1 && i < chars.length; i++) {
        chars[i] = ' ';
      }
    }
    return new String(chars);
  }

  /**
   * 从 WITH [RECURSIVE] cte1 [(cols)] AS (...), cte2 AS (...) 提取所有 CTE 名称（小写无引号）。
   */
  private static Set<String> extractCteNamesFallback(String sql) {
    Set<String> ctes = new HashSet<String>();
    if (sql == null || sql.isEmpty()) {
      return ctes;
    }
    int len = sql.length();
    Matcher wm = WITH_KEYWORD_PATTERN.matcher(sql);
    while (wm.find()) {
      int pos = skipWhitespace(sql, wm.end());
      String maybeRec = peekWord(sql, pos);
      if ("RECURSIVE".equalsIgnoreCase(maybeRec)) {
        pos = skipWhitespace(sql, pos + maybeRec.length());
      }
      while (pos < len) {
        String cteWord = peekWord(sql, pos);
        if (cteWord == null) {
          break;
        }
        String unquoted = unquoteIdent(cteWord);
        if (SQL_NON_TABLE_KEYWORDS.contains(unquoted.toUpperCase(Locale.ROOT))) {
          break;
        }
        pos = skipWhitespace(sql, pos + cteWord.length());
        // Optional column list: cte(a, b)
        if (pos < len && sql.charAt(pos) == '(') {
          pos = skipBalancedParens(sql, pos);
          pos = skipWhitespace(sql, pos);
        }
        String asKw = peekWord(sql, pos);
        if (!"AS".equalsIgnoreCase(asKw)) {
          break;
        }
        pos = skipWhitespace(sql, pos + asKw.length());
        // Optional [NOT] MATERIALIZED (PG 12+)
        String matKw = peekWord(sql, pos);
        if ("NOT".equalsIgnoreCase(matKw)) {
          pos = skipWhitespace(sql, pos + matKw.length());
          matKw = peekWord(sql, pos);
        }
        if ("MATERIALIZED".equalsIgnoreCase(matKw)) {
          pos = skipWhitespace(sql, pos + matKw.length());
        }
        if (pos >= len || sql.charAt(pos) != '(') {
          break;
        }
        ctes.add(unquoted.toLowerCase(Locale.ROOT));
        pos = skipBalancedParens(sql, pos);
        pos = skipWhitespace(sql, pos);
        if (pos < len && sql.charAt(pos) == ',') {
          pos = skipWhitespace(sql, pos + 1);
          continue;
        }
        break;
      }
    }
    return ctes;
  }

  static Set<String> extractUpperIdentifiers(String sql) {
    Set<String> tokens = new LinkedHashSet<String>();
    if (sql == null || sql.isEmpty()) {
      return tokens;
    }
    Matcher m = IDENTIFIER_PATTERN.matcher(sql);
    while (m.find()) {
      tokens.add(m.group(1).toUpperCase(Locale.ROOT));
    }
    return tokens;
  }

  /**
   * 优先解析 oldSql，若为空或 SqlClassifier.kind 失败则回退解析 newSql（与 StateService.classifyCaseSqlKind 语义一致）。
   */
  static String safeSqlKind(String oldSql, String newSql) {
    String kind = tryClassifySqlKind(oldSql);
    if (!kind.isEmpty()) {
      return kind;
    }
    return tryClassifySqlKind(newSql);
  }

  private static String tryClassifySqlKind(String sql) {
    if (sql == null || sql.trim().isEmpty()) {
      return "";
    }
    try {
      String cleaned = sql.replace("<![CDATA[", " ").replace("]]>", " ");
      cleaned = XML_COMMENT_PATTERN.matcher(cleaned).replaceAll(" ");
      cleaned = XML_TAG_PATTERN.matcher(cleaned).replaceAll(" ");
      cleaned =
          cleaned
              .replace("&lt;", "<")
              .replace("&gt;", ">")
              .replace("&quot;", "\"")
              .replace("&apos;", "'")
              .replace("&amp;", "&");
      return SqlClassifier.kind(cleaned);
    } catch (Exception e) {
      return "";
    }
  }

  static boolean isSafeTableIdentifier(String tableSpec) {
    return tableSpec != null && SAFE_TABLE_PATTERN.matcher(tableSpec.trim()).matches();
  }

  static boolean isTableReferencedInSql(String key, String combinedSql) {
    if (key == null || key.isEmpty() || combinedSql == null || combinedSql.isEmpty()) {
      return false;
    }
    return Pattern.compile(
            "(?i)\\b(?:FROM|JOIN|UPDATE|INTO|USING)\\s+(?:"
                + SAFE_IDENT_PART
                + "\\.)?\"?"
                + Pattern.quote(key)
                + "\"?(?![\\w$])")
        .matcher(combinedSql)
        .find();
  }

  static String shortTableKey(String tableSpec) {
    if (tableSpec == null) {
      return "";
    }
    String t = tableSpec.trim();
    int dot = findUnquotedDot(t);
    String shortName = dot >= 0 ? t.substring(dot + 1).trim() : t;
    return unquoteIdent(shortName).toLowerCase(Locale.ROOT);
  }

  static String unquoteIdent(String ident) {
    if (ident == null) {
      return "";
    }
    String t = ident.trim();
    if (t.length() >= 2 && t.charAt(0) == '"' && t.charAt(t.length() - 1) == '"') {
      return t.substring(1, t.length() - 1);
    }
    return t;
  }

  static boolean isQuotedIdent(String ident) {
    if (ident == null) {
      return false;
    }
    String t = ident.trim();
    return t.length() >= 2 && t.charAt(0) == '"' && t.charAt(t.length() - 1) == '"';
  }

  static int findUnquotedDot(String spec) {
    boolean inQuote = false;
    for (int i = 0; i < spec.length(); i++) {
      char c = spec.charAt(i);
      if (c == '"') {
        inQuote = !inQuote;
      } else if (c == '.' && !inQuote) {
        return i;
      }
    }
    return -1;
  }

  static TableRequest parseTableRequest(String spec) {
    String trimmed = spec.trim();
    String explicitSchema = null;
    boolean schemaQuoted = false;
    String rawTable = trimmed;
    boolean tableQuoted = false;

    int dot = findUnquotedDot(trimmed);
    if (dot > 0) {
      String rawSch = trimmed.substring(0, dot).trim();
      String rawTbl = trimmed.substring(dot + 1).trim();
      schemaQuoted = isQuotedIdent(rawSch);
      explicitSchema = unquoteIdent(rawSch);
      tableQuoted = isQuotedIdent(rawTbl);
      rawTable = unquoteIdent(rawTbl);
    } else {
      tableQuoted = isQuotedIdent(trimmed);
      rawTable = unquoteIdent(trimmed);
    }
    return new TableRequest(spec, explicitSchema, schemaQuoted, rawTable, tableQuoted);
  }

  static TablePair resolveRequestedPair(String tbl, String key, TablePair matched) {
    if (matched == null) {
      return new TablePair(key, tbl, tbl, tbl);
    }
    if (findUnquotedDot(tbl) < 0) {
      return new TablePair(key, matched.sourceSpec, matched.targetSpec, tbl);
    }
    boolean matchesSrc = tbl.equalsIgnoreCase(matched.sourceSpec);
    boolean matchesTgt = tbl.equalsIgnoreCase(matched.targetSpec);
    if (matchesSrc && !matchesTgt) {
      return new TablePair(key, tbl, matched.targetSpec, matched.displayName);
    }
    if (matchesTgt && !matchesSrc) {
      return new TablePair(key, matched.sourceSpec, tbl, matched.displayName);
    }
    return new TablePair(key, tbl, tbl, tbl);
  }

  static final class TableRequest {
    final String spec;
    final String explicitSchema;
    final boolean schemaQuoted;
    final String rawTable;
    final boolean tableQuoted;
    final String tableLower;
    String resolvedSchemaKey;

    TableRequest(
        String spec,
        String explicitSchema,
        boolean schemaQuoted,
        String rawTable,
        boolean tableQuoted) {
      this.spec = spec;
      this.explicitSchema =
          (explicitSchema != null && !explicitSchema.isEmpty()) ? explicitSchema : null;
      this.schemaQuoted = schemaQuoted;
      this.rawTable = rawTable;
      this.tableQuoted = tableQuoted;
      this.tableLower = rawTable.toLowerCase(Locale.ROOT);
    }

    String schemaCachePart() {
      if (explicitSchema == null) {
        return "";
      }
      return schemaQuoted ? ("q:" + explicitSchema) : explicitSchema.toLowerCase(Locale.ROOT);
    }

    String tableCachePart() {
      return tableQuoted ? ("q:" + rawTable) : tableLower;
    }

    String lookupKey() {
      return schemaCachePart() + "|" + tableCachePart();
    }
  }
}
