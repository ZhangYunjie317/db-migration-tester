package com.dbmigration.tester.engine;

import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;
import static com.dbmigration.tester.util.JsonUtil.utf;

import com.dbmigration.tester.config.MigrationProperties;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Stream;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ListBranchCommand;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.EntityResolver;
import org.xml.sax.InputSource;
import org.xml.sax.helpers.DefaultHandler;

/**
 * Git 仓库发现、提交读取、XML/Java SQL 提取、差异分析与低内存快照扫描引擎。
 */
@Service
public class GitScanEngine {

  private static final long MAX_SCAN_FILE_BYTES = 4L * 1024L * 1024L;

  private final MigrationProperties props;

  public GitScanEngine(MigrationProperties props) {
    this.props = props;
  }

  public Git openGit(String path) throws Exception {
    require(path != null && !path.trim().isEmpty(), "请填写仓库路径");
    Path dir = Paths.get(path.trim()).toRealPath();
    return Git.open(dir.toFile());
  }

  public JsonArray discover(String path) throws Exception {
    require(path != null && !path.trim().isEmpty(), "请填写项目根目录");
    Path base = Paths.get(path.trim()).toRealPath();
    require(Files.isDirectory(base), "项目路径必须是目录");

    JsonArray a = new JsonArray();
    try (Stream<Path> stream = Files.walk(base, 5)) {
      Iterator<Path> it = stream.iterator();
      while (it.hasNext() && a.size() < 100) {
        Path p = it.next();
        if (p.getFileName() != null && ".git".equals(p.getFileName().toString())) {
          Path parent = p.getParent();
          if (parent != null) {
            a.add(jo("name", parent.getFileName().toString(), "path", parent.toString()));
          }
        }
      }
    }
    return a;
  }

  public JsonArray branches(String path) throws Exception {
    List<JsonObject> currentList = new ArrayList<JsonObject>();
    List<JsonObject> localBranches = new ArrayList<JsonObject>();
    List<JsonObject> remoteBranches = new ArrayList<JsonObject>();
    List<JsonObject> tags = new ArrayList<JsonObject>();

    try (Git g = openGit(path)) {
      Repository repo = g.getRepository();
      String fullBranch = repo.getFullBranch();

      for (Ref ref : g.branchList().setListMode(ListBranchCommand.ListMode.ALL).call()) {
        if (ref == null || ref.isSymbolic()) {
          continue;
        }
        String refName = ref.getName();
        if (refName == null || refName.endsWith("/HEAD")) {
          continue;
        }
        String shortName = Repository.shortenRefName(refName);
        boolean isCurrent = refName.equals(fullBranch);
        JsonObject item =
            jo("name", shortName, "ref", refName, "type", "branch", "current", isCurrent);
        if (isCurrent) {
          currentList.add(item);
        } else if (refName.startsWith("refs/heads/")) {
          localBranches.add(item);
        } else {
          remoteBranches.add(item);
        }
      }

      for (Ref ref : g.tagList().call()) {
        if (ref == null || ref.isSymbolic()) {
          continue;
        }
        String refName = ref.getName();
        if (refName == null) {
          continue;
        }
        String shortName = Repository.shortenRefName(refName);
        boolean isCurrent = refName.equals(fullBranch);
        tags.add(jo("name", shortName, "ref", refName, "type", "tag", "current", isCurrent));
      }
    }

    Comparator<JsonObject> byName =
        new Comparator<JsonObject>() {
          @Override
          public int compare(JsonObject a, JsonObject b) {
            return s(a, "name").compareTo(s(b, "name"));
          }
        };
    Collections.sort(localBranches, byName);
    Collections.sort(remoteBranches, byName);
    Collections.sort(tags, byName);

    JsonArray out = new JsonArray();
    for (JsonObject item : currentList) {
      out.add(item);
    }
    for (JsonObject item : localBranches) {
      out.add(item);
    }
    for (JsonObject item : remoteBranches) {
      out.add(item);
    }
    for (JsonObject item : tags) {
      out.add(item);
    }
    return out;
  }

