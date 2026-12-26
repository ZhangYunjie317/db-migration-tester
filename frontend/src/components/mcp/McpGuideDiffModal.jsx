import React, { useDeferredValue, useEffect, useState } from 'react';
import { GitCompareArrows } from 'lucide-react';
import DiffBox from '../DiffBox';
import ModalDialog from '../ModalDialog';
import { Button, CodeTextarea } from '../ui';
import { estimateTokens } from './mcpUtils';

const McpGuideDiffModal = React.memo(function McpGuideDiffModal({
  open,
  onClose,
  defaultGuide,
  savedGuide,
  initialGuide,
  onApply,
}) {
  const [guideDiffText, setGuideDiffText] = useState(initialGuide || '');
  const deferredGuideDiffText = useDeferredValue(guideDiffText);

  useEffect(() => {
    if (open) {
      setGuideDiffText(initialGuide || '');
    }
  }, [open, initialGuide]);

  const baseline = defaultGuide || savedGuide || '';

  return (
    <ModalDialog
      open={open}
      onClose={onClose}
      title="AI 分析指引 · 与系统默认对照"
      titleIcon={<GitCompareArrows className="h-4 w-4 text-[#0f766e]" />}
      size="xl"
      footer={
        <>
          {defaultGuide && guideDiffText !== defaultGuide ? (
            <Button
              variant="outline"
              size="sm"
              className="border-[#f4dca0] bg-[#fffbeb] text-[#9a5b00] hover:bg-[#fef3c7]"
              onClick={() => setGuideDiffText(defaultGuide)}
            >
              还原为默认
            </Button>
          ) : null}
          <Button variant="outline" size="sm" onClick={onClose}>
            取消
          </Button>
          <Button
            variant="primary"
            size="sm"
            onClick={() => onApply(guideDiffText)}
          >
            应用到草稿
          </Button>
        </>
      }
    >
      {open ? (
        <div className="space-y-4">
          <DiffBox
            left={baseline}
            right={deferredGuideDiffText}
            leftTitle="系统默认指引"
            rightTitle="当前编辑指引"
            leftMeta={`${baseline.length} 字 · ~${estimateTokens(baseline)} Tok`}
            rightMeta={`${guideDiffText.length} 字 · ~${estimateTokens(guideDiffText)} Tok`}
            defaultWrap
          />
          <CodeTextarea
            id="mcp-guide-diff-editor"
            label="在此直接编辑当前指引（上方 Diff 实时同步）"
            badge={`${guideDiffText.length} 字符 · ~${estimateTokens(guideDiffText)} Tokens`}
            minHeight={110}
            value={guideDiffText}
            onChange={(e) => setGuideDiffText(e.target.value)}
          />
        </div>
      ) : null}
    </ModalDialog>
  );
});

export default McpGuideDiffModal;
