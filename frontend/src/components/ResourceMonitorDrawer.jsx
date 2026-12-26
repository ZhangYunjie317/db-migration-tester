import React, { useCallback, useEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { AlertTriangle, RefreshCw, Unplug, X } from 'lucide-react';
import { api } from '../api/client';
import { toExactNumber } from '../utils/jsonExact';
import { Button, Switch, useConfirm } from './ui';

function formatUptime(sec) {
  const total = Math.max(0, Math.floor(toExactNumber(sec, 0)));
  const h = Math.floor(total / 3600);
  const m = Math.floor((total % 3600) / 60);
  const s = total % 60;
  if (h > 0) return `${h}h ${m}m ${s}s`;
  if (m > 0) return `${m}m ${s}s`;
  return `${s}s`;
}

function formatDurationMs(ms) {
  const num = toExactNumber(ms, 0);
  if (num <= 0) return '-';
  if (num >= 60000 && num % 60000 === 0) return `${num / 60000}m`;
  if (num >= 1000 && num % 1000 === 0) return `${num / 1000}s`;
  return `${num}ms`;
}

function formatClockTime(date) {
  if (!date) return '';
  const hh = String(date.getHours()).padStart(2, '0');
  const mm = String(date.getMinutes()).padStart(2, '0');
  const ss = String(date.getSeconds()).padStart(2, '0');
  return `${hh}:${mm}:${ss}`;
}

function roleMeta(role) {
  if (role === 'CONTROL_PLANE') return { label: '管控库', cls: 'pill-violet' };
  if (role === 'source') return { label: '源库', cls: 'pill-amber' };
  if (role === 'target') return { label: '目标库', cls: 'pill-green' };
  return { label: role || '通用库', cls: 'pill-blue' };
}

function readOptionalNumber(v) {
  if (v === null || v === undefined || v === '') return null;
  const n = toExactNumber(v, NaN);
  return Number.isFinite(n) ? n : null;
}

function PoolBar({ item }) {
  const max = Math.max(1, toExactNumber(item.maxPoolSize, 1));
  const active = toExactNumber(item.activeConnections, 0);
  const idle = toExactNumber(item.idleConnections, 0);
  const awaiting = toExactNumber(item.threadsAwaitingConnection, 0);
  const rawActivePct = Math.round((active / max) * 100);
  const activePct = active > 0 ? Math.min(100, Math.max(3, rawActivePct)) : 0;
  const rawIdlePct = Math.round((idle / max) * 100);
  const idlePct =
    idle > 0 ? Math.min(100 - activePct, Math.max(3, rawIdlePct)) : 0;
  const isHigh = awaiting === 0 && activePct >= 80;
  const activeColor =
    awaiting > 0 ? '#dc2626' : isHigh ? '#d97706' : '#006e68';

  return (
    <div
      className="pool-stacked-bar"
      aria-label={`活跃 ${active}，空闲 ${idle}，上限 ${toExactNumber(item.maxPoolSize, 0)}`}
    >
      {activePct > 0 ? (
        <div
          className="pool-stacked-seg"
          style={{ width: `${activePct}%`, background: activeColor }}
        />
      ) : null}
      {idlePct > 0 ? (
        <div
          className="pool-stacked-seg"
          style={{ width: `${idlePct}%`, background: '#7dd3fc' }}
        />
      ) : null}
    </div>
  );
}

function resolveMetadataCache(info, data) {
  const candidates = [
    info?.caches,
    data?.caches,
    data?.system?.caches,
    data?.system,
    info,
  ];
  let entries = null;
  let hits = null;
  for (const src of candidates) {
    if (!src || typeof src !== 'object') continue;
    if (entries === null) {
      entries = readOptionalNumber(src.metadataCacheEntries);
    }
    if (hits === null) {
      hits = readOptionalNumber(src.metadataCacheHits);
    }
  }
  if (entries === null && hits === null) {
    const metaObj =
      info?.mcp?.metaCache ||
      info?.mcp?.metadataCache ||
      data?.system?.mcp?.metaCache ||
      data?.system?.mcp?.metadataCache ||
      info?.metadataCache ||
      data?.metadataCache ||
      data?.system?.metadataCache;
    if (metaObj && typeof metaObj === 'object') {
      entries = readOptionalNumber(metaObj.size);
      hits = readOptionalNumber(metaObj.hits);
    }
  }
  if (entries === null && hits === null) return null;
  return { entries, hits };
}

function resolveMcpHealth(info, data) {
  const raw =
    (data?.system?.mcp && typeof data.system.mcp === 'object'
      ? data.system.mcp
      : null) ||
    (info?.mcp && typeof info.mcp === 'object' ? info.mcp : null);
  if (!raw) return null;
  const hasAnySignal =
    typeof raw.enabled === 'boolean' ||
    readOptionalNumber(raw.activeToolCount) !== null ||
    readOptionalNumber(raw.catalogTools) !== null ||
    readOptionalNumber(raw.totalCalls) !== null ||
    Array.isArray(raw.pools);
  if (!hasAnySignal) return null;
  return raw;
}

export default function ResourceMonitorDrawer({ open, onClose, onPoolChanged }) {
  const confirm = useConfirm();
  const [data, setData] = useState(null);
  const [sysInfo, setSysInfo] = useState(null);
  const [lastUpdated, setLastUpdated] = useState('');
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [staleWarning, setStaleWarning] = useState('');
  const [autoRefresh, setAutoRefresh] = useState(true);
  const [evictingId, setEvictingId] = useState('');
  const [evictingAll, setEvictingAll] = useState(false);
  const inFlightCountRef = useRef(0);
  const manualLoadingCountRef = useRef(0);
  const evictingRef = useRef(false);
  const openRef = useRef(open);
  const mountedRef = useRef(true);
  const dataRef = useRef(data);
  const reqSeqRef = useRef(0);
  const confirmingRef = useRef(false);
  const drawerRef = useRef(null);
  const previousFocusRef = useRef(null);
  openRef.current = open;
  dataRef.current = data;
  evictingRef.current = evictingAll || Boolean(evictingId);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      openRef.current = false;
      reqSeqRef.current++;
    };
  }, []);

  const fetchPools = useCallback(async (silent = false) => {
    if (!openRef.current || !mountedRef.current) return;
    if (silent && (inFlightCountRef.current > 0 || evictingRef.current)) return;
    inFlightCountRef.current += 1;
    if (!silent) {
      manualLoadingCountRef.current += 1;
      setLoading(true);
    }
    const seq = ++reqSeqRef.current;
    try {
      const snap = await api('system/pools', {}, { exact: false });
      if (!mountedRef.current || !openRef.current || seq !== reqSeqRef.current) {
        return;
      }
      let info = null;
      if (!snap?.system?.mcp) {
        info = await api('system/info', {}, { exact: false }).catch(() => null);
        if (!mountedRef.current || !openRef.current || seq !== reqSeqRef.current) {
          return;
        }
      }
      setData(snap);
      if (info) setSysInfo(info);
      setLastUpdated(formatClockTime(new Date()));
      setError('');
      setStaleWarning('');
    } catch (e) {
      if (!mountedRef.current || !openRef.current || seq !== reqSeqRef.current) {
        return;
      }
      const msg = e?.message || '加载资源与连接池状态失败';
      if (!silent) {
        setError(msg);
        setStaleWarning('');
      } else {
        setStaleWarning(`自动刷新失败（${msg}），当前展示为上次缓存快照`);
      }
    } finally {
      inFlightCountRef.current = Math.max(0, inFlightCountRef.current - 1);
      if (!silent) {
        manualLoadingCountRef.current = Math.max(
          0,
          manualLoadingCountRef.current - 1,
        );
        if (mountedRef.current && manualLoadingCountRef.current === 0) {
          setLoading(false);
        }
      }
    }
  }, []);

  useEffect(() => {
    if (!open) {
      reqSeqRef.current++;
      manualLoadingCountRef.current = 0;
      setLoading(false);
      setStaleWarning('');
      return undefined;
    }
    previousFocusRef.current =
      document.activeElement instanceof HTMLElement
        ? document.activeElement
        : null;
    fetchPools(false);
    const focusTimer = window.setTimeout(() => {
      drawerRef.current?.focus();
    }, 0);
    // Lock background page scroll while drawer is open (never restore 'hidden')
    const prevOverflow = document.body.style.overflow;
    const restoreOverflow = prevOverflow === 'hidden' ? '' : prevOverflow;
    document.body.style.overflow = 'hidden';
    return () => {
      window.clearTimeout(focusTimer);
      document.body.style.overflow = restoreOverflow;
      const prevEl = previousFocusRef.current;
      previousFocusRef.current = null;
      if (prevEl && prevEl.isConnected && typeof prevEl.focus === 'function') {
        prevEl.focus();
      }
    };
  }, [open, fetchPools]);

  useEffect(() => {
    if (!open || !autoRefresh) return undefined;
    const timer = window.setInterval(() => {
      if (!document.hidden && !evictingRef.current) {
        fetchPools(true);
      }
    }, 3000);
    return () => window.clearInterval(timer);
  }, [open, autoRefresh, fetchPools]);

  useEffect(() => {
    if (!open) return undefined;
    const onKeyDown = (e) => {
      if (confirmingRef.current || document.querySelector('[role="alertdialog"]')) {
        return;
      }
      if (e.key === 'Escape') {
        onClose();
        return;
      }
      if (e.key === 'Tab' && drawerRef.current) {
        const focusables = drawerRef.current.querySelectorAll(
          'button:not([disabled]), [href], input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])',
        );
        if (!focusables.length) {
          e.preventDefault();
          drawerRef.current.focus();
          return;
        }
        const first = focusables[0];
        const last = focusables[focusables.length - 1];
        const active = document.activeElement;
        if (e.shiftKey) {
          if (active === first || !drawerRef.current.contains(active)) {
            e.preventDefault();
            last.focus();
          }
        } else if (active === last || !drawerRef.current.contains(active)) {
          e.preventDefault();
          first.focus();
        }
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [open, onClose]);

  const handleEvict = async (item) => {
    if (!item.datasourceId || evictingAll || evictingId) return;
    confirmingRef.current = true;
    let ok = false;
    try {
      ok = await confirm({
        title: `确认释放「${item.name}」连接池？`,
        targetText: item.dbType ? `${item.name} (${item.dbType})` : item.name,
        description:
          '将关闭当前空闲连接并释放池实例，不会影响数据源配置，下次查询时将自动重建。',
        confirmText: '确认释放',
        cancelText: '取消',
        variant: 'warning',
      });
    } finally {
      confirmingRef.current = false;
    }
    if (!ok || !mountedRef.current || !openRef.current) return;
    evictingRef.current = true;
    setEvictingId(item.datasourceId);
    reqSeqRef.current++;
    try {
      const next = await api('system/pools/evict', { id: item.datasourceId });
      reqSeqRef.current++;
      if (mountedRef.current && openRef.current) {
        setData(next);
        setLastUpdated(formatClockTime(new Date()));
        setError('');
        setStaleWarning('');
        if (!next?.system?.mcp) {
          api('system/info', {}, { exact: false })
            .then((info) => {
              if (mountedRef.current && openRef.current && info) setSysInfo(info);
            })
            .catch(() => {});
        }
      }
      if (onPoolChanged) {
        onPoolChanged();
      } else {
        window.dispatchEvent(new CustomEvent('dmt:pools-changed'));
      }
    } catch (e) {
      if (mountedRef.current && openRef.current) {
        setError(e?.message || '释放连接池失败');
      }
    } finally {
      evictingRef.current = false;
      if (mountedRef.current) setEvictingId('');
    }
  };

  const handleEvictAllIdle = async (idleActivePools) => {
    if (!idleActivePools.length || evictingAll || evictingId) return;
    confirmingRef.current = true;
    let ok = false;
    try {
      ok = await confirm({
        title: `确认批量释放 ${idleActivePools.length} 个空闲业务连接池？`,
        targetText: idleActivePools.map((p) => p.name).join('、'),
        description:
          '仅释放当前活跃连接为 0 的空闲池，正在执行查询的连接池不受影响，下次查询时将自动重建。',
        confirmText: '批量释放',
        cancelText: '取消',
        variant: 'warning',
      });
    } finally {
      confirmingRef.current = false;
    }
    if (!ok || !mountedRef.current || !openRef.current) return;
    const latestList = dataRef.current?.datasources || [];
    const currentIdleTargets = latestList.filter(
      (d) =>
        d.initialized &&
        toExactNumber(d.activeConnections, 0) === 0 &&
        d.datasourceId,
    );
    if (!currentIdleTargets.length) return;
    evictingRef.current = true;
    setEvictingAll(true);
    reqSeqRef.current++;
    try {
      let latestSnap = null;
      let succeededCount = 0;
      const failedNames = [];
      for (const item of currentIdleTargets) {
        if (!item.datasourceId) continue;
        try {
          reqSeqRef.current++;
          latestSnap = await api('system/pools/evict', { id: item.datasourceId });
          succeededCount++;
        } catch (err) {
          failedNames.push(
            err?.message ? `${item.name}（${err.message}）` : item.name,
          );
        }
      }
      reqSeqRef.current++;
      if (mountedRef.current && openRef.current) {
        if (latestSnap) {
          setData(latestSnap);
          setLastUpdated(formatClockTime(new Date()));
          setStaleWarning('');
        }
        if (failedNames.length > 0) {
          setError(
            succeededCount > 0
              ? `已释放 ${succeededCount} 个空闲池，以下释放失败：${failedNames.join('；')}`
              : `批量释放失败：${failedNames.join('；')}`,
          );
        } else {
          setError('');
        }
        if (succeededCount > 0 && !latestSnap?.system?.mcp) {
          api('system/info', {}, { exact: false })
            .then((info) => {
              if (mountedRef.current && openRef.current && info) setSysInfo(info);
            })
            .catch(() => {});
        }
      }
      if (succeededCount > 0) {
        if (onPoolChanged) {
          onPoolChanged();
        } else {
          window.dispatchEvent(new CustomEvent('dmt:pools-changed'));
        }
      }
    } finally {
      evictingRef.current = false;
      if (mountedRef.current) setEvictingAll(false);
    }
  };

  if (!open) return null;

  const sys = data?.system;
  const summary = data?.summary;
  const ctrl = data?.controlPlane;
  const dsList = data?.datasources || [];
  const activeDsPools = dsList.filter((d) => d.initialized);
  const idleDsPools = dsList.filter((d) => !d.initialized);
  const evictableIdlePools = activeDsPools.filter(
    (d) => toExactNumber(d.activeConnections, 0) === 0 && d.datasourceId,
  );
  const metaCache = resolveMetadataCache(sysInfo, data);
  const mcpHealth = resolveMcpHealth(sysInfo, data);

  const heapPct = toExactNumber(sys?.heapPct, 0);
  const heapUsedMb = toExactNumber(sys?.heapUsedMb, 0);
  const heapMaxMb = toExactNumber(sys?.heapMaxMb, 0);
  const summaryPoolCount = toExactNumber(summary?.poolCount, 0);
  const summaryActive = toExactNumber(summary?.activeConnections, 0);
  const summaryIdle = toExactNumber(summary?.idleConnections, 0);
  const summaryTotal = toExactNumber(summary?.totalConnections, 0);
  const summaryMax = toExactNumber(summary?.maxPoolSize, 0);
  const summaryAwaiting = toExactNumber(summary?.threadsAwaitingConnection, 0);
  const summaryDynamicCount = toExactNumber(summary?.dynamicPoolCount, 0);
  const summaryConfiguredCount = toExactNumber(
    summary?.configuredDatasourceCount,
    0,
  );

  const renderPoolCard = (item, isControlPlane) => {
    const rm = roleMeta(item.role);
    const awaiting = toExactNumber(item.threadsAwaitingConnection, 0);
    const active = toExactNumber(item.activeConnections, 0);
    const idle = toExactNumber(item.idleConnections, 0);
    const total = toExactNumber(item.totalConnections, 0);
    const max = toExactNumber(item.maxPoolSize, 0);
    const utilPct = max > 0 ? Math.round((active / max) * 100) : 0;
    const isHot = item.initialized && (awaiting > 0 || utilPct >= 80);
    const maxActivePerSource = !isControlPlane
      ? readOptionalNumber(item.maxActivePerSource)
      : null;
    const availablePermits = !isControlPlane
      ? readOptionalNumber(item.availablePermits)
      : null;
    const hasPermitInfo =
      !isControlPlane &&
      (availablePermits !== null || maxActivePerSource !== null);
    const permitLow =
      hasPermitInfo &&
      availablePermits !== null &&
      (availablePermits === 0 ||
        (maxActivePerSource !== null &&
          maxActivePerSource > 0 &&
          availablePermits <=
            Math.max(1, Math.floor(maxActivePerSource * 0.2))));

    return (
      <div
        key={isControlPlane ? 'control-plane' : item.datasourceId}
        className={`pool-item-card${
          awaiting > 0 ? ' is-alert' : !item.initialized ? ' is-standby' : ''
        }`}
      >
        <div className="pool-item-head">
          <div className="pool-item-title-group">
            <span className={`mon-pill ${rm.cls}`}>{rm.label}</span>
            <strong className="pool-item-name" title={item.name}>
              {item.name}
            </strong>
            <span className="mon-pill pill-neutral mon-mono">{item.dbType}</span>
            {item.schema ? (
              <span className="mon-pill pill-neutral mon-mono">
                Schema: {item.schema}
              </span>
            ) : null}
          </div>
          <div className="pool-item-actions">
            {awaiting > 0 ? (
              <span className="mon-pill pill-red mon-mono">排队 {awaiting}</span>
            ) : null}
            {hasPermitInfo ? (
              <span
                className={`mon-pill mon-mono ${
                  availablePermits === 0
                    ? 'pill-red'
                    : permitLow
                      ? 'pill-amber'
                      : 'pill-green'
                }`}
                title="单源并发连接信号量剩余许可 / 并发上限"
              >
                许可 {availablePermits ?? '—'}/{maxActivePerSource ?? '—'}
              </span>
            ) : null}
            {!item.initialized ? (
              <span className="mon-pill pill-neutral">未激活 · 懒加载</span>
            ) : null}
            {!isControlPlane && item.initialized && item.datasourceId ? (
              <Button
                variant="danger-outline"
                size="xs"
                loading={evictingId === item.datasourceId}
                disabled={evictingAll || Boolean(evictingId)}
                onClick={() => handleEvict(item)}
              >
                {evictingId !== item.datasourceId ? (
                  <Unplug className="h-3 w-3" />
                ) : null}
                <span>
                  {evictingId === item.datasourceId ? '释放中…' : '释放'}
                </span>
              </Button>
            ) : null}
          </div>
        </div>

        {item.initialized ? (
          <>
            <PoolBar item={item} />
            <div className="pool-item-metrics mon-mono">
              <span>
                活跃{' '}
                <strong style={{ color: isHot ? '#b91c1c' : '#132a3e' }}>
                  {active}
                </strong>
                {' · '}空闲 <strong>{idle}</strong>
                {' · '}已建 <strong>{total}</strong> / 上限 {max}
                {max > 0 ? ` (${utilPct}%)` : ''}
                {hasPermitInfo
                  ? ` · 并发许可 ${availablePermits ?? '—'}/${maxActivePerSource ?? '—'}`
                  : ''}
              </span>
              <span className="muted">
                {item.poolName || '-'}
                {toExactNumber(item.idleTimeoutMs, 0) > 0
                  ? ` · 空闲回收 ${formatDurationMs(item.idleTimeoutMs)}`
                  : ''}
              </span>
            </div>
          </>
        ) : (
          <div className="pool-item-metrics mon-mono muted">
            <span>
              当前未建立物理连接 · 空闲上限 {max}
              {hasPermitInfo
                ? ` · 并发许可 ${availablePermits ?? '—'}/${maxActivePerSource ?? '—'}`
                : ''}
              {item.url ? ` · ${item.url}` : ''}
            </span>
          </div>
        )}
      </div>
    );
  };

  const mcpMetaCacheObj =
    mcpHealth?.metaCache || mcpHealth?.metadataCache || null;
  const mcpPools = Array.isArray(mcpHealth?.pools) ? mcpHealth.pools : [];
  const mcpPoolPressure = mcpPools.reduce(
    (acc, p) => {
      const qSize = toExactNumber(p?.queueSize, 0);
      const qCap = toExactNumber(p?.queueCapacity, 0);
      if (qCap > 0 && qSize >= Math.ceil(qCap * 0.7)) {
        acc.danger += 1;
      } else if (qSize > 0) {
        acc.warning += 1;
      }
      return acc;
    },
    { danger: 0, warning: 0 },
  );
  const mcpTotalTools = readOptionalNumber(mcpHealth?.totalTools);
  const mcpActiveTools = toExactNumber(
    mcpHealth?.activeToolCount ?? mcpHealth?.catalogTools,
    0,
  );
  const mcpSoftFail = toExactNumber(mcpHealth?.softFailCount, 0);
  const mcpErrors = toExactNumber(mcpHealth?.errorCount, 0);
  const mcpTruncated = toExactNumber(mcpHealth?.truncatedCount, 0);
  const mcpFallback = toExactNumber(mcpHealth?.fallbackCount, 0);

  return createPortal(
    <div
      className="monitor-drawer-backdrop"
      role="presentation"
      onClick={(e) => {
        if (e.target === e.currentTarget) onClose();
      }}
    >
      <div
        ref={drawerRef}
        tabIndex={-1}
        className="monitor-drawer outline-none"
        role="dialog"
        aria-modal="true"
        aria-label="系统资源与连接池实时监控"
      >
        <div className="monitor-drawer-header">
          <div className="monitor-drawer-title">
            <span className="monitor-dot is-pulse" />
            <span>系统资源与连接池实时监控</span>
            {summary ? (
              <span
                className={`mon-pill mon-mono ${
                  summaryAwaiting > 0 ? 'pill-red' : 'pill-blue'
                }`}
              >
                {summaryPoolCount} 个活跃池
              </span>
            ) : null}
          </div>
          <div className="monitor-drawer-tools">
            {lastUpdated ? (
              <span className="text-xs font-mono text-[#647b8f] tabular-nums whitespace-nowrap">
                更新于 {lastUpdated}
              </span>
            ) : null}
            <div className="inline-flex items-center gap-2">
              <Switch
                id="monitor-auto-refresh"
                size="sm"
                checked={autoRefresh}
                onCheckedChange={setAutoRefresh}
                aria-label="3s 自动刷新"
              />
              <label
                htmlFor="monitor-auto-refresh"
                className="m-0 text-xs text-[#52687c] cursor-pointer select-none whitespace-nowrap"
              >
                3s 自动刷新
              </label>
            </div>
            <Button
              variant="outline"
              size="sm"
              loading={loading}
              onClick={() => fetchPools(false)}
            >
              {!loading ? <RefreshCw className="h-3.5 w-3.5" /> : null}
              <span>{loading ? '刷新中…' : '刷新'}</span>
            </Button>
            <Button
              variant="ghost"
              size="icon"
              className="h-8 w-8 text-[#5b7184] hover:text-[#132a3e]"
              aria-label="关闭监控抽屉"
              onClick={onClose}
            >
              <X className="h-4 w-4" />
            </Button>
          </div>
        </div>

        <div className="monitor-drawer-body">
          {error ? <div className="issue">{error}</div> : null}
          {!error && staleWarning ? (
            <div
              role="status"
              className="rounded-[8px] border border-[#f4dca0] bg-[#fffbeb] px-3 py-2 text-xs text-[#92400e] flex items-center gap-2 mb-3"
            >
              <AlertTriangle className="h-3.5 w-3.5 shrink-0 text-[#d97706]" />
              <span>{staleWarning}</span>
            </div>
          ) : null}

          {!data && loading ? (
            <p className="muted" style={{ textAlign: 'center', padding: 48 }}>
              正在读取实时运行指标…
            </p>
          ) : !data ? (
            <p className="muted" style={{ textAlign: 'center', padding: 48 }}>
              暂无资源监控数据
            </p>
          ) : (
            <>
              {/* 顶部 4 格汇总 KPI */}
              <div className="pool-kpi-grid">
                <div
                  className="pool-kpi-card"
                  style={
                    heapPct > 85
                      ? { background: '#fef2f2', borderColor: '#fecaca' }
                      : undefined
                  }
                >
                  <div className="pool-kpi-label">JVM 堆内存</div>
                  <div
                    className="pool-kpi-val mon-mono"
                    style={{
                      color:
                        heapPct > 85
                          ? '#b91c1c'
                          : heapPct > 70
                            ? '#b45309'
                            : '#006e68',
                    }}
                  >
                    {heapPct}%
                  </div>
                  <div className="pool-kpi-sub mon-mono">
                    {heapUsedMb} / {heapMaxMb} MB
                  </div>
                </div>

                <div className="pool-kpi-card">
                  <div className="pool-kpi-label">活跃连接</div>
                  <div
                    className="pool-kpi-val mon-mono"
                    style={{ color: '#006e68' }}
                  >
                    {summaryActive}
                  </div>
                  <div className="pool-kpi-sub mon-mono">
                    上限总计 {summaryMax}
                  </div>
                </div>

                <div className="pool-kpi-card">
                  <div className="pool-kpi-label">空闲连接</div>
                  <div className="pool-kpi-val mon-mono">{summaryIdle}</div>
                  <div className="pool-kpi-sub mon-mono">
                    已建总计 {summaryTotal}
                  </div>
                </div>

                <div
                  className="pool-kpi-card"
                  style={
                    summaryAwaiting > 0
                      ? { background: '#fef2f2', borderColor: '#fecaca' }
                      : undefined
                  }
                >
                  <div className="pool-kpi-label">已激活连接池</div>
                  <div
                    className="pool-kpi-val mon-mono"
                    style={{
                      color: summaryAwaiting > 0 ? '#b91c1c' : '#15364e',
                    }}
                  >
                    {summaryPoolCount}
                  </div>
                  <div className="pool-kpi-sub mon-mono">
                    管控 {ctrl?.initialized ? 1 : 0} + 业务{' '}
                    {summaryDynamicCount}/{summaryConfiguredCount}
                  </div>
                </div>
              </div>

              {/* 运行时与性能缓存条（含悬停解释 Tooltip） */}
              {sys ? (
                <div className="monitor-runtime-strip mon-mono">
                  <span>Java {sys.javaVersion}</span>
                  <span>核心 {toExactNumber(sys.processors, 0)}C</span>
                  <span>线程 {toExactNumber(sys.threadCount, 0)}</span>
                  <span>运行 {formatUptime(sys.uptimeSec)}</span>
                  <span title={sys.dataDirFull || ''}>
                    目录 {sys.dataDir || './migration-data'}
                  </span>
                  <span
                    className="underline decoration-dotted cursor-help"
                    title="批量执行同源 SQL 时跳过重复连接握手与元数据查询的复用次数"
                  >
                    零 RTT 复用 {toExactNumber(sys.zeroRttReuseCount, 0)}
                  </span>
                  <span
                    className="underline decoration-dotted cursor-help"
                    title="已解析的 MyBatis XML 文件缓存与 SQL 语法树 (AST) 缓存条目数"
                  >
                    缓存 XML:{toExactNumber(sys.xmlCacheSize, 0)} / AST:
                    {toExactNumber(sys.astCacheSize, 0)}
                  </span>
                  {!mcpHealth && metaCache ? (
                    <div className="monitor-runtime-cache-row">
                      <span>MCP 表元数据缓存</span>
                      <span>
                        {metaCache.entries !== null
                          ? `${metaCache.entries} 条`
                          : null}
                        {metaCache.entries !== null && metaCache.hits !== null
                          ? ' · '
                          : null}
                        {metaCache.hits !== null
                          ? `命中 ${metaCache.hits} 次`
                          : null}
                      </span>
                    </div>
                  ) : null}
                </div>
              ) : null}

              {/* MCP 运行健康与线程池紧凑面板 */}
              {mcpHealth ? (
                <div className="monitor-section">
                  <div className="monitor-section-title">
                    <div className="flex items-center gap-2 flex-wrap">
                      <span>MCP 运行健康与线程池</span>
                      {typeof mcpHealth.enabled === 'boolean' ? (
                        <span
                          className={`mon-pill ${
                            mcpHealth.enabled ? 'pill-green' : 'pill-neutral'
                          }`}
                        >
                          {mcpHealth.enabled ? '运行中' : '已停用'}
                        </span>
                      ) : null}
                      {mcpPoolPressure.danger > 0 ? (
                        <span className="mon-pill pill-red">
                          队列高负载 ({mcpPoolPressure.danger})
                        </span>
                      ) : mcpPoolPressure.warning > 0 ? (
                        <span className="mon-pill pill-amber">
                          队列排队 ({mcpPoolPressure.warning})
                        </span>
                      ) : null}
                    </div>
                    <span className="mon-pill pill-blue mon-mono">
                      有效工具 {mcpActiveTools}
                      {mcpTotalTools !== null ? ` / ${mcpTotalTools}` : ''}
                    </span>
                  </div>

                  {/* 调用健康概览 */}
                  <div className="grid grid-cols-3 sm:grid-cols-6 gap-2 mb-2.5 text-center">
                    {[
                      {
                        label: '近期调用',
                        val: toExactNumber(mcpHealth.totalCalls, 0),
                        cls: 'text-[#15364e]',
                      },
                      {
                        label: '成功',
                        val: toExactNumber(mcpHealth.okCount, 0),
                        cls: 'text-[#0b6b5c]',
                      },
                      {
                        label: '软失败',
                        val: mcpSoftFail,
                        cls:
                          mcpSoftFail > 0 ? 'text-[#b45309]' : 'text-[#647b8f]',
                      },
                      {
                        label: '错误',
                        val: mcpErrors,
                        cls:
                          mcpErrors > 0 ? 'text-[#b91c1c]' : 'text-[#647b8f]',
                      },
                      {
                        label: '截断',
                        val: mcpTruncated,
                        cls:
                          mcpTruncated > 0
                            ? 'text-[#b45309]'
                            : 'text-[#647b8f]',
                      },
                      {
                        label: '降级',
                        val: mcpFallback,
                        cls:
                          mcpFallback > 0 ? 'text-[#b91c1c]' : 'text-[#647b8f]',
                      },
                    ].map((stat) => (
                      <div
                        key={stat.label}
                        className="rounded-[7px] border border-[#dce6ee] bg-[#f8fafc] px-2 py-1.5"
                      >
                        <div className="text-[10.5px] text-[#5c7285]">
                          {stat.label}
                        </div>
                        <div
                          className={`text-sm font-bold mon-mono mt-0.5 ${stat.cls}`}
                        >
                          {stat.val}
                        </div>
                      </div>
                    ))}
                  </div>

                  {/* MCP 元数据缓存摘要（若有） */}
                  {mcpMetaCacheObj ? (
                    <div className="flex items-center justify-between gap-2 flex-wrap text-[11px] mon-mono text-[#466175] px-2.5 py-1.5 rounded-[7px] bg-[#f4f8fb] border border-[#dce6ee] mb-2.5">
                      <span>MCP 表元数据缓存</span>
                      <span>
                        {toExactNumber(mcpMetaCacheObj.size, 0)} 条 · 命中{' '}
                        {toExactNumber(mcpMetaCacheObj.hits, 0)} / 未命中{' '}
                        {toExactNumber(mcpMetaCacheObj.misses, 0)}
                        {toExactNumber(mcpMetaCacheObj.ttlSeconds, 0) > 0
                          ? ` · TTL ${toExactNumber(mcpMetaCacheObj.ttlSeconds, 0)}s`
                          : ''}
                      </span>
                    </div>
                  ) : null}

                  {/* MCP 线程池活跃数与有界队列深度 */}
                  {mcpPools.length > 0 ? (
                    <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
                      {mcpPools.map((p, idx) => {
                        const active = toExactNumber(p.active, 0);
                        const poolSize = toExactNumber(p.poolSize, 0);
                        const rawMaxPool = readOptionalNumber(p.maxPoolSize);
                        const maxPool = Math.max(1, rawMaxPool ?? 1);
                        const qSize = toExactNumber(p.queueSize, 0);
                        const qCap = toExactNumber(p.queueCapacity, 0);
                        const activePct = Math.min(
                          100,
                          Math.round((active / maxPool) * 100),
                        );
                        const isQueueDanger =
                          qCap > 0 && qSize >= Math.ceil(qCap * 0.7);
                        const isQueueWarning = !isQueueDanger && qSize > 0;
                        return (
                          <div
                            key={p.name || `mcp-pool-${idx}`}
                            className={`rounded-[7px] border px-2.5 py-2 text-[11px] ${
                              isQueueDanger
                                ? 'border-[#fca5a5] bg-[#fef2f2]'
                                : isQueueWarning
                                  ? 'border-[#fcd34d] bg-[#fffbeb]'
                                  : 'border-[#dce6ee] bg-[#fbfdfe]'
                            }`}
                          >
                            <div className="flex items-center justify-between gap-1.5 mb-1">
                              <span
                                className="mon-mono font-semibold text-[#132a3e] truncate"
                                title={p.name}
                              >
                                {p.name}
                              </span>
                              <div className="flex items-center gap-1 shrink-0">
                                {isQueueDanger ? (
                                  <span className="px-1.5 py-0.5 rounded text-[10px] font-semibold bg-[#fee2e2] text-[#b91c1c]">
                                    高负载
                                  </span>
                                ) : isQueueWarning ? (
                                  <span className="px-1.5 py-0.5 rounded text-[10px] font-semibold bg-[#fef3c7] text-[#92400e]">
                                    排队中
                                  </span>
                                ) : null}
                                <span
                                  className={`mon-mono px-1.5 py-0.5 rounded text-[10.5px] font-semibold ${
                                    isQueueDanger
                                      ? 'bg-[#fee2e2] text-[#b91c1c]'
                                      : isQueueWarning
                                        ? 'bg-[#fef3c7] text-[#92400e]'
                                        : 'bg-[#edf2f7] text-[#4a6073]'
                                  }`}
                                >
                                  队列 {qSize}
                                  {qCap > 0 ? `/${qCap}` : ''}
                                </span>
                              </div>
                            </div>
                            <div className="h-1.5 rounded-full bg-[#e2eaef] overflow-hidden mb-1">
                              <div
                                style={{
                                  width: `${active > 0 ? Math.max(6, activePct) : 0}%`,
                                  background: isQueueDanger
                                    ? '#dc2626'
                                    : isQueueWarning || activePct >= 80
                                      ? '#d97706'
                                      : '#006e68',
                                }}
                                className="h-full rounded-full transition-all"
                              />
                            </div>
                            <div className="flex items-center justify-between text-[10.5px] mon-mono text-[#52687c]">
                              <span>
                                活跃 <strong className="text-[#132a3e]">{active}</strong>
                              </span>
                              <span>
                                线程 {poolSize}/{rawMaxPool ?? maxPool}
                              </span>
                            </div>
                          </div>
                        );
                      })}
                    </div>
                  ) : null}
                </div>
              ) : null}

              {/* 图例说明 */}
              <div className="pool-legend-row">
                <div className="pool-legend-items">
                  <span>
                    <i className="pool-legend-dot" style={{ background: '#006e68' }} />
                    活跃使用中
                  </span>
                  <span>
                    <i className="pool-legend-dot" style={{ background: '#7dd3fc' }} />
                    池内空闲
                  </span>
                  <span>
                    <i className="pool-legend-dot" style={{ background: '#dbe5ea' }} />
                    剩余可扩容量
                  </span>
                  <span>
                    <i className="pool-legend-dot" style={{ background: '#dc2626' }} />
                    排队预警
                  </span>
                </div>
                <span className="mon-mono muted">HikariCP MXBean · 零查询开销</span>
              </div>

              {/* 平台内置库连接池 */}
              {ctrl ? (
                <div className="monitor-section">
                  <div className="monitor-section-title">
                    <span>平台内置库连接池</span>
                    <span className="mon-mono muted">嵌入式 H2</span>
                  </div>
                  {renderPoolCard(ctrl, true)}
                </div>
              ) : null}

              {/* 业务数据源连接池 */}
              <div className="monitor-section">
                <div className="monitor-section-title">
                  <span>
                    业务数据源连接池（已激活 {activeDsPools.length} / 总计{' '}
                    {dsList.length}）
                  </span>
                  {evictableIdlePools.length > 1 ? (
                    <Button
                      variant="danger-outline"
                      size="xs"
                      loading={evictingAll}
                      disabled={evictingAll || Boolean(evictingId)}
                      onClick={() => handleEvictAllIdle(evictableIdlePools)}
                    >
                      {!evictingAll ? <Unplug className="h-3 w-3" /> : null}
                      <span>释放全部空闲池 ({evictableIdlePools.length})</span>
                    </Button>
                  ) : null}
                </div>
                {dsList.length === 0 ? (
                  <p className="muted" style={{ margin: '8px 0' }}>
                    尚未配置任何业务数据源
                  </p>
                ) : (
                  <div className="pool-list">
                    {activeDsPools.map((item) => renderPoolCard(item, false))}
                    {idleDsPools.length > 0 ? (
                      <>
                        <div className="pool-standby-note">
                          以下 {idleDsPools.length} 个数据源尚未建池（按需懒加载，不占用连接资源）
                        </div>
                        {idleDsPools.map((item) => renderPoolCard(item, false))}
                      </>
                    ) : null}
                  </div>
                )}
              </div>
            </>
          )}
        </div>
      </div>
    </div>,
    document.body,
  );
}