  public JsonArray commits(String path) throws Exception {
    return commits(path, null);
  }

  public JsonArray commits(String path, String ref) throws Exception {
    JsonArray a = new JsonArray();
    try (Git g = openGit(path)) {
      Repository repo = g.getRepository();
      String trimmedRef = ref == null ? "" : ref.trim();
      Iterable<RevCommit> log;
      if (!trimmedRef.isEmpty()) {
        ObjectId targetId = repo.resolve(trimmedRef + "^{commit}");
        require(targetId != null, "无法解析分支或标签: " + trimmedRef);
        log = g.log().add(targetId).setMaxCount(250).call();
      } else {
        ObjectId head = repo.resolve("HEAD");
        require(head != null, "仓库还没有提交");
        log = g.log().setMaxCount(250).call();
      }
      for (RevCommit c : log) {
        a.add(
            jo(
                "id",
                c.getName(),
                "message",
                c.getShortMessage(),
                "time",
                new Date(c.getCommitTime() * 1000L).toString(),
                "parent",
                c.getParentCount() >= 1 ? c.getParent(0).getName() : "",
                "parents",
                c.getParentCount()));
      }
    }
    return a;
  }

  public Document xml(String content) throws Exception {
    DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
    try {
      f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    } catch (Exception ignored) {
    }
    f.setFeature("http://xml.org/sax/features/external-general-entities", false);
    f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
    f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
    f.setXIncludeAware(false);
    f.setExpandEntityReferences(false);
    DocumentBuilder d = f.newDocumentBuilder();
    d.setErrorHandler(new DefaultHandler());
    d.setEntityResolver(
        new EntityResolver() {
          @Override
          public InputSource resolveEntity(String publicId, String systemId) {
            return new InputSource(new StringReader(""));
          }
        });
    return d.parse(new ByteArrayInputStream(utf(content)));
  }

  private static String serialize(Node node) throws Exception {
    TransformerFactory tf = TransformerFactory.newInstance();
    try {
      tf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    } catch (Exception ignored) {
    }
    Transformer t = tf.newTransformer();
    t.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
    StringWriter sw = new StringWriter();
    t.transform(new DOMSource(node), new StreamResult(sw));
    return sw.toString();
  }

  private static void includes(Node root, String ns, Map<String, Element> fragments, int depth)
      throws Exception {
    require(depth < 15, "include 循环或嵌套过深");
    for (Node node = root.getFirstChild(); node != null; ) {
      Node next = node.getNextSibling();
      if (node instanceof Element && "include".equals(node.getNodeName())) {
        Element e = (Element) node;
        String ref = e.getAttribute("refid");
        if (!ref.contains(".")) {
          ref = ns + "." + ref;
        }
        Element frag = fragments.get(ref);
        require(frag != null, "未找到 SQL 片段: " + ref);
        require(e.getElementsByTagName("property").getLength() == 0, "include property 需要人工处理");
        Node cp = root.getOwnerDocument().importNode(frag, true);
        includes(cp, ref.substring(0, ref.lastIndexOf('.')), fragments, depth + 1);
        while (cp.getFirstChild() != null) {
          root.insertBefore(cp.getFirstChild(), node);
        }
        root.removeChild(node);
      } else if (node instanceof Element) {
        includes(node, ns, fragments, depth + 1);
      }
      node = next;
    }
  }

