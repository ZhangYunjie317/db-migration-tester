import React, { useEffect, useState } from 'react';

export function formatElapsed(epochMs, nowMs = Date.now()) {
  const start = Number(epochMs);
  if (!Number.isFinite(start) || start <= 0) return '—';
  const sec = Math.max(0, Math.floor((nowMs - start) / 1000));
  const h = Math.floor(sec / 3600);
  const m = Math.floor((sec % 3600) / 60);
  const s = sec % 60;
  if (h > 0) {
    return `${h}h ${String(m).padStart(2, '0')}m`;
  }
  if (m > 0) {
    return `${m}m ${String(s).padStart(2, '0')}s`;
  }
  return `${s}s`;
}

export const ElapsedTimer = React.memo(function ElapsedTimer({
  epoch,
  active = true,
  className = '',
  prefix = '',
}) {
  const start = Number(epoch);
  const shouldTick = Boolean(active && Number.isFinite(start) && start > 0);
  const [nowMs, setNowMs] = useState(() => Date.now());

  useEffect(() => {
    if (!shouldTick) return undefined;
    setNowMs(Date.now());
    const timer = window.setInterval(() => {
      if (!document.hidden) {
        setNowMs(Date.now());
      }
    }, 1000);
    const onVisibility = () => {
      if (!document.hidden) {
        setNowMs(Date.now());
      }
    };
    document.addEventListener('visibilitychange', onVisibility);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisibility);
    };
  }, [shouldTick, start]);

  return (
    <span className={className || undefined}>
      {prefix}
      {formatElapsed(epoch, nowMs)}
    </span>
  );
});

export default ElapsedTimer;
