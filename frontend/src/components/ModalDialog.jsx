import React, { createContext, useContext, useEffect, useMemo, useRef, useState } from 'react';
import * as Dialog from '@radix-ui/react-dialog';
import { AlertCircle, Maximize2, Minimize2, X } from 'lucide-react';
import { cn } from '../lib/utils';
import { Button, ModalPortalContext } from './ui';

export const ModalChromeContext = createContext(null);

export function useModalChrome() {
  return useContext(ModalChromeContext);
}

export default function ModalDialog({
  open,
  error,
  onClose,
  title = '',
  headerExtra = null,
  footer = null,
  customChrome = false,
  fullscreenable = true,
  className = '',
  bodyClassName = '',
  children,
}) {
  const bodyRef = useRef(null);
  const [portalEl, setPortalEl] = useState(null);
  const [fullscreen, setFullscreen] = useState(false);

  useEffect(() => {
    if (!open) {
      setFullscreen(false);
    } else if (bodyRef.current) {
      bodyRef.current.scrollTop = 0;
    }
  }, [open, error]);

  const chromeValue = useMemo(
    () => ({
      onClose,
      fullscreen,
      fullscreenable,
      toggleFullscreen: () => setFullscreen((prev) => !prev),
      error,
    }),
    [onClose, fullscreen, fullscreenable, error],
  );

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
            'fixed z-[55] flex flex-col border border-[#cbd7e2] bg-white text-[#132a3e] shadow-ui-modal overflow-hidden outline-none transition-[width,height,border-radius] duration-150',
            fullscreen
              ? 'inset-2 w-auto max-h-none rounded-[10px]'
              : 'left-1/2 top-1/2 -translate-x-1/2 -translate-y-1/2 w-[min(1180px,94vw)] max-h-[90vh] rounded-[12px]',
            customChrome && !fullscreen && 'h-[min(88vh,860px)]',
            className,
          )}
        >
          <Dialog.Title className="sr-only">
            {typeof title === 'string' && title ? title : '操作对话框'}
          </Dialog.Title>

          {!customChrome ? (
            <>
              <div className="dialog-header flex-shrink-0 flex items-center justify-between gap-3 px-4 py-2.5 bg-[#f6f9fb] border-b border-[#dde7ef]">
                <div className="flex items-center gap-2 min-w-0 flex-1">
                  {title ? (
                    <span className="text-[15px] font-semibold text-[#132a3e] truncate">
                      {title}
                    </span>
                  ) : null}
                </div>
                <div className="flex items-center gap-1 shrink-0">
                  {headerExtra}
                  {fullscreenable ? (
                    <Button
                      variant="ghost"
                      size="icon"
                      className="h-7 w-7 text-[#5b7184] hover:text-[#132a3e]"
                      aria-label={fullscreen ? '还原弹窗大小' : '全屏查看'}
                      title={fullscreen ? '还原大小' : '全屏查看'}
                      onClick={() => setFullscreen((prev) => !prev)}
                    >
                      {fullscreen ? (
                        <Minimize2 className="h-3.5 w-3.5" />
                      ) : (
                        <Maximize2 className="h-3.5 w-3.5" />
                      )}
                    </Button>
                  ) : null}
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
                className={cn('flex-1 min-h-0 overflow-auto px-6 py-5', bodyClassName)}
              >
                <ModalPortalContext.Provider value={portalEl}>
                  <ModalChromeContext.Provider value={chromeValue}>
                    {open ? children : null}
                  </ModalChromeContext.Provider>
                </ModalPortalContext.Provider>
              </div>

              <div className="dialog-footer flex-shrink-0 flex items-center justify-end gap-2 px-6 py-3 bg-[#f6f9fb] border-t border-[#dde7ef]">
                {footer || (
                  <Button id="close-dialog" variant="outline" size="sm" onClick={onClose}>
                    关闭
                  </Button>
                )}
              </div>
            </>
          ) : (
            <ModalPortalContext.Provider value={portalEl}>
              <ModalChromeContext.Provider value={chromeValue}>
                {open ? children : null}
              </ModalChromeContext.Provider>
            </ModalPortalContext.Provider>
          )}
        </Dialog.Content>
      </Dialog.Portal>
    </Dialog.Root>
  );
}
