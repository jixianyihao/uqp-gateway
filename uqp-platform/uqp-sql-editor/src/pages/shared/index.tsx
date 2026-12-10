/**
 * 列表页共用骨架组件。
 *
 * 这里的每个组件都对应 Databricks 列表页上反复出现的一块结构（标题区、标签页、大搜索框、
 * 过滤片、左侧筛选面板、分区标题行、表格、空态、横幅、卡片网格、分页）。
 * 尺寸与字号来自对原版页面的实测，样式在 `src/styles/pages-shared.css`。
 *
 * 页面自己负责数据与状态；这里只提供结构，不持有任何业务状态。
 */

import React, { useState } from 'react';
import { Checkbox, Dropdown, IconButton, Menu, MenuItem, Select, Tag, type TagTone } from '../../components';
import { Icon, type IconName } from '../../icons/Icon';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

/* ------------------------------------------------------------------ 页面骨架 */

/** 页面容器：左右 32px 内边距（实测值），纵向弹性布局。 */
export interface ListPageProps {
  children: React.ReactNode;
  /** 去掉左右内边距，用于全宽页面。 */
  flush?: boolean;
  className?: string;
}

export const ListPage: React.FC<ListPageProps> = ({ children, flush, className }) => (
  <div className={cx('db-lp', flush && 'db-lp--flush', className)}>{children}</div>
);

export interface PageTitleProps {
  title: React.ReactNode;
  /** 标题右侧的徽标（Beta / Preview 等）。 */
  badge?: React.ReactNode;
  subtitle?: React.ReactNode;
  /** 标题行右侧的操作区。 */
  actions?: React.ReactNode;
}

export const PageTitle: React.FC<PageTitleProps> = ({ title, badge, subtitle, actions }) => (
  <header className="db-lp__header">
    <div className="db-lp__titlerow">
      <div className="db-lp__heading">
        <h2 className="db-lp__title">
          {title}
          {badge}
        </h2>
        {subtitle ? <div className="db-lp__subtitle">{subtitle}</div> : null}
      </div>
      {actions ? <div className="db-lp__actions">{actions}</div> : null}
    </div>
  </header>
);

/* ------------------------------------------------------------------ 标签页 */

export interface LpTab {
  id: string;
  label: React.ReactNode;
  badge?: React.ReactNode;
  disabled?: boolean;
}

export interface LpTabsProps {
  tabs: LpTab[];
  value: string;
  onChange: (id: string) => void;
  ariaLabel?: string;
}

export const LpTabs: React.FC<LpTabsProps> = ({ tabs, value, onChange, ariaLabel }) => (
  <div role="tablist" aria-label={ariaLabel} className="db-lp__tabs">
    {tabs.map((tab) => (
      <button
        key={tab.id}
        type="button"
        role="tab"
        aria-selected={tab.id === value}
        disabled={tab.disabled}
        className={cx('db-lp__tab', tab.id === value && 'db-lp__tab--active')}
        onClick={() => onChange(tab.id)}
      >
        {tab.label}
        {tab.badge !== undefined && tab.badge !== null ? <span className="db-badge">{tab.badge}</span> : null}
      </button>
    ))}
  </div>
);

/* ------------------------------------------------------------------ 搜索与工具行 */

export interface LpSearchProps {
  value: string;
  onChange: (value: string) => void;
  placeholder?: string;
  ariaLabel?: string;
  /** 32px 的普通输入框（Serving / Runs 这类工具行），默认是 48px 的大搜索框。 */
  compact?: boolean;
  className?: string;
}

export const LpSearch: React.FC<LpSearchProps> = ({ value, onChange, placeholder, ariaLabel, compact, className }) => (
  <div className={cx('db-lp__search', compact && 'db-lp__search--compact', className)}>
    <Icon name="search" />
    <input
      value={value}
      placeholder={placeholder}
      aria-label={ariaLabel ?? placeholder}
      onChange={(event) => onChange(event.target.value)}
    />
    {value ? (
      <button type="button" className="db-lp__iconbtn" aria-label="Clear search" onClick={() => onChange('')}>
        <Icon name="close" size={14} />
      </button>
    ) : null}
  </div>
);

