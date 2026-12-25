package com.dbmigration.tester.engine;

import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 基于 JavaParser 的静态反向调用索引与 Spring MVC 端点提取器。
 * 优先按 Mapper 类型限定名追踪调用链，减少 list/get/find 等通用方法名的误报。
 */
public final class CallIndex {

  private static final int MAX_CANDIDATES = 20;
  public static final int MAX_AST_CACHE_ENTRIES = 5000;
  private static final ConcurrentHashMap<String, FileSummary> AST_CACHE =
      new ConcurrentHashMap<String, FileSummary>();
  private static final Pattern CLASS_OR_INTERFACE_PATTERN =
      Pattern.compile("\\b(?:class|interface)\\b");
  private static final ThreadLocal<JavaParser> JAVA_PARSER =
      new ThreadLocal<JavaParser>() {
        @Override
        protected JavaParser initialValue() {
          return new JavaParser();
        }
      };

  /** 单个 Java 源文件解析后的调用关系与端点摘要（不可变缓存载体，按 Git Blob SHA-1 复用）。 */
  public static final class FileSummary {
    public static final FileSummary EMPTY = new FileSummary();

    final Map<String, Set<String>> simpleCallers = new HashMap<String, Set<String>>();
    final Map<String, Set<String>> methodToQualifiedCallers = new HashMap<String, Set<String>>();
    final Map<String, Set<String>> qualifiedCallers = new HashMap<String, Set<String>>();
    final Map<String, Set<String>> classReferencedTypes = new HashMap<String, Set<String>>();
    final Map<String, List<JsonObject>> simpleEndpoints = new HashMap<String, List<JsonObject>>();
    final Map<String, List<JsonObject>> qualifiedEndpoints =
        new HashMap<String, List<JsonObject>>();
  }

  public static FileSummary getCached(String blobHash) {
    if (blobHash == null || blobHash.isEmpty()) {
      return null;
    }
    return AST_CACHE.get(blobHash);
  }

  public static void putCached(String blobHash, FileSummary summary) {
    if (blobHash == null || blobHash.isEmpty() || summary == null) {
      return;
    }
    if (AST_CACHE.size() >= MAX_AST_CACHE_ENTRIES && !AST_CACHE.containsKey(blobHash)) {
      int evictTarget = Math.max(1, MAX_AST_CACHE_ENTRIES / 5);
      Iterator<String> it = AST_CACHE.keySet().iterator();
      int removed = 0;
      while (it.hasNext() && removed < evictTarget) {
        it.next();
        it.remove();
        removed++;
      }
    }
    AST_CACHE.put(blobHash, summary);
  }

  public static int astCacheSize() {
    return AST_CACHE.size();
  }

  public static void clearAstCache() {
    AST_CACHE.clear();
  }

  static boolean shouldParseAst(String source) {
    if (source == null || source.isEmpty()) {
      return false;
    }
    if (source.contains("Mapping")) {
      return true;
    }
    if (!CLASS_OR_INTERFACE_PATTERN.matcher(source).find()) {
      return false;
    }
    int len = source.length();
    int depth = 0;
    for (int i = 0; i < len; i++) {
      char c = source.charAt(i);
      if (c == '/' && i + 1 < len) {
        char next = source.charAt(i + 1);
        if (next == '/') {
          i += 2;
          while (i < len && source.charAt(i) != '\n' && source.charAt(i) != '\r') {
            i++;
          }
          continue;
        }
        if (next == '*') {
          i += 2;
          while (i < len) {
            if (source.charAt(i) == '*' && i + 1 < len && source.charAt(i + 1) == '/') {
              i++;
              break;
            }
            i++;
          }
          continue;
        }
      }
      if (c == '"' || c == '\'') {
        char quote = c;
        i++;
        while (i < len) {
          char qc = source.charAt(i);
          if (qc == '\\') {
            i++;
          } else if (qc == quote) {
            break;
          }
          i++;
        }
        continue;
      }
      if (c == '{') {
        depth++;
      } else if (c == '}') {
        if (depth > 0) {
          depth--;
        }
      } else if (c == '(' && depth >= 2) {
        return true;
      }
    }
    return false;
  }

