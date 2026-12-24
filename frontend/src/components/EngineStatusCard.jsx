import React, { useEffect, useState } from 'react';
import { api } from '../api/client';
import ResourceMonitorDrawer from './ResourceMonitorDrawer';

/**
 * Isolated leaf resource-monitor store & sidebar card so periodic system polling
 * NEVER triggers re-renders on App / active workbench pages.
 */
let latestSnapshot = { info: null, online: true };
let inFlight = false;
let pendingForce = false;
const listeners = new Set();

function notifyListeners() {
  listeners.forEach((fn) => fn());
}

export function triggerRefreshSystemInfo(force = false) {
  if (!force && document.hidden) return;
  if (inFlight) {
    if (force) pendingForce = true;
    return;
  }
  inFlight = true;
  api('system/info')
    .then((info) => {
      latestSnapshot = { info, online: true };
      notifyListeners();
    })
    .catch(() => {
      if (latestSnapshot.online) {
        latestSnapshot = { ...latestSnapshot, online: false };
        notifyListeners();
      }
    })
    .finally(() => {
      inFlight = false;
      if (pendingForce) {
        pendingForce = false;
        triggerRefreshSystemInfo(true);
      }
    });
}

function useSystemSnapshot() {
  const [snap, setSnap] = useState(latestSnapshot);
  useEffect(() => {
    const onUpdate = () => setSnap(latestSnapshot);
    listeners.add(onUpdate);
    return () => {
      listeners.delete(onUpdate);
    };
  }, []);
  return snap;
}

const EngineStatusCard = React.memo(function EngineStatusCard() {
  const { info, online } = useSystemSnapshot();
  const [drawerOpen, setDrawerOpen] = useState(false);

  useEffect(() => {
    triggerRefreshSystemInfo(true);
    const timer = window.setInterval(() => triggerRefreshSystemInfo(false), 10000);
    const onVisibility = () => {
      if (!document.hidden) triggerRefreshSystemInfo(false);
    };
    const onPoolsChanged = () => triggerRefreshSystemInfo(true);
    document.addEventListener('visibilitychange', onVisibility);
    window.addEventListener('dmt:pools-changed', onPoolsChanged);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisibility);
      window.removeEventListener('dmt:pools-changed', onPoolsChanged);
    };
  }, []);

  const heapPct =
    info && info.heapMaxMb > 0
      ? Math.min(100, Math.round((info.heapUsedMb / info.heapMaxMb) * 100))
      : 0;

  const ps = info?.poolSummary;
  const poolMax = ps && ps.maxPoolSize > 0 ? ps.maxPoolSize : 0;
  const rawActivePct =
    ps && poolMax > 0 ? Math.round((ps.activeConnections / poolMax) * 100) : 0;
  const poolActivePct =
    ps && poolMax > 0 && ps.activeConnections > 0
      ? Math.min(100, Math.max(4, rawActivePct))
      : 0;
  const rawIdlePct =
    ps && poolMax > 0 ? Math.round((ps.idleConnections / poolMax) * 100) : 0;
  const poolIdlePct =
    ps && poolMax > 0 && ps.idleConnections > 0
      ? Math.min(100 - poolActivePct, Math.max(4, rawIdlePct))
      : 0;
  const poolWaiting = ps?.threadsAwaitingConnection ?? 0;
  const poolHot = poolWaiting > 0 || poolActivePct >= 80;

  const tooltipText = online
    ? info
      ? `服务运行中 · 内存 ${info.heapUsedMb}/${info.heapMaxMb}M (${heapPct}%) · 线程 ${info.threadCount} · 存储 ${info.metaStoreDbType || 'H2'}${
          ps
            ? ` · 连接池 ${ps.poolCount} 个 (${ps.activeConnections}活/${ps.idleConnections}闲/${ps.maxPoolSize}上限${
                poolWaiting > 0 ? `，排队 ${poolWaiting}` : ''
              })`
            : ''
        } · 点击查看实时资源与连接池监控`
      : '服务运行中 · 点击查看实时资源监控'
    : '后端服务连接断开，每 10 秒自动重连检查';

  const dotColor = !online
    ? '#f87171'
    : poolWaiting > 0
      ? '#f87171'
      : heapPct > 85 || poolActivePct >= 80
        ? '#fbbf24'
        : '#4ade80';

  const heapBarColor = !online
    ? '#f87171'
    : heapPct > 85
      ? '#f87171'
      : heapPct > 70
        ? '#fbbf24'
        : '#4cdfc2';

  return (
    <>
      <div
        className="engine-card"
        role="button"
        tabIndex={0}
        title={tooltipText}
        aria-label="查看系统资源与数据库连接池实时监控"
        onClick={() => setDrawerOpen(true)}
        onKeyDown={(e) => {
          if (e.key === 'Enter' || e.key === ' ') {
            e.preventDefault();
            setDrawerOpen(true);
          }
        }}
      >
        <div className="engine-card-head">
          <span className="engine-status-label">
            <span
              className={`engine-dot${online ? ' is-pulse' : ''}`}
              style={{ color: dotColor }}
            />
            {online ? '服务运行中' : '服务已断开'}
          </span>
          {ps ? (
            <span
              className={`engine-pool-pill mon-mono${
                poolWaiting > 0 ? ' is-alert' : poolHot ? ' is-warn' : ''
              }`}
            >
              {poolWaiting > 0
                ? `排队 ${poolWaiting}·${ps.poolCount}池`
                : `${ps.poolCount} 个连接池`}
            </span>
          ) : null}
        </div>

        {info ? (
          <>
            <div className="engine-metric-row mon-mono">
              <span>
                内存 {info.heapUsedMb}/{info.heapMaxMb}M
              </span>
              <span>存储 {info.metaStoreDbType || 'H2'}</span>
            </div>
            <div className="engine-bar">
              <div
                className="engine-bar-fill"
                style={{ width: `${heapPct}%`, background: heapBarColor }}
              />
            </div>

            {ps ? (
              <>
                <div className="engine-metric-row mon-mono">
                  <span>
                    连接 <strong>{ps.activeConnections}</strong>活/
                    {ps.idleConnections}闲/{ps.maxPoolSize}
                  </span>
                  <span className="engine-detail-link">详情 ↗</span>
                </div>
                <div className="engine-stacked-bar">
                  {poolActivePct > 0 ? (
                    <div
                      className="pool-stacked-seg"
                      style={{
                        width: `${poolActivePct}%`,
                        background:
                          poolWaiting > 0
                            ? '#f87171'
                            : poolHot
                              ? '#fbbf24'
                              : '#4cdfc2',
                      }}
                    />
                  ) : null}
                  {poolIdlePct > 0 ? (
                    <div
                      className="pool-stacked-seg"
                      style={{ width: `${poolIdlePct}%`, background: '#7dd3fc' }}
                    />
                  ) : null}
                </div>
              </>
            ) : null}
          </>
        ) : null}
      </div>

      <ResourceMonitorDrawer
        open={drawerOpen}
        onClose={() => setDrawerOpen(false)}
        onPoolChanged={() => triggerRefreshSystemInfo(true)}
      />
    </>
  );
});

export default EngineStatusCard;
