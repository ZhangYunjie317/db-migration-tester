package com.dbmigration.tester.service;

import static com.dbmigration.tester.util.JsonUtil.G;
import static com.dbmigration.tester.util.JsonUtil.G_COMPACT;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.now;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.parse;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;
import static com.dbmigration.tester.util.JsonUtil.utf;

import com.dbmigration.tester.engine.GitScanEngine;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.engine.SqlParameterSampler;
import com.dbmigration.tester.mapper.TaskMapper;
import com.dbmigration.tester.model.AsyncTaskEntity;
import com.dbmigration.tester.model.TaskScanFileEntity;
import com.dbmigration.tester.model.TestCaseEntity;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import javax.annotation.PreDestroy;
import org.eclipse.jgit.api.Git;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskService {

  private static final Logger log = LoggerFactory.getLogger(TaskService.class);
  private static final List<String> ACTIVE_STATES = Arrays.asList("运行中", "排队中", "取消中");
  private static final List<String> ALLOWED_TYPES = Arrays.asList("扫描", "执行", "参数");
  private static final List<String> REPO_COPY_KEYS =
      Arrays.asList("path", "name", "source", "target", "project");
  private static final int BATCH_EXEC_CONCURRENCY = 8;
  private static final int BATCH_PARAM_CONCURRENCY = 6;
  private static final int SCAN_ANALYZE_PARALLEL_THRESHOLD = 4;
  private static final int SCAN_ANALYZE_CHUNK_SIZE = 32;
  private static final long PERSIST_INTERVAL_MS = 500L;
  private static final int PERSIST_BATCH_COUNT = 10;
  private static final int MAX_JOB_LOGS = 200;
  private static final String[] COMPARE_OPTION_KEYS =
      new String[] {
        "emptyStringAsNull",
        "ignoreMidnightTime",
        "numericTolerance",
        "ignoreColumns",
        "strictColumnNames"
      };

  private final TaskMapper taskMapper;
  private final StateService stateService;
  private final GitScanEngine gitScanEngine;
  private final SqlExecutionEngine sqlExecutionEngine;
  private final SqlParameterSampler sqlParameterSampler;

  private final Map<String, Job> jobs = new ConcurrentHashMap<String, Job>();
  private final ConcurrentHashMap<String, Object> taskWaitLocks =
      new ConcurrentHashMap<String, Object>();
  private final Object caseUpdateLock = new Object();
  private final ExecutorService pool;
  private final ExecutorService batchItemPool;

  public TaskService(
      TaskMapper taskMapper,
      StateService stateService,
      GitScanEngine gitScanEngine,
      SqlExecutionEngine sqlExecutionEngine,
      SqlParameterSampler sqlParameterSampler) {
    this.taskMapper = taskMapper;
    this.stateService = stateService;
    this.gitScanEngine = gitScanEngine;
    this.sqlExecutionEngine = sqlExecutionEngine;
    this.sqlParameterSampler = sqlParameterSampler;
    final AtomicInteger threadCounter = new AtomicInteger(1);
    this.pool =
        Executors.newFixedThreadPool(
            3,
            new ThreadFactory() {
              @Override
              public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "migration-task-" + threadCounter.getAndIncrement());
                t.setDaemon(true);
                return t;
              }
            });
    final AtomicInteger batchWorkerCounter = new AtomicInteger(1);
    ThreadPoolExecutor itemPool =
        new ThreadPoolExecutor(
            BATCH_EXEC_CONCURRENCY,
            BATCH_EXEC_CONCURRENCY,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(),
            new ThreadFactory() {
              @Override
              public Thread newThread(Runnable r) {
                Thread t =
                    new Thread(r, "dmt-batch-worker-" + batchWorkerCounter.getAndIncrement());
                t.setDaemon(true);
                return t;
              }
            });
    itemPool.allowCoreThreadTimeOut(true);
    this.batchItemPool = itemPool;
  }

  @EventListener(ApplicationReadyEvent.class)
  @Order(2)
  public void restoreTasks() {
    try {
      List<AsyncTaskEntity> entities = taskMapper.findAllTasks();
      if (entities == null) {
        return;
      }
      for (AsyncTaskEntity entity : entities) {
        if (entity == null || entity.getInfoJson() == null || entity.getInfoJson().isEmpty()) {
          continue;
        }
        JsonObject info = parse(entity.getInfoJson());
        // Never keep request payloads resident in memory.
        info.remove("request");
        Job j = new Job(info);
        jobs.put(j.uid, j);
        if (ACTIVE_STATES.contains(s(j.info, "state"))) {
          j.set(
              "state",
              "已中止",
              "error",
              "执行".equals(s(j.info, "type")) ? "中断，写入状态须人工核对" : "重启后可继续");
          persistJob(j, entity.getRequestJson());
        }
      }
    } catch (Exception e) {
      log.warn("Failed to restore persisted async tasks: {}", e.getMessage(), e);
    }
  }

  @PreDestroy
  public void shutdown() {
    for (Job j : jobs.values()) {
      j.stop = true;
      j.cancelActiveFutures();
      notifyTaskWaiters(j.uid);
    }
    for (String taskId : taskWaitLocks.keySet()) {
      notifyTaskWaiters(taskId);
    }
    pool.shutdownNow();
    batchItemPool.shutdownNow();
  }

  public JsonObject getTask(String taskId) {
    return find(taskId).snapshot();
  }

  /**
   * 事件驱动等待任务进入终态或超时（无忙轮询），返回与 getTask(taskId) 一致的最新任务快照。
   */
  public JsonObject waitForTask(String taskId, long waitMs) {
    return waitForTask(taskId, waitMs, null);
  }

  /**
   * 事件驱动等待任务进入终态或超时，并在任务进度变化时回调 {@code onProgress}（用于 SSE 实时进度推送）。
   */
  public JsonObject waitForTask(
      String taskId, long waitMs, java.util.function.Consumer<JsonObject> onProgress) {
    Job j = find(taskId);
    if (waitMs <= 0L || isJobTerminal(j)) {
      return j.snapshot();
    }
    long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs);
    Object lock = getTaskWaitLock(j.uid);
    int lastCount = n(j.snapshot(), "count", 0);
    String lastState = s(j.snapshot(), "state");

    while (true) {
      JsonObject progressSnap = null;
      synchronized (lock) {
        if (isJobTerminal(j) || jobs.get(j.uid) != j) {
          break;
        }
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
          break;
        }
        long waitMillis = remainingNanos / 1_000_000L;
        int waitNanos = (int) (remainingNanos % 1_000_000L);
        if (waitMillis == 0L && waitNanos == 0) {
          break;
        }
        try {
          lock.wait(waitMillis, waitNanos);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          break;
        }
        if (onProgress != null && !isJobTerminal(j)) {
          JsonObject cur = j.snapshot();
          int curCount = n(cur, "count", 0);
          String curState = s(cur, "state");
          if (curCount != lastCount || !curState.equals(lastState)) {
            lastCount = curCount;
            lastState = curState;
            progressSnap = cur;
          }
        }
      }
      if (progressSnap != null) {
        try {
          onProgress.accept(progressSnap);
        } catch (Throwable ignored) {
        }
      }
    }
    return j.snapshot();
  }

  /**
   * 按单调递增日志游标增量拉取任务日志，返回 {logs, cursor, nextCursor, totalLogs, droppedBefore}。
   */
  public JsonObject getTaskLogsSince(String taskId, int cursor) {
    return find(taskId).logsSince(cursor);
  }

  /**
   * 列出最近异步任务摘要（支持按类型过滤与上限控制）。
   */
  public JsonObject listTasksSummary(String type, int limit) {
    String normalizedType = normalizeTaskTypeFilter(type);
    int safeLimit = limit <= 0 ? 20 : Math.min(limit, 100);
    List<Job> sorted = new ArrayList<Job>(jobs.values());
    Collections.sort(
        sorted,
        new Comparator<Job>() {
          @Override
          public int compare(Job a, Job b) {
            return Long.compare(a.epoch(), b.epoch()) * -1;
          }
        });
    int total = 0;
    JsonArray items = new JsonArray();
    for (Job j : sorted) {
      JsonObject snap = j.snapshot();
      if (normalizedType != null && !normalizedType.equals(s(snap, "type"))) {
        continue;
      }
      total++;
      if (items.size() < safeLimit) {
        items.add(snap);
      }
    }
    return jo(
        "total",
        total,
        "limit",
        safeLimit,
        "hasMore",
        items.size() < total,
        "items",
        items);
  }

  /**
   * 供 MCP start_batch_task 调用的异步批量任务入口（强制禁用自动提交写操作），
   * 返回 {taskId, batchId, type, state, total, name}。
   */
  public JsonObject startMcpBatchTask(String type, JsonObject request) throws Exception {
    String normalizedType = normalizeMcpBatchType(type);
    JsonObject req = request == null ? new JsonObject() : request.deepCopy();
    if (arr(req, "ids").size() == 0 && arr(req, "caseIds").size() > 0) {
      req.add("ids", arr(req, "caseIds").deepCopy());
    }
    req.addProperty("confirmWrite", false);
    req.addProperty("commit", false);

    JsonObject snap = startTask(normalizedType, req);
    String taskId = s(snap, "id");
    String batchId = "执行".equals(normalizedType) ? taskId : "";
    if ("执行".equals(normalizedType) && !taskId.isEmpty()) {
      String customName = s(req, "batchName").trim();
      String customNote = s(req, "note").trim();
      if (!customName.isEmpty() || !customNote.isEmpty()) {
        String effectiveName = customName.isEmpty() ? s(snap, "name") : customName;
        stateService.updateBatch(taskId, effectiveName, customNote);
      }
    }
    return jo(
        "taskId",
        taskId,
        "batchId",
        batchId,
        "type",
        normalizedType,
        "state",
        s(snap, "state"),
        "total",
        n(snap, "total", 0),
        "name",
        s(snap, "name"));
  }

  public JsonArray listTasks() {
    List<Job> sorted = new ArrayList<Job>(jobs.values());
    Collections.sort(
        sorted,
        new Comparator<Job>() {
          @Override
          public int compare(Job a, Job b) {
            return Long.compare(a.epoch(), b.epoch()) * -1;
          }
        });
    JsonArray list = new JsonArray();
    for (Job j : sorted) {
      list.add(j.snapshot());
    }
    return list;
  }

  public JsonObject startTask(String type, JsonObject req) throws Exception {
    require(ALLOWED_TYPES.contains(type), "未知任务");
    JsonObject q = req == null ? new JsonObject() : req.deepCopy();
    String uid = id();
    String title = type + " · " + now() + " · " + uid.substring(0, 5);

    JsonArray scanServices = new JsonArray();
    JsonArray scanProgress = new JsonArray();
    if ("扫描".equals(type)) {
      JsonArray rawRepos = arr(q, "repos");
      require(rawRepos.size() > 0, "请选择微服务");
      JsonArray dedupRepos = new JsonArray();
      Set<String> seenRepoIds = new LinkedHashSet<String>();
      for (JsonElement el : rawRepos) {
        require(el != null && el.isJsonObject(), "微服务配置项格式无效");
        JsonObject rp = el.getAsJsonObject();
        String repoId = s(rp, "id").trim();
        require(!repoId.isEmpty(), "缺少微服务 ID");
        if (!seenRepoIds.add(repoId)) {
          continue;
        }
        rp.addProperty("id", repoId);
        JsonObject reg = stateService.getItem("repos", repoId);
        for (String key : REPO_COPY_KEYS) {
          rp.addProperty(key, s(reg, key));
        }
        String repoPath = s(rp, "path");
        String repoName = s(rp, "name");
        String resolvedBefore;
        String resolvedAfter;
        try (Git g = gitScanEngine.openGit(repoPath)) {
          resolvedBefore = gitScanEngine.resolveCommitId(g.getRepository(), s(rp, "before"));
          resolvedAfter = gitScanEngine.resolveCommitId(g.getRepository(), s(rp, "after"));
        }
        require(!resolvedBefore.equals(resolvedAfter), repoName + " 对比的前后版本指向同一个 Commit");
        rp.addProperty("before", resolvedBefore);
        rp.addProperty("after", resolvedAfter);
        dedupRepos.add(rp);
        scanServices.add(repoName);
        scanProgress.add(jo("id", repoId, "name", repoName, "before", resolvedBefore,
            "after", resolvedAfter, "state", "等待中", "errors", 0));
      }
      require(dedupRepos.size() > 0, "请选择微服务");
      q.add("repos", dedupRepos);
    } else {
      JsonArray rawIds = arr(q, "ids");
      require(rawIds.size() > 0, "请选择用例");
      List<String> orderedIds = new ArrayList<String>(rawIds.size());
      Set<String> seen = new HashSet<String>();
      for (JsonElement el : rawIds) {
        require(el != null && el.isJsonPrimitive(), "用例编号无效");
        String caseId = el.getAsString();
        if (seen.add(caseId)) {
          orderedIds.add(caseId);
        }
      }
      Map<String, JsonObject> batchLoaded = loadCasesByIds(orderedIds);
      JsonArray list = new JsonArray();
      for (String caseId : orderedIds) {
        JsonObject loaded = batchLoaded.get(caseId);
        if (loaded != null) {
          list.add(loaded.deepCopy());
        } else {
          list.add(stateService.getItem("cases", caseId).deepCopy());
        }
      }
      q.add("items", list);
      if ("执行".equals(type)) {
        stateService.createBatch(uid, title, "", now());
      }
    }

    long createdEpoch = System.currentTimeMillis();
    JsonObject info =
        jo(
            "id",
            uid,
            "name",
            title,
            "time",
            now(),
            "epoch",
            createdEpoch,
            "startedEpoch",
            createdEpoch,
            "state",
            "排队中",
            "type",
            type,
            "done",
            new JsonArray(),
            "count",
            0,
            "total",
            arr(q, "items").size(),
            "log",
            new JsonArray(),
            "found",
            0);
    Job j = new Job(info);
    if ("扫描".equals(type)) {
      j.set("services", scanServices, "scanProgress", scanProgress, "deep", b(q, "deep"));
    } else if ("执行".equals(type)) {
      j.set("passed", 0, "failed", 0, "review", 0, "skipped", 0);
    }
    launch(j, q, true);
    return j.snapshot();
  }

  public JsonObject getLogs(String taskId) {
    return find(taskId).logs();
  }

  public JsonObject stopTask(String taskId) {
    Job j = find(taskId);
    synchronized (j) {
      if (j.active) {
        j.set("state", "取消中");
        j.stop = true;
      }
    }
    j.cancelActiveFutures();
    notifyTaskWaiters(j.uid);
    return j.snapshot();
  }

  public JsonObject resumeTask(String taskId) throws Exception {
    Job j = find(taskId);
    launch(j, null, false);
    return j.snapshot();
  }

  public JsonObject getScanResults(String taskId) {
    Job j = find(taskId);
    require("扫描".equals(s(j.info, "type")), "需要扫描任务");
    JsonArray paths = new JsonArray();
    JsonArray cases = new JsonArray();
    List<TaskScanFileEntity> files = taskMapper.findScanFilesByTaskId(j.uid);
    if (files != null) {
      for (TaskScanFileEntity file : files) {
        if (file == null || file.getResultJson() == null || file.getResultJson().isEmpty()) {
          continue;
        }
        JsonObject f = parse(file.getResultJson());
        paths.addAll(arr(f, "changes"));
        cases.addAll(arr(f, "cases"));
      }
    }
    return jo("changes", paths, "cases", cases);
  }

  public JsonArray importScanCases(JsonObject req) {
    if (req.has("scanId")) {
      Set<String> selected = new HashSet<String>();
      for (JsonElement el : arr(req, "ids")) {
        require(el != null && el.isJsonPrimitive(), "扫描结果编号无效");
        selected.add(el.getAsString());
      }
      JsonArray chosen = new JsonArray();
      for (JsonElement el : arr(getScanResults(s(req, "scanId")), "cases")) {
        if (selected.contains(s(el.getAsJsonObject(), "id"))) {
          chosen.add(el);
        }
      }
      require(chosen.size() > 0 && chosen.size() == selected.size(), "请选择有效的扫描结果");
      return stateService.addScannedCases(chosen);
    } else {
      return stateService.addScannedCases(arr(req, "items"));
    }
  }

  @Transactional
  public void deleteTask(String taskId) {
    Job j = find(taskId);
    synchronized (j) {
      require(jobs.get(j.uid) == j, "任务不存在");
      require(!j.active, "运行中的任务不可删除，请先停止");
      taskMapper.deleteScanFilesByTaskId(j.uid);
      taskMapper.deleteTaskById(j.uid);
      jobs.remove(j.uid, j);
    }
    notifyTaskWaiters(j.uid);
    taskWaitLocks.remove(j.uid);
  }

  @Transactional
  public JsonObject deleteTasks(List<String> taskIds) {
    int deleted = 0;
    int skippedActive = 0;
    if (taskIds != null) {
      Set<String> uniqueIds = new LinkedHashSet<String>();
      for (String tid : taskIds) {
        if (tid != null && !tid.trim().isEmpty()) {
          uniqueIds.add(tid.trim());
        }
      }
      List<Job> removedJobs = new ArrayList<Job>();
      List<String> idsToDelete = new ArrayList<String>();
      for (String tid : uniqueIds) {
        Job j = jobs.get(tid);
        if (j == null) {
          continue;
        }
        synchronized (j) {
          if (jobs.get(j.uid) != j) {
            continue;
          }
          if (j.active) {
            skippedActive++;
            continue;
          }
          if (jobs.remove(j.uid, j)) {
            removedJobs.add(j);
            idsToDelete.add(j.uid);
          }
        }
      }
      if (!idsToDelete.isEmpty()) {
        try {
          int chunkSize = 500;
          for (int i = 0; i < idsToDelete.size(); i += chunkSize) {
            List<String> chunk =
                idsToDelete.subList(i, Math.min(i + chunkSize, idsToDelete.size()));
            taskMapper.deleteScanFilesByTaskIds(chunk);
            taskMapper.deleteTasksByIds(chunk);
          }
          deleted = idsToDelete.size();
          for (String removedId : idsToDelete) {
            notifyTaskWaiters(removedId);
            taskWaitLocks.remove(removedId);
          }
        } catch (RuntimeException e) {
          for (Job restored : removedJobs) {
            jobs.putIfAbsent(restored.uid, restored);
          }
          throw e;
        }
      }
    }
    return jo("ok", true, "deleted", deleted, "skippedActive", skippedActive, "tasks", listTasks());
  }

  private void launch(final Job j, JsonObject initialRequest, boolean publishInMap)
      throws Exception {
    final JsonObject requestPayload;
    final String persistedRequestJson;
    synchronized (j) {
      require(!j.active && !"完成".equals(s(j.info, "state")), "任务正在执行或已完成");

      if (initialRequest != null) {
        requestPayload = initialRequest.deepCopy();
        persistedRequestJson = G_COMPACT.toJson(requestPayload);
      } else {
        AsyncTaskEntity stored = taskMapper.findTaskById(j.uid);
        require(
            stored != null && stored.getRequestJson() != null && !stored.getRequestJson().isEmpty(),
            "任务请求参数已清理或不存在，无法继续");
        persistedRequestJson = stored.getRequestJson();
        requestPayload = parse(persistedRequestJson);
      }

      boolean isWriteExec =
          "执行".equals(s(j.info, "type"))
              && (b(requestPayload, "confirmWrite") || b(requestPayload, "commit"));
      // Expose only the eligibility flag, never the persisted SQL request.
      if ("执行".equals(s(j.info, "type"))) {
        j.info.addProperty("resumeAllowed", !isWriteExec);
      }
      require(
          !isWriteExec || n(j.info, "started", 0) == 0,
          "含写操作的执行批次禁止自动重放，请重新选择");

      long startedEpoch = System.currentTimeMillis();
      j.stop = false;
      j.set("state", "排队中", "started", 1, "startedEpoch", startedEpoch, "error", "");
      try {
        persistJob(j, persistedRequestJson);
      } catch (Exception e) {
        j.set("state", "保存失败", "error", e.toString());
        throw e;
      }
      j.active = true;
      if (publishInMap) {
        jobs.put(j.uid, j);
      }
    }

    try {
      pool.submit(
          new Runnable() {
            @Override
            public void run() {
              // Local reference to request payload is released automatically when this worker finishes.
              JsonObject req = requestPayload;
              try {
                j.set("state", "运行中");
                persistJob(j, persistedRequestJson);
                notifyTaskWaiters(j.uid);
                if ("扫描".equals(s(j.info, "type"))) {
                  scanJob(j, req, persistedRequestJson);
                } else {
                  batchJob(j, req, persistedRequestJson);
                }
                j.set("state", j.stop ? "已中止" : "完成", "current", "");
              } catch (CancellationException e) {
                j.set("state", "已中止", "current", "");
              } catch (Throwable e) {
                j.set("state", "失败", "error", e.toString(), "current", "");
                j.log(e.toString());
              } finally {
                synchronized (j) {
                  j.active = false;
                  try {
                    persistJob(j, persistedRequestJson);
                  } catch (Exception e) {
                    j.set("state", "保存失败", "error", e.toString());
                  }
                }
                notifyTaskWaiters(j.uid);
              }
            }
          });
    } catch (RuntimeException e) {
      synchronized (j) {
        j.active = false;
        j.set("state", "失败", "error", e.toString());
      }
      notifyTaskWaiters(j.uid);
      throw e;
    }
  }

  private void scanJob(final Job j, JsonObject q, String persistedRequestJson) throws Exception {
    int total = 0;
    BooleanSupplier cancelled =
        new BooleanSupplier() {
          @Override
          public boolean getAsBoolean() {
            return j.stop;
          }
        };
    Consumer<String> progress =
        new Consumer<String>() {
          @Override
          public void accept(String msg) {
            j.set("current", msg);
          }
        };
    Consumer<String> logger =
        new Consumer<String>() {
          @Override
          public void accept(String msg) {
            j.log(msg);
          }
        };

    for (JsonElement el : arr(q, "repos")) {
      j.check();
      JsonObject rp = el.getAsJsonObject();
      j.scanStage(rp, "扫描中");
      j.set("current", "比对版本和公共 SQL 依赖 · " + s(rp, "name"));
      try (Git g = gitScanEngine.openGit(s(rp, "path"))) {
        GitScanEngine.SnapshotPair pair =
            gitScanEngine.openSnapshotPair(
                g.getRepository(),
                s(rp, "before"),
                s(rp, "after"),
                b(q, "deep"),
                cancelled,
                progress,
                logger);
        final GitScanEngine.Snapshot a = pair.before;
        final GitScanEngine.Snapshot z = pair.after;
        final boolean deep = b(q, "deep");
        Set<String> paths = pair.affectedPaths();

        total += paths.size();
        j.set("total", Math.max(total, n(j.info, "total", 0)));

        List<String> pendingPaths = new ArrayList<String>();
        for (String path : paths) {
          String key = UUID.nameUUIDFromBytes(utf(s(rp, "id") + ":" + path)).toString();
          if (!j.done(key)) {
            pendingPaths.add(path);
          }
        }

        if (pendingPaths.size() < SCAN_ANALYZE_PARALLEL_THRESHOLD) {
          for (String path : pendingPaths) {
            j.check();
            j.set("current", s(rp, "name") + " / " + path);
            ScanFileOutcome outcome = analyzeScanPath(j, rp, path, a, z, deep);
            persistScanOutcome(j, rp, outcome, persistedRequestJson);
          }
        } else {
          for (int offset = 0; offset < pendingPaths.size(); offset += SCAN_ANALYZE_CHUNK_SIZE) {
            j.check();
            int end = Math.min(pendingPaths.size(), offset + SCAN_ANALYZE_CHUNK_SIZE);
            List<Future<ScanFileOutcome>> futures =
                new ArrayList<Future<ScanFileOutcome>>(end - offset);
            for (int i = offset; i < end; i++) {
              final String path = pendingPaths.get(i);
              Future<ScanFileOutcome> submitted =
                  batchItemPool.submit(
                      new Callable<ScanFileOutcome>() {
                        @Override
                        public ScanFileOutcome call() {
                          if (j.stop) {
                            throw new CancellationException();
                          }
                          return analyzeScanPath(j, rp, path, a, z, deep);
                        }
                      });
              j.activeFutures.add(submitted);
              futures.add(submitted);
            }
            boolean chunkDone = false;
            try {
              for (int i = 0; i < futures.size(); i++) {
                Future<ScanFileOutcome> f = futures.get(i);
                if (j.stop) {
                  throw new CancellationException();
                }
                ScanFileOutcome outcome;
                try {
                  outcome = f.get();
                } catch (ExecutionException ee) {
                  Throwable cause = ee.getCause();
                  if (cause instanceof CancellationException) {
                    throw (CancellationException) cause;
                  }
                  if (cause instanceof Exception) {
                    throw (Exception) cause;
                  }
                  throw new RuntimeException(cause != null ? cause : ee);
                } catch (InterruptedException ie) {
                  Thread.currentThread().interrupt();
                  throw new CancellationException();
                } finally {
                  j.activeFutures.remove(f);
                }
                j.set("current", s(rp, "name") + " / " + outcome.path);
                persistScanOutcome(j, rp, outcome, persistedRequestJson);
              }
              chunkDone = true;
            } finally {
              if (!chunkDone) {
                for (Future<ScanFileOutcome> f : futures) {
                  f.cancel(true);
                }
                boolean interrupted = false;
                for (Future<ScanFileOutcome> f : futures) {
                  try {
                    while (true) {
                      try {
                        f.get();
                        break;
                      } catch (InterruptedException ie) {
                        interrupted = true;
                      } catch (CancellationException | ExecutionException ignored) {
                        break;
                      }
                    }
                  } finally {
                    j.activeFutures.remove(f);
                  }
                }
                if (interrupted) {
                  Thread.currentThread().interrupt();
                }
              }
            }
          }
        }
        j.scanStage(rp, "完成");
      } catch (CancellationException e) {
        j.scanStage(rp, "已中止");
        throw e;
      } catch (Exception e) {
        j.scanStage(rp, "失败");
        throw e;
      }
    }
  }

  private static final class ScanFileOutcome {
    final String key;
    final String path;
    final JsonObject found;
    final String errorMessage;

    ScanFileOutcome(String key, String path, JsonObject found, String errorMessage) {
      this.key = key;
      this.path = path;
      this.found = found;
      this.errorMessage = errorMessage;
    }
  }

  private ScanFileOutcome analyzeScanPath(
      Job j,
      JsonObject rp,
      String path,
      GitScanEngine.Snapshot a,
      GitScanEngine.Snapshot z,
      boolean deep) {
    String key = UUID.nameUUIDFromBytes(utf(s(rp, "id") + ":" + path)).toString();
    try {
      JsonObject found =
          gitScanEngine.analyze(
              rp,
              a.one(path),
              z.one(path),
              a.fragments,
              z.fragments,
              deep ? z.javaFiles : null);
      for (JsonElement c : arr(found, "cases")) {
        JsonObject o = c.getAsJsonObject();
        o.addProperty("repoId", s(rp, "id"));
        o.addProperty("service", s(rp, "name"));
        o.addProperty("group", s(rp, "id") + "|" + s(o, "name"));
        o.addProperty("scanId", j.uid);
      }
      for (JsonElement ch : arr(found, "changes")) {
        if (ch != null && ch.isJsonObject()) {
          JsonObject o = ch.getAsJsonObject();
          if (s(o, "service").isEmpty()) {
            o.addProperty("service", s(rp, "name"));
          }
        }
      }
      return new ScanFileOutcome(key, path, found, null);
    } catch (Exception e) {
      String errMsg = e.getMessage() == null ? e.toString() : e.getMessage();
      JsonObject found =
          jo(
              "changes",
              Collections.singletonList(
                  jo("service", s(rp, "name"), "path", path, "status", "未处理 · " + errMsg)));
      return new ScanFileOutcome(key, path, found, errMsg);
    }
  }

  private void persistScanOutcome(
      Job j, JsonObject rp, ScanFileOutcome outcome, String persistedRequestJson) {
    if (outcome.errorMessage != null) {
      j.scanStage(rp, "文件异常");
      j.log(outcome.errorMessage);
    }
    TaskScanFileEntity fileEntity =
        new TaskScanFileEntity(j.uid, outcome.key, null, G_COMPACT.toJson(outcome.found));
    if (taskMapper.updateScanFile(fileEntity) == 0) {
      taskMapper.insertScanFile(fileEntity);
    }
    j.finish(outcome.key, s(rp, "name") + " / " + outcome.path, arr(outcome.found, "cases").size());
    notifyTaskWaiters(j.uid);
    persistJobThrottled(j, persistedRequestJson);
  }

  private void batchJob(final Job j, final JsonObject q, final String persistedRequestJson)
      throws Exception {
    j.check();
    final boolean isParamJob = "参数".equals(s(j.info, "type"));
    final int concurrency = isParamJob ? BATCH_PARAM_CONCURRENCY : BATCH_EXEC_CONCURRENCY;
    List<JsonObject> pendingItems = new ArrayList<JsonObject>();
    for (JsonElement el : arr(q, "items")) {
      if (el == null || !el.isJsonObject()) {
        continue;
      }
      JsonObject c = el.getAsJsonObject();
      if (!j.done(s(c, "id"))) {
        pendingItems.add(c);
      }
    }
    if (pendingItems.isEmpty()) {
      return;
    }

    final Semaphore sem = new Semaphore(concurrency);
    List<Future<Void>> futures = new ArrayList<Future<Void>>(pendingItems.size());
    CancellationException cancelled = null;
    Throwable fatal = null;

    try {
      for (final JsonObject c : pendingItems) {
        j.check();
        while (!sem.tryAcquire(100L, TimeUnit.MILLISECONDS)) {
          j.check();
        }
        boolean submitted = false;
        try {
          j.check();
          Future<Void> f =
              batchItemPool.submit(
                  new Callable<Void>() {
                    @Override
                    public Void call() throws Exception {
                      try {
                        if (j.stop || Thread.currentThread().isInterrupted()) {
                          return null;
                        }
                        executeBatchItem(j, q, c, isParamJob, persistedRequestJson);
                        return null;
                      } finally {
                        sem.release();
                      }
                    }
                  });
          j.activeFutures.add(f);
          futures.add(f);
          if (j.stop) {
            f.cancel(true);
          }
          submitted = true;
        } finally {
          if (!submitted) {
            sem.release();
          }
        }
      }
    } catch (CancellationException ce) {
      cancelled = ce;
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
      cancelled = new CancellationException();
    } finally {
      if (j.stop || cancelled != null) {
        j.cancelActiveFutures();
      }
      for (Future<Void> f : futures) {
        try {
          if (j.stop || cancelled != null) {
            f.cancel(true);
          }
          f.get();
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          if (cancelled == null) {
            cancelled = new CancellationException();
          }
        } catch (ExecutionException ee) {
          if (fatal == null) {
            fatal = ee.getCause() != null ? ee.getCause() : ee;
          }
        } catch (CancellationException ce) {
          if (cancelled == null) {
            cancelled = ce;
          }
        } finally {
          j.activeFutures.remove(f);
        }
      }
    }

    if (cancelled != null) {
      throw cancelled;
    }
    if (fatal != null) {
      if (fatal instanceof Exception) {
        throw (Exception) fatal;
      }
      if (fatal instanceof Error) {
        throw (Error) fatal;
      }
      throw new RuntimeException(fatal);
    }
  }

  private void executeBatchItem(
      Job j, JsonObject q, JsonObject c, boolean isParamJob, String persistedRequestJson)
      throws Exception {
    String key = s(c, "id");
    String caseName = s(c, "name");
    j.set("current", caseName);
    int added = 0;
    try {
      if (StateService.excluded(stateService.getItem("cases", key))) {
        j.tally("skipped");
        j.log(caseName + " · 已处理，恢复后可再次批量执行");
      } else if (isParamJob) {
        JsonObject gen =
            sqlParameterSampler.generate(c, n(c, "variant", 1) > 1 ? 1 : n(q, "max", 3), null);
        JsonArray candidates = arr(gen, "candidates");
        synchronized (caseUpdateLock) {
          JsonObject live = stateService.getItem("cases", key);
          require(live.equals(c), "用例已被编辑，跳过覆盖");
          String groupKey = s(c, "group").isEmpty() ? key : s(c, "group");
          List<JsonObject> existingInGroup =
              groupKey.isEmpty()
                  ? new ArrayList<JsonObject>()
                  : new ArrayList<JsonObject>(stateService.findCasesByGroupKey(groupKey));
          for (JsonElement item : candidates) {
            JsonObject candidate = item.getAsJsonObject();
            if (added > 0 && !b(candidate, "sampled")) {
              continue;
            }
            JsonObject saved = c.deepCopy();
            if (added > 0) {
              saved.addProperty("id", id());
            }
            if (s(saved, "group").isEmpty()) {
              saved.addProperty("group", key);
            }
            if (b(candidate, "sampled")) {
              saved.add("params", obj(candidate, "params"));
            }
            if (added > 0) {
              boolean dup = false;
              for (JsonObject old : existingInGroup) {
                if (!s(old, "group").equals(s(saved, "group"))
                    || !s(old, "scanId").equals(s(saved, "scanId"))) {
                  continue;
                }
                if (s(old, "oldScript").equals(s(saved, "oldScript"))
                    && s(old, "newScript").equals(s(saved, "newScript"))
                    && s(old, "source").equals(s(saved, "source"))
                    && s(old, "target").equals(s(saved, "target"))
                    && obj(old, "params").equals(obj(saved, "params"))) {
                  dup = true;
                  break;
                }
              }
              if (dup) {
                continue;
              }
            }
            if (!b(candidate, "sampled")) {
              j.tally("pending");
            }
            saved.addProperty("origin", s(candidate, "note"));
            saved.addProperty("status", b(candidate, "sampled") ? "参数已就绪" : "待 DevAgent 补充");
            saved.addProperty("pending", !b(candidate, "sampled"));
            saved.add("trials", arr(gen, "trials"));
            saved.addProperty("variant", added == 0 ? n(c, "variant", 1) : added + 1);
            saved.addProperty("paramJob", j.uid);
            if (added == 0) stateService.updateCaseParams(c, saved);
            else stateService.putCaseDirect(saved);
            existingInGroup.add(saved);
            added++;
          }
        }
      } else {
        JsonObject runCase = c.deepCopy();
        if (!StateService.needsParameters(c)) runCase.addProperty("pending", false);
        if (b(q, "autoSample") && b(runCase, "pending")) {
          require(stateService.getItem("cases", key).equals(c), "用例已被编辑");
          JsonObject gen;
          try {
            gen = sqlParameterSampler.generate(c, 1, null);
          } catch (Exception failure) {
            gen = jo("error", failure.getMessage());
          }
          JsonArray candidates = arr(gen, "candidates");
          JsonObject first = candidates.size() == 0 ? jo() : candidates.get(0).getAsJsonObject();
          boolean ready = b(first, "sampled");
          runCase.add("trials", arr(gen, "trials"));
          runCase.addProperty("origin", gen.has("error") ? s(gen, "error") : s(first, "note"));
          runCase.addProperty("pending", !ready);
          runCase.addProperty("status", ready ? "参数已就绪" : "待 DevAgent 补充");
          if (ready) runCase.add("params", obj(first, "params"));
          stateService.updateCaseParams(c, runCase);
          if (!ready) {
            j.tally("pending");
            j.log(caseName + " · " + s(runCase, "origin"));
            j.finish(key, caseName, 0);
            notifyTaskWaiters(j.uid);
            persistJobThrottled(j, persistedRequestJson);
            return;
          }
        }
        runCase.addProperty("batch", j.uid);
        runCase.addProperty("confirmWrite", b(q, "confirmWrite"));
        runCase.addProperty("commit", !b(q, "autoSample") && b(q, "commit"));
        runCase.addProperty("confirmRisk", false);
        applyBatchCompareOptions(runCase, q);
        String why = sqlExecutionEngine.batchSkipReason(runCase);
        if (!why.isEmpty()) {
          j.tally("skipped");
          j.log(caseName + " · 跳过：" + why);
          sqlExecutionEngine.record(runCase, jo("status", "跳过", "error", why));
        } else {
          JsonObject r = sqlExecutionEngine.execute(runCase);
          String st = s(r, "status");
          if ("执行通过".equals(st) || "测试通过".equals(st)) {
            j.tally("passed");
          } else if ("空结果一致".equals(st)) {
            j.tally("empty");
          } else if (st.contains("失败")) {
            j.tally("failed");
            j.sampleIssue("failureSample", caseName, st);
          } else {
            j.tally("review");
            j.sampleIssue("reviewSample", caseName, st);
          }
          added = 1;
        }
      }
    } catch (Exception e) {
      if (j.stop || Thread.currentThread().isInterrupted()) {
        return;
      }
      String errMsg = e.getMessage() == null ? e.toString() : e.getMessage();
      j.tally(isParamJob ? "pending" : "skipped");
      j.log(caseName + " · " + errMsg);
      if (!isParamJob) {
        JsonObject runCase = c.deepCopy();
        runCase.addProperty("batch", j.uid);
        sqlExecutionEngine.record(runCase, jo("status", "跳过", "error", errMsg));
      } else {
        synchronized (caseUpdateLock) {
          JsonObject live;
          try {
            live = stateService.getItem("cases", key);
          } catch (IllegalArgumentException ignored) {
            live = null;
          }
          if (live != null && live.equals(c)) {
            live.addProperty("pending", true);
            live.addProperty("status", "待 DevAgent 补充");
            live.addProperty("origin", errMsg);
            stateService.updateCaseParams(c, live);
          }
        }
      }
    }
    if (j.stop || Thread.currentThread().isInterrupted()) {
      return;
    }
    j.finish(key, caseName, added);
    notifyTaskWaiters(j.uid);
    persistJobThrottled(j, persistedRequestJson);
  }

  private Map<String, JsonObject> loadCasesByIds(List<String> orderedIds) {
    Map<String, JsonObject> map = new HashMap<String, JsonObject>();
    if (orderedIds == null || orderedIds.isEmpty()) {
      return map;
    }
    int chunkSize = 500;
    for (int i = 0; i < orderedIds.size(); i += chunkSize) {
      List<String> chunk = orderedIds.subList(i, Math.min(i + chunkSize, orderedIds.size()));
      List<TestCaseEntity> rows = taskMapper.findCasesByIds(chunk);
      if (rows != null) {
        for (TestCaseEntity row : rows) {
          if (row != null
              && row.getId() != null
              && row.getPayloadJson() != null
              && !row.getPayloadJson().isEmpty()) {
            map.put(row.getId(), parse(row.getPayloadJson()));
          }
        }
      }
    }
    return map;
  }

  private void persistJobThrottled(Job j, String requestJson) {
    synchronized (j) {
      j.dirtyCount++;
      long nowMs = System.currentTimeMillis();
      if (j.dirtyCount < PERSIST_BATCH_COUNT && (nowMs - j.lastPersistMs) < PERSIST_INTERVAL_MS) {
        return;
      }
      persistJobLocked(j, requestJson, nowMs);
    }
  }

  private void persistJob(Job j, String requestJson) {
    synchronized (j) {
      persistJobLocked(j, requestJson, System.currentTimeMillis());
    }
  }

  private void persistJobLocked(Job j, String requestJson, long nowMs) {
    AsyncTaskEntity progressEntity =
        new AsyncTaskEntity(
            j.uid,
            j.epoch(),
            s(j.info, "type"),
            s(j.info, "state"),
            G_COMPACT.toJson(j.info),
            null);
    // Lightweight progress update: never rewrites the multi-MB request_json CLOB on every flush.
    if (taskMapper.updateTaskProgress(progressEntity) == 0) {
      String reqJson = requestJson;
      if (reqJson == null) {
        AsyncTaskEntity existing = taskMapper.findTaskById(j.uid);
        reqJson = existing == null ? null : existing.getRequestJson();
      }
      progressEntity.setRequestJson(reqJson);
      if (taskMapper.updateTask(progressEntity) == 0) {
        taskMapper.insertTask(progressEntity);
      }
    }
    j.lastPersistMs = nowMs;
    j.dirtyCount = 0;
  }

  private Job find(String taskId) {
    require(taskId != null && !taskId.isEmpty(), "任务不存在");
    Job j = jobs.get(taskId);
    require(j != null, "任务不存在");
    return j;
  }

  private Object getTaskWaitLock(String taskId) {
    Object existing = taskWaitLocks.get(taskId);
    if (existing != null) {
      return existing;
    }
    Object created = new Object();
    Object raced = taskWaitLocks.putIfAbsent(taskId, created);
    return raced != null ? raced : created;
  }

  private void notifyTaskWaiters(String taskId) {
    if (taskId == null || taskId.isEmpty()) {
      return;
    }
    Object lock = taskWaitLocks.get(taskId);
    if (lock != null) {
      synchronized (lock) {
        lock.notifyAll();
      }
    }
  }

  private static boolean isJobTerminal(Job j) {
    synchronized (j) {
      if (j.active) {
        return false;
      }
      return !ACTIVE_STATES.contains(s(j.info, "state"));
    }
  }

  private static String normalizeTaskTypeFilter(String type) {
    if (type == null) {
      return null;
    }
    String trimmed = type.trim();
    if (trimmed.isEmpty() || "all".equalsIgnoreCase(trimmed)) {
      return null;
    }
    if (ALLOWED_TYPES.contains(trimmed)) {
      return trimmed;
    }
    String lower = trimmed.toLowerCase(Locale.ROOT);
    if ("scan".equals(lower)) {
      return "扫描";
    }
    if ("exec".equals(lower)
        || "execute".equals(lower)
        || "run".equals(lower)
        || "select".equals(lower)
        || "batch_exec".equals(lower)
        || "batch_run".equals(lower)) {
      return "执行";
    }
    if ("param".equals(lower)
        || "params".equals(lower)
        || "sample".equals(lower)
        || "generate".equals(lower)
        || "batch_param".equals(lower)) {
      return "参数";
    }
    return trimmed;
  }

  private static String normalizeMcpBatchType(String type) {
    String normalized = normalizeTaskTypeFilter(type);
    require(
        "执行".equals(normalized) || "参数".equals(normalized),
        "批量任务类型仅支持 执行/参数 (exec/param)");
    return normalized;
  }

  private static void applyBatchCompareOptions(JsonObject target, JsonObject src) {
    if (target == null || src == null) {
      return;
    }
    JsonObject merged =
        (target.has("compareOptions") && target.get("compareOptions").isJsonObject())
            ? obj(target, "compareOptions").deepCopy()
            : new JsonObject();
    if (src.has("compareOptions") && src.get("compareOptions").isJsonObject()) {
      JsonObject co = src.getAsJsonObject("compareOptions");
      for (String key : COMPARE_OPTION_KEYS) {
        if (co.has(key) && !co.get(key).isJsonNull()) {
          merged.add(key, co.get(key).deepCopy());
          target.add(key, co.get(key).deepCopy());
        }
      }
    }
    for (String key : COMPARE_OPTION_KEYS) {
      if (src.has(key) && !src.get(key).isJsonNull()) {
        merged.add(key, src.get(key).deepCopy());
        target.add(key, src.get(key).deepCopy());
      }
    }
    if (merged.size() > 0) {
      target.add("compareOptions", merged);
    }
  }

  private static final class Job {
    final JsonObject info;
    final String uid;
    final Set<String> doneSet = new HashSet<String>();
    final Set<Future<?>> activeFutures =
        Collections.newSetFromMap(new ConcurrentHashMap<Future<?>, Boolean>());
    volatile boolean stop;
    volatile boolean active;
    long lastPersistMs;
    int dirtyCount;
    int logBaseIndex;

    void cancelActiveFutures() {
      for (Future<?> f : activeFutures) {
        if (f != null) {
          f.cancel(true);
        }
      }
    }

    Job(JsonObject o) {
      this.info = o;
      this.uid = s(o, "id");
      this.logBaseIndex = Math.max(0, n(o, "logBaseIndex", 0));
      for (JsonElement el : arr(o, "done")) {
        if (el != null && el.isJsonPrimitive()) {
          this.doneSet.add(el.getAsString());
        }
      }
    }

    synchronized long epoch() {
      try {
        return info.has("epoch") && !info.get("epoch").isJsonNull()
            ? info.get("epoch").getAsLong()
            : 0L;
      } catch (Exception e) {
        return 0L;
      }
    }

    // 仅向任务列表提供已解析版本和状态，不传仓库路径、连接配置或整个请求。
    synchronized void scanStage(JsonObject repo, String stage) {
      for (JsonElement el : arr(info, "scanProgress")) {
        JsonObject progress = el.getAsJsonObject();
        if (!s(progress, "id").equals(s(repo, "id"))) continue;
        if ("文件异常".equals(stage)) {
          progress.addProperty("errors", n(progress, "errors", 0) + 1);
        } else {
          boolean partial = "完成".equals(stage) && n(progress, "errors", 0) > 0;
          progress.addProperty("state", partial ? "部分失败" : stage);
        }
        break;
      }
    }

    synchronized void sampleIssue(String key, String name, String status) {
      if (!info.has(key)) {
        info.add(key, jo("name", name, "status", status));
      }
    }

    synchronized JsonObject snapshot() {
      JsonObject q = new JsonObject();
      for (Map.Entry<String, JsonElement> e : info.entrySet()) {
        String k = e.getKey();
        if (!"request".equals(k)
            && !"done".equals(k)
            && !"log".equals(k)
            && !"logBaseIndex".equals(k)) {
          q.add(k, e.getValue().deepCopy());
        }
      }
      return q;
    }

    synchronized void set(Object... kv) {
      for (int i = 0; i < kv.length; i += 2) {
        info.add((String) kv[i], G.toJsonTree(kv[i + 1]));
      }
      info.addProperty("updated", now());
    }

    synchronized void log(String msg) {
      JsonArray l = arr(info, "log");
      if (!info.has("log") || !info.get("log").isJsonArray()) {
        info.add("log", l);
      }
      l.add(now() + "  " + msg);
      while (l.size() > MAX_JOB_LOGS) {
        l.remove(0);
        logBaseIndex++;
      }
      info.addProperty("logBaseIndex", logBaseIndex);
    }

    void check() {
      if (stop) {
        throw new CancellationException();
      }
    }

    synchronized void tally(String key) {
      set(key, n(info, key, 0) + 1);
    }

    synchronized void finish(String key, String label, int added) {
      JsonArray done = arr(info, "done");
      if (!info.has("done") || !info.get("done").isJsonArray()) {
        info.add("done", done);
      }
      if (doneSet.add(key)) {
        done.add(key);
      }
      set("count", done.size(), "found", n(info, "found", 0) + added);
      String display = (label == null || label.isEmpty()) ? s(info, "current") : label;
      log(display + " · " + added + " 项");
    }

    synchronized boolean done(String key) {
      return doneSet.contains(key);
    }

    synchronized JsonObject logs() {
      return jo("log", arr(info, "log").deepCopy(), "task", snapshot());
    }

    synchronized JsonObject logsSince(int cursor) {
      JsonArray l = arr(info, "log");
      int size = l.size();
      int base = Math.max(0, logBaseIndex);
      int totalLogs = base + size;
      int requested = Math.max(0, cursor);
      int effectiveCursor = Math.min(Math.max(requested, base), totalLogs);
      JsonArray outLogs = new JsonArray();
      if (effectiveCursor < totalLogs) {
        int localStart = effectiveCursor - base;
        for (int i = localStart; i < size; i++) {
          outLogs.add(l.get(i).deepCopy());
        }
      }
      return jo(
          "logs",
          outLogs,
          "cursor",
          effectiveCursor,
          "nextCursor",
          totalLogs,
          "totalLogs",
          totalLogs,
          "droppedBefore",
          base);
    }
  }
}
