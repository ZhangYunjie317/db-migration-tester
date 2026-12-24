import com.github.javaparser.*;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.google.gson.*;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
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
import org.apache.ibatis.mapping.*;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.revwalk.*;
import org.eclipse.jgit.treewalk.*;
import org.w3c.dom.*;

class Tasks extends App {

  static final Path dir = ROOT.resolve("tasks");
  static final Map<String, Job> jobs = new ConcurrentHashMap<>();
  static final ExecutorService pool = Executors.newFixedThreadPool(3);
  static final Object writes = new Object();

  static final class Job {
    final JsonObject info;
    final String uid;
    volatile boolean stop;
    volatile boolean active;

    Job(JsonObject o) {
      info = o;
      uid = s(o, "id");
    }

    synchronized JsonObject snapshot() {
      JsonObject q = new JsonObject();
      for (Map.Entry<String, JsonElement> e : info.entrySet()) {
        String k = e.getKey();
        if (!k.equals("request") && !k.equals("done") && !k.equals("log"))
          q.add(k, e.getValue().deepCopy());
      }
      return q;
    }

    synchronized void set(Object... kv) {
      for (int i = 0; i < kv.length; i += 2) info.add((String) kv[i], G.toJsonTree(kv[i + 1]));
      info.addProperty("updated", now());
    }

    synchronized void log(String msg) {
      JsonArray l = arr(info, "log");
      l.add(now() + "  " + msg);
      if (l.size() > 100) l.remove(0);
    }

    synchronized void persist() throws IOException {
      atomic(dir.resolve(uid + ".json"), info);
    }

    synchronized void launch() throws Exception {
      require(!active && !s(info, "state").equals("完成"), "任务正在执行或已完成");
      require(!s(info, "type").equals("执行") || n(info, "started", 0) == 0, "执行批次禁止自动重放，请重新选择");
      stop = false;
      set("state", "排队中", "started", 1, "error", "");
      try {
        persist();
      } catch (IOException e) {
        set("state", "保存失败", "error", e.toString());
        throw e;
      }
      active = true;
      pool.submit(
          () -> {
            try {
              set("state", "运行中");
              persist();
              if (s(info, "type").equals("扫描")) scanJob(this);
              else batch(this);
              set("state", stop ? "已中止" : "完成", "current", "");
            } catch (CancellationException e) {
              set("state", "已中止");
            } catch (Throwable e) {
              set("state", "失败", "error", e.toString());
              log(e.toString());
            } finally {
              synchronized (this) {
                active = false;
                try {
                  persist();
                } catch (Exception e) {
                  set("state", "保存失败", "error", e.toString());
                }
              }
            }
          });
    }

    void check() {
      if (stop) throw new CancellationException();
    }

    synchronized void tally(String key) {
      set(key, n(info, key, 0) + 1);
    }

    synchronized void finish(String key, int added) throws IOException {
      arr(info, "done").add(key);
      set("count", arr(info, "done").size(), "found", n(info, "found", 0) + added);
      log(s(info, "current") + " · " + added + " 项");
      persist();
    }

    synchronized boolean done(String key) {
      return arr(info, "done").contains(new JsonPrimitive(key));
    }

    synchronized JsonObject request() {
      return obj(info, "request").deepCopy();
    }

    synchronized JsonObject logs() {
      return jo("log", arr(info, "log").deepCopy(), "task", snapshot());
    }
  }

  static void atomic(Path f, JsonObject obj) throws IOException {
    Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
    Files.write(tmp, utf(G.toJson(obj)));
    privateFile(tmp);
    try {
      Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (AtomicMoveNotSupportedException ex) {
      Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  static void restore() throws Exception {
    Files.createDirectories(dir);
    try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.json")) {
      for (Path f : stream) {
        Job j = new Job(parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)));
        jobs.put(j.uid, j);
        if (Arrays.asList("运行中", "排队中", "取消中").contains(s(j.info, "state"))) {
          j.set(
              "state", "已中止", "error", s(j.info, "type").equals("执行") ? "中断，写入状态须人工核对" : "重启后可继续");
          j.persist();
        }
      }
    }
  }

