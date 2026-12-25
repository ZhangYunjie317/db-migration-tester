import React, { useCallback, useEffect, useState } from 'react';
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
    setSnap(latestSnapshot);
    return () => {
      listeners.delete(onUpdate);
    };
  }, []);
  return snap;
}

const EngineStatusCard = React.memo(function EngineStatusCard() {
  const { info, online } = useSystemSnapshot();
  const [drawerOpen, setDrawerOpen] = useState(false);

  const handleCloseDrawer = useCallback(() => {
    setDrawerOpen(false);
  }, []);

  const handlePoolChanged = useCallback(() => {
    triggerRefreshSystemInfo(true);
  }, []);

  useEffect(() => {
    triggerRefreshSystemInfo(true);
    const timer = window.setInterval(() => triggerRefreshSystemInfo(false), 10000);
    const onVisibility = () => {
      if (!document.hidden) triggerRefreshSystemInfo(false);
    };
    const onPoolsChanged = () => triggerRefreshSystemInfo(true);
    const onOpenMonitor = () => setDrawerOpen(true);
    document.addEventListener('visibilitychange', onVisibility);
    window.addEventListener('dmt:pools-changed', onPoolsChanged);
    window.addEventListener('dmt:open-monitor', onOpenMonitor);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisibility);
      window.removeEventListener('dmt:pools-changed', onPoolsChanged);
      window.removeEventListener('dmt:open-monitor', onOpenMonitor);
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
      ? Math.min(100, Math.max(5, rawActivePct))
      : 0;
  const rawIdlePct =
    ps && poolMax > 0 ? Math.round((ps.idleConnections / poolMax) * 100) : 0;
  const poolIdlePct =
    ps && poolMax > 0 && ps.idleConnections > 0
      ? Math.min(100 - poolActivePct, Math.max(5, rawIdlePct))
      : 0;
  const poolWaiting = ps?.threadsAwaitingConnection ?? 0;
  const isAlert = !online || poolWaiting > 0 || heapPct > 85;
  const isWarn = online && !isAlert && (heapPct > 70 || poolActivePct >= 80);

  const statusText = !online ? '已断开' : isAlert ? '高负载' : '运行中';
  const dotColor = isAlert ? '#f87171' : isWarn ? '#fbbf24' : '#4ade80';
  const heapBarColor = !online || heapPct > 85
    ? '#f87171'
    : heapPct > 70
      ? '#fbbf24'
      : heapPct > 40
        ? '#38bdf8'
        : '#4cdfc2';
  const poolBarColor =
    poolWaiting > 0 ? '#f87171' : poolActivePct >= 80 ? '#fbbf24' : '#4cdfc2';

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
            {statusText}
          </span>
          <span className="engine-meta-tag mon-mono">
            {online
              ? `${ps ? `${ps.poolCount} 池 · ` : ''}${info?.metaStoreDbType || 'H2'}`
              : '重连中'}{' '}
            <span className="engine-detail-link">↗</span>
          </span>
        </div>

        {info ? (
          <div className="engine-metrics">
            <div className="engine-metric-block">
              <div className="engine-metric-row mon-mono">
                <span>内存</span>
                <span>
                  <strong>{info.heapUsedMb}</strong>/{info.heapMaxMb}M
                </span>
              </div>
              <div className="engine-bar">
                <div
                  className="engine-bar-fill"
                  style={{ width: `${heapPct}%`, background: heapBarColor }}
                />
              </div>
            </div>

            {ps ? (
              <div className="engine-metric-block">
                <div className="engine-metric-row mon-mono">
                  <span>连接</span>
                  <span>
                    {poolWaiting > 0 ? (
                      <strong className="engine-wait-alert">
                        排队{poolWaiting} ·{' '}
                      </strong>
                    ) : null}
                    <strong>{ps.activeConnections}</strong>活/
                    {ps.idleConnections}闲
                  </span>
                </div>
                <div className="engine-stacked-bar">
                  {poolActivePct > 0 ? (
                    <div
                      className="pool-stacked-seg"
                      style={{
                        width: `${poolActivePct}%`,
                        background: poolBarColor,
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
              </div>
            ) : null}
          </div>
        ) : null}
      </div>

      <ResourceMonitorDrawer
        open={drawerOpen}
        onClose={handleCloseDrawer}
        onPoolChanged={handlePoolChanged}
      />

      <div
        className="foot foot-single mon-mono"
        title={
          info?.dataDirFull
            ? `数据目录：${info.dataDirFull} · Java ${info.javaVersion || '1.8'}`
            : '数据目录与运行环境'
        }
      >
        <span className="foot-dir">{info?.dataDir || './migration-data'}</span>
        <span className="foot-sep">·</span>
        <span className="foot-java">
          Java {(info?.javaVersion || '1.8').split('.').slice(0, 2).join('.')}
        </span>
      </div>
    </>
  );
});

export default EngineStatusCard;
