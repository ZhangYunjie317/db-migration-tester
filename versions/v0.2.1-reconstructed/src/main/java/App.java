import com.github.javaparser.*;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.google.gson.*;
import com.sun.net.httpserver.*;
import java.io.*;
import java.math.BigDecimal;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import java.util.zip.*;
import javax.crypto.*;
import javax.crypto.spec.*;
import javax.xml.parsers.*;
import javax.xml.transform.*;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.apache.ibatis.mapping.*;
import org.apache.ibatis.reflection.MetaObject;
import org.apache.ibatis.scripting.xmltags.XMLLanguageDriver;
import org.apache.ibatis.session.Configuration;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.revwalk.*;
import org.eclipse.jgit.treewalk.*;
import org.w3c.dom.*;

public class App {
  static final Gson G = new GsonBuilder().serializeNulls().setPrettyPrinting().create();
  static final Path ROOT =
      Paths.get(System.getProperty("migration.data", "migration-data")).toAbsolutePath();
  static JsonObject state;
  static byte[] key;
  static java.nio.channels.FileChannel lockChannel;
  static java.nio.channels.FileLock dataLock;
  static final Object LOCK = new Object();
  static boolean sharedMode = false;
  static final String TOKEN = UUID.randomUUID().toString();
  static final int LIMIT = 500;

  static String s(JsonObject o, String k) {
    return o != null && o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : "";
  }

  static boolean b(JsonObject o, String k) {
    return o != null && o.has(k) && o.get(k).getAsBoolean();
  }

  static int n(JsonObject o, String k, int d) {
    try {
      return o.get(k).getAsInt();
    } catch (Exception e) {
      return d;
    }
  }

  static JsonArray arr(JsonObject o, String k) {
    return o.has(k) && o.get(k).isJsonArray() ? o.getAsJsonArray(k) : new JsonArray();
  }

  static JsonObject obj(JsonObject o, String k) {
    return o.has(k) && o.get(k).isJsonObject() ? o.getAsJsonObject(k) : new JsonObject();
  }

  static JsonObject jo(Object... a) {
    JsonObject o = new JsonObject();
    for (int i = 0; i < a.length; i += 2) o.add((String) a[i], G.toJsonTree(a[i + 1]));
    return o;
  }

  static JsonObject parse(String x) {
    return new JsonParser().parse(x).getAsJsonObject();
  }

  static String id() {
    return UUID.randomUUID().toString();
  }