  static JsonObject start(String type, JsonObject q) throws Exception {
    String uid = id(), title = type + " · " + now() + " · " + uid.substring(0, 5);
    if (type.equals("扫描")) {
      require(arr(q, "repos").size() > 0, "请选择微服务");
      for (JsonElement el : arr(q, "repos")) {
        JsonObject rp = el.getAsJsonObject();
        synchronized (LOCK) {
          JsonObject reg = get("repos", s(rp, "id"));
          for (String key : Arrays.asList("path", "name", "source", "target", "project"))
            rp.addProperty(key, s(reg, key));
        }
        for (String key : new String[] {"before", "after"})
          require(s(rp, key).matches("[a-fA-F0-9]{7,40}"), "请输入有效 Commit ID");
        require(!s(rp, "before").equals(s(rp, "after")), "版本相同");
      }
    } else {
      require(arr(q, "ids").size() > 0, "请选择用例");
      JsonArray list = new JsonArray();
      Set<String> seen = new HashSet<>();
      synchronized (LOCK) {
        for (JsonElement el : arr(q, "ids"))
          if (seen.add(el.getAsString())) list.add(get("cases", el.getAsString()).deepCopy());
        q.add("items", list);
        if (type.equals("执行"))
          upsert("batches", jo("id", uid, "name", title, "note", "", "time", now()));
      }
    }
    Job j =
        new Job(
            jo(
                "id",
                uid,
                "name",
                title,
                "time",
                now(),
                "epoch",
                System.currentTimeMillis(),
                "type",
                type,
                "request",
                q,
                "done",
                new JsonArray(),
                "count",
                0,
                "total",
                arr(q, "items").size(),
                "log",
                new JsonArray(),
                "found",
                0));
    if (type.equals("执行")) j.set("passed", 0, "failed", 0, "review", 0, "skipped", 0);
    jobs.put(uid, j);
    j.launch();
    return j.snapshot();
  }

  static class Snapshot {
    Map<String, ObjectId> paths = new TreeMap<>();
    Map<String, Element> fragments = new HashMap<>();
    CallIndex javaFiles = new CallIndex();
    Map<String, String> xmlFiles = new HashMap<>();
    Repository repo;

    String readFile(String path) throws Exception {
      if (!paths.containsKey(path)) return "";
      ObjectLoader loader = repo.open(paths.get(path));
      require(loader.getSize() <= 4 * 1024 * 1024, "超过 4 MB，需人工检查 " + path);
      return new String(loader.getBytes(), StandardCharsets.UTF_8);
    }

    Snapshot(Repository r, String rev, boolean deep, Job j) throws Exception {
      repo = r;
      try (RevWalk rw = new RevWalk(r);
          TreeWalk w = new TreeWalk(r)) {
        ObjectId oid = r.resolve(rev + "^{commit}");
        require(oid != null, "无法解析 Commit " + rev);
        w.addTree(rw.parseCommit(oid).getTree());
        w.setRecursive(true);
        while (w.next()) {
          j.check();
          String p = w.getPathString();
          if (!p.matches("(?i).+\\.(xml|java|yml|yaml|properties|sql)")) continue;
          paths.put(p, w.getObjectId(0));
          if (p.endsWith(".xml") || (deep && p.endsWith(".java")))
            try {
              String src = readFile(p);
              if (p.endsWith(".java")) {
                j.set("current", "索引接口 · " + p);
                javaFiles.index(src);
              } else if (src.contains("<mapper")) {
                xmlFiles.put(p, src);
                if (src.contains("<sql")) {
                  Document d = xml(src);
                  String ns = d.getDocumentElement().getAttribute("namespace");
                  NodeList ll = d.getElementsByTagName("sql");
                  for (int i = 0; i < ll.getLength(); i++) {
                    Element e = (Element) ll.item(i);
                    fragments.put(ns + "." + e.getAttribute("id"), e);
                  }
                }
              }
            } catch (Exception e) {
              j.log(p + " " + e.getMessage());
            }
        }
      }
    }

    Map<String, String> one(String path) throws Exception {
      return paths.containsKey(path)
          ? Collections.singletonMap(path, readFile(path))
          : Collections.emptyMap();
    }
  }

  static void scanJob(Job j) throws Exception {
    JsonObject q = j.request();
    Files.createDirectories(dir.resolve(j.uid));
    int total = 0;
    for (JsonElement el : arr(q, "repos")) {
      j.check();
      JsonObject rp = el.getAsJsonObject();
      j.set("current", "比对版本和公共 SQL 依赖 · " + s(rp, "name"));
      try (Git g = git(s(rp, "path"))) {
        Snapshot a = new Snapshot(g.getRepository(), s(rp, "before"), false, j),
            z = new Snapshot(g.getRepository(), s(rp, "after"), b(q, "deep"), j);
        Set<String> paths = new TreeSet<>(a.paths.keySet());
        paths.addAll(z.paths.keySet());
        paths.removeIf(p -> Objects.equals(a.paths.get(p), z.paths.get(p)));
        boolean shared =
            paths.stream()
                .anyMatch(
                    p ->
                        a.xmlFiles.getOrDefault(p, "").contains("<sql")
                            || z.xmlFiles.getOrDefault(p, "").contains("<sql"));
        if (shared)
          for (Map.Entry<String, String> e : z.xmlFiles.entrySet())
            if (e.getValue().contains("<include")) paths.add(e.getKey());
        total += paths.size();
        j.set("total", Math.max(total, n(j.info, "total", 0)));
        for (String path : paths) {
          j.check();
          String key = UUID.nameUUIDFromBytes(utf(s(rp, "id") + ":" + path)).toString();
          if (j.done(key)) continue;
          j.set("current", s(rp, "name") + " / " + path);
          JsonObject found;
          try {
            found =
                analyze(
                    rp,
                    a.one(path),
                    z.one(path),
                    a.fragments,
                    z.fragments,
                    b(q, "deep") ? z.javaFiles : null);
            for (JsonElement c : arr(found, "cases")) {
              JsonObject o = c.getAsJsonObject();
              o.addProperty("repoId", s(rp, "id"));
              o.addProperty("service", s(rp, "name"));
              o.addProperty("group", s(rp, "id") + "|" + s(o, "name"));
              o.addProperty("scanId", j.uid);
            }
          } catch (Exception e) {
            found =
                jo("changes", Arrays.asList(jo("path", path, "status", "未处理 · " + e.getMessage())));
            j.log(e.getMessage());
          }
          atomic(dir.resolve(j.uid).resolve(key + ".json"), found);
          j.finish(key, arr(found, "cases").size());
        }
      }
    }
  }

