package com.dbmigration.tester.engine;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.has;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.value;

import com.dbmigration.tester.model.BoundSqlResult;
import com.dbmigration.tester.util.JsonUtil;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.StringReader;
import java.sql.Types;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.ognl.ASTAssign;
import org.apache.ibatis.ognl.ASTConst;
import org.apache.ibatis.ognl.ASTCtor;
import org.apache.ibatis.ognl.ASTEval;
import org.apache.ibatis.ognl.ASTMethod;
import org.apache.ibatis.ognl.ASTProperty;
import org.apache.ibatis.ognl.ASTStaticField;
import org.apache.ibatis.ognl.ASTStaticMethod;
import org.apache.ibatis.ognl.ASTVarRef;
import org.apache.ibatis.ognl.Node;
import org.apache.ibatis.ognl.Ognl;
import org.apache.ibatis.reflection.MetaObject;
import org.apache.ibatis.scripting.xmltags.XMLLanguageDriver;
import org.apache.ibatis.session.Configuration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/**
 * MyBatis 动态 SQL 渲染器与参数名提取器。
 */
@Component
public class MyBatisSqlRenderer {

  private static final Logger log = LoggerFactory.getLogger(MyBatisSqlRenderer.class);
  private static final int MAX_OGNL_AST_DEPTH = 64;
  private static final Pattern HASH_PARAM_PATTERN =
      Pattern.compile("#\\{\\s*([a-zA-Z_][\\w.]*)");
  private static final Pattern TEST_ATTR_PATTERN =
      Pattern.compile("(?i)\\btest\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)')");
  private static final Pattern LHS_CMP_PATTERN =
      Pattern.compile("\\b([a-zA-Z_]\\w*(?:\\.\\w+)*)\\s*(?:!=|==|>=|<=|>|<)");
  private static final Pattern RHS_CMP_PATTERN =
      Pattern.compile("(?:!=|==|>=|<=|>|<)\\s*([a-zA-Z_]\\w*(?:\\.\\w+)*)\\b");
  private static final Pattern METHOD_CALL_PARAM_PATTERN =
      Pattern.compile("\\b([a-zA-Z_]\\w*(?:\\.\\w+)*)\\.(?:size|length|isEmpty)\\s*\\(");
  private static final Pattern FOREACH_TAG_PATTERN =
      Pattern.compile("(?is)<foreach\\b[^>]*>");
  private static final Pattern FOREACH_ATTR_PATTERN =
      Pattern.compile("(?i)\\b(collection|item|index)\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)')");
  private static final Pattern BIND_TAG_PATTERN = Pattern.compile("(?i)<bind\\b");
  private static final Pattern MYBATIS_DYNAMIC_TAG_PATTERN =
      Pattern.compile(
          "(?is)<(if|where|foreach|choose|when|otherwise|trim|set|bind)\\b[^>]*>[\\s\\S]*?</\\1\\s*>"
              + "|<bind\\b[^>]*/>"
              + "|<!\\[CDATA\\[");
  private static final Pattern DANGEROUS_OGNL_KEYWORD_PATTERN =
      Pattern.compile("(?i)\\b(Runtime|ProcessBuilder|ClassLoader|ScriptEngine)\\b");
  private static final Set<String> SAFE_OGNL_METHODS =
      new HashSet<String>(
          Arrays.asList(
              "size",
              "length",
              "isempty",
              "contains",
              "equals",
              "equalsignorecase",
              "startswith",
              "endswith",
              "trim",
              "touppercase",
              "tolowercase",
              "indexof",
              "lastindexof",
              "substring",
              "charat",
              "matches",
              "split",
              "replace",
              "get",
              "keyset",
              "values",
              "containskey",
              "containsvalue",
              "tostring",
              "intvalue",
              "longvalue",
              "doublevalue",
              "floatvalue",
              "booleanvalue",
              "compareto",
              "comparetoignorecase"));
  private static final Set<String> DANGEROUS_OGNL_PROPERTIES =
      new HashSet<String>(
          Arrays.asList(
              "class",
              "classloader",
              "declaringclass",
              "enclosingclass",
              "protectiondomain",
              "superclass",
              "constructors",
              "declaredconstructors",
              "methods",
              "declaredmethods",
              "fields",
              "declaredfields",
              "resources",
              "resource",
              "module",
              "package",
              "annotatedinterfaces",
              "annotatedsuperclass",
              "runtime",
              "processbuilder",
              "scriptengine"));
  private static final Set<String> OGNL_KEYWORDS =
      new HashSet<String>(
          Arrays.asList(
              "null",
              "true",
              "false",
              "and",
              "or",
              "not",
              "in",
              "eq",
              "ne",
              "gt",
              "lt",
              "gte",
              "lte",
              "empty",
              "new",
              "instanceof"));

