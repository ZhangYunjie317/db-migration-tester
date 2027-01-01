import React, { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { Activity, Database, Layers, PanelLeft, RefreshCw, SlidersHorizontal, X } from 'lucide-react';
import { Segmented } from './ui';
import EngineStatusCard from './EngineStatusCard';

const sections = { drivers: '环境准备', scan: '变更分析', cases: '测试验证', runs: '结果分析', mcp: '辅助工具' };
const densities = ['自动', '紧凑', '标准', '宽松'].map((label, i) => ({
  label, value: ['auto', 'compact', 'normal', 'roomy'][i],
}));

function usePreference(key, fallback) {
  const [value, set] = useState(() => {
    try { return localStorage.getItem(key) || fallback; } catch { return fallback; }
  });
  useEffect(() => {
    try { localStorage.setItem(key, value); } catch { /* 浏览器禁用本地存储时仅保留本次设置 */ }
  }, [key, value]);
  return [value, set];
}

export function useWorkspace() {
  const [page, select] = useState('home');
  const [tabs, setTabs] = useState(['home']);
  const positions = useRef(new Map());
  const current = useRef('home');
  const setPage = React.useCallback((next) => {
    if (next === current.current) return;
    positions.current.set(current.current, window.scrollY);
    current.current = next;
    setTabs(prev => prev.includes(next) ? prev : [...prev, next]);
    select(next);
  }, []);
  useLayoutEffect(() => {
    window.scrollTo(0, positions.current.get(page) || 0);
  }, [page]);
  const remove = (key) => {
    positions.current.delete(key);
    setTabs(prev => prev.filter(k => k !== key));
  };
  return { page, setPage, tabs, remove };
}

// Inactive tabs keep local form state without rerendering on every task poll.
export const PageSlot = React.memo(function PageSlot({ active, children }) {
  return <div hidden={!active}>{children}</div>;
}, (prev, next) => !prev.active && !next.active);

export default function Workspace({ pages, page, tabs, navigate, close, counts, refreshing, refresh, children }) {
  const [fold, setFold] = usePreference('dmt:nav-fold', '0');
  const [density, setDensity] = usePreference('dmt:density', 'auto');
  const [settings, setSettings] = useState(false);
  const [tabOverflow, setTabOverflow] = useState({ left: false, right: false });
  const selected = useRef(null);
  const tabsBarRef = useRef(null);
  const folded = fold === '1';
  const title = key => pages.find(([id]) => key === id)?.[1];

  const syncTabsOverflow = React.useCallback(() => {
    const bar = tabsBarRef.current;
    if (!bar) return;
    const left = bar.scrollLeft > 1;
    const right = bar.scrollWidth - bar.clientWidth - bar.scrollLeft > 1;
    setTabOverflow(prev => (prev.left === left && prev.right === right ? prev : { left, right }));
  }, []);

  useLayoutEffect(() => {
    const root = document.documentElement;
    root.classList.toggle('ws-sidebar-folded', folded);
    return () => {
      root.classList.remove('ws-sidebar-folded');
    };
  }, [folded]);

  useLayoutEffect(() => {
    const tab = selected.current;
    if (tab) {
      const bar = tab.parentElement;
      if (tab.offsetLeft < bar.scrollLeft || tab.offsetLeft + tab.offsetWidth > bar.scrollLeft + bar.clientWidth) {
        bar.scrollLeft = tab.offsetLeft;
      }
    }
    syncTabsOverflow();
  }, [page, tabs, folded, syncTabsOverflow]);

  useEffect(() => {
    window.addEventListener('resize', syncTabsOverflow);
    return () => window.removeEventListener('resize', syncTabsOverflow);
  }, [syncTabsOverflow]);

  const tabsClass = `ws-tabs${tabOverflow.left ? ' is-overflow-left' : ''}${tabOverflow.right ? ' is-overflow-right' : ''}`;

  return (
    <div className={folded ? 'workspace is-folded' : 'workspace'} data-density={density}>
      <aside className="ws-sidebar">
        <div className="ws-brand"><Layers size={32} /><span>迁移测试平台<small>DB Migration Tester</small></span></div>
        <nav id="nav" aria-label="业务模块">
          {pages.map(([key, label, Icon]) => {
            const countVal = counts[key];
            const isNumericCount = typeof countVal === 'number';
            const badgeText = folded && isNumericCount && countVal > 99 ? '99+' : countVal;
            return (
              <React.Fragment key={key}>
                {sections[key] && <div className="ws-group">{sections[key]}</div>}
                <button className="ui-btn" aria-current={page === key ? 'page' : undefined}
                  title={countVal ? `${label}（${countVal}）` : label} aria-label={label} onClick={() => navigate(key)}>
                  <Icon size={17} /><span>{label}</span>
                  {countVal ? (
                    <small className={isNumericCount ? 'ws-nav-badge' : 'ws-nav-badge is-dot'}>
                      {badgeText}
                    </small>
                  ) : null}
                </button>
              </React.Fragment>
            );
          })}
        </nav>
        <div className="sider-footer"><EngineStatusCard /></div>
      </aside>
      <main className="ws-main">
        <header className="ws-top">
          <button className="ui-btn" aria-label="切换侧栏" aria-expanded={!folded}
            onClick={() => setFold(folded ? '0' : '1')}><PanelLeft size={17} /></button>
          <div ref={tabsBarRef} className={tabsClass} aria-label="已打开模块" onScroll={syncTabsOverflow}>
            {tabs.map(key => (
              <div key={key} ref={page === key ? selected : null} className={page === key ? 'is-current' : ''}>
                <button className="ui-btn" aria-pressed={page === key} onClick={() => navigate(key)}>{title(key)}</button>
                {key !== 'home' && <button className="ui-btn ws-close" aria-label={'关闭' + title(key)}
                  onClick={() => close(key)}><X size={13} /></button>}
              </div>
            ))}
          </div>
          <button className="ui-btn ws-tasks" onClick={() => navigate('jobs')} title="任务中心">
            <Activity size={16} />任务 {counts.jobs || 0}
          </button>
          <button className="ui-btn" title="资源监控" aria-label="资源监控"
            onClick={() => window.dispatchEvent(new CustomEvent('dmt:open-monitor'))}><Database size={16} /></button>
          <button id="refresh" className="ui-btn" disabled={refreshing} onClick={refresh} title="刷新数据" aria-label="刷新数据">
            <RefreshCw size={16} className={refreshing ? 'animate-spin' : ''} />
          </button>
          <button className="ui-btn" title="显示设置" aria-expanded={settings} aria-label="显示设置" onClick={() => setSettings(!settings)}>
            <SlidersHorizontal size={16} /><span>显示设置</span>
          </button>
        </header>
        {settings && <div className="ws-settings">界面密度
          <Segmented aria-label="界面密度" options={densities} value={density} onChange={setDensity} />
        </div>}
        <section id="content">
          <div className="ws-heading"><h1 id="title">{title(page)}</h1><span>Oracle　→　GaussDB</span></div>
          {children}
        </section>
      </main>
    </div>
  );
}
