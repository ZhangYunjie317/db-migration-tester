import React, { createContext, useContext, useEffect, useMemo, useRef, useState } from 'react';
import * as Dialog from '@radix-ui/react-dialog';
import { AlertCircle, Maximize2, Minimize2, X } from 'lucide-react';
import { cn } from '../lib/utils';
import { Button, ModalPortalContext } from './ui';

export const ModalChromeContext = createContext(null);

export function useModalChrome() {
  return useContext(ModalChromeContext);
}

const SIZE_CLASSES = {
  sm: 'w-[min(480px,92vw)]',
  md: 'w-[min(560px,94vw)]',
  lg: 'w-[min(860px,94vw)]',
  xl: 'w-[min(1180px,94vw)]',
};

export default function ModalDialog({
  open,
  error,
  onClearError = null,
  onClose,
  title = '',
  titleIcon = null,
  ariaTitle = '',
  size = 'xl',
  headerExtra = null,
  footer = null,
  customChrome = false,
  drawer = false,
  fullscreenable = true,
  closable = true,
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
  }, [open]);

  const toggleFullscreen = React.useCallback(
    () => setFullscreen((prev) => !prev),
    [],
  );

  const chromeValue = useMemo(
    () => ({
      title,
      onClose: () => {
        if (closable && onClose) onClose();
      },
      fullscreen,
      fullscreenable,
      closable,
      toggleFullscreen,
      onToggleFullscreen: toggleFullscreen,
      error,
      clearError: onClearError,
    }),
    [title, onClose, fullscreen, fullscreenable, closable, toggleFullscreen, error, onClearError],
  );

  const widthClass = SIZE_CLASSES[size] || SIZE_CLASSES.xl;
  const resolvedAriaTitle =
    ariaTitle || (typeof title === 'string' && title ? title : '操作对话框');

  return (
    <Dialog.Root
      open={Boolean(open)}
      onOpenChange={(nextOpen) => {
        if (!nextOpen && closable && onClose) onClose();
      }}
    >
      <Dialog.Portal>
        <Dialog.Overlay className="fixed inset-0 z-50 bg-[#0a1c34]/45 backdrop-blur-[2px]" />
        <Dialog.Content
          id="dialog"
          ref={setPortalEl}
          aria-describedby={undefined}
          onInteractOutside={(e) => {
            if (!closable || e.target?.closest?.('.notice-toast-viewport')) {
              e.preventDefault();
            }
          }}
          onPointerDownOutside={(e) => {
            if (!closable || e.target?.closest?.('.notice-toast-viewport')) {
              e.preventDefault();
            }
          }}
          onEscapeKeyDown={closable ? undefined : (e) => e.preventDefault()}
          className={cn(
            'fixed z-[55] flex flex-col border border-[#cbd7e2] bg-white text-[#132a3e] shadow-ui-modal overflow-visible outline-none transition-[width,height,border-radius] duration-150',
            fullscreen
              ? cn(
                  className,
                  'inset-2 left-2 top-2 translate-x-0 translate-y-0 w-auto max-w-none max-h-none h-auto rounded-[10px]',
                )
              : cn(
                  'left-1/2 top-1/2 -translate-x-1/2 -translate-y-1/2 max-h-[90vh] rounded-[12px]',
                  drawer ? 'inset-y-0 left-auto right-0 translate-x-0 translate-y-0 max-h-none rounded-none w-[min(960px,92vw)]' : widthClass,
                  customChrome && !drawer && 'h-[min(88vh,860px)]',
                  className,
                ),
          )}
        >
          <div className="flex flex-col flex-1 min-h-0 overflow-hidden rounded-[inherit]">
            {customChrome || !title ? (
              <Dialog.Title className="sr-only">{resolvedAriaTitle}</Dialog.Title>
            ) : null}

            {!customChrome ? (
              <>
                <div className="dialog-header flex-shrink-0 flex items-center justify-between gap-3 px-5 py-3 bg-[#f6f9fb] border-b border-[#dde7ef]">
                  <div className="flex items-center gap-2 min-w-0 flex-1">
                    {titleIcon ? (
                      <span className="shrink-0 flex items-center">{titleIcon}</span>
                    ) : null}
                    {title ? (
                      <Dialog.Title className="m-0 text-[15px] font-semibold text-[#132a3e] truncate">
                        {title}
                      </Dialog.Title>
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
                      disabled={!closable}
                      className="h-7 w-7 text-[#5b7184] hover:text-[#132a3e]"
                      aria-label="关闭弹窗"
                      onClick={() => {
                        if (closable && onClose) onClose();
                      }}
                    >
                      <X className="h-4 w-4" />
                    </Button>
                  </div>
                </div>

                {error ? (
                  <div
                    id="modal-notice"
                    role="alert"
                    className="flex-shrink-0 mx-5 mt-3.5 px-3.5 py-2.5 rounded-[7px] border border-[#f5c2bf] bg-[#fef2f2] text-[#b91c1c] text-[13px] flex items-start gap-2 break-words"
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
                  className={cn('flex-1 min-h-0 overflow-auto px-5 py-4', bodyClassName)}
                >
                  <ModalPortalContext.Provider value={portalEl}>
                    <ModalChromeContext.Provider value={chromeValue}>
                      {open ? children : null}
                    </ModalChromeContext.Provider>
                  </ModalPortalContext.Provider>
                </div>

                {footer !== false ? (
                  <div className="dialog-footer flex-shrink-0 flex items-center justify-end gap-2 px-5 py-3 bg-[#f6f9fb] border-t border-[#dde7ef]">
                    {footer || (
                      <Button
                        id="close-dialog"
                        variant="outline"
                        size="sm"
                        disabled={!closable}
                        onClick={() => {
                          if (closable && onClose) onClose();
                        }}
                      >
                        关闭
                      </Button>
                    )}
                  </div>
                ) : null}
              </>
            ) : (
              <ModalPortalContext.Provider value={portalEl}>
                <ModalChromeContext.Provider value={chromeValue}>
                  {open ? children : null}
                </ModalChromeContext.Provider>
              </ModalPortalContext.Provider>
            )}
          </div>
        </Dialog.Content>
      </Dialog.Portal>
    </Dialog.Root>
  );
}
