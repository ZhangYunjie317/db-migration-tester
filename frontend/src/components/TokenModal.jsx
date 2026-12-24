import React, { useEffect, useRef, useState } from 'react';

export default function TokenModal({ open, message, initialToken = '', onSubmit, onCancel }) {
  const [value, setValue] = useState(initialToken);
  const dialogRef = useRef(null);

  useEffect(() => {
    setValue(initialToken);
  }, [initialToken, open]);

  useEffect(() => {
    const el = dialogRef.current;
    if (!el) return;
    if (open) {
      if (!el.open) el.showModal();
    } else if (el.open) {
      el.close();
    }
  }, [open]);

  const handleSubmit = (e) => {
    e.preventDefault();
    if (!value.trim()) return;
    onSubmit(value.trim());
  };

  return (
    <dialog
      ref={dialogRef}
      className="token-modal"
      onCancel={(e) => {
        e.preventDefault();
        if (onCancel) onCancel();
      }}
    >
      <h2>访问认证</h2>
      <p className="subtle">
        {message || '服务端已启用共享访问模式（--shared），请输入访问令牌后继续。'}
      </p>
      <form onSubmit={handleSubmit}>
        <label htmlFor="shared-token-input">访问令牌（X-App-Token）</label>
        <input
          id="shared-token-input"
          type="password"
          autoComplete="off"
          placeholder="请输入服务端控制台输出的访问令牌"
          value={value}
          onChange={(e) => setValue(e.target.value)}
        />
        <div className="toolbar">
          {onCancel ? (
            <button type="button" className="quiet" onClick={onCancel}>
              取消
            </button>
          ) : null}
          <button type="submit" className="primary" disabled={!value.trim()}>
            确认并连接
          </button>
        </div>
      </form>
    </dialog>
  );
}
