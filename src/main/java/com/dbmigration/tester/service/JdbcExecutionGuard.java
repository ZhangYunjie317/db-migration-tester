package com.dbmigration.tester.service;

import java.sql.Connection;
import java.sql.Statement;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 统一的 JDBC 执行取消与连接池防毒化守卫：
 *
 * <ul>
 *   <li>追踪当前正在执行的 {@link Connection}、活跃 {@link Statement} 与关联异步 {@link Future}；
 *   <li>当发生超时或 {@code notifications/cancelled} 时，{@link #abort()} 原子置取消标记、尝试 {@code
 *       Statement.cancel()}、中断异步任务并将连接标毒（{@link JdbcConnectionManager#markPoisoned(Connection)}），
 *       避免损坏连接或脏事务连接归还池中；
 *   <li>{@link #safeEndReadOnlyTx(Connection, boolean, boolean)} 在只读事务结束时安全回滚并恢复 {@code
 *       autoCommit}，若任一步失败或已被取消，自动将连接标毒。
 * </ul>
 */
public final class JdbcExecutionGuard {

  private final AtomicReference<Connection> activeConn = new AtomicReference<Connection>();
  private final AtomicReference<Statement> activeStmt = new AtomicReference<Statement>();
  private final AtomicReference<Future<?>> activeFuture = new AtomicReference<Future<?>>();
  private final AtomicBoolean cancelled = new AtomicBoolean(false);
  private final AtomicBoolean done = new AtomicBoolean(false);

  public void bindFuture(Future<?> future) {
    activeFuture.set(future);
    if (cancelled.get() && future != null && !future.isDone()) {
      future.cancel(true);
    }
  }

  public void bindConnection(Connection con) {
    activeConn.set(con);
    if (cancelled.get() && con != null) {
      JdbcConnectionManager.markPoisoned(con);
    }
  }

  public void clearConnection() {
    activeConn.set(null);
  }

  public void bindStatement(Statement stmt) {
    activeStmt.set(stmt);
    if (cancelled.get() && stmt != null) {
      cancelStatementQuietly(stmt);
    }
  }

  public void clearStatement(Statement stmt) {
    if (stmt == null) {
      activeStmt.set(null);
    } else {
      activeStmt.compareAndSet(stmt, null);
    }
  }

  public void markDone() {
    done.set(true);
    activeStmt.set(null);
    activeConn.set(null);
  }

  public boolean isCancelled() {
    return cancelled.get();
  }

  public boolean isDone() {
    return done.get();
  }

  /**
   * 主动中止当前 JDBC 执行：取消活跃语句、标毒底层连接并中断关联 Future。
   */
  public void abort() {
    cancelled.set(true);
    if (done.get()) {
      return;
    }
    Statement stmt = activeStmt.get();
    if (stmt != null) {
      cancelStatementQuietly(stmt);
    }
    Connection con = activeConn.get();
    if (con != null && !done.get()) {
      JdbcConnectionManager.markPoisoned(con);
    }
    Future<?> f = activeFuture.get();
    if (f != null && !f.isDone()) {
      f.cancel(true);
    }
  }

  /**
   * 安全结束只读事务并恢复 {@code autoCommit}；若已取消、已中断或任一步抛异常，立即将连接标毒以防污染连接池。
   */
  public void safeEndReadOnlyTx(
      Connection con, boolean prevAutoCommit, boolean autoCommitChanged) {
    if (con == null) {
      return;
    }
    if (cancelled.get() || Thread.currentThread().isInterrupted()) {
      JdbcConnectionManager.markPoisoned(con);
      return;
    }
    if (JdbcConnectionManager.isPoisoned(con)) {
      return;
    }
    try {
      con.rollback();
    } catch (Throwable ignored) {
      JdbcConnectionManager.markPoisoned(con);
      return;
    }
    if (autoCommitChanged && prevAutoCommit && !JdbcConnectionManager.isPoisoned(con)) {
      try {
        con.setAutoCommit(true);
      } catch (Throwable ignored) {
        JdbcConnectionManager.markPoisoned(con);
      }
    }
  }

  public static void cancelStatementQuietly(Statement stmt) {
    if (stmt != null) {
      try {
        stmt.cancel();
      } catch (Throwable ignored) {
      }
    }
  }
}
