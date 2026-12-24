import React, { useEffect, useRef } from 'react';

export default function ModalDialog({ open, error, onClose, className = '', children }) {
  const dialogRef = useRef(null);

  useEffect(() => {
    const el = dialogRef.current;
    if (!el) return;
    if (open) {
      if (!el.open) {
        el.showModal();
      }
      el.scrollTop = 0;
    } else if (el.open) {
      el.close();
    }
  }, [open]);

  useEffect(() => {
    const el = dialogRef.current;
    if (open && error && el) {
      el.scrollTop = 0;
    }
  }, [open, error]);

  return (
    <dialog
      id="dialog"
      ref={dialogRef}
      className={className}
      onCancel={(e) => {
        e.preventDefault();
        onClose();
      }}
    >
      <div id="modal-notice">{error || ''}</div>
      <div id="dialog-body">{open ? children : null}</div>
      <button id="close-dialog" type="button" className="quiet" onClick={onClose}>
        关闭
      </button>
    </dialog>
  );
}
