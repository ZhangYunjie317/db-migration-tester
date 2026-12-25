import React from 'react';
import * as RadixCheckbox from '@radix-ui/react-checkbox';
import { Check, Minus } from 'lucide-react';
import { cn } from '../../lib/utils';

export function Checkbox({
  id,
  checked = false,
  onCheckedChange,
  label,
  description,
  disabled = false,
  className,
  'aria-label': ariaLabel,
}) {
  const control = (
    <RadixCheckbox.Root
      id={id}
      checked={checked}
      disabled={disabled}
      aria-label={ariaLabel}
      onCheckedChange={(val) => {
        if (onCheckedChange) onCheckedChange(val === true);
      }}
      className={cn(
        'ui-btn peer h-4 w-4 shrink-0 rounded-[4px] border border-[#8ea7bc] bg-white shadow-ui-xs flex items-center justify-center p-0 cursor-pointer transition-all duration-150 hover:border-[#006e68] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#006e68]/30 focus-visible:ring-offset-1 data-[state=checked]:bg-[#006e68] data-[state=checked]:border-[#006e68] data-[state=checked]:text-white data-[state=indeterminate]:bg-[#006e68] data-[state=indeterminate]:border-[#006e68] data-[state=indeterminate]:text-white disabled:opacity-50 disabled:cursor-not-allowed',
        !label && !description && className,
      )}
    >
      <RadixCheckbox.Indicator className="flex items-center justify-center text-current">
        {checked === 'indeterminate' ? (
          <Minus className="h-3 w-3 stroke-[3]" />
        ) : (
          <Check className="h-3 w-3 stroke-[3]" />
        )}
      </RadixCheckbox.Indicator>
    </RadixCheckbox.Root>
  );

  if (!label && !description) {
    return control;
  }

  return (
    <label
      htmlFor={id}
      className={cn(
        'inline-flex items-start gap-2.5 m-0 cursor-pointer select-none text-[13px] text-[#132a3e]',
        disabled && 'opacity-55 cursor-not-allowed',
        className,
      )}
    >
      <span className="mt-0.5 flex items-center">{control}</span>
      <span className="min-w-0">
        {label ? (
          <span className="block font-medium leading-snug text-[#132a3e]">
            {label}
          </span>
        ) : null}
        {description ? (
          <span className="block text-xs text-[#5b7184] mt-0.5 leading-snug">
            {description}
          </span>
        ) : null}
      </span>
    </label>
  );
}

export default Checkbox;