  public Map<String, JsonObject> statements(
      Map<String, String> files, Map<String, Element> shared) {
    Map<String, JsonObject> out = new LinkedHashMap<String, JsonObject>();
    Map<String, Element> fragments = new HashMap<String, Element>();
    if (shared != null) {
      fragments.putAll(shared);
    }
    Map<String, Document> docs = new LinkedHashMap<String, Document>();

    for (Map.Entry<String, String> en : files.entrySet()) {
      if (en.getKey().endsWith(".xml") && en.getValue() != null && en.getValue().contains("<mapper")) {
        try {
          Document d = xml(en.getValue());
          if (!"mapper".equals(d.getDocumentElement().getTagName())) {
            continue;
          }
          docs.put(en.getKey(), d);
          String ns = d.getDocumentElement().getAttribute("namespace");
          NodeList l = d.getElementsByTagName("sql");
          for (int i = 0; i < l.getLength(); i++) {
            Element e = (Element) l.item(i);
            fragments.put(ns + "." + e.getAttribute("id"), e);
          }
        } catch (Exception e) {
          out.put(
              en.getKey() + "#parse",
              jo(
                  "path",
                  en.getKey(),
                  "name",
                  "XML 解析失败",
                  "script",
                  "",
                  "warning",
                  e.getMessage()));
        }
      }
    }

    for (Map.Entry<String, Document> en : docs.entrySet()) {
      Element root = en.getValue().getDocumentElement();
      String ns = root.getAttribute("namespace");
      for (Node x = root.getFirstChild(); x != null; x = x.getNextSibling()) {
        if (x instanceof Element
            && Arrays.asList("select", "insert", "update", "delete").contains(x.getNodeName())) {
          Element e = (Element) x;
          String name = ns + "." + e.getAttribute("id");
          String db = e.getAttribute("databaseId");
          String ident = name + (db.isEmpty() ? "" : "@" + db);
          String raw = "";
          String script = "";
          String warning = "";
          try {
            raw = serialize(e);
            Element clone = (Element) e.cloneNode(true);
            includes(clone, ns, fragments, 0);
            StringBuilder z = new StringBuilder("<script>");
            for (Node ch = clone.getFirstChild(); ch != null; ch = ch.getNextSibling()) {
              z.append(serialize(ch));
            }
            script = z.append("</script>").toString();
          } catch (Exception err) {
            warning = err.getMessage() == null ? err.toString() : err.getMessage();
          }
          out.put(
              ident,
              jo(
                  "path",
                  en.getKey(),
                  "name",
                  name,
                  "type",
                  e.getTagName().toUpperCase(Locale.ROOT),
                  "raw",
                  raw,
                  "script",
                  script,
                  "warning",
                  warning));
        }
      }
    }

    for (Map.Entry<String, String> en : files.entrySet()) {
      String content = en.getValue();
      if (en.getKey().endsWith(".java")
          && content != null
          && (content.contains("@Select")
              || content.contains("@Insert")
              || content.contains("@Update")
              || content.contains("@Delete"))) {
        try {
          CompilationUnit cu = StaticJavaParser.parse(content);
          for (MethodDeclaration m : cu.findAll(MethodDeclaration.class)) {
            for (AnnotationExpr a : m.getAnnotations()) {
              String t = a.getName().getIdentifier().toUpperCase(Locale.ROOT);
              if (!Arrays.asList("SELECT", "INSERT", "UPDATE", "DELETE").contains(t)) {
                continue;
              }
              List<StringLiteralExpr> v = a.findAll(StringLiteralExpr.class);
              StringBuilder sql = new StringBuilder();
              for (StringLiteralExpr st : v) {
                sql.append(st.asString()).append(" ");
              }
              String name = en.getKey() + "#" + m.getSignature();
              out.put(
                  name,
                  jo(
                      "path",
                      en.getKey(),
                      "name",
                      name,
                      "type",
                      t,
                      "raw",
                      a.toString(),
                      "script",
                      sql.toString().trim(),
                      "warning",
                      v.isEmpty() ? "注解非字面量" : ""));
            }
          }
        } catch (Exception e) {
          out.put(
              en.getKey() + "#parse",
              jo(
                  "path",
                  en.getKey(),
                  "name",
                  "Java 解析失败",
                  "script",
                  "",
                  "warning",
                  e.getMessage()));
        }
      }
    }
    return out;
  }

