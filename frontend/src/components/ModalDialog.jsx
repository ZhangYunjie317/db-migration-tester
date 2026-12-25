import React, { useEffect, useRef } from 'react';

export default function ModalDialog({
  open,
  error,
  onClose,
  className = '',
  children,
}) {
  const dialogRef = useRef(null);
  const bodyRef = useRef(null);
  const mouseDownInsideRef = useRef(false);

  useEffect(() => {
    const el = dialogRef.current;
    if (!el) return;
    if (open) {
      if (!el.open) {
        el.showModal();
      }
      if (bodyRef.current) {
        bodyRef.current.scrollTop = 0;
      }
      el.focus({ preventScroll: true });
    } else if (el.open) {
      el.close();
    }
  }, [open]);

  useEffect(() => {
    if (open && error && bodyRef.current) {
      bodyRef.current.scrollTop = 0;
    }
  }, [open, error]);

  const isOutsideDialog = (e) => {
    const el = dialogRef.current;
    if (!el || e.target !== el) return false;
    const rect = el.getBoundingClientRect();
    return (
      e.clientX < rect.left ||
      e.clientX > rect.right ||
      e.clientY < rect.top ||
      e.clientY > rect.bottom
    );
  };

  return (
    <dialog
      id="dialog"
      ref={dialogRef}
      tabIndex={-1}
      className={className}
      onCancel={(e) => {
        e.preventDefault();
        onClose();
      }}
      onMouseDown={(e) => {
        mouseDownInsideRef.current = !isOutsideDialog(e);
      }}
      onClick={(e) => {
        const wasInside = mouseDownInsideRef.current;
        mouseDownInsideRef.current = false;
        if (!wasInside && isOutsideDialog(e)) {
          onClose();
        }
      }}
    >
      <div className="dialog-header">
        <button
          type="button"
          className="quiet dialog-close-x"
          aria-label="关闭弹窗"
          onClick={onClose}
        >
          ×
        </button>
      </div>
      <div id="modal-notice">{error || ''}</div>
      <div id="dialog-body" ref={bodyRef}>
        {open ? children : null}
      </div>
      <div className="dialog-footer">
        <button
          id="close-dialog"
          type="button"
          className="quiet"
          onClick={onClose}
        >
          关闭
        </button>
      </div>
    </dialog>
  );
}