  static JsonObject results(Job j) throws Exception {
    JsonArray paths = new JsonArray(), cases = new JsonArray(), done;
    synchronized (j) {
      done = arr(j.info, "done").deepCopy();
    }
    require(s(j.info, "type").equals("扫描"), "需要扫描任务");
    for (JsonElement k : done) {
      JsonObject f =
          parse(
              new String(
                  Files.readAllBytes(dir.resolve(j.uid).resolve(k.getAsString() + ".json")),
                  StandardCharsets.UTF_8));
      paths.addAll(arr(f, "changes"));
      cases.addAll(arr(f, "cases"));
    }
    return jo("changes", paths, "cases", cases);
  }

  static void putCase(JsonObject c) {
    JsonArray list = arr(state, "cases");
    for (int i = 0; i < list.size(); i++)
      if (s(list.get(i).getAsJsonObject(), "id").equals(s(c, "id"))) {
        list.set(i, c);
        return;
      }
    list.add(c);
  }

  static void addCases(JsonArray list) throws Exception {
    synchronized (LOCK) {
      for (JsonElement e : list) {
        JsonObject c = e.getAsJsonObject();
        JsonArray history = new JsonArray();
        boolean exists = false;
        for (JsonElement old : arr(state, "cases")) {
          JsonObject x = old.getAsJsonObject();
          if (s(x, "id").equals(s(c, "id"))) exists = true;
          if (!s(c, "group").isEmpty()
              && s(c, "group").equals(s(x, "group"))
              && obj(x, "params").size() > 0
              && !history.contains(obj(x, "params"))) history.add(obj(x, "params").deepCopy());
        }
        if (!exists) {
          c.addProperty("pending", true);
          c.add("history", history);
          if (history.size() > 0) {
            c.add("params", history.get(history.size() - 1).deepCopy());
            c.addProperty("status", "历史参数待验证");
          }
          putCase(c);
        }
      }
      save();
    }
  }

