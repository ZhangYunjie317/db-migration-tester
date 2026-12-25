import React, { useEffect, useState } from 'react';
import { prettyJson } from '../utils/jsonExact';
import Badge from '../components/Badge';

function formatHitRate(rate) {
  if (typeof rate === 'string') return rate;
  if (typeof rate === 'number' && Number.isFinite(rate)) {
    const pct = rate <= 1 ? rate * 100 : rate;
    return `${Math.round(pct * 10) / 10}%`;
  }
  return '';
}

export default function McpPage({
  mcp,
  busyKey,
  runAction,
  setNotice,
  onEditMcp,
}) {
  const [guide, setGuide] = useState('');
  const [rules, setRules] = useState({});
  const [maxResponseChars, setMaxResponseChars] = useState(12000);
  const [compactCatalog, setCompactCatalog] = useState(true);

  useEffect(() => {
    if (mcp) {
      setGuide(mcp.guide || '');
      setRules(mcp.rules ? { ...mcp.rules } : {});
      setMaxResponseChars(
        typeof mcp.maxResponseChars === 'number' ? mcp.maxResponseChars : 12000,
      );
      setCompactCatalog(
        typeof mcp.compactCatalog === 'boolean' ? mcp.compactCatalog : true,
      );
    }
  }, [mcp]);

  if (!mcp) {
    return (
      <div id="mcp-body" className="card">
        正在读取 MCP 配置…
      </div>
    );
  }

  const url = `${window.location.origin}/mcp`;
  const ruleKeys = Object.keys(rules).filter((k) => !k.startsWith('_'));
  const auditRows = (mcp.audit || []).slice().reverse();
  const catalogStats =
    mcp.catalogStats && typeof mcp.catalogStats === 'object'
      ? mcp.catalogStats
      : null;
  const metadataCache =
    mcp.metadataCache && typeof mcp.metadataCache === 'object'
      ? mcp.metadataCache
      : null;
  const hasCatalogStats =
    catalogStats &&
    (typeof catalogStats.exposedTools === 'number' ||
      typeof catalogStats.totalTools === 'number' ||
      typeof catalogStats.approxTokens === 'number');
  const hasMetadataCache =
    metadataCache &&
    (typeof metadataCache.size === 'number' ||
      typeof metadataCache.hits === 'number');

  const handleCopyConfig = () =>
    runAction('mcpCopy', async () => {
      await navigator.clipboard.writeText(
        prettyJson({
          mcpServers: {
            'migration-tester': {
              transportType: 'streamable-http',
              timeout: 60,
              url,
            },
          },
        }),
      );
      setNotice('已复制 MCP 直连配置 JSON，可直接粘贴至客户端配置文件。');
    });

  const handleToggle = () =>
    runAction('mcpToggle', () => onEditMcp({ enabled: !mcp.enabled }));

  const handleReset = () =>
    runAction('resetRules', () => onEditMcp({ reset: true }));

  const handleSave = () =>
    runAction('mcpSave', () => {
      const parsed = Number(maxResponseChars);
      const budget = Number.isFinite(parsed)
        ? Math.max(2000, Math.min(60000, Math.round(parsed)))
        : 12000;
      const cleanRules = {};
      ruleKeys.forEach((k) => {
        cleanRules[k] = rules[k] || '';
      });
      return onEditMcp({
        guide,
        rules: cleanRules,
        maxResponseChars: budget,
        compactCatalog,
      });
    });

  const metadataCacheTitle = hasMetadataCache
    ? [
        typeof metadataCache.misses === 'number'
          ? `未命中 ${metadataCache.misses} 次`
          : '',
        formatHitRate(metadataCache.hitRate)
          ? `命中率 ${formatHitRate(metadataCache.hitRate)}`
          : '',
        typeof metadataCache.ttlSeconds === 'number'
          ? `TTL ${metadataCache.ttlSeconds}s`
          : '',
      ]
        .filter(Boolean)
        .join(' · ') || '表元数据缓存统计'
    : '';

  return (
    <div id="mcp-body" className="card">
      <h2>MCP 服务（128k 上下文优化 · 纯内网零鉴权直连）</h2>
      <div className="mcp-status-row">
        <Badge text={mcp.enabled ? '已开启' : '已关闭'} />
        {hasCatalogStats ? (
          <span
            className="mcp-metric-pill"
            title={
              typeof catalogStats.catalogChars === 'number'
                ? `tools/list 体积约 ${catalogStats.catalogChars} 字符（${
                    mcp.compactCatalog !== false ? '128k 精简目录' : '全量工具目录'
                  }）`
                : '当前暴露给 AI 客户端的 MCP 工具目录统计'
            }
          >
            当前目录：{catalogStats.exposedTools ?? ruleKeys.length} /{' '}
            {catalogStats.totalTools ?? ruleKeys.length} 项工具
            {typeof catalogStats.approxTokens === 'number'
              ? ` · ~${catalogStats.approxTokens} Tokens`
              : ''}
          </span>
        ) : null}
        {hasMetadataCache ? (
          <span className="mcp-metric-pill" title={metadataCacheTitle}>
            表元数据缓存：{metadataCache.size ?? 0} 张 · 命中{' '}
            {metadataCache.hits ?? 0} 次
          </span>
        ) : null}
      </div>
      <p className="mon-mono">{url}</p>
      <p className="muted">
        纯内网零鉴权直连模式（JSON-RPC 2.0 Streamable HTTP，支持 Batch Array 并发请求，无需配置鉴权凭据或访问白名单）。
        不做数据脱敏，完整返回用例参数、仓库路径与原始报错便于排障；内置{' '}
        {ruleKeys.length}{' '}
        项工具，默认启用紧凑无 HTML 转义序列化、128k 精简工具目录与单次输出字符预算护栏；增删改仅支持登记草稿转交网页审核，绝不自动写入业务库。
      </p>
      <div className="mcp-cap-list">
        <ul>
          <li>
            <strong>批量并发执行 / 采样</strong>：支持 8 路并发 SELECT 执行与 6 路并发参数采样（单批上限 20 条），以及批量参数验证一步执行。
          </li>
          <li>
            <strong>实时双库沙箱与纯回滚实测</strong>：<code>compare_ad_hoc_sql</code> 实时双库改写沙箱（纯内存不污染历史）；<code>run_dml_rollback</code> 纯回滚实测 DML（强制不提交写库）。
          </li>
          <li>
            <strong>自由探查、提交闭环与差异直出</strong>：支持免凭据调用 <code>query_test_data</code>（默认紧凑二维数组，支持 <code>side=&quot;both&quot;</code> 双端并发探查）、<code>list_git_commits</code> 列出分支与提交，以及数据差异直出 <code>diffSamples</code> 与表元数据 5 分钟 TTL 缓存。
          </li>
        </ul>
      </div>

      <div className="toolbar">
        <button
          type="button"
          className={mcp.enabled ? 'quiet' : 'primary'}
          disabled={busyKey === 'mcpToggle'}
          aria-busy={busyKey === 'mcpToggle' ? 'true' : undefined}
          onClick={handleToggle}
        >
          {mcp.enabled ? '关闭服务' : '启用服务'}
        </button>
        <button
          type="button"
          className="quiet"
          disabled={busyKey === 'mcpCopy'}
          aria-busy={busyKey === 'mcpCopy' ? 'true' : undefined}
          onClick={handleCopyConfig}
        >
          复制配置 JSON
        </button>
        <button
          type="button"
          className="quiet"
          disabled={busyKey === 'resetRules'}
          aria-busy={busyKey === 'resetRules' ? 'true' : undefined}
          onClick={handleReset}
        >
          恢复默认描述
        </button>
      </div>

      <div className="mcp-toggle-box">
        <label htmlFor="mcp-compact-catalog" className="mcp-toggle-label">
          <input
            id="mcp-compact-catalog"
            type="checkbox"
            checked={compactCatalog}
            onChange={(e) => setCompactCatalog(e.target.checked)}
          />
          <span>128k 精简工具目录</span>
        </label>
        <p className="mcp-toggle-desc">
          默认向 AI 隐藏重叠旧入口，节省约 55%~60% 每轮 System Prompt 工具目录 Token；老工具名{' '}
          <code>tools/call</code> 仍 100% 兼容
        </p>
      </div>

      <label htmlFor="mcp-budget">
        单次响应最大字符预算（面向 128k 上下文防撑爆，范围 2000–60000，默认 12000）
      </label>
      <input
        id="mcp-budget"
        type="number"
        min={2000}
        max={60000}
        step={1000}
        value={maxResponseChars}
        onChange={(e) => setMaxResponseChars(e.target.value)}
      />

      <label htmlFor="guide">AI 分析指引</label>
      <textarea
        id="guide"
        value={guide}
        onChange={(e) => setGuide(e.target.value)}
      />

      {ruleKeys.map((k) => (
        <details key={k}>
          <summary>{k}</summary>
          <label htmlFor={`tool-${k}`}>调用说明</label>
          <textarea
            id={`tool-${k}`}
            value={rules[k] || ''}
            onChange={(e) =>
              setRules((prev) => ({ ...prev, [k]: e.target.value }))
            }
          />
        </details>
      ))}

      <div style={{ marginTop: 10 }}>
        <button
          type="button"
          className="primary"
          disabled={busyKey === 'mcpSave'}
          aria-busy={busyKey === 'mcpSave' ? 'true' : undefined}
          onClick={handleSave}
        >
          保存 MCP 配置与规则
        </button>
      </div>

      <details>
        <summary>最近调用审计（{auditRows.length} 条）</summary>
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>时间</th>
                <th>工具</th>
                <th>状态</th>
                <th>耗时</th>
                <th>预算截断</th>
              </tr>
            </thead>
            <tbody>
              {auditRows.length ? (
                auditRows.map((x, idx) => (
                  <tr key={`${x.time}-${x.tool}-${idx}`}>
                    <td className="cell-num">{x.time}</td>
                    <td className="mon-mono">{x.tool}</td>
                    <td>{x.ok ? '成功' : '失败'}</td>
                    <td className="cell-num">
                      {typeof x.ms === 'number' ? `${x.ms} ms` : '-'}
                    </td>
                    <td>{x.truncated ? '已裁剪' : '-'}</td>
                  </tr>
                ))
              ) : (
                <tr>
                  <td colSpan={5} className="muted">
                    暂无记录
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>
      </details>
    </div>
  );
}