  public static FileSummary parseFile(String source) {
    if (source == null || source.trim().isEmpty()) {
      return FileSummary.EMPTY;
    }
    if (!shouldParseAst(source)) {
      return FileSummary.EMPTY;
    }
    FileSummary summary = new FileSummary();
    ParseResult<CompilationUnit> parseResult = JAVA_PARSER.get().parse(source);
    if (!parseResult.isSuccessful() || !parseResult.getResult().isPresent()) {
      throw new ParseProblemException(parseResult.getProblems());
    }
    CompilationUnit cu = parseResult.getResult().get();
    Set<String> fileImports = new HashSet<String>();
    for (ImportDeclaration imp : cu.getImports()) {
      String name = imp.getNameAsString();
      int dot = name.lastIndexOf('.');
      fileImports.add(dot >= 0 ? name.substring(dot + 1) : name);
    }

    for (ClassOrInterfaceDeclaration cl : cu.findAll(ClassOrInterfaceDeclaration.class)) {
      String className = cl.getNameAsString();
      Set<String> refTypes =
          summary.classReferencedTypes.computeIfAbsent(className, k -> new HashSet<String>());
      refTypes.addAll(fileImports);

      Map<String, String> fieldTypes = new HashMap<String, String>();
      for (FieldDeclaration field : cl.getFields()) {
        String simpleType = extractSimpleType(field.getElementType().asString());
        if (!simpleType.isEmpty()) {
          refTypes.add(simpleType);
        }
        for (VariableDeclarator vd : field.getVariables()) {
          String varType = extractSimpleType(vd.getTypeAsString());
          if (!varType.isEmpty()) {
            fieldTypes.put(vd.getNameAsString(), varType);
            refTypes.add(varType);
          }
        }
      }

      for (MethodDeclaration m : cl.getMethods()) {
        String methodName = m.getNameAsString();
        String callerKey = className + "." + methodName;
        Map<String, String> localTypes = new HashMap<String, String>(fieldTypes);
        for (Parameter p : m.getParameters()) {
          String pType = extractSimpleType(p.getTypeAsString());
          if (!pType.isEmpty()) {
            localTypes.put(p.getNameAsString(), pType);
            refTypes.add(pType);
          }
        }
        for (VariableDeclarator vd : m.findAll(VariableDeclarator.class)) {
          String vType = extractSimpleType(vd.getTypeAsString());
          if (!vType.isEmpty()) {
            localTypes.put(vd.getNameAsString(), vType);
            refTypes.add(vType);
          }
        }

        for (MethodCallExpr call : m.findAll(MethodCallExpr.class)) {
          String calleeName = call.getNameAsString();
          summary.simpleCallers
              .computeIfAbsent(calleeName, k -> new LinkedHashSet<String>())
              .add(methodName);
          summary.methodToQualifiedCallers
              .computeIfAbsent(calleeName, k -> new LinkedHashSet<String>())
              .add(callerKey);

          String receiverType = resolveReceiverType(call, className, localTypes);
          if (!receiverType.isEmpty()) {
            summary.qualifiedCallers
                .computeIfAbsent(receiverType + "." + calleeName, k -> new LinkedHashSet<String>())
                .add(callerKey);
          }
        }
      }

      if (source.contains("Mapping")) {
        String base = "";
        for (AnnotationExpr an : cl.getAnnotations()) {
          if ("RequestMapping".equals(an.getName().getIdentifier())) {
            List<StringLiteralExpr> l = an.findAll(StringLiteralExpr.class);
            if (!l.isEmpty()) {
              base = l.get(0).asString();
            }
          }
        }
        for (MethodDeclaration m : cl.getMethods()) {
          for (AnnotationExpr an : m.getAnnotations()) {
            String t = an.getName().getIdentifier();
            if (!t.endsWith("Mapping")) {
              continue;
            }
            List<StringLiteralExpr> l = an.findAll(StringLiteralExpr.class);
            String path = base + (l.isEmpty() ? "" : l.get(0).asString());
            JsonObject params = new JsonObject();
            for (Parameter p : m.getParameters()) {
              params.addProperty(p.getNameAsString(), "");
            }
            JsonObject ep =
                jo(
                    "method",
                    "RequestMapping".equals(t)
                        ? "GET"
                        : t.replace("Mapping", "").toUpperCase(Locale.ROOT),
                    "path",
                    path,
                    "controller",
                    className + "." + m.getNameAsString(),
                    "params",
                    params,
                    "confidence",
                    "候选：静态方法名追踪，需人工确认");
            summary.simpleEndpoints
                .computeIfAbsent(m.getNameAsString(), k -> new ArrayList<JsonObject>())
                .add(ep);
            summary.qualifiedEndpoints
                .computeIfAbsent(
                    className + "." + m.getNameAsString(), k -> new ArrayList<JsonObject>())
                .add(ep.deepCopy());
          }
        }
      }
    }
    return summary;
  }

