import { useCallback, useEffect, useRef } from 'react';
import { api } from '../api/client';
import { isActiveTask, sortJobsDesc } from '../utils/sqlHelpers';
import { buildTasksSnapshotKey } from '../utils/uiHelpers';

const POLL_PAGES = ['home', 'jobs', 'scan'];
const ACTIVE_POLL_INTERVAL_MS = 1800;
const IDLE_POLL_INTERVAL_MS = 6000;

export default function useTaskPolling({
  page,
  pageRef,
  tasks,
  setTasks,
  setState,
  emptyState,
  setNotice,
}) {
  const pollingRef = useRef(false);
  const unreachableRef = useRef(false);
  const tasksRef = useRef(tasks);
  tasksRef.current = tasks;

  const hasActiveTasks = (tasks || []).some(isActiveTask);

  const poll = useCallback(async () => {
    if (pollingRef.current || document.hidden) return;
    pollingRef.current = true;
    try {
      const prevTasks = tasksRef.current || [];
      const nextJobs = sortJobsDesc(await api('tasks'));
      if (unreachableRef.current) {
        unreachableRef.current = false;
        setNotice('', { clearKey: 'service-unreachable' });
      }
      const prevKey = buildTasksSnapshotKey(prevTasks);
      const nextKey = buildTasksSnapshotKey(nextJobs);

      if (nextKey !== prevKey) {
        tasksRef.current = nextJobs;
        setTasks(nextJobs);
      }

      if (pageRef.current === 'home' && nextJobs.length) {
        const finishedNow = nextJobs.some(
          (t) =>
            !isActiveTask(t) &&
            !prevTasks.some((x) => x.id === t.id && !isActiveTask(x)),
        );
        if (finishedNow) {
          const nextMeta = await api('meta');
          if (pageRef.current === 'home') {
            setState({
              ...emptyState,
              ...nextMeta,
              stats: { ...(emptyState.stats || {}), ...(nextMeta?.stats || {}) },
            });
          }
        }
      }
    } catch {
      unreachableRef.current = true;
      setNotice('无法连接服务，请检查 JAR 是否运行。', {
        tone: 'error',
        title: '服务连接异常',
        sticky: true,
        key: 'service-unreachable',
      });
    } finally {
      pollingRef.current = false;
    }
  }, [pageRef, setTasks, setState, emptyState, setNotice]);

  useEffect(() => {
    if (!POLL_PAGES.includes(page)) return;
    const intervalMs = hasActiveTasks
      ? ACTIVE_POLL_INTERVAL_MS
      : IDLE_POLL_INTERVAL_MS;
    const timer = setInterval(() => {
      if (!document.hidden) {
        poll();
      }
    }, intervalMs);
    const onVisibility = () => {
      if (!document.hidden && POLL_PAGES.includes(pageRef.current)) {
        poll();
      }
    };
    document.addEventListener('visibilitychange', onVisibility);
    return () => {
      clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisibility);
    };
  }, [page, pageRef, hasActiveTasks, poll]);

  return { poll };
}
