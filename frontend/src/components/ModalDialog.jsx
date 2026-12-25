import React, { useEffect, useRef, useState } from 'react';
import * as Dialog from '@radix-ui/react-dialog';
import { AlertCircle, X } from 'lucide-react';
import { cn } from '../lib/utils';
import { Button, ModalPortalContext } from './ui';

export default function ModalDialog({
  open,
  error,
  onClose,
  className = '',
  children,
}) {
  const bodyRef = useRef(null);
  const [portalEl, setPortalEl] = useState(null);

  useEffect(() => {
    if (open && bodyRef.current) {
      bodyRef.current.scrollTop = 0;
    }
  }, [open, error]);

  return (
    <Dialog.Root
      open={Boolean(open)}
      onOpenChange={(nextOpen) => {
        if (!nextOpen && onClose) onClose();
      }}
    >
      <Dialog.Portal>
        <Dialog.Overlay className="fixed inset-0 z-50 bg-[#0a1c34]/45 backdrop-blur-[2px]" />
        <Dialog.Content
          id="dialog"
          ref={setPortalEl}
          aria-describedby={undefined}
          className={cn(
            'fixed left-1/2 top-1/2 z-[55] -translate-x-1/2 -translate-y-1/2 flex flex-col w-[min(1160px,94vw)] max-h-[90vh] rounded-[12px] border border-[#cbd7e2] bg-white text-[#132a3e] shadow-ui-modal overflow-hidden outline-none',
            className,
          )}
        >
          <Dialog.Title className="sr-only">操作对话框</Dialog.Title>

          <div className="dialog-header flex-shrink-0 flex items-center justify-end px-3.5 py-2 bg-[#f6f9fb] border-b border-[#dde7ef]">
            <Button
              variant="ghost"
              size="icon"
              className="h-7 w-7 text-[#5b7184] hover:text-[#132a3e]"
              aria-label="关闭弹窗"
              onClick={onClose}
            >
              <X className="h-4 w-4" />
            </Button>
          </div>

          {error ? (
            <div
              id="modal-notice"
              role="alert"
              className="flex-shrink-0 mx-6 mt-3 px-3.5 py-2.5 rounded-[7px] border border-[#f5c2bf] bg-[#fef2f2] text-[#b91c1c] text-[13px] flex items-start gap-2 break-words"
            >
              <AlertCircle className="h-4 w-4 shrink-0 mt-0.5" />
              <span className="min-w-0 flex-1">{error}</span>
            </div>
          ) : (
            <div id="modal-notice" />
          )}

          <div
            id="dialog-body"
            ref={bodyRef}
            className="flex-1 min-h-0 overflow-auto px-6 py-5"
          >
            <ModalPortalContext.Provider value={portalEl}>
              {open ? children : null}
            </ModalPortalContext.Provider>
          </div>

          <div className="dialog-footer flex-shrink-0 flex items-center justify-end gap-2 px-6 py-3 bg-[#f6f9fb] border-t border-[#dde7ef]">
            <Button id="close-dialog" variant="outline" size="sm" onClick={onClose}>
              关闭
            </Button>
          </div>
        </Dialog.Content>
      </Dialog.Portal>
    </Dialog.Root>
  );
}
