import React, { useCallback, useMemo, useState } from 'react';
import { Icon, type IconName } from '../icons/Icon';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

export interface TreeNode {
  id: string;
  label: React.ReactNode;
  icon?: IconName;
  /** 展开后显示的图标（例如文件夹打开）。 */
  expandedIcon?: IconName;
  /** 右侧次要信息，悬停时让位给 actions。 */
  meta?: React.ReactNode;
  children?: TreeNode[];
  disabled?: boolean;
  actions?: React.ReactNode;
  /** 点击整行时是否切换展开，默认 true。 */
  expandOnClick?: boolean;
}

export interface TreeProps {
  nodes: TreeNode[];
  /** 受控展开集合。 */
  expandedIds?: Iterable<string>;
  defaultExpandedIds?: Iterable<string>;
  onExpandedChange?: (ids: string[]) => void;
  selectedId?: string | null;
  onSelect?: (node: TreeNode) => void;
  onDoubleClick?: (node: TreeNode) => void;
  indent?: number;
  ariaLabel?: string;
  className?: string;
  renderLabel?: (node: TreeNode, depth: number) => React.ReactNode;
  emptyText?: string;
}

interface FlatRow {
  node: TreeNode;
  depth: number;
}

function flatten(nodes: TreeNode[], expanded: Set<string>, depth: number, out: FlatRow[]) {
  for (const node of nodes) {
    out.push({ node, depth });
    if (node.children?.length && expanded.has(node.id)) flatten(node.children, expanded, depth + 1, out);
  }
}

const toSet = (ids: Iterable<string> | undefined) => new Set<string>(ids ?? []);

/** 28px 行高、16px 缩进的树。展开状态可受控。 */
export const Tree: React.FC<TreeProps> = ({
  nodes,
  expandedIds,
  defaultExpandedIds,
  onExpandedChange,
  selectedId,
  onSelect,
  onDoubleClick,
  indent = 16,
  ariaLabel,
  className,
  renderLabel,
  emptyText = 'No items',
}) => {
  const controlled = expandedIds !== undefined;
  const [internal, setInternal] = useState<Set<string>>(() => toSet(defaultExpandedIds));
  const expanded = controlled ? toSet(expandedIds) : internal;

  const toggle = useCallback(
    (id: string) => {
      const next = new Set(expanded);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      if (!controlled) setInternal(next);
      onExpandedChange?.([...next]);
    },
    [controlled, expanded, onExpandedChange],
  );

  const rows = useMemo(() => {
    const out: FlatRow[] = [];
    flatten(nodes, expanded, 0, out);
    return out;
  }, [nodes, expanded]);

  const onRowKeyDown = (e: React.KeyboardEvent<HTMLDivElement>, row: FlatRow, index: number) => {
    const { node } = row;
    const hasChildren = Boolean(node.children?.length);
    if (e.key === 'ArrowRight' && hasChildren && !expanded.has(node.id)) {
      e.preventDefault();
      toggle(node.id);
    } else if (e.key === 'ArrowLeft' && hasChildren && expanded.has(node.id)) {
      e.preventDefault();
      toggle(node.id);
    } else if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
      e.preventDefault();
      const next = e.key === 'ArrowDown' ? index + 1 : index - 1;
      const el = e.currentTarget.parentElement?.querySelectorAll<HTMLElement>('[role="treeitem"]')[next];
      el?.focus();
    } else if (e.key === 'Enter' || e.key === ' ') {
      e.preventDefault();
      onSelect?.(node);
      if (hasChildren && node.expandOnClick !== false) toggle(node.id);
    }
  };

  if (rows.length === 0) {
    return (
      <div className={cx('db-tree', className)} style={{ padding: '8px', color: 'var(--db-text-subtle)' }}>
        {emptyText}
      </div>
    );
  }

  return (
    <div role="tree" aria-label={ariaLabel} className={cx('db-tree', className)}>
      {rows.map((row, index) => {
        const { node, depth } = row;
        const hasChildren = Boolean(node.children?.length);
        const isExpanded = expanded.has(node.id);
        const iconName = isExpanded && node.expandedIcon ? node.expandedIcon : node.icon;
        return (
          <div
            key={node.id}
            role="treeitem"
            aria-level={depth + 1}
            aria-expanded={hasChildren ? isExpanded : undefined}
            aria-selected={selectedId === node.id}
            aria-disabled={node.disabled ? true : undefined}
            tabIndex={selectedId === node.id || (selectedId == null && index === 0) ? 0 : -1}
            className={cx(
              'db-tree__row',
              selectedId === node.id && 'db-tree__row--selected',
              node.disabled && 'db-tree__row--disabled',
            )}
            style={{ paddingLeft: 8 + depth * indent }}
            onClick={() => {
              if (node.disabled) return;
              onSelect?.(node);
              if (hasChildren && node.expandOnClick !== false) toggle(node.id);
            }}
            onDoubleClick={() => !node.disabled && onDoubleClick?.(node)}
            onKeyDown={(e) => onRowKeyDown(e, row, index)}
          >
            <span
              className={cx('db-tree__toggle', !hasChildren && 'db-tree__toggle--leaf')}
              onClick={(e) => {
                if (!hasChildren) return;
                e.stopPropagation();
                toggle(node.id);
              }}
            >
              {hasChildren ? <Icon name={isExpanded ? 'chevron-down' : 'chevron-right'} size={14} /> : null}
            </span>
            {iconName ? (
              <span className="db-tree__icon">
                <Icon name={iconName} />
              </span>
            ) : null}
            <span className="db-tree__label">{renderLabel ? renderLabel(node, depth) : node.label}</span>
            {node.meta ? <span className="db-tree__meta">{node.meta}</span> : null}
            {node.actions ? (
              <span className="db-tree__actions" onClick={(e) => e.stopPropagation()}>
                {node.actions}
              </span>
            ) : null}
          </div>
        );
      })}
    </div>
  );
};
