package com.dbmigration.tester.engine;

import static com.dbmigration.tester.util.JsonUtil.G;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.now;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.model.BoundSqlResult;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.NClob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLXML;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.PreDestroy;
import org.springframework.stereotype.Service;

/**
 * 双端 SQL 执行、结果比对、单边命中复测、DML 事务保护与数据源推导引擎。
 */
@Service
public class SqlExecutionEngine {

  public static final ThreadLocal<Integer> QUERY_LIMIT = new ThreadLocal<Integer>();
  private static final ThreadLocal<AtomicReference<java.sql.Statement>> ACTIVE_STATEMENT =
      new ThreadLocal<AtomicReference<java.sql.Statement>>();
  private static final int QUERY_QUEUE_CAPACITY = 128;
  private static final Pattern ISO_DATE_PATTERN =
      Pattern.compile("^\\d{4}-\\d{2}-\\d{2}(?:[ T]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})?)?$");
  private static final Pattern ISO_TIMESTAMP_PATTERN =
      Pattern.compile(
          "^\\d{4}-\\d{2}-\\d{2}(?:[ T]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})?)?[Zz]?$");

  private static final String TABLE_IDENT = "(?:\"[^\"\\r\\n]+\"|[a-zA-Z_][\\w$]*)";
  private static final Pattern TABLE_EXTRACT_PATTERN =
      Pattern.compile(
          "(?i)\\b(?:FROM|JOIN|UPDATE|INTO)\\s+("
              + TABLE_IDENT
              + "(?:\\."
              + TABLE_IDENT
              + ")*(?:@[\\w.$\"]+)?)");
  private static final String[] SUMMARY_KEYS =
      "id caseId batch name time status type difference oracleAffected gaussAffected oracleCommitted gaussCommitted commitBlocked retryOf retryId retryStatus service mode variant"
          .split(" ");
  private static final String[] RECORD_COPY_KEYS =
      new String[] {
        "batch",
        "service",
        "retryOf",
        "before",
        "after",
        "path",
        "params",
        "source",
        "target",
        "variant"
      };

  private final ReentrantLock writeLock = new ReentrantLock();
  private final ExecutorService queryExecutor = createQueryExecutor();

  private final MigrationProperties props;
  private final MyBatisSqlRenderer renderer;
  private final ResultComparator resultComparator;
  private final DmlVerifier dmlVerifier;
  private final JdbcConnectionManager connectionManager;
  private final StateService stateService;
  private final SqlParameterSampler sampler;

  public SqlExecutionEngine(
      MigrationProperties props,
      MyBatisSqlRenderer renderer,
      ResultComparator resultComparator,
      DmlVerifier dmlVerifier,
      JdbcConnectionManager connectionManager,
      StateService stateService,
      SqlParameterSampler sampler) {
    this.props = props;
    this.renderer = renderer;
    this.resultComparator = resultComparator;
    this.dmlVerifier = dmlVerifier;
    this.connectionManager = connectionManager;
    this.stateService = stateService;
    this.sampler = sampler;
  }