  // simple callee method name -> set of simple caller method names (V0.2.1 fallback)
  private final Map<String, Set<String>> simpleCallers = new HashMap<String, Set<String>>();
  // simple callee method name -> set of qualified caller keys ("ClassName.methodName")
  private final Map<String, Set<String>> methodToQualifiedCallers =
      new HashMap<String, Set<String>>();
  // qualified callee ("TypeName.methodName") -> set of qualified caller keys ("ClassName.methodName")
  private final Map<String, Set<String>> qualifiedCallers = new HashMap<String, Set<String>>();
  // class simple name -> set of referenced type simple names (fields, params, imports)
  private final Map<String, Set<String>> classReferencedTypes = new HashMap<String, Set<String>>();
  // simple method name -> endpoints
  private final Map<String, JsonArray> simpleEndpoints = new HashMap<String, JsonArray>();
  // qualified method ("ClassName.methodName") -> endpoints
  private final Map<String, JsonArray> qualifiedEndpoints = new HashMap<String, JsonArray>();

  public void index(String source) {
    merge(parseFile(source));
  }

  public void indexCached(String blobHash, String source) {
    FileSummary cached = getCached(blobHash);
    if (cached != null) {
      merge(cached);
      return;
    }
    FileSummary parsed = parseFile(source);
    putCached(blobHash, parsed);
    merge(parsed);
  }

  public void merge(FileSummary summary) {
    if (summary == null || summary == FileSummary.EMPTY) {
      return;
    }
    mergeSetMap(this.simpleCallers, summary.simpleCallers, true);
    mergeSetMap(this.methodToQualifiedCallers, summary.methodToQualifiedCallers, true);
    mergeSetMap(this.qualifiedCallers, summary.qualifiedCallers, true);
    mergeSetMap(this.classReferencedTypes, summary.classReferencedTypes, false);
    mergeEndpointMap(this.simpleEndpoints, summary.simpleEndpoints);
    mergeEndpointMap(this.qualifiedEndpoints, summary.qualifiedEndpoints);
  }

  private static void mergeSetMap(
      Map<String, Set<String>> dst, Map<String, Set<String>> src, boolean ordered) {
    for (Map.Entry<String, Set<String>> entry : src.entrySet()) {
      Set<String> target =
          dst.computeIfAbsent(
              entry.getKey(),
              k -> ordered ? new LinkedHashSet<String>() : new HashSet<String>());
      target.addAll(entry.getValue());
    }
  }

  private static void mergeEndpointMap(
      Map<String, JsonArray> dst, Map<String, List<JsonObject>> src) {
    for (Map.Entry<String, List<JsonObject>> entry : src.entrySet()) {
      JsonArray arr = dst.computeIfAbsent(entry.getKey(), k -> new JsonArray());
      for (JsonObject ep : entry.getValue()) {
        arr.add(ep.deepCopy());
      }
    }
  }

