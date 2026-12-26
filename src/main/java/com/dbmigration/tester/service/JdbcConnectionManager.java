package com.dbmigration.tester.service;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.mapper.DataSourceMapper;
import com.dbmigration.tester.mapper.DriverMapper;
import com.dbmigration.tester.model.DataSourceEntity;
import com.dbmigration.tester.model.DriverEntity;
import com.dbmigration.tester.util.CryptoService;
import com.dbmigration.tester.util.JsonUtil;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class JdbcConnectionManager {

  public static final String BUILTIN_CLASSPATH_FILE = "builtin:classpath";
  private static final Logger log = LoggerFactory.getLogger(JdbcConnectionManager.class);
  private static final int MAX_POOL_SIZE = 16;
  private static final int MAX_ACTIVE_PER_SOURCE = MAX_POOL_SIZE;
  private static final int MAX_IDLE_PER_SOURCE = MAX_POOL_SIZE;
  private static final long PERMIT_ACQUIRE_TIMEOUT_SEC = 5L;
  private static final long IDLE_TTL_MS = 5L * 60L * 1000L;
  private static final long VERIFY_GRACE_MS = 30L * 1000L;
  private static final long EVICT_INTERVAL_SEC = 60L;
  private static final int VALID_TIMEOUT_SEC = 3;
  private static final Pattern DANGEROUS_DRAFT_URL_PARAM_PATTERN =
      Pattern.compile(
          "(?i)(?:[?&;]|^)(socketFactory|socketFactoryArg|sslfactory|sslfactoryarg"
              + "|loggerFile|loggerLevel|authenticationPluginClassName|autoDeserialize"
              + "|queryInterceptors|statementInterceptors|allowLoadLocalInfile"
              + "|allowUrlInLocalInfile)\\s*=");

  private final DataSourceMapper dataSourceMapper;
  private final DriverMapper driverMapper;
  private final CryptoService cryptoService;
  private final MigrationProperties properties;

  private final ConcurrentHashMap<String, LoadedDriver> driverCache =
      new ConcurrentHashMap<String, LoadedDriver>();
  private final ConcurrentHashMap<String, LinkedBlockingDeque<PooledConn>> pools =
      new ConcurrentHashMap<String, LinkedBlockingDeque<PooledConn>>();
  private final ConcurrentHashMap<String, AtomicLong> sourceEpochs =
      new ConcurrentHashMap<String, AtomicLong>();
  private final ConcurrentHashMap<String, String> sourceToDriver =
      new ConcurrentHashMap<String, String>();
  private final ConcurrentHashMap<String, AtomicInteger> activeCounts =
      new ConcurrentHashMap<String, AtomicInteger>();
  private final ConcurrentHashMap<String, Semaphore> sourceSemaphores =
      new ConcurrentHashMap<String, Semaphore>();
  private final AtomicLong zeroRttReuseCount = new AtomicLong(0L);
  private final ScheduledExecutorService evictor;
  private final Object driverLoadLock = new Object();
  private volatile boolean shuttingDown = false;

  public JdbcConnectionManager(
      DataSourceMapper dataSourceMapper,
      DriverMapper driverMapper,
      CryptoService cryptoService,
      MigrationProperties properties) {
    this.dataSourceMapper = dataSourceMapper;
    this.driverMapper = driverMapper;
    this.cryptoService = cryptoService;
    this.properties = properties;
    this.evictor =
        Executors.newSingleThreadScheduledExecutor(
            new ThreadFactory() {
              @Override
              public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "dmt-pool-evictor");
                t.setDaemon(true);
                return t;
              }
            });
    this.evictor.scheduleWithFixedDelay(
        new Runnable() {
          @Override
          public void run() {
            evictExpiredIdleConnections();
          }
        },
        EVICT_INTERVAL_SEC,
        EVICT_INTERVAL_SEC,
        TimeUnit.SECONDS);
  }

  public Connection connect(String sourceId) throws Exception {
    JsonUtil.require(!shuttingDown, "连接池正在关闭");
    DataSourceEntity ds = dataSourceMapper.findById(sourceId);
    JsonUtil.require(ds != null, "记录不存在: sources");
    sourceToDriver.put(sourceId, ds.getDriverId());

    final Semaphore semaphore = getOrCreateSemaphore(sourceId);
    boolean acquired;
    try {
      acquired = semaphore.tryAcquire(PERMIT_ACQUIRE_TIMEOUT_SEC, TimeUnit.SECONDS);
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("等待数据源连接许可被中断", ie);
    }
    if (!acquired) {
      throw new IllegalStateException("数据源活跃连接已达上限，请降低并发后重试");
    }

    final AtomicBoolean permitReleased = new AtomicBoolean(false);
    boolean handedOff = false;
    try {
      String normalizedSchema = ds.getSchemaName() == null ? "" : ds.getSchemaName().trim();
      AtomicLong epochCounter = getOrCreateEpoch(sourceId);
      long capturedEpoch = epochCounter.get();
      LinkedBlockingDeque<PooledConn> deque = getOrCreatePool(sourceId);

      PooledConn pooled;
      while ((pooled = deque.pollFirst()) != null) {
        long now = System.currentTimeMillis();
        long age = now - pooled.returnedAt;
        if (age > IDLE_TTL_MS) {
          closeQuietly(pooled.physical);
          continue;
        }
        try {
          boolean withinGrace = (now - pooled.lastVerifiedAt) <= VERIFY_GRACE_MS;
          long verifiedAt = pooled.lastVerifiedAt;
          if (withinGrace) {
            if (pooled.physical.isClosed()) {
              closeQuietly(pooled.physical);
              continue;
            }
          } else {
            if (!isHealthy(pooled.physical)) {
              closeQuietly(pooled.physical);
              continue;
            }
            verifiedAt = System.currentTimeMillis();
          }

          if (!pooled.physical.getAutoCommit()) {
            pooled.physical.setAutoCommit(true);
          }
          if (pooled.physical.isReadOnly()) {
            pooled.physical.setReadOnly(false);
          }

          String appliedSchema = pooled.appliedSchema;
          boolean schemaMatched = normalizedSchema.equals(appliedSchema);
          if (!schemaMatched) {
            if (normalizedSchema.isEmpty()) {
              closeQuietly(pooled.physical);
              continue;
            }
            applySchema(pooled.physical, normalizedSchema);
            appliedSchema = normalizedSchema;
            verifiedAt = System.currentTimeMillis();
          }

          if (withinGrace && schemaMatched) {
            zeroRttReuseCount.incrementAndGet();
          }
          Connection wrapped =
              wrapConnection(
                  sourceId,
                  pooled.physical,
                  deque,
                  capturedEpoch,
                  verifiedAt,
                  appliedSchema,
                  semaphore,
                  permitReleased);
          handedOff = true;
          return wrapped;
        } catch (Throwable t) {
          closeQuietly(pooled.physical);
          if (t instanceof VirtualMachineError) {
            throw (VirtualMachineError) t;
          }
        }
      }

      LoadedDriver loaded = getOrLoadDriver(ds.getDriverId());
      String jdbcUrl = ds.getUrl() == null ? "" : ds.getUrl().trim();
      Properties props = new Properties();
      props.setProperty("user", ds.getUsername() == null ? "" : ds.getUsername());
      String encrypted = ds.getEncryptedPassword();
      String password =
          (encrypted == null || encrypted.isEmpty()) ? "" : cryptoService.decrypt(encrypted);
      props.setProperty("password", password);
      applyDefaultConnectTimeouts(props, jdbcUrl, resolveQueryTimeoutSeconds());

      Connection physical = openPhysicalConnection(loaded.driver, jdbcUrl, props);
      JsonUtil.require(physical != null, "驱动不接受 JDBC URL");
      try {
        applySchema(physical, normalizedSchema);
        long verifiedAt = System.currentTimeMillis();
        Connection wrapped =
            wrapConnection(
                sourceId,
                physical,
                deque,
                capturedEpoch,
                verifiedAt,
                normalizedSchema,
                semaphore,
                permitReleased);
        handedOff = true;
        return wrapped;
      } catch (Throwable t) {
        closeQuietly(physical);
        rethrowDriverThrowable(t);
        throw new IllegalStateException(t);
      }
    } finally {
      if (!handedOff && permitReleased.compareAndSet(false, true)) {
        semaphore.release();
      }
    }
  }

  /**
   * Explicitly verifies live database connectivity for a saved data source. Unlike {@link
   * #connect(String)}, this probes {@code isValid} to bypass the zero-RTT grace window; if a
   * pooled connection fails validity, the source pool is evicted and a fresh connection is
   * established so explicit connectivity checks never return stale false-positive results.
   */
  public Connection verifyConnection(String sourceId) throws Exception {
    Connection c = connect(sourceId);
    if (isHealthy(c)) {
      return c;
    }
    evictSource(sourceId);
    closeQuietly(c);
    Connection fresh = connect(sourceId);
    try {
      if (!isHealthy(fresh)) {
        evictSource(sourceId);
        closeQuietly(fresh);
        throw new SQLException("数据库连接活性校验失败");
      }
      return fresh;
    } catch (Throwable t) {
      evictSource(sourceId);
      closeQuietly(fresh);
      rethrowDriverThrowable(t);
      throw new IllegalStateException(t);
    }
  }

  /**
   * Opens a temporary, non-pooled connection using unsaved draft form parameters so users can
   * verify connectivity before saving. When editing an existing source with an empty password,
   * falls back to the stored encrypted password for {@code sourceId}.
   */
  public Connection connectDraft(
      String sourceId,
      String driverId,
      String url,
      String username,
      String rawPassword,
      String schema)
      throws Exception {
    JsonUtil.require(!shuttingDown, "连接池正在关闭");
    String resolvedDriverId = driverId == null ? "" : driverId.trim();
    String jdbcUrl = url == null ? "" : url.trim();
    String normalizedSchema = schema == null ? "" : schema.trim();

    JsonUtil.require(!resolvedDriverId.isEmpty(), "请选择已上传的驱动");
    JsonUtil.require(jdbcUrl.startsWith("jdbc:"), "请填写以 jdbc: 开头的连接串");
    validateSchema(normalizedSchema);

    String password = rawPassword == null ? "" : rawPassword;
    if (password.isEmpty() && sourceId != null && !sourceId.trim().isEmpty()) {
      DataSourceEntity existing = dataSourceMapper.findById(sourceId.trim());
      JsonUtil.require(existing != null, "记录不存在: sources");
      if (existing.getEncryptedPassword() != null && !existing.getEncryptedPassword().isEmpty()) {
        JsonUtil.require(
            sameJdbcEndpoint(existing.getUrl(), jdbcUrl),
            "连接地址或数据库类型已变更，请重新输入密码后再测试连接");
        validateDraftUrlForStoredPassword(jdbcUrl);
        password = cryptoService.decrypt(existing.getEncryptedPassword());
      }
    }

    LoadedDriver loaded = getOrLoadDriver(resolvedDriverId);
    Properties props = new Properties();
    props.setProperty("user", username == null ? "" : username);
    props.setProperty("password", password);
    applyDefaultConnectTimeouts(props, jdbcUrl, resolveQueryTimeoutSeconds());

    Connection physical = openPhysicalConnection(loaded.driver, jdbcUrl, props);
    JsonUtil.require(physical != null, "驱动不接受 JDBC URL");
    try {
      applySchema(physical, normalizedSchema);
      return physical;
    } catch (Throwable t) {
      closeQuietly(physical);
      rethrowDriverThrowable(t);
      throw new IllegalStateException(t);
    }
  }

  public int getIdleCount(String sourceId) {
    if (sourceId == null) {
      return 0;
    }
    LinkedBlockingDeque<PooledConn> deque = pools.get(sourceId);
    return deque == null ? 0 : deque.size();
  }

  public long getSourceEpoch(String sourceId) {
    if (sourceId == null) {
      return 0L;
    }
    return getOrCreateEpoch(sourceId).get();
  }

  public long getZeroRttReuseCount() {
    return zeroRttReuseCount.get();
  }

  public int getMaxIdlePerSource() {
    return MAX_IDLE_PER_SOURCE;
  }

  public int getMaxActivePerSource() {
    return MAX_ACTIVE_PER_SOURCE;
  }

  public int getAvailablePermits(String sourceId) {
    if (sourceId == null) {
      return MAX_ACTIVE_PER_SOURCE;
    }
    Semaphore sem = sourceSemaphores.get(sourceId);
    return sem == null ? MAX_ACTIVE_PER_SOURCE : sem.availablePermits();
  }

  public long getIdleTtlMs() {
    return IDLE_TTL_MS;
  }

  public Map<String, PoolStats> poolStats() {
    return snapshotPools();
  }

  public Map<String, PoolStats> snapshotPools() {
    Map<String, PoolStats> out = new java.util.LinkedHashMap<String, PoolStats>();
    Set<String> allIds = new HashSet<String>(pools.keySet());
    allIds.addAll(activeCounts.keySet());
    for (String sid : allIds) {
      LinkedBlockingDeque<PooledConn> deque = pools.get(sid);
      AtomicInteger activeCounter = activeCounts.get(sid);
      int idle = deque == null ? 0 : deque.size();
      int active = activeCounter == null ? 0 : Math.max(0, activeCounter.get());
      if (deque != null || active > 0) {
        Semaphore sem = sourceSemaphores.get(sid);
        int avail = sem == null ? MAX_ACTIVE_PER_SOURCE : sem.availablePermits();
        out.put(
            sid,
            new PoolStats(
                true,
                active,
                idle,
                active + idle,
                MAX_IDLE_PER_SOURCE,
                IDLE_TTL_MS,
                MAX_ACTIVE_PER_SOURCE,
                avail));
      }
    }
    return out;
  }

  public static final class PoolStats {
    public final boolean initialized;
    public final int activeConnections;
    public final int idleConnections;
    public final int totalConnections;
    public final int maxPoolSize;
    public final long idleTtlMs;
    public final int maxActivePerSource;
    public final int availablePermits;

    public PoolStats(
        boolean initialized,
        int activeConnections,
        int idleConnections,
        int totalConnections,
        int maxPoolSize,
        long idleTtlMs) {
      this(
          initialized,
          activeConnections,
          idleConnections,
          totalConnections,
          maxPoolSize,
          idleTtlMs,
          MAX_ACTIVE_PER_SOURCE,
          Math.max(0, MAX_ACTIVE_PER_SOURCE - activeConnections));
    }

    public PoolStats(
        boolean initialized,
        int activeConnections,
        int idleConnections,
        int totalConnections,
        int maxPoolSize,
        long idleTtlMs,
        int maxActivePerSource,
        int availablePermits) {
      this.initialized = initialized;
      this.activeConnections = activeConnections;
      this.idleConnections = idleConnections;
      this.totalConnections = totalConnections;
      this.maxPoolSize = maxPoolSize;
      this.idleTtlMs = idleTtlMs;
      this.maxActivePerSource = maxActivePerSource;
      this.availablePermits = availablePermits;
    }
  }

  void evictExpiredIdleConnections() {
    evictExpiredIdleConnections(IDLE_TTL_MS);
  }

  void evictExpiredIdleConnections(long ttlMs) {
    try {
      long now = System.currentTimeMillis();
      for (LinkedBlockingDeque<PooledConn> deque : pools.values()) {
        for (PooledConn pc : deque) {
          if ((now - pc.returnedAt) > ttlMs) {
            if (deque.remove(pc)) {
              closeQuietly(pc.physical);
            }
          }
        }
      }
    } catch (Throwable t) {
      log.warn("Idle connection eviction failed: {}", t.getMessage());
    }
  }

  private static final Pattern ORACLE_SID_OR_SVC =
      Pattern.compile("^jdbc:oracle:thin:@(?:(?:[^@/\\s]+)/[^@\\s]*@)?(\\[[^\\]]+\\]|[^:/?\\s]+):(\\d+)[:/].*$");
  private static final Pattern ORACLE_TNS_HOST =
      Pattern.compile("(?i)\\(\\s*HOST\\s*=\\s*([^)\\s]+)\\s*\\)");
  private static final Pattern ORACLE_TNS_PORT =
      Pattern.compile("(?i)\\(\\s*PORT\\s*=\\s*(\\d+)\\s*\\)");

  public static boolean sameJdbcEndpoint(String savedUrl, String draftUrl) {
    String a = normalizeJdbcTarget(savedUrl);
    String b = normalizeJdbcTarget(draftUrl);
    return a != null && a.equals(b);
  }

  static String normalizeJdbcTarget(String rawUrl) {
    if (rawUrl == null) {
      return null;
    }
    String u = rawUrl.trim();
    if (u.isEmpty()) {
      return null;
    }
    String lower = u.toLowerCase(java.util.Locale.ROOT);
    if (!lower.startsWith("jdbc:")) {
      return null;
    }
    if (lower.startsWith("jdbc:h2:")) {
      if (lower.startsWith("jdbc:h2:tcp://") || lower.startsWith("jdbc:h2:ssl://")) {
        return normalizeSlashAuthority(lower);
      }
      int semi = lower.indexOf(';');
      return semi >= 0 ? lower.substring(0, semi) : lower;
    }
    if (lower.startsWith("jdbc:oracle:")) {
      int slashSlash = lower.indexOf("//");
      if (slashSlash > 0) {
        String authority = extractAuthority(lower.substring(slashSlash + 2));
        if (authority != null) {
          return "jdbc:oracle|" + normalizeHostPort(authority, "1521");
        }
      }
      Matcher m = ORACLE_SID_OR_SVC.matcher(lower);
      if (m.matches()) {
        return "jdbc:oracle|" + m.group(1) + ":" + m.group(2);
      }
      Matcher hm = ORACLE_TNS_HOST.matcher(lower);
      Matcher pm = ORACLE_TNS_PORT.matcher(lower);
      StringBuilder tns = new StringBuilder();
      while (hm.find()) {
        if (tns.length() > 0) {
          tns.append(',');
        }
        tns.append(hm.group(1));
        if (pm.find()) {
          tns.append(':').append(pm.group(1));
        }
      }
      if (tns.length() > 0) {
        return "jdbc:oracle|tns:" + tns;
      }
      return lower;
    }
    if (lower.contains("://")) {
      String norm = normalizeSlashAuthority(lower);
      if (norm != null) {
        return norm;
      }
    }
    return lower;
  }

  private static String normalizeSlashAuthority(String lowerUrl) {
    int idx = lowerUrl.indexOf("://");
    if (idx <= 0) {
      return null;
    }
    String scheme = lowerUrl.substring(0, idx);
    String authority = extractAuthority(lowerUrl.substring(idx + 3));
    if (authority == null || authority.isEmpty()) {
      return null;
    }
    String defPort = defaultPortForScheme(scheme);
    return scheme + "|" + normalizeHostPort(authority, defPort);
  }

  private static String extractAuthority(String rest) {
    if (rest == null || rest.isEmpty()) {
      return null;
    }
    int end = rest.length();
    for (char sep : new char[] {'/', '?', ';'}) {
      int pos = rest.indexOf(sep);
      if (pos >= 0 && pos < end) {
        end = pos;
      }
    }
    String auth = rest.substring(0, end);
    int at = auth.lastIndexOf('@');
    if (at >= 0) {
      auth = auth.substring(at + 1);
    }
    return auth.trim();
  }

  private static String normalizeHostPort(String authority, String defaultPort) {
    String a = authority.trim();
    if (a.startsWith("[")) {
      int close = a.indexOf(']');
      if (close > 0) {
        String host = a.substring(0, close + 1);
        if (close + 1 < a.length() && a.charAt(close + 1) == ':') {
          return host + a.substring(close + 1);
        }
        return defaultPort.isEmpty() ? host : (host + ":" + defaultPort);
      }
    }
    int colon = a.lastIndexOf(':');
    if (colon > 0 && colon < a.length() - 1) {
      return a;
    }
    return defaultPort.isEmpty() ? a : (a + ":" + defaultPort);
  }

  private static String defaultPortForScheme(String scheme) {
    if ("jdbc:postgresql".equals(scheme) || "jdbc:opengauss".equals(scheme)) {
      return "5432";
    }
    if ("jdbc:mysql".equals(scheme) || "jdbc:mariadb".equals(scheme)) {
      return "3306";
    }
    if ("jdbc:sqlserver".equals(scheme)) {
      return "1433";
    }
    if ("jdbc:dm".equals(scheme)) {
      return "5236";
    }
    return "";
  }

  static void validateSchema(String schema) {
    JsonUtil.require(schema.isEmpty() || schema.matches("[A-Za-z_][A-Za-z0-9_$]{0,127}"),
        "Schema 仅支持普通标识符，请勿填写引号、点或 SQL");
  }

  private static void applySchema(Connection c, String schema) throws SQLException {
    if (schema == null || schema.isEmpty()) {
      return;
    }
    validateSchema(schema);
    String rawProduct = c.getMetaData().getDatabaseProductName();
    String product = rawProduct == null ? "" : rawProduct.toLowerCase(java.util.Locale.ROOT);
    boolean oracle = product.contains("oracle");
    boolean h2 = product.equals("h2");
    boolean mysql = product.contains("mysql") || product.contains("mariadb");
    boolean sqlServer = product.contains("sql server") || product.contains("microsoft");
    boolean dm = product.contains("dm dbms") || product.contains("dameng") || "dm".equals(product);
    if (sqlServer) {
      return;
    }
    if (dm) {
      String dmName = schema.toUpperCase(java.util.Locale.ROOT);
      try (java.sql.Statement st = c.createStatement()) {
        st.execute("SET SCHEMA \"" + dmName + "\"");
      }
      return;
    }
    if (mysql) {
      try (java.sql.Statement st = c.createStatement()) {
        st.execute("USE `" + schema + "`");
        try (java.sql.ResultSet rs = st.executeQuery("SELECT DATABASE()")) {
          if (!rs.next()
              || rs.getString(1) == null
              || !schema.equalsIgnoreCase(rs.getString(1))) {
            throw new SQLException("Schema 不存在或当前用户无权访问");
          }
        }
      }
      return;
    }
    String name = oracle || h2 ? schema.toUpperCase(java.util.Locale.ROOT)
        : schema.toLowerCase(java.util.Locale.ROOT);
    try (java.sql.Statement st = c.createStatement()) {
      String sql;
      if (oracle) {
        sql = "ALTER SESSION SET CURRENT_SCHEMA = \"" + name + "\"";
      } else if (h2) {
        sql = "SET SCHEMA \"" + name + "\"";
      } else {
        sql =
            "public".equals(name)
                ? "SET search_path TO \"public\""
                : "SET search_path TO \"" + name + "\", public";
      }
      st.execute(sql);
      // GaussDB can accept a search path even when the schema is inaccessible.
      String check = oracle ? "SELECT SYS_CONTEXT('USERENV','CURRENT_SCHEMA') FROM DUAL"
          : "SELECT CURRENT_SCHEMA";
      try (java.sql.ResultSet rs = st.executeQuery(check)) {
        if (!rs.next() || !name.equals(rs.getString(1))) {
          throw new SQLException("Schema 不存在或当前用户无权访问");
        }
      }
    }
  }

  private int resolveQueryTimeoutSeconds() {
    return (properties != null && properties.getQueryTimeoutSeconds() > 0)
        ? properties.getQueryTimeoutSeconds()
        : 30;
  }

  static void validateDraftUrlForStoredPassword(String jdbcUrl) {
    if (jdbcUrl == null || jdbcUrl.isEmpty()) {
      return;
    }
    String decoded = jdbcUrl;
    try {
      decoded = URLDecoder.decode(jdbcUrl, StandardCharsets.UTF_8.name());
    } catch (Exception ignored) {
    }
    if (DANGEROUS_DRAFT_URL_PARAM_PATTERN.matcher(jdbcUrl).find()
        || DANGEROUS_DRAFT_URL_PARAM_PATTERN.matcher(decoded).find()) {
      throw new IllegalArgumentException(
          "复用已存密码时禁止在连接串中附加危险驱动参数（如 socketFactory/sslfactory/loggerFile），请移除或重新输入密码");
    }
  }

  private static void applyDefaultConnectTimeouts(Properties props, String jdbcUrl) {
    applyDefaultConnectTimeouts(props, jdbcUrl, 30);
  }

  private static void applyDefaultConnectTimeouts(
      Properties props, String jdbcUrl, int queryTimeoutSeconds) {
    if (jdbcUrl == null || jdbcUrl.isEmpty()) {
      return;
    }
    int effectiveQueryTimeout = queryTimeoutSeconds > 0 ? queryTimeoutSeconds : 30;
    int readTimeoutSec = effectiveQueryTimeout + 15;
    String lowerUrl = jdbcUrl.toLowerCase(java.util.Locale.ROOT);
    if (lowerUrl.startsWith("jdbc:oracle:")) {
      if (!lowerUrl.contains("oracle.net.connect_timeout")) {
        props.setProperty("oracle.net.CONNECT_TIMEOUT", "10000");
      }
      if (!lowerUrl.contains("oracle.jdbc.readtimeout")) {
        props.setProperty("oracle.jdbc.ReadTimeout", String.valueOf(readTimeoutSec * 1000L));
      }
    } else if (lowerUrl.startsWith("jdbc:opengauss:") || lowerUrl.startsWith("jdbc:postgresql:")) {
      if (!lowerUrl.contains("connecttimeout")) {
        props.setProperty("connectTimeout", "10");
      }
      if (!lowerUrl.contains("logintimeout")) {
        props.setProperty("loginTimeout", "10");
      }
      if (!lowerUrl.contains("sockettimeout")) {
        props.setProperty("socketTimeout", String.valueOf(readTimeoutSec));
      }
    } else if (lowerUrl.startsWith("jdbc:mysql:") || lowerUrl.startsWith("jdbc:mariadb:")) {
      if (!lowerUrl.contains("connecttimeout")) {
        props.setProperty("connectTimeout", "10000");
      }
      if (!lowerUrl.contains("sockettimeout")) {
        props.setProperty("socketTimeout", String.valueOf(readTimeoutSec * 1000L));
      }
    } else if (lowerUrl.startsWith("jdbc:sqlserver:") || lowerUrl.startsWith("jdbc:dm:")) {
      if (!lowerUrl.contains("logintimeout")) {
        props.setProperty("loginTimeout", "10");
      }
    }
  }

  private static Connection openPhysicalConnection(
      Driver driver, String jdbcUrl, Properties props) throws Exception {
    try {
      Connection physical = driver.connect(jdbcUrl, props);
      if (physical == null
          && jdbcUrl != null
          && jdbcUrl.startsWith("jdbc:postgresql:")
          && "org.opengauss.Driver".equals(driver.getClass().getName())) {
        String ogUrl = "jdbc:opengauss:" + jdbcUrl.substring("jdbc:postgresql:".length());
        physical = driver.connect(ogUrl, props);
      }
      return physical;
    } catch (Throwable t) {
      rethrowDriverThrowable(t);
      throw new IllegalStateException(t);
    }
  }

  private static void rethrowDriverThrowable(Throwable t) throws Exception {
    if (t instanceof LinkageError) {
      throw new IllegalArgumentException(
          "驱动 JAR 与当前运行环境 JDK 版本不兼容: " + t.getMessage(), t);
    }
    if (t instanceof Exception) {
      throw (Exception) t;
    }
    if (t instanceof Error) {
      throw (Error) t;
    }
    throw new IllegalArgumentException("加载或连接驱动失败: " + t.getMessage(), t);
  }

  public void evictSource(String sourceId) {
    if (sourceId == null) {
      return;
    }
    getOrCreateEpoch(sourceId).incrementAndGet();
    LinkedBlockingDeque<PooledConn> deque = pools.remove(sourceId);
    if (deque != null) {
      PooledConn pc;
      while ((pc = deque.pollFirst()) != null) {
        closeQuietly(pc.physical);
      }
    }
    sourceToDriver.remove(sourceId);
    AtomicInteger active = activeCounts.get(sourceId);
    if (active != null && active.get() <= 0) {
      activeCounts.remove(sourceId, active);
    }
  }

  public void removeSource(String sourceId) {
    if (sourceId == null) {
      return;
    }
    evictSource(sourceId);
    // Keep sourceEpochs monotonically increasing (never remove) so recreating a source
    // with the same ID can never reset epoch to 0 and resurrect stale metadata cache entries.
    AtomicInteger active = activeCounts.get(sourceId);
    if (active == null || active.get() <= 0) {
      Semaphore sem = sourceSemaphores.get(sourceId);
      if (sem != null && sem.availablePermits() == MAX_ACTIVE_PER_SOURCE) {
        sourceSemaphores.remove(sourceId, sem);
      }
    }
  }

  /**
   * 标记连接池代理连接为“已污染”，关闭时直接物理销毁而绝不归还空闲池。
   */
  public static boolean markPoisoned(Connection conn) {
    if (conn == null || !Proxy.isProxyClass(conn.getClass())) {
      return false;
    }
    try {
      InvocationHandler handler = Proxy.getInvocationHandler(conn);
      if (handler instanceof PooledConnectionHandler) {
        ((PooledConnectionHandler) handler).poisoned.set(true);
        return true;
      }
    } catch (Throwable ignored) {
    }
    return false;
  }

  /**
   * 检查连接池代理连接是否已被标记为“已污染”。
   */
  public static boolean isPoisoned(Connection conn) {
    if (conn == null || !Proxy.isProxyClass(conn.getClass())) {
      return false;
    }
    try {
      InvocationHandler handler = Proxy.getInvocationHandler(conn);
      if (handler instanceof PooledConnectionHandler) {
        return ((PooledConnectionHandler) handler).poisoned.get();
      }
    } catch (Throwable ignored) {
    }
    return false;
  }

  /**
   * 标记连接已污染并立即关闭销毁（绝不归还连接池）。
   */
  public static void discardConnection(Connection conn) {
    if (conn == null) {
      return;
    }
    markPoisoned(conn);
    try {
      conn.close();
    } catch (Throwable ignored) {
    }
  }

  public void evictDriver(String driverId) {
    if (driverId == null) {
      return;
    }
    Set<String> affectedSources = new HashSet<String>();
    for (Map.Entry<String, String> entry : sourceToDriver.entrySet()) {
      if (driverId.equals(entry.getValue())) {
        affectedSources.add(entry.getKey());
      }
    }
    try {
      List<DataSourceEntity> dbSources = dataSourceMapper.findByDriverId(driverId);
      if (dbSources != null) {
        for (DataSourceEntity ds : dbSources) {
          affectedSources.add(ds.getId());
        }
      }
    } catch (Exception e) {
      log.warn("Failed to query data sources for driver {}: {}", driverId, e.getMessage());
    }

    for (String sourceId : affectedSources) {
      evictSource(sourceId);
    }

    LoadedDriver loaded;
    synchronized (driverLoadLock) {
      loaded = driverCache.remove(driverId);
    }
    if (loaded != null) {
      closeClassLoaderQuietly(loaded.classLoader, driverId);
    }
  }

  @PreDestroy
  public void shutdown() {
    shuttingDown = true;
    evictor.shutdownNow();
    Set<String> sourceIds = new HashSet<String>(pools.keySet());
    for (String sourceId : sourceIds) {
      evictSource(sourceId);
    }
    Set<String> driverIds;
    synchronized (driverLoadLock) {
      driverIds = new HashSet<String>(driverCache.keySet());
    }
    for (String driverId : driverIds) {
      LoadedDriver loaded;
      synchronized (driverLoadLock) {
        loaded = driverCache.remove(driverId);
      }
      if (loaded != null) {
        closeClassLoaderQuietly(loaded.classLoader, driverId);
      }
    }
    log.info("JdbcConnectionManager shutdown complete");
  }

  private LoadedDriver getOrLoadDriver(String driverId) throws Exception {
    LoadedDriver cached = driverCache.get(driverId);
    if (cached != null) {
      return cached;
    }
    synchronized (driverLoadLock) {
      cached = driverCache.get(driverId);
      if (cached != null) {
        return cached;
      }
      DriverEntity driverEntity = driverMapper.findById(driverId);
      JsonUtil.require(driverEntity != null, "记录不存在: drivers");

      if (BUILTIN_CLASSPATH_FILE.equals(driverEntity.getFileName())) {
        Class<?> cls =
            Class.forName(
                driverEntity.getDriverClass(), true, JdbcConnectionManager.class.getClassLoader());
        Object instance = cls.getDeclaredConstructor().newInstance();
        JsonUtil.require(instance instanceof Driver, "指定类未实现 java.sql.Driver");
        LoadedDriver loaded = new LoadedDriver((Driver) instance, null);
        driverCache.put(driverId, loaded);
        return loaded;
      }

      Path driversDir = properties.getRootPath().resolve("drivers").normalize();
      Path jarPath = driversDir.resolve(driverEntity.getFileName()).normalize();
      JsonUtil.require(jarPath.startsWith(driversDir) && Files.exists(jarPath), "驱动 JAR 文件不存在");

      URLClassLoader cl =
          new URLClassLoader(
              new URL[] {jarPath.toUri().toURL()}, JdbcConnectionManager.class.getClassLoader());
      try {
        Class<?> cls = Class.forName(driverEntity.getDriverClass(), true, cl);
        Object instance = cls.getDeclaredConstructor().newInstance();
        JsonUtil.require(instance instanceof Driver, "指定类未实现 java.sql.Driver");
        LoadedDriver loaded = new LoadedDriver((Driver) instance, cl);
        driverCache.put(driverId, loaded);
        return loaded;
      } catch (Throwable t) {
        closeClassLoaderQuietly(cl, driverId);
        rethrowDriverThrowable(t);
        throw new IllegalStateException(t);
      }
    }
  }

  private Connection wrapConnection(
      final String sourceId,
      final Connection physical,
      final LinkedBlockingDeque<PooledConn> deque,
      final long capturedEpoch,
      final long lastVerifiedAt,
      final String appliedSchema,
      final Semaphore semaphore,
      final AtomicBoolean permitReleased) {
    final AtomicInteger activeCounter = getOrCreateActiveCounter(sourceId);
    activeCounter.incrementAndGet();
    PooledConnectionHandler handler =
        new PooledConnectionHandler(
            this,
            sourceId,
            physical,
            deque,
            capturedEpoch,
            lastVerifiedAt,
            appliedSchema,
            semaphore,
            permitReleased,
            activeCounter);
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, handler);
  }

  private static final class PooledConnectionHandler implements InvocationHandler {
    private final JdbcConnectionManager owner;
    private final String sourceId;
    private final Connection physical;
    private final LinkedBlockingDeque<PooledConn> deque;
    private final long capturedEpoch;
    private final long lastVerifiedAt;
    private final String appliedSchema;
    private final Semaphore semaphore;
    private final AtomicBoolean permitReleased;
    private final AtomicInteger activeCounter;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    final AtomicBoolean poisoned = new AtomicBoolean(false);

    PooledConnectionHandler(
        JdbcConnectionManager owner,
        String sourceId,
        Connection physical,
        LinkedBlockingDeque<PooledConn> deque,
        long capturedEpoch,
        long lastVerifiedAt,
        String appliedSchema,
        Semaphore semaphore,
        AtomicBoolean permitReleased,
        AtomicInteger activeCounter) {
      this.owner = owner;
      this.sourceId = sourceId;
      this.physical = physical;
      this.deque = deque;
      this.capturedEpoch = capturedEpoch;
      this.lastVerifiedAt = lastVerifiedAt;
      this.appliedSchema = appliedSchema;
      this.semaphore = semaphore;
      this.permitReleased = permitReleased;
      this.activeCounter = activeCounter;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
      String name = method.getName();
      if ("equals".equals(name) && method.getParameterTypes().length == 1) {
        return proxy == args[0];
      }
      if ("hashCode".equals(name) && method.getParameterTypes().length == 0) {
        return System.identityHashCode(proxy);
      }
      if ("toString".equals(name) && method.getParameterTypes().length == 0) {
        return "PooledConnectionProxy[" + sourceId + "]";
      }
      if ("close".equals(name) && method.getParameterTypes().length == 0) {
        if (closed.compareAndSet(false, true)) {
          try {
            if (poisoned.get()) {
              owner.discardPhysicalQuietly(physical);
            } else {
              owner.returnToPool(
                  sourceId, physical, deque, capturedEpoch, lastVerifiedAt, appliedSchema);
            }
          } finally {
            int remaining = activeCounter.decrementAndGet();
            if (permitReleased.compareAndSet(false, true)) {
              semaphore.release();
            }
            if (remaining <= 0 && !owner.pools.containsKey(sourceId)) {
              owner.activeCounts.remove(sourceId, activeCounter);
            }
          }
        }
        return null;
      }
      if ("isClosed".equals(name) && method.getParameterTypes().length == 0) {
        return closed.get() || physical.isClosed();
      }
      if (closed.get()) {
        throw new SQLException("Connection is closed");
      }
      try {
        return method.invoke(physical, args);
      } catch (InvocationTargetException e) {
        throw e.getTargetException();
      }
    }
  }

  private void discardPhysicalQuietly(Connection physical) {
    if (physical == null) {
      return;
    }
    try {
      physical.abort(
          new java.util.concurrent.Executor() {
            @Override
            public void execute(Runnable command) {
              command.run();
            }
          });
    } catch (Throwable ignored) {
    }
    closeQuietly(physical);
  }

  private void returnToPool(
      String sourceId,
      Connection physical,
      LinkedBlockingDeque<PooledConn> deque,
      long capturedEpoch,
      long lastVerifiedAt,
      String appliedSchema) {
    if (shuttingDown || getOrCreateEpoch(sourceId).get() != capturedEpoch) {
      closeQuietly(physical);
      return;
    }
    try {
      if (physical.isClosed()) {
        return;
      }
      if (!physical.getAutoCommit()) {
        physical.rollback();
        physical.setAutoCommit(true);
      }
      if (physical.isReadOnly()) {
        physical.setReadOnly(false);
      }
      if (!deque.offerFirst(
          new PooledConn(physical, System.currentTimeMillis(), lastVerifiedAt, appliedSchema))) {
        closeQuietly(physical);
      }
    } catch (Exception e) {
      closeQuietly(physical);
    }
  }

  private boolean isHealthy(Connection conn) {
    try {
      if (conn.isClosed()) {
        return false;
      }
      try {
        return conn.isValid(VALID_TIMEOUT_SEC);
      } catch (SQLFeatureNotSupportedException e) {
        return true;
      } catch (AbstractMethodError e) {
        return true;
      }
    } catch (Throwable t) {
      return false;
    }
  }

  private Semaphore getOrCreateSemaphore(String sourceId) {
    Semaphore existing = sourceSemaphores.get(sourceId);
    if (existing != null) {
      return existing;
    }
    Semaphore created = new Semaphore(MAX_ACTIVE_PER_SOURCE, true);
    Semaphore prev = sourceSemaphores.putIfAbsent(sourceId, created);
    return prev != null ? prev : created;
  }

  private AtomicInteger getOrCreateActiveCounter(String sourceId) {
    AtomicInteger existing = activeCounts.get(sourceId);
    if (existing != null) {
      return existing;
    }
    AtomicInteger created = new AtomicInteger(0);
    AtomicInteger prev = activeCounts.putIfAbsent(sourceId, created);
    return prev != null ? prev : created;
  }

  private AtomicLong getOrCreateEpoch(String sourceId) {
    AtomicLong existing = sourceEpochs.get(sourceId);
    if (existing != null) {
      return existing;
    }
    AtomicLong created = new AtomicLong(0L);
    AtomicLong prev = sourceEpochs.putIfAbsent(sourceId, created);
    return prev != null ? prev : created;
  }

  private LinkedBlockingDeque<PooledConn> getOrCreatePool(String sourceId) {
    LinkedBlockingDeque<PooledConn> existing = pools.get(sourceId);
    if (existing != null) {
      return existing;
    }
    LinkedBlockingDeque<PooledConn> created =
        new LinkedBlockingDeque<PooledConn>(MAX_IDLE_PER_SOURCE);
    LinkedBlockingDeque<PooledConn> prev = pools.putIfAbsent(sourceId, created);
    return prev != null ? prev : created;
  }

  private void closeQuietly(Connection conn) {
    if (conn != null) {
      try {
        conn.close();
      } catch (Exception ignored) {
      }
    }
  }

  private void closeClassLoaderQuietly(URLClassLoader cl, String driverId) {
    if (cl != null) {
      try {
        cl.close();
      } catch (IOException e) {
        log.warn("Failed to close URLClassLoader for driver {}: {}", driverId, e.getMessage());
      }
    }
  }

  private static final class LoadedDriver {
    final Driver driver;
    final URLClassLoader classLoader;

    LoadedDriver(Driver driver, URLClassLoader classLoader) {
      this.driver = driver;
      this.classLoader = classLoader;
    }
  }

  private static final class PooledConn {
    final Connection physical;
    final long returnedAt;
    final long lastVerifiedAt;
    final String appliedSchema;

    PooledConn(
        Connection physical, long returnedAt, long lastVerifiedAt, String appliedSchema) {
      this.physical = physical;
      this.returnedAt = returnedAt;
      this.lastVerifiedAt = lastVerifiedAt;
      this.appliedSchema = appliedSchema == null ? "" : appliedSchema;
    }
  }
}