/** 工具行 / 过滤片行。 */
export const LpToolbar: React.FC<{ children: React.ReactNode; className?: string }> = ({ children, className }) => (
  <div className={cx('db-lp__chips', className)}>{children}</div>
);

export const LpSpacer: React.FC = () => <span className="spacer" />;

/* ------------------------------------------------------------------ 过滤片 */

export interface ChipProps {
  label: React.ReactNode;
  active?: boolean;
  onClick?: () => void;
  icon?: IconName;
  ariaLabel?: string;
  disabled?: boolean;
  count?: number;
}

export const Chip: React.FC<ChipProps> = ({ label, active, onClick, icon, ariaLabel, disabled, count }) => (
  <button
    type="button"
    className={cx('db-chip', active && 'db-chip--active')}
    aria-pressed={active ? true : undefined}
    aria-label={ariaLabel}
    disabled={disabled}
    onClick={onClick}
  >
    {icon ? <Icon name={icon} /> : null}
    <span>{label}</span>
    {count !== undefined ? <span className="db-lp__chipcount">{count}</span> : null}
  </button>
);

export interface ChipMenuProps {
  label: React.ReactNode;
  children: React.ReactNode;
  active?: boolean;
  ariaLabel?: string;
  align?: 'start' | 'end';
  /** 弹出层角色：过滤片默认 `listbox`（与原版一致），列定制这类菜单传 `menu`。 */
  popupRole?: 'menu' | 'listbox';
  /** 多选过滤片：给 listbox 补 `aria-multiselectable`。 */
  multiselectable?: boolean;
}

export const ChipMenu: React.FC<ChipMenuProps> = ({
  label,
  children,
  active,
  ariaLabel,
  align = 'start',
  popupRole = 'listbox',
  multiselectable,
}) => (
  <Dropdown
    align={align}
    popupRole={popupRole}
    trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
      <button
        type="button"
        className={cx('db-chip', 'db-chip--menu', active && 'db-chip--active')}
        aria-label={ariaLabel}
        aria-expanded={expanded}
        aria-haspopup={haspopup}
      >
        <span>{label}</span>
        <Icon name="chevron-down" />
      </button>
    )}
  >
    <Menu
      popupRole={popupRole}
      aria-multiselectable={popupRole === 'listbox' && multiselectable ? true : undefined}
    >
      {children}
    </Menu>
  </Dropdown>
);

/** 只有图标的胶囊按钮（原版的 `Show all filters`）。 */
export interface ChipIconButtonProps {
  icon: IconName;
  label: string;
  active?: boolean;
  onClick?: () => void;
}

export const ChipIconButton: React.FC<ChipIconButtonProps> = ({ icon, label, active, onClick }) => (
  <button
    type="button"
    className={cx('db-chip', 'db-chip--icon', active && 'db-chip--active')}
    aria-label={label}
    aria-pressed={active ? true : undefined}
    onClick={onClick}
  >
    <Icon name={icon} />
  </button>
);

/* ------------------------------------------------------------------ 右侧控件 */

export interface GhostMenuProps {
  label: React.ReactNode;
  children: React.ReactNode;
  icon?: IconName;
  ariaLabel?: string;
  align?: 'start' | 'end';
}

/** 排序 / 视图这类无边框下拉按钮（实测：32px 高、4px 圆角、无边框）。 */
export const GhostMenu: React.FC<GhostMenuProps> = ({ label, children, icon, ariaLabel, align = 'end' }) => (
  <Dropdown
    align={align}
    trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
      <button
        type="button"
        className="db-lp__ghost"
        aria-label={ariaLabel}
        aria-expanded={expanded}
        aria-haspopup={haspopup}
      >
        {icon ? <Icon name={icon} /> : null}
        <span>{label}</span>
        <Icon name="chevron-down" />
      </button>
    )}
  >
    <Menu>{children}</Menu>
  </Dropdown>
);