  private static final Pattern CONSTANT = Pattern.compile(
      "('?)\\$\\{@([A-Za-z_][\\w.]*@[A-Za-z_]\\w*)\\}\\1");

  private final JsonObject constants;

  public MyBatisSqlRenderer() {
    this.constants = parseConstantsSafely(System.getenv("DBMT_SQL_CONSTANTS"), false);
  }

  MyBatisSqlRenderer(String config) {
    this.constants = parseConstantsSafely(config, true);
  }

  private static JsonObject parseConstantsSafely(String config, boolean strict) {
    if (config == null || config.trim().isEmpty()) {
      return new JsonObject();
    }
    try {
      JsonElement parsed = com.dbmigration.tester.util.JsonUtil.parseElement(config);
      if (parsed == null || !parsed.isJsonObject()) {
        throw new IllegalArgumentException(
            "环境变量 DBMT_SQL_CONSTANTS 必须为 JSON 对象（例如 {\"pkg.Cls@KEY\":\"VAL\"}）");
      }
      return parsed.getAsJsonObject();
    } catch (IllegalArgumentException e) {
      if (strict) {
        throw e;
      }
      log.warn("环境变量 DBMT_SQL_CONSTANTS 配置非法，已忽略静态常量配置: {}", e.getMessage());
      return new JsonObject();
    } catch (Exception e) {
      String msg =
          "环境变量 DBMT_SQL_CONSTANTS 配置了非法 JSON，请检查格式（例如 {\"pkg.Cls@KEY\":\"VAL\"}）: "
              + e.getMessage();
      if (strict) {
        throw new IllegalArgumentException(msg, e);
      }
      log.warn("{}，已忽略静态常量配置", msg);
      return new JsonObject();
    }
  }

  public static String ensureScriptWrapper(String script) {
    if (script == null) {
      return "";
    }
    String trimmed = script.trim();
    if (trimmed.isEmpty() || trimmed.startsWith("<script>")) {
      return script;
    }
    if (trimmed.regionMatches(true, 0, "<script>", 0, 8)) {
      return "<script>" + trimmed.substring(8).replaceFirst("(?i)</script>\\s*$", "</script>");
    }
    if (MYBATIS_DYNAMIC_TAG_PATTERN.matcher(trimmed).find()) {
      return "<script>" + trimmed + "</script>";
    }
    return script;
  }

  private String bindConstants(String script, JsonObject params) {
    Matcher matcher = CONSTANT.matcher(script);
    StringBuffer sql = new StringBuffer();
    int index = 0;
    while (matcher.find()) {
      String key = matcher.group(2);
      JsonObject local = com.dbmigration.tester.util.JsonUtil.obj(params, "_constants");
      JsonObject source = local.has(key) ? local : constants;
      require(source.has(key) && source.get(key).isJsonPrimitive(),
          "常量未配置：" + key + "，请核对业务源码，在 values._constants 或 DBMT_SQL_CONSTANTS 配置标量值");
      String name = "__dbmtConstant" + index++;
      require(!params.has(name) && !script.contains(name), "常量绑定名称冲突");
      params.add(name, source.get(key));
      matcher.appendReplacement(sql, Matcher.quoteReplacement("#{" + name + "}"));
    }
    return matcher.appendTail(sql).toString();
  }

  public BoundSqlResult render(String script, JsonObject params) {
    return render(script, params, true);
  }

