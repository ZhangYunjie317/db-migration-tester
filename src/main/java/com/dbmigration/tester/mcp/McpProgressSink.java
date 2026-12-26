package com.dbmigration.tester.mcp;

/**
 * ThreadLocal 进度回调上下文：允许长耗时 MCP 工具向 SSE 流推送标准 JSON-RPC {@code notifications/progress} 帧。
 */
public final class McpProgressSink {

  @FunctionalInterface
  public interface Listener {
    void onProgress(double progress, Double total, String message);
  }

  private static final ThreadLocal<Listener> CURRENT = new ThreadLocal<Listener>();

  private McpProgressSink() {}

  /**
   * 绑定当前线程的进度监听器，并返回此前绑定的监听器（供 {@link #restore(Listener)} 恢复）。
   */
  public static Listener bind(Listener listener) {
    Listener previous = CURRENT.get();
    if (listener == null) {
      CURRENT.remove();
    } else {
      CURRENT.set(listener);
    }
    return previous;
  }

  /**
   * 恢复之前的监听器（为 {@code null} 时清理 ThreadLocal，防止线程池复用泄漏）。
   */
  public static void restore(Listener previous) {
    if (previous == null) {
      CURRENT.remove();
    } else {
      CURRENT.set(previous);
    }
  }

  /**
   * 清理当前线程的进度监听器。
   */
  public static void unbind() {
    CURRENT.remove();
  }

  public static Listener current() {
    return CURRENT.get();
  }

  public static boolean isBound() {
    return CURRENT.get() != null;
  }

  public static void report(int progress, int total, String message) {
    report((double) progress, Double.valueOf((double) total), message);
  }

  public static void report(double progress, Double total, String message) {
    reportTo(CURRENT.get(), progress, total, message);
  }

  public static void reportTo(Listener listener, double progress, Double total, String message) {
    if (listener == null) {
      return;
    }
    try {
      listener.onProgress(progress, total, message);
    } catch (Throwable t) {
      if (t instanceof VirtualMachineError) {
        throw (VirtualMachineError) t;
      }
      // Progress notifications are best-effort; never interrupt or fail tool execution.
    }
  }
}
