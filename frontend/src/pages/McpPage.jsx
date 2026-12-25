import React, { useEffect, useState } from 'react';
import { prettyJson } from '../utils/jsonExact';
import Badge from '../components/Badge';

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

  useEffect(() => {
    if (mcp) {
      setGuide(mcp.guide || '');
      setRules(mcp.rules ? { ...mcp.rules } : {});
      setMaxResponseChars(
        typeof mcp.maxResponseChars === 'number' ? mcp.maxResponseChars : 12000,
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
  const ruleKeys = Object.keys(rules);
  const auditRows = (mcp.audit || []).slice().reverse();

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
      return onEditMcp({
        guide,
        rules,
        maxResponseChars: budget,
      });
    });

  return (
    <div id="mcp-body" className="card">
      <h2>MCP 服务（128k 上下文优化 · 纯内网零鉴权直连）</h2>
      <Badge text={mcp.enabled ? '已开启' : '已关闭'} />
      <p className="mon-mono">{url}</p>
      <p className="muted">
        纯内网零鉴权直连模式（JSON-RPC 2.0 Streamable HTTP，无需配置鉴权凭据或访问白名单）。
        不做数据脱敏，完整返回用例参数、仓库路径与原始报错便于排障，支持免凭据调用{' '}
        <code>query_test_data</code> 对源库或目标库执行只读 SQL 探查。
        内置 {ruleKeys.length} 项工具，默认紧凑序列化并启用单次输出字符预算护栏；增删改仅支持登记草稿转交网页审核，绝不自动写入业务库。
      </p>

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