  public JsonObject analyze(
      JsonObject req,
      Map<String, String> a,
      Map<String, String> z,
      Map<String, Element> fa,
      Map<String, Element> fz,
      CallIndex javaFiles)
      throws Exception {
    String path = s(req, "path");
    String before = s(req, "before");
    String after = s(req, "after");
    Map<String, JsonObject> old = statements(a, fa);
    Map<String, JsonObject> newer = statements(z, fz);
    Set<String> ids = new TreeSet<String>(old.keySet());
    ids.addAll(newer.keySet());
    JsonArray result = new JsonArray();
    JsonArray changes = new JsonArray();
    Set<String> paths = new TreeSet<String>(a.keySet());
    paths.addAll(z.keySet());

    for (String p : paths) {
      if (!Objects.equals(a.get(p), z.get(p))) {
        changes.add(
            jo(
                "path",
                p,
                "status",
                a.containsKey(p) ? (z.containsKey(p) ? "修改" : "删除") : "新增"));
        String src = (z.containsKey(p) ? z.get(p) : "") + "\n" + (a.containsKey(p) ? a.get(p) : "");
        if (p.endsWith(".sql")) {
          result.add(
              jo(
                  "id",
                  id(),
                  "name",
                  p + " / SQL 文件",
                  "path",
                  p,
                  "repo",
                  path,
                  "before",
                  before,
                  "after",
                  after,
                  "oldRaw",
                  a.get(p),
                  "newRaw",
                  z.get(p),
                  "oldScript",
                  "",
                  "newScript",
                  "",
                  "warning",
                  "SQL 文件可能包含多条语句，须人工拆分和审核",
                  "source",
                  s(req, "source"),
                  "target",
                  s(req, "target"),
                  "params",
                  new JsonObject(),
                  "status",
                  "待人工处理"));
        }
        if (p.endsWith(".java")
            && (src.contains("QueryWrapper")
                || src.contains("UpdateWrapper")
                || src.contains("SelectProvider")
                || src.contains("LambdaQueryWrapper"))) {
          result.add(
              jo(
                  "id",
                  id(),
                  "name",
                  p + " / Wrapper 或 Provider",
                  "path",
                  p,
                  "repo",
                  path,
                  "before",
                  before,
                  "after",
                  after,
                  "oldScript",
                  "",
                  "newScript",
                  "",
                  "warning",
                  "Java 动态生成 SQL，须人工补充",
                  "source",
                  s(req, "source"),
                  "target",
                  s(req, "target"),
                  "params",
                  new JsonObject(),
                  "status",
                  "待人工处理"));
        }
      }
    }

    for (String i : ids) {
      JsonObject o = old.getOrDefault(i, new JsonObject());
      JsonObject v = newer.getOrDefault(i, new JsonObject());
      if (o.equals(v)) {
        continue;
      }
      JsonObject c =
          jo(
              "id",
              id(),
              "name",
              i,
              "path",
              s(v, "path").isEmpty() ? s(o, "path") : s(v, "path"),
              "repo",
              path,
              "before",
              before,
              "after",
              after,
              "oldScript",
              s(o, "script"),
              "newScript",
              s(v, "script"),
              "oldRaw",
              s(o, "raw"),
              "newRaw",
              s(v, "raw"),
              "warning",
              s(o, "warning") + " " + s(v, "warning"),
              "source",
              s(req, "source"),
              "target",
              s(req, "target"),
              "params",
              new JsonObject(),
              "status",
              "待确认",
              "endpoints",
              javaFiles == null ? new JsonArray() : javaFiles.candidates(i));
      if (s(c, "oldScript").isEmpty() || s(c, "newScript").isEmpty()) {
        c.addProperty("status", "待人工处理");
      }
      result.add(c);
    }
    return jo("cases", result, "changes", changes);
  }

