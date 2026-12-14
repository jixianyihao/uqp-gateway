import React from 'react';
import { ICONS, type IconDef, type IconName } from './paths';

export type { IconName };

export interface IconProps extends Omit<React.SVGProps<SVGSVGElement>, 'name'> {
  name: IconName;
  /** 图标边长（px），默认 16。 */
  size?: number;
  /** 描边宽度，默认 1.3。 */
  strokeWidth?: number;
}

/** 线性图标。颜色跟随 currentColor。 */
export const Icon: React.FC<IconProps> = ({ name, size = 16, strokeWidth, className, style, ...rest }) => {
  const parts: IconDef = ICONS[name];
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 16 16"
      fill="none"
      aria-hidden="true"
      focusable="false"
      className={className ? `db-icon ${className}` : 'db-icon'}
      style={{ flex: 'none', ...style }}
      {...rest}
    >
      {parts.map((part, i) => {
        if (typeof part === 'string') {
          return (
            <path
              key={i}
              d={part}
              stroke="currentColor"
              strokeWidth={strokeWidth ?? 1.3}
              strokeLinecap="round"
              strokeLinejoin="round"
            />
          );
        }
        if (part.fill) return <path key={i} d={part.d} fill="currentColor" fillRule={part.fillRule} clipRule={part.fillRule} />;
        return (
          <path
            key={i}
            d={part.d}
            stroke="currentColor"
            strokeWidth={part.sw ?? strokeWidth ?? 1.3}
            strokeLinecap="round"
            strokeLinejoin="round"
          />
        );
      })}
    </svg>
  );
};

export default Icon;