/** 文字链按钮（`Send feedback`）。 */
export const LinkButton: React.FC<{ children: React.ReactNode; onClick?: () => void; ariaLabel?: string }> = ({
  children,
  onClick,
  ariaLabel,
}) => (
  <button type="button" className="db-lp__linkbtn" aria-label={ariaLabel} onClick={onClick}>
    {children}
  </button>
);

/* ------------------------------------------------------------------ 左侧筛选面板 */

export const FilterPanel: React.FC<{ children: React.ReactNode; ariaLabel?: string }> = ({
  children,
  ariaLabel = 'Filters',
}) => (
  <aside className="db-lp__filters" aria-label={ariaLabel}>
    {children}
  </aside>
);

export interface FilterSectionProps {
  title: string;
  defaultOpen?: boolean;
  children: React.ReactNode;
}

export const FilterSection: React.FC<FilterSectionProps> = ({ title, defaultOpen = true, children }) => {
  const [open, setOpen] = useState(defaultOpen);
  return (
    <section className="db-lp__filtersection">
      <button
        type="button"
        className="db-lp__filtersection-title"
        aria-expanded={open}
        onClick={() => setOpen((value) => !value)}
      >
        <span>{title}</span>
        <Icon name={open ? 'chevron-down' : 'chevron-right'} />
      </button>
      {open ? <div className="db-lp__filtersection-body">{children}</div> : null}
    </section>
  );
};

export interface FilterOption {
  value: string;
  label: string;
  count?: number;
}

export const FilterCheckboxList: React.FC<{
  options: FilterOption[];
  selected: string[];
  onChange: (next: string[]) => void;
}> = ({ options, selected, onChange }) => (
  <div className="db-lp__filterlist">
    {options.map((option) => (
      <Checkbox
        key={option.value}
        checked={selected.includes(option.value)}
        label={option.count === undefined ? option.label : `${option.label} (${option.count})`}
        onChange={(checked) =>
          onChange(checked ? [...selected, option.value] : selected.filter((value) => value !== option.value))
        }
      />
    ))}
  </div>
);

/* ------------------------------------------------------------------ 主体与分区 */

export const LpBody: React.FC<{ children: React.ReactNode; className?: string }> = ({ children, className }) => (
  <div className={cx('db-lp__body', className)}>{children}</div>
);

export const LpMain: React.FC<{ children: React.ReactNode; flush?: boolean; className?: string }> = ({
  children,
  flush,
  className,
}) => <div className={cx('db-lp__main', flush && 'db-lp__main--flush', className)}>{children}</div>;

export const SectionRow: React.FC<{ children: React.ReactNode; className?: string }> = ({ children, className }) => (
  <div className={cx('db-lp__sectionrow', className)}>{children}</div>
);

export const SectionTitle: React.FC<{ children: React.ReactNode; count?: React.ReactNode }> = ({ children, count }) => (
  <h3 className="db-lp__sectiontitle">
    {children}
    {count !== undefined && count !== null ? <span className="db-lp__sectioncount">{count}</span> : null}
  </h3>
);

export const LpControls: React.FC<{ children: React.ReactNode }> = ({ children }) => (
  <div className="db-lp__controls">{children}</div>
);

export const LpSection: React.FC<{ children: React.ReactNode; className?: string }> = ({ children, className }) => (
  <section className={cx('db-lp__section', className)}>{children}</section>
);

export const LpSectionHead: React.FC<{ children: React.ReactNode }> = ({ children }) => (
  <div className="db-lp__section-head">{children}</div>
);

export const ViewAllButton: React.FC<{ children?: React.ReactNode; onClick?: () => void }> = ({
  children = 'View all',
  onClick,
}) => (
  <button type="button" className="db-lp__viewall" onClick={onClick}>
    {children}
  </button>
);

