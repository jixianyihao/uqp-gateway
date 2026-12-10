/**
 * Jobs & Pipelines / Runs 两个标签页共用的小控件：
 * 多选过滤按钮（Tags / Run as / Name）、单选过滤按钮（Run status / Error code）、
 * 右侧的 `Create` 下拉按钮，以及 Recent runs 列的状态点序列。
 */

import React from 'react';
import { Dropdown, Menu, MenuItem } from '../../components';
import { Icon } from '../../icons/Icon';
import { CREATE_MENU_ENTRIES, type JobType, type RunStatus } from './store';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

export interface MultiSelectFilterProps {
  label: string;
  options: string[];
  selected: string[];
  onChange: (next: string[]) => void;
  /** 原版上带 testid 的过滤器（`Run as`）。 */
  testId?: string;
  className?: string;
}

/** 多选过滤按钮：aria 为「标签, multiselectable, N options selected」。 */
export const MultiSelectFilter: React.FC<MultiSelectFilterProps> = ({
  label,
  options,
  selected,
  onChange,
  testId,
  className,
}) => (
  <Dropdown
    align="start"
    popupRole="listbox"
    trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
      <button
        type="button"
        className={cx('db-chip', 'db-chip--menu', selected.length > 0 && 'db-chip--active', className)}
        aria-label={`${label}, multiselectable, ${selected.length} options selected`}
        aria-expanded={expanded}
        aria-haspopup={haspopup}
        data-testid={testId}
      >
        <span>{label}</span>
        {selected.length > 0 ? <span className="db-lp__chipcount">{selected.length}</span> : null}
        <Icon name="chevron-down" />
      </button>
    )}
  >
    <Menu popupRole="listbox" aria-multiselectable>
      {options.map((option) => (
        <MenuItem
          key={option}
          checkable
          checked={selected.includes(option)}
          label={option}
          closeOnSelect={false}
          onSelect={() =>
            onChange(selected.includes(option) ? selected.filter((item) => item !== option) : [...selected, option])
          }
        />
      ))}
    </Menu>
  </Dropdown>
);

export interface SingleSelectFilterProps {
  label: string;
  options: string[];
  value: string;
  onChange: (next: string) => void;
  className?: string;
}

/** 单选过滤按钮：未选中时 aria 为「标签, no option selected」。 */
export const SingleSelectFilter: React.FC<SingleSelectFilterProps> = ({
  label,
  options,
  value,
  onChange,
  className,
}) => (
  <Dropdown
    align="start"
    popupRole="listbox"
    trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
      <button
        type="button"
        className={cx('db-chip', 'db-chip--menu', value && 'db-chip--active', className)}
        aria-label={value ? `${label}, ${value}` : `${label}, no option selected`}
        aria-expanded={expanded}
        aria-haspopup={haspopup}
      >
        <span>{label}</span>
        {value ? <span className="db-lp__chipcount">{value}</span> : null}
        <Icon name="chevron-down" />
      </button>
    )}
  >
    <Menu popupRole="listbox">
      {options.map((option) => (
        <MenuItem
          key={option}
          checkable
          checked={value === option}
          label={option}
          closeOnSelect={false}
          onSelect={() => onChange(value === option ? '' : option)}
        />
      ))}
    </Menu>
  </Dropdown>
);

export interface CreateMenuProps {
  onCreate: (type: JobType) => void;
  className?: string;
}

/** 工具行右侧的 `Create` 下拉按钮（aria-haspopup=menu）。 */
export const CreateMenu: React.FC<CreateMenuProps> = ({ onCreate, className }) => (
  <Dropdown
    align="end"
    trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
      <button
        type="button"
        className={cx('db-jobs__createbtn', className)}
        aria-label="Create"
        aria-expanded={expanded}
        aria-haspopup={haspopup}
      >
        <span>Create</span>
        <Icon name="chevron-down" />
      </button>
    )}
  >
    <Menu>
      {CREATE_MENU_ENTRIES.map((entry) => (
        <MenuItem
          key={entry.type}
          label={entry.type}
          description={entry.description}
          onSelect={() => onCreate(entry.type)}
        />
      ))}
    </Menu>
  </Dropdown>
);

/** Recent runs 列：最近几次运行的状态点序列。 */
export const RecentRunsDots: React.FC<{ statuses: RunStatus[] }> = ({ statuses }) => (
  <span className="db-jobs__dots" aria-label={`Recent runs: ${statuses.join(', ')}`}>
    {statuses.map((status, index) => (
      <span
        key={`${status}-${index}`}
        className={cx('db-jobs__dot', `db-jobs__dot--${status.toLowerCase()}`)}
        title={status}
      />
    ))}
  </span>
);
