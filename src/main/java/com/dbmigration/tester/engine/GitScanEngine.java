package com.dbmigration.tester.engine;

import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;
import static com.dbmigration.tester.util.JsonUtil.utf;

import com.dbmigration.tester.config.MigrationProperties;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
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
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.annotation.PreDestroy;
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
import org.eclipse.jgit.errors.MissingObjectException;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevObject;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.TreeFilter;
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
  public static final int MAX_XML_CACHE_ENTRIES = 8000;
  private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s");
  private static final int PARSE_THREADS =
      Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), 8));
  private static final ConcurrentHashMap<String, XmlBlobSummary> XML_CACHE =
      new ConcurrentHashMap<String, XmlBlobSummary>();

  private static final EntityResolver EMPTY_ENTITY_RESOLVER =
      new EntityResolver() {
        @Override
        public InputSource resolveEntity(String publicId, String systemId) {
          return new InputSource(new StringReader(""));
        }
      };

  private static final DefaultHandler SILENT_ERROR_HANDLER = new DefaultHandler();

  private static final ThreadLocal<DocumentBuilderFactory> DOC_BUILDER_FACTORY =
      new ThreadLocal<DocumentBuilderFactory>() {
        @Override
        protected DocumentBuilderFactory initialValue() {
          DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
          try {
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
          } catch (Exception ignored) {
          }
          try {
            f.setFeature("http://apache.org/xml/features/dom/defer-node-expansion", false);
          } catch (Exception ignored) {
          }
          try {
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
          } catch (Exception e) {
            throw new IllegalStateException("无法配置安全的 XML 解析器", e);
          }
          f.setXIncludeAware(false);
          f.setExpandEntityReferences(false);
          return f;
        }
      };

  private static final ThreadLocal<DocumentBuilder> DOC_BUILDER =
      new ThreadLocal<DocumentBuilder>() {
        @Override
        protected DocumentBuilder initialValue() {
          try {
            DocumentBuilder d = DOC_BUILDER_FACTORY.get().newDocumentBuilder();
            d.setErrorHandler(SILENT_ERROR_HANDLER);
            d.setEntityResolver(EMPTY_ENTITY_RESOLVER);
            return d;
          } catch (Exception e) {
            throw new IllegalStateException("无法创建安全的 XML 解析器", e);
          }
        }
      };

  private static final ThreadLocal<Transformer> XML_TRANSFORMER =
      new ThreadLocal<Transformer>() {
        @Override
        protected Transformer initialValue() {
          try {
            TransformerFactory tf = TransformerFactory.newInstance();
            try {
              tf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            } catch (Exception ignored) {
            }
            Transformer t = tf.newTransformer();
            t.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
            return t;
          } catch (Exception e) {
            throw new IllegalStateException("无法创建 XML 序列化器", e);
          }
        }
      };

  private static final ThreadLocal<JavaParser> JAVA_PARSER =
      new ThreadLocal<JavaParser>() {
        @Override
        protected JavaParser initialValue() {
          return new JavaParser();
        }
      };

  /** 单个 XML Blob 的不可变元数据摘要（按 Git Blob SHA-1 跨提交/跨扫描复用）。 */
  public static final class XmlBlobSummary {
    static final XmlBlobSummary NON_MAPPER =
        new XmlBlobSummary(
            false,
            false,
            false,
            Collections.<String, String>emptyMap(),
            Collections.<String, Element>emptyMap());
    static final XmlBlobSummary MAPPER_PLAIN =
        new XmlBlobSummary(
            true,
            false,
            false,
            Collections.<String, String>emptyMap(),
            Collections.<String, Element>emptyMap());
    static final XmlBlobSummary MAPPER_INCLUDE_ONLY =
        new XmlBlobSummary(
            true,
            true,
            false,
            Collections.<String, String>emptyMap(),
            Collections.<String, Element>emptyMap());

    public final boolean isMapper;
    public final boolean hasInclude;
    public final boolean hasSql;
    public final Map<String, String> sqlFragmentsXml;
    final Map<String, Element> sqlFragmentElements;

    public XmlBlobSummary(
        boolean isMapper,
        boolean hasInclude,
        boolean hasSql,
        Map<String, String> sqlFragmentsXml) {
      this(isMapper, hasInclude, hasSql, sqlFragmentsXml, Collections.<String, Element>emptyMap());
    }

    XmlBlobSummary(
        boolean isMapper,
        boolean hasInclude,
        boolean hasSql,
        Map<String, String> sqlFragmentsXml,
        Map<String, Element> sqlFragmentElements) {
      this.isMapper = isMapper;
      this.hasInclude = hasInclude;
      this.hasSql = hasSql;
      this.sqlFragmentsXml =
          (sqlFragmentsXml == null || sqlFragmentsXml.isEmpty())
              ? Collections.<String, String>emptyMap()
              : Collections.unmodifiableMap(new LinkedHashMap<String, String>(sqlFragmentsXml));
      this.sqlFragmentElements =
          (sqlFragmentElements == null || sqlFragmentElements.isEmpty())
              ? Collections.<String, Element>emptyMap()
              : Collections.unmodifiableMap(
                  new LinkedHashMap<String, Element>(sqlFragmentElements));
    }
  }

  public static int xmlCacheSize() {
    return XML_CACHE.size();
  }

  public static void clearXmlCache() {
    XML_CACHE.clear();
  }

  private static XmlBlobSummary getXmlCached(String blobHash) {
    if (blobHash == null || blobHash.isEmpty()) {
      return null;
    }
    return XML_CACHE.get(blobHash);
  }

  private static void putXmlCached(String blobHash, XmlBlobSummary summary) {
    if (blobHash == null || blobHash.isEmpty() || summary == null) {
      return;
    }
    if (XML_CACHE.size() >= MAX_XML_CACHE_ENTRIES && !XML_CACHE.containsKey(blobHash)) {
      int evictTarget = Math.max(1, MAX_XML_CACHE_ENTRIES / 5);
      Iterator<String> it = XML_CACHE.keySet().iterator();
      int removed = 0;
      while (it.hasNext() && removed < evictTarget) {
        it.next();
        it.remove();
        removed++;
      }
    }
    XML_CACHE.put(blobHash, summary);
  }

  private final MigrationProperties props;
  private final ExecutorService parseExecutor = createParseExecutor();

  public GitScanEngine(MigrationProperties props) {
    this.props = props;
  }

  private static ExecutorService createParseExecutor() {
    final AtomicInteger seq = new AtomicInteger(1);
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            PARSE_THREADS,
            PARSE_THREADS,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(),
            new ThreadFactory() {
              @Override
              public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "dmt-git-parse-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
              }
            });
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  @PreDestroy
  public void shutdown() {
    parseExecutor.shutdownNow();
  }

  private static Path resolveExistingPath(String rawPath) throws Exception {
    String trimmed = rawPath.trim();
    try {
      return Paths.get(trimmed).toRealPath();
    } catch (NoSuchFileException e) {
      throw new IllegalArgumentException("目录不存在: " + trimmed, e);
    }
  }

  public Git openGit(String path) throws Exception {
    require(path != null && !path.trim().isEmpty(), "请填写仓库路径");
    Path dir = resolveExistingPath(path);
    return Git.open(dir.toFile());
  }

  public JsonArray discover(String path) throws Exception {
    require(path != null && !path.trim().isEmpty(), "请填写项目根目录");
    Path base = resolveExistingPath(path);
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

    try (Git g = openGit(path);
        RevWalk rw = new RevWalk(g.getRepository())) {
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
        String commitId = peelCommitId(rw, ref);
        if (commitId == null) {
          continue;
        }
        String shortName = Repository.shortenRefName(refName);
        boolean isCurrent = refName.equals(fullBranch);
        JsonObject item =
            jo(
                "name",
                shortName,
                "ref",
                refName,
                "type",
                "branch",
                "current",
                isCurrent,
                "commitId",
                commitId);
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
        String commitId = peelCommitId(rw, ref);
        if (commitId == null) {
          continue;
        }
        String shortName = Repository.shortenRefName(refName);
        boolean isCurrent = refName.equals(fullBranch);
        tags.add(
            jo(
                "name",
                shortName,
                "ref",
                refName,
                "type",
                "tag",
                "current",
                isCurrent,
                "commitId",
                commitId));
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

  private static String peelCommitId(RevWalk rw, Ref ref) {
    ObjectId oid = ref.getObjectId();
    if (oid == null) {
      return null;
    }
    try {
      RevObject peeled = rw.peel(rw.parseAny(oid));
      return peeled instanceof RevCommit ? peeled.getName() : null;
    } catch (Exception ignored) {
      return null;
    }
  }

  private static String validateRevSyntax(String rev) {
    if (rev != null) {
      for (int i = 0; i < rev.length(); i++) {
        char ch = rev.charAt(i);
        if (ch != '\r' && ch != '\n' && ch != '\t' && Character.isISOControl(ch)) {
          throw new IllegalArgumentException("版本引用格式无效: " + rev.trim());
        }
      }
    }
    String trimmed = rev == null ? "" : rev.trim();
    require(!trimmed.isEmpty(), "请填写对比版本号（Commit SHA、分支名、标签或相对引用）");
    require(trimmed.length() <= 256, "版本引用长度不能超过 256 个字符");
    boolean hasControl = false;
    for (int i = 0; i < trimmed.length(); i++) {
      if (Character.isISOControl(trimmed.charAt(i))) {
        hasControl = true;
        break;
      }
    }
    require(
        !trimmed.startsWith("-") && !WHITESPACE_PATTERN.matcher(trimmed).find() && !hasControl,
        "版本引用格式无效: " + trimmed);
    return trimmed;
  }

  public String resolveCommitId(Repository repo, String rev) throws Exception {
    String trimmed = validateRevSyntax(rev);
    ObjectId targetId = null;
    try {
      targetId = repo.resolve(trimmed + "^{commit}");
    } catch (Exception ignored) {
      targetId = null;
    }
    require(
        targetId != null,
        "无法解析版本引用「" + trimmed + "」，请输入有效的 Commit SHA、分支名、标签或相对引用（如 HEAD~1）");
    return targetId.getName();
  }

  public String resolveCommitId(String path, String rev) throws Exception {
    validateRevSyntax(rev);
    try (Git g = openGit(path)) {
      return resolveCommitId(g.getRepository(), rev);
    }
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
        ObjectId targetId = null;
        try {
          targetId = repo.resolve(trimmedRef + "^{commit}");
        } catch (Exception ignored) {
          targetId = null;
        }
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
                "author",
                c.getAuthorIdent() == null ? "" : c.getAuthorIdent().getName(),
                "time",
                Instant.ofEpochSecond(c.getCommitTime()).toString(),
                "parent",
                c.getParentCount() >= 1 ? c.getParent(0).getName() : "",
                "parents",
                c.getParentCount()));
      }
    }
    return a;
  }

  public Document xml(String content) throws Exception {
    DocumentBuilder d = DOC_BUILDER.get();
    try {
      d.reset();
      d.setErrorHandler(SILENT_ERROR_HANDLER);
      d.setEntityResolver(EMPTY_ENTITY_RESOLVER);
      return d.parse(new ByteArrayInputStream(utf(content)));
    } catch (Exception e) {
      DOC_BUILDER.remove();
      throw e;
    }
  }

  private static String serialize(Node node) throws Exception {
    Transformer t = XML_TRANSFORMER.get();
    try {
      StringWriter sw = new StringWriter();
      t.transform(new DOMSource(node), new StreamResult(sw));
      return sw.toString();
    } catch (Exception e) {
      XML_TRANSFORMER.remove();
      throw e;
    }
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
        Node cp;
        Document owner = frag.getOwnerDocument();
        if (owner != null) {
          synchronized (owner) {
            cp = root.getOwnerDocument().importNode(frag, true);
          }
        } else {
          cp = root.getOwnerDocument().importNode(frag, true);
        }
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
          ParseResult<CompilationUnit> pr = JAVA_PARSER.get().parse(content);
          if (!pr.isSuccessful() || !pr.getResult().isPresent()) {
            throw new ParseProblemException(pr.getProblems());
          }
          CompilationUnit cu = pr.getResult().get();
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
                  "type",
                  "SQL",
                  "path",
                  p,
                  "repo",
                  path,
                  "before",
                  before,
                  "after",
                  after,
                  "oldRaw",
                  a.get(p) == null ? "" : a.get(p),
                  "newRaw",
                  z.get(p) == null ? "" : z.get(p),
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
                  "type",
                  "JAVA",
                  "path",
                  p,
                  "repo",
                  path,
                  "before",
                  before,
                  "after",
                  after,
                  "oldRaw",
                  a.get(p) == null ? "" : a.get(p),
                  "newRaw",
                  z.get(p) == null ? "" : z.get(p),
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
      String stmtType = s(v, "type").isEmpty() ? s(o, "type") : s(v, "type");
      JsonObject c =
          jo(
              "id",
              id(),
              "name",
              i,
              "type",
              stmtType,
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

  public Set<String> diffChangedPaths(Repository r, String beforeRev, String afterRev)
      throws Exception {
    return new TreeSet<String>(diffChangedBlobs(r, beforeRev, afterRev, null).keySet());
  }

  public SnapshotPair openSnapshotPair(
      Repository r,
      String beforeRev,
      String afterRev,
      boolean deep,
      BooleanSupplier cancelled,
      Consumer<String> progress,
      Consumer<String> logger)
      throws Exception {
    Map<String, ObjectId[]> diffMap = diffChangedBlobs(r, beforeRev, afterRev, cancelled);
    Set<String> changedPaths = new TreeSet<String>(diffMap.keySet());

    if (deep) {
      return openDualSnapshot(r, beforeRev, afterRev, true, changedPaths, cancelled, progress, logger);
    }

    boolean needsFullScan = false;
    try (ObjectReader reader = r.newObjectReader()) {
      for (Map.Entry<String, ObjectId[]> entry : diffMap.entrySet()) {
        if (cancelled != null && cancelled.getAsBoolean()) {
          throw new CancellationException();
        }
        String p = entry.getKey();
        if (!isXmlPath(p)) {
          continue;
        }
        ObjectId[] pair = entry.getValue();
        if (xmlBlobNeedsFullScan(reader, p, pair[0], logger)
            || xmlBlobNeedsFullScan(reader, p, pair[1], logger)) {
          needsFullScan = true;
          break;
        }
      }
    }

    if (needsFullScan) {
      return openDualSnapshot(
          r, beforeRev, afterRev, false, changedPaths, cancelled, progress, logger);
    }

    // ULTRA-FAST PATH：!deep 且所有变更 XML 均不含 <include>/<sql>，无需扫描未变更文件
    Snapshot fastBefore = new Snapshot(r);
    Snapshot fastAfter = new Snapshot(r);
    for (Map.Entry<String, ObjectId[]> entry : diffMap.entrySet()) {
      String p = entry.getKey();
      ObjectId[] pair = entry.getValue();
      if (pair[0] != null) {
        fastBefore.paths.put(p, pair[0]);
      }
      if (pair[1] != null) {
        fastAfter.paths.put(p, pair[1]);
      }
    }
    return new SnapshotPair(fastBefore, fastAfter, changedPaths, true);
  }

  private static final class BlobTask {
    final String path;
    final ObjectId blobId;
    final String blobHash;
    final boolean isJava;

    BlobTask(String path, ObjectId blobId, boolean isJava) {
      this.path = path;
      this.blobId = blobId;
      this.blobHash = blobId.name();
      this.isJava = isJava;
    }
  }

  private static final class ParsedBlob {
    final CallIndex.FileSummary javaSummary;
    final XmlBlobSummary xmlSummary;
    final String errorMessage;

    ParsedBlob(CallIndex.FileSummary javaSummary, XmlBlobSummary xmlSummary, String errorMessage) {
      this.javaSummary = javaSummary;
      this.xmlSummary = xmlSummary;
      this.errorMessage = errorMessage;
    }
  }

  private SnapshotPair openDualSnapshot(
      Repository r,
      String beforeRev,
      String afterRev,
      boolean deep,
      Set<String> changedPaths,
      BooleanSupplier cancelled,
      Consumer<String> progress,
      Consumer<String> logger)
      throws Exception {
    Snapshot beforeSnap = new Snapshot(r);
    Snapshot afterSnap = new Snapshot(r);

    List<String> javaAfterOrder = new ArrayList<String>();
    Map<String, String> javaAfterHash = new HashMap<String, String>();
    List<String> xmlOrder = new ArrayList<String>();
    Map<String, ObjectId> xmlBeforeIds = new HashMap<String, ObjectId>();
    Map<String, ObjectId> xmlAfterIds = new HashMap<String, ObjectId>();

    Map<String, BlobTask> uncachedByHash = new LinkedHashMap<String, BlobTask>();
    List<String> uncachedJavaPaths = new ArrayList<String>();

    try (RevWalk rw = new RevWalk(r);
        TreeWalk tw = new TreeWalk(r)) {
      tw.addTree(resolveCommit(r, rw, beforeRev).getTree());
      tw.addTree(resolveCommit(r, rw, afterRev).getTree());
      tw.setRecursive(true);

      while (tw.next()) {
        if (cancelled != null && cancelled.getAsBoolean()) {
          throw new CancellationException();
        }
        String p = tw.getPathString();
        if (!isScannablePath(p)) {
          continue;
        }
        ObjectId beforeBlob = extractFileBlobId(tw, 0);
        ObjectId afterBlob = extractFileBlobId(tw, 1);
        if (beforeBlob != null) {
          beforeSnap.paths.put(p, beforeBlob);
        }
        if (afterBlob != null) {
          afterSnap.paths.put(p, afterBlob);
        }

        if (deep && isJavaPath(p) && afterBlob != null) {
          String hash = afterBlob.name();
          javaAfterOrder.add(p);
          javaAfterHash.put(p, hash);
          if (CallIndex.getCached(hash) == null) {
            uncachedJavaPaths.add(p);
            if (!uncachedByHash.containsKey(hash)) {
              uncachedByHash.put(hash, new BlobTask(p, afterBlob, true));
            }
          }
        } else if (isXmlPath(p)) {
          xmlOrder.add(p);
          if (beforeBlob != null) {
            xmlBeforeIds.put(p, beforeBlob);
            String bHash = beforeBlob.name();
            if (getXmlCached(bHash) == null && !uncachedByHash.containsKey(bHash)) {
              uncachedByHash.put(bHash, new BlobTask(p, beforeBlob, false));
            }
          }
          if (afterBlob != null) {
            xmlAfterIds.put(p, afterBlob);
            if (!Objects.equals(beforeBlob, afterBlob)) {
              String aHash = afterBlob.name();
              if (getXmlCached(aHash) == null && !uncachedByHash.containsKey(aHash)) {
                uncachedByHash.put(aHash, new BlobTask(p, afterBlob, false));
              }
            }
          }
        }
      }
    }

    if (progress != null) {
      for (String jp : uncachedJavaPaths) {
        progress.accept("索引接口 · " + jp);
      }
    }

    Map<String, ParsedBlob> parsedResults =
        parseBlobsParallel(r, new ArrayList<BlobTask>(uncachedByHash.values()), cancelled);

    for (String p : javaAfterOrder) {
      String hash = javaAfterHash.get(p);
      CallIndex.FileSummary summary = CallIndex.getCached(hash);
      if (summary == null) {
        ParsedBlob pb = parsedResults.get(hash);
        if (pb != null) {
          if (pb.errorMessage != null) {
            if (logger != null) {
              logger.accept(p + " " + pb.errorMessage);
            }
            continue;
          }
          summary = pb.javaSummary;
        }
      }
      if (summary != null) {
        afterSnap.javaFiles.merge(summary);
      }
    }

    for (String p : xmlOrder) {
      ObjectId beforeBlob = xmlBeforeIds.get(p);
      ObjectId afterBlob = xmlAfterIds.get(p);
      boolean sameBlob = beforeBlob != null && Objects.equals(beforeBlob, afterBlob);

      if (beforeBlob != null) {
        applyXmlToSnapshot(beforeSnap, p, beforeBlob.name(), parsedResults, logger);
      }
      if (afterBlob != null) {
        // When beforeBlob and afterBlob share the same SHA-1, applyXmlToSnapshot reuses the exact
        // same XmlBlobSummary and its cached <sql> Element references for both snapshots.
        applyXmlToSnapshot(afterSnap, p, afterBlob.name(), parsedResults, sameBlob ? null : logger);
      }
    }

    return new SnapshotPair(beforeSnap, afterSnap, changedPaths, false);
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
    List<String> javaOrder = new ArrayList<String>();
    Map<String, String> javaHashes = new HashMap<String, String>();
    List<String> xmlOrder = new ArrayList<String>();
    Map<String, String> xmlHashes = new HashMap<String, String>();

    Map<String, BlobTask> uncachedByHash = new LinkedHashMap<String, BlobTask>();
    List<String> uncachedJavaPaths = new ArrayList<String>();

    try (RevWalk rw = new RevWalk(r);
        TreeWalk w = new TreeWalk(r)) {
      w.addTree(resolveCommit(r, rw, rev).getTree());
      w.setRecursive(true);
      while (w.next()) {
        if (cancelled != null && cancelled.getAsBoolean()) {
          throw new CancellationException();
        }
        String p = w.getPathString();
        if (!isScannablePath(p)) {
          continue;
        }
        ObjectId blobId = w.getObjectId(0);
        snap.paths.put(p, blobId);
        if (deep && isJavaPath(p)) {
          String hash = blobId.name();
          javaOrder.add(p);
          javaHashes.put(p, hash);
          if (CallIndex.getCached(hash) == null) {
            uncachedJavaPaths.add(p);
            if (!uncachedByHash.containsKey(hash)) {
              uncachedByHash.put(hash, new BlobTask(p, blobId, true));
            }
          }
        } else if (isXmlPath(p)) {
          String hash = blobId.name();
          xmlOrder.add(p);
          xmlHashes.put(p, hash);
          if (getXmlCached(hash) == null && !uncachedByHash.containsKey(hash)) {
            uncachedByHash.put(hash, new BlobTask(p, blobId, false));
          }
        }
      }
    }

    if (progress != null) {
      for (String jp : uncachedJavaPaths) {
        progress.accept("索引接口 · " + jp);
      }
    }

    Map<String, ParsedBlob> parsedResults =
        parseBlobsParallel(r, new ArrayList<BlobTask>(uncachedByHash.values()), cancelled);

    for (String p : javaOrder) {
      String hash = javaHashes.get(p);
      CallIndex.FileSummary summary = CallIndex.getCached(hash);
      if (summary == null) {
        ParsedBlob pb = parsedResults.get(hash);
        if (pb != null) {
          if (pb.errorMessage != null) {
            if (logger != null) {
              logger.accept(p + " " + pb.errorMessage);
            }
            continue;
          }
          summary = pb.javaSummary;
        }
      }
      if (summary != null) {
        snap.javaFiles.merge(summary);
      }
    }

    for (String p : xmlOrder) {
      applyXmlToSnapshot(snap, p, xmlHashes.get(p), parsedResults, logger);
    }
    return snap;
  }

  private void applyXmlToSnapshot(
      Snapshot snap,
      String path,
      String blobHash,
      Map<String, ParsedBlob> parsedResults,
      Consumer<String> logger) {
    XmlBlobSummary summary = getXmlCached(blobHash);
    if (summary == null) {
      ParsedBlob pb = parsedResults.get(blobHash);
      if (pb != null) {
        if (pb.errorMessage != null) {
          if (logger != null) {
            logger.accept(path + " " + pb.errorMessage);
          }
          return;
        }
        summary = pb.xmlSummary;
      }
    }
    if (summary == null || !summary.isMapper) {
      return;
    }
    if (summary.hasInclude) {
      snap.includePaths.add(path);
    }
    if (summary.hasSql) {
      snap.sqlFragmentPaths.add(path);
      try {
        materializeCachedFragments(summary, snap.fragments);
      } catch (Exception e) {
        if (logger != null) {
          logger.accept(path + " " + e.getMessage());
        }
      }
    }
  }

  private Map<String, ParsedBlob> parseBlobsParallel(
      final Repository r, final List<BlobTask> tasks, final BooleanSupplier cancelled)
      throws Exception {
    if (tasks.isEmpty()) {
      return Collections.emptyMap();
    }
    if (tasks.size() <= 2 || PARSE_THREADS <= 1) {
      Map<String, ParsedBlob> single = new HashMap<String, ParsedBlob>(tasks.size() * 2);
      try (ObjectReader reader = r.newObjectReader()) {
        for (BlobTask task : tasks) {
          if (cancelled != null && cancelled.getAsBoolean()) {
            throw new CancellationException();
          }
          single.put(task.blobHash, parseSingleBlob(reader, task));
        }
      }
      return single;
    }

    int workerCount = Math.min(PARSE_THREADS, tasks.size());
    final int chunkSize = (tasks.size() + workerCount - 1) / workerCount;
    List<Future<Map<String, ParsedBlob>>> futures =
        new ArrayList<Future<Map<String, ParsedBlob>>>(workerCount);
    for (int w = 0; w < workerCount; w++) {
      final int from = w * chunkSize;
      final int to = Math.min(tasks.size(), from + chunkSize);
      if (from >= to) {
        break;
      }
      futures.add(
          parseExecutor.submit(
              new Callable<Map<String, ParsedBlob>>() {
                @Override
                public Map<String, ParsedBlob> call() throws Exception {
                  Map<String, ParsedBlob> local =
                      new HashMap<String, ParsedBlob>((to - from) * 2);
                  try (ObjectReader reader = r.newObjectReader()) {
                    for (int i = from; i < to; i++) {
                      if (cancelled != null && cancelled.getAsBoolean()) {
                        throw new CancellationException();
                      }
                      BlobTask task = tasks.get(i);
                      local.put(task.blobHash, parseSingleBlob(reader, task));
                    }
                  }
                  return local;
                }
              }));
    }

    Map<String, ParsedBlob> merged = new HashMap<String, ParsedBlob>(tasks.size() * 2);
    CancellationException cancelErr = null;
    Throwable firstErr = null;
    for (Future<Map<String, ParsedBlob>> f : futures) {
      try {
        merged.putAll(f.get());
      } catch (ExecutionException ee) {
        Throwable cause = ee.getCause();
        if (cause instanceof CancellationException) {
          cancelErr = (CancellationException) cause;
        } else if (firstErr == null) {
          firstErr = cause != null ? cause : ee;
        }
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        if (cancelErr == null) {
          cancelErr = new CancellationException();
        }
      }
    }
    if (cancelErr != null) {
      throw cancelErr;
    }
    if (firstErr != null) {
      if (firstErr instanceof Exception) {
        throw (Exception) firstErr;
      }
      if (firstErr instanceof Error) {
        throw (Error) firstErr;
      }
      throw new RuntimeException(firstErr);
    }
    return merged;
  }

  private ParsedBlob parseSingleBlob(ObjectReader reader, BlobTask task) {
    try {
      if (task.isJava) {
        String src = readBlob(reader, task.path, task.blobId);
        CallIndex.FileSummary parsed = CallIndex.parseFile(src);
        CallIndex.putCached(task.blobHash, parsed);
        return new ParsedBlob(parsed, null, null);
      } else {
        XmlBlobSummary parsed = inspectAndCacheXmlBlob(reader, task.path, task.blobId, null);
        return new ParsedBlob(null, parsed, null);
      }
    } catch (Exception e) {
      return new ParsedBlob(null, null, e.getMessage());
    }
  }

  private static RevCommit resolveCommit(Repository r, RevWalk rw, String rev) throws Exception {
    try {
      ObjectId oid = r.resolve(rev + "^{commit}");
      require(oid != null, "无法解析 Commit " + rev);
      return rw.parseCommit(oid);
    } catch (MissingObjectException e) {
      throw new IllegalArgumentException("无法解析 Commit " + rev, e);
    }
  }

  private Map<String, ObjectId[]> diffChangedBlobs(
      Repository r, String beforeRev, String afterRev, BooleanSupplier cancelled)
      throws Exception {
    Map<String, ObjectId[]> changed = new TreeMap<String, ObjectId[]>();
    try (RevWalk rw = new RevWalk(r);
        TreeWalk tw = new TreeWalk(r)) {
      tw.addTree(resolveCommit(r, rw, beforeRev).getTree());
      tw.addTree(resolveCommit(r, rw, afterRev).getTree());
      tw.setRecursive(true);
      tw.setFilter(TreeFilter.ANY_DIFF);
      while (tw.next()) {
        if (cancelled != null && cancelled.getAsBoolean()) {
          throw new CancellationException();
        }
        String p = tw.getPathString();
        if (!isScannablePath(p)) {
          continue;
        }
        ObjectId beforeBlob = extractFileBlobId(tw, 0);
        ObjectId afterBlob = extractFileBlobId(tw, 1);
        if (Objects.equals(beforeBlob, afterBlob)) {
          continue;
        }
        changed.put(p, new ObjectId[] {beforeBlob, afterBlob});
      }
    }
    return changed;
  }

  private boolean xmlBlobNeedsFullScan(
      ObjectReader reader, String path, ObjectId blobId, Consumer<String> logger) {
    if (blobId == null) {
      return false;
    }
    try {
      String blobHash = blobId.name();
      XmlBlobSummary summary = getXmlCached(blobHash);
      if (summary == null) {
        summary = inspectAndCacheXmlBlob(reader, path, blobId, null);
      }
      return summary.isMapper && (summary.hasInclude || summary.hasSql);
    } catch (Exception e) {
      if (logger != null) {
        logger.accept(path + " " + e.getMessage());
      }
      return false;
    }
  }

  private XmlBlobSummary inspectAndCacheXmlBlob(
      ObjectReader reader, String path, ObjectId blobId, Map<String, Element> targetFragments)
      throws Exception {
    String blobHash = blobId.name();
    String src = readBlob(reader, path, blobId);
    if (!src.contains("<mapper")) {
      putXmlCached(blobHash, XmlBlobSummary.NON_MAPPER);
      return XmlBlobSummary.NON_MAPPER;
    }
    boolean hasInclude = src.contains("<include");
    if (!src.contains("<sql")) {
      XmlBlobSummary summary =
          hasInclude ? XmlBlobSummary.MAPPER_INCLUDE_ONLY : XmlBlobSummary.MAPPER_PLAIN;
      putXmlCached(blobHash, summary);
      return summary;
    }

    Document d = xml(src);
    if (!"mapper".equals(d.getDocumentElement().getTagName())) {
      putXmlCached(blobHash, XmlBlobSummary.NON_MAPPER);
      return XmlBlobSummary.NON_MAPPER;
    }
    String ns = d.getDocumentElement().getAttribute("namespace");
    NodeList ll = d.getElementsByTagName("sql");
    Map<String, String> fragXmlMap = new LinkedHashMap<String, String>();
    Map<String, Element> fragElemMap = new LinkedHashMap<String, Element>();
    if (ll.getLength() > 0) {
      // Copy only <sql> fragment nodes into a tiny dedicated Document so the full mapper DOM can
      // be garbage-collected while cache hits reuse the parsed Elements with zero XML re-parsing.
      Document fragDoc = DOC_BUILDER.get().newDocument();
      Element wrapper = fragDoc.createElement("_fragments");
      fragDoc.appendChild(wrapper);
      for (int i = 0; i < ll.getLength(); i++) {
        Element e = (Element) ll.item(i);
        String key = ns + "." + e.getAttribute("id");
        Element imported = (Element) fragDoc.importNode(e, true);
        wrapper.appendChild(imported);
        fragElemMap.put(key, imported);
        if (targetFragments != null) {
          targetFragments.put(key, imported);
        }
        fragXmlMap.put(key, serialize(imported));
      }
    }
    boolean hasSql = !fragXmlMap.isEmpty();
    XmlBlobSummary summary =
        hasSql
            ? new XmlBlobSummary(true, hasInclude, true, fragXmlMap, fragElemMap)
            : (hasInclude ? XmlBlobSummary.MAPPER_INCLUDE_ONLY : XmlBlobSummary.MAPPER_PLAIN);
    putXmlCached(blobHash, summary);
    return summary;
  }

  private void materializeCachedFragments(
      XmlBlobSummary summary, Map<String, Element> targetFragments) throws Exception {
    if (summary == null || targetFragments == null) {
      return;
    }
    if (!summary.sqlFragmentElements.isEmpty()) {
      targetFragments.putAll(summary.sqlFragmentElements);
      return;
    }
    if (summary.sqlFragmentsXml.isEmpty()) {
      return;
    }
    if (summary.sqlFragmentsXml.size() == 1) {
      Map.Entry<String, String> only = summary.sqlFragmentsXml.entrySet().iterator().next();
      Document d = xml(only.getValue());
      Element root = d.getDocumentElement();
      if (root != null) {
        targetFragments.put(only.getKey(), root);
      }
      return;
    }
    List<String> keys = new ArrayList<String>(summary.sqlFragmentsXml.size());
    StringBuilder combined = new StringBuilder("<_fragments>");
    for (Map.Entry<String, String> en : summary.sqlFragmentsXml.entrySet()) {
      keys.add(en.getKey());
      combined.append(en.getValue());
    }
    combined.append("</_fragments>");
    Document d = xml(combined.toString());
    int idx = 0;
    for (Node child = d.getDocumentElement().getFirstChild();
        child != null && idx < keys.size();
        child = child.getNextSibling()) {
      if (child instanceof Element) {
        targetFragments.put(keys.get(idx++), (Element) child);
      }
    }
  }

  private static ObjectId extractFileBlobId(TreeWalk tw, int treeIndex) {
    FileMode mode = tw.getFileMode(treeIndex);
    if (mode == null
        || FileMode.MISSING.equals(mode)
        || FileMode.TREE.equals(mode)
        || FileMode.GITLINK.equals(mode)) {
      return null;
    }
    ObjectId oid = tw.getObjectId(treeIndex);
    return (oid == null || ObjectId.zeroId().equals(oid)) ? null : oid;
  }

  private static String readBlob(Repository repo, String path, ObjectId blobId) throws Exception {
    try (ObjectReader reader = repo.newObjectReader()) {
      return readBlob(reader, path, blobId);
    }
  }

  private static String readBlob(ObjectReader reader, String path, ObjectId blobId)
      throws Exception {
    ObjectLoader loader = reader.open(blobId);
    require(loader.getSize() <= MAX_SCAN_FILE_BYTES, "超过 4 MB，需人工检查 " + path);
    return new String(loader.getBytes(), StandardCharsets.UTF_8);
  }

  private static boolean isScannablePath(String p) {
    if (p == null) {
      return false;
    }
    int dot = p.lastIndexOf('.');
    if (dot <= 0 || dot >= p.length() - 1) {
      return false;
    }
    String ext = p.substring(dot + 1);
    return "xml".equalsIgnoreCase(ext)
        || "java".equalsIgnoreCase(ext)
        || "yml".equalsIgnoreCase(ext)
        || "yaml".equalsIgnoreCase(ext)
        || "properties".equalsIgnoreCase(ext)
        || "sql".equalsIgnoreCase(ext);
  }

  private static boolean isXmlPath(String p) {
    return p != null && p.length() > 4 && p.regionMatches(true, p.length() - 4, ".xml", 0, 4);
  }

  private static boolean isJavaPath(String p) {
    return p != null && p.length() > 5 && p.regionMatches(true, p.length() - 5, ".java", 0, 5);
  }

  /**
   * 双版本差异快照对：包含前后快照、变更文件集合，以及是否命中 Diff-First 极速路径标记。
   */
  public static final class SnapshotPair {
    public final Snapshot before;
    public final Snapshot after;
    public final Set<String> changedPaths;
    public final boolean fastPath;

    public SnapshotPair(
        Snapshot before, Snapshot after, Set<String> changedPaths, boolean fastPath) {
      this.before = before;
      this.after = after;
      this.changedPaths = changedPaths;
      this.fastPath = fastPath;
    }

    public SnapshotPair(Snapshot before, Snapshot after, Set<String> changedPaths) {
      this(before, after, changedPaths, false);
    }

    public Set<String> affectedPaths() {
      Set<String> affected = new TreeSet<String>(changedPaths);
      for (String p : changedPaths) {
        if (before.hasSqlFragment(p) || after.hasSqlFragment(p)) {
          affected.addAll(after.getIncludePaths());
          break;
        }
      }
      return affected;
    }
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
      return readBlob(repo, path, paths.get(path));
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