/* ------------------------------------------------------------------ 表格 */

export interface LpColumn<Row> {
  key: string;
  label: React.ReactNode;
  /** 固定列宽；不填则按 flex 平分剩余空间。 */
  width?: number | string;
  /** 按比例分配剩余空间（与原版列宽比例对齐时用）。 */
  grow?: number;
  align?: 'start' | 'end';
  /** 覆盖表头内容。 */
  header?: React.ReactNode;
  render: (row: Row) => React.ReactNode;
  sortable?: boolean;
}

export interface LpSort {
  key: string;
  direction: 'asc' | 'desc';
}

export interface LpTableProps<Row> {
  columns: Array<LpColumn<Row>>;
  rows: Row[];
  getRowKey: (row: Row) => string;
  onRowClick?: (row: Row) => void;
  /** 行内操作区（最后一列）。 */
  rowActions?: (row: Row) => React.ReactNode;
  /** 表头最后一列的内容（一般是 `Select columns`）。 */
  headerActions?: React.ReactNode;
  sort?: LpSort | null;
  onSortChange?: (next: LpSort | null) => void;
  ariaLabel?: string;
  /** 表头下方渲染的空态。 */
  empty?: React.ReactNode;
  className?: string;
}

/** 列表页表格：表头 sticky、37px 行高、单元格下边框、hover 底色。 */
export function LpTable<Row>({
  columns,
  rows,
  getRowKey,
  onRowClick,
  rowActions,
  headerActions,
  sort,
  onSortChange,
  ariaLabel,
  empty,
  className,
}: LpTableProps<Row>) {
  const hasActions = Boolean(rowActions) || Boolean(headerActions);

  const toggleSort = (key: string) => {
    if (!onSortChange) return;
    if (!sort || sort.key !== key) onSortChange({ key, direction: 'asc' });
    else if (sort.direction === 'asc') onSortChange({ key, direction: 'desc' });
    else onSortChange(null);
  };

  const cellStyle = (column: LpColumn<Row>): React.CSSProperties => {
    if (column.width !== undefined) return { width: column.width, flex: 'none' };
    if (column.grow !== undefined) return { flex: `${column.grow} 1 0`, minWidth: 0 };
    return { flex: '1 1 0', minWidth: 0 };
  };

  return (
    <div className={cx('db-lp__table', className)} role="table" aria-label={ariaLabel}>
      <div className="db-lp__row db-lp__row--header" role="row">
        {columns.map((column) => {
          const active = sort?.key === column.key;
          const ariaSort: React.AriaAttributes['aria-sort'] = !column.sortable
            ? undefined
            : !active
              ? 'none'
              : sort?.direction === 'asc'
                ? 'ascending'
                : 'descending';
          return (
            <div
              key={column.key}
              role="columnheader"
              aria-sort={ariaSort}
              className={cx('db-lp__cell', 'db-lp__cell--header', column.align === 'end' && 'db-lp__cell--num')}
              style={cellStyle(column)}
            >
              {column.sortable && onSortChange ? (
                <button type="button" className="db-lp__sortbtn" onClick={() => toggleSort(column.key)}>
                  <span className="db-lp__celltext">{column.header ?? column.label}</span>
                  <Icon name={active ? (sort?.direction === 'asc' ? 'sort-asc' : 'sort-desc') : 'arrow-up-down'} size={12} />
                </button>
              ) : (
                <span className="db-lp__celltext">{column.header ?? column.label}</span>
              )}
            </div>
          );
        })}
        {hasActions ? (
          <div role="columnheader" className="db-lp__cell db-lp__cell--header db-lp__cell--actions">
            {headerActions}
          </div>
        ) : null}
      </div>

      {rows.map((row) => (
        <div
          key={getRowKey(row)}
          role="row"
          className={cx('db-lp__row', onRowClick && 'db-lp__row--clickable')}
          tabIndex={onRowClick ? 0 : undefined}
          onClick={onRowClick ? () => onRowClick(row) : undefined}
          onKeyDown={
            onRowClick
              ? (event) => {
                  if (event.key === 'Enter' || event.key === ' ') {
                    event.preventDefault();
                    onRowClick(row);
                  }
                }
              : undefined
          }
        >
          {columns.map((column) => (
            <div
              key={column.key}
              role="cell"
              className={cx('db-lp__cell', column.align === 'end' && 'db-lp__cell--num')}
              style={cellStyle(column)}
            >
              {column.render(row)}
            </div>
          ))}
          {hasActions ? (
            <div role="cell" className="db-lp__cell db-lp__cell--actions" onClick={(event) => event.stopPropagation()}>
              {rowActions ? rowActions(row) : null}
            </div>
          ) : null}
        </div>
      ))}

      {rows.length === 0 && empty ? <div className="db-lp__table-empty">{empty}</div> : null}
    </div>
  );
}