  @SuppressWarnings("unchecked")
  public BoundSqlResult render(String script, JsonObject params, boolean allowBind) {
    require(script != null && !script.trim().isEmpty(), "缺少 SQL");
    JsonObject safeParams = params == null ? new JsonObject() : params;
    if (script.contains("${")) {
      safeParams = safeParams.deepCopy();
      script = bindConstants(script, safeParams);
      require(!script.contains("${"), "仅支持已配置的静态常量，动态 SQL 片段需人工展开");
    }
    if (!allowBind && BIND_TAG_PATTERN.matcher(script).find()) {
      throw new IllegalArgumentException("当前模式禁止使用 <bind> 动态标签");
    }
    script = ensureScriptWrapper(script);
    BoundSqlResult b = new BoundSqlResult();
    String trimmed = script.trim();

    if (!trimmed.contains("#{") && !trimmed.startsWith("<script>")) {
      b.sql = trimmed;
      String stripped = SqlClassifier.stripCommentsAndLiterals(b.sql);
      if (stripped.contains("?") && arr(safeParams, "_args").size() == 0) {
        b.missing.add("_args");
      }
      for (JsonElement e : arr(safeParams, "_args")) {
        b.values.add(value(e));
      }
      return b;
    }

    if (trimmed.startsWith("<script>")) {
      validateDynamicScriptOgnl(trimmed, allowBind);
    }

    Configuration c = new Configuration();
    Object converted = value(safeParams);
    Map<String, Object> map =
        converted instanceof Map
            ? (Map<String, Object>) converted
            : new LinkedHashMap<String, Object>();
    return renderWithMap(c, script, map, safeParams);
  }

  public BoundSqlResult render(String script, Map<String, Object> params, boolean allowBind) {
    require(script != null && !script.trim().isEmpty(), "缺少 SQL");
    JsonObject jsonParams = new JsonObject();
    if (params != null && !params.isEmpty()) {
      JsonElement tree = JsonUtil.G_COMPACT.toJsonTree(params);
      if (tree != null && tree.isJsonObject()) {
        jsonParams = tree.getAsJsonObject();
      }
    }
    if (script.contains("${")) {
      script = bindConstants(script, jsonParams);
      require(!script.contains("${"), "仅支持已配置的静态常量，动态 SQL 片段需人工展开");
    }
    if (!allowBind && BIND_TAG_PATTERN.matcher(script).find()) {
      throw new IllegalArgumentException("当前模式禁止使用 <bind> 动态标签");
    }
    script = ensureScriptWrapper(script);
    String trimmed = script.trim();
    if (!trimmed.contains("#{") && !trimmed.startsWith("<script>")) {
      return render(script, jsonParams, allowBind);
    }
    if (trimmed.startsWith("<script>")) {
      validateDynamicScriptOgnl(trimmed, allowBind);
    }

    Map<String, Object> map = new LinkedHashMap<String, Object>();
    if (params != null) {
      map.putAll(params);
    }
    for (Map.Entry<String, JsonElement> entry : jsonParams.entrySet()) {
      if (entry.getKey().startsWith("__dbmtConstant")) {
        map.put(entry.getKey(), value(entry.getValue()));
      }
    }
    Configuration c = new Configuration();
    return renderWithMap(c, script, map, jsonParams);
  }

  private BoundSqlResult renderWithMap(
      Configuration c, String script, Map<String, Object> map, JsonObject safeParams) {
    BoundSqlResult b = new BoundSqlResult();
    BoundSql bs = new XMLLanguageDriver().createSqlSource(c, script, Map.class).getBoundSql(map);
    b.sql = bs.getSql().trim();
    MetaObject m = c.newMetaObject(map);
    for (ParameterMapping p : bs.getParameterMappings()) {
      String name = p.getProperty();
      if (!bs.hasAdditionalParameter(name) && !has(safeParams, name) && !hasMapPath(map, name)) {
        b.missing.add(name);
      }
      b.names.add(name);
      b.types.add(p.getJdbcType() == null ? Types.NULL : p.getJdbcType().TYPE_CODE);
      b.values.add(
          bs.hasAdditionalParameter(name) ? bs.getAdditionalParameter(name) : m.getValue(name));
    }
    return b;
  }

  @SuppressWarnings("unchecked")
  private static boolean hasMapPath(Map<String, Object> map, String name) {
    if (map == null || name == null || name.isEmpty()) {
      return false;
    }
    if (map.containsKey(name)) {
      return true;
    }
    String[] parts = name.split("\\.");
    Object cur = map;
    for (int i = 0; i < parts.length; i++) {
      if (!(cur instanceof Map)) {
        return false;
      }
      Map<String, Object> curMap = (Map<String, Object>) cur;
      if (!curMap.containsKey(parts[i])) {
        return false;
      }
      cur = curMap.get(parts[i]);
    }
    return true;
  }