  static String now() {
    return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date());
  }

  static byte[] bytes(InputStream in, int max) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[8192];
    int l;
    while ((l = in.read(buf)) != -1) {
      if (out.size() + l > max) throw new IOException("内容超过限制");
      out.write(buf, 0, l);
    }
    return out.toByteArray();
  }

  static String read(InputStream in, int max) throws IOException {
    return new String(bytes(in, max), StandardCharsets.UTF_8);
  }

  static byte[] utf(String x) {
    return x.getBytes(StandardCharsets.UTF_8);
  }

  static void require(boolean x, String m) {
    if (!x) throw new IllegalArgumentException(m);
  }

  static void privateFile(Path p) {
    try {
      Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-------"));
    } catch (Exception ignored) {
    }
  }

  static void init() throws Exception {
    Files.createDirectories(ROOT);
    lockChannel =
        java.nio.channels.FileChannel.open(
            ROOT.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    dataLock = lockChannel.tryLock();
    require(dataLock != null, "数据目录已被另一个实例使用");
    Files.createDirectories(ROOT.resolve("drivers"));
    Path k = ROOT.resolve("local.key");
    if (!Files.exists(k)) {
      byte[] v = new byte[16];
      new SecureRandom().nextBytes(v);
      Files.write(k, v, StandardOpenOption.CREATE_NEW);
      privateFile(k);
    }
    key = Files.readAllBytes(k);
    require(key.length == 16, "密钥无效");
    Path f = ROOT.resolve("state.json");
    state =
        Files.exists(f)
            ? parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8))
            : new JsonObject();
    for (String a :
        new String[] {"drivers", "sources", "repos", "cases", "runs", "apis", "batches", "presets"})
      if (!state.has(a)) state.add(a, new JsonArray());
    if (!state.has("version")) {
      if (Files.exists(f)) {
        Path copy = ROOT.resolve("state-v01-" + System.currentTimeMillis() + ".bak");
        Files.copy(f, copy);
        privateFile(copy);
        for (String a : new String[] {"cases", "runs", "apis", "batches", "presets"})
          state.add(a, new JsonArray());
        state.addProperty("backup", copy.getFileName().toString());
      }
      state.addProperty("version", "0.2.1");
      save();
    }
    if ("0.2.0".equals(s(state, "version"))) {
      Path copy = ROOT.resolve("state-v020-" + System.currentTimeMillis() + ".bak");
      Files.copy(f, copy);
      privateFile(copy);
      state.addProperty("version", "0.2.1");
      save();
    }
    Tasks.restore();
  }

  static void save() throws IOException {
    Path f = ROOT.resolve("state.tmp");
    Files.write(f, utf(G.toJson(state)));
    privateFile(f);
    try {
      Files.move(
          f,
          ROOT.resolve("state.json"),
          StandardCopyOption.REPLACE_EXISTING,
          StandardCopyOption.ATOMIC_MOVE);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(f, ROOT.resolve("state.json"), StandardCopyOption.REPLACE_EXISTING);
    }
  }

  static String crypt(String value, boolean enc) throws Exception {
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    byte[] iv = new byte[12];
    if (enc) {
      new SecureRandom().nextBytes(iv);
      c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
      byte[] out = c.doFinal(utf(value));
      ByteArrayOutputStream z = new ByteArrayOutputStream();
      z.write(iv);
      z.write(out);
      return Base64.getEncoder().encodeToString(z.toByteArray());
    }
    byte[] x = Base64.getDecoder().decode(value);
    c.init(
        Cipher.DECRYPT_MODE,
        new SecretKeySpec(key, "AES"),
        new GCMParameterSpec(128, Arrays.copyOf(x, 12)));
    return new String(c.doFinal(Arrays.copyOfRange(x, 12, x.length)), StandardCharsets.UTF_8);
  }

  static JsonObject get(String type, String id) {
    for (JsonElement e : arr(state, type))
      if (s(e.getAsJsonObject(), "id").equals(id)) return e.getAsJsonObject();
    throw new IllegalArgumentException("记录不存在: " + type);
  }

  static void upsert(String type, JsonObject o) throws IOException {
    if (s(o, "id").isEmpty()) o.addProperty("id", id());
    JsonArray a = arr(state, type);
    for (int i = 0; i < a.size(); i++)
      if (s(a.get(i).getAsJsonObject(), "id").equals(s(o, "id"))) {
        a.set(i, o);
        save();
        return;
      }
    a.add(o);
    save();
  }

  static JsonObject publicState() {
    JsonObject o = new JsonObject();
    for (Map.Entry<String, JsonElement> entry : state.entrySet())
      if (!entry.getKey().equals("runs")) o.add(entry.getKey(), entry.getValue().deepCopy());
    JsonArray summaries = new JsonArray();
    for (JsonElement x : arr(state, "runs")) summaries.add(Engine.summary(x.getAsJsonObject()));
    o.add("runs", summaries);
    for (JsonElement e : arr(o, "sources")) {
      e.getAsJsonObject().remove("password");
      e.getAsJsonObject().remove("encrypted");
    }
    return o;
  }

  static void delete(String t, String id) throws IOException {
    if (t.equals("drivers"))
      for (JsonElement el : arr(state, "sources"))
        require(!s(el.getAsJsonObject(), "driver").equals(id), "驱动仍被数据源引用");
    if (t.equals("sources"))
      for (JsonElement el : arr(state, "cases"))
        require(
            !s(el.getAsJsonObject(), "source").equals(id)
                && !s(el.getAsJsonObject(), "target").equals(id),
            "数据源仍被 SQL 用例引用，请先调整用例");
    if (t.equals("sources"))
      for (JsonElement el : arr(state, "repos"))
        require(
            !s(el.getAsJsonObject(), "source").equals(id)
                && !s(el.getAsJsonObject(), "target").equals(id),
            "数据源仍被微服务引用");
    require(
        Arrays.asList("drivers", "sources", "repos", "cases", "runs", "apis", "presets")
            .contains(t),
        "无效类型");
    JsonArray a = arr(state, t);
    for (int i = a.size() - 1; i >= 0; i--)
      if (s(a.get(i).getAsJsonObject(), "id").equals(id)) a.remove(i);
    save();
  }

  static final Map<String, java.sql.Driver> DRIVERS = new ConcurrentHashMap<>();

  static Connection connect(String sid) throws Exception {
    JsonObject x, d;
    synchronized (LOCK) {
      x = get("sources", sid);
      d = get("drivers", s(x, "driver"));
    }
    String did = s(d, "id");
    java.sql.Driver drv = DRIVERS.get(did);
    if (drv == null) {
      URLClassLoader cl =
          new URLClassLoader(
              new URL[] {ROOT.resolve("drivers").resolve(s(d, "file")).toUri().toURL()},
              App.class.getClassLoader());
      Class<?> cls = Class.forName(s(d, "class"), true, cl);
      drv = (java.sql.Driver) cls.newInstance();
      DRIVERS.put(did, drv);
    }
    Properties p = new Properties();
    p.setProperty("user", s(x, "user"));
    p.setProperty("password", s(x, "encrypted").isEmpty() ? "" : crypt(s(x, "encrypted"), false));
    Connection c = drv.connect(s(x, "url"), p);
    require(c != null, "驱动不接受 JDBC URL");
    return c;
  }

  static JsonObject upload(HttpExchange ex) throws Exception {
    String name = ex.getRequestHeaders().getFirst("X-Driver-Name"),
        clazz = ex.getRequestHeaders().getFirst("X-Driver-Class");
    if ("uri".equals(ex.getRequestHeaders().getFirst("X-Name-Encoding")) && name != null)
      name = URLDecoder.decode(name, "UTF-8");
    require(name != null && name.toLowerCase().endsWith(".jar"), "请选择 JAR");
    require("true".equals(ex.getRequestHeaders().getFirst("X-Trusted")), "请确认可信驱动");
    String uid = id();
    Path f = ROOT.resolve("drivers").resolve(uid + ".jar");
    Files.write(f, bytes(ex.getRequestBody(), 80 * 1024 * 1024));
    try (java.util.jar.JarFile jf = new java.util.jar.JarFile(f.toFile())) {
      if (clazz == null || clazz.trim().isEmpty()) {
        java.util.jar.JarEntry entry = jf.getJarEntry("META-INF/services/java.sql.Driver");
        if (entry != null) {
          for (String line : read(jf.getInputStream(entry), 4096).split("\\r?\\n"))
            if (!line.trim().isEmpty() && !line.trim().startsWith("#")) {
              clazz = line.trim();
              break;
            }
        }
      }
      require(clazz != null && !clazz.isEmpty(), "请输入 JDBC Driver 类名");
      require(jf.getJarEntry(clazz.replace('.', '/') + ".class") != null, "JAR 中未发现指定驱动类");
    } catch (Exception e) {
      Files.deleteIfExists(f);
      throw e;
    }
    JsonObject d = jo("id", uid, "name", name, "class", clazz, "file", uid + ".jar");
    upsert("drivers", d);
    return d;
  }

  static Git git(String path) throws Exception {
    return Git.open(new File(path));
  }

  static JsonArray discover(String path) throws Exception {
    require(!path.trim().isEmpty(), "请填写项目根目录");
    Path base = Paths.get(path).toRealPath();
    require(Files.isDirectory(base), "项目路径必须是目录");
    JsonArray a = new JsonArray();
    try (java.util.stream.Stream<Path> stream = Files.walk(base, 5)) {
      Iterator<Path> it = stream.iterator();
      while (it.hasNext() && a.size() < 100) {
        Path p = it.next();
        if (p.getFileName() != null && p.getFileName().toString().equals(".git")) {
          Path parent = p.getParent();
          a.add(jo("name", parent.getFileName().toString(), "path", parent.toString()));
        }
      }
    }
    return a;
  }

  static JsonArray commits(String path) throws Exception {
    JsonArray a = new JsonArray();
    try (Git g = git(path)) {
      ObjectId head = g.getRepository().resolve("HEAD");
      require(head != null, "仓库还没有提交");
      for (RevCommit c : g.log().setMaxCount(250).call())
        a.add(
            jo(
                "id",
                c.getName(),
                "message",
                c.getShortMessage(),
                "time",
                new java.util.Date(c.getCommitTime() * 1000L).toString(),
                "parent",
                c.getParentCount() >= 1 ? c.getParent(0).getName() : "",
                "parents",
                c.getParentCount()));
    }
    return a;
  }

  static Document xml(String x) throws Exception {
    DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
    f.setFeature("http://xml.org/sax/features/external-general-entities", false);
    f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
    f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
    f.setXIncludeAware(false);
    f.setExpandEntityReferences(false);
    DocumentBuilder d = f.newDocumentBuilder();
    d.setErrorHandler(new org.xml.sax.helpers.DefaultHandler());
    return d.parse(new ByteArrayInputStream(utf(x)));
  }

  static String serialize(Node node) throws Exception {
    Transformer t = TransformerFactory.newInstance().newTransformer();
    t.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
    StringWriter sw = new StringWriter();
    t.transform(new DOMSource(node), new StreamResult(sw));
    return sw.toString();
  }

  static void includes(Node root, String ns, Map<String, Element> fragments, int depth)
      throws Exception {
    require(depth < 15, "include 循环或嵌套过深");
    for (Node node = root.getFirstChild(); node != null; ) {
      Node next = node.getNextSibling();
      if (node instanceof Element && node.getNodeName().equals("include")) {
        Element e = (Element) node;
        String ref = e.getAttribute("refid");
        if (!ref.contains(".")) ref = ns + "." + ref;
        Element frag = fragments.get(ref);
        require(frag != null, "未找到 SQL 片段: " + ref);
        require(e.getElementsByTagName("property").getLength() == 0, "include property 需要人工处理");
        Node cp = root.getOwnerDocument().importNode(frag, true);
        includes(cp, ref.substring(0, ref.lastIndexOf('.')), fragments, depth + 1);
        while (cp.getFirstChild() != null) root.insertBefore(cp.getFirstChild(), node);
        root.removeChild(node);
      } else if (node instanceof Element) includes(node, ns, fragments, depth + 1);
      node = next;
    }
  }

  static Map<String, JsonObject> statements(
      Map<String, String> files, Map<String, Element> shared) {
    Map<String, JsonObject> out = new LinkedHashMap<>();
    Map<String, Element> fragments = new HashMap<>(shared);
    Map<String, Document> docs = new LinkedHashMap<>();
    for (Map.Entry<String, String> en : files.entrySet())
      if (en.getKey().endsWith(".xml") && en.getValue().contains("<mapper"))
        try {
          Document d = xml(en.getValue());
          if (!d.getDocumentElement().getTagName().equals("mapper")) continue;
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
              jo("path", en.getKey(), "name", "XML 解析失败", "script", "", "warning", e.getMessage()));
        }
    for (Map.Entry<String, Document> en : docs.entrySet()) {
      Element root = en.getValue().getDocumentElement();
      String ns = root.getAttribute("namespace");
      for (Node x = root.getFirstChild(); x != null; x = x.getNextSibling())
        if (x instanceof Element
            && Arrays.asList("select", "insert", "update", "delete").contains(x.getNodeName())) {
          Element e = (Element) x;
          String name = ns + "." + e.getAttribute("id"), db = e.getAttribute("databaseId");
          String ident = name + (db.isEmpty() ? "" : "@" + db);
          String raw = "", script = "", warning = "";
          try {
            raw = serialize(e);
            Element clone = (Element) e.cloneNode(true);
            includes(clone, ns, fragments, 0);
            StringBuilder z = new StringBuilder("<script>");
            for (Node ch = clone.getFirstChild(); ch != null; ch = ch.getNextSibling())
              z.append(serialize(ch));
            script = z.append("</script>").toString();
          } catch (Exception err) {
            warning = err.getMessage();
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
    for (Map.Entry<String, String> en : files.entrySet())
      if (en.getKey().endsWith(".java")
          && (en.getValue().contains("@Select")
              || en.getValue().contains("@Insert")
              || en.getValue().contains("@Update")
              || en.getValue().contains("@Delete"))) {
        try {
          com.github.javaparser.ast.CompilationUnit cu = StaticJavaParser.parse(en.getValue());
          for (MethodDeclaration m : cu.findAll(MethodDeclaration.class))
            for (AnnotationExpr a : m.getAnnotations()) {
              String t = a.getName().getIdentifier().toUpperCase(Locale.ROOT);
              if (!Arrays.asList("SELECT", "INSERT", "UPDATE", "DELETE").contains(t)) continue;
              List<StringLiteralExpr> v = a.findAll(StringLiteralExpr.class);
              StringBuilder sql = new StringBuilder();
              for (StringLiteralExpr st : v) sql.append(st.asString()).append(" ");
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
    return out;
  }

  // One reverse call index per snapshot. Never reparse a repository for every SQL statement.
  static final class CallIndex {
    final Map<String, Set<String>> callers = new HashMap<>();
    final Map<String, JsonArray> endpoints = new HashMap<>();

    void index(String source) {
      com.github.javaparser.ast.CompilationUnit cu = StaticJavaParser.parse(source);
      for (MethodDeclaration m : cu.findAll(MethodDeclaration.class))
        for (MethodCallExpr call : m.findAll(MethodCallExpr.class))
          callers
              .computeIfAbsent(call.getNameAsString(), k -> new LinkedHashSet<>())
              .add(m.getNameAsString());
      if (!source.contains("Mapping")) return;
      for (ClassOrInterfaceDeclaration cl : cu.findAll(ClassOrInterfaceDeclaration.class)) {
        String base = "";
        for (AnnotationExpr an : cl.getAnnotations())
          if (an.getName().getIdentifier().equals("RequestMapping")) {
            List<StringLiteralExpr> l = an.findAll(StringLiteralExpr.class);
            if (!l.isEmpty()) base = l.get(0).asString();
          }
        for (MethodDeclaration m : cl.getMethods())
          for (AnnotationExpr an : m.getAnnotations()) {
            String t = an.getName().getIdentifier();
            if (!t.endsWith("Mapping")) continue;
            List<StringLiteralExpr> l = an.findAll(StringLiteralExpr.class);
            String path = base + (l.isEmpty() ? "" : l.get(0).asString());
            JsonObject params = new JsonObject();
            m.getParameters().forEach(p -> params.addProperty(p.getNameAsString(), ""));
            endpoints
                .computeIfAbsent(m.getNameAsString(), k -> new JsonArray())
                .add(
                    jo(
                        "method",
                        t.equals("RequestMapping")
                            ? "GET"
                            : t.replace("Mapping", "").toUpperCase(Locale.ROOT),
                        "path",
                        path,
                        "controller",
                        cl.getNameAsString() + "." + m.getNameAsString(),
                        "params",
                        params,
                        "confidence",
                        "候选：静态方法名追踪，需人工确认"));
          }
      }
    }

    JsonArray candidates(String method) {
      JsonArray a = new JsonArray();
      String simple =
          method.contains("#")
              ? method.substring(method.lastIndexOf('#') + 1).split("\\(")[0]
              : method.substring(method.lastIndexOf('.') + 1);
      Set<String> names = new HashSet<>();
      names.add(simple); // bounded static name propagation

      for (int hop = 0; hop < 3; hop++) {
        Set<String> next = new TreeSet<>();
        for (String name : names) next.addAll(callers.getOrDefault(name, Collections.emptySet()));
        if (!names.addAll(next)) break;
      }
      for (String name : names) if (endpoints.containsKey(name)) a.addAll(endpoints.get(name));
      return a;
    }
  }

  static JsonObject analyze(
      JsonObject req,
      Map<String, String> a,
      Map<String, String> z,
      Map<String, Element> fa,
      Map<String, Element> fz,
      CallIndex javaFiles)
      throws Exception {
    String path = s(req, "path"), before = s(req, "before"), after = s(req, "after");
    Map<String, JsonObject> old = statements(a, fa), newer = statements(z, fz);
    Set<String> ids = new TreeSet<>(old.keySet());
    ids.addAll(newer.keySet());
    JsonArray result = new JsonArray(), changes = new JsonArray();
    Set<String> paths = new TreeSet<>(a.keySet());
    paths.addAll(z.keySet());
    for (String p : paths)
      if (!Objects.equals(a.get(p), z.get(p))) {
        changes.add(
            jo("path", p, "status", a.containsKey(p) ? z.containsKey(p) ? "修改" : "删除" : "新增"));
        String src = (z.containsKey(p) ? z.get(p) : "") + "\n" + (a.containsKey(p) ? a.get(p) : "");
        if (p.endsWith(".sql"))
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
        if (p.endsWith(".java")
            && (src.contains("QueryWrapper")
                || src.contains("UpdateWrapper")
                || src.contains("SelectProvider")
                || src.contains("LambdaQueryWrapper")))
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
    for (String i : ids) {
      JsonObject o = old.getOrDefault(i, new JsonObject()),
          v = newer.getOrDefault(i, new JsonObject());
      if (o.equals(v)) continue;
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
      if (s(c, "oldScript").isEmpty() || s(c, "newScript").isEmpty())
        c.addProperty("status", "待人工处理");
      result.add(c);
    }
    return jo("cases", result, "changes", changes);
  }

  static Object value(JsonElement e) {
    if (e == null || e.isJsonNull()) return null;
    if (e.isJsonObject()) {
      JsonObject typed = e.getAsJsonObject();
      if (typed.has("$type") && typed.has("value")) {
        String t = s(typed, "$type"), v = s(typed, "value");
        if (t.equals("date")) return java.sql.Date.valueOf(v);
        if (t.equals("timestamp")) return java.sql.Timestamp.valueOf(v);
        if (t.equals("bytes")) return Base64.getDecoder().decode(v);
        if (t.equals("decimal")) return new BigDecimal(v);
        if (t.equals("long")) return Long.valueOf(v);
      }
      Map<String, Object> m = new LinkedHashMap<>();
      for (Map.Entry<String, JsonElement> x : e.getAsJsonObject().entrySet())
        m.put(x.getKey(), value(x.getValue()));
      return m;
    }
    if (e.isJsonArray()) {
      List<Object> l = new ArrayList<>();
      for (JsonElement x : e.getAsJsonArray()) l.add(value(x));
      return l;
    }
    JsonPrimitive p = e.getAsJsonPrimitive();
    return p.isBoolean() ? p.getAsBoolean() : p.isNumber() ? p.getAsBigDecimal() : p.getAsString();
  }

  static class Bound {
    String sql;
    List<Object> values = new ArrayList<>();
    List<String> names = new ArrayList<>();
    Set<String> missing = new LinkedHashSet<>();
    List<Integer> types = new ArrayList<>();

    JsonObject json() {
      return jo("sql", sql, "values", values, "names", names, "jdbcTypes", types);
    }
  }

  static Bound render(String script, JsonObject params) {
    require(!script.trim().isEmpty(), "缺少 SQL");
    require(!script.contains("${"), "原样替换 ${} 需要先人工展开为可信 SQL");
    Bound b = new Bound();
    if (!script.contains("#{") && !script.trim().startsWith("<script>")) {
      b.sql = script.trim();
      if (b.sql.contains("?")
          && arr(params, "_args").size() == 0
          && b.sql.replaceAll("'(?:''|[^'])*'", "").contains("?")) b.missing.add("_args");
      for (JsonElement e : arr(params, "_args")) b.values.add(value(e));
      return b;
    }
    Configuration c = new Configuration();
    Map map = (Map) value(params);
    BoundSql bs = new XMLLanguageDriver().createSqlSource(c, script, Map.class).getBoundSql(map);
    b.sql = bs.getSql().trim();
    MetaObject m = c.newMetaObject(map);
    for (ParameterMapping p : bs.getParameterMappings()) {
      String name = p.getProperty();
      if (!bs.hasAdditionalParameter(name) && !Engine.has(params, name)) b.missing.add(name);
      b.names.add(name);
      b.types.add(p.getJdbcType() == null ? Types.VARCHAR : p.getJdbcType().TYPE_CODE);
      b.values.add(
          bs.hasAdditionalParameter(name) ? bs.getAdditionalParameter(name) : m.getValue(name));
    }
    return b;
  }

  static String kind(String sql) {
    String q = sql.trim().replaceFirst("(?is)^(?:/\\*.*?\\*/\\s*|--[^\\n]*\\n\\s*)+", "");
    require(!q.contains(";"), "禁止多语句或分号，请手动整理");
    Matcher m = Pattern.compile("(?i)^(SELECT|INSERT|UPDATE|DELETE)\\b").matcher(q);
    require(m.find(), "仅允许单条 SELECT / INSERT / UPDATE / DELETE（CTE 等需人工处理）");
    String k = m.group(1).toUpperCase(Locale.ROOT);
    if (k.equals("SELECT"))
      require(
          !Pattern.compile("(?i)\\bFOR\\s+UPDATE\\b|\\bINTO\\b").matcher(q).find(),
          "不允许带锁或写入的 SELECT");
    return k;
  }

  static PreparedStatement prepare(Connection c, Bound b) throws Exception {
    PreparedStatement p = c.prepareStatement(b.sql);
    p.setQueryTimeout(Engine.limit.get() == null ? 30 : 8);
    for (int i = 0; i < b.values.size(); i++) {
      Object v = b.values.get(i);
      if (v == null) p.setNull(i + 1, i < b.types.size() ? b.types.get(i) : Types.VARCHAR);
      else p.setObject(i + 1, v);
    }
    return p;
  }

  static JsonObject query(Connection c, Bound b) throws Exception {
    long start = System.nanoTime();
    try (PreparedStatement p = prepare(c, b)) {
      p.setMaxRows((Engine.limit.get() == null ? LIMIT : Engine.limit.get()) + 1);
      try (ResultSet r = p.executeQuery()) {
        ResultSetMetaData md = r.getMetaData();
        JsonArray cols = new JsonArray(), rows = new JsonArray();
        for (int i = 1; i <= md.getColumnCount(); i++)
          cols.add(
              jo(
                  "name",
                  md.getColumnLabel(i),
                  "type",
                  md.getColumnTypeName(i),
                  "jdbcType",
                  md.getColumnType(i)));
        boolean truncated = false;
        while (r.next()) {
          if (rows.size() >= (Engine.limit.get() == null ? LIMIT : Engine.limit.get())) {
            truncated = true;
            break;
          }
          JsonArray row = new JsonArray();
          for (int i = 1; i <= md.getColumnCount(); i++) {
            Object o = r.getObject(i);
            if (o == null) row.add(JsonNull.INSTANCE);
            else if (o instanceof Number) row.add((Number) o);
            else if (o instanceof Boolean) row.add((Boolean) o);
            else if (o instanceof byte[]) {
              byte[] raw = (byte[]) o;
              if (raw.length > 4096) truncated = true;
              row.add(
                  Base64.getEncoder()
                      .encodeToString(Arrays.copyOf(raw, Math.min(4096, raw.length))));
            } else if (o instanceof Clob) {
              long len = ((Clob) o).length();
              if (len > 4096) truncated = true;
              row.add(((Clob) o).getSubString(1, (int) Math.min(len, 4096)));
            } else {
              String v = r.getString(i);
              if (v != null && v.length() > 4096) truncated = true;
              row.add(v != null && v.length() > 4096 ? v.substring(0, 4096) + "…" : v);
            }
          }
          rows.add(row);
        }
        return jo(
            "columns",
            cols,
            "rows",
            rows,
            "count",
            rows.size(),
            "truncated",
            truncated,
            "ms",
            (System.nanoTime() - start) / 1000000);
      }
    }
  }

  static String norm(JsonElement e) {
    if (e.isJsonNull()) return "N";
    if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber())
      return "D" + new BigDecimal(e.getAsString()).stripTrailingZeros().toPlainString();
    if (e.isJsonArray()) {
      List<String> x = new ArrayList<>();
      for (JsonElement v : e.getAsJsonArray()) x.add(norm(v));
      return G.toJson(x);
    }
    return "S" + e.toString();
  }

  static List<String> rows(JsonObject q, boolean ordered, boolean normalized) {
    List<String> x = new ArrayList<>();
    for (JsonElement e : arr(q, "rows")) x.add(normalized ? norm(e) : e.toString());
    if (!ordered) Collections.sort(x);
    return x;
  }

  static int category(int t) {
    switch (t) {
      case Types.INTEGER:
      case Types.BIGINT:
      case Types.DECIMAL:
      case Types.NUMERIC:
      case Types.SMALLINT:
      case Types.FLOAT:
      case Types.DOUBLE:
      case Types.REAL:
      case Types.TINYINT:
        return 1;
      case Types.VARCHAR:
      case Types.CHAR:
      case Types.NVARCHAR:
      case Types.NCHAR:
      case Types.LONGVARCHAR:
        return 2;
      default:
        return t + 100;
    }
  }

  static JsonObject compare(JsonObject a, JsonObject z, boolean ordered) {
    JsonArray ac = arr(a, "columns"), zc = arr(z, "columns");
    boolean structure = ac.size() == zc.size(), rawStructure = ac.equals(zc);
    if (structure)
      for (int i = 0; i < ac.size(); i++) {
        JsonObject x = ac.get(i).getAsJsonObject(), y = zc.get(i).getAsJsonObject();
        if (!s(x, "name").equalsIgnoreCase(s(y, "name"))
            || category(n(x, "jdbcType", 0)) != category(n(y, "jdbcType", 0))) structure = false;
      }
    boolean same = rows(a, ordered, true).equals(rows(z, ordered, true));
    boolean raw = rows(a, true, false).equals(rows(z, true, false));
    boolean trunc = b(a, "truncated") || b(z, "truncated");
    return jo(
        "structureEqual",
        structure,
        "rawStructureEqual",
        rawStructure,
        "rowsEqual",
        same,
        "rawRowsEqual",
        raw,
        "countEqual",
        n(a, "count", 0) == n(z, "count", 0),
        "truncated",
        trunc,
        "status",
        !structure
            ? "结构差异"
            : !same ? "数据差异" : trunc ? "部分验证" : n(a, "count", 0) == 0 ? "空结果待确认" : "测试通过");
  }

  static Bound manual(String sql, JsonObject params) {
    return render(sql, params);
  }

  static Bound verifyBound(Bound x) {
    String q = x.sql.trim();
    Matcher ins =
        Pattern.compile(
                "(?is)^INSERT\\s+INTO\\s+([\\w.$@]+)\\s*\\(([^)]+)\\)\\s*VALUES\\s*\\(([^)]+)\\)\\s*$")
            .matcher(q);
    if (ins.matches()) {
      String[] cols = ins.group(2).split(","), vals = ins.group(3).split(",");
      if (cols.length != vals.length || cols.length != x.values.size()) return null;
      Bound b = new Bound();
      List<String> cond = new ArrayList<>();
      for (int i = 0; i < cols.length; i++) {
        String col = cols[i].trim();
        if (!col.matches("[\\w.$]+") || !vals[i].trim().equals("?")) return null;
        Object v = x.values.get(i);
        cond.add(col + (v == null ? " IS NULL" : " = ?"));
        if (v != null) b.values.add(v);
      }
      b.sql = "SELECT * FROM " + ins.group(1) + " WHERE " + String.join(" AND ", cond);
      return b;
    }
    Matcher m = Pattern.compile("(?is)^DELETE\\s+FROM\\s+([\\w.$@]+)\\s+WHERE\\s+(.+)$").matcher(q);
    if (m.matches()) {
      Bound b = new Bound();
      b.sql = "SELECT * FROM " + m.group(1) + " WHERE " + m.group(2);
      b.values.addAll(x.values);
      return b;
    }
    m = Pattern.compile("(?is)^UPDATE\\s+([\\w.$@]+)\\s+SET\\s+(.+?)\\s+WHERE\\s+(.+)$").matcher(q);
    if (m.matches() && !m.group(2).contains("'") && !m.group(3).contains("'")) {
      Bound b = new Bound();
      b.sql = "SELECT * FROM " + m.group(1) + " WHERE " + m.group(3);
      int count = (int) m.group(2).chars().filter(c -> c == '?').count();
      if (count > x.values.size()) return null;
      b.values.addAll(x.values.subList(count, x.values.size()));
      return b;
    }
    return null;
  }

  static boolean updateVerified(Bound x, JsonObject pre, JsonObject post, int affected) {
    if (pre == null
        || post == null
        || b(pre, "truncated")
        || b(post, "truncated")
        || n(pre, "count", -1) != affected
        || n(post, "count", -1) != affected) return false;
    Matcher m =
        Pattern.compile("(?is)^UPDATE\\s+[\\w.$@]+\\s+SET\\s+(.+?)\\s+WHERE\\s+(.+)$")
            .matcher(x.sql.trim());
    if (!m.matches()) return false;
    String[] assignments = m.group(1).split(",");
    if (assignments.length > x.values.size()) return false;
    JsonArray cols = arr(post, "columns");
    boolean changed = false;
    for (int k = 0; k < assignments.length; k++) {
      Matcher a = Pattern.compile("(?i)^\\s*([\\w$]+)\\s*=\\s*\\?\\s*$").matcher(assignments[k]);
      if (!a.matches()
          || Pattern.compile("(?i)\\b" + Pattern.quote(a.group(1)) + "\\b")
              .matcher(m.group(2))
              .find()) return false;
      int ix = -1;
      for (int i = 0; i < cols.size(); i++)
        if (s(cols.get(i).getAsJsonObject(), "name").equalsIgnoreCase(a.group(1))) ix = i;
      if (ix < 0) return false;
      String expected = norm(G.toJsonTree(x.values.get(k)));
      for (JsonElement row : arr(post, "rows"))
        if (!norm(row.getAsJsonArray().get(ix)).equals(expected)) return false;
      for (JsonElement row : arr(pre, "rows"))
        if (!norm(row.getAsJsonArray().get(ix)).equals(expected)) changed = true;
    }
    return changed;
  }

  static JsonObject doRun(JsonObject req) throws Exception {
    JsonObject c = req;
    JsonObject params = obj(c, "params");
    Bound old = render(s(c, "oldScript"), params), ne = render(s(c, "newScript"), params);
    String k = kind(old.sql), kk = kind(ne.sql);
    require(k.equals(kk), "两端 SQL 操作类型不同");
    Engine.required(old, ne);
    boolean write = !k.equals("SELECT");
    require(!write || b(req, "confirmWrite"), "写入必须确认");
    boolean commit = b(req, "commit");
    JsonObject result =
        jo(
            "id",
            id(),
            "caseId",
            s(c, "id"),
            "name",
            s(c, "name"),
            "time",
            now(),
            "old",
            old.json(),
            "new",
            ne.json(),
            "mode",
            !write ? "查询" : commit ? "真实写入" : "回滚",
            "status",
            "测试失败");
    require(!s(c, "source").equals(s(c, "target")), "两个数据源必须不同");
    if (write) {
      JsonObject sa, sz;
      synchronized (LOCK) {
        sa = get("sources", s(c, "source"));
        sz = get("sources", s(c, "target"));
      }
      require(
          !(s(sa, "url").equals(s(sz, "url")) && s(sa, "user").equals(s(sz, "user"))),
          "禁止对同一 JDBC URL 和用户执行双端写入");
    }
    Connection a = null, z = null;
    boolean ca = false, cz = false;
    try {
      a = connect(s(c, "source"));
      z = connect(s(c, "target"));
      a.setAutoCommit(false);
      z.setAutoCommit(false);
      if (!write) {
        a.setReadOnly(true);
        z.setReadOnly(true);
        result.addProperty("side", "Oracle");
        JsonObject x = query(a, old);
        result.add("oracle", x);
        result.addProperty("side", "GaussDB");
        JsonObject y = query(z, ne);
        result.add("gauss", y);
        result.remove("side");
        JsonObject d =
            compare(
                x,
                y,
                Pattern.compile("(?i)\\bORDER\\s+BY\\b").matcher(old.sql).find()
                    && Pattern.compile("(?i)\\bORDER\\s+BY\\b").matcher(ne.sql).find());
        result.add("comparison", d);
        result.addProperty("status", s(d, "status"));
      } else {
        Bound
            va = s(c, "oldVerify").isEmpty() ? verifyBound(old) : manual(s(c, "oldVerify"), params),
            vz = s(c, "newVerify").isEmpty() ? verifyBound(ne) : manual(s(c, "newVerify"), params);
        if (va != null) Engine.required(va);
        if (vz != null) Engine.required(vz);
        if (va != null) require(kind(va.sql).equals("SELECT"), "验证语句必须为 SELECT");
        if (vz != null) require(kind(vz.sql).equals("SELECT"), "验证语句必须为 SELECT");
        JsonObject preA = va == null ? null : query(a, va), preZ = vz == null ? null : query(z, vz);
        result.add("beforeOracle", G.toJsonTree(preA));
        result.add("beforeGauss", G.toJsonTree(preZ));
        boolean risk =
            (!s(c, "oldVerify").isEmpty()
                || !s(c, "newVerify").isEmpty()
                || va == null
                || vz == null
                || b(preA, "truncated")
                || b(preZ, "truncated")
                || n(preA, "count", 0) > 100
                || n(preZ, "count", 0) > 100
                || ((k.equals("UPDATE") || k.equals("DELETE"))
                    && (!old.sql.toUpperCase().contains("WHERE")
                        || !ne.sql.toUpperCase().contains("WHERE"))));
        require(!risk || b(req, "confirmRisk"), "高风险或无法估算影响范围：需二次确认");
        int x, y;
        try (PreparedStatement p = prepare(a, old)) {
          x = p.executeUpdate();
        }
        result.addProperty("oracleAffected", x);
        try (PreparedStatement p = prepare(z, ne)) {
          y = p.executeUpdate();
        }
        result.addProperty("gaussAffected", y);
        JsonObject postA = va == null ? null : query(a, va),
            postZ = vz == null ? null : query(z, vz);
        result.add("afterOracle", G.toJsonTree(postA));
        result.add("afterGauss", G.toJsonTree(postZ));
        String status = "待人工确认";
        if (x != y) status = "影响行数差异";
        else if (x == 0) status = "零影响待确认";
        else if (k.equals("DELETE")
            && preA != null
            && preZ != null
            && postA != null
            && postZ != null
            && n(postA, "count", -1) == 0
            && n(postZ, "count", -1) == 0
            && n(preA, "count", -1) == x
            && n(preZ, "count", -1) == y) status = "测试通过";
        else if (k.equals("UPDATE")
            && s(c, "oldVerify").isEmpty()
            && s(c, "newVerify").isEmpty()
            && updateVerified(old, preA, postA, x)
            && updateVerified(ne, preZ, postZ, y)) status = "测试通过";
        else if (k.equals("INSERT")
            && s(c, "oldVerify").isEmpty()
            && s(c, "newVerify").isEmpty()
            && preA != null
            && preZ != null
            && postA != null
            && postZ != null
            && !b(preA, "truncated")
            && !b(preZ, "truncated")
            && !b(postA, "truncated")
            && !b(postZ, "truncated")
            && n(postA, "count", 0) - n(preA, "count", 0) == x
            && n(postZ, "count", 0) - n(preZ, "count", 0) == y) status = "测试通过";
        else if (postA != null && postZ != null) {
          JsonObject d = compare(postA, postZ, false);
          result.add("comparison", d);
          status = "数据差异".equals(s(d, "status")) ? "数据差异" : "执行成功，需确认预期值";
        }
        result.addProperty("status", status);
        if (commit && (x != y || x == 0)) {
          result.addProperty("mode", "影响行数不一致或为零，已请求回滚");
          result.addProperty("status", status + " · 已回滚");
        } else if (commit) {
          result.addProperty("commitStarted", true);
          a.commit();
          ca = true;
          z.commit();
          cz = true;
        }
      }
    } catch (Exception e) {
      result.addProperty("error", e.getClass().getSimpleName() + ": " + e.getMessage());
      result.addProperty(
          "status", ca && !cz ? "单边提交警告" : b(result, "commitStarted") ? "提交状态待确认" : "测试失败");
    } finally {
      if (a != null) {
        try {
          if (!ca) a.rollback();
        } catch (Exception e) {
          result.addProperty("oracleRollbackError", e.toString());
        }
        try {
          a.close();
        } catch (Exception ignored) {
        }
      }
      if (z != null) {
        try {
          if (!cz) z.rollback();
        } catch (Exception e) {
          result.addProperty("gaussRollbackError", e.toString());
        }
        try {
          z.close();
        } catch (Exception ignored) {
        }
      }
      if (result.has("oracleRollbackError") || result.has("gaussRollbackError")) {
        if (!ca && !cz) result.addProperty("status", "回滚状态待确认");
        result.addProperty("error", s(result, "error") + " 回滚异常，请核查两库");
      }
      result.addProperty("oracleCommitted", ca);
      result.addProperty("gaussCommitted", cz);
    }
    return result;
  }

  static Set<String> params(String text) {
    Set<String> a = new LinkedHashSet<>();
    Matcher m = Pattern.compile("#\\{\\s*([\\w.]+)").matcher(text);
    while (m.find()) a.add(m.group(1));
    m = Pattern.compile("(?i)test=\"([^\"]+)\"").matcher(text);
    while (m.find()) {
      Matcher t =
          Pattern.compile("\\b([a-zA-Z_]\\w*(?:\\.\\w+)*)\\s*(?:!=|==|>=|<=|>|<)")
              .matcher(m.group(1));
      while (t.find()) a.add(t.group(1));
    }
    return a;
  }

  static void put(JsonObject o, String name, JsonElement v) {
    String[] a = name.split("\\.");
    for (int i = 0; i < a.length - 1; i++) {
      if (!o.has(a[i]) || !o.get(a[i]).isJsonObject()) o.add(a[i], new JsonObject());
      o = o.getAsJsonObject(a[i]);
    }
    o.add(a[a.length - 1], v);
  }

  static JsonObject infer(JsonObject c) throws Exception {
    JsonObject result = new JsonObject();
    for (String side : new String[] {"source", "target"}) {
      String script = s(c, side.equals("source") ? "oldScript" : "newScript");
      Set<String> tables = new LinkedHashSet<>();
      Matcher m =
          Pattern.compile("(?i)\\b(?:FROM|JOIN|UPDATE|INTO)\\s+([a-zA-Z_][\\w.$]*(?:@[\\w.$]+)?)")
              .matcher(script);
      while (m.find()) tables.add(m.group(1));
      JsonArray matched = new JsonArray(), errors = new JsonArray();
      JsonArray sources;
      synchronized (LOCK) {
        sources = arr(state, "sources").deepCopy();
      }
      for (JsonElement el : sources) {
        JsonObject ds = el.getAsJsonObject();
        String role = s(ds, "role");
        if (!role.isEmpty() && !role.equals(side)) continue;
        if (tables.isEmpty()) continue;
        try (Connection conn = connect(s(ds, "id"))) {
          boolean ok = true;
          for (String table : tables) {
            if (table.contains("@")) {
              ok = false;
              break;
            }
            String[] parts = table.split("\\.");
            String name = parts[parts.length - 1],
                schema = parts.length > 1 ? parts[parts.length - 2] : null;
            boolean found = false;
            for (String variant :
                new String[] {name, name.toUpperCase(Locale.ROOT), name.toLowerCase(Locale.ROOT)}) {
              try (ResultSet rs =
                  conn.getMetaData()
                      .getTables(
                          null, schema, variant, new String[] {"TABLE", "VIEW", "SYNONYM"})) {
                while (rs.next()) {
                  if (name.equalsIgnoreCase(rs.getString("TABLE_NAME"))
                      && (schema == null
                          || schema.equalsIgnoreCase(rs.getString("TABLE_SCHEM")))) {
                    found = true;
                    break;
                  }
                }
              }
            }
            if (!found) {
              ok = false;
              break;
            }
          }
          if (ok) matched.add(jo("id", s(ds, "id"), "name", s(ds, "name")));
        } catch (Exception e) {
          errors.add(jo("name", s(ds, "name"), "error", e.getClass().getSimpleName()));
        }
      }
      result.add(side, jo("tables", tables, "matches", matched, "errors", errors));
    }
    return result;
  }

  static JsonObject http(String base, JsonObject c) throws Exception {
    URL url = new URL(base.replaceAll("/+$", "") + "/" + s(c, "path").replaceFirst("^/+", ""));
    require(Arrays.asList("http", "https").contains(url.getProtocol()), "仅允许 HTTP(S)");
    HttpURLConnection con = (HttpURLConnection) url.openConnection();
    con.setConnectTimeout(10000);
    con.setReadTimeout(30000);
    con.setInstanceFollowRedirects(false);
    String method = s(c, "method").toUpperCase(Locale.ROOT);
    require(
        Arrays.asList("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS").contains(method),
        "HTTP 方法不支持");
    con.setRequestMethod(method);
    for (Map.Entry<String, JsonElement> h : obj(c, "headers").entrySet())
      con.setRequestProperty(h.getKey(), h.getValue().getAsString());
    String body = s(c, "body");
    if (!body.isEmpty() && !method.equals("GET") && !method.equals("HEAD")) {
      con.setDoOutput(true);
      try (OutputStream out = con.getOutputStream()) {
        out.write(utf(body));
      }
    }
    long t = System.nanoTime();
    try {
      int code = con.getResponseCode();
      InputStream in = code >= 400 ? con.getErrorStream() : con.getInputStream();
      String result = in == null ? "" : read(in, 1024 * 1024);
      return jo(
          "code", code, "body", result, "ms", (System.nanoTime() - t) / 1000000, "time", now());
    } finally {
      con.disconnect();
    }
  }

  static JsonObject apiRun(JsonObject req) throws Exception {
    require(b(req, "confirm"), "请确认 HTTP 请求可能产生业务写入");
    JsonObject c;
    synchronized (LOCK) {
      c = get("apis", s(req, "id")).deepCopy();
    }
    JsonObject before = c.deepCopy();
    String only = s(req, "side");
    for (String side : new String[] {"oracle", "gauss"})
      if (only.isEmpty() || only.equals(side))
        require(!s(c, side + "Base").trim().isEmpty(), "请先保存 " + side + " 服务地址");
    JsonObject run =
        jo(
            "id",
            id(),
            "caseId",
            s(c, "id"),
            "name",
            s(c, "method") + " " + s(c, "path"),
            "time",
            now(),
            "type",
            "HTTP");
    for (String side : new String[] {"oracle", "gauss"}) {
      String base = s(c, side + "Base");
      if (base.isEmpty() || (!s(req, "side").isEmpty() && !s(req, "side").equals(side))) continue;
      try {
        JsonObject x = http(base, c);
        c.add(side + "Response", x);
        run.add(side, x);
      } catch (Exception e) {
        run.add(side, jo("error", e.toString()));
        c.remove(side + "Response");
      }
    }
    JsonObject a = obj(c, "oracleResponse"), z = obj(c, "gaussResponse");
    String status = "等待另一环境";
    if (a.has("code") && z.has("code")) {
      boolean eq = s(a, "code").equals(s(z, "code")) && s(a, "body").equals(s(z, "body"));
      try {
        JsonElement x = new JsonParser().parse(s(a, "body")),
            y = new JsonParser().parse(s(z, "body"));
        for (String k : s(c, "ignore").split(",")) {
          if (x.isJsonObject()) x.getAsJsonObject().remove(k.trim());
          if (y.isJsonObject()) y.getAsJsonObject().remove(k.trim());
        }
        eq = s(a, "code").equals(s(z, "code")) && x.equals(y);
      } catch (Exception ignored) {
      }
      status =
          eq ? (n(a, "code", 0) >= 200 && n(a, "code", 0) < 300 ? "响应一致" : "相同错误响应，待确认") : "响应差异";
      run.add("comparison", jo("oracleTime", s(a, "time"), "gaussTime", s(z, "time")));
    }
    if ((run.has("oracle") && obj(run, "oracle").has("error"))
        || (run.has("gauss") && obj(run, "gauss").has("error"))) status = "执行失败";
    run.addProperty("status", status);
    synchronized (LOCK) {
      for (JsonElement el : arr(state, "apis"))
        if (el.equals(before)) {
          upsert("apis", c);
          break;
        }
      Engine.persistRun(run);
    }
    return run;
  }

  static String esc(String x) {
    return x.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;");
  }

  static List<String[]> reportRows() {
    return Reports.rowsForExport();
  }

  static void zipEntry(ZipOutputStream z, String name, String content) throws IOException {
    z.putNextEntry(new ZipEntry(name));
    z.write(utf(content));
    z.closeEntry();
  }

  static byte[] xlsx() throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ZipOutputStream z = new ZipOutputStream(out)) {
      zipEntry(
          z,
          "[Content_Types].xml",
          "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default"
              + " Extension=\"rels\""
              + " ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default"
              + " Extension=\"xml\" ContentType=\"application/xml\"/><Override"
              + " PartName=\"/xl/workbook.xml\""
              + " ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/><Override"
              + " PartName=\"/xl/worksheets/sheet1.xml\""
              + " ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/></Types>");
      zipEntry(
          z,
          "_rels/.rels",
          "<Relationships"
              + " xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship"
              + " Id=\"rId1\""
              + " Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\""
              + " Target=\"xl/workbook.xml\"/></Relationships>");
      zipEntry(
          z,
          "xl/workbook.xml",
          "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\""
              + " xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets><sheet"
              + " name=\"测试结果\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>");
      zipEntry(
          z,
          "xl/_rels/workbook.xml.rels",
          "<Relationships"
              + " xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship"
              + " Id=\"rId1\""
              + " Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\""
              + " Target=\"worksheets/sheet1.xml\"/></Relationships>");
      StringBuilder sheet =
          new StringBuilder(
              "<worksheet"
                  + " xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>");
      int idx = 0;
      for (String[] row : reportRows()) {
        sheet.append("<row r=\"").append(++idx).append("\">");
        for (int i = 0; i < row.length; i++) {
          String v = row[i].replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", "");
          if (v.length() > 32000) v = v.substring(0, 32000);
          sheet
              .append("<c r=\"")
              .append((char) ('A' + i))
              .append(idx)
              .append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
              .append(esc(v))
              .append("</t></is></c>");
        }
        sheet.append("</row>");
      }
      zipEntry(z, "xl/worksheets/sheet1.xml", sheet.append("</sheetData></worksheet>").toString());
    }
    return out.toByteArray();
  }

  static byte[] pdf() throws Exception {
    try (org.apache.pdfbox.pdmodel.PDDocument d = new org.apache.pdfbox.pdmodel.PDDocument()) {
      org.apache.pdfbox.pdmodel.font.PDFont font = null;
      String path = System.getProperty("migration.pdfFont", "");
      if (!path.isEmpty())
        font = org.apache.pdfbox.pdmodel.font.PDType0Font.load(d, new File(path));
      else
        try (InputStream in = App.class.getResourceAsStream("/fonts/NotoSansSC-Regular.ttf")) {
          if (in != null) {
            font = org.apache.pdfbox.pdmodel.font.PDType0Font.load(d, in, true);
            path = "embedded";
          }
        }
      if (font == null) font = org.apache.pdfbox.pdmodel.font.PDType1Font.HELVETICA;
      List<String> lines = new ArrayList<>();
      lines.add("数据库迁移测试报告 / " + now());
      lines.add(Reports.overview());
      for (JsonElement el : Reports.selected.get()) {
        JsonObject r = el.getAsJsonObject();
        lines.add(
            Reports.batch(r) + " | " + s(r, "time") + " | " + s(r, "name") + " | " + s(r, "status"));
        lines.add(s(r, "difference") + " " + Engine.brief(r));
        lines.add(Reports.delta(r));
      }
      List<String> wrapped = new ArrayList<>();
      for (String l : lines) {
        l = l.replaceAll("[\\p{Cntrl}]", " ");
        if (path.isEmpty()) {
          StringBuilder q = new StringBuilder();
          for (char ch : l.toCharArray())
            q.append(
                ch >= 32 && ch < 127 ? String.valueOf(ch) : String.format("\\u%04x", (int) ch));
          l = q.toString();
        }
        StringBuilder line = new StringBuilder();
        for (int k = 0; k < l.length(); ) {
          int cp = l.codePointAt(k);
          k += Character.charCount(cp);
          String ch = new String(Character.toChars(cp));
          try {
            font.getStringWidth(ch);
          } catch (Exception e) {
            ch = "?";
          }
          if (font.getStringWidth(line.toString() + ch) * 9 / 1000 > 520) {
            wrapped.add(line.toString());
            line.setLength(0);
          }
          line.append(ch);
        }
        wrapped.add(line.toString());
      }
      for (int i = 0; i < wrapped.size(); i += 45) {
        org.apache.pdfbox.pdmodel.PDPage page = new org.apache.pdfbox.pdmodel.PDPage();
        d.addPage(page);
        try (org.apache.pdfbox.pdmodel.PDPageContentStream cs =
            new org.apache.pdfbox.pdmodel.PDPageContentStream(d, page)) {
          cs.beginText();
          cs.setFont(font, 9);
          cs.newLineAtOffset(38, 750);
          for (int j = i; j < Math.min(i + 45, wrapped.size()); j++) {
            cs.showText(wrapped.get(j));
            cs.newLineAtOffset(0, -15);
          }
          cs.endText();
        }
      }
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      d.save(out);
      return out.toByteArray();
    }
  }

  static void send(HttpExchange x, int status, String type, byte[] data) throws IOException {
    x.getResponseHeaders().set("Content-Type", type);
    x.getResponseHeaders().set("Cache-Control", "no-store");
    x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
    x.getResponseHeaders().set("X-Frame-Options", "DENY");
    x.getResponseHeaders()
        .set(
            "Content-Security-Policy",
            "default-src 'self'; style-src 'self'; script-src 'self'; frame-ancestors 'none'");
    x.sendResponseHeaders(status, data.length);
    try (OutputStream out = x.getResponseBody()) {
      out.write(data);
    }
  }

  static Object route(String p, JsonObject q) throws Exception {
    switch (p) {
      case "/api/state":
        return publicState();
      case "/api/discover":
        return discover(s(q, "path"));
      case "/api/commits":
        return commits(s(q, "path"));
      case "/api/save":
        {
          String t = s(q, "type");
          require(
              Arrays.asList("repos", "cases", "apis", "sources", "presets").contains(t), "类型不支持");
          JsonObject o = obj(q, "item");
          if (t.equals("repos")) {
            require(
                !s(o, "name").trim().isEmpty() && !s(o, "path").trim().isEmpty(),
                "微服务名称和仓库路径不能为空");
            require(
                s(o, "source").isEmpty() || !s(o, "source").equals(s(o, "target")),
                "源库和目标库不能相同");
          }
          if (t.equals("apis")) {
            o.remove("oracleResponse");
            o.remove("gaussResponse");
          }
          if (t.equals("cases")) {
            require(!s(o, "name").trim().isEmpty(), "请填写测试项名称");
            require(!o.has("params") || o.get("params").isJsonObject(), "参数必须是 JSON 对象");
            o.remove("confirmWrite");
            o.remove("confirmRisk");
            o.remove("commit");
          }
          if (t.equals("sources")) {
            require(!s(o, "name").trim().isEmpty(), "请填写数据源名称");
            require(s(o, "url").startsWith("jdbc:"), "请填写以 jdbc: 开头的连接串");
            require(!s(o, "driver").isEmpty(), "请选择已上传的驱动");
            get("drivers", s(o, "driver"));
            String pass = s(o, "password");
            if (!pass.isEmpty()) o.addProperty("encrypted", crypt(pass, true));
            else if (!s(o, "id").isEmpty())
              o.addProperty("encrypted", s(get(t, s(o, "id")), "encrypted"));
            o.remove("password");
          }
          upsert(t, o);
          return publicState();
        }
      case "/api/delete":
        delete(s(q, "type"), s(q, "id"));
        return publicState();
      case "/api/testConnection":
        try (Connection c = connect(s(q, "id"))) {
          return jo(
              "message",
              "连接成功",
              "product",
              c.getMetaData().getDatabaseProductName(),
              "version",
              c.getMetaData().getDatabaseProductVersion());
        }
      case "/api/infer":
        return infer(q);
      case "/api/render":
        return jo(
            "oracle",
            render(s(q, "oldScript"), obj(q, "params")).json(),
            "gauss",
            render(s(q, "newScript"), obj(q, "params")).json());
      case "/api/apiRun":
        return apiRun(q);
      default:
        throw new IllegalArgumentException("未知 API");
    }
  }

  static void serve(HttpExchange x) {
    try {
      String host = x.getRequestHeaders().getFirst("Host");
      require(
          sharedMode || (host != null && host.matches("(?i)(localhost|127\\.0\\.0\\.1)(:\\d+)?")),
          "本地模式仅允许 localhost");
      String p = x.getRequestURI().getPath();
      if (p.equals("/mcp")) {
        Bridge.handle(x);
        return;
      }
      if (p.startsWith("/api/")) {
        require(
            "POST".equals(x.getRequestMethod())
                && TOKEN.equals(x.getRequestHeaders().getFirst("X-App-Token")),
            "无效会话，请刷新页面");
        Object response;
        if (p.equals("/api/upload")) {
          require(x.getRemoteAddress().getAddress().isLoopbackAddress(), "仅本机上传驱动");
          synchronized (LOCK) {
            response = upload(x);
          }
        } else {
          JsonObject q = parse(read(x.getRequestBody(), 8 * 1024 * 1024));
          if (p.startsWith("/api/report/")) {
            Reports.export(x, p.substring(12), q);
            return;
          }
          if (p.startsWith("/api/mcp/"))
            require(x.getRemoteAddress().getAddress().isLoopbackAddress(), "MCP 仅本机管理");
          response = Tasks.route2(p, q);
        }
        send(x, 200, "application/json;charset=utf-8", utf(G.toJson(response)));
      } else {
        if (p.equals("/")) {
          try (InputStream in = App.class.getResourceAsStream("/web/index.html")) {
            send(
                x,
                200,
                "text/html;charset=utf-8",
                utf(read(in, 1024 * 1024).replace("__APP_TOKEN__", TOKEN)));
          }
        } else if (p.equals("/app.js")
            || p.equals("/v2.js")
            || p.equals("/diff.min.js")
            || p.equals("/style.css")) {
          try (InputStream in = App.class.getResourceAsStream("/web" + p)) {
            send(
                x,
                200,
                p.endsWith(".js") ? "text/javascript;charset=utf-8" : "text/css;charset=utf-8",
                bytes(in, 2 * 1024 * 1024));
          }
        } else send(x, 404, "text/plain", utf("Not found"));
      }
    } catch (Exception e) {
      try {
        send(
            x,
            400,
            "application/json;charset=utf-8",
            utf(G.toJson(jo("error", e.getMessage() == null ? e.toString() : e.getMessage()))));
      } catch (Exception ignored) {
      }
    } finally {
      x.close();
    }
  }

  public static void main(String[] args) throws Exception {
    System.out.println("DB Migration Tester 0.2.1 | loading " + ROOT);
    init();
    int port = 8080;
    String host = "127.0.0.1";
    boolean shared = false;
    for (String arg : args) {
      if (arg.startsWith("--port=")) port = Integer.parseInt(arg.substring(7));
      if (arg.equals("--shared")) shared = true;
      if (arg.startsWith("--bind=")) host = arg.substring(7);
    }
    require(host.equals("127.0.0.1") || host.equals("localhost") || shared, "共享绑定必须显式 --shared");
    if (shared && host.equals("127.0.0.1")) host = "0.0.0.0";
    sharedMode = shared;
    if (shared) System.err.println("警告：共享模式无用户认证，仅允许受控网络环境使用。");
    HttpServer server = HttpServer.create(new InetSocketAddress(host, port), 0);
    server.createContext("/", App::serve);
    server.setExecutor(Executors.newFixedThreadPool(8));
    server.start();
    System.out.println("DB Migration Tester: http://" + host + ":" + port + " | data: " + ROOT);
  }
}