/* ------------------------------------------------------------------ 单元格内容 */

export const CellText: React.FC<{ children: React.ReactNode; title?: string; className?: string }> = ({
  children,
  title,
  className,
}) => (
  <span className={cx('db-lp__celltext', className)} title={title}>
    {children}
  </span>
);

export const RowLink: React.FC<{ children: React.ReactNode; onClick?: () => void; title?: string }> = ({
  children,
  onClick,
  title,
}) => (
  <a
    className="db-lp__rowlink"
    href="#"
    title={title}
    onClick={(event) => {
      event.preventDefault();
      event.stopPropagation();
      onClick?.();
    }}
  >
    {children}
  </a>
);

export const MetaText: React.FC<{ children: React.ReactNode; className?: string }> = ({ children, className }) => (
  <span className={cx('db-lp__meta', className)}>{children}</span>
);

export interface TagListProps {
  tags: string[];
  /** 超出后折叠成 `+N` 按钮。 */
  max?: number;
  tone?: TagTone;
}

export const TagList: React.FC<TagListProps> = ({ tags, max = 2, tone }) => {
  if (tags.length === 0) return <MetaText>—</MetaText>;
  const shown = tags.slice(0, max);
  const rest = tags.slice(max);
  return (
    <span className="db-lp__tags">
      {shown.map((tag) => (
        <Tag key={tag} tone={tone} title={tag}>
          <span className="db-lp__tagtext">{tag}</span>
        </Tag>
      ))}
      {rest.length > 0 ? (
        <Dropdown
          align="end"
          trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
            <button
              type="button"
              className="db-lp__tagmore"
              aria-haspopup={haspopup}
              aria-expanded={expanded}
              aria-label={`${rest.length} more tags`}
            >
              +{rest.length}
            </button>
          )}
        >
          <Menu>
            {rest.map((tag) => (
              <MenuItem key={tag} label={tag} />
            ))}
          </Menu>
        </Dropdown>
      ) : null}
    </span>
  );
};

export interface RowIconButtonProps {
  icon: IconName;
  label: string;
  onClick?: () => void;
  pressed?: boolean;
  /** 原版上带 data-testid 的行内按钮（如模型行的 Favorite）。 */
  testId?: string;
}

/** 24×24 的行内图标按钮（Favorite / Preview）。 */
export const RowIconButton: React.FC<RowIconButtonProps> = ({ icon, label, onClick, pressed, testId }) => (
  <button
    type="button"
    className="db-lp__iconbtn"
    aria-label={label}
    aria-pressed={pressed}
    data-testid={testId}
    onClick={onClick}
  >
    <Icon name={icon} size={16} />
  </button>
);

export const FavoriteButton: React.FC<{ active: boolean; onToggle: () => void; label?: string; testId?: string }> = ({
  active,
  onToggle,
  label = 'Favorite',
  testId,
}) => (
  <RowIconButton
    icon={active ? 'star-filled' : 'star'}
    label={label}
    pressed={active}
    testId={testId}
    onClick={onToggle}
  />
);

