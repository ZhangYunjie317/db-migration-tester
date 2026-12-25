import React from 'react';
import { cn } from '../../lib/utils';

export function FormField({
  label,
  htmlFor,
  required = false,
  hint,
  error,
  className,
  children,
}) {
  return (
    <div className={cn('space-y-1.5', className)}>
      {label ? (
        <label
          htmlFor={htmlFor}
          className="m-0 flex items-center gap-1 text-xs font-medium text-[#3b556a]"
        >
          {required ? <span className="text-[#dc2626]">*</span> : null}
          <span>{label}</span>
        </label>
      ) : null}
      {children}
      {error ? (
        <p role="alert" className="m-0 text-xs text-[#dc2626] leading-snug">{error}</p>
      ) : hint ? (
        <p className="m-0 text-xs text-[#647b8f] leading-snug">{hint}</p>
      ) : null}
    </div>
  );
}

export default FormField;