  private static void validateDynamicScriptOgnl(String scriptXml, boolean allowBind) {
    Document doc;
    try {
      DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
      dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
      dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
      dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
      dbf.setXIncludeAware(false);
      dbf.setExpandEntityReferences(false);
      DocumentBuilder builder = dbf.newDocumentBuilder();
      doc = builder.parse(new InputSource(new StringReader(scriptXml)));
    } catch (Exception e) {
      throw new IllegalArgumentException("MyBatis 动态 SQL XML 语法非法: " + e.getMessage(), e);
    }

    NodeList allElements = doc.getElementsByTagName("*");
    for (int i = 0; i < allElements.getLength(); i++) {
      org.w3c.dom.Node domNode = allElements.item(i);
      if (!(domNode instanceof Element)) {
        continue;
      }
      Element el = (Element) domNode;
      String tag = el.getTagName().toLowerCase(Locale.ROOT);
      if ("bind".equals(tag)) {
        if (!allowBind) {
          throw new IllegalArgumentException("当前模式禁止使用 <bind> 动态标签");
        }
        String valExpr = el.getAttribute("value");
        validateOgnlExpression(valExpr, "<bind value>");
      } else if ("if".equals(tag) || "when".equals(tag)) {
        String testExpr = el.getAttribute("test");
        validateOgnlExpression(testExpr, "<" + tag + " test>");
      } else if ("foreach".equals(tag)) {
        String colExpr = el.getAttribute("collection");
        validateOgnlExpression(colExpr, "<foreach collection>");
      }
    }
  }

  private static void validateOgnlExpression(String expr, String contextTag) {
    if (expr == null || expr.trim().isEmpty()) {
      return;
    }
    if (DANGEROUS_OGNL_KEYWORD_PATTERN.matcher(expr).find()) {
      throw new IllegalArgumentException(
          "安全拦截：" + contextTag + " 表达式包含禁止的系统/反射关键字");
    }
    Object parsed;
    try {
      parsed = Ognl.parseExpression(expr);
    } catch (Exception e) {
      throw new IllegalArgumentException(
          contextTag + " OGNL 表达式语法非法: " + e.getMessage(), e);
    }
    if (parsed instanceof Node) {
      validateOgnlAstNode((Node) parsed, contextTag, 0);
    }
  }

  private static void validateOgnlAstNode(Node node, String contextTag, int depth) {
    if (node == null) {
      return;
    }
    if (depth > MAX_OGNL_AST_DEPTH) {
      throw new IllegalArgumentException("安全拦截：" + contextTag + " OGNL 表达式嵌套过深");
    }
    if (node instanceof ASTStaticMethod
        || node instanceof ASTStaticField
        || node instanceof ASTCtor
        || node instanceof ASTEval
        || node instanceof ASTAssign
        || node instanceof ASTVarRef) {
      throw new IllegalArgumentException(
          "安全拦截：" + contextTag + " 禁止使用静态调用、构造器、赋值或上下文变量表达式 ("
              + node.getClass().getSimpleName()
              + ")");
    }
    if (node instanceof ASTMethod) {
      String methodName = ((ASTMethod) node).getMethodName();
      if (methodName == null
          || !SAFE_OGNL_METHODS.contains(methodName.trim().toLowerCase(Locale.ROOT))) {
        throw new IllegalArgumentException(
            "安全拦截：" + contextTag + " 禁止调用未授权方法: " + methodName);
      }
    }
    if (node instanceof ASTProperty) {
      checkDangerousProperty((ASTProperty) node, contextTag);
    }
    int count = node.jjtGetNumChildren();
    for (int i = 0; i < count; i++) {
      validateOgnlAstNode(node.jjtGetChild(i), contextTag, depth + 1);
    }
  }