  static void batch(Job j) throws Exception {
    JsonObject q = j.request();
    for (JsonElement el : arr(q, "items")) {
      j.check();
      JsonObject c = el.getAsJsonObject();
      String key = s(c, "id");
      if (j.done(key)) continue;
      j.set("current", s(c, "name"));
      int added = 0;
      try {
        if (s(j.info, "type").equals("参数")) {
          JsonObject gen =
              Engine.generate(c, n(c, "variant", 1) > 1 ? 1 : n(q, "max", 3), null);
          JsonArray candidates = arr(gen, "candidates");
          synchronized (LOCK) {
            JsonObject live = get("cases", key);
            require(live.equals(c), "用例已被编辑，跳过覆盖");
            for (JsonElement item : candidates) {
              JsonObject candidate = item.getAsJsonObject();
              if (added > 0 && !b(candidate, "sampled")) continue;
              JsonObject saved = c.deepCopy();
              if (added > 0) saved.addProperty("id", id());
              if (s(saved, "group").isEmpty()) saved.addProperty("group", key);
              saved.add("params", obj(candidate, "params"));
              if (added > 0) {
                boolean dup = false;
                for (JsonElement ex : arr(state, "cases")) {
                  JsonObject old = ex.getAsJsonObject();
                  if (!s(old, "group").equals(s(saved, "group"))
                      || !s(old, "scanId").equals(s(saved, "scanId"))) continue;
                  if (s(old, "oldScript").equals(s(saved, "oldScript"))
                      && s(old, "newScript").equals(s(saved, "newScript"))
                      && s(old, "source").equals(s(saved, "source"))
                      && s(old, "target").equals(s(saved, "target"))
                      && obj(old, "params").equals(obj(saved, "params"))) {
                    dup = true;
                    break;
                  }
                }
                if (dup) continue;
              }
              if (!b(candidate, "sampled")) j.tally("pending");
              saved.addProperty("origin", s(candidate, "note"));
              saved.addProperty("status", b(candidate, "sampled") ? "参数已就绪" : "待 AI / 人工补充");
              saved.addProperty("pending", !b(candidate, "sampled"));
              saved.add("trials", arr(gen, "trials"));
              saved.addProperty("variant", added == 0 ? n(c, "variant", 1) : added + 1);
              saved.addProperty("paramJob", j.uid);
              putCase(saved);
              added++;
            }
            save();
          }
        } else {
          c.addProperty("batch", j.uid);
          c.addProperty("confirmWrite", b(q, "confirmWrite"));
          c.addProperty("commit", b(q, "commit"));
          c.addProperty("confirmRisk", false);
          String why = Engine.skip(c);
          if (!why.isEmpty()) {
            j.tally("skipped");
            Engine.record(c, jo("status", "跳过", "error", why));
          } else {
            JsonObject r = Engine.execute(c);
            String st = s(r, "status");
            j.tally(
                st.equals("执行通过") || st.equals("测试通过")
                    ? "passed"
                    : st.contains("失败") ? "failed" : "review");
            added = 1;
          }
        }
      } catch (Exception e) {
        j.tally(s(j.info, "type").equals("执行") ? "skipped" : "pending");
        j.log(s(c, "name") + " · " + e.getMessage());
        if (s(j.info, "type").equals("执行"))
          Engine.record(c, jo("status", "跳过", "error", e.getMessage()));
        else
          synchronized (LOCK) {
            JsonObject live;
            try {
              live = get("cases", key);
            } catch (IllegalArgumentException ignored) {
              live = null;
            }
            if (live != null && live.equals(c)) {
              live.addProperty("pending", true);
              live.addProperty("status", "待 AI / 人工补充");
              live.addProperty("origin", e.getMessage());
              save();
            }
          }
      }
      j.finish(key, added);
    }
  }

  static Job find(String id) {
    Job j = jobs.get(id);
    require(j != null, "任务不存在");
    return j;
  }

  static Object route2(String p, JsonObject q) throws Exception {
    String id = s(q, "id");
    switch (p) {
      case "/api/tasks":
        {
          JsonArray list = new JsonArray();
          for (Job j : jobs.values()) list.add(j.snapshot());
          return list;
        }
      case "/api/start":
        require(Arrays.asList("扫描", "执行", "参数").contains(s(q, "type")), "未知任务");
        return start(s(q, "type"), q);
      case "/api/logs":
        return find(id).logs();
      case "/api/stop":
        {
          Job j = find(id);
          synchronized (j) {
            if (j.active) {
              j.set("state", "取消中");
              j.stop = true;
            }
          }
          return j.snapshot();
        }
      case "/api/resume":
        find(id).launch();
        return find(id).snapshot();
      case "/api/results":
        return results(find(id));
      case "/api/import":
        if (q.has("scanId")) {
          Set<String> selected = new HashSet<>();
          for (JsonElement el : arr(q, "ids")) selected.add(el.getAsString());
          JsonArray chosen = new JsonArray();
          for (JsonElement el : arr(results(find(s(q, "scanId"))), "cases"))
            if (selected.contains(s(el.getAsJsonObject(), "id"))) chosen.add(el);
          require(chosen.size() > 0 && chosen.size() == selected.size(), "请选择有效的扫描结果");
          addCases(chosen);
        } else addCases(arr(q, "items"));
        return jo("ok", true);
      case "/api/generate":
        return Engine.generate(q, n(q, "max", 3), null);
      case "/api/run":
        return Engine.execute(q);
      case "/api/record":
        synchronized (LOCK) {
          return Engine.full(get("runs", id));
        }
      case "/api/batchName":
        synchronized (LOCK) {
          JsonObject batch = get("batches", id);
          batch.addProperty("name", s(q, "name"));
          batch.addProperty("note", s(q, "note"));
          save();
          return publicState();
        }
      case "/api/align":
        synchronized (LOCK) {
          JsonObject r = Engine.full(get("runs", id));
          return Engine.align(obj(r, "oracle"), obj(r, "gauss"), s(q, "keys"));
        }
      case "/api/mcp/settings":
        return Bridge.settings(q);
      case "/api/apiRun":
      case "/api/commits":
      case "/api/discover":
      case "/api/testConnection":
      case "/api/infer":
      case "/api/render":
        return route(p, q);
      default:
        synchronized (LOCK) {
          return route(p, q);
        }
    }
  }
}
