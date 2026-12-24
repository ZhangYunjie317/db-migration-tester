package com.dbmigration.tester.engine;

import static com.dbmigration.tester.util.JsonUtil.G;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.dbmigration.tester.model.BoundSqlResult;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * DML 写操作前后验证语句推导与变更核验器。
 * 支持嵌套括号、单引号字符串字面量与函数表达式（如 SYSDATE、NOW()、NVL(?, 'a')、'DONE'）。
 */
@Component
public class DmlVerifier {

  private static final Pattern INSERT_PREFIX =
      Pattern.compile("(?is)^INSERT\\s+INTO\\s+([\\w.$@]+)\\s*\\(");
  private static final Pattern VALUES_PREFIX = Pattern.compile("(?is)^VALUES\\s*\\(");
  private static final Pattern DELETE_PATTERN =
      Pattern.compile("(?is)^DELETE\\s+FROM\\s+([\\w.$@]+)\\s+WHERE\\s+(.+)$");
  private static final Pattern UPDATE_PREFIX =
      Pattern.compile("(?is)^UPDATE\\s+([\\w.$@]+)\\s+SET\\s+");

  public BoundSqlResult verifyBound(BoundSqlResult x) {
    if (x == null || x.sql == null) {
      return null;
    }
    String q = x.sql.trim();

    // 1. INSERT INTO table (cols) VALUES (vals)
    Matcher ins = INSERT_PREFIX.matcher(q);
    if (ins.find()) {
      String table = ins.group(1);
      int openCols = ins.end() - 1;
      int closeCols = findMatchingParen(q, openCols);
      if (closeCols < 0) {
        return null;
      }
      String colsStr = q.substring(openCols + 1, closeCols);
      String rest = q.substring(closeCols + 1).trim();
      Matcher vm = VALUES_PREFIX.matcher(rest);
      if (!vm.find()) {
        return null;
      }
      int openVals = vm.end() - 1;
      int closeVals = findMatchingParen(rest, openVals);
      if (closeVals < 0 || !rest.substring(closeVals + 1).trim().isEmpty()) {
        return null;
      }
      String valsStr = rest.substring(openVals + 1, closeVals);
      List<String> cols = splitTopLevelCommas(colsStr);
      List<String> vals = splitTopLevelCommas(valsStr);
      if (cols.isEmpty() || cols.size() != vals.size()) {
        return null;
      }
      BoundSqlResult b = new BoundSqlResult();
      List<String> cond = new ArrayList<String>();
      int paramIdx = 0;
      for (int i = 0; i < cols.size(); i++) {
        String col = cols.get(i).trim();
        String val = vals.get(i).trim();
        int qMarks = countPlaceholders(val);
        if (paramIdx + qMarks > x.values.size()) {
          return null;
        }
        if (col.matches("[\\w.$\"]+") && "?".equals(val) && qMarks == 1) {
          Object v = x.values.get(paramIdx);
          cond.add(col + (v == null ? " IS NULL" : " = ?"));
          if (v != null) {
            b.values.add(v);
            if (paramIdx < x.types.size()) {
              b.types.add(x.types.get(paramIdx));
            }
          }
        }
        paramIdx += qMarks;
      }
      if (cond.isEmpty()) {
        return null;
      }
      b.sql = "SELECT * FROM " + table + " WHERE " + String.join(" AND ", cond);
      return b;
    }

    // 2. DELETE FROM table WHERE ...
    Matcher del = DELETE_PATTERN.matcher(q);
    if (del.matches()) {
      BoundSqlResult b = new BoundSqlResult();
      b.sql = "SELECT * FROM " + del.group(1) + " WHERE " + del.group(2);
      b.values.addAll(x.values);
      b.types.addAll(x.types);
      return b;
    }

    // 3. UPDATE table SET ... WHERE ...
    Matcher upd = UPDATE_PREFIX.matcher(q);
    if (upd.find()) {
      String table = upd.group(1);
      int setStart = upd.end();
      int whereIdx = findTopLevelKeyword(q, setStart, "WHERE");
      if (whereIdx < 0) {
        return null;
      }
      String setPart = q.substring(setStart, whereIdx).trim();
      String wherePart = q.substring(whereIdx + 5).trim();
      if (setPart.isEmpty() || wherePart.isEmpty()) {
        return null;
      }
      int setCount = countPlaceholders(setPart);
      if (setCount > x.values.size()) {
        return null;
      }
      BoundSqlResult b = new BoundSqlResult();
      b.sql = "SELECT * FROM " + table + " WHERE " + wherePart;
      b.values.addAll(x.values.subList(setCount, x.values.size()));
      if (x.types.size() >= x.values.size()) {
        b.types.addAll(x.types.subList(setCount, x.values.size()));
      }
      return b;
    }

    return null;
  }

