export interface SpinnerProps {
  size?: number;
  label?: string;
  className?: string;
}

export function Spinner({ size = 16, label = '加载中', className }: SpinnerProps) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" role="status" aria-label={label}
      className={className ? 'uqp-spinner ' + className : 'uqp-spinner'} fill="none"
      stroke="currentColor" strokeWidth="2.25" strokeLinecap="round">
      <circle cx="12" cy="12" r="9" opacity=".2" />
      <path d="M12 3a9 9 0 0 1 9 9" />
    </svg>
  );
}
