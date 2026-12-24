import React from 'react';

export function getBadgeVariant(status) {
  const s = status == null ? '' : String(status);
  if (/失败|单边/.test(s)) return 'fail';
  if (/差异|待|部分/.test(s)) return 'warning';
  if (/完成|就绪|执行通过|测试通过|响应一致/.test(s)) return 'pass';
  return '';
}

export default function Badge({ text }) {
  const s = text == null ? '' : String(text);
  const variant = getBadgeVariant(s);
  return <span className={`badge${variant ? ' ' + variant : ''}`}>{s}</span>;
}
