import React from 'react';
import { getBadgeVariant } from '../utils/uiHelpers';

export { getBadgeVariant };

export default function Badge({ text }) {
  const s = text == null ? '' : String(text);
  const variant = getBadgeVariant(s);
  return <span className={`badge${variant ? ' ' + variant : ''}`}>{s}</span>;
}