  private static void checkDangerousProperty(ASTProperty prop, String contextTag) {
    int count = prop.jjtGetNumChildren();
    if (prop.isIndexedAccess()) {
      if (count != 1 || !(prop.jjtGetChild(0) instanceof ASTConst)) {
        throw new IllegalArgumentException(
            "安全拦截：" + contextTag + " 禁止使用动态或计算型索引属性访问");
      }
      Object idxVal = ((ASTConst) prop.jjtGetChild(0)).getValue();
      if (!(idxVal instanceof Number)) {
        if (idxVal instanceof String) {
          String propName = ((String) idxVal).trim().toLowerCase(Locale.ROOT);
          if (propName.isEmpty() || DANGEROUS_OGNL_PROPERTIES.contains(propName)) {
            throw new IllegalArgumentException(
                "安全拦截：" + contextTag + " 禁止访问反射或危险属性: " + idxVal);
          }
        } else {
          throw new IllegalArgumentException(
              "安全拦截：" + contextTag + " 禁止使用非常量数字索引属性访问");
        }
      }
      return;
    }
    for (int i = 0; i < count; i++) {
      Node child = prop.jjtGetChild(i);
      if (child instanceof ASTConst) {
        Object val = ((ASTConst) child).getValue();
        if (val != null) {
          String propName = String.valueOf(val).trim().toLowerCase(Locale.ROOT);
          if (DANGEROUS_OGNL_PROPERTIES.contains(propName)) {
            throw new IllegalArgumentException(
                "安全拦截：" + contextTag + " 禁止访问反射或危险属性: " + val);
          }
        }
      }
    }
    String raw = prop.toString();
    if (raw != null) {
      String cleaned = raw.trim().toLowerCase(Locale.ROOT);
      if (DANGEROUS_OGNL_PROPERTIES.contains(cleaned)) {
        throw new IllegalArgumentException(
            "安全拦截：" + contextTag + " 禁止访问反射或危险属性: " + raw);
      }
    }
  }

  public void checkRequired(BoundSqlResult... bounds) {
    Set<String> missing = new LinkedHashSet<String>();
    if (bounds != null) {
      for (BoundSqlResult b : bounds) {
        if (b != null && b.missing != null) {
          missing.addAll(b.missing);
        }
      }
    }
    require(
        missing.isEmpty(),
        "缺少绑定参数 " + String.join(", ", missing) + "，如需传空值请在 JSON 中显式填写 null");
  }

  public Set<String> extractParamNames(String text) {
    Set<String> names = new LinkedHashSet<String>();
    if (text == null || text.isEmpty()) {
      return names;
    }

    Set<String> foreachAliases = new HashSet<String>();
    Set<String> foreachCollections = new LinkedHashSet<String>();
    Matcher tagMatcher = FOREACH_TAG_PATTERN.matcher(text);
    while (tagMatcher.find()) {
      Matcher attrMatcher = FOREACH_ATTR_PATTERN.matcher(tagMatcher.group());
      while (attrMatcher.find()) {
        String attrName = attrMatcher.group(1).toLowerCase(java.util.Locale.ROOT);
        String attrVal = attrMatcher.group(2) != null ? attrMatcher.group(2) : attrMatcher.group(3);
        if (attrVal == null) {
          continue;
        }
        String cleanVal = attrVal.trim();
        if (cleanVal.isEmpty()) {
          continue;
        }
        if ("collection".equals(attrName)) {
          foreachCollections.add(cleanVal);
        } else if ("item".equals(attrName) || "index".equals(attrName)) {
          foreachAliases.add(cleanVal);
        }
      }
    }

    Matcher m = HASH_PARAM_PATTERN.matcher(text);
    while (m.find()) {
      addIfParam(names, m.group(1), foreachAliases);
    }

    for (String col : foreachCollections) {
      addIfParam(names, col, foreachAliases);
    }

    Matcher tm = TEST_ATTR_PATTERN.matcher(text);
    while (tm.find()) {
      String expr = tm.group(1) != null ? tm.group(1) : tm.group(2);
      if (expr == null || expr.isEmpty()) {
        continue;
      }
      String cleaned = expr.replaceAll("'(?:''|[^'])*'", "''");
      Matcher lhs = LHS_CMP_PATTERN.matcher(cleaned);
      while (lhs.find()) {
        addIfParam(names, lhs.group(1), foreachAliases);
      }
      Matcher rhs = RHS_CMP_PATTERN.matcher(cleaned);
      while (rhs.find()) {
        addIfParam(names, rhs.group(1), foreachAliases);
      }
      Matcher mc = METHOD_CALL_PARAM_PATTERN.matcher(cleaned);
      while (mc.find()) {
        addIfParam(names, mc.group(1), foreachAliases);
      }
    }

    return names;
  }

  private static void addIfParam(Set<String> target, String candidate, Set<String> excludedRoots) {
    if (candidate == null || candidate.isEmpty()) {
      return;
    }
    String root = candidate.contains(".") ? candidate.substring(0, candidate.indexOf('.')) : candidate;
    if (OGNL_KEYWORDS.contains(root.toLowerCase(java.util.Locale.ROOT))) {
      return;
    }
    if (excludedRoots != null && excludedRoots.contains(root)) {
      return;
    }
    target.add(candidate);
  }
}