  private static ExecutorService createQueryExecutor() {
    final AtomicInteger seq = new AtomicInteger(1);
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            24,
            24,
            60L,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<Runnable>(QUERY_QUEUE_CAPACITY),
            new ThreadFactory() {
              @Override
              public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "dmt-sql-exec-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
              }
            },
            new RejectedExecutionHandler() {
              @Override
              public void rejectedExecution(Runnable r, ThreadPoolExecutor executor) {
                throw new RejectedExecutionException("SQL 执行队列已满，请降低并发后重试");
              }
            });
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  static void setActiveStatementHolder(AtomicReference<java.sql.Statement> holder) {
    if (holder == null) {
      ACTIVE_STATEMENT.remove();
    } else {
      ACTIVE_STATEMENT.set(holder);
    }
  }

  static void clearActiveStatementHolder() {
    ACTIVE_STATEMENT.remove();
  }

  static void cancelStatementQuietly(java.sql.Statement stmt) {
    if (stmt != null) {
      try {
        stmt.cancel();
      } catch (Throwable ignored) {
      }
    }
  }

  private static void closeQuietly(Connection c) {
    if (c != null) {
      try {
        c.close();
      } catch (Exception ignored) {
      }
    }
  }

  private static Connection connectWithGuard(
      JdbcConnectionManager connectionManager,
      String dsId,
      boolean autoCommitFalse,
      AtomicBoolean abandoned,
      AtomicReference<Connection> opened)
      throws Exception {
    if (abandoned.get()) {
      return null;
    }
    Connection conn = connectionManager.connect(dsId);
    if (autoCommitFalse) {
      try {
        conn.setAutoCommit(false);
      } catch (Exception e) {
        closeQuietly(conn);
        throw e;
      }
    }
    opened.set(conn);
    if (abandoned.get()) {
      closeQuietly(opened.getAndSet(null));
      return null;
    }
    return conn;
  }

  static Connection[] connectPair(
      ExecutorService executor,
      final JdbcConnectionManager connectionManager,
      final String sourceId,
      final String targetId,
      final boolean autoCommitFalse)
      throws Exception {
    final AtomicBoolean abandonedA = new AtomicBoolean(false);
    final AtomicBoolean abandonedZ = new AtomicBoolean(false);
    final AtomicReference<Connection> openedA = new AtomicReference<Connection>();
    final AtomicReference<Connection> openedZ = new AtomicReference<Connection>();

    Future<Connection> fA =
        executor.submit(
            new Callable<Connection>() {
              @Override
              public Connection call() throws Exception {
                return connectWithGuard(
                    connectionManager, sourceId, autoCommitFalse, abandonedA, openedA);
              }
            });
    Future<Connection> fZ;
    try {
      fZ =
          executor.submit(
              new Callable<Connection>() {
                @Override
                public Connection call() throws Exception {
                  return connectWithGuard(
                      connectionManager, targetId, autoCommitFalse, abandonedZ, openedZ);
                }
              });
    } catch (Throwable submitErr) {
      abandonedA.set(true);
      fA.cancel(true);
      closeQuietly(openedA.getAndSet(null));
      if (submitErr instanceof Exception) {
        throw (Exception) submitErr;
      }
      if (submitErr instanceof Error) {
        throw (Error) submitErr;
      }
      throw new RuntimeException(submitErr);
    }

    Connection connA = null;
    Connection connZ = null;
    Throwable errA = null;
    Throwable errZ = null;

    try {
      connA = fA.get();
    } catch (ExecutionException ee) {
      errA = ee.getCause() != null ? ee.getCause() : ee;
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
      errA = ie;
    } catch (CancellationException ce) {
      errA = ce;
    }

    if (errA != null) {
      if (!(errA instanceof InterruptedException) && fZ.isDone()) {
        try {
          connZ = fZ.get();
        } catch (ExecutionException ee) {
          errZ = ee.getCause() != null ? ee.getCause() : ee;
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          errZ = ie;
        } catch (CancellationException ce) {
          errZ = ce;
        }
      }
    } else {
      try {
        connZ = fZ.get();
      } catch (ExecutionException ee) {
        errZ = ee.getCause() != null ? ee.getCause() : ee;
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        errZ = ie;
      } catch (CancellationException ce) {
        errZ = ce;
      }
    }

    if (errA != null || errZ != null) {
      abandonedA.set(true);
      abandonedZ.set(true);
      fA.cancel(true);
      fZ.cancel(true);
      Connection closeA = openedA.getAndSet(null);
      closeQuietly(closeA != null ? closeA : connA);
      Connection closeZ = openedZ.getAndSet(null);
      closeQuietly(closeZ != null ? closeZ : connZ);
      if (errA != null && errZ != null) {
        throw new RuntimeException(
            "Oracle: " + errA.getMessage() + " | GaussDB: " + errZ.getMessage(), errA);
      }
      Throwable single = errA != null ? errA : errZ;
      if (single instanceof Exception) {
        throw (Exception) single;
      }
      if (single instanceof Error) {
        throw (Error) single;
      }
      throw new RuntimeException(single);
    }
    return new Connection[] {connA, connZ};
  }

  private static final class DualOutcome<T> {
    final T oracle;
    final T gauss;
    final Exception oracleErr;
    final Exception gaussErr;
    final boolean oracleClean;
    final boolean gaussClean;

    DualOutcome(
        T oracle,
        T gauss,
        Exception oracleErr,
        Exception gaussErr,
        boolean oracleClean,
        boolean gaussClean) {
      this.oracle = oracle;
      this.gauss = gauss;
      this.oracleErr = oracleErr;
      this.gaussErr = gaussErr;
      this.oracleClean = oracleClean;
      this.gaussClean = gaussClean;
    }
  }

  private <T> DualOutcome<T> executeDual(
      final Callable<T> oracleTask, final Callable<T> gaussTask) {
    return executeDual(null, null, oracleTask, gaussTask);
  }

  private <T> DualOutcome<T> executeDual(
      final Connection oracleConn,
      final Connection gaussConn,
      final Callable<T> oracleTask,
      final Callable<T> gaussTask) {
    final Integer inheritedLimit = QUERY_LIMIT.get();
    final int baseTimeout =
        inheritedLimit == null
            ? (props != null && props.getQueryTimeoutSeconds() > 0
                ? props.getQueryTimeoutSeconds()
                : 30)
            : (props != null && props.getSampleTimeoutSeconds() > 0
                ? props.getSampleTimeoutSeconds()
                : 8);
    final long hardTimeoutSec = baseTimeout + 20L;
    final long hardTimeoutMs = hardTimeoutSec * 1000L;

    final int expected = (oracleTask != null ? 1 : 0) + (gaussTask != null ? 1 : 0);
    if (expected == 0) {
      return new DualOutcome<T>(null, null, null, null, true, true);
    }

    final Object monitor = new Object();
    final AtomicReference<T> oracleRes = new AtomicReference<T>();
    final AtomicReference<T> gaussRes = new AtomicReference<T>();
    final AtomicReference<Exception> oracleErrRef = new AtomicReference<Exception>();
    final AtomicReference<Exception> gaussErrRef = new AtomicReference<Exception>();
    final AtomicBoolean oracleDone = new AtomicBoolean(oracleTask == null);
    final AtomicBoolean gaussDone = new AtomicBoolean(gaussTask == null);
    final AtomicBoolean oracleCancelledByPeer = new AtomicBoolean(false);
    final AtomicBoolean gaussCancelledByPeer = new AtomicBoolean(false);
    final AtomicReference<java.sql.Statement> oracleStmtRef =
        new AtomicReference<java.sql.Statement>();
    final AtomicReference<java.sql.Statement> gaussStmtRef =
        new AtomicReference<java.sql.Statement>();
    final AtomicReference<Future<?>> oracleFutureRef = new AtomicReference<Future<?>>();
    final AtomicReference<Future<?>> gaussFutureRef = new AtomicReference<Future<?>>();
    final AtomicBoolean anyFailed = new AtomicBoolean(false);

    if (oracleTask != null) {
      Future<?> f =
          queryExecutor.submit(
              new Runnable() {
                @Override
                public void run() {
                  if (inheritedLimit != null) {
                    QUERY_LIMIT.set(inheritedLimit);
                  } else {
                    QUERY_LIMIT.remove();
                  }
                  ACTIVE_STATEMENT.set(oracleStmtRef);
                  try {
                    oracleRes.set(oracleTask.call());
                  } catch (Throwable t) {
                    Exception ex =
                        t instanceof Exception ? (Exception) t : new RuntimeException(t);
                    oracleErrRef.set(ex);
                    if (!oracleCancelledByPeer.get()) {
                      anyFailed.set(true);
                      if (!gaussDone.get()) {
                        gaussCancelledByPeer.set(true);
                        Future<?> gf = gaussFutureRef.get();
                        if (gf != null) {
                          gf.cancel(true);
                        }
                        cancelStatementQuietly(gaussStmtRef.get());
                      }
                    }
                  } finally {
                    oracleStmtRef.set(null);
                    ACTIVE_STATEMENT.remove();
                    QUERY_LIMIT.remove();
                    oracleDone.set(true);
                    synchronized (monitor) {
                      monitor.notifyAll();
                    }
                  }
                }
              });
      oracleFutureRef.set(f);
    }

    if (gaussTask != null) {
      try {
        Future<?> f =
            queryExecutor.submit(
                new Runnable() {
                  @Override
                  public void run() {
                    if (inheritedLimit != null) {
                      QUERY_LIMIT.set(inheritedLimit);
                    } else {
                      QUERY_LIMIT.remove();
                    }
                    ACTIVE_STATEMENT.set(gaussStmtRef);
                    try {
                      gaussRes.set(gaussTask.call());
                    } catch (Throwable t) {
                      Exception ex =
                          t instanceof Exception ? (Exception) t : new RuntimeException(t);
                      gaussErrRef.set(ex);
                      if (!gaussCancelledByPeer.get()) {
                        anyFailed.set(true);
                        if (!oracleDone.get()) {
                          oracleCancelledByPeer.set(true);
                          Future<?> of = oracleFutureRef.get();
                          if (of != null) {
                            of.cancel(true);
                          }
                          cancelStatementQuietly(oracleStmtRef.get());
                        }
                      }
                    } finally {
                      gaussStmtRef.set(null);
                      ACTIVE_STATEMENT.remove();
                      QUERY_LIMIT.remove();
                      gaussDone.set(true);
                      synchronized (monitor) {
                        monitor.notifyAll();
                      }
                    }
                  }
                });
        gaussFutureRef.set(f);
        // If oracle already failed while gauss was being submitted, cancel gauss promptly
        if (anyFailed.get() && !gaussDone.get()) {
          gaussCancelledByPeer.set(true);
          f.cancel(true);
          cancelStatementQuietly(gaussStmtRef.get());
        }
      } catch (Throwable submitErr) {
        oracleCancelledByPeer.set(true);
        Future<?> of = oracleFutureRef.get();
        if (of != null) {
          of.cancel(true);
        }
        cancelStatementQuietly(oracleStmtRef.get());
        boolean oraFinished = oracleDone.get();
        if (!oraFinished && oracleConn != null) {
          JdbcConnectionManager.markPoisoned(oracleConn);
        }
        Exception ex =
            submitErr instanceof Exception
                ? (Exception) submitErr
                : new RuntimeException(submitErr);
        return new DualOutcome<T>(null, null, null, ex, oraFinished, true);
      }
    }

    long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(hardTimeoutMs);
    long peerGraceDeadlineNanos = 0L;
    boolean timedOut = false;
    InterruptedException interrupted = null;

    synchronized (monitor) {
      while (!(oracleDone.get() && gaussDone.get())) {
        long nowNanos = System.nanoTime();
        long waitDeadline = deadlineNanos;
        if (anyFailed.get()) {
          if (peerGraceDeadlineNanos == 0L) {
            peerGraceDeadlineNanos = nowNanos + TimeUnit.MILLISECONDS.toNanos(1000L);
          }
          waitDeadline = Math.min(deadlineNanos, peerGraceDeadlineNanos);
        }
        long remainMs = TimeUnit.NANOSECONDS.toMillis(waitDeadline - nowNanos);
        if (remainMs <= 0L) {
          if (!anyFailed.get()) {
            timedOut = true;
          }
          break;
        }
        try {
          monitor.wait(remainMs);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          interrupted = ie;
          break;
        }
      }
    }

    if (timedOut || interrupted != null || !(oracleDone.get() && gaussDone.get())) {
      Future<?> of = oracleFutureRef.get();
      if (of != null && !oracleDone.get()) {
        of.cancel(true);
      }
      Future<?> gf = gaussFutureRef.get();
      if (gf != null && !gaussDone.get()) {
        gf.cancel(true);
      }
      if (!oracleDone.get()) {
        cancelStatementQuietly(oracleStmtRef.get());
      }
      if (!gaussDone.get()) {
        cancelStatementQuietly(gaussStmtRef.get());
      }
    }

    boolean oracleFinished = oracleDone.get();
    boolean gaussFinished = gaussDone.get();
    if (!oracleFinished && oracleConn != null) {
      JdbcConnectionManager.markPoisoned(oracleConn);
    }
    if (!gaussFinished && gaussConn != null) {
      JdbcConnectionManager.markPoisoned(gaussConn);
    }

    Exception oracleErr = oracleErrRef.get();
    Exception gaussErr = gaussErrRef.get();
    if (interrupted != null) {
      if (oracleTask != null && !oracleFinished && oracleErr == null) {
        oracleErr = interrupted;
      }
      if (gaussTask != null && !gaussFinished && gaussErr == null) {
        gaussErr = interrupted;
      }
    } else if (timedOut) {
      TimeoutException te =
          new TimeoutException("SQL 执行硬超时（超过 " + hardTimeoutSec + " 秒）");
      if (oracleTask != null && !oracleFinished && oracleErr == null) {
        oracleErr = te;
      }
      if (gaussTask != null && !gaussFinished && gaussErr == null) {
        gaussErr = te;
      }
    } else {
      // Suppress peer-triggered cancellation noise so the real root-cause side is reported cleanly
      if (oracleCancelledByPeer.get() && gaussErr != null) {
        oracleErr = null;
      }
      if (gaussCancelledByPeer.get() && oracleErr != null) {
        gaussErr = null;
      }
    }

    return new DualOutcome<T>(
        oracleRes.get(), gaussRes.get(), oracleErr, gaussErr, oracleFinished, gaussFinished);
  }

  private static void throwIfDualFailed(DualOutcome<?> out, JsonObject result) throws Exception {
    if (out.oracleErr != null && out.gaussErr != null) {
      result.addProperty("side", "Oracle / GaussDB");
      throw new RuntimeException(
          "Oracle: " + out.oracleErr.getMessage() + " | GaussDB: " + out.gaussErr.getMessage(),
          out.oracleErr);
    }
    if (out.oracleErr != null) {
      result.addProperty("side", "Oracle");
      throw out.oracleErr;
    }
    if (out.gaussErr != null) {
      result.addProperty("side", "GaussDB");
      throw out.gaussErr;
    }
    result.remove("side");
  }

  @PreDestroy
  public void shutdown() {
    queryExecutor.shutdownNow();
  }

  public static PreparedStatement prepare(
      Connection c, BoundSqlResult b, MigrationProperties props) throws Exception {
    PreparedStatement p = c.prepareStatement(b.sql);
    AtomicReference<java.sql.Statement> activeHolder = ACTIVE_STATEMENT.get();
    if (activeHolder != null) {
      activeHolder.set(p);
    }
    int timeout =
        QUERY_LIMIT.get() == null
            ? props.getQueryTimeoutSeconds()
            : props.getSampleTimeoutSeconds();
    p.setQueryTimeout(timeout);
    boolean pgFamily = isPostgresOrOpenGauss(c);
    for (int i = 0; i < b.values.size(); i++) {
      Object v = b.values.get(i);
      int jdbcType = i < b.types.size() ? b.types.get(i).intValue() : Types.NULL;
      if (v == null) {
        if (jdbcType == Types.NULL) {
          if (pgFamily) {
            p.setObject(i + 1, null);
          } else {
            p.setNull(i + 1, Types.VARCHAR);
          }
        } else {
          p.setNull(i + 1, jdbcType);
        }
      } else if (v instanceof String && (jdbcType == Types.DATE || jdbcType == Types.TIMESTAMP)) {
        Object temporal = parseIsoTemporal((String) v, jdbcType);
        if (temporal instanceof Date) {
          p.setDate(i + 1, (Date) temporal);
        } else if (temporal instanceof Timestamp) {
          p.setTimestamp(i + 1, (Timestamp) temporal);
        } else {
          p.setObject(i + 1, v);
        }
      } else {
        p.setObject(i + 1, v);
      }
    }
    return p;
  }

  private static boolean isPostgresOrOpenGauss(Connection c) {
    if (c == null) {
      return false;
    }
    try {
      DatabaseMetaData md = c.getMetaData();
      if (md == null) {
        return false;
      }
      String prod = md.getDatabaseProductName();
      if (prod == null) {
        return false;
      }
      String lower = prod.toLowerCase(Locale.ROOT);
      return lower.contains("postgres") || lower.contains("gauss");
    } catch (Throwable ignored) {
      return false;
    }
  }

  private static Object parseIsoTemporal(String raw, int jdbcType) {
    if (raw == null) {
      return null;
    }
    String trimmed = raw.trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    try {
      if (jdbcType == Types.DATE && ISO_DATE_PATTERN.matcher(trimmed).matches()) {
        return Date.valueOf(trimmed.substring(0, 10));
      }
      if (jdbcType == Types.TIMESTAMP && ISO_TIMESTAMP_PATTERN.matcher(trimmed).matches()) {
        String normalized = trimmed;
        if (normalized.endsWith("Z") || normalized.endsWith("z")) {
          normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.length() == 10) {
          normalized = normalized + " 00:00:00";
        } else if (normalized.length() >= 19 && normalized.charAt(10) == 'T') {
          normalized = normalized.substring(0, 10) + " " + normalized.substring(11);
        }
        return Timestamp.valueOf(normalized);
      }
    } catch (IllegalArgumentException ignored) {
      return null;
    }
    return null;
  }

  public static JsonObject executeQuery(
      Connection c, BoundSqlResult b, MigrationProperties props) throws Exception {
    int maxRows = QUERY_LIMIT.get() == null ? props.getMaxRows() : QUERY_LIMIT.get();
    int maxCellChars = props.getMaxCellChars();
    long start = System.nanoTime();
    try (PreparedStatement p = prepare(c, b, props)) {
      p.setMaxRows(maxRows + 1);
      try {
        p.setFetchSize(Math.max(1, Math.min(maxRows + 1, 200)));
      } catch (Throwable ignored) {
      }
      try (ResultSet r = p.executeQuery()) {
        ResultSetMetaData md = r.getMetaData();
        int colCount = md.getColumnCount();
        JsonArray cols = new JsonArray();
        JsonArray rows = new JsonArray();
        for (int i = 1; i <= colCount; i++) {
          cols.add(
              jo(
                  "name",
                  md.getColumnLabel(i),
                  "type",
                  md.getColumnTypeName(i),
                  "jdbcType",
                  md.getColumnType(i),
                  "precision", md.getPrecision(i),
                  "scale", md.getScale(i)));
        }
        boolean truncated = false;
        while (r.next()) {
          if (rows.size() >= maxRows) {
            truncated = true;
            break;
          }
          JsonArray row = new JsonArray();
          for (int i = 1; i <= colCount; i++) {
            Object o = r.getObject(i);
            if (o == null) {
              row.add(JsonNull.INSTANCE);
            } else if (o instanceof Number) {
              if ((o instanceof Double && (((Double) o).isNaN() || ((Double) o).isInfinite()))
                  || (o instanceof Float && (((Float) o).isNaN() || ((Float) o).isInfinite()))) {
                row.add(o.toString());
              } else {
                row.add((Number) o);
              }
            } else if (o instanceof Boolean) {
              row.add((Boolean) o);
            } else if (o instanceof byte[]) {
              byte[] raw = (byte[]) o;
              if (raw.length > maxCellChars) {
                truncated = true;
              }
              row.add(
                  Base64.getEncoder()
                      .encodeToString(Arrays.copyOf(raw, Math.min(maxCellChars, raw.length))));
            } else if (o instanceof Blob) {
              Blob blob = (Blob) o;
              try {
                long len = blob.length();
                if (len > maxCellChars) {
                  truncated = true;
                }
                int readLen = (int) Math.min(len, maxCellChars);
                byte[] raw = readLen <= 0 ? new byte[0] : blob.getBytes(1L, readLen);
                row.add(Base64.getEncoder().encodeToString(raw));
              } finally {
                try {
                  blob.free();
                } catch (Throwable ignored) {
                }
              }
            } else if (o instanceof NClob || o instanceof Clob) {
              Clob clob = (Clob) o;
              try {
                long len = clob.length();
                if (len > maxCellChars) {
                  truncated = true;
                }
                int readLen = (int) Math.min(len, maxCellChars);
                row.add(readLen <= 0 ? "" : clob.getSubString(1L, readLen));
              } finally {
                try {
                  clob.free();
                } catch (Throwable ignored) {
                }
              }
            } else if (o instanceof SQLXML) {
              SQLXML xmlObj = (SQLXML) o;
              try {
                String v = xmlObj.getString();
                if (v == null) {
                  row.add(JsonNull.INSTANCE);
                } else {
                  if (v.length() > maxCellChars) {
                    truncated = true;
                    v = v.substring(0, maxCellChars) + "…";
                  }
                  row.add(v);
                }
              } finally {
                try {
                  xmlObj.free();
                } catch (Throwable ignored) {
                }
              }
            } else if (o instanceof Timestamp) {
              row.add(formatTimestamp((Timestamp) o));
            } else if (o instanceof Date) {
              row.add(o.toString());
            } else if (o instanceof Time) {
              row.add(o.toString());
            } else {
              String v = r.getString(i);
              if (v == null) {
                row.add(JsonNull.INSTANCE);
              } else {
                if (v.length() > maxCellChars) {
                  truncated = true;
                  v = v.substring(0, maxCellChars) + "…";
                }
                row.add(v);
              }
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
            (System.nanoTime() - start) / 1000000L);
      }
    }
  }

  public static String formatTimestamp(Timestamp ts) {
    if (ts == null) {
      return null;
    }
    String raw = ts.toString();
    if (ts.getNanos() == 0) {
      int dot = raw.indexOf('.');
      return dot > 0 ? raw.substring(0, dot) : raw;
    }
    int dot = raw.indexOf('.');
    if (dot > 0) {
      int end = raw.length();
      while (end > dot + 1 && raw.charAt(end - 1) == '0') {
        end--;
      }
      return raw.substring(0, end);
    }
    return raw;
  }

  public <T> T runWithWriteLock(Callable<T> action) throws Exception {
    require(action != null, "缺少写操作任务");
    writeLock.lockInterruptibly();
    try {
      return action.call();
    } finally {
      writeLock.unlock();
    }
  }

  /**
   * 严格 DML 回滚测试入口：共享引擎全局写锁、强制回滚（commit=false）且强制 UPDATE/DELETE 包含 WHERE 条件。
   */
  public JsonObject runDmlRollbackStrict(JsonObject req) throws Exception {
    return runDmlRollbackStrict(req, null, null);
  }

  /**
   * 严格 DML 回滚测试入口（支持复用预渲染 BoundSqlResult，避免双重 MyBatis XML + OGNL 渲染）。
   */
  public JsonObject runDmlRollbackStrict(
      JsonObject req, final BoundSqlResult preRenderedOld, final BoundSqlResult preRenderedNew)
      throws Exception {
    require(req != null, "缺少请求参数");
    final JsonObject strictReq = req.deepCopy();
    strictReq.addProperty("commit", false);
    strictReq.addProperty("requireWhereClause", true);
    strictReq.addProperty("allowFullTableDml", false);
    return runWithWriteLock(
        new Callable<JsonObject>() {
          @Override
          public JsonObject call() throws Exception {
            return doRun(strictReq, preRenderedOld, preRenderedNew);
          }
        });
  }

  public JsonObject query(Connection c, BoundSqlResult b) throws Exception {
    return executeQuery(c, b, props);
  }

  private BoundSqlResult verificationQuery(JsonObject c, String field, JsonObject params) {
    require(!s(c, field).trim().isEmpty(), "自定义验证需要同时提供两端查询");
    BoundSqlResult bound = renderer.render(s(c, field), params, false);
    renderer.checkRequired(bound);
    require("SELECT".equals(SqlClassifier.kind(bound.sql)), "验证语句必须为 SELECT");
    SqlClassifier.assertReadOnlyProbeSafe(bound.sql);
    return bound;
  }

  private String verifyChanges(
      JsonObject result,
      String kind,
      String keys,
      BoundSqlResult left,
      BoundSqlResult right,
      JsonObject preA,
      JsonObject preZ,
      JsonObject postA,
      JsonObject postZ,
      int x,
      int y,
      ResultComparator.CompareOptions opts) {
    result.addProperty("verificationKeys", keys);
    result.addProperty("verificationStage", "影响行数");
    if (x != y) {
      return "影响行数差异";
    }
    if (x <= 0) {
      return "零影响待确认";
    }
    result.addProperty("verificationStage", "定位受影响记录");
    if (preA == null || preZ == null || postA == null || postZ == null) {
      return "无法定位受影响记录，待确认";
    }
    JsonObject before = resultComparator.compare(preA, preZ, false, opts);
    JsonObject after = resultComparator.compare(postA, postZ, false, opts);
    result.add("beforeComparison", before);
    result.add("afterComparison", after);
    result.addProperty("verificationStage", b(before, "truncated") || !b(before, "structureEqual")
        || !b(before, "rowsEqual") ? "写入前数据核对" : "写入后数据核对");
    result.add("comparison", "DELETE".equals(kind) ? before : after);
    if (b(before, "truncated") || b(after, "truncated")) {
      return "部分验证";
    }
    if (!b(before, "structureEqual") || !b(after, "structureEqual")) {
      return "结构差异";
    }
    if (!b(before, "rowsEqual") || !b(after, "rowsEqual")) {
      return "数据差异";
    }
    result.addProperty("verificationStage", "业务键唯一性及变更范围");
    if (!validTransition(kind, keys, preA, postA, x)
        || !validTransition(kind, keys, preZ, postZ, y)) {
      return "业务键或变更范围待确认";
    }
    result.addProperty("verificationStage", "更新字段核验");
    if ("UPDATE".equals(kind)
        && (!dmlVerifier.updateVerified(left, preA, postA, x)
            || !dmlVerifier.updateVerified(right, preZ, postZ, y))) {
      return "变更字段待确认";
    }
    return "测试通过";
  }

  private static boolean validTransition(String kind, String keys, JsonObject pre,
      JsonObject post, int affected) {
    java.util.Map<String, Integer> first = ResultComparator.keyed(pre, keys);
    java.util.Map<String, Integer> last = ResultComparator.keyed(post, keys);
    if (first == null || last == null) {
      return false;
    }
    if ("DELETE".equals(kind)) {
      return first.size() == affected && last.isEmpty();
    }
    if ("UPDATE".equals(kind)) {
      return first.size() == affected && first.keySet().equals(last.keySet());
    }
    if (!"INSERT".equals(kind) || last.size() - first.size() != affected) {
      return false;
    }
    for (String key : first.keySet()) {
      Integer index = last.get(key);
      if (index == null || !ResultComparator.norm(arr(pre, "rows").get(first.get(key)))
          .equals(ResultComparator.norm(arr(post, "rows").get(index)))) {
        return false;
      }
    }
    return true;
  }

  public JsonObject doRun(JsonObject req) throws Exception {
    return doRun(req, null, null);
  }

  public JsonObject doRun(
      JsonObject req, BoundSqlResult preRenderedOld, BoundSqlResult preRenderedNew)
      throws Exception {
    JsonObject c = req;
    JsonObject params = obj(c, "params");
    final BoundSqlResult old =
        preRenderedOld != null ? preRenderedOld : renderer.render(s(c, "oldScript"), params);
    final BoundSqlResult ne =
        preRenderedNew != null ? preRenderedNew : renderer.render(s(c, "newScript"), params);
    String k = SqlClassifier.kind(old.sql);
    String kk = SqlClassifier.kind(ne.sql);
    require(k.equals(kk), "两端 SQL 操作类型不同");
    renderer.checkRequired(old, ne);

    boolean write = !"SELECT".equals(k);
    boolean commit = b(req, "commit");
    require(!commit || !"MERGE".equals(k), "MERGE 仅支持回滚测试，请取消真实写入");
    if (b(req, "requireWhereClause") && !b(req, "allowFullTableDml")) {
      if ("UPDATE".equals(k) || "DELETE".equals(k)) {
        require(
            SqlClassifier.hasWhereClause(old.sql) && SqlClassifier.hasWhereClause(ne.sql),
            "安全拦截：UPDATE/DELETE 必须包含明确 WHERE 条件，禁止无条件全表修改/锁表（确需执行请显式传 allowFullTableDml=true）");
      } else if ("MERGE".equals(k)) {
        require(
            SqlClassifier.hasBoundedMergeFilter(old.sql)
                && SqlClassifier.hasBoundedMergeFilter(ne.sql),
            "安全拦截：MERGE 回滚测试必须包含明确 WHERE 过滤条件或有界 USING 来源，禁止无条件全表 MERGE");
      }
    }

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
            old.toJson(),
            "new",
            ne.toJson(),
            "mode",
            !write ? "查询" : commit ? "真实写入" : "回滚",
            "status",
            "测试失败");

    require(!s(c, "source").equals(s(c, "target")), "两个数据源必须不同");
    if (write) {
      JsonObject sa = stateService.getItem("sources", s(c, "source"));
      JsonObject sz = stateService.getItem("sources", s(c, "target"));
      boolean sameEndpoint =
          JdbcConnectionManager.sameJdbcEndpoint(s(sa, "url"), s(sz, "url"))
              || s(sa, "url").trim().equalsIgnoreCase(s(sz, "url").trim());
      require(
          !(sameEndpoint && s(sa, "user").trim().equalsIgnoreCase(s(sz, "user").trim())),
          "禁止对同一 JDBC URL 和用户执行双端写入");
    }

    ResultComparator.CompareOptions opts = ResultComparator.CompareOptions.fromJson(req);
    result.addProperty("emptyStringAsNull", opts.isEmptyStringAsNull());
    result.addProperty("ignoreMidnightTime", opts.isIgnoreMidnightTime());
    if (opts.getNumericTolerance() != null) {
      result.addProperty("numericTolerance", opts.getNumericTolerance().toPlainString());
    }
    if (!opts.getIgnoreColumns().isEmpty()) {
      JsonArray ign = new JsonArray();
      for (String col : opts.getIgnoreColumns()) {
        ign.add(col);
      }
      result.add("ignoreColumns", ign);
    }

    Connection a = null;
    Connection z = null;
    boolean ca = false;
    boolean cz = false;
    try {
      Connection[] pair =
          connectPair(queryExecutor, connectionManager, s(c, "source"), s(c, "target"), write);
      a = pair[0];
      z = pair[1];
      final Connection connA = a;
      final Connection connZ = z;

      if (!write) {
        DualOutcome<JsonObject> queryOut =
            executeDual(
                connA,
                connZ,
                new Callable<JsonObject>() {
                  @Override
                  public JsonObject call() throws Exception {
                    return query(connA, old);
                  }
                },
                new Callable<JsonObject>() {
                  @Override
                  public JsonObject call() throws Exception {
                    return query(connZ, ne);
                  }
                });

        if (queryOut.oracle != null) {
          result.add("oracle", queryOut.oracle);
        }
        if (queryOut.gauss != null) {
          result.add("gauss", queryOut.gauss);
        }
        throwIfDualFailed(queryOut, result);

        boolean ordered = SqlClassifier.hasOrderBy(old.sql) && SqlClassifier.hasOrderBy(ne.sql);
        JsonArray leftCols = arr(queryOut.oracle, "columns");
        JsonArray rightCols = arr(queryOut.gauss, "columns");
        boolean anonymous = !b(req, "strictColumnNames") && leftCols.size() == 1 && rightCols.size() == 1
            && !s(leftCols.get(0).getAsJsonObject(), "name").equalsIgnoreCase(s(rightCols.get(0).getAsJsonObject(), "name"))
            && ResultComparator.anonymousExpression(old.sql) && ResultComparator.anonymousExpression(ne.sql);
        JsonObject d = resultComparator.compareQuery(queryOut.oracle, queryOut.gauss, ordered, opts, anonymous);
        result.add("comparison", d);
        result.addProperty("status", s(d, "status"));
      } else {
        // Custom checks supplement the actual affected rows, never replace them.
        final BoundSqlResult va = "MERGE".equals(k) ? null : dmlVerifier.verifyBound(old);
        final BoundSqlResult vz = "MERGE".equals(k) ? null : dmlVerifier.verifyBound(ne);
        final boolean custom = !s(c, "oldVerify").isEmpty() || !s(c, "newVerify").isEmpty();
        final BoundSqlResult extraA = custom ? verificationQuery(c, "oldVerify", params) : null;
        final BoundSqlResult extraZ = custom ? verificationQuery(c, "newVerify", params) : null;
        if (va != null) {
          renderer.checkRequired(va);
          require("SELECT".equals(SqlClassifier.kind(va.sql)), "验证语句必须为 SELECT");
        }
        if (vz != null) {
          renderer.checkRequired(vz);
          require("SELECT".equals(SqlClassifier.kind(vz.sql)), "验证语句必须为 SELECT");
        }

        DualOutcome<JsonObject[]> preOut =
            executeDual(
                connA,
                connZ,
                new Callable<JsonObject[]>() {
                  @Override
                  public JsonObject[] call() throws Exception {
                    JsonObject pre = va == null ? null : query(connA, va);
                    JsonObject extra = custom ? query(connA, extraA) : null;
                    return new JsonObject[] {pre, extra};
                  }
                },
                new Callable<JsonObject[]>() {
                  @Override
                  public JsonObject[] call() throws Exception {
                    JsonObject pre = vz == null ? null : query(connZ, vz);
                    JsonObject extra = custom ? query(connZ, extraZ) : null;
                    return new JsonObject[] {pre, extra};
                  }
                });
        throwIfDualFailed(preOut, result);

        JsonObject preA = preOut.oracle[0];
        JsonObject preZ = preOut.gauss[0];
        result.add("beforeOracle", G.toJsonTree(preA));
        result.add("beforeGauss", G.toJsonTree(preZ));
        if (custom) {
          result.add("customBeforeOracle", preOut.oracle[1]);
          result.add("customBeforeGauss", preOut.gauss[1]);
        }

        DualOutcome<Integer> updOut =
            executeDual(
                connA,
                connZ,
                new Callable<Integer>() {
                  @Override
                  public Integer call() throws Exception {
                    try (PreparedStatement p = prepare(connA, old, props)) {
                      return p.executeUpdate();
                    }
                  }
                },
                new Callable<Integer>() {
                  @Override
                  public Integer call() throws Exception {
                    try (PreparedStatement p = prepare(connZ, ne, props)) {
                      return p.executeUpdate();
                    }
                  }
                });
        if (updOut.oracle != null) {
          result.addProperty("oracleAffected", updOut.oracle.intValue());
        }
        if (updOut.gauss != null) {
          result.addProperty("gaussAffected", updOut.gauss.intValue());
        }
        throwIfDualFailed(updOut, result);
        int x = updOut.oracle.intValue();
        int y = updOut.gauss.intValue();

        DualOutcome<JsonObject[]> postOut =
            executeDual(
                connA,
                connZ,
                new Callable<JsonObject[]>() {
                  @Override
                  public JsonObject[] call() throws Exception {
                    JsonObject post = va == null ? null : query(connA, va);
                    JsonObject extra = custom ? query(connA, extraA) : null;
                    return new JsonObject[] {post, extra};
                  }
                },
                new Callable<JsonObject[]>() {
                  @Override
                  public JsonObject[] call() throws Exception {
                    JsonObject post = vz == null ? null : query(connZ, vz);
                    JsonObject extra = custom ? query(connZ, extraZ) : null;
                    return new JsonObject[] {post, extra};
                  }
                });
        throwIfDualFailed(postOut, result);

        JsonObject postA = postOut.oracle[0];
        JsonObject postZ = postOut.gauss[0];
        result.add("afterOracle", G.toJsonTree(postA));
        result.add("afterGauss", G.toJsonTree(postZ));

        String keys = s(c, "keys").trim();
        if (keys.isEmpty()) {
          keys = "id";
        }
        String status =
            verifyChanges(result, k, keys, old, ne, preA, preZ, postA, postZ, x, y, opts);
        if ("MERGE".equals(k) && x == y && x > 0) {
          status = "部分验证";
          result.addProperty("verificationHint", "MERGE 仅核对影响行数，建议补充两端自定义核验查询");
        }
        if (custom) {
          JsonObject extraLeft = postOut.oracle[1];
          JsonObject extraRight = postOut.gauss[1];
          result.add("customAfterOracle", extraLeft);
          result.add("customAfterGauss", extraRight);
          JsonObject check = resultComparator.compare(extraLeft, extraRight, false, opts);
          result.add("customComparison", check);
          if ("MERGE".equals(k) && x == y && x > 0) {
            JsonObject prior = resultComparator.compare(preOut.oracle[1], preOut.gauss[1], false, opts);
            result.add("customBeforeComparison", prior);
            result.addProperty("verificationHint", "已核对影响行数与自定义查询，无法证明完整变更范围");
            if (!b(prior, "structureEqual") || !b(check, "structureEqual")) status = "结构差异";
            else if (!b(prior, "rowsEqual") || !b(check, "rowsEqual")) status = "数据差异";
          }
          if ("测试通过".equals(status) && !"测试通过".equals(s(check, "status"))) {
            result.addProperty("verificationStage", "自定义查询");
            status = s(check, "status");
          }
        }
        result.addProperty("status", status);
        result.addProperty("difference", "测试通过".equals(status) ? "一致" : status);
        if (commit && !"测试通过".equals(status)) {
          result.addProperty("mode", "禁止提交：" + status);
          result.addProperty("commitBlocked", true);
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
        if (write && !ca && !JdbcConnectionManager.isPoisoned(a)) {
          try {
            a.rollback();
          } catch (Exception e) {
            result.addProperty("oracleRollbackError", e.toString());
            JdbcConnectionManager.markPoisoned(a);
          }
        }
        try {
          a.close();
        } catch (Exception ignored) {
        }
      }
      if (z != null) {
        if (write && !cz && !JdbcConnectionManager.isPoisoned(z)) {
          try {
            z.rollback();
          } catch (Exception e) {
            result.addProperty("gaussRollbackError", e.toString());
            JdbcConnectionManager.markPoisoned(z);
          }
        }
        try {
          z.close();
        } catch (Exception ignored) {
        }
      }
      if (result.has("oracleRollbackError") || result.has("gaussRollbackError")) {
        if (!ca && !cz) {
          result.addProperty("status", "回滚状态待确认");
        }
        result.addProperty("error", s(result, "error") + " 回滚异常，请核查两库");
      }
      if (b(result, "commitBlocked") && !result.has("oracleRollbackError")
          && !result.has("gaussRollbackError")) {
        result.addProperty("status", s(result, "status") + " · 已回滚");
      }
      result.addProperty("oracleCommitted", ca);
      result.addProperty("gaussCommitted", cz);
    }
    return result;
  }

  public JsonObject execute(JsonObject c) throws Exception {
    require(!s(c, "source").isEmpty() && !s(c, "target").isEmpty(), "请先选择两端数据源");
    JsonObject params = obj(c, "params");
    BoundSqlResult oldBound = renderer.render(s(c, "oldScript"), params);
    BoundSqlResult newBound = renderer.render(s(c, "newScript"), params);
    String typ = SqlClassifier.kind(oldBound.sql);
    JsonObject r;
    if (!"SELECT".equals(typ)) {
      JsonObject runReq = c;
      if (!b(c, "allowFullTableDml") && !c.has("requireWhereClause")) {
        runReq = c.deepCopy();
        runReq.addProperty("requireWhereClause", true);
      }
      writeLock.lockInterruptibly();
      try {
        r = doRun(runReq, oldBound, newBound);
      } finally {
        writeLock.unlock();
      }
    } else {
      r = doRun(c, oldBound, newBound);
    }
    r.addProperty("type", typ);
    if ("SELECT".equals(typ) && "测试失败".equals(s(r, "status"))) {
      if ("Oracle".equals(s(r, "side"))) r.addProperty("status", "原 SQL 执行失败");
      if ("GaussDB".equals(s(r, "side"))) r.addProperty("status", "迁移后 SQL 执行失败");
    }
    boolean retry = false;

    if ("SELECT".equals(typ) && r.has("comparison")) {
      JsonObject d = obj(r, "comparison");
      JsonObject a = obj(r, "oracle");
      JsonObject z = obj(r, "gauss");
      int x = n(a, "count", 0);
      int y = n(z, "count", 0);
      retry = (x > 0) != (y > 0);
      if (x > 0 && y > 0 && s(c, "retryOf").isEmpty()
          && (b(c, "pending") || s(c, "status").startsWith("历史参数"))) {
        stateService.markValidated(c);
      }

      String status;
      if (x != y) {
        status = "数据差异";
      } else if (!b(d, "structureEqual")) {
        status = "结构待确认";
      } else if (x != y || !b(d, "rowsEqual")) {
        status = "数据差异";
      } else if (b(d, "truncated")) {
        status = "部分验证";
      } else {
        status = x == 0 ? "空结果一致" : "执行通过";
      }
      r.addProperty("status", status);

      String diff =
          x != y
              ? "行数差异 " + x + " / " + y
              : !b(d, "structureEqual")
                  ? "结构差异"
                  : !b(d, "rowsEqual")
                      ? (b(d, "unorderedTruncated")
                          ? "无序截断（结果超过行数上限且无 ORDER BY，建议加排序或缩小条件）"
                          : b(d, "emptyNullOnly")
                              ? "仅空字符串与 NULL 差异"
                              : b(d, "midnightTimeOnly")
                                  ? "仅日期 00:00:00 尾缀差异"
                                  : "字段值或顺序差异")
                      : !b(d, "rawRowsEqual") || !b(d, "rawStructureEqual")
                          ? "归一化一致，原始有差异"
                          : "一致";
      r.addProperty(
          "difference",
          b(d, "truncated") && !diff.startsWith("无序截断") ? "截断 · " + diff : diff);
      ResultComparator.CompareOptions opts = ResultComparator.CompareOptions.fromJson(c);
      r.add("alignment", resultComparator.align(a, z, s(c, "keys"), opts));
    } else if (r.has("oracleAffected") && !r.has("difference")) {
      r.addProperty(
          "difference",
          s(r, "oracleAffected").equals(s(r, "gaussAffected")) ? "影响行数相同" : "影响行数差异");
    }

    record(c, r);

    if (retry && s(c, "retryOf").isEmpty()) {
      JsonObject original = r;
      r = r.deepCopy();
      try {
        JsonObject gen = sampler.generate(c, 1, obj(c, "params"));
        r.add("retryTrials", arr(gen, "trials"));
        for (JsonElement it : arr(gen, "candidates")) {
          JsonObject row = it.getAsJsonObject();
          if (!b(row, "sampled")) {
            continue;
          }
          JsonObject alt = c.deepCopy();
          alt.addProperty("retryOf", s(original, "id"));
          alt.addProperty("name", s(c, "name") + " · 替代参数复测");
          alt.add("params", obj(row, "params"));
          JsonObject rr = execute(alt);
          r.addProperty("retryId", s(rr, "id"));
          r.addProperty("retryStatus", s(rr, "status"));
          break;
        }
        if (!r.has("retryId")) {
          r.addProperty("retryStatus", "未找到两端均有效的替代参数");
        }
      } catch (Exception e) {
        r.addProperty("retryStatus", "复测未完成 · " + e.getMessage());
      }
      stateService.persistRun(r, summary(r));
    }
    return r;
  }

  public void record(JsonObject c, JsonObject r) throws Exception {
    if (s(r, "id").isEmpty()) {
      r.addProperty("id", id());
    }
    r.addProperty("caseId", s(c, "id"));
    r.addProperty("name", s(c, "name"));
    r.addProperty("time", now());
    for (String k : RECORD_COPY_KEYS) {
      if (c.has(k)) {
        r.add(k, c.get(k));
      }
    }
    stateService.persistRun(r, summary(r));
  }

  public static String brief(JsonObject r) {
    String raw =
        s(r, "error")
            .trim()
            .replaceFirst("^[\\w.]+(?:Exception|Error):\\s*", "")
            .split("(?i)[\\r\\n]|; SQL statement|\\s+at [a-z]+\\.")[0];
    return (s(r, "side").isEmpty() ? "" : s(r, "side") + " · ")
        + (raw.length() > 165 ? raw.substring(0, 165) + "…" : raw);
  }

  public static JsonObject summary(JsonObject r) {
    if (b(r, "stored")) {
      return r.deepCopy();
    }
    JsonObject t = new JsonObject();
    for (String k : SUMMARY_KEYS) {
      if (r.has(k)) {
        t.add(k, r.get(k));
      }
    }
    t.addProperty("brief", brief(r));
    for (String side : new String[] {"oracle", "gauss"}) {
      JsonObject x = obj(r, side);
      if (x.has("count")) {
        t.addProperty(side + "Count", s(x, "count") + (b(x, "truncated") ? "+" : ""));
      }
      if (x.has("ms")) {
        t.add(side + "Ms", x.get("ms"));
      }
    }
    return t;
  }

  public String batchSkipReason(JsonObject c) {
    if (b(c, "pending") || s(c, "status").startsWith("历史参数")) {
      // Old AI drafts may have complete values but no persisted validation flag.
      try {
        for (String key : new String[] {"oldScript", "newScript"}) {
          BoundSqlResult bound = renderer.render(s(c, key), obj(c, "params"));
          require("SELECT".equals(SqlClassifier.kind(bound.sql)), "写操作参数待验证，请先人工确认");
          renderer.checkRequired(bound);
          require(!bound.names.isEmpty() || renderer.extractParamNames(s(c, key)).isEmpty(),
              "动态条件未绑定，请先确认参数");
        }
        require(!s(c, "source").equals(s(c, "target")), "请选择不同的数据源");
        Connection[] pair =
            connectPair(queryExecutor, connectionManager, s(c, "source"), s(c, "target"), false);
        try (Connection a = pair[0];
            Connection z = pair[1]) {
          JsonObject check = sampler.validate(a, z, c, obj(c, "params"));
          require(b(check, "valid") || b(check, "bothEmpty"), "参数未双端命中，请重新取参");
        }
        return "";
      } catch (Exception e) {
        return e.getMessage() == null ? "参数验证失败" : e.getMessage();
      }
    }
    return skipReason(c);
  }

  public String skipReason(JsonObject c) {
    try {
      require(!b(c, "pending") && !s(c, "status").startsWith("历史参数"), "参数待验证");
      for (String key : new String[] {"oldScript", "newScript"}) {
        BoundSqlResult v = renderer.render(s(c, key), obj(c, "params"));
        String type = SqlClassifier.kind(v.sql);
        if (!"SELECT".equals(type)) {
          require(b(c, "confirmWrite"), "未授权写入");
        }
        renderer.checkRequired(v);
      }
      return "";
    } catch (Exception e) {
      return e.getMessage() == null ? "待人工处理" : e.getMessage();
    }
  }

  public JsonObject inferDatasources(JsonObject c) throws Exception {
    JsonObject result = new JsonObject();
    List<JsonObject> sources = stateService.listItems("sources");
    for (String side : new String[] {"source", "target"}) {
      String script = s(c, "source".equals(side) ? "oldScript" : "newScript");
      Set<String> tables = new LinkedHashSet<String>();
      Matcher m = TABLE_EXTRACT_PATTERN.matcher(script);
      while (m.find()) {
        String rawTable = m.group(1);
        if (rawTable != null) {
          String unquoted = rawTable.replace("\"", "").trim();
          if (!unquoted.isEmpty()) {
            tables.add(unquoted);
          }
        }
      }
      JsonArray matched = new JsonArray();
      JsonArray errors = new JsonArray();
      for (JsonObject ds : sources) {
        String role = s(ds, "role");
        if (!role.isEmpty() && !role.equals(side)) {
          continue;
        }
        if (tables.isEmpty()) {
          continue;
        }
        try (Connection conn = connectionManager.connect(s(ds, "id"))) {
          boolean ok = true;
          for (String table : tables) {
            if (table.contains("@")) {
              ok = false;
              break;
            }
            String cleanTable = table.replace("\"", "").trim();
            String[] parts = cleanTable.split("\\.");
            String name = parts[parts.length - 1];
            String schema = parts.length > 1 ? parts[parts.length - 2] : s(ds, "schema");
            if (schema.isEmpty()) {
              schema = null;
            } else {
              schema = conn.getMetaData().storesLowerCaseIdentifiers()
                  ? schema.toLowerCase(Locale.ROOT) : schema.toUpperCase(Locale.ROOT);
            }
            boolean found = false;
            for (String variant :
                new String[] {
                  name, name.toUpperCase(Locale.ROOT), name.toLowerCase(Locale.ROOT)
                }) {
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
              if (found) {
                break;
              }
            }
            if (!found) {
              ok = false;
              break;
            }
          }
          if (ok) {
            matched.add(jo("id", s(ds, "id"), "name", s(ds, "name")));
          }
        } catch (Exception e) {
          String msg = e.getMessage();
          if ((msg == null || msg.trim().isEmpty()) && e.getCause() != null) {
            msg = e.getCause().getMessage();
          }
          String detail =
              (msg == null || msg.trim().isEmpty())
                  ? e.getClass().getSimpleName()
                  : e.getClass().getSimpleName() + ": " + msg.trim();
          errors.add(jo("name", s(ds, "name"), "error", detail));
        }
      }
      result.add(side, jo("tables", tables, "matches", matched, "errors", errors));
    }
    return result;
  }
}
