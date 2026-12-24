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

  useEffect(() => {
    if (mcp) {
      setGuide(mcp.guide || '');
      setRules(mcp.rules ? { ...mcp.rules } : {});
    }
  }, [mcp]);

  if (!mcp) {
    return (
      <div id="mcp-body" className="card">
        正在读取本机 MCP 配置…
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
              type: 'http',
              url,
              headers: { Authorization: `Bearer ${mcp.token}` },
            },
          },
        }),
      );
      setNotice('已复制含访问令牌的本机配置，请勿外传。');
    });

  const handleToggle = () =>
    runAction('mcpToggle', () => onEditMcp({ enabled: !mcp.enabled }));

  const handleRotate = () =>
    runAction('rotate', async () => {
      if (!window.confirm('令牌更换后旧客户端需重新配置。确定？')) return;
      await onEditMcp({ rotate: true });
    });

  const handleReset = () =>
    runAction('resetRules', () => onEditMcp({ reset: true }));

  const handleSave = () =>
    runAction('mcpSave', () =>
      onEditMcp({
        guide,
        rules,
      }),
    );

  return (
    <div id="mcp-body" className="card">
      <h2>本机 MCP 服务</h2>
      <Badge text={mcp.enabled ? '已开启' : '已关闭'} />
      <p>{url}</p>
      <p className="muted">
        仅限本机 HTTP MCP 客户端。令牌与主机访问权限同样重要。修改描述后请重连客户端。增删改只能发起申请。
      </p>

      <div className="toolbar">
        <button
          type="button"
          className="primary"
          disabled={busyKey === 'mcpToggle'}
          onClick={handleToggle}
        >
          {mcp.enabled ? '关闭服务' : '启用服务'}
        </button>
        <button
          type="button"
          className="quiet"
          disabled={busyKey === 'mcpCopy'}
          onClick={handleCopyConfig}
        >
          复制配置 JSON
        </button>
        <button
          type="button"
          className="quiet"
          disabled={busyKey === 'rotate'}
          onClick={handleRotate}
        >
          更换令牌
        </button>
        <button
          type="button"
          className="quiet"
          disabled={busyKey === 'resetRules'}
          onClick={handleReset}
        >
          恢复默认描述
        </button>
      </div>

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
          onClick={handleSave}
        >
          保存工具规则
        </button>
      </div>

      <details>
        <summary>最近调用</summary>
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>时间</th>
                <th>工具</th>
                <th>状态</th>
              </tr>
            </thead>
            <tbody>
              {auditRows.length ? (
                auditRows.map((x, idx) => (
                  <tr key={`${x.time}-${x.tool}-${idx}`}>
                    <td>{x.time}</td>
                    <td>{x.tool}</td>
                    <td>{x.ok ? '成功' : '失败'}</td>
                  </tr>
                ))
              ) : (
                <tr>
                  <td colSpan={3} className="muted">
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
