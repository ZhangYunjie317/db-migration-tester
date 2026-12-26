import React from 'react';
import { getBadgeVariant } from '../utils/uiHelpers';

export { getBadgeVariant };

export default function Badge({ text, children }) {
  const raw = text !== undefined && text !== null ? text : children;
  const s = raw == null ? '' : String(raw).trim();
  if (!s) return null;
  const variant = getBadgeVariant(s);
  return (
    <span className={`badge${variant ? ' ' + variant : ''}`}>
      {variant === 'running' ? (
        <span className="badge-dot" aria-hidden="true" />
      ) : null}
      {s}
    </span>
  );
}
