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
  private static final Pattern WITH_CTE_PATTERN = Pattern.compile("(?i)^WITH\\b");
  private static final Pattern CTE_WRITE_PATTERN =
      Pattern.compile("(?i)\\b(INSERT|UPDATE|DELETE|MERGE)\\b");
  private static final Pattern SELECT_KEYWORD_PATTERN = Pattern.compile("(?i)\\bSELECT\\b");
  private static final Pattern SELECT_UNSAFE_PATTERN =
      Pattern.compile(
          "(?i)\\bFOR\\s+(?:UPDATE|SHARE|NO\\s+KEY\\s+UPDATE|KEY\\s+SHARE)\\b"
              + "|\\bLOCK\\s+IN\\s+SHARE\\s+MODE\\b"
              + "|\\bSELECT\\b[\\s\\S]*?\\bINTO\\b");
  private static final Pattern WHERE_PATTERN = Pattern.compile("(?i)\\bWHERE\\b");
  private static final Pattern ORDER_BY_PATTERN = Pattern.compile("(?i)\\bORDER\\s+BY\\b");

  private SqlClassifier() {}

  /**
   * 剥离块注释（/* ... *\/）、行注释（-- ...）以及单引号字符串字面量（'...'，含 '' 转义）：
   * 字面量替换为 ''，注释替换为空格。
   */
  public static String stripCommentsAndLiterals(String sql) {
    return strip(sql, true);
  }

  static String stripComments(String sql) {
    return strip(sql, false);
  }

  private static String strip(String sql, boolean maskLiterals) {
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
        while (i < len) {
          if (sql.charAt(i) == '*' && i + 1 < len && sql.charAt(i + 1) == '/') {
            i += 2;
            break;
          }
          i++;
        }
      } else if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
        out.append(' ');
        i += 2;
        while (i < len && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
          i++;
        }
      } else if (c == '\'') {
        int start = i;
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
        out.append(maskLiterals ? "''" : sql.substring(start, i));
      } else {
        out.append(c);
        i++;
      }
    }
    return out.toString();
  }

  /**
   * 识别单条 SQL 语句类型（SELECT / INSERT / UPDATE / DELETE / MERGE），并校验安全边界。
   */
  public static String kind(String sql) {
    require(sql != null && !sql.trim().isEmpty(), "缺少 SQL");
    String stripped = stripCommentsAndLiterals(sql).trim();
    require(!stripped.isEmpty(), "缺少 SQL");
    require(!stripped.contains(";"), "禁止多语句或分号，请手动整理");

    String k;
    if (WITH_CTE_PATTERN.matcher(stripped).find()) {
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
      require(!SELECT_UNSAFE_PATTERN.matcher(stripped).find(), "不允许带锁或写入的 SELECT");
    }
    return k;
  }

  /**
   * 判断 SQL（剥离注释与字面量后）是否包含独立 WHERE 子句。
   */
  public static boolean hasWhereClause(String sql) {
    if (sql == null || sql.isEmpty()) {
      return false;
    }
    return WHERE_PATTERN.matcher(stripCommentsAndLiterals(sql)).find();
  }

  /**
   * 判断 SQL（剥离注释与字面量后）是否包含独立 ORDER BY 子句。
   */
  public static boolean hasOrderBy(String sql) {
    if (sql == null || sql.isEmpty()) {
      return false;
    }
    return ORDER_BY_PATTERN.matcher(stripCommentsAndLiterals(sql)).find();
  }
}
