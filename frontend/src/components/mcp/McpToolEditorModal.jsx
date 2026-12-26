import React, { useEffect, useState } from 'react';
import { Save, Wrench } from 'lucide-react';
import { cn } from '../../lib/utils';
import ModalDialog from '../ModalDialog';
import { Button, Segmented, Switch, Textarea } from '../ui';
import {
  EMPTY_ARRAY,
  LEGACY_TOOL_ALIASES,
  SAFETY_META,
  estimateTokens,
  getToolSafety,
} from './mcpUtils';

const McpToolEditorModal = React.memo(function McpToolEditorModal({
  toolName,
  initialDesc,
  initialEnabled,
  defaultDesc,
  compactCatalog,
  isHidden,
  inheritedDisabledTarget,
  schemaObj,
  previewObj,
  effectiveParams,
  fullParams,
  busyKey,
  onClose,
  onApplyToDraft,
  onSaveNow,
}) {
  const [editingText, setEditingText] = useState(initialDesc || '');
  const [editingEnabled, setEditingEnabled] = useState(Boolean(initialEnabled));
  const [modalSchemaView, setModalSchemaView] = useState(
    compactCatalog ? 'effective' : 'full',
  );

  useEffect(() => {
    if (!toolName) return;
    setEditingText(initialDesc || '');
    setEditingEnabled(Boolean(initialEnabled));
    setModalSchemaView(compactCatalog ? 'effective' : 'full');
  }, [toolName, initialDesc, initialEnabled, compactCatalog]);

  const open = Boolean(toolName);
  const editingDisabled = !editingEnabled;
  const safety = toolName
    ? SAFETY_META[getToolSafety(toolName, schemaObj)]
    : null;
  const editingParams =
    modalSchemaView === 'effective' && compactCatalog
      ? effectiveParams || EMPTY_ARRAY
      : fullParams || EMPTY_ARRAY;
  const aliasTarget = toolName ? LEGACY_TOOL_ALIASES[toolName] || '' : '';

  return (
    <ModalDialog
      open={open}
      onClose={onClose}
      title={toolName ? `工具详情与说明 · ${toolName}` : '工具详情'}
      titleIcon={<Wrench className="h-4 w-4 text-[#0f766e]" />}
      size="lg"
      footer={
        <>
          <Button variant="outline" size="sm" onClick={onClose}>
            取消
          </Button>
          <Button
            variant="outline"
            size="sm"
            className="border-[#006e68] text-[#006e68] hover:bg-[#e6f7f5]"
            onClick={() => onApplyToDraft(toolName, editingText, editingEnabled)}
          >
            应用到草稿
          </Button>
          <Button
            variant="primary"
            size="sm"
            loading={busyKey === 'mcpSaveSingleTool'}
            onClick={() => onSaveNow(toolName, editingText, editingEnabled)}
          >
            {busyKey === 'mcpSaveSingleTool' ? null : (
              <Save className="h-3.5 w-3.5" />
            )}
            <span>应用并立即保存</span>
          </Button>
        </>
      }
    >
      {open ? (
        <div className="space-y-4">
          <div className="flex items-center justify-between gap-2 flex-wrap">
            <div className="flex items-center gap-2 flex-wrap">
              <code className="mon-mono text-sm font-bold text-[#132a3e] bg-[#eef4f7] px-2.5 py-1 rounded">
                {toolName}
              </code>
              {safety ? (
                <span
                  className={cn(
                    'text-xs px-2 py-0.5 rounded border',
                    safety.cls,
                  )}
                >
                  {safety.label}
                </span>
              ) : null}
              {editingDisabled ? (
                <span className="text-xs px-2 py-0.5 rounded border border-[#f5c6c4] bg-[#fef1f0] text-[#b91c1c]">
                  已禁用（调用拦截）
                </span>
              ) : inheritedDisabledTarget ? (
                <span className="text-xs px-2 py-0.5 rounded border border-[#f5d08a] bg-[#fff7e0] text-[#9a5b00]">
                  继承禁用（{inheritedDisabledTarget}）
                </span>
              ) : isHidden ? (
                <span className="text-xs px-2 py-0.5 rounded border border-[#d8e3ec] bg-[#f1f5f9] text-[#475569]">
                  Smart-Compact 隐藏（tools/call 仍兼容）
                </span>
              ) : (
                <span className="text-xs px-2 py-0.5 rounded border border-[#bce8e2] bg-[#eefaf8] text-[#0f766e]">
                  当前对 AI 暴露
                </span>
              )}
            </div>
            <div className="inline-flex items-center gap-2">
              <Switch
                id="mcp-modal-tool-enable"
                size="sm"
                checked={editingEnabled}
                onCheckedChange={setEditingEnabled}
              />
              <label
                htmlFor="mcp-modal-tool-enable"
                className="m-0 text-xs text-[#355469] cursor-pointer"
              >
                {editingDisabled ? '已禁用' : '已启用'}
              </label>
            </div>
          </div>

          {aliasTarget && inheritedDisabledTarget ? (
            <div className="rounded-[8px] border border-[#f5d08a] bg-[#fffbeb] px-3 py-2 text-xs text-[#92400e]">
              该旧入口映射至核心工具{' '}
              <code className="mon-mono font-semibold">{aliasTarget}</code>
              ，由于目标核心工具已禁用，调用此旧入口也会被拦截。
            </div>
          ) : null}

          {compactCatalog ? (
            <div className="rounded-[8px] border border-[#bce8e2] bg-[#eefaf8] px-3 py-2 text-xs text-[#0b5e58] flex flex-wrap items-center justify-between gap-2">
              <span>
                当前 Smart-Compact 模式发送的精简契约
                {previewObj &&
                typeof previewObj.compactChars === 'number' &&
                typeof previewObj.fullChars === 'number'
                  ? previewObj.compactChars === 0 &&
                    (previewObj.legacy || isHidden)
                    ? `（隐藏 · 完整 ${previewObj.fullChars} 字）`
                    : `（精简 ${previewObj.compactChars} 字 vs 完整 ${previewObj.fullChars} 字）`
                  : ''}
              </span>
              <Segmented
                aria-label="弹窗 Schema 视图切换"
                size="sm"
                value={modalSchemaView}
                onChange={setModalSchemaView}
                options={[
                  { value: 'effective', label: 'AI 实际所见' },
                  { value: 'full', label: '完整 Schema' },
                ]}
              />
            </div>
          ) : null}

          <div className="space-y-2">
            <div className="flex items-center justify-between gap-2 flex-wrap">
              <label
                htmlFor="mcp-modal-tool-desc"
                className="m-0 text-xs font-semibold text-[#132a3e]"
              >
                工具调用说明（暴露给 AI 的 description）
              </label>
              <div className="flex items-center gap-2">
                <span className="text-xs mon-mono text-[#52687c]">
                  {editingText.length} 字符 · ~{estimateTokens(editingText)}{' '}
                  Tokens
                </span>
                {defaultDesc && editingText !== defaultDesc ? (
                  <Button
                    variant="outline"
                    size="xs"
                    className="border-[#f4dca0] bg-[#fffbeb] text-[#9a5b00] hover:bg-[#fef3c7]"
                    onClick={() => setEditingText(defaultDesc)}
                  >
                    恢复此项默认
                  </Button>
                ) : defaultDesc ? (
                  <span className="text-xs text-[#0b6b5c]">与默认一致</span>
                ) : null}
              </div>
            </div>
            <Textarea
              id="mcp-modal-tool-desc"
              rows={4}
              value={editingText}
              onChange={(e) => setEditingText(e.target.value)}
            />
            {compactCatalog &&
            previewObj?.description &&
            previewObj.description !== editingText ? (
              <div className="rounded-[7px] border border-[#bce8e2] bg-[#f4fbfa] px-3 py-2 text-xs text-[#0b5e58] leading-relaxed">
                <strong>Smart-Compact 实际发送描述：</strong>
                <span className="mon-mono">{previewObj.description}</span>
              </div>
            ) : null}
            {defaultDesc && editingText !== defaultDesc ? (
              <div className="rounded-[7px] border border-[#dce6ee] bg-[#f8fafc] px-3 py-2 text-xs text-[#52687c] leading-relaxed">
                <strong className="text-[#355469]">系统默认说明：</strong>
                <span className="mon-mono">{defaultDesc}</span>
              </div>
            ) : null}
          </div>

          <div className="space-y-2">
            <div className="flex items-center justify-between gap-2">
              <span className="text-xs font-semibold text-[#132a3e]">
                入参 Schema 速览（
                {modalSchemaView === 'effective' && compactCatalog
                  ? 'AI 实际所见 · Smart-Compact'
                  : '完整 Schema'}
                ）
              </span>
              <span className="text-xs mon-mono text-[#647b8f]">
                {editingParams.length} 个参数
              </span>
            </div>
            {editingParams.length > 0 ? (
              <div className="table-wrap !max-h-[260px]">
                <table>
                  <thead>
                    <tr>
                      <th>参数名</th>
                      <th>类型</th>
                      <th>必填</th>
                      <th>约束与说明</th>
                    </tr>
                  </thead>
                  <tbody>
                    {editingParams.map((p) => (
                      <tr key={p.name}>
                        <td className="mon-mono font-semibold text-[#132a3e] whitespace-nowrap">
                          {p.name}
                        </td>
                        <td className="mon-mono text-xs text-[#0f766e]">
                          {p.type}
                        </td>
                        <td className="whitespace-nowrap">
                          {p.required ? (
                            <span className="badge fail">必填</span>
                          ) : (
                            <span className="text-xs text-[#647b8f]">可选</span>
                          )}
                        </td>
                        <td className="text-xs text-[#4b6478]">
                          {p.desc || '—'}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            ) : (
              <div className="rounded-[8px] border border-dashed border-[#cbd7e2] py-5 text-center text-xs text-[#647b8f]">
                该工具无入参或未返回 Schema。
              </div>
            )}
          </div>
        </div>
      ) : null}
    </ModalDialog>
  );
});

export default McpToolEditorModal;
