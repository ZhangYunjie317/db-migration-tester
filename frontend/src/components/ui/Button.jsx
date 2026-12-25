import React from 'react';
import { Loader2 } from 'lucide-react';
import { cn } from '../../lib/utils';

const VARIANT_CLASSES = {
  primary:
    'bg-[#006e68] text-white border border-[#006e68] shadow-[0_1px_2px_rgba(0,110,104,0.22)] hover:bg-[#005c57] hover:border-[#005c57]',
  outline:
    'bg-white text-[#1c3a50] border border-[#bfd0dd] shadow-ui-xs hover:bg-[#f2f7fa] hover:border-[#93aec3] hover:text-[#10283b]',
  quiet:
    'bg-white text-[#1c3a50] border border-[#bfd0dd] shadow-ui-xs hover:bg-[#f2f7fa] hover:border-[#93aec3] hover:text-[#10283b]',
  ghost:
    'bg-transparent text-[#345066] border border-transparent hover:bg-[#ebf1f6] hover:text-[#132a3e]',
  danger:
    'bg-[#dc2626] text-white border border-[#dc2626] shadow-ui-xs hover:bg-[#b91c1c] hover:border-[#b91c1c]',
  'danger-outline':
    'bg-white text-[#dc2626] border border-[#f2c2c2] shadow-ui-xs hover:bg-[#fef2f2] hover:border-[#dc2626]',
};

const SIZE_CLASSES = {
  xs: 'h-7 px-2.5 text-xs rounded-[6px] gap-1',
  sm: 'h-8 px-3 text-xs rounded-[6px] gap-1.5',
  md: 'h-9 px-3.5 text-[13px] rounded-[6px] gap-1.5',
  icon: 'h-8 w-8 p-0 rounded-[6px]',
};

export const Button = React.forwardRef(function Button(
  {
    variant = 'outline',
    size = 'md',
    loading = false,
    disabled = false,
    type = 'button',
    className,
    children,
    ...rest
  },
  ref,
) {
  const isBusy = loading || rest['aria-busy'] === 'true' || rest['aria-busy'] === true;

  return (
    <button
      ref={ref}
      type={type}
      disabled={disabled || loading}
      aria-busy={isBusy ? 'true' : undefined}
      className={cn(
        'ui-btn inline-flex items-center justify-center font-medium leading-none whitespace-nowrap select-none cursor-pointer transition-all duration-150 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#006e68]/30 focus-visible:ring-offset-1 disabled:opacity-55 disabled:cursor-not-allowed',
        isBusy && 'disabled:cursor-wait',
        VARIANT_CLASSES[variant] || VARIANT_CLASSES.outline,
        SIZE_CLASSES[size] || SIZE_CLASSES.md,
        className,
      )}
      {...rest}
    >
      {isBusy ? <Loader2 className="h-3.5 w-3.5 animate-spin shrink-0" /> : null}
      {children}
    </button>
  );
});

export default Button;
