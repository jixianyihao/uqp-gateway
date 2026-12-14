import React, { useMemo, useState } from 'react';
import { Button, EmptyState, IconButton, Modal, SearchInput, toast } from '../components';
import { Icon, type IconName } from '../icons/Icon';
import { formatDateTime, formatRelativeTime } from '../lib/format';
import { useAppStore } from '../store/appStore';
import type { RecentItem } from '../store/types';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

const KIND_ICON: Record<RecentItem['kind'], IconName> = {
  query: 'file-code',
  table: 'table',
  notebook: 'notebook',
  dashboard: 'dashboard',
};

const KIND_LABEL: Record<RecentItem['kind'], string> = {
  query: '查询',
  table: '数据表',
  notebook: '笔记本',
  dashboard: '看板',
};

const FILTERS: Array<{ value: RecentItem['kind'] | 'all'; label: string }> = [
  { value: 'all', label: '全部' },
  { value: 'query', label: '查询' },
  { value: 'table', label: '数据表' },
];

/** 最近访问：近期打开过的查询与数据表。 */
export const RecentsPage: React.FC = () => {
  const recents = useAppStore((s) => s.recents);
  const removeRecent = useAppStore((s) => s.removeRecent);
  const clearRecents = useAppStore((s) => s.clearRecents);
  const openQueryInTab = useAppStore((s) => s.openQueryInTab);
  const navigate = useAppStore((s) => s.navigate);

  const [kind, setKind] = useState<RecentItem['kind'] | 'all'>('all');
  const [query, setQuery] = useState('');
  const [confirmClear, setConfirmClear] = useState(false);

  const visible = useMemo(() => {
    const needle = query.trim().toLowerCase();
    return recents.filter((item) => {
      if (kind !== 'all' && item.kind !== kind) return false;
      if (!needle) return true;
      return item.name.toLowerCase().includes(needle) || item.path.toLowerCase().includes(needle);
    });
  }, [kind, query, recents]);

  const openItem = (item: RecentItem) => {
    if (item.kind === 'query') {
      openQueryInTab(item.refId);
      return;
    }
    if (item.kind === 'table') {
      navigate('catalog', { table: item.refId });
      return;
    }
    toast.info('暂未开放', `${KIND_LABEL[item.kind]}资产将在后续阶段支持直接打开。`);
  };

  const confirmClearAll = () => {
    clearRecents();
    setConfirmClear(false);
    toast.success('已清空最近访问记录');
  };

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__heading">
          <div className="db-page__title">最近访问</div>
          <div className="db-page__subtitle">
            {recents.length === 0 ? '暂无访问记录' : `近期共打开过 ${recents.length} 项数据资产`}
          </div>
        </div>
        <div className="db-page__actions">
          <Button icon="trash" onClick={() => setConfirmClear(true)} disabled={recents.length === 0}>
            全部清空
          </Button>
        </div>
      </header>

      <div className="db-page__toolbar">
        <div className="db-page__search">
          <SearchInput
            value={query}
            onChange={setQuery}
            placeholder="搜索名称或路径…"
            aria-label="搜索最近访问记录"
          />
        </div>
        <div className="db-filterbar" role="group" aria-label="按类型筛选">
          {FILTERS.map((filter) => (
            <button
              key={filter.value}
              type="button"
              className={cx('db-pill', kind === filter.value && 'db-pill--active')}
              aria-pressed={kind === filter.value}
              onClick={() => setKind(filter.value)}
            >
              {filter.label}
            </button>
          ))}
        </div>
      </div>

      <div className="db-page__body">
        {visible.length === 0 ? (
          <EmptyState
            icon="clock"
            title={recents.length === 0 ? '暂无最近访问记录' : '没有匹配项'}
            description={
              recents.length === 0
                ? '你在工作台打开过的查询和数据表会自动记录在这里。'
                : '当前筛选条件下没有找到匹配的访问记录。'
            }
          />
        ) : (
          <div className="db-page__tablewrap">
            <table className="db-table">
              <thead>
                <tr>
                  <th scope="col">名称</th>
                  <th scope="col">路径</th>
                  <th scope="col">最近打开</th>
                  <th scope="col">
                    <span className="sr-only">操作</span>
                  </th>
                </tr>
              </thead>
              <tbody>
                {visible.map((item) => (
                  <tr
                    key={item.id}
                    tabIndex={0}
                    className="db-table__row--clickable"
                    onClick={(event) => {
                      if ((event.target as HTMLElement).closest('button')) return;
                      openItem(item);
                    }}
                    onKeyDown={(event) => {
                      if (event.key !== 'Enter' && event.key !== ' ') return;
                      if ((event.target as HTMLElement).closest('button')) return;
                      event.preventDefault();
                      openItem(item);
                    }}
                  >
                    <td>
                      <span className="db-plaincell">
                        <Icon name={KIND_ICON[item.kind]} />
                        {item.name}
                      </span>
                    </td>
                    <td className="db-table__path">{item.path}</td>
                    <td title={formatDateTime(item.openedAt)}>{formatRelativeTime(item.openedAt)}</td>
                    <td className="db-table__actions">
                      <IconButton
                        icon="close"
                        size="small"
                        label={`从最近访问移除 ${item.name}`}
                        onClick={() => {
                          removeRecent(item.id);
                          toast.info('已移除记录', item.name);
                        }}
                      />
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>

      <Modal
        open={confirmClear}
        onClose={() => setConfirmClear(false)}
        title="清空最近访问"
        footer={
          <>
            <Button onClick={() => setConfirmClear(false)}>取消</Button>
            <Button variant="danger" onClick={confirmClearAll}>
              确认清空
            </Button>
          </>
        }
      >
        <p>确定清空全部 {recents.length} 条最近访问记录吗？该操作不会删除对应的查询或数据表。</p>
      </Modal>
    </div>
  );
};
