import React from 'react';
import { RotateCcw } from 'lucide-react';
import { cn } from '../../lib/utils';
import ModalDialog from '../ModalDialog';
import { Button, Checkbox } from '../ui';

const McpResetModal = React.memo(function McpResetModal({
  open,
  onClose,
  customStats,
  ruleKeysCount,
  defaultCompactLabel,
  defaultBudget,
  defaultMetaCacheTtl,
  defaultAuditRetention,
  resetGuideChk,
  setResetGuideChk,
  resetRulesChk,
  setResetRulesChk,
  resetPolicyChk,
  setResetPolicyChk,
  busyKey,
  onConfirmReset,
}) {
  const resetSelCount =
    (resetGuideChk ? 1 : 0) + (resetRulesChk ? 1 : 0) + (resetPolicyChk ? 1 : 0);

  return (
    <ModalDialog
      open={open}
      onClose={onClose}
      title="恢复 MCP 默认配置"
      titleIcon={<RotateCcw className="h-4 w-4 text-[#d97706]" />}
      size="md"
      fullscreenable={false}
      footer={
        <>
          <Button variant="outline" size="sm" onClick={onClose}>
            取消
          </Button>
          <Button
            variant="primary"
            size="sm"
            disabled={resetSelCount === 0}
            loading={busyKey === 'resetRules'}
            className="bg-[#d97706] border-[#d97706] hover:bg-[#b45309] hover:border-[#b45309] text-white"
            onClick={onConfirmReset}
          >
            确认恢复选中项 ({resetSelCount})
          </Button>
        </>
      }
    >
      {open ? (
        <div className="space-y-3">
          <p className="text-xs text-[#4f667a] m-0 leading-relaxed">
            请勾选需要恢复为系统默认值的配置范围（未勾选的项保持不变，避免误重置响应预算、缓存 TTL 或工具开关）：
          </p>

          {[
            {
              id: 'reset-guide',
              checked: resetGuideChk,
              setChecked: setResetGuideChk,
              disabled: customStats.hasDefaults && !customStats.guideCustom,
              title: 'AI 分析指引（Instructions）',
              sub:
                !customStats.hasDefaults || customStats.guideCustom
                  ? '将重置自定义的 128k 工作流指引文本为系统默认'
                  : '当前已是系统默认内容',
              tag:
                !customStats.hasDefaults || customStats.guideCustom
                  ? '已自定义'
                  : '已是默认',
            },
            {
              id: 'reset-rules',
              checked: resetRulesChk,
              setChecked: setResetRulesChk,
              disabled:
                customStats.hasDefaults && customStats.customTools.length === 0,
              title: `工具调用说明（${ruleKeysCount} 项）`,
              sub:
                customStats.customTools.length > 0
                  ? `受影响工具：${customStats.customTools.join('、')}`
                  : !customStats.hasDefaults
                    ? '将重置所有 MCP 工具调用说明为系统默认'
                    : '全部工具说明均已是系统默认值',
              tag:
                customStats.customTools.length > 0
                  ? `${customStats.customTools.length} 项已自定义`
                  : !customStats.hasDefaults
                    ? '可重置'
                    : '已是默认',
            },
            {
              id: 'reset-policy',
              checked: resetPolicyChk,
              setChecked: setResetPolicyChk,
              disabled: !customStats.policyCustom,
              title: '运行策略（精简目录 / 响应预算 / 缓存 TTL / 审计条数 / 禁用开关）',
              sub: customStats.policyCustom
                ? `将重置为「${defaultCompactLabel} / ${defaultBudget.toLocaleString()} 字符 / TTL ${defaultMetaCacheTtl}s / 保留 ${defaultAuditRetention} 条 / 全部启用」`
                : `当前已是默认策略（${defaultCompactLabel} / ${defaultBudget.toLocaleString()} 字符）`,
              tag: customStats.policyCustom ? '已修改' : '已是默认',
            },
          ].map((item) => (
            <div
              key={item.id}
              onClick={() => {
                if (!item.disabled) item.setChecked(!item.checked);
              }}
              className={cn(
                'flex items-start gap-3 p-3 rounded-[8px] border transition-colors',
                item.disabled
                  ? 'border-[#e2ebf1] bg-[#f8fafc] opacity-60 cursor-not-allowed'
                  : item.checked
                    ? 'border-[#f59e0b] bg-[#fffbeb] cursor-pointer'
                    : 'border-[#dce6ee] bg-white hover:bg-[#f8fafc] cursor-pointer',
              )}
            >
              <div className="pt-0.5" onClick={(e) => e.stopPropagation()}>
                <Checkbox
                  id={item.id}
                  checked={item.checked}
                  disabled={item.disabled}
                  onCheckedChange={item.setChecked}
                />
              </div>
              <div className="min-w-0 flex-1">
                <div className="flex items-center justify-between gap-2 flex-wrap">
                  <span className="text-xs font-semibold text-[#132a3e]">
                    {item.title}
                  </span>
                  <span
                    className={cn(
                      'text-[11px] px-1.5 py-0.5 rounded font-medium',
                      item.disabled
                        ? 'bg-[#eef4f7] text-[#647b8f]'
                        : 'bg-[#fef3c7] text-[#92400e]',
                    )}
                  >
                    {item.tag}
                  </span>
                </div>
                <div className="text-xs text-[#52687c] mt-0.5 leading-relaxed break-words">
                  {item.sub}
                </div>
              </div>
            </div>
          ))}
        </div>
      ) : null}
    </ModalDialog>
  );
});

export default McpResetModal;
