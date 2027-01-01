package com.dbmigration.tester.service;

import static com.dbmigration.tester.util.JsonUtil.G_COMPACT;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.merge;
import static com.dbmigration.tester.util.JsonUtil.now;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.parse;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.SqlClassifier;
import com.dbmigration.tester.mapper.ApiCaseMapper;
import com.dbmigration.tester.mapper.BatchMapper;
import com.dbmigration.tester.mapper.DataSourceMapper;
import com.dbmigration.tester.mapper.DriverMapper;
import com.dbmigration.tester.mapper.PresetMapper;
import com.dbmigration.tester.mapper.RepoMapper;
import com.dbmigration.tester.mapper.TestCaseMapper;
import com.dbmigration.tester.mapper.TestRunMapper;
import com.dbmigration.tester.mcp.McpSanitizer;
import com.dbmigration.tester.model.ApiCaseEntity;
import com.dbmigration.tester.model.BatchEntity;
import com.dbmigration.tester.model.DataSourceEntity;
import com.dbmigration.tester.model.DriverEntity;
import com.dbmigration.tester.model.PresetEntity;
import com.dbmigration.tester.model.RepoEntity;
import com.dbmigration.tester.model.TestCaseEntity;
import com.dbmigration.tester.model.TestRunEntity;
import com.dbmigration.tester.util.CryptoService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionCallbackWithoutResult;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class StateService {

  private static final Logger log = LoggerFactory.getLogger(StateService.class);
  private static final int MAX_DRIVER_BYTES = 80 * 1024 * 1024;
  private static final DateTimeFormatter RUN_TIME_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final List<String> SAVEABLE_TYPES =
      Arrays.asList("repos", "cases", "apis", "sources", "presets");
  private static final List<String> DELETABLE_TYPES =
      Arrays.asList("drivers", "sources", "repos", "cases", "runs", "apis", "presets");
  private static final List<String> ALLOWED_HTTP_METHODS =
      Arrays.asList("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS");
  private static final Pattern LEADING_SCRIPT_TAG = Pattern.compile("(?i)^<script\\b[^>]*>");
  private static final Pattern LEADING_BLOCK_COMMENT = Pattern.compile("^/\\*[\\s\\S]*?\\*/");
  private static final Pattern LEADING_LINE_COMMENT = Pattern.compile("^--[^\\r\\n]*");
  private static final Pattern LEADING_XML_COMMENT = Pattern.compile("^<!--[\\s\\S]*?-->");
  private static final Pattern XML_COMMENT_ANY = Pattern.compile("<!--[\\s\\S]*?-->");
  private static final Pattern SELECT_START = Pattern.compile("(?i)^select\\b");
  private static final Pattern WITH_START = Pattern.compile("(?i)^with\\b");
  private static final Pattern SELECT_WORD = Pattern.compile("(?i)\\bselect\\b");
  private static final Pattern WRITE_WORD =
      Pattern.compile("(?i)\\b(insert|update|delete|merge)\\b");
  private static final Pattern FAIL_OR_PENDING_STATUS =
      Pattern.compile("失败|待确认|差异|跳过|需确认|部分验证|单边");
  private static final Pattern XML_TAG_PATTERN =
      Pattern.compile("</?[a-zA-Z_][\\w:.-]*(?:\\s[^>]*)?/?>");

  private final DriverMapper driverMapper;
  private final DataSourceMapper dataSourceMapper;
  private final RepoMapper repoMapper;
  private final TestCaseMapper testCaseMapper;
  private final TestRunMapper testRunMapper;
  private final ApiCaseMapper apiCaseMapper;
  private final BatchMapper batchMapper;
  private final PresetMapper presetMapper;
  private final CryptoService cryptoService;
  private final JdbcConnectionManager jdbcConnectionManager;
  private final MigrationProperties properties;
  private final TransactionTemplate transactionTemplate;
  private final Object scanImportLock = new Object();
  private final AtomicBoolean runIndexMetaBackfilled = new AtomicBoolean(false);
  private final Object runIndexBackfillLock = new Object();

  public StateService(
      DriverMapper driverMapper,
      DataSourceMapper dataSourceMapper,
      RepoMapper repoMapper,
      TestCaseMapper testCaseMapper,
      TestRunMapper testRunMapper,
      ApiCaseMapper apiCaseMapper,
      BatchMapper batchMapper,
      PresetMapper presetMapper,
      CryptoService cryptoService,
      JdbcConnectionManager jdbcConnectionManager,
      MigrationProperties properties) {
    this(
        driverMapper,
        dataSourceMapper,
        repoMapper,
        testCaseMapper,
        testRunMapper,
        apiCaseMapper,
        batchMapper,
        presetMapper,
        cryptoService,
        jdbcConnectionManager,
        properties,
        null);
  }

  @Autowired
  public StateService(
      DriverMapper driverMapper,
      DataSourceMapper dataSourceMapper,
      RepoMapper repoMapper,
      TestCaseMapper testCaseMapper,
      TestRunMapper testRunMapper,
      ApiCaseMapper apiCaseMapper,
      BatchMapper batchMapper,
      PresetMapper presetMapper,
      CryptoService cryptoService,
      JdbcConnectionManager jdbcConnectionManager,
      MigrationProperties properties,
      PlatformTransactionManager transactionManager) {
    this.driverMapper = driverMapper;
    this.dataSourceMapper = dataSourceMapper;
    this.repoMapper = repoMapper;
    this.testCaseMapper = testCaseMapper;
    this.testRunMapper = testRunMapper;
    this.apiCaseMapper = apiCaseMapper;
    this.batchMapper = batchMapper;
    this.presetMapper = presetMapper;
    this.cryptoService = cryptoService;
    this.jdbcConnectionManager = jdbcConnectionManager;
    this.properties = properties;
    this.transactionTemplate =
        transactionManager == null ? null : new TransactionTemplate(transactionManager);
  }

  @EventListener(ApplicationReadyEvent.class)
  @Order(2)
  @Transactional
  public void ensureBuiltInDrivers() {
    registerBuiltInDriver(
        "builtin-oracle-ojdbc8",
        "Oracle 内置驱动 (ojdbc8 19.24)",
        "oracle.jdbc.OracleDriver");
    registerBuiltInDriver(
        "builtin-opengauss-jdbc",
        "openGauss / GaussDB 内置驱动 (opengauss-jdbc 5.1.0)",
        "org.opengauss.Driver");
  }

  private void registerBuiltInDriver(String driverId, String displayName, String driverClass) {
    if (driverMapper.findById(driverId) != null) {
      return;
    }
    try {
      Class.forName(driverClass, false, StateService.class.getClassLoader());
      DriverEntity entity =
          new DriverEntity(
              driverId,
              displayName,
              driverClass,
              JdbcConnectionManager.BUILTIN_CLASSPATH_FILE,
              now());
      driverMapper.insert(entity);
      log.info("Registered built-in JDBC driver: {} ({})", displayName, driverClass);
    } catch (ClassNotFoundException e) {
      log.warn("Built-in JDBC driver class not on classpath: {}", driverClass);
    }
  }

  public JsonObject publicState() {
    JsonObject out = new JsonObject();
    out.addProperty("version", properties.getVersion());
    out.add("drivers", toArray(listItems("drivers")));

    List<JsonObject> cases = listItems("cases");
    Map<String, Integer> caseRefCounts = new HashMap<String, Integer>();
    for (JsonObject c : cases) {
      String srcId = s(c, "source");
      String tgtId = s(c, "target");
      if (!srcId.isEmpty()) {
        caseRefCounts.put(srcId, caseRefCounts.getOrDefault(srcId, 0) + 1);
      }
      if (!tgtId.isEmpty() && !tgtId.equals(srcId)) {
        caseRefCounts.put(tgtId, caseRefCounts.getOrDefault(tgtId, 0) + 1);
      }
    }

    JsonArray sourcesArr = new JsonArray();
    for (DataSourceEntity entity : dataSourceMapper.findAll()) {
      JsonObject srcJson = toSourceJson(entity, false);
      srcJson.addProperty("caseRefCount", caseRefCounts.getOrDefault(entity.getId(), 0));
      sourcesArr.add(srcJson);
    }
    out.add("sources", sourcesArr);

    out.add("repos", toArray(listItems("repos")));
    out.add("cases", toArray(cases));
    out.add("runs", toArray(listItems("runs")));
    out.add("apis", toArray(listItems("apis")));
    out.add("batches", toArray(listItems("batches")));
    out.add("presets", toArray(listItems("presets")));
    return out;
  }

  public JsonObject publicMeta() {
    JsonObject out = new JsonObject();
    out.addProperty("version", properties.getVersion());
    out.add("drivers", toArray(listItems("drivers")));

    Map<String, Integer> caseRefCounts = new HashMap<String, Integer>();
    JsonArray caseOptions = new JsonArray();
    for (TestCaseEntity row : testCaseMapper.findAllIdAndPayload()) {
      JsonObject parsed = parse(row.getPayloadJson());
      String srcId = s(parsed, "source");
      String tgtId = s(parsed, "target");
      if (!srcId.isEmpty()) {
        caseRefCounts.put(srcId, caseRefCounts.getOrDefault(srcId, 0) + 1);
      }
      if (!tgtId.isEmpty() && !tgtId.equals(srcId)) {
        caseRefCounts.put(tgtId, caseRefCounts.getOrDefault(tgtId, 0) + 1);
      }
      String serviceName =
          row.getService() != null && !row.getService().isEmpty()
              ? row.getService()
              : s(parsed, "service");
      caseOptions.add(
          jo("id", row.getId(), "name", s(parsed, "name"), "service", serviceName));
    }

    JsonArray sourcesArr = new JsonArray();
    for (DataSourceEntity entity : dataSourceMapper.findAll()) {
      JsonObject srcJson = toSourceJson(entity, false);
      srcJson.addProperty("caseRefCount", caseRefCounts.getOrDefault(entity.getId(), 0));
      sourcesArr.add(srcJson);
    }
    out.add("sources", sourcesArr);

    out.add("repos", toArray(listItems("repos")));
    out.add("batches", toArray(listItems("batches")));
    out.add("presets", toArray(listItems("presets")));
    List<JsonObject> apis = listItems("apis");
    out.add("apis", toArray(apis));
    List<String> apiIds = new ArrayList<String>();
    for (JsonObject item : apis) {
      apiIds.add(s(item, "id"));
    }
    // Keep execution metadata separate from editable API payloads.
    JsonObject apiLastRuns = new JsonObject();
    for (Map.Entry<String, JsonObject> entry : findLatestRunsByCaseIds(apiIds).entrySet()) {
      JsonObject run = entry.getValue();
      if ("HTTP".equals(s(run, "type"))) {
        apiLastRuns.add(entry.getKey(), jo("id", s(run, "id"), "status", s(run, "status")));
      }
    }
    out.add("apiLastRuns", apiLastRuns);

    JsonArray servicesArr = new JsonArray();
    for (String svc : testCaseMapper.findDistinctServices()) {
      if (svc != null && !svc.isEmpty()) {
        servicesArr.add(svc);
      }
    }
    out.add("services", servicesArr);

    JsonArray recentRuns = new JsonArray();
    for (TestRunEntity run : testRunMapper.findRecentSummaries(8)) {
      recentRuns.add(parse(run.getSummaryJson()));
    }
    out.add("recentRuns", recentRuns);

    out.add(
        "stats",
        jo(
            "caseCount",
            testCaseMapper.countAll(),
            "pendingCaseCount",
            testCaseMapper.countPending(),
            "runCount",
            testRunMapper.countAll()));

    out.add("caseOptions", caseOptions);
    return out;
  }

  public JsonObject getItem(String type, String id) {
    require(id != null && !id.isEmpty(), "记录不存在: " + type);
    if ("drivers".equals(type)) {
      DriverEntity e = driverMapper.findById(id);
      require(e != null, "记录不存在: " + type);
      return toDriverJson(e);
    }
    if ("sources".equals(type)) {
      DataSourceEntity e = dataSourceMapper.findById(id);
      require(e != null, "记录不存在: " + type);
      return toSourceJson(e, false);
    }
    if ("repos".equals(type)) {
      RepoEntity e = repoMapper.findById(id);
      require(e != null, "记录不存在: " + type);
      return toRepoJson(e);
    }
    if ("cases".equals(type)) {
      TestCaseEntity e = testCaseMapper.findById(id);
      require(e != null, "记录不存在: " + type);
      return parse(e.getPayloadJson());
    }
    if ("runs".equals(type)) {
      TestRunEntity e = testRunMapper.findById(id);
      require(e != null, "记录不存在: " + type);
      return parse(e.getSummaryJson());
    }
    if ("apis".equals(type)) {
      ApiCaseEntity e = apiCaseMapper.findById(id);
      require(e != null, "记录不存在: " + type);
      return parse(e.getPayloadJson());
    }
    if ("batches".equals(type)) {
      BatchEntity e = batchMapper.findById(id);
      require(e != null, "记录不存在: " + type);
      return toBatchJson(e);
    }
    if ("presets".equals(type)) {
      PresetEntity e = presetMapper.findById(id);
      require(e != null, "记录不存在: " + type);
      return toPresetJson(e);
    }
    throw new IllegalArgumentException("记录不存在: " + type);
  }

  public List<JsonObject> listItems(String type) {
    List<JsonObject> list = new ArrayList<JsonObject>();
    if ("drivers".equals(type)) {
      for (DriverEntity e : driverMapper.findAll()) {
        list.add(toDriverJson(e));
      }
      return list;
    }
    if ("sources".equals(type)) {
      for (DataSourceEntity e : dataSourceMapper.findAll()) {
        list.add(toSourceJson(e, false));
      }
      return list;
    }
    if ("repos".equals(type)) {
      for (RepoEntity e : repoMapper.findAll()) {
        list.add(toRepoJson(e));
      }
      return list;
    }
    if ("cases".equals(type)) {
      for (TestCaseEntity e : testCaseMapper.findAll()) {
        list.add(parse(e.getPayloadJson()));
      }
      return list;
    }
    if ("runs".equals(type)) {
      for (TestRunEntity e : testRunMapper.findAllSummaries()) {
        list.add(parse(e.getSummaryJson()));
      }
      return list;
    }
    if ("apis".equals(type)) {
      for (ApiCaseEntity e : apiCaseMapper.findAll()) {
        list.add(parse(e.getPayloadJson()));
      }
      return list;
    }
    if ("batches".equals(type)) {
      for (BatchEntity e : batchMapper.findAll()) {
        list.add(toBatchJson(e));
      }
      return list;
    }
    if ("presets".equals(type)) {
      for (PresetEntity e : presetMapper.findAll()) {
        list.add(toPresetJson(e));
      }
      return list;
    }
    throw new IllegalArgumentException("无效类型");
  }

  @Transactional
  public JsonObject saveItem(String type, JsonObject item) {
    require(SAVEABLE_TYPES.contains(type), "类型不支持");
    JsonObject o = item == null ? new JsonObject() : item.deepCopy();

    if ("repos".equals(type)) {
      String name = s(o, "name").trim();
      String project = s(o, "project").trim();
      String path = s(o, "path").trim();
      String source = s(o, "source").trim();
      String target = s(o, "target").trim();
      require(!name.isEmpty() && !path.isEmpty(), "微服务名称和仓库路径不能为空");
      Path repoDir;
      try {
        repoDir = java.nio.file.Paths.get(path);
      } catch (java.nio.file.InvalidPathException e) {
        throw new IllegalArgumentException("仓库路径格式无效");
      }
      require(Files.isDirectory(repoDir), "仓库路径不存在或不是目录");
      require(source.isEmpty() || !source.equals(target), "源库和目标库不能相同");
      String existingRepoId = s(o, "id").trim();
      String itemId = existingRepoId.isEmpty() ? id() : existingRepoId;
      o.addProperty("id", itemId);
      RepoEntity entity =
          new RepoEntity(
              itemId,
              name,
              project,
              path,
              source,
              target,
              now());
      if (o.has("apiEnv")) {
        JsonObject env = obj(o, "apiEnv");
        JsonObject clean = jo();
        for (String key : new String[]{"oracleBase", "gaussBase"}) {
          String base = s(env, key).trim();
          validateHttpBaseUrl(base);
          clean.addProperty(key, base);
        }
        require(!s(env, "prefix").matches(".*[?#@].*"), "前缀只能包含路径");
        clean.addProperty("prefix", s(env, "prefix").trim());
        entity.setApiEnv(G_COMPACT.toJson(clean));
      }
      if (repoMapper.update(entity) == 0) {
        repoMapper.insert(entity);
      }
      return toRepoJson(entity);
    }

    if ("apis".equals(type)) {
      String path = s(o, "path").trim();
      String oracleBase = s(o, "oracleBase").trim();
      String gaussBase = s(o, "gaussBase").trim();
      require(
          !path.isEmpty() || !oracleBase.isEmpty() || !gaussBase.isEmpty(),
          "请填写接口路径或服务地址");
      require(!path.isEmpty(), "请填写接口路径");
      validateHttpBaseUrl(oracleBase);
      validateHttpBaseUrl(gaussBase);
      String method = s(o, "method").trim().toUpperCase(Locale.ROOT);
      if (method.isEmpty()) {
        method = "GET";
      }
      require(ALLOWED_HTTP_METHODS.contains(method), "HTTP 方法不支持");
      o.addProperty("method", method);
      require(!o.has("headers") || o.get("headers").isJsonObject(), "请求头必须是 JSON 对象");
      o.remove("oracleResponse");
      o.remove("gaussResponse");
      putApiDirect(o);
      return o;
    }

    if ("cases".equals(type)) {
      require(!s(o, "name").trim().isEmpty(), "请填写测试项名称");
      require(!o.has("params") || o.get("params").isJsonObject(), "参数必须是 JSON 对象");
      o.remove("confirmWrite");
      o.remove("confirmRisk");
      o.remove("commit");
      String existingId = s(o, "id").trim();
      String expectedVersion = s(o, "expectedVersion").trim();
      String prevUpdatedAt = s(o, "updatedAt").trim();
      o.remove("expectedVersion");
      if (!existingId.isEmpty() && (!expectedVersion.isEmpty() || !prevUpdatedAt.isEmpty())) {
        if (!expectedVersion.isEmpty()) {
          TestCaseEntity current = testCaseMapper.findById(existingId);
          require(current != null, "用例不存在或已被删除，无法保存，请刷新列表");
          String curVer = current.getUpdatedAt() == null ? "" : current.getUpdatedAt().trim();
          require(
              curVer.isEmpty() || expectedVersion.equals(curVer),
              "用例已被其他操作修改，请刷新后重试");
        }
        String ts = now();
        trackContent(getItem("cases", existingId), o, ts);
        o.addProperty("id", existingId);
        o.addProperty("updatedAt", ts);
        TestCaseEntity entity =
            new TestCaseEntity(
                existingId,
                null,
                G_COMPACT.toJson(o),
                s(o, "service"),
                s(o, "status"),
                b(o, "pending"),
                s(o, "group"),
                s(o, "scanId"),
                ts);
        require(testCaseMapper.update(entity) == 1, "用例不存在或已被删除，无法保存，请刷新列表");
        return o;
      }
      putCaseDirect(o);
      return o;
    }

    if ("sources".equals(type)) {
      String name = s(o, "name").trim();
      String url = s(o, "url").trim();
      String driver = s(o, "driver").trim();
      String role = s(o, "role").trim();
      require(!name.isEmpty(), "请填写数据源名称");
      require(url.startsWith("jdbc:"), "请填写以 jdbc: 开头的连接串");
      require(!driver.isEmpty(), "请选择已上传的驱动");
      require(driverMapper.findById(driver) != null, "记录不存在: drivers");

      String existingId = s(o, "id").trim();
      DataSourceEntity existing = null;
      if (!existingId.isEmpty()) {
        existing = dataSourceMapper.findById(existingId);
        require(existing != null, "记录不存在: sources");
      }
      String pass = s(o, "password");
      String encrypted;
      if (!pass.isEmpty()) {
        encrypted = cryptoService.encrypt(pass);
      } else if (existing != null) {
        encrypted = existing.getEncryptedPassword() == null ? "" : existing.getEncryptedPassword();
      } else {
        encrypted = "";
      }
      o.remove("password");
      o.remove("encrypted");

      String itemId = existingId.isEmpty() ? id() : existingId;
      o.addProperty("id", itemId);
      DataSourceEntity entity =
          new DataSourceEntity(
              itemId,
              name,
              driver,
              role,
              url,
              s(o, "user"),
              encrypted,
              now());
      String schema = s(o, "schema").trim();
      if (!o.has("schema") && existing != null && existing.getSchemaName() != null) {
        schema = existing.getSchemaName();
      }
      JdbcConnectionManager.validateSchema(schema);
      entity.setSchemaName(schema);
      if (dataSourceMapper.update(entity) == 0) {
        dataSourceMapper.insert(entity);
      }
      jdbcConnectionManager.evictSource(itemId);
      return toSourceJson(entity, false);
    }

    if ("presets".equals(type)) {
      String scope = s(o, "scope").trim();
      require(!scope.isEmpty(), "请填写预设作用域");
      require(!o.has("params") || o.get("params").isJsonObject(), "参数必须是 JSON 对象");
      String itemId = s(o, "id").trim().isEmpty() ? id() : s(o, "id").trim();
      o.addProperty("id", itemId);
      o.addProperty("scope", scope);
      PresetEntity entity =
          new PresetEntity(itemId, scope, G_COMPACT.toJson(obj(o, "params")));
      if (presetMapper.update(entity) == 0) {
        presetMapper.insert(entity);
      }
      return toPresetJson(entity);
    }

    throw new IllegalArgumentException("类型不支持");
  }

  private static void validateHttpBaseUrl(String base) {
    if (base == null || base.isEmpty()) {
      return;
    }
    java.net.URI uri;
    try {
      uri = java.net.URI.create(base);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("请填写合法的 http:// 或 https:// 服务地址");
    }
    require(
        ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
            && uri.getHost() != null
            && uri.getUserInfo() == null
            && uri.getQuery() == null
            && uri.getFragment() == null,
        "请填写不含凭据、参数或锚点的 HTTP 服务地址");
  }

  @Transactional
  public int deleteCases(JsonArray ids) {
    LinkedHashSet<String> selected = new LinkedHashSet<String>();
    for (JsonElement item : ids) {
      require(item != null && item.isJsonPrimitive() && item.getAsJsonPrimitive().isString()
          && !item.getAsString().trim().isEmpty(), "用例编号无效");
      selected.add(item.getAsString());
    }
    require(!selected.isEmpty(), "请选择用例");
    for (String cid : selected) {
      require(testCaseMapper.deleteById(cid) == 1, "部分用例已变更，本次未删除，请刷新");
    }
    return selected.size();
  }

  @Transactional
  public void deleteItem(String type, String id) {
    require(DELETABLE_TYPES.contains(type), "无效类型");
    require(id != null && !id.trim().isEmpty(), "缺少记录 ID");

    if ("drivers".equals(type)) {
      require(dataSourceMapper.countByDriverId(id) == 0, "驱动仍被数据源引用");
      DriverEntity existing = driverMapper.findById(id);
      require(existing != null, "记录不存在: drivers");
      require(
          !JdbcConnectionManager.BUILTIN_CLASSPATH_FILE.equals(existing.getFileName()),
          "内置驱动不可删除");
      jdbcConnectionManager.evictDriver(id);
      require(driverMapper.deleteById(id) > 0, "记录不存在: drivers");
      if (existing.getFileName() != null && !existing.getFileName().isEmpty()) {
        deleteDriverJarQuietly(existing.getFileName());
      }
      return;
    }

    if ("sources".equals(type)) {
      if (testCaseMapper.countBySourceId(id) > 0) {
        for (TestCaseEntity cEntity : testCaseMapper.findBySourceIdLike(id)) {
          JsonObject c = parse(cEntity.getPayloadJson());
          require(
              !s(c, "source").equals(id) && !s(c, "target").equals(id),
              "数据源仍被 SQL 用例引用，请先调整用例");
        }
      }
      require(repoMapper.countBySourceOrTarget(id) == 0, "数据源仍被微服务引用");
      require(dataSourceMapper.deleteById(id) > 0, "记录不存在: sources");
      jdbcConnectionManager.removeSource(id);
      return;
    }

    if ("repos".equals(type)) {
      require(repoMapper.deleteById(id) > 0, "记录不存在: repos");
      return;
    }
    if ("cases".equals(type)) {
      require(testCaseMapper.deleteById(id) > 0, "记录不存在: cases");
      return;
    }
    if ("runs".equals(type)) {
      require(testRunMapper.deleteById(id) > 0, "记录不存在: runs");
      return;
    }
    if ("apis".equals(type)) {
      require(apiCaseMapper.deleteById(id) > 0, "记录不存在: apis");
      return;
    }
    if ("presets".equals(type)) {
      require(presetMapper.deleteById(id) > 0, "记录不存在: presets");
    }
  }

  @Transactional
  public JsonObject uploadDriver(
      String name, String clazz, String nameEncoding, boolean trusted, byte[] jarBytes) {
    String decodedName = name;
    if ("uri".equals(nameEncoding) && decodedName != null) {
      try {
        decodedName = URLDecoder.decode(decodedName, "UTF-8");
      } catch (Exception e) {
        throw new IllegalArgumentException("驱动文件名解码失败");
      }
    }
    require(
        decodedName != null && decodedName.toLowerCase(Locale.ROOT).endsWith(".jar"), "请选择 JAR");
    require(jarBytes != null && jarBytes.length > 0, "请选择 JAR");
    require(jarBytes.length <= MAX_DRIVER_BYTES, "内容超过限制");

    String uid = id();
    String fileName = uid + ".jar";
    Path driversDir = properties.getRootPath().resolve("drivers").normalize();
    Path jarPath = driversDir.resolve(fileName).normalize();
    String resolvedClass = clazz == null ? "" : clazz.trim();

    try {
      Files.createDirectories(driversDir);
      Files.write(jarPath, jarBytes);

      try (JarFile jf = new JarFile(jarPath.toFile())) {
        if (resolvedClass.isEmpty()) {
          JarEntry spi = jf.getJarEntry("META-INF/services/java.sql.Driver");
          if (spi != null) {
            String spiContent = readBoundedString(jf.getInputStream(spi), 4096);
            if (spiContent.startsWith("\uFEFF")) {
              spiContent = spiContent.substring(1);
            }
            for (String line : spiContent.split("\\r?\\n")) {
              int commentIdx = line.indexOf('#');
              String candidate = commentIdx >= 0 ? line.substring(0, commentIdx) : line;
              String trimmed = candidate.trim();
              if (!trimmed.isEmpty()) {
                resolvedClass = trimmed;
                break;
              }
            }
          }
        }
        require(!resolvedClass.isEmpty(), "请输入 JDBC Driver 类名");
        require(
            jf.getJarEntry(resolvedClass.replace('.', '/') + ".class") != null,
            "JAR 中未发现指定驱动类");
      }

      DriverEntity entity = new DriverEntity(uid, decodedName, resolvedClass, fileName, now());
      driverMapper.insert(entity);
      return toDriverJson(entity);
    } catch (RuntimeException e) {
      safeDeleteFile(jarPath);
      throw e;
    } catch (Exception e) {
      safeDeleteFile(jarPath);
      throw new IllegalArgumentException("无法解析驱动 JAR: " + e.getMessage(), e);
    }
  }

  @Transactional
  public void persistRun(JsonObject fullRun, JsonObject summaryRun) {
    require(fullRun != null && summaryRun != null, "执行记录不能为空");
    String runId = s(fullRun, "id");
    if (runId.isEmpty()) {
      runId = s(summaryRun, "id");
    }
    if (runId.isEmpty()) {
      runId = id();
    }
    fullRun.addProperty("id", runId);
    summaryRun.addProperty("id", runId);
    summaryRun.addProperty("stored", true);

    String caseId = !s(fullRun, "caseId").isEmpty() ? s(fullRun, "caseId") : s(summaryRun, "caseId");
    String batchId = !s(fullRun, "batch").isEmpty() ? s(fullRun, "batch") : s(summaryRun, "batch");
    String createdAt = s(fullRun, "time").isEmpty() ? now() : s(fullRun, "time");
    String service =
        safeColumnStr(
            !s(summaryRun, "service").isEmpty() ? s(summaryRun, "service") : s(fullRun, "service"),
            256);
    String status =
        safeColumnStr(
            !s(summaryRun, "status").isEmpty() ? s(summaryRun, "status") : s(fullRun, "status"),
            128);
    boolean passed = computeRunPassed(summaryRun, fullRun);

    TestRunEntity entity =
        new TestRunEntity(
            runId,
            null,
            caseId,
            batchId,
            G_COMPACT.toJson(summaryRun),
            G_COMPACT.toJson(fullRun),
            createdAt,
            service,
            status,
            Boolean.valueOf(passed));
    if (testRunMapper.update(entity) == 0) {
      testRunMapper.insert(entity);
    }
  }

  public JsonObject getFullRun(String runId) {
    require(runId != null && !runId.isEmpty(), "记录不存在: runs");
    TestRunEntity entity = testRunMapper.findById(runId);
    require(entity != null, "记录不存在: runs");
    return parse(entity.getDetailJson());
  }

  public List<JsonObject> getFullRunsByIds(Collection<String> ids) {
    List<TestRunEntity> entities;
    if (ids == null) {
      entities = testRunMapper.findAllFull();
    } else if (ids.isEmpty()) {
      return Collections.emptyList();
    } else if (ids.size() <= 500) {
      entities = testRunMapper.findByIds(ids);
    } else {
      List<String> idList = new ArrayList<String>(ids);
      entities = new ArrayList<TestRunEntity>(idList.size());
      int chunkSize = 500;
      for (int i = 0; i < idList.size(); i += chunkSize) {
        List<String> chunk = idList.subList(i, Math.min(i + chunkSize, idList.size()));
        List<TestRunEntity> part = testRunMapper.findByIds(chunk);
        if (part != null) {
          entities.addAll(part);
        }
      }
    }
    if (entities == null || entities.isEmpty()) {
      return Collections.emptyList();
    }
    List<JsonObject> result = new ArrayList<JsonObject>(entities.size());
    for (TestRunEntity entity : entities) {
      if (entity != null && entity.getDetailJson() != null) {
        result.add(parse(entity.getDetailJson()));
      }
    }
    return result;
  }

  /**
   * 批量查询完整运行记录并按 runId 映射（合并 summary_json 与 detail_json），消除 N+1 CLOB 读取。
   */
  public Map<String, JsonObject> getFullRunMapByIds(Collection<String> ids) {
    if (ids == null || ids.isEmpty()) {
      return Collections.emptyMap();
    }
    LinkedHashSet<String> uniqueIds = new LinkedHashSet<String>();
    for (String runId : ids) {
      if (runId != null) {
        String trimmed = runId.trim();
        if (!trimmed.isEmpty()) {
          uniqueIds.add(trimmed);
        }
      }
    }
    if (uniqueIds.isEmpty()) {
      return Collections.emptyMap();
    }
    List<String> idList = new ArrayList<String>(uniqueIds);
    Map<String, JsonObject> result = new LinkedHashMap<String, JsonObject>(idList.size() * 2);
    int chunkSize = 500;
    for (int i = 0; i < idList.size(); i += chunkSize) {
      List<String> chunk = idList.subList(i, Math.min(i + chunkSize, idList.size()));
      List<TestRunEntity> rows = testRunMapper.findByIds(chunk);
      if (rows == null) {
        continue;
      }
      for (TestRunEntity entity : rows) {
        if (entity == null || entity.getId() == null || entity.getId().isEmpty()) {
          continue;
        }
        JsonObject merged = new JsonObject();
        if (entity.getSummaryJson() != null && !entity.getSummaryJson().isEmpty()) {
          merge(merged, parse(entity.getSummaryJson()));
        }
        if (entity.getDetailJson() != null && !entity.getDetailJson().isEmpty()) {
          merge(merged, parse(entity.getDetailJson()));
        }
        if (!merged.has("id") || s(merged, "id").isEmpty()) {
          merged.addProperty("id", entity.getId());
        }
        result.put(entity.getId(), merged);
      }
    }
    return result;
  }

  /**
   * 查询每个用例最新一条（seq 最大）执行摘要，按 seq 倒序排列。
   */
  public List<JsonObject> listLatestRunSummariesPerCase() {
    List<TestRunEntity> entities = testRunMapper.findLatestSummaryPerCase();
    if (entities == null || entities.isEmpty()) {
      return Collections.emptyList();
    }
    List<JsonObject> result = new ArrayList<JsonObject>(entities.size());
    for (TestRunEntity entity : entities) {
      if (entity != null && entity.getSummaryJson() != null && !entity.getSummaryJson().isEmpty()) {
        result.add(parse(entity.getSummaryJson()));
      }
    }
    return result;
  }

  /**
   * 按微服务过滤查询每个用例最新一条（seq 最大）执行摘要，按 seq 倒序排列（SQL 下推 service 过滤）。
   */
  public List<JsonObject> listLatestRunSummariesPerCaseByService(String service) {
    ensureRunIndexMetaBackfilled();
    String cleanService = trimToNull(service);
    List<TestRunEntity> entities =
        cleanService == null
            ? testRunMapper.findLatestSummaryPerCase()
            : testRunMapper.findLatestSummaryPerCaseByService(cleanService);
    if (entities == null || entities.isEmpty()) {
      return Collections.emptyList();
    }
    List<JsonObject> result = new ArrayList<JsonObject>(entities.size());
    for (TestRunEntity entity : entities) {
      if (entity != null && entity.getSummaryJson() != null && !entity.getSummaryJson().isEmpty()) {
        result.add(parse(entity.getSummaryJson()));
      }
    }
    return result;
  }

  /**
   * 供 MCP analyze_failed_cases 使用的 SQL 下推查询：仅返回每个用例最新且未通过（passed=FALSE 或 NULL）的摘要，
   * 跳过全部已通过用例，且返回包装对象（空结果不为 null，防止上层误判并回退全表扫描）。
   */
  public JsonObject queryLatestFailedRunsForMcp(String service) {
    ensureRunIndexMetaBackfilled();
    String cleanService = trimToNull(service);
    List<TestRunEntity> entities = testRunMapper.findLatestFailedSummaryPerCase(cleanService);
    JsonArray items = new JsonArray();
    if (entities != null) {
      for (TestRunEntity entity : entities) {
        if (entity != null && entity.getSummaryJson() != null && !entity.getSummaryJson().isEmpty()) {
          items.add(parse(entity.getSummaryJson()));
        }
      }
    }
    return jo("items", items);
  }

  /**
   * 供 MCP export_test_report 使用的轻量 ID 存在性检查（返回包装对象，真实结果恒非 null，避免空匹配时触发全表扫描）。
   */
  public JsonObject checkExistingRunIds(Collection<String> ids) {
    Set<String> found = findExistingRunIds(ids);
    JsonArray arrIds = new JsonArray();
    if (found != null) {
      for (String idVal : found) {
        arrIds.add(idVal);
      }
    }
    return jo("ids", arrIds);
  }

  /**
   * 供 MCP get_test_results 复用的 SQL 下推过滤、聚合与分页查询（按 seq 倒序）。
   * - summaryOnly=true: 直接在 SQL 层按 status/passed 聚合统计，返回 total/passedCount/emptyCount/reviewCount/failedCount/statusCounts/nextHint
   * - summaryOnly=false: 直接在 SQL 层 COUNT + LIMIT/OFFSET 分页，返回 total/offset/limit/hasMore/items（原始 summary JSON 对象）
   */
  public JsonObject queryRunsForMcp(
      String caseId,
      String batchId,
      String service,
      String status,
      boolean onlyFailed,
      boolean summaryOnly,
      int offset,
      int limit) {
    ensureRunIndexMetaBackfilled();
    String cleanCaseId = trimToNull(caseId);
    String cleanBatchId = trimToNull(batchId);
    String cleanService = trimToNull(service);
    String cleanStatus = trimToNull(status);
    int safeOffset = Math.max(0, offset);
    int safeLimit = limit <= 0 ? 20 : Math.min(limit, 1000);

    if (summaryOnly) {
      List<Map<String, Object>> rows =
          testRunMapper.aggregateStatusCountsForMcp(
              cleanCaseId, cleanBatchId, cleanService, cleanStatus, onlyFailed);
      Map<String, Integer> statusCounts = new LinkedHashMap<String, Integer>();
      int total = 0;
      int passedCount = 0;
      int emptyCount = 0;
      int reviewCount = 0;
      int failedCount = 0;
      if (rows != null) {
        for (Map<String, Object> row : rows) {
          if (row == null) {
            continue;
          }
          String st = mapString(row, "status");
          int cnt = mapInt(row, "cnt");
          int passedCnt =
              row.containsKey("passedCnt") ? mapInt(row, "passedCnt") : mapInt(row, "passed_cnt");
          total += cnt;
          String label = st.isEmpty() ? "未知" : st;
          Integer cur = statusCounts.get(label);
          statusCounts.put(label, cur == null ? cnt : cur + cnt);
          if ("空结果一致".equals(st)) {
            emptyCount += cnt;
          } else {
            int clampedPassed = Math.max(0, Math.min(cnt, passedCnt));
            int nonPassed = cnt - clampedPassed;
            passedCount += clampedPassed;
            if (nonPassed > 0) {
              if (st.contains("差异") || st.contains("待确认") || "部分验证".equals(st)) {
                reviewCount += nonPassed;
              } else {
                failedCount += nonPassed;
              }
            }
          }
        }
      }
      return jo(
          "total", total,
          "passedCount", passedCount,
          "emptyCount", emptyCount,
          "reviewCount", reviewCount,
          "failedCount", failedCount,
          "statusCounts", statusCounts,
          "nextHint",
              (reviewCount + failedCount) > 0
                  ? "可调 analyze_failed_cases(view='clusters') 聚合分析失败与差异根因"
                  : "所有匹配记录均已通过");
    }

    int total =
        testRunMapper.countSummariesForMcp(
            cleanCaseId, cleanBatchId, cleanService, cleanStatus, onlyFailed);
    JsonArray items = new JsonArray();
    if (total > 0 && safeOffset < total) {
      List<TestRunEntity> rows =
          testRunMapper.findSummariesForMcp(
              cleanCaseId,
              cleanBatchId,
              cleanService,
              cleanStatus,
              onlyFailed,
              safeOffset,
              safeLimit);
      if (rows != null) {
        for (TestRunEntity row : rows) {
          if (row != null && row.getSummaryJson() != null && !row.getSummaryJson().isEmpty()) {
            items.add(parse(row.getSummaryJson()));
          }
        }
      }
    }
    JsonObject out = buildPage(total, safeOffset, safeLimit, items);
    if (total == 0) {
      out.addProperty("nextHint", "没有匹配记录。请检查筛选条件，查询草稿请用 draftId 执行并查看结果");
    }
    return out;
  }

  private void ensureRunIndexMetaBackfilled() {
    if (runIndexMetaBackfilled.get()) {
      return;
    }
    synchronized (runIndexBackfillLock) {
      if (runIndexMetaBackfilled.get()) {
        return;
      }
      backfillMissingRunIndexMeta();
      runIndexMetaBackfilled.set(true);
    }
  }

  private void backfillMissingRunIndexMeta() {
    int totalUpdated = 0;
    while (true) {
      List<TestRunEntity> missing = testRunMapper.findRunsMissingIndexMeta(500);
      if (missing == null || missing.isEmpty()) {
        break;
      }
      int batchUpdated = 0;
      for (TestRunEntity row : missing) {
        if (row == null || row.getId() == null || row.getId().isEmpty()) {
          continue;
        }
        JsonObject summary =
            (row.getSummaryJson() == null || row.getSummaryJson().isEmpty())
                ? new JsonObject()
                : parse(row.getSummaryJson());
        String svc = safeColumnStr(s(summary, "service"), 256);
        String st = safeColumnStr(s(summary, "status"), 128);
        boolean passed = computeRunPassed(summary, null);
        batchUpdated +=
            testRunMapper.updateIndexMeta(row.getId(), svc, st, Boolean.valueOf(passed));
      }
      totalUpdated += batchUpdated;
      if (batchUpdated == 0 || missing.size() < 500) {
        break;
      }
    }
    if (totalUpdated > 0) {
      log.info("Backfilled service/status/passed index metadata for {} legacy test_runs rows", totalUpdated);
    }
  }

  private static boolean isPassRunStatus(String status) {
    return "执行通过".equals(status)
        || "测试通过".equals(status)
        || "响应一致".equals(status)
        || "空结果一致".equals(status);
  }

  private static boolean computeRunPassed(JsonObject summaryRun, JsonObject fullRun) {
    JsonObject primary = summaryRun != null ? summaryRun : fullRun;
    if (primary == null) {
      return false;
    }
    String st =
        !s(primary, "status").isEmpty()
            ? s(primary, "status")
            : (fullRun == null ? "" : s(fullRun, "status"));
    String diff =
        !s(primary, "difference").isEmpty()
            ? s(primary, "difference")
            : (fullRun == null ? "" : s(fullRun, "difference"));
    String rawErr = !s(primary, "error").isEmpty() ? s(primary, "error") : s(primary, "brief");
    if (rawErr.isEmpty() && fullRun != null) {
      rawErr = !s(fullRun, "error").isEmpty() ? s(fullRun, "error") : s(fullRun, "brief");
    }
    return isPassRunStatus(st) && rawErr.isEmpty() && McpSanitizer.isPassDifference(diff);
  }

  private static String safeColumnStr(String val, int maxLen) {
    if (val == null) {
      return "";
    }
    return val.length() <= maxLen ? val : val.substring(0, maxLen);
  }

  private static String mapString(Map<String, Object> m, String key) {
    Object v = m.get(key);
    return v == null ? "" : String.valueOf(v);
  }

  private static int mapInt(Map<String, Object> m, String key) {
    Object v = m.get(key);
    if (v instanceof Number) {
      return ((Number) v).intValue();
    }
    if (v == null) {
      return 0;
    }
    try {
      return Integer.parseInt(String.valueOf(v));
    } catch (Exception e) {
      return 0;
    }
  }

  /**
   * 分页查询测试批次（按最新批次倒序）。
   */
  public List<JsonObject> listBatches(int limit, int offset) {
    List<BatchEntity> all = batchMapper.findAll();
    if (all == null || all.isEmpty()) {
      return Collections.emptyList();
    }
    int safeOffset = Math.max(0, offset);
    int safeLimit = limit <= 0 ? 50 : Math.min(limit, 1000);
    int total = all.size();
    if (safeOffset >= total) {
      return Collections.emptyList();
    }
    int end = Math.min(total, safeOffset + safeLimit);
    List<JsonObject> result = new ArrayList<JsonObject>(end - safeOffset);
    for (int i = safeOffset; i < end; i++) {
      result.add(toBatchJson(all.get(total - 1 - i)));
    }
    return result;
  }

  /**
   * 支持关键词过滤与分页的测试批次查询（按最新批次倒序）。
   */
  public JsonObject queryBatches(String keyword, int offset, int limit) {
    List<BatchEntity> all = batchMapper.findAll();
    int safeOffset = Math.max(0, offset);
    int safeLimit = limit <= 0 ? 20 : Math.min(limit, 1000);
    if (all == null || all.isEmpty()) {
      return buildPage(0, safeOffset, safeLimit, new JsonArray());
    }
    String cleanKeyword = trimToNull(keyword);
    String kwLower = cleanKeyword == null ? null : cleanKeyword.toLowerCase(Locale.ROOT);
    int total = 0;
    JsonArray items = new JsonArray();
    for (int i = all.size() - 1; i >= 0; i--) {
      BatchEntity entity = all.get(i);
      if (entity == null) {
        continue;
      }
      if (kwLower != null) {
        String idVal = entity.getId() == null ? "" : entity.getId().toLowerCase(Locale.ROOT);
        String nameVal = entity.getName() == null ? "" : entity.getName().toLowerCase(Locale.ROOT);
        String noteVal = entity.getNote() == null ? "" : entity.getNote().toLowerCase(Locale.ROOT);
        if (!idVal.contains(kwLower) && !nameVal.contains(kwLower) && !noteVal.contains(kwLower)) {
          continue;
        }
      }
      if (total >= safeOffset && items.size() < safeLimit) {
        items.add(toBatchJson(entity));
      }
      total++;
    }
    return buildPage(total, safeOffset, safeLimit, items);
  }

  @Transactional
  public void createBatch(String id, String name, String note, String time) {
    String batchId = (id == null || id.isEmpty()) ? id() : id;
    String batchTime = (time == null || time.isEmpty()) ? now() : time;
    BatchEntity entity =
        new BatchEntity(
            batchId, null, name == null ? "" : name, note == null ? "" : note, batchTime);
    if (batchMapper.update(entity) == 0) {
      batchMapper.insert(entity);
    }
  }

  @Transactional
  public void updateBatch(String id, String name, String note) {
    BatchEntity existing = batchMapper.findById(id);
    require(existing != null, "记录不存在: batches");
    existing.setName(name == null ? "" : name);
    existing.setNote(note == null ? "" : note);
    batchMapper.update(existing);
  }

  public String getBatchLabel(String batchId) {
    if (batchId == null || batchId.isEmpty()) {
      return "单次";
    }
    BatchEntity batch = batchMapper.findById(batchId);
    if (batch == null) {
      return "单次";
    }
    String name = batch.getName() == null ? "" : batch.getName();
    String note = batch.getNote() == null ? "" : batch.getNote();
    return name + " " + note;
  }

  public JsonObject getPresetDefaults(JsonObject testCase) {
    JsonObject out = new JsonObject();
    if (presetMapper == null) {
      return out;
    }
    String repoId = testCase == null ? "" : s(testCase, "repoId").trim();
    String project = testCase == null ? "" : s(testCase, "project").trim();
    String serviceName = testCase == null ? "" : s(testCase, "service").trim();

    if (repoMapper != null) {
      RepoEntity repo = null;
      if (!repoId.isEmpty()) {
        repo = repoMapper.findById(repoId);
      } else if (!serviceName.isEmpty()) {
        List<RepoEntity> repos = repoMapper.findAll();
        if (repos != null) {
          for (RepoEntity candidate : repos) {
            if (candidate != null
                && candidate.getName() != null
                && serviceName.equals(candidate.getName().trim())) {
              repo = candidate;
              if (candidate.getId() != null) {
                repoId = candidate.getId().trim();
              }
              break;
            }
          }
        }
      }
      if (repo != null) {
        if (project.isEmpty() && repo.getProject() != null) {
          project = repo.getProject().trim();
        }
        if (serviceName.isEmpty() && repo.getName() != null) {
          serviceName = repo.getName().trim();
        }
      }
    }

    String mapperFullName = "";
    String mapperSimpleName = "";
    if (testCase != null) {
      String explicitMapper = stripMapperExt(s(testCase, "mapper").trim());
      if (!explicitMapper.isEmpty()) {
        if (explicitMapper.indexOf('.') >= 0) {
          mapperFullName = explicitMapper;
          mapperSimpleName = explicitMapper.substring(explicitMapper.lastIndexOf('.') + 1);
        } else {
          mapperSimpleName = explicitMapper;
        }
      }

      String caseName = s(testCase, "name").trim();
      if (!caseName.isEmpty()) {
        int sepIdx = caseName.indexOf(" · ");
        if (sepIdx > 0) {
          caseName = caseName.substring(0, sepIdx).trim();
        }
        int wsIdx = -1;
        for (int i = 0; i < caseName.length(); i++) {
          if (Character.isWhitespace(caseName.charAt(i))) {
            wsIdx = i;
            break;
          }
        }
        if (wsIdx > 0) {
          caseName = caseName.substring(0, wsIdx);
        }
        String inferred = "";
        int hashIdx = caseName.indexOf('#');
        if (hashIdx > 0) {
          inferred = stripMapperExt(caseName.substring(0, hashIdx).trim());
        } else {
          int lastDot = caseName.lastIndexOf('.');
          if (lastDot > 0) {
            inferred = stripMapperExt(caseName.substring(0, lastDot).trim());
          }
        }
        if (!inferred.isEmpty()) {
          if (inferred.indexOf('.') >= 0) {
            if (mapperFullName.isEmpty()) {
              mapperFullName = inferred;
            }
            if (mapperSimpleName.isEmpty()) {
              mapperSimpleName = inferred.substring(inferred.lastIndexOf('.') + 1);
            }
          } else if (mapperSimpleName.isEmpty()) {
            mapperSimpleName = inferred;
          }
        }
      }

      if (mapperSimpleName.isEmpty()) {
        String casePath = s(testCase, "path").trim();
        if (!casePath.isEmpty()) {
          int slash = Math.max(casePath.lastIndexOf('/'), casePath.lastIndexOf('\\'));
          String baseName = slash >= 0 ? casePath.substring(slash + 1) : casePath;
          String lowerBase = baseName.toLowerCase(Locale.ROOT);
          if (lowerBase.endsWith(".xml") || lowerBase.endsWith(".java")) {
            String stripped = stripMapperExt(baseName);
            if (!stripped.isEmpty()) {
              mapperSimpleName = stripped;
            }
          }
        }
      }
    }

    LinkedHashSet<String> scopes = new LinkedHashSet<String>();
    scopes.add("global");
    if (!project.isEmpty()) {
      scopes.add("project:" + project);
    }
    if (!repoId.isEmpty()) {
      scopes.add("repo:" + repoId);
    }
    if (!serviceName.isEmpty()) {
      scopes.add("service:" + serviceName);
      scopes.add(serviceName);
      if (!mapperSimpleName.isEmpty()) {
        scopes.add(serviceName + ":" + mapperSimpleName);
      }
      if (!mapperFullName.isEmpty() && !mapperFullName.equals(mapperSimpleName)) {
        scopes.add(serviceName + ":" + mapperFullName);
      }
    }

    for (String scope : scopes) {
      List<PresetEntity> matched = presetMapper.findByScope(scope);
      if (matched == null) {
        continue;
      }
      for (PresetEntity preset : matched) {
        if (preset != null && preset.getParamsJson() != null && !preset.getParamsJson().isEmpty()) {
          merge(out, parse(preset.getParamsJson()));
        }
      }
    }
    return out;
  }

  private static String stripMapperExt(String value) {
    if (value == null || value.isEmpty()) {
      return "";
    }
    String lower = value.toLowerCase(Locale.ROOT);
    if (lower.endsWith(".xml")) {
      return value.substring(0, value.length() - 4);
    }
    if (lower.endsWith(".java")) {
      return value.substring(0, value.length() - 5);
    }
    return value;
  }

  public JsonArray addScannedCases(final JsonArray casesList) {
    final JsonArray inserted = new JsonArray();
    if (casesList == null || casesList.size() == 0) {
      return inserted;
    }
    synchronized (scanImportLock) {
      if (transactionTemplate != null) {
        transactionTemplate.execute(
            new TransactionCallbackWithoutResult() {
              @Override
              protected void doInTransactionWithoutResult(TransactionStatus status) {
                doAddScannedCases(casesList, inserted);
              }
            });
      } else {
        doAddScannedCases(casesList, inserted);
      }
    }
    return inserted;
  }

  private void doAddScannedCases(JsonArray casesList, JsonArray inserted) {
    Set<String> seenIds = new HashSet<String>();
    Map<String, List<JsonObject>> groupHistoryCache = new HashMap<String, List<JsonObject>>();
    for (JsonElement element : casesList) {
      if (element == null || !element.isJsonObject()) {
        continue;
      }
      JsonObject c = element.getAsJsonObject().deepCopy();
      if (s(c, "id").isEmpty()) {
        c.addProperty("id", id());
      }
      String cid = s(c, "id");
      if (seenIds.contains(cid)) {
        continue;
      }
      String group = s(c, "group");
      boolean exists = false;
      List<JsonObject> groupParams = Collections.emptyList();
      if (!group.isEmpty()) {
        List<JsonObject> cached = groupHistoryCache.get(group);
        if (cached == null) {
          cached = new ArrayList<JsonObject>();
          List<TestCaseEntity> groupRows = testCaseMapper.findByGroupKey(group);
          if (groupRows != null) {
            for (TestCaseEntity row : groupRows) {
              if (row == null) {
                continue;
              }
              if (row.getId() != null && !row.getId().isEmpty()) {
                seenIds.add(row.getId());
                if (cid.equals(row.getId())) {
                  exists = true;
                }
              }
              if (row.getPayloadJson() != null && !row.getPayloadJson().isEmpty()) {
                JsonObject old = parse(row.getPayloadJson());
                JsonObject oldParams = obj(old, "params");
                if (oldParams.size() > 0 && !cached.contains(oldParams)) {
                  cached.add(oldParams);
                }
              }
            }
          }
          groupHistoryCache.put(group, cached);
        } else if (seenIds.contains(cid)) {
          exists = true;
        }
        groupParams = cached;
      }
      if (!exists && testCaseMapper.findById(cid) != null) {
        exists = true;
        seenIds.add(cid);
      }
      if (!exists) {
        JsonArray history = new JsonArray();
        for (JsonObject hp : groupParams) {
          history.add(hp.deepCopy());
        }
        String sql = s(c, "oldScript") + " " + s(c, "newScript");
        boolean incomplete = s(c, "oldScript").trim().isEmpty() || s(c, "newScript").trim().isEmpty();
        boolean needs = needsParameters(c);
        c.addProperty("pending", incomplete || needs);
        c.addProperty("status", incomplete ? "待人工处理" : needs ? "待 DevAgent 补充" : "待执行");
        c.addProperty("origin", incomplete ? "缺少一侧 SQL" : sql.contains("${") ?
            "核对静态常量或动态片段" : needs ? "尚未取参，请先自动测试或结合业务源码反查" : "无需绑定参数");
        c.add("history", history);
        if (needs && !incomplete && history.size() > 0) {
          c.add("params", history.get(history.size() - 1).deepCopy());
          c.addProperty("status", "历史参数待验证");
        }
        putCaseDirect(c);
        inserted.add(cid);
        seenIds.add(cid);
        if (!group.isEmpty()) {
          JsonObject newParams = obj(c, "params");
          if (newParams.size() > 0 && !groupParams.contains(newParams)) {
            groupParams.add(newParams.deepCopy());
          }
        }
      }
    }
  }

  @Transactional
  public JsonObject reviewCases(JsonArray ids, String decision, String note, boolean ai) {
    require(ids != null && ids.size() > 0 && ids.size() <= 1000, "请选择 1 至 1000 条用例");
    require(java.util.Arrays.asList("待 DevAgent 检查", "已忽略", "原 SQL 异常", "业务未使用", "恢复").contains(decision)
        || (!ai && java.util.Arrays.asList("已确认通过", "确认不通过", "待人工复核").contains(decision)), "不支持此处理状态");
    String safeNote = note == null ? "" : note;
    require(safeNote.length() <= 500, "备注最多 500 字");
    List<String> validIds = new ArrayList<String>(ids.size());
    for (JsonElement el : ids) {
      require(
          el != null
              && el.isJsonPrimitive()
              && el.getAsJsonPrimitive().isString()
              && !el.getAsString().trim().isEmpty(),
          "用例编号无效");
      validIds.add(el.getAsString());
    }
    for (String cid : validIds) {
      JsonObject previous = getItem("cases", cid);
      JsonObject next = previous.deepCopy();
      JsonArray events = com.dbmigration.tester.util.JsonUtil.arr(next, "reviewHistory");
      events.add(jo("time", now(), "by", ai ? "DevAgent" : "网页", "decision", decision, "note", safeNote));
      next.add("reviewHistory", events);
      next.addProperty("review", "恢复".equals(decision) ? "" : decision);
      next.addProperty("reviewNote", safeNote);
      updateCaseParams(previous, next);
    }
    return jo("updated", validIds.size(), "decision", decision);
  }

  public static boolean needsParameters(JsonObject c) {
    String sql = s(c, "oldScript") + " " + s(c, "newScript");
    return sql.contains("#{") || sql.contains("${") || SqlClassifier.stripCommentsAndLiterals(sql).contains("?")
        || sql.matches("(?is).*<(if|when|foreach|bind)\\b.*");
  }

  public static boolean excluded(JsonObject c) {
    return java.util.Arrays.asList("已忽略", "原 SQL 异常", "业务未使用", "已确认通过").contains(s(c, "review"));
  }

  private static void trackContent(JsonObject previous, JsonObject next, String ts) {
    for (String field : new String[]{"params", "oldScript", "newScript", "source", "target"}) {
      if (!java.util.Objects.equals(previous.get(field), next.get(field))) {
        next.addProperty("contentChangedAt", ts);
        next.remove("review");
        next.remove("reviewNote");
        return;
      }
    }
  }

  @Transactional
  public void updateCaseParams(JsonObject previous, JsonObject updated) {
    String cid = s(previous, "id");
    TestCaseEntity stored = testCaseMapper.findById(cid);
    String ts = now();
    JsonObject next = updated == null ? null : updated.deepCopy();
    if (next != null) {
      trackContent(previous, next, ts);
      next.addProperty("updatedAt", ts);
    }
    require(
        stored != null
            && next != null
            && cid.equals(s(next, "id"))
            && G_COMPACT.toJson(parse(stored.getPayloadJson())).equals(G_COMPACT.toJson(previous))
            && testCaseMapper.updateParams(
                    cid,
                    stored.getPayloadJson(),
                    G_COMPACT.toJson(next),
                    b(next, "pending"),
                    s(next, "status"),
                    ts)
                == 1,
        "用例已修改或删除，请重新获取详情");
    updated.addProperty("updatedAt", ts);
  }

  // A run may finish after someone has edited or deleted the case.
  @Transactional
  public boolean markValidated(JsonObject tested) {
    String cid = s(tested, "id");
    if (cid.isEmpty()) {
      return false;
    }
    TestCaseEntity entity = testCaseMapper.findById(cid);
    if (entity == null) {
      return false;
    }
    JsonObject live = parse(entity.getPayloadJson());
    for (String field : new String[] {"source", "target", "oldScript", "newScript"}) {
      if (!s(live, field).equals(s(tested, field))) {
        return false;
      }
    }
    if (!G_COMPACT.toJson(obj(live, "params")).equals(G_COMPACT.toJson(obj(tested, "params")))) {
      return false;
    }
    if (!b(live, "pending") && !s(live, "status").startsWith("历史参数")) {
      return true;
    }
    live.addProperty("pending", false);
    live.addProperty("status", "参数已就绪");
    String ts = now();
    live.addProperty("updatedAt", ts);
    return testCaseMapper.markReady(cid, entity.getPayloadJson(), G_COMPACT.toJson(live), ts) == 1;
  }

  @Transactional
  public void putCaseDirect(JsonObject testCase) {
    require(testCase != null, "用例不能为空");
    String cid = s(testCase, "id");
    if (cid.isEmpty()) {
      cid = id();
      testCase.addProperty("id", cid);
    }
    String ts = now();
    testCase.addProperty("updatedAt", ts);
    TestCaseEntity entity =
        new TestCaseEntity(
            cid,
            null,
            G_COMPACT.toJson(testCase),
            s(testCase, "service"),
            s(testCase, "status"),
            b(testCase, "pending"),
            s(testCase, "group"),
            s(testCase, "scanId"),
            ts);
    if (testCaseMapper.update(entity) == 0) {
      testCaseMapper.insert(entity);
    }
  }

  @Transactional
  public void putApiDirect(JsonObject apiCase) {
    require(apiCase != null, "接口用例不能为空");
    String aid = s(apiCase, "id");
    if (aid.isEmpty()) {
      aid = id();
      apiCase.addProperty("id", aid);
    }
    ApiCaseEntity entity = new ApiCaseEntity(aid, null, G_COMPACT.toJson(apiCase));
    if (apiCaseMapper.update(entity) == 0) {
      apiCaseMapper.insert(entity);
    }
  }

  public JsonObject queryCases(
      String service, String status, String keyword, Boolean pending, int offset, int limit) {
    return queryCases(service, status, keyword, pending, null, offset, limit);
  }

  public JsonObject queryCases(
      String service,
      String status,
      String keyword,
      Boolean pending,
      String filter,
      int offset,
      int limit) {
    return queryCases(service, status, keyword, pending, filter, offset, limit, null);
  }

  public JsonObject queryCases(String service, String status, String keyword, Boolean pending,
      String filter, int offset, int limit, JsonArray importedIds) {
    Set<String> scope = new HashSet<String>();
    if ("imported".equalsIgnoreCase(filter) && importedIds != null) {
      for (JsonElement id : importedIds) {
        if (id.isJsonPrimitive()) scope.add(id.getAsString());
      }
    }
    String cleanService = trimToNull(service);
    String cleanStatus = trimToNull(status);
    String cleanKeyword = trimToNull(keyword);
    String cleanFilter = trimToNull(filter);
    if (cleanFilter != null) {
      cleanFilter = cleanFilter.toLowerCase(Locale.ROOT);
    }
    int safeOffset = Math.max(0, offset);
    int safeLimit = limit <= 0 ? 50 : Math.min(limit, 1000);

    boolean imported = "imported".equals(cleanFilter);
    if (imported && scope.isEmpty()) return buildPage(0, safeOffset, safeLimit, new JsonArray());
    if (imported || "read".equals(cleanFilter) || "ai".equals(cleanFilter) || (cleanFilter != null && cleanFilter.startsWith("review-"))) {
      List<TestCaseEntity> candidates =
          testCaseMapper.queryCasesAll(cleanService, cleanStatus, cleanKeyword, pending);
      List<String> matchedIds = new ArrayList<String>();
      List<JsonObject> matchedPayloads = new ArrayList<JsonObject>();
      for (TestCaseEntity row : candidates) {
        if (imported && !scope.contains(row.getId())) continue;
        JsonObject parsed = parse(row.getPayloadJson());
        if (imported ? true : "read".equals(cleanFilter) ? isSelectSql(s(parsed, "oldScript"))
            : "ai".equals(cleanFilter) ? !excluded(parsed) && (s(parsed, "status").startsWith("待 DevAgent")
                || s(parsed, "review").startsWith("待 DevAgent"))
            : cleanFilter.substring(7).equals(s(parsed, "review").toLowerCase(Locale.ROOT))) {
          matchedIds.add(row.getId());
          matchedPayloads.add(parsed);
        }
      }
      int total = matchedPayloads.size();
      JsonArray items = new JsonArray();
      if (total > 0 && safeOffset < total) {
        int end = Math.min(total, safeOffset + safeLimit);
        List<String> pageCaseIds = matchedIds.subList(safeOffset, end);
        Map<String, JsonObject> latestRuns = findLatestRunsByCaseIds(pageCaseIds);
        for (int i = safeOffset; i < end; i++) {
          JsonObject item = matchedPayloads.get(i);
          JsonObject lastRun = latestRuns.get(matchedIds.get(i));
          if (lastRun != null) {
            item.add("lastRun", lastRun);
          }
          items.add(item);
        }
      }
      return buildPage(total, safeOffset, safeLimit, items);
    }

    if ("fail".equals(cleanFilter) || "delta".equals(cleanFilter) || (cleanFilter != null && cleanFilter.startsWith("run-"))) {
      List<TestCaseEntity> candidates =
          testCaseMapper.queryCasesAll(cleanService, cleanStatus, cleanKeyword, pending);
      if (candidates.isEmpty()) {
        return buildPage(0, safeOffset, safeLimit, new JsonArray());
      }
      List<String> candidateIds = new ArrayList<String>(candidates.size());
      for (TestCaseEntity row : candidates) {
        candidateIds.add(row.getId());
      }
      Map<String, JsonObject> latestRuns = findLatestRunsByCaseIds(candidateIds);
      List<TestCaseEntity> matched = new ArrayList<TestCaseEntity>();
      boolean onlyDelta = "delta".equals(cleanFilter);
      for (TestCaseEntity row : candidates) {
        JsonObject lastRun = latestRuns.get(row.getId());
        boolean hit = cleanFilter.startsWith("run-")
            ? cleanFilter.substring(4).equals(lastRun == null ? "未执行" : s(lastRun, "status")) : onlyDelta
                ? (lastRun != null && s(lastRun, "difference").contains("差异"))
                : isFailOrPendingRun(lastRun);
        if (hit) {
          matched.add(row);
        }
      }
      int total = matched.size();
      JsonArray items = new JsonArray();
      if (total > 0 && safeOffset < total) {
        int end = Math.min(total, safeOffset + safeLimit);
        for (int i = safeOffset; i < end; i++) {
          TestCaseEntity row = matched.get(i);
          JsonObject item = parse(row.getPayloadJson());
          JsonObject lastRun = latestRuns.get(row.getId());
          if (lastRun != null) {
            item.add("lastRun", lastRun);
          }
          items.add(item);
        }
      }
      return buildPage(total, safeOffset, safeLimit, items);
    }

    String effectiveStatus = cleanStatus;
    Boolean effectivePending = pending;
    if ("ready".equals(cleanFilter)) {
      if (effectiveStatus == null) {
        effectiveStatus = "参数已就绪";
      } else if (!"参数已就绪".toLowerCase(Locale.ROOT).contains(effectiveStatus.toLowerCase(Locale.ROOT))) {
        return buildPage(0, safeOffset, safeLimit, new JsonArray());
      }
    } else if ("pending".equals(cleanFilter)) {
      if (Boolean.FALSE.equals(effectivePending)) {
        return buildPage(0, safeOffset, safeLimit, new JsonArray());
      }
      effectivePending = Boolean.TRUE;
    }

    int total =
        testCaseMapper.countCases(cleanService, effectiveStatus, cleanKeyword, effectivePending);
    JsonArray items = new JsonArray();
    if (total > 0 && safeOffset < total) {
      List<TestCaseEntity> rows =
          testCaseMapper.queryCases(
              cleanService,
              effectiveStatus,
              cleanKeyword,
              effectivePending,
              safeOffset,
              safeLimit);
      List<String> pageCaseIds = new ArrayList<String>(rows.size());
      List<JsonObject> parsedRows = new ArrayList<JsonObject>(rows.size());
      for (TestCaseEntity row : rows) {
        pageCaseIds.add(row.getId());
        parsedRows.add(parse(row.getPayloadJson()));
      }
      Map<String, JsonObject> latestRuns = findLatestRunsByCaseIds(pageCaseIds);
      for (int i = 0; i < rows.size(); i++) {
        JsonObject item = parsedRows.get(i);
        JsonObject lastRun = latestRuns.get(rows.get(i).getId());
        if (lastRun != null) {
          item.add("lastRun", lastRun);
        }
        items.add(item);
      }
    }
    return buildPage(total, safeOffset, safeLimit, items);
  }

  /**
   * 供 MCP get_pending_cases 复用的下推过滤分页查询（按最新用例倒序，避免全表加载 CLOB）。
   * scope 支持：pending（默认）/ ai / all / ready / excluded；
   * kind 支持：SELECT / INSERT / UPDATE / DELETE / MERGE / DML / READ / WRITE / OTHER。
   */
  public JsonObject queryCasesForMcp(
      String service,
      String scope,
      String status,
      String keyword,
      String kind,
      int offset,
      int limit) {
    return queryCasesForMcp(service, scope, status, keyword, kind, null, offset, limit);
  }

  /**
   * 供 MCP get_pending_cases 复用的下推过滤分页查询（支持 hasParams 单遍过滤，消除上层分块扫描）。
   */
  public JsonObject queryCasesForMcp(
      String service,
      String scope,
      String status,
      String keyword,
      String kind,
      Boolean hasParams,
      int offset,
      int limit) {
    String cleanService = trimToNull(service);
    String cleanScope = trimToNull(scope);
    String normalizedScope = cleanScope == null ? "pending" : cleanScope.toLowerCase(Locale.ROOT);
    String cleanStatus = trimToNull(status);
    String cleanKeyword = trimToNull(keyword);
    String cleanKind = trimToNull(kind);
    String normalizedKind = cleanKind == null ? null : cleanKind.toUpperCase(Locale.ROOT);
    int safeOffset = Math.max(0, offset);
    int safeLimit = limit <= 0 ? 20 : Math.min(limit, 1000);

    // scope=all 且无 kind/hasParams 过滤时直接 SQL 层 COUNT + LIMIT/OFFSET 分页（零多余 CLOB 解析）
    if ("all".equals(normalizedScope) && normalizedKind == null && hasParams == null) {
      int total = testCaseMapper.countCases(cleanService, cleanStatus, cleanKeyword, null);
      JsonArray items = new JsonArray();
      if (total > 0 && safeOffset < total) {
        int ascEnd = total - safeOffset;
        int ascStart = Math.max(0, ascEnd - safeLimit);
        int ascLimit = ascEnd - ascStart;
        List<TestCaseEntity> rows =
            testCaseMapper.queryCases(
                cleanService, cleanStatus, cleanKeyword, null, ascStart, ascLimit);
        if (rows != null) {
          for (int i = rows.size() - 1; i >= 0; i--) {
            TestCaseEntity row = rows.get(i);
            if (row != null && row.getPayloadJson() != null) {
              items.add(parse(row.getPayloadJson()));
            }
          }
        }
      }
      return buildPage(total, safeOffset, safeLimit, items);
    }

    // 其余条件先通过 SQL 下推 service/status/keyword/(pending) 缩小候选集，再按最新倒序单遍过滤并切片
    Boolean sqlPending = "ready".equals(normalizedScope) ? Boolean.FALSE : null;
    List<TestCaseEntity> candidates =
        testCaseMapper.queryCasesAll(cleanService, cleanStatus, cleanKeyword, sqlPending);
    if (candidates == null || candidates.isEmpty()) {
      return buildPage(0, safeOffset, safeLimit, new JsonArray());
    }

    int total = 0;
    JsonArray items = new JsonArray();
    for (int i = candidates.size() - 1; i >= 0; i--) {
      TestCaseEntity row = candidates.get(i);
      if (row == null || row.getPayloadJson() == null) {
        continue;
      }
      String payload = row.getPayloadJson();
      // 快速预筛，避免对明显不命中的行执行 Gson CLOB 解析
      if ("ai".equals(normalizedScope)) {
        String rowStatus = row.getStatus();
        if ((rowStatus == null || !rowStatus.startsWith("待 DevAgent"))
            && !payload.contains("待 DevAgent")) {
          continue;
        }
      } else if ("pending".equals(normalizedScope)) {
        String rowStatus = row.getStatus();
        if (!Boolean.TRUE.equals(row.getPending())
            && (rowStatus == null || !rowStatus.startsWith("待 DevAgent"))
            && !payload.contains("待 DevAgent")) {
          continue;
        }
      }
      if (Boolean.TRUE.equals(hasParams)) {
        int pIdx = payload.indexOf("\"params\":");
        if (pIdx < 0) {
          continue;
        }
        if (payload.indexOf("\"params\":", pIdx + 9) < 0
            && (payload.startsWith("{}", pIdx + 9) || payload.startsWith("null", pIdx + 9))) {
          continue;
        }
      }

      JsonObject parsed = parse(payload);
      if (!matchesMcpScope(parsed, normalizedScope)) {
        continue;
      }
      if (hasParams != null) {
        boolean caseHasParams = obj(parsed, "params").size() > 0;
        if (caseHasParams != hasParams.booleanValue()) {
          continue;
        }
      }
      if (normalizedKind != null) {
        String caseKind = classifyCaseSqlKind(s(parsed, "oldScript"), s(parsed, "newScript"));
        if (!matchesCaseKind(caseKind, normalizedKind)) {
          continue;
        }
      }
      if (total >= safeOffset && items.size() < safeLimit) {
        items.add(parsed);
      }
      total++;
    }
    return buildPage(total, safeOffset, safeLimit, items);
  }

  private static boolean matchesMcpScope(JsonObject x, String scope) {
    if ("all".equals(scope)) {
      return true;
    }
    boolean isExcluded = excluded(x);
    if ("excluded".equals(scope)) {
      return isExcluded;
    }
    boolean ai =
        s(x, "status").startsWith("待 DevAgent") || s(x, "review").startsWith("待 DevAgent");
    if ("ai".equals(scope)) {
      return ai && !isExcluded;
    }
    if ("ready".equals(scope)) {
      return !b(x, "pending") && !isExcluded;
    }
    // 默认 pending
    return (b(x, "pending") || ai) && !isExcluded;
  }

  private static String classifyCaseSqlKind(String oldSql, String newSql) {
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
      cleaned = XML_COMMENT_ANY.matcher(cleaned).replaceAll(" ");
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

  private static boolean matchesCaseKind(String caseKind, String filterKind) {
    if ("DML".equals(filterKind) || "WRITE".equals(filterKind)) {
      return "INSERT".equals(caseKind)
          || "UPDATE".equals(caseKind)
          || "DELETE".equals(caseKind)
          || "MERGE".equals(caseKind);
    }
    if ("READ".equals(filterKind) || "SELECT".equals(filterKind)) {
      return "SELECT".equals(caseKind);
    }
    if ("OTHER".equals(filterKind) || "UNKNOWN".equals(filterKind)) {
      return caseKind == null || caseKind.isEmpty();
    }
    return filterKind.equals(caseKind);
  }

  private static JsonObject buildPage(int total, int offset, int limit, JsonArray items) {
    JsonObject out = new JsonObject();
    out.addProperty("total", total);
    out.addProperty("offset", offset);
    out.addProperty("limit", limit);
    out.addProperty("hasMore", offset + items.size() < total);
    out.add("items", items);
    return out;
  }

  private Map<String, JsonObject> findLatestRunsByCaseIds(Collection<String> caseIds) {
    if (caseIds == null || caseIds.isEmpty()) {
      return Collections.emptyMap();
    }
    List<String> uniqueIds = new ArrayList<String>(new LinkedHashSet<String>(caseIds));
    Map<String, JsonObject> result = new HashMap<String, JsonObject>(uniqueIds.size() * 2);
    int chunkSize = 500;
    for (int i = 0; i < uniqueIds.size(); i += chunkSize) {
      List<String> chunk = uniqueIds.subList(i, Math.min(i + chunkSize, uniqueIds.size()));
      List<TestRunEntity> rows = testRunMapper.findLatestSummariesByCaseIds(chunk);
      if (rows != null) {
        for (TestRunEntity row : rows) {
          if (row != null && row.getCaseId() != null && row.getSummaryJson() != null) {
            result.put(row.getCaseId(), parse(row.getSummaryJson()));
          }
        }
      }
    }
    return result;
  }

  private static boolean isSelectSql(String sql) {
    if (sql == null || sql.isEmpty()) {
      return false;
    }
    String current = sql;
    String prev;
    do {
      prev = current;
      current = current.trim();
      current = LEADING_SCRIPT_TAG.matcher(current).replaceFirst("");
      current = LEADING_BLOCK_COMMENT.matcher(current).replaceFirst("");
      current = LEADING_LINE_COMMENT.matcher(current).replaceFirst("");
      current = LEADING_XML_COMMENT.matcher(current).replaceFirst("");
    } while (!current.equals(prev));

    if (SELECT_START.matcher(current).find()) {
      return true;
    }
    if (WITH_START.matcher(current).find()) {
      String withoutXmlComments = XML_COMMENT_ANY.matcher(current).replaceAll(" ");
      String cleaned = SqlClassifier.stripCommentsAndLiterals(withoutXmlComments);
      return SELECT_WORD.matcher(cleaned).find() && !WRITE_WORD.matcher(cleaned).find();
    }
    return false;
  }

  private static boolean isFailOrPendingRun(JsonObject run) {
    if (run == null) {
      return false;
    }
    return FAIL_OR_PENDING_STATUS.matcher(s(run, "status")).find()
        || s(run, "difference").contains("差异");
  }

  public Set<String> findExistingRunIds(Collection<String> ids) {
    if (ids == null || ids.isEmpty()) {
      return Collections.emptySet();
    }
    List<String> idList = new ArrayList<String>(ids);
    Set<String> existing = new HashSet<String>(idList.size() * 2);
    for (int i = 0; i < idList.size(); i += 200) {
      List<String> chunk = idList.subList(i, Math.min(idList.size(), i + 200));
      List<String> found = testRunMapper.findExistingIds(chunk);
      if (found != null) {
        existing.addAll(found);
      }
    }
    return existing;
  }

  public JsonObject reportPage(JsonObject q, int offset, int limit) {
    String batch = trimToNull(s(q, "batchId"));
    String keyword = trimToNull(s(q, "keyword"));
    boolean latest = b(q, "latest");
    boolean manual = b(q, "manual");
    String filter = s(q, "category");
    Map<String,String> reviews = new java.util.HashMap<>();
    if (manual) {
      for (TestCaseEntity c : testCaseMapper.findWithReview()) {
        String review = s(parse(c.getPayloadJson()), "review");
        if (!review.isEmpty()) reviews.put(c.getId(), review);
      }
    }
    int total = 0;
    Map<String,Integer> counts = new java.util.HashMap<>();
    // For unmarked cases, exclude only reviewed IDs instead of enumerating every case.
    boolean exclude = manual && "未人工标注".equals(filter);
    List<String> keys = new ArrayList<>();
    for (TestRunEntity stat : testRunMapper.reportCounts(batch, keyword, latest, manual)) {
      String key = stat.getStatus();
      int count = stat.getSeq().intValue();
      String group = manual ? reviews.getOrDefault(key, "未人工标注") : technicalGroup(key);
      counts.put(group, counts.getOrDefault(group, 0) + count);
      if (filter.isEmpty() || filter.equals(group)) total += count;
      if (!filter.isEmpty() && filter.equals(group) != exclude) keys.add(key);
    }
    List<JsonObject> rows = new ArrayList<>();
    if (total > offset) {
      for (TestRunEntity row : testRunMapper.reportPage(batch, keyword, latest, manual, keys, exclude, offset, limit)) {
        rows.add(parse(row.getSummaryJson()));
      }
    }
    JsonObject result = buildPage(total, offset, limit, reportItems(rows));
    result.add("counts", G_COMPACT.toJsonTree(counts));
    return result;
  }

  private static String technicalGroup(String status) {
    if ("空结果一致".equals(status)) return status;
    if (isPassRunStatus(status)) return "执行通过";
    if (status.contains("差异")) return "存在差异";
    if (status.contains("失败")) return "执行失败";
    return "其他";
  }

  private Map<String,JsonObject> runSummaries(List<String> ids) {
    Map<String,JsonObject> byId = new java.util.HashMap<>();
    for (int i = 0; i < ids.size(); i += 200) {
      for (TestRunEntity row : testRunMapper.summariesByIds(ids.subList(i, Math.min(i + 200, ids.size())))) {
        byId.put(row.getId(), parse(row.getSummaryJson()));
      }
    }
    return byId;
  }

  public JsonObject previewRuns(JsonArray ids) {
    if (ids == null) {
      return jo("items", new JsonArray());
    }
    require(ids.size() <= 3, "最多预览三条记录");
    List<String> keys = new ArrayList<String>(ids.size());
    for (JsonElement el : ids) {
      require(
          el != null
              && el.isJsonPrimitive()
              && el.getAsJsonPrimitive().isString()
              && !el.getAsString().trim().isEmpty(),
          "记录编号无效");
      keys.add(el.getAsString());
    }
    if (keys.isEmpty()) {
      return jo("items", new JsonArray());
    }
    Map<String,JsonObject> summaries = runSummaries(keys);
    List<JsonObject> rows = new ArrayList<JsonObject>();
    for (String key : keys) if (summaries.containsKey(key)) rows.add(summaries.get(key));
    return jo("items", reportItems(rows));
  }

  private JsonArray reportItems(List<JsonObject> rows) {
    attachRetries(rows, true);
    JsonArray items = new JsonArray();
    Map<String,JsonObject> cache = new java.util.HashMap<>();
    for (JsonObject item : rows) {
      attachDecision(item, cache);
      items.add(item);
    }
    return items;
  }

  public void attachRetries(List<JsonObject> rows, boolean withSummary) {
    List<String> ids = new ArrayList<>();
    for (JsonObject row : rows) {
      if (!s(row, "retryId").isEmpty()) ids.add(s(row, "retryId"));
    }
    Map<String,JsonObject> retries = runSummaries(ids);
    for (JsonObject row : rows) {
      JsonObject retry = retries.get(s(row, "retryId"));
      if (retry == null) continue;
      row.addProperty("retryTime", s(retry, "time"));
      row.addProperty("retryStatus", s(retry, "status"));
      if (withSummary) row.add("retry", retry);
    }
  }

  public void attachDecision(JsonObject item, Map<String, JsonObject> cache) {
    String cid = s(item, "caseId");
    String review = "";
    if (!cid.isEmpty() && !"HTTP".equals(s(item, "type"))) {
      if (!cache.containsKey(cid)) {
        TestCaseEntity current = testCaseMapper.findById(cid);
        cache.put(cid, current == null ? jo() : parse(current.getPayloadJson()));
      }
      JsonObject c = cache.get(cid);
      review = s(c, "review");
      item.addProperty("review", review);
      item.addProperty("reviewNote", s(c, "reviewNote"));
      if (s(c, "contentChangedAt").compareTo(s(item, "time")) > 0) {
        item.addProperty("acceptance", "待重测");
        return;
      }
    }
    String st = s(item, "status");
    item.addProperty("acceptance", !review.isEmpty() ? review :
        "空结果一致".equals(st) ? "空结果一致" : isPassRunStatus(st) ? "自动通过" : "待处理");
  }

  public JsonObject queryRuns(
      String caseId, String batchId, String keyword, int offset, int limit) {
    String cleanCaseId = trimToNull(caseId);
    String cleanBatchId = trimToNull(batchId);
    String cleanKeyword = trimToNull(keyword);
    int safeOffset = Math.max(0, offset);
    int safeLimit = limit <= 0 ? 50 : Math.min(limit, 1000);

    int total = testRunMapper.countSummariesFiltered(cleanCaseId, cleanBatchId, cleanKeyword);
    JsonArray items = new JsonArray();
    if (total > 0 && safeOffset < total) {
      List<TestRunEntity> rows =
          testRunMapper.findSummariesFiltered(
              cleanCaseId, cleanBatchId, cleanKeyword, safeOffset, safeLimit);
      for (TestRunEntity row : rows) {
        items.add(parse(row.getSummaryJson()));
      }
    }
    JsonObject out = new JsonObject();
    out.addProperty("total", total);
    out.addProperty("offset", safeOffset);
    out.addProperty("limit", safeLimit);
    out.addProperty("hasMore", safeOffset + items.size() < total);
    out.add("items", items);
    return out;
  }

  public JsonObject findLatestRunByCaseId(String caseId) {
    String cleanCaseId = trimToNull(caseId);
    if (cleanCaseId == null) {
      return null;
    }
    TestRunEntity entity = testRunMapper.findLatestSummaryByCaseId(cleanCaseId);
    return entity == null ? null : parse(entity.getSummaryJson());
  }

  public List<JsonObject> findRunsByCaseOrBatch(String caseId, String batchId) {
    String cleanCaseId = trimToNull(caseId);
    String cleanBatchId = trimToNull(batchId);
    List<TestRunEntity> entities =
        testRunMapper.findSummariesByCaseOrBatch(cleanCaseId, cleanBatchId);
    List<JsonObject> result = new ArrayList<JsonObject>(entities.size());
    for (TestRunEntity entity : entities) {
      result.add(parse(entity.getSummaryJson()));
    }
    return result;
  }

  public List<JsonObject> findCasesByGroupKey(String groupKey) {
    String cleanGroupKey = trimToNull(groupKey);
    if (cleanGroupKey == null) {
      return Collections.emptyList();
    }
    List<TestCaseEntity> entities = testCaseMapper.findByGroupKey(cleanGroupKey);
    List<JsonObject> result = new ArrayList<JsonObject>(entities.size());
    for (TestCaseEntity entity : entities) {
      result.add(parse(entity.getPayloadJson()));
    }
    return result;
  }

  @Transactional
  public int cleanupOldRuns(int keepLatest) {
    return cleanupOldRuns(keepLatest, 0);
  }

  @Transactional
  public int cleanupOldRuns(int keepLatest, int keepDays) {
    require(keepLatest >= 0 && keepDays >= 0, "保留天数或条数不能为负数");
    int keep = keepLatest;
    int days = keepDays;
    List<String> toDelete;
    if (days == 0) {
      List<String> allIds = testRunMapper.findAllIdsOrderBySeqDesc();
      if (allIds.size() <= keep) {
        return 0;
      }
      toDelete = allIds.subList(keep, allIds.size());
    } else {
      String cutoff = LocalDateTime.now().minusDays(days).format(RUN_TIME_FMT);
      List<TestRunEntity> allRows = testRunMapper.findAllIdAndCreatedOrderBySeqDesc();
      if (allRows.size() <= keep) {
        return 0;
      }
      toDelete = new ArrayList<String>();
      for (int i = keep; i < allRows.size(); i++) {
        TestRunEntity row = allRows.get(i);
        String created = row.getCreatedAt();
        if (created != null && !created.isEmpty() && created.compareTo(cutoff) < 0) {
          toDelete.add(row.getId());
        }
      }
      if (toDelete.isEmpty()) {
        return 0;
      }
    }
    int deleted = 0;
    int chunkSize = 500;
    for (int i = 0; i < toDelete.size(); i += chunkSize) {
      List<String> chunk = toDelete.subList(i, Math.min(i + chunkSize, toDelete.size()));
      deleted += testRunMapper.deleteByIds(chunk);
    }
    return deleted;
  }

  private static String trimToNull(String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }

  private void deleteDriverJarQuietly(String fileName) {
    if (fileName.contains("..") || fileName.contains("/") || fileName.contains("\\")) {
      return;
    }
    Path driversDir = properties.getRootPath().resolve("drivers").normalize();
    Path target = driversDir.resolve(fileName).normalize();
    if (!target.startsWith(driversDir)) {
      return;
    }
    safeDeleteFile(target);
  }

  private void safeDeleteFile(Path p) {
    try {
      Files.deleteIfExists(p);
    } catch (IOException e) {
      log.warn("Failed to delete file {}: {}", p, e.getMessage());
    }
  }

  private String readBoundedString(InputStream in, int maxBytes) throws IOException {
    try {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[4096];
      int read;
      while ((read = in.read(buf)) != -1) {
        if (out.size() + read > maxBytes) {
          throw new IOException("内容超过限制");
        }
        out.write(buf, 0, read);
      }
      return new String(out.toByteArray(), StandardCharsets.UTF_8);
    } finally {
      in.close();
    }
  }

  private JsonObject toDriverJson(DriverEntity e) {
    JsonObject o =
        jo("id", e.getId(), "name", e.getName(), "class", e.getDriverClass(), "file", e.getFileName());
    if (e.getCreatedAt() != null && !e.getCreatedAt().isEmpty()) {
      o.addProperty("createdAt", e.getCreatedAt());
    }
    if (e.getFileName() != null
        && !e.getFileName().isEmpty()
        && !JdbcConnectionManager.BUILTIN_CLASSPATH_FILE.equals(e.getFileName())) {
      try {
        Path driversDir = properties.getRootPath().resolve("drivers").normalize();
        Path jarPath = driversDir.resolve(e.getFileName()).normalize();
        if (jarPath.startsWith(driversDir) && Files.isRegularFile(jarPath)) {
          o.addProperty("size", Files.size(jarPath));
        }
      } catch (Exception ignored) {
        // Ignore JAR size stat errors
      }
    }
    return o;
  }

  private JsonObject toSourceJson(DataSourceEntity e, boolean includeSecret) {
    JsonObject o =
        jo(
            "id",
            e.getId(),
            "name",
            e.getName(),
            "driver",
            e.getDriverId(),
            "role",
            e.getRole() == null ? "" : e.getRole(),
            "schema",
            e.getSchemaName() == null ? "" : e.getSchemaName(),
            "url",
            e.getUrl(),
            "user",
            e.getUsername() == null ? "" : e.getUsername());
    if (includeSecret && e.getEncryptedPassword() != null) {
      o.addProperty("encrypted", e.getEncryptedPassword());
    }
    return o;
  }

  private JsonObject toRepoJson(RepoEntity e) {
    return jo("apiEnv", e.getApiEnv()==null ? jo() : parse(e.getApiEnv()),
        "id",
        e.getId(),
        "name",
        e.getName(),
        "project",
        e.getProject() == null ? "" : e.getProject(),
        "path",
        e.getPath(),
        "source",
        e.getSourceId() == null ? "" : e.getSourceId(),
        "target",
        e.getTargetId() == null ? "" : e.getTargetId());
  }

  private JsonObject toBatchJson(BatchEntity e) {
    return jo(
        "id",
        e.getId(),
        "name",
        e.getName() == null ? "" : e.getName(),
        "note",
        e.getNote() == null ? "" : e.getNote(),
        "time",
        e.getTimeStr() == null ? "" : e.getTimeStr());
  }

  private JsonObject toPresetJson(PresetEntity e) {
    JsonObject params =
        (e.getParamsJson() == null || e.getParamsJson().isEmpty())
            ? new JsonObject()
            : parse(e.getParamsJson());
    return jo("id", e.getId(), "scope", e.getScope(), "params", params);
  }

  private JsonArray toArray(List<JsonObject> items) {
    JsonArray array = new JsonArray();
    for (JsonObject item : items) {
      array.add(item);
    }
    return array;
  }
}
