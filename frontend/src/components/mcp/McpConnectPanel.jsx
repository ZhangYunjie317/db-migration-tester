import React, { useEffect, useMemo, useRef, useState } from 'react';
import { AlertTriangle, Check, Copy, Link2 } from 'lucide-react';
import * as apiClient from '../../api/client';
import { copyTextSafe } from '../../utils/clipboard';
import { cn } from '../../lib/utils';
import { Button, FormField, Input, NumberStepper, Segmented } from '../ui';
import {
  PROBE_TIMEOUT_MS,
  buildClientSnippet,
  estimateTokens,
  formatMcpProbeHttpError,
  getHeaderSafe,
  parseJsonResponseSafe,
} from './mcpUtils';

function resolveClientFn(name) {
  try {
    if (
      apiClient &&
      Object.prototype.hasOwnProperty.call(apiClient, name) &&
      typeof apiClient[name] === 'function'
    ) {
      return apiClient[name];
    }
  } catch {
    // Partial test mock of api/client without MCP probe exports
  }
  return null;
}

function invokeMcpProbe(url, payload, options = {}) {
  const fn = resolveClientFn('probeMcpEndpoint');
  if (fn) return fn(url, payload, options);
  const { headers = {}, signal } = options;
  const init = {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'application/json, text/event-stream',
      ...headers,
    },
    body: typeof payload === 'string' ? payload : JSON.stringify(payload),
  };
  if (signal) init.signal = signal;
  return globalThis.fetch(url, init);
}

function invokeMcpSessionClose(url, sessionId, options = {}) {
  const fn = resolveClientFn('closeMcpSession');
  if (fn) return fn(url, sessionId, options);
  if (!sessionId) return Promise.resolve(null);
  const init = {
    method: 'DELETE',
    headers: { 'Mcp-Session-Id': sessionId },
  };
  if (options?.signal) init.signal = options.signal;
  return globalThis.fetch(url, init);
}

