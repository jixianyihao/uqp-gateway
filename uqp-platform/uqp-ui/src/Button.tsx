import { forwardRef, type ButtonHTMLAttributes } from 'react';
import { Spinner } from './Spinner';

export interface ButtonProps extends ButtonHTMLAttributes<HTMLButtonElement> {
  loading?: boolean;
}

/** Native button behavior is shared. Each application owns its visual variants and icons. */
export const Button = forwardRef<HTMLButtonElement, ButtonProps>(function Button(
  { type = 'button', loading = false, disabled, children, ...rest }, ref,
) {
  return (
    <button {...rest} ref={ref} type={type} disabled={disabled || loading}
      aria-busy={loading || rest['aria-busy']}>
      {loading && <Spinner size={16} />}
      {children}
    </button>
  );
});
