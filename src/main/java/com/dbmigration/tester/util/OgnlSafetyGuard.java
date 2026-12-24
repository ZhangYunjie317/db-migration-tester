package com.dbmigration.tester.util;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class OgnlSafetyGuard {

  private static final String ERROR_MSG = "检测到不安全的动态 SQL 表达式";

  // Quote-aware dynamic tag pattern so unescaped '>' inside attribute values (e.g. test="1 > 0 ...") cannot truncate matching
  private static final Pattern DYNAMIC_TAG_PATTERN =
      Pattern.compile(
          "(?is)<\\s*(?:if|when|bind|foreach)\\b((?:[^>\"']|\"[^\"]*\"|'[^']*')*)>");

  private static final Pattern ATTR_PATTERN =
      Pattern.compile("(?is)\\b(test|value|collection)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')");

  private static final Pattern NUMERIC_ENTITY =
      Pattern.compile("&#(?:x([0-9a-fA-F]+)|([0-9]+));");

  private static final Pattern[] FORBIDDEN_PATTERNS =
      new Pattern[] {
        Pattern.compile("@[^@]*@"),
        Pattern.compile("\\bRuntime\\b"),
        Pattern.compile("(?i)\\bProcessBuilder\\b"),
        Pattern.compile("(?i)\\bClass\\s*\\.\\s*forName\\b"),
        Pattern.compile("(?i)\\bforName\\b"),
        Pattern.compile("(?i)\\bgetClass\\b"),
        Pattern.compile("(?i)\\.\\s*class\\b"),
        Pattern.compile("(?i)\\[\\s*['\"]class['\"]\\s*\\]"),
        Pattern.compile("(?i)\\bclassLoader\\b"),
        Pattern.compile("(?i)\\bgetClassLoader\\b"),
        Pattern.compile("(?i)\\bdeclaredMethods\\b"),
        Pattern.compile("(?i)\\bdeclaredFields\\b"),
        Pattern.compile("(?i)\\bgetDeclaredMethod\\b"),
        Pattern.compile("(?i)\\bgetMethod\\b"),
        Pattern.compile("(?i)\\bprotectionDomain\\b"),
        Pattern.compile("(?i)\\binvoke\\s*\\("),
        Pattern.compile("(?i)\\bexec\\s*\\("),
        Pattern.compile("\\bnew\\s+"),
        Pattern.compile("(?i)\\bjava\\s*\\.\\s*lang\\s*\\."),
        Pattern.compile("(?i)\\bjava\\s*\\.\\s*io\\s*\\."),
        Pattern.compile("(?i)\\bjava\\s*\\.\\s*net\\s*\\."),
        Pattern.compile("(?i)\\bjavax\\s*\\."),
        Pattern.compile("\\bSystem\\s*\\."),
        Pattern.compile("\\bThread\\b"),
        Pattern.compile("(?i)\\bScriptEngine\\b"),
        Pattern.compile("\\bMethod\\b"),
        Pattern.compile("\\bConstructor\\b")
      };

  private OgnlSafetyGuard() {}

  public static void validateScript(String script) {
    if (script == null || script.trim().isEmpty()) {
      return;
    }
    Matcher tagMatcher = DYNAMIC_TAG_PATTERN.matcher(script);
    while (tagMatcher.find()) {
      String tagAttrs = tagMatcher.group(1);
      // Defense-in-depth: also inspect entire attribute segment after entity decoding
      checkExpression(tagAttrs);
      Matcher attrMatcher = ATTR_PATTERN.matcher(tagAttrs);
      while (attrMatcher.find()) {
        String rawExpr =
            attrMatcher.group(2) != null ? attrMatcher.group(2) : attrMatcher.group(3);
        checkExpression(rawExpr);
      }
    }
  }

  private static void checkExpression(String rawExpr) {
    if (rawExpr == null || rawExpr.trim().isEmpty()) {
      return;
    }
    String expr = decodeEntities(rawExpr);
    for (Pattern forbidden : FORBIDDEN_PATTERNS) {
      if (forbidden.matcher(expr).find()) {
        throw new IllegalArgumentException(ERROR_MSG);
      }
    }
  }

  private static String decodeEntities(String input) {
    String s =
        input
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&");
    Matcher m = NUMERIC_ENTITY.matcher(s);
    StringBuffer sb = new StringBuffer();
    while (m.find()) {
      try {
        int cp =
            m.group(1) != null
                ? Integer.parseInt(m.group(1), 16)
                : Integer.parseInt(m.group(2), 10);
        m.appendReplacement(sb, Matcher.quoteReplacement(new String(Character.toChars(cp))));
      } catch (Exception ignored) {
        m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
      }
    }
    m.appendTail(sb);
    return sb.toString();
  }
}