const McpConnectPanel = React.memo(function McpConnectPanel({
  open,
  onClose,
  url,
  isLocalhostHost,
  enabled,
  busyKey,
  runAction,
  onEditMcp,
  setNotice,
  sectionRef,
}) {
  const [connectTab, setConnectTab] = useState('idea'); // idea | cursor | cline | generic | cli
  const [cliDialect, setCliDialect] = useState('powershell'); // powershell | curl
  const [serverName, setServerName] = useState('migration-tester');
  const [clientTimeout, setClientTimeout] = useState(60);
  const [copiedSnippet, setCopiedSnippet] = useState(false);
  const [probing, setProbing] = useState(false);
  const [probeResult, setProbeResult] = useState(null);

  const copySnippetTimerRef = useRef(null);
  const probeSeqRef = useRef(0);
  const probeAbortRef = useRef(null);

  const abortActiveProbe = () => {
    probeSeqRef.current += 1;
    if (probeAbortRef.current) {
      probeAbortRef.current.abort();
      probeAbortRef.current = null;
    }
    setProbing(false);
  };

  useEffect(() => {
    if (open) {
      abortActiveProbe();
      setCopiedSnippet(false);
      setProbeResult(null);
    } else {
      abortActiveProbe();
    }
  }, [open]);

  useEffect(
    () => () => {
      if (copySnippetTimerRef.current) {
        window.clearTimeout(copySnippetTimerRef.current);
      }
      probeSeqRef.current += 1;
      if (probeAbortRef.current) {
        probeAbortRef.current.abort();
        probeAbortRef.current = null;
      }
    },
    [],
  );

  const connectSnippet = useMemo(
    () =>
      open
        ? buildClientSnippet(
            connectTab,
            url,
            serverName,
            clientTimeout,
            cliDialect,
          )
        : '',
    [open, connectTab, url, serverName, clientTimeout, cliDialect],
  );

  const handleClose = () => {
    abortActiveProbe();
    onClose();
  };

  const handleCopyConnectSnippet = async () => {
    const snippet = buildClientSnippet(
      connectTab,
      url,
      serverName,
      clientTimeout,
      cliDialect,
    );
    const ok = await copyTextSafe(snippet);
    if (ok) {
      setCopiedSnippet(true);
      setNotice?.('已复制客户端接入配置', 'success');
      if (copySnippetTimerRef.current) {
        window.clearTimeout(copySnippetTimerRef.current);
      }
      copySnippetTimerRef.current = window.setTimeout(
        () => setCopiedSnippet(false),
        1800,
      );
    } else {
      setNotice?.('复制失败，请手动选中配置内容复制', 'warn');
    }
  };

  /**
   * 标准 Streamable HTTP 三步握手 + ping 探活（带 10s AbortController 超时、Content-Type 与响应头校验）：
   * ① POST initialize -> ② POST notifications/initialized (202) -> ③ POST tools/list -> ④ POST ping
   */
  const handleRunProbe = async () => {
    abortActiveProbe();
    const seq = ++probeSeqRef.current;
    const controller =
      typeof AbortController !== 'undefined' ? new AbortController() : null;
    probeAbortRef.current = controller;
    let timedOut = false;
    const timeoutId = window.setTimeout(() => {
      timedOut = true;
      controller?.abort();
    }, PROBE_TIMEOUT_MS);

    setProbing(true);
    const steps = [];
    const totalStart = performance.now();
    let sessionId = '';

    const pushProgress = (partial) => {
      if (seq !== probeSeqRef.current) return;
      setProbeResult({
        ...partial,
        steps: [...steps],
      });
    };

    try {
      // Step 1: POST initialize
      const s1Start = performance.now();
      const initResp = await invokeMcpProbe(
        url,
        {
          jsonrpc: '2.0',
          id: 1,
          method: 'initialize',
          params: {
            protocolVersion: '2025-03-26',
            capabilities: {},
            clientInfo: { name: 'dmt-web-probe', version: '1.0' },
          },
        },
        { signal: controller?.signal },
      );
      if (seq !== probeSeqRef.current) return;
      const s1Ms = Math.max(1, Math.round(performance.now() - s1Start));

      if (!initResp || !initResp.ok) {
        const status = initResp?.status || 0;
        const text =
          typeof initResp?.text === 'function'
            ? (await initResp.text()).trim()
            : '';
        if (seq !== probeSeqRef.current) return;
        const httpErr = formatMcpProbeHttpError(status, text);
        steps.push({
          id: 'init',
          label: '① initialize',
          ok: false,
          ms: s1Ms,
          detail: httpErr.detail,
        });
        pushProgress({
          ok: false,
          status,
          ms: Math.max(1, Math.round(performance.now() - totalStart)),
          error: httpErr.error,
        });
        return;
      }

      const initContentType = getHeaderSafe(initResp, 'content-type');
      const initProtoHeader = getHeaderSafe(initResp, 'mcp-protocol-version');
      sessionId = getHeaderSafe(initResp, 'mcp-session-id');

      const parsedInit = await parseJsonResponseSafe(initResp, 'initialize');
      if (seq !== probeSeqRef.current) return;
      if (!parsedInit.ok) {
        steps.push({
          id: 'init',
          label: '① initialize',
          ok: false,
          ms: s1Ms,
          detail: parsedInit.detail,
        });
        pushProgress({
          ok: false,
          status: initResp.status,
          ms: Math.max(1, Math.round(performance.now() - totalStart)),
          error: parsedInit.error,
        });
        return;
      }
      const initData = parsedInit.data;

      // Support legacy batch mock responses gracefully while preferring standard Streamable HTTP object response
      if (Array.isArray(initData)) {
        const rpcErrorItem = initData.find((x) => x && x.error);
        if (rpcErrorItem?.error) {
          const code = rpcErrorItem.error.code;
          const msg = rpcErrorItem.error.message || 'JSON-RPC 调用返回错误';
          const errStr = `JSON-RPC 错误${code !== undefined ? ` (${code})` : ''}：${msg}`;
          steps.push({
            id: 'init',
            label: '① initialize',
            ok: false,
            ms: s1Ms,
            detail: code !== undefined ? `RPC ${code}` : 'RPC 异常',
          });
          pushProgress({
            ok: false,
            status: initResp.status,
            ms: Math.max(1, Math.round(performance.now() - totalStart)),
            error: errStr,
          });
          return;
        }
        const initRes = initData.find((x) => x?.id === 1)?.result;
        const listRes = initData.find((x) => x?.id === 2)?.result;
        if (
          !initRes ||
          typeof initRes.protocolVersion !== 'string' ||
          !initRes.protocolVersion ||
          !listRes ||
          !Array.isArray(listRes.tools)
        ) {
          const errStr =
            '响应不符合 MCP JSON-RPC 2.0 协议（缺少 initialize.protocolVersion 或 tools/list.tools）。';
          steps.push({
            id: 'init',
            label: '① initialize',
            ok: false,
            ms: s1Ms,
            detail: '响应格式异常',
          });
          pushProgress({
            ok: false,
            status: initResp.status,
            ms: Math.max(1, Math.round(performance.now() - totalStart)),
            error: errStr,
          });
          return;
        }
        const listJson = JSON.stringify(listRes);
        steps.push(
          {
            id: 'init',
            label: '① initialize',
            ok: true,
            ms: s1Ms,
            detail: '已握手',
          },
          {
            id: 'list',
            label: '③ tools/list',
            ok: true,
            ms: s1Ms,
            detail: `${listRes.tools.length} 项工具`,
          },
        );
        pushProgress({
          ok: true,
          ms: Math.max(1, Math.round(performance.now() - totalStart)),
          protocol: initRes.protocolVersion,
          serverVersion: initRes.serverInfo?.version || '',
          sessionId,
          contentType: initContentType,
          headerProtocol: initProtoHeader,
          exposed: listRes.tools.length,
          chars: listJson.length,
          tokens: estimateTokens(listJson),
        });
        return;
      }

      if (initData?.error) {
        const code = initData.error.code;
        const msg = initData.error.message || 'JSON-RPC 调用返回错误';
        const errStr = `JSON-RPC 错误${code !== undefined ? ` (${code})` : ''}：${msg}`;
        steps.push({
          id: 'init',
          label: '① initialize',
          ok: false,
          ms: s1Ms,
          detail: code !== undefined ? `RPC ${code}` : 'RPC 异常',
        });
        pushProgress({
          ok: false,
          status: initResp.status,
          ms: Math.max(1, Math.round(performance.now() - totalStart)),
          error: errStr,
        });
        return;
      }

      const initRes = initData?.result;
      if (
        !initRes ||
        typeof initRes.protocolVersion !== 'string' ||
        !initRes.protocolVersion
      ) {
        const errStr =
          'initialize 响应不符合 MCP JSON-RPC 2.0 协议（缺少 result.protocolVersion）。';
        steps.push({
          id: 'init',
          label: '① initialize',
          ok: false,
          ms: s1Ms,
          detail: '缺少 protocolVersion',
        });
        pushProgress({
          ok: false,
          status: initResp.status,
          ms: Math.max(1, Math.round(performance.now() - totalStart)),
          error: errStr,
        });
        return;
      }

      const negotiatedProtocol = initRes.protocolVersion;
      steps.push({
        id: 'init',
        label: '① initialize',
        ok: true,
        ms: s1Ms,
        detail: [
          sessionId ? `Session ${sessionId.slice(0, 8)}…` : '已握手',
          initProtoHeader ? '版本头校验通过' : '',
        ]
          .filter(Boolean)
          .join(' · '),
      });
      pushProgress({
        ok: null,
        ms: Math.max(1, Math.round(performance.now() - totalStart)),
        protocol: negotiatedProtocol,
      });

      const sessionHeaders = {
        'MCP-Protocol-Version': negotiatedProtocol,
        ...(sessionId ? { 'Mcp-Session-Id': sessionId } : {}),
      };

      // Step 2: POST notifications/initialized (expects HTTP 202)
      const s2Start = performance.now();
      const notifResp = await invokeMcpProbe(
        url,
        {
          jsonrpc: '2.0',
          method: 'notifications/initialized',
        },
        {
          headers: sessionHeaders,
          signal: controller?.signal,
        },
      );
      if (seq !== probeSeqRef.current) return;
      const s2Ms = Math.max(1, Math.round(performance.now() - s2Start));
      const notifStatus = notifResp?.status || 0;
      if (!notifResp || notifStatus >= 400) {
        const notifText =
          notifStatus === 403 && typeof notifResp?.text === 'function'
            ? (await notifResp.text()).trim()
            : '';
        if (seq !== probeSeqRef.current) return;
        const httpErr =
          notifStatus === 403
            ? formatMcpProbeHttpError(403, notifText)
            : {
                detail: `HTTP ${notifStatus}`,
                error: `notifications/initialized 返回 HTTP ${notifStatus}（期望 202 Accepted）`,
              };
        steps.push({
          id: 'initialized',
          label: '② notifications/initialized',
          ok: false,
          ms: s2Ms,
          detail: httpErr.detail,
        });
        pushProgress({
          ok: false,
          status: notifStatus,
          ms: Math.max(1, Math.round(performance.now() - totalStart)),
          error: httpErr.error,
        });
        return;
      }
      steps.push({
        id: 'initialized',
        label: '② notifications/initialized',
        ok: true,
        ms: s2Ms,
        warn: notifStatus !== 202,
        detail:
          notifStatus === 202
            ? 'HTTP 202 Accepted'
            : `HTTP ${notifStatus}（规范推荐 202）`,
      });
      pushProgress({
        ok: null,
        ms: Math.max(1, Math.round(performance.now() - totalStart)),
        protocol: negotiatedProtocol,
      });

      // Step 3: POST tools/list
      const s3Start = performance.now();
      const listResp = await invokeMcpProbe(
        url,
        {
          jsonrpc: '2.0',
          id: 2,
          method: 'tools/list',
          params: {},
        },
        {
          headers: sessionHeaders,
          signal: controller?.signal,
        },
      );
      if (seq !== probeSeqRef.current) return;
      const s3Ms = Math.max(1, Math.round(performance.now() - s3Start));
      if (!listResp || !listResp.ok) {
        const listStatus = listResp?.status || 0;
        const listText =
          listStatus === 403 && typeof listResp?.text === 'function'
            ? (await listResp.text()).trim()
            : '';
        if (seq !== probeSeqRef.current) return;
        const httpErr =
          listStatus === 403
            ? formatMcpProbeHttpError(403, listText)
            : {
                detail: `HTTP ${listStatus}`,
                error: `tools/list 返回 HTTP ${listStatus}`,
              };
        steps.push({
          id: 'list',
          label: '③ tools/list',
          ok: false,
          ms: s3Ms,
          detail: httpErr.detail,
        });
        pushProgress({
          ok: false,
          status: listStatus,
          ms: Math.max(1, Math.round(performance.now() - totalStart)),
          error: httpErr.error,
        });
        return;
      }
      const listProtoHeader = getHeaderSafe(listResp, 'mcp-protocol-version');
      const listContentType = getHeaderSafe(listResp, 'content-type');
      const parsedList = await parseJsonResponseSafe(listResp, 'tools/list');
      if (seq !== probeSeqRef.current) return;
      if (!parsedList.ok) {
        steps.push({
          id: 'list',
          label: '③ tools/list',
          ok: false,
          ms: s3Ms,
          detail: parsedList.detail,
        });
        pushProgress({
          ok: false,
          status: listResp.status,
          ms: Math.max(1, Math.round(performance.now() - totalStart)),
          error: parsedList.error,
        });
        return;
      }
      const listData = parsedList.data;
      if (listData?.error) {
        const code = listData.error.code;
        const msg = listData.error.message || 'tools/list 返回错误';
        const errStr = `JSON-RPC 错误${code !== undefined ? ` (${code})` : ''}：${msg}`;
        steps.push({
          id: 'list',
          label: '③ tools/list',
          ok: false,
          ms: s3Ms,
          detail: code !== undefined ? `RPC ${code}` : 'RPC 异常',
        });
        pushProgress({
          ok: false,
          status: listResp.status,
          ms: Math.max(1, Math.round(performance.now() - totalStart)),
          error: errStr,
        });
        return;
      }
      const listRes = listData?.result;
      if (!listRes || !Array.isArray(listRes.tools)) {
        const errStr = 'tools/list 响应缺少 result.tools 数组';
        steps.push({
          id: 'list',
          label: '③ tools/list',
          ok: false,
          ms: s3Ms,
          detail: '缺少 tools 数组',
        });
        pushProgress({
          ok: false,
          status: listResp.status,
          ms: Math.max(1, Math.round(performance.now() - totalStart)),
          error: errStr,
        });
        return;
      }
      const listJson = JSON.stringify(listRes);
      const listTokens = estimateTokens(listJson);
      steps.push({
        id: 'list',
        label: '③ tools/list',
        ok: true,
        ms: s3Ms,
        detail: `${listRes.tools.length} 项工具 · ${listJson.length.toLocaleString()} 字 (~${listTokens.toLocaleString()} Tokens)`,
      });

      // Step 4: POST ping (measure RTT)
      let pingMs = null;
      let pingOk = false;
      let pingError = '';
      const s4Start = performance.now();
      try {
        const pingResp = await invokeMcpProbe(
          url,
          {
            jsonrpc: '2.0',
            id: 3,
            method: 'ping',
            params: {},
          },
          {
            headers: sessionHeaders,
            signal: controller?.signal,
          },
        );
        if (seq !== probeSeqRef.current) return;
        const elapsed4 = Math.max(1, Math.round(performance.now() - s4Start));
        if (pingResp && pingResp.ok) {
          const parsedPing = await parseJsonResponseSafe(pingResp, 'ping');
          if (seq !== probeSeqRef.current) return;
          if (!parsedPing.ok) {
            pingError = parsedPing.error;
            steps.push({
              id: 'ping',
              label: '④ ping',
              ok: false,
              ms: elapsed4,
              detail: parsedPing.detail,
            });
          } else if (parsedPing.data?.error) {
            pingError = `ping 返回 JSON-RPC 错误 (${parsedPing.data.error.code})：${parsedPing.data.error.message || '未知错误'}`;
            steps.push({
              id: 'ping',
              label: '④ ping',
              ok: false,
              ms: elapsed4,
              detail: `ping 返回错误 (${parsedPing.data.error.code})`,
            });
          } else {
            pingOk = true;
            pingMs = elapsed4;
            steps.push({
              id: 'ping',
              label: '④ ping',
              ok: true,
              ms: elapsed4,
              detail: `RTT ${elapsed4} ms`,
            });
          }
        } else {
          const pingStatus = pingResp?.status || 0;
          const pingText =
            pingStatus === 403 && typeof pingResp?.text === 'function'
              ? (await pingResp.text()).trim()
              : '';
          if (seq !== probeSeqRef.current) return;
          const httpErr =
            pingStatus === 403
              ? formatMcpProbeHttpError(403, pingText)
              : {
                  detail: `HTTP ${pingStatus}`,
                  error: `ping 返回 HTTP ${pingStatus}`,
                };
          pingError = httpErr.error;
          steps.push({
            id: 'ping',
            label: '④ ping',
            ok: false,
            ms: elapsed4,
            detail: httpErr.detail,
          });
        }
      } catch (pingErr) {
        if (pingErr?.name === 'AbortError' && !timedOut) return;
        const elapsed4 = Math.max(1, Math.round(performance.now() - s4Start));
        pingError = timedOut
          ? `ping 超时（超过 ${PROBE_TIMEOUT_MS / 1000}s）`
          : pingErr?.message || 'ping 失败';
        steps.push({
          id: 'ping',
          label: '④ ping',
          ok: false,
          ms: elapsed4,
          detail: pingError,
        });
      }

      pushProgress({
        ok: pingOk,
        partialWarning: !pingOk,
        error: !pingOk ? pingError || 'ping 探活未通过' : '',
        ms: Math.max(1, Math.round(performance.now() - totalStart)),
        pingMs,
        protocol: negotiatedProtocol,
        serverVersion: initRes.serverInfo?.version || '',
        sessionId,
        contentType: listContentType || initContentType,
        headerProtocol: listProtoHeader || initProtoHeader,
        exposed: listRes.tools.length,
        chars: listJson.length,
        tokens: listTokens,
      });
    } catch (err) {
      if (seq !== probeSeqRef.current) return;
      if (err?.name === 'AbortError' && !timedOut) return;
      const elapsed = Math.max(1, Math.round(performance.now() - totalStart));
      const errMsg = timedOut
        ? `探测超时（超过 ${PROBE_TIMEOUT_MS / 1000}s），请检查服务端口或网络连通性。`
        : err?.message || '网络连接失败，请确认服务端口可访问。';
      pushProgress({
        ok: false,
        status: 0,
        ms: elapsed,
        error: errMsg,
      });
    } finally {
      // Best-effort DELETE /mcp cleanup so probe never leaks temporary sessions (including early failures)
      if (sessionId) {
        try {
          await invokeMcpSessionClose(url, sessionId);
        } catch {
          // ignore cleanup failures
        }
      }
      window.clearTimeout(timeoutId);
      if (seq === probeSeqRef.current) {
        probeAbortRef.current = null;
        setProbing(false);
      }
    }
  };

  if (!open) return null;
  return (
    <section
      ref={sectionRef}
      aria-label="客户端接入配置与连通性自检"
      className="mcp-connect"
    >
      <div className="flex items-center gap-2 flex-wrap mb-3">
        <Link2 size={16} /> <strong className="mr-auto">客户端接入配置与连通性自检</strong>
          <Button
            variant="primary"
            size="sm"
            className={
              copiedSnippet
                ? 'bg-[#059669] border-[#059669] hover:bg-[#047857]'
                : undefined
            }
            onClick={handleCopyConnectSnippet}
          >
            {copiedSnippet ? (
              <Check className="h-3.5 w-3.5" />
            ) : (
              <Copy className="h-3.5 w-3.5" />
            )}
            <span>{copiedSnippet ? '已复制到剪贴板' : '复制当前配置'}</span>
          </Button>
          <Button variant="outline" size="sm" onClick={handleClose}>
            关闭
          </Button>
      </div>
        <div className="space-y-4">
          {!enabled ? (
            <div className="rounded-[8px] border border-[#f5d08a] bg-[#fffbeb] px-3.5 py-2.5 flex flex-wrap items-center justify-between gap-2 text-xs text-[#92400e]">
              <span>
                <strong>注意：</strong>MCP 服务当前已停用，客户端连接此地址将收到{' '}
                <code className="mon-mono">404 Disabled</code>。
              </span>
              <Button
                variant="primary"
                size="xs"
                loading={busyKey === 'mcpToggle'}
                onClick={() =>
                  runAction('mcpToggle', async () => {
                    await onEditMcp({ enabled: true });
                    setProbeResult(null);
                    setNotice?.('MCP 服务已启用', 'success');
                  })
                }
              >
                立即启用服务
              </Button>
            </div>
          ) : null}

          {isLocalhostHost ? (
            <div className="rounded-[8px] border border-[#f4dca0] bg-[#fffbeb] px-3.5 py-2.5 flex items-start gap-2 text-xs text-[#92400e]">
              <AlertTriangle className="h-4 w-4 shrink-0 text-[#d97706] mt-0.5" />
              <span>
                <strong>内网共享提醒：</strong>当前地址为本机回环（
                <code className="mon-mono">{window.location.hostname}</code>
                ），<strong>分享给同事的 IDEA 插件时请将地址替换为本机内网 IP</strong>
                （例如{' '}
                <code className="mon-mono">
                  http://10.x.x.x:{window.location.port || '8080'}/mcp
                </code>
                ）。
              </span>
            </div>
          ) : null}

          <Segmented
            aria-label="客户端类型"
            value={connectTab}
            onChange={(next) => {
              setConnectTab(next);
              setCopiedSnippet(false);
            }}
            options={[
              { value: 'idea', label: 'JetBrains IDEA 插件（推荐）' },
              { value: 'cursor', label: 'Cursor' },
              { value: 'cline', label: 'Cline / Roo' },
              { value: 'generic', label: '通用 MCP' },
              { value: 'cli', label: '命令行探测' },
            ]}
          />

          {connectTab === 'idea' ? (
            <div className="rounded-[8px] border border-[#bce8e2] bg-[#eefaf8] px-3.5 py-2.5 text-xs text-[#0b5e58] leading-relaxed">
              <strong>JetBrains IDEA（Streamable HTTP）接入步骤：</strong>
              打开{' '}
              <code className="mon-mono">
                Settings → Tools → AI Assistant / MCP Servers
              </code>
              ，选择 <strong>Streamable HTTP</strong> 类型，填入下方 URL 或直接导入
              JSON（支持免鉴权直连、
              <code className="mon-mono">Mcp-Session-Id</code> 与长任务保活）。
            </div>
          ) : null}

          {connectTab === 'cli' ? (
            <div className="flex items-center justify-between gap-2 flex-wrap">
              <span className="text-xs text-[#52687c]">
                选择本机终端语法（Windows 默认 PowerShell 5.1，避免 bash 反斜杠报错）：
              </span>
              <Segmented
                aria-label="命令行语法"
                size="sm"
                value={cliDialect}
                onChange={(v) => {
                  setCliDialect(v);
                  setCopiedSnippet(false);
                }}
                options={[
                  { value: 'powershell', label: 'Windows PowerShell 5.1' },
                  { value: 'curl', label: 'Linux / macOS curl' },
                ]}
              />
            </div>
          ) : (
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
              <FormField label="Server 名称" htmlFor="mcp-connect-name">
                <Input
                  id="mcp-connect-name"
                  size="sm"
                  mono
                  value={serverName}
                  onChange={(e) => {
                    setServerName(e.target.value);
                    setCopiedSnippet(false);
                  }}
                />
              </FormField>
              {connectTab === 'idea' ||
              connectTab === 'cline' ||
              connectTab === 'generic' ? (
                <FormField label="请求超时（秒）" htmlFor="mcp-connect-timeout">
                  <NumberStepper
                    id="mcp-connect-timeout"
                    size="sm"
                    min={5}
                    max={300}
                    step={5}
                    suffix="秒"
                    value={clientTimeout}
                    onChange={(val) => {
                      setClientTimeout(val);
                      setCopiedSnippet(false);
                    }}
                    className="w-full"
                  />
                </FormField>
              ) : (
                <div className="flex items-end pb-1.5 text-xs text-[#647b8f]">
                  粘贴至项目或用户目录的 .cursor/mcp.json
                </div>
              )}
            </div>
          )}

          <div className="rounded-[8px] border border-[#cfdce6] overflow-hidden">
            <div className="px-3 py-1.5 bg-[#eef3f7] border-b border-[#d5e0ea] flex items-center justify-between gap-2 text-xs text-[#4b6478]">
              <span className="mon-mono font-semibold">
                {connectTab === 'cli'
                  ? cliDialect === 'powershell'
                    ? 'PowerShell 5.1 (Invoke-RestMethod)'
                    : 'Bash / curl'
                  : 'Streamable HTTP JSON'}
              </span>
              <span className="mon-mono truncate">{url}</span>
            </div>
            <pre className="!m-0 !rounded-none !bg-[#10283b] !text-[#e2f1f8] !p-3.5 text-xs overflow-x-auto leading-relaxed">
              {connectSnippet}
            </pre>
          </div>

          <div className="rounded-[8px] border border-[#dce6ee] bg-[#f8fafc] p-3.5 space-y-2.5">
            <div className="flex items-center justify-between gap-2 flex-wrap">
              <span className="text-xs font-semibold text-[#132a3e]">
                标准 Streamable HTTP 握手自检（initialize → initialized → tools/list → ping）
              </span>
              <Button
                variant="outline"
                size="xs"
                loading={probing}
                className="border-[#006e68] text-[#006e68] hover:bg-[#e6f7f5]"
                onClick={handleRunProbe}
              >
                {probing ? '探测中…' : '立即探测 /mcp'}
              </Button>
            </div>
            {probeResult ? (
              <div className="space-y-2">
                {Array.isArray(probeResult.steps) &&
                probeResult.steps.length > 0 ? (
                  <div className="grid grid-cols-1 sm:grid-cols-2 gap-1.5">
                    {probeResult.steps.map((st) => (
                      <div
                        key={st.id}
                        className={cn(
                          'rounded-[6px] border px-2.5 py-1.5 text-xs flex items-center justify-between gap-2',
                          st.ok
                            ? st.warn
                              ? 'border-[#f4dca0] bg-[#fffbeb] text-[#92400e]'
                              : 'border-[#b7e6da] bg-[#eefaf7] text-[#0b6b5c]'
                            : 'border-[#f5c6c4] bg-[#fef1f0] text-[#b91c1c]',
                        )}
                      >
                        <div className="min-w-0 truncate">
                          <strong className="mon-mono">
                            {st.ok ? '✓' : '✕'} {st.label}
                          </strong>
                          {st.detail ? (
                            <span className="ml-1.5 opacity-90">
                              {st.detail}
                            </span>
                          ) : null}
                        </div>
                        <span className="mon-mono shrink-0 opacity-80">
                          {st.ms}ms
                        </span>
                      </div>
                    ))}
                  </div>
                ) : null}
                {probeResult.ok === true ? (
                  <div className="rounded-[7px] border border-[#b7e6da] bg-[#e6f7f2] px-3 py-2 text-xs text-[#0b6b5c] flex flex-wrap items-center justify-between gap-2">
                    <span>
                      <strong>✓ 握手成功</strong> · 协议{' '}
                      <code className="mon-mono">{probeResult.protocol}</code>
                      {probeResult.serverVersion
                        ? ` · v${probeResult.serverVersion}`
                        : ''}{' '}
                      · 暴露 <strong>{probeResult.exposed}</strong> 项工具（
                      {probeResult.chars.toLocaleString()} 字符 / ~
                      {probeResult.tokens.toLocaleString()} Tokens）
                      {typeof probeResult.pingMs === 'number'
                        ? ` · ping ${probeResult.pingMs}ms`
                        : ''}
                    </span>
                    <span className="mon-mono font-semibold">
                      总计 {probeResult.ms} ms
                    </span>
                  </div>
                ) : probeResult.partialWarning ? (
                  <div className="rounded-[7px] border border-[#f4dca0] bg-[#fffbeb] px-3 py-2 text-xs text-[#92400e] flex flex-wrap items-center justify-between gap-2">
                    <span>
                      <strong>⚠ 部分通过（ping 探活异常）</strong> · 协议{' '}
                      <code className="mon-mono">{probeResult.protocol}</code>
                      {probeResult.serverVersion
                        ? ` · v${probeResult.serverVersion}`
                        : ''}{' '}
                      · 暴露 <strong>{probeResult.exposed}</strong> 项工具，但 ④
                      ping 失败：{probeResult.error}
                    </span>
                    <span className="mon-mono font-semibold">
                      总计 {probeResult.ms} ms
                    </span>
                  </div>
                ) : probeResult.ok === false ? (
                  <div className="rounded-[7px] border border-[#f5c6c4] bg-[#fef1f0] px-3 py-2 text-xs text-[#b91c1c]">
                    <strong>✕ 探测失败</strong>（{probeResult.ms} ms）：
                    {probeResult.error}
                  </div>
                ) : null}
              </div>
            ) : (
              <p className="text-xs text-[#647b8f] m-0">
                点击“立即探测 /mcp”执行标准 Streamable HTTP 三步握手与 ping（10s 超时护栏），自动校验{' '}
                <code className="mon-mono">Content-Type</code>、
                <code className="mon-mono">MCP-Protocol-Version</code> 与工具目录 BPE Token 体积。
              </p>
            )}
          </div>
        </div>
    </section>
  );
});

export default McpConnectPanel;