/* ------------------------------------------------------------------ 空态 / 横幅 / 分页 */

export interface LpEmptyProps {
  title: React.ReactNode;
  description?: React.ReactNode;
  actions?: React.ReactNode;
  icon?: IconName;
}

export const LpEmpty: React.FC<LpEmptyProps> = ({ title, description, actions, icon }) => (
  <div className="db-lp__empty">
    {icon ? <Icon name={icon} size={40} strokeWidth={1} className="db-lp__empty-icon" /> : null}
    <h3 className="db-lp__empty-title">{title}</h3>
    {description ? <div className="db-lp__empty-desc">{description}</div> : null}
    {actions ? <div className="db-lp__empty-actions">{actions}</div> : null}
  </div>
);

export interface LpBannerProps {
  children: React.ReactNode;
  actions?: React.ReactNode;
  onDismiss?: () => void;
  tone?: 'info' | 'warning';
}

export const LpBanner: React.FC<LpBannerProps> = ({ children, actions, onDismiss, tone = 'info' }) => (
  <div className={cx('db-lp__banner', tone !== 'info' && `db-lp__banner--${tone}`)} role="status">
    <div className="db-lp__banner-body">{children}</div>
    {actions ? <div className="db-lp__banner-actions">{actions}</div> : null}
    {onDismiss ? (
      <IconButton className="db-lp__banner-close" icon="close" label="Dismiss" size="small" noTooltip onClick={onDismiss} />
    ) : null}
  </div>
);

export interface LpPagerProps {
  page: number;
  pageCount: number;
  onPageChange: (page: number) => void;
  pageSize?: number;
  onPageSizeChange?: (size: number) => void;
  pageSizeOptions?: number[];
}

export const LpPager: React.FC<LpPagerProps> = ({
  page,
  pageCount,
  onPageChange,
  pageSize,
  onPageSizeChange,
  pageSizeOptions = [10, 20, 50, 100],
}) => (
  <div className="db-lp__pager">
    <button type="button" className="db-lp__pager-btn" disabled={page <= 1} onClick={() => onPageChange(page - 1)}>
      Previous
    </button>
    <button
      type="button"
      className="db-lp__pager-btn"
      disabled={page >= pageCount}
      onClick={() => onPageChange(page + 1)}
    >
      Next
    </button>
    {pageSize !== undefined && onPageSizeChange ? (
      <Select
        size="small"
        aria-label="Select page size"
        value={String(pageSize)}
        options={pageSizeOptions.map((size) => ({ value: String(size), label: `${size} / page` }))}
        onChange={(value) => onPageSizeChange(Number(value))}
      />
    ) : null}
  </div>
);

/* ------------------------------------------------------------------ 卡片 */

export const LpCards: React.FC<{ children: React.ReactNode; className?: string }> = ({ children, className }) => (
  <div className={cx('db-lp__cards', className)}>{children}</div>
);

export interface LpCardProps {
  title: React.ReactNode;
  description?: React.ReactNode;
  meta?: React.ReactNode;
  icon?: IconName;
  badge?: React.ReactNode;
  onClick?: () => void;
  className?: string;
}

export const LpCard: React.FC<LpCardProps> = ({ title, description, meta, icon, badge, onClick, className }) => {
  const content = (
    <>
      <span className="db-lp__card-head">
        {icon ? <Icon name={icon} /> : null}
        <span className="db-lp__card-title">{title}</span>
        {badge}
      </span>
      {description ? <span className="db-lp__card-desc">{description}</span> : null}
      {meta ? <span className="db-lp__card-meta">{meta}</span> : null}
    </>
  );
  if (onClick) {
    return (
      <button type="button" className={cx('db-lp__card', className)} onClick={onClick}>
        {content}
      </button>
    );
  }
  return <div className={cx('db-lp__card', className)}>{content}</div>;
};
