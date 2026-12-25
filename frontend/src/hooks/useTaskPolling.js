import { useCallback, useEffect, useRef } from 'react';
import { api } from '../api/client';
import { isActiveTask, sortJobsDesc } from '../utils/sqlHelpers';
import { buildTasksSnapshotKey } from '../utils/uiHelpers';

const POLL_PAGES = ['home', 'jobs', 'scan'];
const ACTIVE_POLL_INTERVAL_MS = 1800;
const IDLE_POLL_INTERVAL_MS = 6000;

function isNetworkFailure(err) {
  if (!err) return false;
  if (err instanceof TypeError || err.name === 'TypeError') return true;
  const msg = String(err.message || '').toLowerCase();
  return (
    msg.includes('failed to fetch') ||
    msg.includes('networkerror') ||
    msg.includes('network request failed') ||
    msg.includes('load failed') ||
    msg.includes('fetch failed') ||
    msg.includes('econnrefused')
  );
}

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
  const unmountedRef = useRef(false);
  const initializedRef = useRef(Array.isArray(tasks) && tasks.length > 0);
  const tasksRef = useRef(tasks);
  tasksRef.current = tasks;
  if (Array.isArray(tasks) && tasks.length > 0) {
    initializedRef.current = true;
  }

  useEffect(() => {
    unmountedRef.current = false;
    return () => {
      unmountedRef.current = true;
    };
  }, []);

  const hasActiveTasks = (tasks || []).some(isActiveTask);

  const poll = useCallback(async () => {
    if (pollingRef.current || unmountedRef.current || document.hidden) return;
    pollingRef.current = true;
    try {
      const prevTasks = tasksRef.current || [];
      const wasInitialized = initializedRef.current;
      const nextJobs = sortJobsDesc(await api('tasks'));
      if (unmountedRef.current) return;

      initializedRef.current = true;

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

      if (wasInitialized && pageRef.current === 'home' && nextJobs.length) {
        const finishedNow = nextJobs.some(
          (t) =>
            !isActiveTask(t) &&
            !prevTasks.some((x) => x.id === t.id && !isActiveTask(x)),
        );
        if (finishedNow) {
          try {
            const nextMeta = await api('meta');
            if (unmountedRef.current) return;
            if (pageRef.current === 'home') {
              setState({
                ...emptyState,
                ...nextMeta,
                stats: { ...(emptyState.stats || {}), ...(nextMeta?.stats || {}) },
              });
            }
          } catch (metaErr) {
            if (unmountedRef.current) return;
            if (isNetworkFailure(metaErr)) {
              unreachableRef.current = true;
              setNotice('无法连接服务，请检查 JAR 是否运行。', {
                tone: 'error',
                title: '服务连接异常',
                sticky: true,
                key: 'service-unreachable',
              });
            }
          }
        }
      }
    } catch (err) {
      if (unmountedRef.current) return;
      if (isNetworkFailure(err)) {
        unreachableRef.current = true;
        setNotice('无法连接服务，请检查 JAR 是否运行。', {
          tone: 'error',
          title: '服务连接异常',
          sticky: true,
          key: 'service-unreachable',
        });
      } else if (unreachableRef.current) {
        unreachableRef.current = false;
        setNotice('', { clearKey: 'service-unreachable' });
      }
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