  public JsonArray candidates(String statementId) {
    if (statementId == null || statementId.trim().isEmpty()) {
      return new JsonArray();
    }
    String clean = statementId;
    int atIdx = clean.indexOf('@');
    if (atIdx >= 0) {
      clean = clean.substring(0, atIdx);
    }

    String mapperSimpleName = "";
    String methodSimpleName;
    if (clean.contains("#")) {
      String filePart = clean.substring(0, clean.lastIndexOf('#'));
      String sigPart = clean.substring(clean.lastIndexOf('#') + 1);
      methodSimpleName = sigPart.split("\\(")[0].trim();
      int slash = Math.max(filePart.lastIndexOf('/'), filePart.lastIndexOf('\\'));
      String fileName = slash >= 0 ? filePart.substring(slash + 1) : filePart;
      if (fileName.endsWith(".java")) {
        mapperSimpleName = fileName.substring(0, fileName.length() - 5);
      }
    } else {
      int lastDot = clean.lastIndexOf('.');
      if (lastDot >= 0) {
        methodSimpleName = clean.substring(lastDot + 1);
        String ns = clean.substring(0, lastDot);
        int nsDot = ns.lastIndexOf('.');
        mapperSimpleName = nsDot >= 0 ? ns.substring(nsDot + 1) : ns;
      } else {
        methodSimpleName = clean;
      }
    }

    // 1. 优先按 Mapper 类名限定追踪调用链
    if (!mapperSimpleName.isEmpty()) {
      Set<String> qualifiedVisited = new LinkedHashSet<String>();
      Set<String> seeds =
          new LinkedHashSet<String>(
              qualifiedCallers.getOrDefault(
                  mapperSimpleName + "." + methodSimpleName, Collections.<String>emptySet()));
      for (String callerKey :
          methodToQualifiedCallers.getOrDefault(
              methodSimpleName, Collections.<String>emptySet())) {
        String callerClass = classOf(callerKey);
        Set<String> refs =
            classReferencedTypes.getOrDefault(callerClass, Collections.<String>emptySet());
        if (refs.contains(mapperSimpleName) || callerClass.equals(mapperSimpleName)) {
          seeds.add(callerKey);
        }
      }
      qualifiedVisited.addAll(seeds);

      for (int hop = 0; hop < 3 && !qualifiedVisited.isEmpty(); hop++) {
        Set<String> next = new TreeSet<String>();
        for (String qKey : qualifiedVisited) {
          next.addAll(qualifiedCallers.getOrDefault(qKey, Collections.<String>emptySet()));
          String targetClass = classOf(qKey);
          String targetMethod = methodOf(qKey);
          for (String callerKey :
              methodToQualifiedCallers.getOrDefault(
                  targetMethod, Collections.<String>emptySet())) {
            String callerClass = classOf(callerKey);
            Set<String> refs =
                classReferencedTypes.getOrDefault(callerClass, Collections.<String>emptySet());
            if (refs.contains(targetClass) || callerClass.equals(targetClass)) {
              next.add(callerKey);
            }
          }
        }
        if (!qualifiedVisited.addAll(next)) {
          break;
        }
      }

      JsonArray matched = collectUniqueEndpoints(qualifiedVisited, true);
      if (matched.size() > 0) {
        return matched;
      }
    }

    // 2. 回退到按简单方法名有界 3 跳追踪（上限 20 条）
    Set<String> names = new LinkedHashSet<String>();
    names.add(methodSimpleName);
    for (int hop = 0; hop < 3; hop++) {
      Set<String> next = new TreeSet<String>();
      for (String name : names) {
        next.addAll(simpleCallers.getOrDefault(name, Collections.<String>emptySet()));
      }
      if (!names.addAll(next)) {
        break;
      }
    }
    return collectUniqueEndpoints(names, false);
  }

  private JsonArray collectUniqueEndpoints(Set<String> keys, boolean qualified) {
    JsonArray out = new JsonArray();
    Set<String> seen = new HashSet<String>();
    Map<String, JsonArray> sourceMap = qualified ? qualifiedEndpoints : simpleEndpoints;
    for (String key : keys) {
      JsonArray eps = sourceMap.get(key);
      if (eps == null) {
        continue;
      }
      for (JsonElement el : eps) {
        if (out.size() >= MAX_CANDIDATES) {
          return out;
        }
        JsonObject ep = el.getAsJsonObject();
        String dedupKey = s(ep, "controller") + "|" + s(ep, "method") + "|" + s(ep, "path");
        if (seen.add(dedupKey)) {
          out.add(ep.deepCopy());
        }
      }
    }
    return out;
  }

  private static String resolveReceiverType(
      MethodCallExpr call, String enclosingClass, Map<String, String> localTypes) {
    if (!call.getScope().isPresent()) {
      return enclosingClass;
    }
    Expression scope = call.getScope().get();
    if (scope instanceof NameExpr) {
      String name = ((NameExpr) scope).getNameAsString();
      if (localTypes.containsKey(name)) {
        return localTypes.get(name);
      }
      if (!name.isEmpty() && Character.isUpperCase(name.charAt(0))) {
        return name;
      }
      return "";
    }
    if (scope instanceof FieldAccessExpr) {
      String fieldName = ((FieldAccessExpr) scope).getNameAsString();
      return localTypes.getOrDefault(fieldName, "");
    }
    return "";
  }

  private static String extractSimpleType(String rawType) {
    if (rawType == null || rawType.isEmpty()) {
      return "";
    }
    String t = rawType;
    int lt = t.indexOf('<');
    if (lt >= 0) {
      t = t.substring(0, lt);
    }
    t = t.replace("[]", "").trim();
    int dot = t.lastIndexOf('.');
    return dot >= 0 ? t.substring(dot + 1) : t;
  }

  private static String classOf(String qualifiedKey) {
    int dot = qualifiedKey.indexOf('.');
    return dot >= 0 ? qualifiedKey.substring(0, dot) : "";
  }

  private static String methodOf(String qualifiedKey) {
    int dot = qualifiedKey.indexOf('.');
    return dot >= 0 ? qualifiedKey.substring(dot + 1) : qualifiedKey;
  }
}
