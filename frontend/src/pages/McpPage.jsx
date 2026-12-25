import React, { useEffect, useState } from 'react';
import { Copy, Power, RotateCcw, Save } from 'lucide-react';
import { copyTextSafe } from '../utils/clipboard';
import { prettyJson } from '../utils/jsonExact';
import Badge from '../components/Badge';
import {
  Button,
  CodeTextarea,
  Collapsible,
  FormField,
  NumberStepper,
  SwitchCard,
  Textarea,
  useConfirm,
} from '../components/ui';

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
  const confirm = useConfirm();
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

  const safeBudget = Number.isFinite(Number(maxResponseChars))
    ? Math.max(2000, Math.min(60000, Number(maxResponseChars)))
    : 12000;

  const handleCopyConfig = () =>
    runAction('mcpCopy', async () => {
      const ok = await copyTextSafe(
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
      if (ok) {
        setNotice?.(
          '已复制 MCP 直连配置 JSON，可直接粘贴至客户端配置文件。',
          'success',
        );
      } else {
        setNotice?.('复制失败，请手动复制配置 JSON。', 'warn');
      }
    });

  const handleToggle = () =>
    runAction('mcpToggle', async () => {
      const nextEnabled = !mcp.enabled;
      await onEditMcp({ enabled: nextEnabled });
      setNotice?.(
        nextEnabled ? '已启用 MCP 服务' : '已关闭 MCP 服务',
        'success',
      );
    });

  const handleReset = async () => {
    const ok = await confirm({
      title: '确认恢复默认工具描述？',
      description:
        '将重置自定义的 AI 分析指引与各 MCP 工具调用说明为系统默认值，此操作不可撤销。',
      confirmText: '确认恢复',
      cancelText: '取消',
      variant: 'warning',
    });
    if (!ok) return;
    await runAction('resetRules', async () => {
      await onEditMcp({ reset: true });
      setNotice?.('已恢复默认 MCP 工具描述与分析指引', 'success');
    });
  };

  const handleSave = () =>
    runAction('mcpSave', async () => {
      const parsed = Number(maxResponseChars);
      const budget = Number.isFinite(parsed)
        ? Math.max(2000, Math.min(60000, Math.round(parsed)))
        : 12000;
      const cleanRules = {};
      ruleKeys.forEach((k) => {
        cleanRules[k] = rules[k] || '';
      });
      await onEditMcp({
        guide,
        rules: cleanRules,
        maxResponseChars: budget,
        compactCatalog,
      });
      setNotice?.('MCP 配置与规则已保存', 'success');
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
        <Button
          variant={mcp.enabled ? 'outline' : 'primary'}
          size="sm"
          loading={busyKey === 'mcpToggle'}
          onClick={handleToggle}
        >
          {busyKey === 'mcpToggle' ? null : <Power className="h-3.5 w-3.5" />}
          {mcp.enabled ? '关闭服务' : '启用服务'}
        </Button>
        <Button
          variant="outline"
          size="sm"
          loading={busyKey === 'mcpCopy'}
          onClick={handleCopyConfig}
        >
          {busyKey === 'mcpCopy' ? null : <Copy className="h-3.5 w-3.5" />}
          复制配置 JSON
        </Button>
        <Button
          variant="outline"
          size="sm"
          loading={busyKey === 'resetRules'}
          onClick={handleReset}
        >
          {busyKey === 'resetRules' ? null : (
            <RotateCcw className="h-3.5 w-3.5" />
          )}
          恢复默认描述
        </Button>
      </div>

      <div className="space-y-4 mt-3">
        <SwitchCard
          id="mcp-compact-catalog"
          title="128k 精简工具目录"
          badge="省 55%~60% Token"
          description="默认向 AI 隐藏重叠旧入口，节省约 55%~60% 每轮 System Prompt 工具目录 Token；老工具名 tools/call 仍 100% 兼容。"
          checked={compactCatalog}
          onCheckedChange={setCompactCatalog}
        />

        <FormField
          label="单次响应最大字符预算"
          htmlFor="mcp-budget"
          hint="面向 128k 上下文防撑爆，范围 2,000–60,000 字符，默认 12,000 字符。"
        >
          <div className="flex items-center gap-3.5 flex-wrap">
            <div className="flex-1 min-w-[200px] flex flex-col gap-1">
              <input
                type="range"
                min={2000}
                max={60000}
                step={1000}
                aria-label="单次响应最大字符预算滑块"
                value={safeBudget}
                onChange={(e) => setMaxResponseChars(Number(e.target.value))}
                className="ui-native-reset w-full h-1.5 rounded-full bg-[#dce5ed] accent-[#0f766e] cursor-pointer"
              />
              <div className="flex justify-between text-[11px] font-mono text-[#647b8f]">
                <span>2,000</span>
                <span>12,000（默认）</span>
                <span>60,000</span>
              </div>
            </div>
            <NumberStepper
              id="mcp-budget"
              min={2000}
              max={60000}
              step={1000}
              suffix="字符"
              value={maxResponseChars}
              onChange={setMaxResponseChars}
              className="w-[175px]"
            />
          </div>
        </FormField>

        <CodeTextarea
          id="guide"
          label="AI 分析指引"
          badge="Prompt"
          minHeight={110}
          value={guide}
          onChange={(e) => setGuide(e.target.value)}
        />

        {ruleKeys.length > 0 ? (
          <div className="space-y-2">
            {ruleKeys.map((k) => (
              <Collapsible key={k} title={k}>
                <FormField label="调用说明" htmlFor={`tool-${k}`}>
                  <Textarea
                    id={`tool-${k}`}
                    rows={3}
                    value={rules[k] || ''}
                    onChange={(e) =>
                      setRules((prev) => ({ ...prev, [k]: e.target.value }))
                    }
                  />
                </FormField>
              </Collapsible>
            ))}
          </div>
        ) : null}

        <div>
          <Button
            variant="primary"
            loading={busyKey === 'mcpSave'}
            onClick={handleSave}
          >
            {busyKey === 'mcpSave' ? null : <Save className="h-3.5 w-3.5" />}
            保存 MCP 配置与规则
          </Button>
        </div>

        <Collapsible title={`最近调用审计（${auditRows.length} 条）`}>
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
                      <td>
                        <span
                          className={
                            x.ok
                              ? 'text-[#0b6b5c] font-medium'
                              : 'text-[#b91c1c] font-medium'
                          }
                        >
                          {x.ok ? '成功' : '失败'}
                        </span>
                      </td>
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
        </Collapsible>
      </div>
    </div>
  );
}