  public boolean updateVerified(BoundSqlResult x, JsonObject pre, JsonObject post, int affected) {
    if (x == null
        || x.sql == null
        || pre == null
        || post == null
        || b(pre, "truncated")
        || b(post, "truncated")
        || n(pre, "count", -1) != affected
        || n(post, "count", -1) != affected) {
      return false;
    }
    String q = x.sql.trim();
    Matcher upd = UPDATE_PREFIX.matcher(q);
    if (!upd.find()) {
      return false;
    }
    int setStart = upd.end();
    int whereIdx = findTopLevelKeyword(q, setStart, "WHERE");
    if (whereIdx < 0) {
      return false;
    }
    String setPart = q.substring(setStart, whereIdx).trim();
    String wherePart = q.substring(whereIdx + 5).trim();
    String strippedWhere = SqlClassifier.stripCommentsAndLiterals(wherePart);

    List<String> assignments = splitTopLevelCommas(setPart);
    JsonArray cols = arr(post, "columns");
    int paramIdx = 0;
    int verifiedParams = 0;
    boolean changed = false;

    for (String assignment : assignments) {
      int eq = findTopLevelChar(assignment, '=');
      if (eq < 0) {
        return false;
      }
      String lhs = assignment.substring(0, eq).trim();
      String rhs = assignment.substring(eq + 1).trim();
      int qMarks = countPlaceholders(rhs);
      if (paramIdx + qMarks > x.values.size()) {
        return false;
      }
      if (lhs.matches("[\\w$]+") && ("?".equals(rhs) && qMarks == 1 || qMarks == 0 && isSimpleLiteral(rhs))) {
        if (Pattern.compile("(?i)\\b" + Pattern.quote(lhs) + "\\b")
            .matcher(strippedWhere)
            .find()) {
          return false;
        }
        int ix = -1;
        for (int i = 0; i < cols.size(); i++) {
          if (s(cols.get(i).getAsJsonObject(), "name").equalsIgnoreCase(lhs)) {
            ix = i;
          }
        }
        if (ix < 0) {
          return false;
        }
        Object expectedVal =
            "?".equals(rhs) ? x.values.get(paramIdx) : parseSimpleLiteral(rhs);
        String expected = ResultComparator.norm(G.toJsonTree(expectedVal));
        for (JsonElement row : arr(post, "rows")) {
          if (!ResultComparator.norm(row.getAsJsonArray().get(ix)).equals(expected)) {
            return false;
          }
        }
        for (JsonElement row : arr(pre, "rows")) {
          if (!ResultComparator.norm(row.getAsJsonArray().get(ix)).equals(expected)) {
            changed = true;
          }
        }
        verifiedParams++;
      } else if (qMarks > 0) {
        // 含函数封装的 ? 赋值无法静态推导预期值，交由人工复核
        return false;
      }
      paramIdx += qMarks;
    }
    return verifiedParams > 0 && changed;
  }

  private static boolean isSimpleLiteral(String rhs) {
    if (rhs == null || rhs.isEmpty()) {
      return false;
    }
    if ("NULL".equalsIgnoreCase(rhs)
        || "TRUE".equalsIgnoreCase(rhs)
        || "FALSE".equalsIgnoreCase(rhs)) {
      return true;
    }
    if (rhs.matches("-?\\d+(?:\\.\\d+)?")) {
      return true;
    }
    return rhs.length() >= 2
        && rhs.charAt(0) == '\''
        && rhs.charAt(rhs.length() - 1) == '\''
        && rhs.substring(1, rhs.length() - 1).replace("''", "").indexOf('\'') < 0;
  }

  private static Object parseSimpleLiteral(String rhs) {
    if ("NULL".equalsIgnoreCase(rhs)) {
      return null;
    }
    if ("TRUE".equalsIgnoreCase(rhs)) {
      return Boolean.TRUE;
    }
    if ("FALSE".equalsIgnoreCase(rhs)) {
      return Boolean.FALSE;
    }
    if (rhs.matches("-?\\d+(?:\\.\\d+)?")) {
      return new java.math.BigDecimal(rhs);
    }
    return rhs.substring(1, rhs.length() - 1).replace("''", "'");
  }

