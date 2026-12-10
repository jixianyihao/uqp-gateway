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

const KIND_SINGULAR: Record<RecentItem['kind'], string> = {
  query: 'Query',
  table: 'Table',
  notebook: 'Notebook',
  dashboard: 'Dashboard',
};

const FILTERS: Array<{ value: RecentItem['kind'] | 'all'; label: string }> = [
  { value: 'all', label: 'All' },
  { value: 'query', label: 'Queries' },
  { value: 'table', label: 'Tables' },
  { value: 'notebook', label: 'Notebooks' },
  { value: 'dashboard', label: 'Dashboards' },
];

/** Recents：最近打开过的查询、表、笔记本与仪表盘。 */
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
      return (
        item.name.toLowerCase().includes(needle) || item.path.toLowerCase().includes(needle)
      );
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
    toast.info(
      'Not available in this mock',
      `${KIND_SINGULAR[item.kind]} files cannot be opened in this replica.`,
    );
  };

  const confirmClearAll = () => {
    clearRecents();
    setConfirmClear(false);
    toast.success('Recents cleared');
  };

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__heading">
          <div className="db-page__title">Recents</div>
          <div className="db-page__subtitle">
            {recents.length === 0
              ? 'Nothing opened yet'
              : `${recents.length} item${recents.length === 1 ? '' : 's'} opened recently`}
          </div>
        </div>
        <div className="db-page__actions">
          <Button
            icon="trash"
            onClick={() => setConfirmClear(true)}
            disabled={recents.length === 0}
          >
            Clear all
          </Button>
        </div>
      </header>

      <div className="db-page__toolbar">
        <div className="db-page__search">
          <SearchInput
            value={query}
            onChange={setQuery}
            placeholder="Search recents"
            aria-label="Search recents"
          />
        </div>
        <div className="db-filterbar" role="group" aria-label="Filter by kind">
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
            title={recents.length === 0 ? 'No recents yet' : 'No matches'}
            description={
              recents.length === 0
                ? 'Queries, tables and notebooks you open show up here.'
                : 'No recent item matches the current filter or search.'
            }
          />
        ) : (
          <div className="db-page__tablewrap">
            <table className="db-table">
              <thead>
                <tr>
                  <th scope="col">Name</th>
                  <th scope="col">Path</th>
                  <th scope="col">Last opened</th>
                  <th scope="col">
                    <span className="sr-only">Actions</span>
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
                        label={`Remove ${item.name} from recents`}
                        onClick={() => {
                          removeRecent(item.id);
                          toast.info('Removed from recents', item.name);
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
        title="Clear recents"
        footer={
          <>
            <Button onClick={() => setConfirmClear(false)}>Cancel</Button>
            <Button variant="danger" onClick={confirmClearAll}>
              Clear all
            </Button>
          </>
        }
      >
        <p>All {recents.length} recent item(s) will be removed from this list. This cannot be undone.</p>
      </Modal>
    </div>
  );
};
