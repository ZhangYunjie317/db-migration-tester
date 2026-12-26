import React from 'react';
import { ShieldCheck } from 'lucide-react';
import ModalDialog from '../ModalDialog';
import { Button } from '../ui';

const McpInfoModal = React.memo(function McpInfoModal({ open, onClose }) {
  return (
    <ModalDialog
      open={open}
      onClose={onClose}
      title="MCP 能力全景与安全护栏说明"
      titleIcon={<ShieldCheck className="h-4 w-4 text-[#0f766e]" />}
      size="md"
      fullscreenable={false}
      footer={
        <Button variant="primary" size="sm" onClick={onClose}>
          知道了
        </Button>
      }
    >
      {open ? (
        <div className="space-y-4">
          <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
            <div className="rounded-[8px] border border-[#dce6ee] bg-[#f8fafc] p-3.5 space-y-1.5">
              <div className="text-xs font-bold text-[#0f766e]">
                ① 128k Smart-Compact 与 BPE 预算护栏
              </div>
              <p className="text-xs text-[#4b6478] m-0 leading-relaxed">
                精简收口核心工具目录 + 四级语义裁剪与结构化兜底骨架 + 按需{' '}
                <code className="mon-mono">resources/*</code> 与{' '}
                <code className="mon-mono">prompts/*</code>（0 常驻 Token 税）。
              </p>
            </div>
            <div className="rounded-[8px] border border-[#dce6ee] bg-[#f8fafc] p-3.5 space-y-1.5">
              <div className="text-xs font-bold text-[#0f766e]">
                ② Streamable HTTP 与并发诊断闭环
              </div>
              <p className="text-xs text-[#4b6478] m-0 leading-relaxed">
                原生适配 JetBrains IDEA 插件与 Cursor/Cline，支持{' '}
                <code className="mon-mono">Mcp-Session-Id</code>、
                <code className="mon-mono">notifications/cancelled</code> 真取消、
                <code className="mon-mono">render_and_explain_sql</code> 诊断与根因聚类。
              </p>
            </div>
            <div className="rounded-[8px] border border-[#f4dca0] bg-[#fffbeb] p-3.5 space-y-1.5">
              <div className="text-xs font-bold text-[#9a5b00]">
                ③ DML 回滚实测 · 0 提交红线
              </div>
              <p className="text-xs text-[#784910] m-0 leading-relaxed">
                <code className="mon-mono">run_dml_rollback</code>{' '}
                强制回滚并强校验 WHERE + 自动主键推断，绝不写入业务库；正式写入仅允许{' '}
                <code className="mon-mono">create_dml_task</code> 转交网页审核。
              </p>
            </div>
            <div className="rounded-[8px] border border-[#dce6ee] bg-[#f8fafc] p-3.5 space-y-1.5">
              <div className="text-xs font-bold text-[#0f766e]">
                ④ 纯内网直连与独立审计可观测
              </div>
              <p className="text-xs text-[#4b6478] m-0 leading-relaxed">
                免鉴权无业务脱敏直连（报错自动脱敏 JDBC 凭据），调用明细落入独立{' '}
                <code className="mon-mono">mcp_audit_log</code> 表并区分软失败与异常。
              </p>
            </div>
          </div>

          <div className="rounded-[8px] border border-[#d5e2ea] bg-white p-3.5 space-y-2">
            <div className="text-xs font-bold text-[#132a3e]">
              推荐 4 步 AI 协同工作流
            </div>
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-2 text-xs">
              <div className="p-2.5 rounded bg-[#f4f7fa] border border-[#e2ebf1]">
                <strong className="text-[#0f766e] block mb-0.5">
                  1. 扫改与任务编排
                </strong>
                <span className="mon-mono text-[#4b6478]">
                  list_services → scan_sql_changes / manage_task
                </span>
              </div>
              <div className="p-2.5 rounded bg-[#f4f7fa] border border-[#e2ebf1]">
                <strong className="text-[#0f766e] block mb-0.5">
                  2. 聚类归因与详情
                </strong>
                <span className="mon-mono text-[#4b6478]">
                  analyze_failed_cases → get_case_detail → render_and_explain_sql
                </span>
              </div>
              <div className="p-2.5 rounded bg-[#f4f7fa] border border-[#e2ebf1]">
                <strong className="text-[#0f766e] block mb-0.5">
                  3. 并发比对与沙箱回写
                </strong>
                <span className="mon-mono text-[#4b6478]">
                  run_select_tests / compare_ad_hoc_sql / start_batch_task
                </span>
              </div>
              <div className="p-2.5 rounded bg-[#f4f7fa] border border-[#e2ebf1]">
                <strong className="text-[#0f766e] block mb-0.5">
                  4. DML 回滚实测与审核
                </strong>
                <span className="mon-mono text-[#4b6478]">
                  run_dml_rollback → create_dml_task
                </span>
              </div>
            </div>
          </div>
        </div>
      ) : null}
    </ModalDialog>
  );
});

export default McpInfoModal;
