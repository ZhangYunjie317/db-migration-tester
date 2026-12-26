import React, { createContext, useCallback, useContext, useEffect, useRef, useState } from 'react';
import * as AlertDialog from '@radix-ui/react-alert-dialog';
import { AlertTriangle, HelpCircle, ShieldCheck, Trash2 } from 'lucide-react';
import { cn } from '../../lib/utils';
import { Button } from './Button';

const ConfirmContext = createContext(null);

export function ConfirmProvider({ children }) {
  const [state, setState] = useState({
    open: false,
    title: '',
    targetText: '',
    warningNotice: '',
    safetyNotice: '',
    description: '',
    confirmText: '确认',
    cancelText: '取消',
    variant: 'danger',
  });
  const resolverRef = useRef(null);

  useEffect(
    () => () => {
      if (resolverRef.current) {
        const resolve = resolverRef.current;
        resolverRef.current = null;
        resolve(false);
      }
    },
    [],
  );

  const settle = useCallback((accepted) => {
    const resolve = resolverRef.current;
    resolverRef.current = null;
    setState((prev) => ({ ...prev, open: false }));
    if (resolve) resolve(Boolean(accepted));
  }, []);

  const confirm = useCallback((opts) => {
    const config =
      typeof opts === 'string'
        ? { title: '请确认操作', description: opts }
        : opts || {};

    if (resolverRef.current) {
      resolverRef.current(false);
      resolverRef.current = null;
    }

    return new Promise((resolve) => {
      resolverRef.current = resolve;
      setState({
        open: true,
        title: config.title || '请确认操作',
        targetText: config.targetText || '',
        warningNotice: config.warningNotice || '',
        safetyNotice: config.safetyNotice || '',
        description: config.description || '',
        confirmText: config.confirmText || '确认',
        cancelText: config.cancelText || '取消',
        variant: config.variant || 'danger',
      });
    });
  }, []);

  const isDanger = state.variant === 'danger';
  const isWarning = state.variant === 'warning';

  return (
    <ConfirmContext.Provider value={confirm}>
      {children}
      <AlertDialog.Root
        open={state.open}
        onOpenChange={(nextOpen) => {
          if (!nextOpen) settle(false);
        }}
      >
        <AlertDialog.Portal>
          <AlertDialog.Overlay className="confirm-overlay-anim fixed inset-0 z-[90] bg-[#0a1c34]/50 backdrop-blur-[2px]" />
          <AlertDialog.Content className="confirm-content-anim fixed left-1/2 top-1/2 z-[95] w-[min(490px,92vw)] max-h-[90vh] overflow-y-auto -translate-x-1/2 -translate-y-1/2 rounded-[12px] border border-[#cbd7e2] bg-white p-5 text-[#132a3e] shadow-ui-modal outline-none space-y-3">
            <div className="flex items-center gap-3">
              <div
                className={cn(
                  'w-9 h-9 rounded-lg flex items-center justify-center shrink-0',
                  isDanger
                    ? 'bg-[#feeceb] text-[#dc2626]'
                    : isWarning
                      ? 'bg-[#fff4d8] text-[#b45309]'
                      : 'bg-[#e6f7f5] text-[#0f766e]',
                )}
              >
                {isDanger ? (
                  <Trash2 className="h-4 w-4" />
                ) : isWarning ? (
                  <AlertTriangle className="h-4 w-4" />
                ) : (
                  <HelpCircle className="h-4 w-4" />
                )}
              </div>
              <AlertDialog.Title className="m-0 text-[15px] font-semibold text-[#132a3e] leading-snug min-w-0 flex-1">
                {state.title}
              </AlertDialog.Title>
            </div>

            {state.targetText ? (
              <div className="px-3 py-2 max-h-40 overflow-y-auto rounded-[7px] bg-[#f4f8fa] border border-[#dce6ee] text-xs font-mono text-[#1c3a50] break-all whitespace-pre-wrap leading-relaxed">
                {state.targetText}
              </div>
            ) : null}

            {state.warningNotice ? (
              <div className="rounded-[7px] border border-[#f5d08a] bg-[#fffbeb] px-3 py-2 text-xs text-[#92400e] flex items-start gap-2 leading-relaxed whitespace-pre-wrap">
                <AlertTriangle className="h-3.5 w-3.5 shrink-0 mt-0.5 text-[#d97706]" />
                <span className="min-w-0 flex-1">{state.warningNotice}</span>
              </div>
            ) : null}

            {state.safetyNotice ? (
              <div className="rounded-[7px] border border-[#bce8e2] bg-[#eefaf8] px-3 py-2 text-xs text-[#0b5c55] flex items-start gap-2 leading-relaxed whitespace-pre-wrap">
                <ShieldCheck className="h-3.5 w-3.5 shrink-0 mt-0.5 text-[#006e68]" />
                <span className="min-w-0 flex-1">{state.safetyNotice}</span>
              </div>
            ) : null}

            {state.description ? (
              <AlertDialog.Description className="m-0 text-[13px] text-[#4f667a] leading-relaxed whitespace-pre-wrap">
                {state.description}
              </AlertDialog.Description>
            ) : (
              <AlertDialog.Description className="sr-only">
                {state.targetText || state.title || '请确认操作'}
              </AlertDialog.Description>
            )}

            <div className="pt-1 flex items-center justify-end gap-2">
              <AlertDialog.Cancel asChild>
                <Button variant="outline" size="sm" onClick={() => settle(false)}>
                  {state.cancelText}
                </Button>
              </AlertDialog.Cancel>
              <AlertDialog.Action asChild>
                <Button
                  variant={isDanger ? 'danger' : 'primary'}
                  size="sm"
                  className={
                    isWarning
                      ? 'bg-[#d97706] border-[#d97706] hover:bg-[#b45309] hover:border-[#b45309] text-white'
                      : undefined
                  }
                  onClick={() => settle(true)}
                >
                  {state.confirmText}
                </Button>
              </AlertDialog.Action>
            </div>
          </AlertDialog.Content>
        </AlertDialog.Portal>
      </AlertDialog.Root>
    </ConfirmContext.Provider>
  );
}

export function useConfirm() {
  const ctx = useContext(ConfirmContext);
  return useCallback(
    (opts) => {
      if (ctx) return ctx(opts);
      return Promise.resolve(false);
    },
    [ctx],
  );
}

export default ConfirmProvider;