  public Snapshot openSnapshot(
      Repository r,
      String rev,
      boolean deep,
      BooleanSupplier cancelled,
      Consumer<String> progress,
      Consumer<String> logger)
      throws Exception {
    Snapshot snap = new Snapshot(r);
    try (RevWalk rw = new RevWalk(r);
        TreeWalk w = new TreeWalk(r)) {
      ObjectId oid = r.resolve(rev + "^{commit}");
      require(oid != null, "无法解析 Commit " + rev);
      w.addTree(rw.parseCommit(oid).getTree());
      w.setRecursive(true);
      while (w.next()) {
        if (cancelled != null && cancelled.getAsBoolean()) {
          throw new CancellationException();
        }
        String p = w.getPathString();
        if (!p.matches("(?i).+\\.(xml|java|yml|yaml|properties|sql)")) {
          continue;
        }
        ObjectId blobId = w.getObjectId(0);
        snap.paths.put(p, blobId);
        if (p.endsWith(".xml") || (deep && p.endsWith(".java"))) {
          try {
            if (p.endsWith(".java")) {
              String blobHash = blobId.name();
              CallIndex.FileSummary cached = CallIndex.getCached(blobHash);
              if (cached != null) {
                snap.javaFiles.merge(cached);
              } else {
                if (progress != null) {
                  progress.accept("索引接口 · " + p);
                }
                String src = snap.readFile(p);
                CallIndex.FileSummary parsed = CallIndex.parseFile(src);
                CallIndex.putCached(blobHash, parsed);
                snap.javaFiles.merge(parsed);
              }
            } else {
              String src = snap.readFile(p);
              if (src.contains("<mapper")) {
                if (src.contains("<include")) {
                  snap.includePaths.add(p);
                }
                if (src.contains("<sql")) {
                  snap.sqlFragmentPaths.add(p);
                  Document d = xml(src);
                  if ("mapper".equals(d.getDocumentElement().getTagName())) {
                    String ns = d.getDocumentElement().getAttribute("namespace");
                    NodeList ll = d.getElementsByTagName("sql");
                    for (int i = 0; i < ll.getLength(); i++) {
                      Element e = (Element) ll.item(i);
                      snap.fragments.put(ns + "." + e.getAttribute("id"), e);
                    }
                  }
                }
              }
            }
          } catch (Exception e) {
            if (logger != null) {
              logger.accept(p + " " + e.getMessage());
            }
          }
        }
      }
    }
    return snap;
  }

  /**
   * 仅保留路径 -> ObjectId 映射、&lt;sql&gt; 片段 DOM、以及含 &lt;include&gt;/&lt;sql&gt; 的路径索引，
   * 避免将整仓 XML 文本缓存在内存中。
   */
  public static final class Snapshot {
    public final Map<String, ObjectId> paths = new TreeMap<String, ObjectId>();
    public final Map<String, Element> fragments = new HashMap<String, Element>();
    public final CallIndex javaFiles = new CallIndex();
    public final Set<String> sqlFragmentPaths = new LinkedHashSet<String>();
    public final Set<String> includePaths = new LinkedHashSet<String>();
    public final Repository repo;

    public Snapshot(Repository repo) {
      this.repo = repo;
    }

    public String readFile(String path) throws Exception {
      if (!paths.containsKey(path)) {
        return "";
      }
      ObjectLoader loader = repo.open(paths.get(path));
      require(loader.getSize() <= MAX_SCAN_FILE_BYTES, "超过 4 MB，需人工检查 " + path);
      return new String(loader.getBytes(), StandardCharsets.UTF_8);
    }

    public Map<String, String> one(String path) throws Exception {
      return paths.containsKey(path)
          ? Collections.singletonMap(path, readFile(path))
          : Collections.<String, String>emptyMap();
    }

    public boolean hasSqlFragment(String path) {
      return sqlFragmentPaths.contains(path);
    }

    public Set<String> getIncludePaths() {
      return includePaths;
    }
  }
}
