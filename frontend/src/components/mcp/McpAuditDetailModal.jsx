import React, { useEffect, useRef, useState } from 'react';
import { Activity, Check, Copy } from 'lucide-react';
import { copyTextSafe } from '../../utils/clipboard';
import { toExactNumber } from '../../utils/jsonExact';
import { cn } from '../../lib/utils';
import ModalDialog from '../ModalDialog';
import { Button } from '../ui';
import { normalizeAuditStatus } from './mcpUtils';

const McpAuditDetailModal = React.memo(function McpAuditDetailModal({
  selectedAudit,
  onClose,
  savedBudget,
  nextSavedBudgetStep,
  busyKey,
  onBumpBudget,
  setNotice,
}) {
  const [copiedKey, setCopiedKey] = useState('');
  const copyTimerRef = useRef(null);

  useEffect(() => {
    setCopiedKey('');
    if (copyTimerRef.current) {
      window.clearTimeout(copyTimerRef.current);
      copyTimerRef.current = null;
    }
  }, [selectedAudit]);

  useEffect(
    () => () => {
      if (copyTimerRef.current) {
        window.clearTimeout(copyTimerRef.current);
      }
    },
    [],
  );

  const handleCopy = async (key, text, label) => {
    const ok = await copyTextSafe(text);
    if (ok) {
      setCopiedKey(key);
      setNotice?.(`已复制${label}`, 'success');
      if (copyTimerRef.current) {
        window.clearTimeout(copyTimerRef.current);
      }
      copyTimerRef.current = window.setTimeout(() => setCopiedKey(''), 1800);
    } else {
      setNotice?.(`复制${label}失败，请手动选中复制`, 'warn');
    }
  };

  const open = Boolean(selectedAudit);
  const status = selectedAudit ? normalizeAuditStatus(selectedAudit) : 'ok';
  const ms = toExactNumber(selectedAudit?.ms, NaN);
  const respChars = toExactNumber(selectedAudit?.responseChars, NaN);
  const approxTokens = toExactNumber(selectedAudit?.approxTokens, NaN);
  const rawChars = toExactNumber(selectedAudit?.rawChars, NaN);
  const omittedItems = toExactNumber(selectedAudit?.omittedItems, 0);
  const rawBudget = toExactNumber(selectedAudit?.budgetChars, NaN);
  const budgetCap =
    Number.isFinite(rawBudget) && rawBudget > 0 ? rawBudget : savedBudget;
  const budgetLabel =
    Number.isFinite(rawBudget) && rawBudget > 0
      ? `调用时上限 ${budgetCap.toLocaleString()} 字符`
      : `当前上限 ${budgetCap.toLocaleString()} 字符`;
  const errorCopyText = selectedAudit?.error
    ? selectedAudit.errorCode &&
      !String(selectedAudit.error).includes(selectedAudit.errorCode)
      ? `[${selectedAudit.errorCode}] ${selectedAudit.error}`
      : String(selectedAudit.error)
    : [selectedAudit?.errorCode, selectedAudit?.errorCategory]
        .filter(Boolean)
        .join(' · ');

  return (
    <ModalDialog
      open={open}
      onClose={onClose}
      title={
        selectedAudit ? `调用诊断详情 · ${selectedAudit.tool}` : '调用诊断详情'
      }
      titleIcon={<Activity className="h-4 w-4 text-[#0f766e]" />}
      size="md"
      fullscreenable={false}
      footer={
        <>
          {selectedAudit?.truncated && nextSavedBudgetStep ? (
            <Button
              variant="outline"
              size="sm"
              loading={busyKey === 'mcpBumpBudget'}
              className="border-[#f4dca0] bg-[#fffbeb] text-[#9a5b00] hover:bg-[#fef3c7]"
              onClick={onBumpBudget}
            >
              一键调大预算至 {nextSavedBudgetStep.toLocaleString()}
            </Button>
          ) : null}
          <Button variant="primary" size="sm" onClick={onClose}>
            关闭
          </Button>
        </>
      }
    >
      {open ? (
        <div className="space-y-4">
          <div className="grid grid-cols-2 sm:grid-cols-[minmax(0,0.85fr)_minmax(0,0.75fr)_minmax(0,1.55fr)_minmax(0,0.85fr)] gap-2.5 text-xs">
            <div className="p-2.5 rounded-[8px] bg-[#f7fafc] border border-[#e2ebf1] min-w-0">
              <div className="text-[#647b8f]">状态</div>
              <div
                className={cn(
                  'mt-1 font-bold whitespace-nowrap',
                  status === 'ok'
                    ? 'text-[#0b6b5c]'
                    : status === 'soft_fail'
                      ? 'text-[#b45309]'
                      : 'text-[#b91c1c]',
                )}
              >
                {status === 'ok'
                  ? '调用成功'
                  : status === 'soft_fail'
                    ? '业务软失败'
                    : '调用失败'}
              </div>
            </div>
            <div className="p-2.5 rounded-[8px] bg-[#f7fafc] border border-[#e2ebf1] min-w-0">
              <div className="text-[#647b8f]">耗时</div>
              <div className="mt-1 mon-mono font-bold text-[#132a3e] whitespace-nowrap">
                {Number.isFinite(ms) ? `${ms} ms` : '—'}
              </div>
            </div>
            <div className="p-2.5 rounded-[8px] bg-[#f7fafc] border border-[#e2ebf1] min-w-0">
              <div className="text-[#647b8f]">响应体积 / Token</div>
              <div className="mt-1 mon-mono font-bold text-[#132a3e] flex flex-wrap items-baseline gap-x-1">
                <span className="whitespace-nowrap">
                  {Number.isFinite(respChars)
                    ? `${respChars.toLocaleString()} 字`
                    : '—'}
                </span>
                {Number.isFinite(approxTokens) ? (
                  <>
                    <span className="text-[#94a3b8]">/</span>
                    <span className="whitespace-nowrap">
                      ~{approxTokens.toLocaleString()} Tok
                    </span>
                  </>
                ) : null}
              </div>
            </div>
            <div className="p-2.5 rounded-[8px] bg-[#f7fafc] border border-[#e2ebf1] min-w-0">
              <div className="text-[#647b8f]">触发时间</div>
              <div className="mt-1 mon-mono font-medium text-[#132a3e] whitespace-nowrap">
                {String(selectedAudit.time || '').slice(11) ||
                  selectedAudit.time ||
                  '—'}
              </div>
            </div>
          </div>

          {Number.isFinite(respChars) ? (
            <div className="space-y-1.5">
              <div className="flex items-center justify-between text-xs gap-2 flex-wrap">
                <span className="text-[#4b6478]">
                  响应预算占用（{budgetLabel}）
                </span>
                <span
                  className={cn(
                    'mon-mono font-semibold',
                    selectedAudit.fallbackUsed
                      ? 'text-[#b91c1c]'
                      : selectedAudit.truncated
                        ? 'text-[#b45309]'
                        : 'text-[#0f766e]',
                  )}
                >
                  {Math.min(
                    100,
                    Math.round((respChars / Math.max(1, budgetCap)) * 100),
                  )}
                  %
                  {selectedAudit.truncated
                    ? Number.isFinite(rawChars)
                      ? `（原始 ${rawChars.toLocaleString()} 字，已自动截断）`
                      : '（触发自动截断）'
                    : ''}
                </span>
              </div>
              <div className="h-2 rounded-full bg-[#e2ebf1] overflow-hidden">
                <div
                  style={{
                    width: `${Math.min(
                      100,
                      Math.round((respChars / Math.max(1, budgetCap)) * 100),
                    )}%`,
                  }}
                  className={cn(
                    'h-full rounded-full',
                    selectedAudit.fallbackUsed
                      ? 'bg-[#dc2626]'
                      : selectedAudit.truncated
                        ? 'bg-[#d97706]'
                        : 'bg-[#0f766e]',
                  )}
                />
              </div>
            </div>
          ) : null}

          {selectedAudit.argsSummary ? (
            <div className="rounded-[8px] border border-[#dce6ee] bg-[#f8fafc] p-3 text-xs text-[#355469] space-y-1.5">
              <div className="flex items-center justify-between gap-2">
                <span className="font-bold text-[#132a3e]">参数摘要</span>
                <Button
                  variant="outline"
                  size="xs"
                  aria-label="复制参数摘要"
                  onClick={() =>
                    handleCopy('args', selectedAudit.argsSummary, '参数摘要')
                  }
                >
                  {copiedKey === 'args' ? (
                    <Check className="h-3 w-3 text-[#0b6b5c]" />
                  ) : (
                    <Copy className="h-3 w-3" />
                  )}
                  <span>{copiedKey === 'args' ? '已复制' : '复制参数'}</span>
                </Button>
              </div>
              <pre className="!m-0 !p-0 !bg-transparent !text-[#355469] whitespace-pre-wrap break-all text-xs mon-mono">
                {selectedAudit.argsSummary}
              </pre>
            </div>
          ) : null}

          {selectedAudit.error || selectedAudit.errorCode ? (
            <div className="rounded-[8px] border border-[#f5c6c4] bg-[#fef1f0] p-3 text-xs text-[#b91c1c] space-y-1.5">
              <div className="flex items-center justify-between gap-2 flex-wrap">
                <div className="font-bold flex items-center gap-2 flex-wrap">
                  <span>错误诊断摘要</span>
                  {selectedAudit.errorCode ? (
                    <code className="mon-mono px-1.5 py-0.5 rounded bg-white border border-[#f5c6c4]">
                      {selectedAudit.errorCode}
                    </code>
                  ) : null}
                  {selectedAudit.errorCategory ? (
                    <span className="px-1.5 py-0.5 rounded bg-white border border-[#f5c6c4] text-[#991b1b]">
                      {selectedAudit.errorCategory}
                    </span>
                  ) : null}
                </div>
                {errorCopyText ? (
                  <Button
                    variant="outline"
                    size="xs"
                    aria-label="复制报错详情"
                    className="border-[#f5c6c4] bg-white text-[#b91c1c] hover:bg-[#fee2e2]"
                    onClick={() =>
                      handleCopy('error', errorCopyText, '报错详情')
                    }
                  >
                    {copiedKey === 'error' ? (
                      <Check className="h-3 w-3 text-[#0b6b5c]" />
                    ) : (
                      <Copy className="h-3 w-3" />
                    )}
                    <span>{copiedKey === 'error' ? '已复制' : '复制报错'}</span>
                  </Button>
                ) : null}
              </div>
              {selectedAudit.error ? (
                <pre className="!m-0 !p-0 !bg-transparent !text-[#b91c1c] whitespace-pre-wrap break-all text-xs">
                  {selectedAudit.error}
                </pre>
              ) : null}
            </div>
          ) : null}

          <div className="rounded-[8px] border border-[#dce6ee] bg-[#f8fafc] p-3 text-xs text-[#355469] leading-relaxed space-y-1">
            <div>
              <strong className="text-[#132a3e]">完整时间：</strong>
              <span className="mon-mono">{selectedAudit.time || '—'}</span>
              {selectedAudit.clientIp ? (
                <>
                  {' · '}
                  <strong className="text-[#132a3e]">来源 IP：</strong>
                  <span className="mon-mono">{selectedAudit.clientIp}</span>
                </>
              ) : null}
              {selectedAudit.protocolVersion ? (
                <>
                  {' · '}
                  <strong className="text-[#132a3e]">协议：</strong>
                  <span className="mon-mono">
                    {selectedAudit.protocolVersion}
                  </span>
                </>
              ) : null}
            </div>
            <div>
              <strong className="text-[#132a3e]">预算裁剪：</strong>
              {selectedAudit.fallbackUsed
                ? '已触发 Tier 4 紧凑骨架兜底降级（原始结果大幅超出字符预算），建议按分页或过滤条件缩小查询范围，或阶梯调大响应字符预算。'
                : selectedAudit.truncated
                  ? `已触发 128k 单次字符预算护栏裁剪${
                      omittedItems > 0 ? `（省略 ${omittedItems} 条明细）` : ''
                    }；可按返回中的 resumeHint 续读或阶梯调大预算。`
                  : '未触发截断，结果已完整返回给 AI 客户端。'}
            </div>
            {selectedAudit.cacheHit ? (
              <div>
                <strong className="text-[#132a3e]">元数据缓存：</strong>
                <span className="text-[#0b6b5c] font-semibold">
                  本次调用命中进程级表元数据缓存
                </span>
              </div>
            ) : null}
          </div>
        </div>
      ) : null}
    </ModalDialog>
  );
});

export default McpAuditDetailModal;