  static List<String> splitTopLevelCommas(String input) {
    List<String> parts = new ArrayList<String>();
    if (input == null || input.trim().isEmpty()) {
      return parts;
    }
    int len = input.length();
    int depth = 0;
    boolean inQuote = false;
    int start = 0;
    for (int i = 0; i < len; i++) {
      char c = input.charAt(i);
      if (inQuote) {
        if (c == '\'') {
          if (i + 1 < len && input.charAt(i + 1) == '\'') {
            i++;
          } else {
            inQuote = false;
          }
        }
      } else {
        if (c == '\'') {
          inQuote = true;
        } else if (c == '/' && i + 1 < len && input.charAt(i + 1) == '*') {
          i += 2;
          while (i < len) {
            if (input.charAt(i) == '*' && i + 1 < len && input.charAt(i + 1) == '/') {
              i++;
              break;
            }
            i++;
          }
        } else if (c == '-' && i + 1 < len && input.charAt(i + 1) == '-') {
          i += 2;
          while (i < len && input.charAt(i) != '\n' && input.charAt(i) != '\r') {
            i++;
          }
        } else if (c == '(') {
          depth++;
        } else if (c == ')') {
          if (depth > 0) {
            depth--;
          }
        } else if (c == ',' && depth == 0) {
          parts.add(input.substring(start, i).trim());
          start = i + 1;
        }
      }
    }
    parts.add(input.substring(start).trim());
    return parts;
  }

  static int countPlaceholders(String sqlFragment) {
    if (sqlFragment == null || sqlFragment.isEmpty()) {
      return 0;
    }
    String stripped = SqlClassifier.stripCommentsAndLiterals(sqlFragment);
    int count = 0;
    for (int i = 0; i < stripped.length(); i++) {
      if (stripped.charAt(i) == '?') {
        count++;
      }
    }
    return count;
  }

  static int findMatchingParen(String s, int openIdx) {
    int len = s.length();
    int depth = 0;
    boolean inQuote = false;
    for (int i = openIdx; i < len; i++) {
      char c = s.charAt(i);
      if (inQuote) {
        if (c == '\'') {
          if (i + 1 < len && s.charAt(i + 1) == '\'') {
            i++;
          } else {
            inQuote = false;
          }
        }
      } else {
        if (c == '\'') {
          inQuote = true;
        } else if (c == '/' && i + 1 < len && s.charAt(i + 1) == '*') {
          i += 2;
          while (i < len) {
            if (s.charAt(i) == '*' && i + 1 < len && s.charAt(i + 1) == '/') {
              i++;
              break;
            }
            i++;
          }
        } else if (c == '-' && i + 1 < len && s.charAt(i + 1) == '-') {
          i += 2;
          while (i < len && s.charAt(i) != '\n' && s.charAt(i) != '\r') {
            i++;
          }
        } else if (c == '(') {
          depth++;
        } else if (c == ')') {
          depth--;
          if (depth == 0) {
            return i;
          }
        }
      }
    }
    return -1;
  }

  static int findTopLevelChar(String s, char target) {
    int len = s.length();
    int depth = 0;
    boolean inQuote = false;
    for (int i = 0; i < len; i++) {
      char c = s.charAt(i);
      if (inQuote) {
        if (c == '\'') {
          if (i + 1 < len && s.charAt(i + 1) == '\'') {
            i++;
          } else {
            inQuote = false;
          }
        }
      } else {
        if (c == '\'') {
          inQuote = true;
        } else if (c == '(') {
          depth++;
        } else if (c == ')') {
          if (depth > 0) {
            depth--;
          }
        } else if (c == target && depth == 0) {
          return i;
        }
      }
    }
    return -1;
  }

  static int findTopLevelKeyword(String s, int fromIdx, String keyword) {
    int len = s.length();
    int kLen = keyword.length();
    int depth = 0;
    boolean inQuote = false;
    for (int i = fromIdx; i < len; i++) {
      char c = s.charAt(i);
      if (inQuote) {
        if (c == '\'') {
          if (i + 1 < len && s.charAt(i + 1) == '\'') {
            i++;
          } else {
            inQuote = false;
          }
        }
      } else {
        if (c == '\'') {
          inQuote = true;
        } else if (c == '/' && i + 1 < len && s.charAt(i + 1) == '*') {
          i += 2;
          while (i < len) {
            if (s.charAt(i) == '*' && i + 1 < len && s.charAt(i + 1) == '/') {
              i++;
              break;
            }
            i++;
          }
        } else if (c == '-' && i + 1 < len && s.charAt(i + 1) == '-') {
          i += 2;
          while (i < len && s.charAt(i) != '\n' && s.charAt(i) != '\r') {
            i++;
          }
        } else if (c == '(') {
          depth++;
        } else if (c == ')') {
          if (depth > 0) {
            depth--;
          }
        } else if (depth == 0 && i + kLen <= len) {
          if (s.regionMatches(true, i, keyword, 0, kLen)) {
            boolean leftBoundary = (i == 0) || !isWordChar(s.charAt(i - 1));
            boolean rightBoundary = (i + kLen == len) || !isWordChar(s.charAt(i + kLen));
            if (leftBoundary && rightBoundary) {
              return i;
            }
          }
        }
      }
    }
    return -1;
  }

  private static boolean isWordChar(char c) {
    return Character.isLetterOrDigit(c) || c == '_' || c == '$';
  }
}
