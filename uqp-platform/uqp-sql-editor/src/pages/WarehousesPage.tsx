import React, { useMemo, useState } from 'react';
import {
  Button,
  Drawer,
  Dropdown,
  EmptyState,
  Field,
  IconButton,
  Input,
  KeyValueList,
  Menu,
  MenuItem,
  MenuSeparator,
  Modal,
  SearchInput,
  Segmented,
  Select,
  StatusIndicator,
  Tabs,
  Tag,
  Textarea,
  toast,
} from '../components';
import { copyText, formatDateTime, formatRelativeTime } from '../lib/format';
import { useAppStore } from '../store/appStore';
import type { Warehouse, WarehouseKind } from '../store/types';

type TabId = 'serverless' | 'sql' | 'ai-search' | 'apps' | 'lakebase';
type StatusFilter = 'all' | 'running' | 'stopped';

const SIZE_OPTIONS: Array<{ value: string; label: string; description: string }> = [
  { value: '2X-Small', label: '2X-Small', description: '2–8 DBU per hour, up to 1 concurrent query.' },
  { value: 'Small', label: 'Small', description: '4–16 DBU per hour, up to 2 concurrent queries.' },
  { value: 'Medium', label: 'Medium', description: '8–32 DBU per hour, up to 4 concurrent queries.' },
  { value: 'Large', label: 'Large', description: '16–64 DBU per hour, up to 8 concurrent queries.' },
  { value: 'X-Large', label: 'X-Large', description: '32–128 DBU per hour, up to 16 concurrent queries.' },
  { value: '2X-Large', label: '2X-Large', description: '64–256 DBU per hour, up to 32 concurrent queries.' },
  { value: '3X-Large', label: '3X-Large', description: '128–512 DBU per hour, up to 64 concurrent queries.' },
  { value: '4X-Large', label: '4X-Large', description: '256–1024 DBU per hour, up to 128 concurrent queries.' },
];

const AUTO_STOP_OPTIONS = [
  { value: '10', label: '10 minutes' },
  { value: '15', label: '15 minutes' },
  { value: '30', label: '30 minutes' },
  { value: '60', label: '60 minutes' },
  { value: '120', label: '120 minutes' },
];

const KIND_LABEL: Record<WarehouseKind, string> = {
  serverless: 'Serverless',
  pro: 'Pro',
  classic: 'Classic',
};

const KIND_TONE: Record<WarehouseKind, 'accent' | 'teal' | 'purple'> = {
  serverless: 'accent',
  pro: 'teal',
  classic: 'purple',
};

const EMPTY_TABS: Record<
  'ai-search' | 'apps' | 'lakebase',
  { title: string; description: string; action: string; icon: 'sparkles' | 'apps' | 'database' }
> = {
  'ai-search': {
    title: 'No AI Search indexes',
    description: 'AI Search indexes let you query unstructured data with natural language.',
    action: 'Create AI Search index',
    icon: 'sparkles',
  },
  apps: {
    title: 'No apps',
    description: 'Apps bundle dashboards, queries and notebooks into a single shareable resource.',
    action: 'Create app',
    icon: 'apps',
  },
  lakebase: {
    title: 'No Lakebase instances',
    description: 'Lakebase provisions managed Postgres instances that sync with your Lakeflow pipelines.',
    action: 'Create Lakebase instance',
    icon: 'database',
  },
};

/** 表单状态。 */
interface WarehouseForm {
  name: string;
  kind: WarehouseKind;
  size: string;
  autoStopMinutes: number;
  minClusters: number;
  maxClusters: number;
  description: string;
}

const EMPTY_FORM: WarehouseForm = {
  name: '',
  kind: 'serverless',
  size: 'Small',
  autoStopMinutes: 10,
  minClusters: 1,
  maxClusters: 1,
  description: '',
};

/** 供编辑弹窗回填的表单。 */
function formFromWarehouse(warehouse: Warehouse): WarehouseForm {
  return {
    name: warehouse.name,
    kind: warehouse.kind,
    size: warehouse.size,
    autoStopMinutes: warehouse.autoStopMinutes,
    minClusters: warehouse.minClusters,
    maxClusters: warehouse.maxClusters,
    description: warehouse.description,
  };
}

/** 自动停止选项。仓库里已有的值如果不在列表里（例如 0 = Never），补进列表避免下拉框空白。 */
function autoStopOptions(current: number): Array<{ value: string; label: string }> {
  const options = AUTO_STOP_OPTIONS.map((option) => ({ value: option.value, label: option.label }));
  if (!options.some((option) => option.value === String(current))) {
    options.unshift({ value: String(current), label: current > 0 ? `${current} minutes` : 'Never' });
  }
  return options;
}

/** 模拟的连接串，由仓库 id 派生。 */
function connectionStrings(warehouse: Warehouse): { label: string; jdbc: string; odbc: string } {
  const host = `${warehouse.id}.cloud.databricks.com`;
  return {
    label: host,
    jdbc: `jdbc:databricks://${host}:443/default;transportMode=http;ssl=1;httpPath=/sql/1.0/warehouses/${warehouse.id}`,
    odbc: `Driver={Databricks ODBC};Server=${host};HTTPPath=/sql/1.0/warehouses/${warehouse.id};TransportMode=http;SSL=1`,
  };
}

export const WarehousesPage: React.FC = () => {
  const warehouses = useAppStore((s) => s.warehouses);
  const defaultWarehouseId = useAppStore((s) => s.defaultWarehouseId);
  const startWarehouse = useAppStore((s) => s.startWarehouse);
  const stopWarehouse = useAppStore((s) => s.stopWarehouse);
  const createWarehouse = useAppStore((s) => s.createWarehouse);
  const updateWarehouse = useAppStore((s) => s.updateWarehouse);
  const deleteWarehouse = useAppStore((s) => s.deleteWarehouse);
  const setDefaultWarehouse = useAppStore((s) => s.setDefaultWarehouse);
  const newTab = useAppStore((s) => s.newTab);

  const [tab, setTab] = useState<TabId>('sql');
  const [search, setSearch] = useState('');
  const [statusFilter, setStatusFilter] = useState<StatusFilter>('all');

  const [editorOpen, setEditorOpen] = useState(false);
  const [editingId, setEditingId] = useState<string | null>(null);
  const [form, setForm] = useState<WarehouseForm>(EMPTY_FORM);
  const [formError, setFormError] = useState<string | null>(null);
  const [clusterError, setClusterError] = useState<string | null>(null);

  const [detailId, setDetailId] = useState<string | null>(null);
  const [deleteTarget, setDeleteTarget] = useState<Warehouse | null>(null);

  const isEmptyTab = tab === 'ai-search' || tab === 'apps' || tab === 'lakebase';

  const visible = useMemo(() => {
    const term = search.trim().toLowerCase();
    return warehouses.filter((warehouse) => {
      if (tab === 'serverless' && warehouse.kind !== 'serverless') return false;
      if (statusFilter === 'running' && warehouse.status !== 'running') return false;
      if (statusFilter === 'stopped' && warehouse.status !== 'stopped') return false;
      if (!term) return true;
      return warehouse.name.toLowerCase().includes(term);
    });
  }, [warehouses, tab, search, statusFilter]);

  const detail = detailId ? (warehouses.find((warehouse) => warehouse.id === detailId) ?? null) : null;

  const openCreate = () => {
    setEditingId(null);
    setForm({ ...EMPTY_FORM });
    setFormError(null);
    setClusterError(null);
    setEditorOpen(true);
  };

  const openEdit = (warehouse: Warehouse) => {
    setEditingId(warehouse.id);
    setForm(formFromWarehouse(warehouse));
    setFormError(null);
    setClusterError(null);
    setEditorOpen(true);
  };

  const patchForm = (patch: Partial<WarehouseForm>) => setForm((prev) => ({ ...prev, ...patch }));

  const handleSubmit = () => {
    const name = form.name.trim();
    if (!name) {
      setFormError('Warehouse name is required.');
      return;
    }
    const duplicate = warehouses.some(
      (warehouse) => warehouse.name.toLowerCase() === name.toLowerCase() && warehouse.id !== editingId,
    );
    if (duplicate) {
      setFormError('A warehouse with this name already exists.');
      return;
    }
    const isServerless = form.kind === 'serverless';
    const minClusters = isServerless ? 1 : Math.max(1, Math.floor(form.minClusters));
    const maxClusters = isServerless ? 1 : Math.floor(form.maxClusters);
    if (!isServerless && maxClusters < minClusters) {
      setClusterError('Maximum clusters must be greater than or equal to minimum clusters.');
      return;
    }
    setClusterError(null);

    if (editingId) {
      updateWarehouse(editingId, {
        name,
        kind: form.kind,
        size: isServerless ? 'Serverless' : form.size,
        autoStopMinutes: form.autoStopMinutes,
        minClusters,
        maxClusters,
        description: form.description,
      });
      toast.success('Warehouse updated', name);
      setEditorOpen(false);
      return;
    }

    const created = createWarehouse({
      name,
      kind: form.kind,
      size: isServerless ? 'Serverless' : form.size,
      autoStopMinutes: form.autoStopMinutes,
      minClusters,
      maxClusters,
      description: form.description,
    });
    setEditorOpen(false);
    toast.success('Warehouse created', `${created.name} is starting.`);
    void startWarehouse(created.id);
  };

  const handleStart = (warehouse: Warehouse) => {
    void startWarehouse(warehouse.id);
  };

  const handleStop = (warehouse: Warehouse) => {
    void stopWarehouse(warehouse.id);
  };

  const handleDelete = () => {
    if (!deleteTarget) return;
    deleteWarehouse(deleteTarget.id);
    toast.success('Warehouse deleted', deleteTarget.name);
    setDeleteTarget(null);
    if (detailId === deleteTarget.id) setDetailId(null);
  };

  const handleSetDefault = (warehouse: Warehouse) => {
    setDefaultWarehouse(warehouse.id);
    toast.success('Default warehouse updated', warehouse.name);
  };

  const tabs = [
    { id: 'serverless' as TabId, label: 'Serverless' },
    { id: 'sql' as TabId, label: 'SQL warehouses' },
    { id: 'ai-search' as TabId, label: 'AI Search' },
    { id: 'apps' as TabId, label: 'Apps' },
    { id: 'lakebase' as TabId, label: 'Lakebase' },
  ];

  const emptyTab = isEmptyTab ? EMPTY_TABS[tab as 'ai-search' | 'apps' | 'lakebase'] : null;

  return (
    <div className="db-page">
      <div className="db-page__header">
        <div>
          <div className="db-page__title">SQL Warehouses</div>
          <div className="db-page__subtitle">Compute used to run SQL queries</div>
        </div>
      </div>

      <div className="db-tabsline">
        <Tabs tabs={tabs} value={tab} onChange={(id) => setTab(id as TabId)} ariaLabel="Warehouse types" />
      </div>

      {!isEmptyTab ? (
        <>
          <div className="db-page__toolbar">
            <div style={{ width: 260 }}>
              <SearchInput
                value={search}
                onChange={setSearch}
                placeholder="Search warehouses"
                aria-label="Search warehouses"
              />
            </div>
            <div className="db-filterbar">
              {(
                [
                  { id: 'all', label: 'All' },
                  { id: 'running', label: 'Running' },
                  { id: 'stopped', label: 'Stopped' },
                ] as Array<{ id: StatusFilter; label: string }>
              ).map((item) => (
                <button
                  key={item.id}
                  type="button"
                  className={statusFilter === item.id ? 'db-pill db-pill--active' : 'db-pill'}
                  aria-pressed={statusFilter === item.id}
                  onClick={() => setStatusFilter(item.id)}
                >
                  {item.label}
                </button>
              ))}
            </div>
            <div className="spacer" />
            <Button variant="primary" icon="plus" onClick={openCreate}>
              Create SQL warehouse
            </Button>
          </div>

          <div className="db-page__body">
            {visible.length === 0 ? (
              <EmptyState
                icon="server"
                title="No warehouses found"
                description={
                  search
                    ? 'No warehouse matches your search. Try a different name.'
                    : 'Create a SQL warehouse to run queries in this workspace.'
                }
                actions={
                  <Button variant="primary" icon="plus" onClick={openCreate}>
                    Create SQL warehouse
                  </Button>
                }
              />
            ) : (
              <div className="db-table-scroll db-table-scroll--wide">
                <table className="db-table">
                  <thead>
                    <tr>
                      <th>Name</th>
                      <th>Type</th>
                      <th>Size</th>
                      <th style={{ width: 90 }}>Clusters</th>
                      <th>Auto stop</th>
                      <th>Owner</th>
                      <th>Last started</th>
                      <th className="db-rowactions">
                        <span className="sr-only">Actions</span>
                      </th>
                    </tr>
                  </thead>
                  <tbody>
                    {visible.map((warehouse) => (
                      <tr
                        key={warehouse.id}
                        tabIndex={0}
                        style={{ cursor: 'pointer' }}
                        onClick={() => setDetailId(warehouse.id)}
                        onKeyDown={(event) => {
                          if (event.key === 'Enter' || event.key === ' ') {
                            event.preventDefault();
                            setDetailId(warehouse.id);
                          }
                        }}
                      >
                        <td>
                          <div className="db-wh-name">
                            <div className="db-wh-name__title">
                              <StatusIndicator status={warehouse.status} label="" />
                              <span className="sr-only">{warehouse.status}</span>
                              <span className="db-wh-name__label" title={warehouse.name}>
                                {warehouse.name}
                              </span>
                              {warehouse.id === defaultWarehouseId ? <Tag tone="accent">Default</Tag> : null}
                            </div>
                            <span className="db-wh-name__desc" title={warehouse.description}>
                              {warehouse.description || '—'}
                            </span>
                          </div>
                        </td>
                        <td>
                          <Tag tone={KIND_TONE[warehouse.kind]}>{KIND_LABEL[warehouse.kind]}</Tag>
                        </td>
                        <td className="db-muted db-nowrap">{warehouse.size}</td>
                        <td className="db-muted db-nowrap">
                          {warehouse.activeClusters}/{warehouse.maxClusters}
                        </td>
                        <td className="db-muted db-nowrap">
                          {warehouse.autoStopMinutes > 0 ? `${warehouse.autoStopMinutes} min` : 'Never'}
                        </td>
                        <td className="db-muted db-nowrap">{warehouse.owner}</td>
                        <td className="db-muted db-nowrap">
                          {warehouse.lastStartedAt ? formatRelativeTime(warehouse.lastStartedAt) : '—'}
                        </td>
                        <td className="db-rowactions" onClick={(event) => event.stopPropagation()}>
                          <Dropdown
                            align="end"
                            trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
                              <IconButton
                                icon="more-vertical"
                                label={`Actions for ${warehouse.name}`}
                                size="small"
                                noTooltip
                                aria-expanded={expanded}
                                aria-haspopup={haspopup}
                              />
                            )}
                          >
                            <Menu>
                              {warehouse.status === 'running' ? (
                                <MenuItem icon="stop" label="Stop" onSelect={() => handleStop(warehouse)} />
                              ) : (
                                <MenuItem icon="play" label="Start" onSelect={() => handleStart(warehouse)} />
                              )}
                              <MenuItem
                                icon="terminal"
                                label="Open in SQL editor"
                                onSelect={() => {
                                  newTab({ warehouseId: warehouse.id });
                                  toast.info('Opened in SQL editor', warehouse.name);
                                }}
                              />
                              <MenuItem
                                icon="check-circle"
                                label="Set as default"
                                disabled={warehouse.id === defaultWarehouseId}
                                onSelect={() => handleSetDefault(warehouse)}
                              />
                              <MenuSeparator />
                              <MenuItem icon="edit" label="Edit" onSelect={() => openEdit(warehouse)} />
                              <MenuItem icon="trash" label="Delete" danger onSelect={() => setDeleteTarget(warehouse)} />
                            </Menu>
                          </Dropdown>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </div>
        </>
      ) : (
        <div className="db-page__body">
          <div className="db-tabempty">
            <EmptyState
              icon={emptyTab?.icon}
              title={emptyTab?.title}
              description={emptyTab?.description}
              actions={
                <Button
                  variant="primary"
                  icon="plus"
                  onClick={() =>
                    toast.info(
                      'Not available in this mock',
                      'This front-end replica does not create AI Search indexes, apps or Lakebase instances.',
                    )
                  }
                >
                  {emptyTab?.action}
                </Button>
              }
            />
          </div>
        </div>
      )}

      {/* 新建 / 编辑 */}
      <Modal
        open={editorOpen}
        onClose={() => setEditorOpen(false)}
        title={editingId ? 'Edit SQL warehouse' : 'Create SQL warehouse'}
        width={640}
        footer={
          <>
            <Button onClick={() => setEditorOpen(false)}>Cancel</Button>
            <Button variant="primary" onClick={handleSubmit}>
              {editingId ? 'Save changes' : 'Create'}
            </Button>
          </>
        }
      >
        <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
          <Field label="Name" required error={formError ?? undefined}>
            <Input
              value={form.name}
              aria-label="Warehouse name"
              invalid={formError !== null}
              onChange={(event) => {
                setFormError(null);
                patchForm({ name: event.target.value });
              }}
              placeholder="e.g. Analytics SQL warehouse"
            />
          </Field>

          <Field label="Type">
            <Segmented
              ariaLabel="Warehouse type"
              value={form.kind}
              onChange={(value) => {
                const kind = value as WarehouseKind;
                if (kind === 'serverless') {
                  patchForm({ kind, size: 'Serverless', minClusters: 1, maxClusters: 1 });
                } else {
                  patchForm({
                    kind,
                    size: SIZE_OPTIONS.some((option) => option.value === form.size) ? form.size : 'Small',
                  });
                }
              }}
              options={[
                { value: 'serverless', label: 'Serverless' },
                { value: 'pro', label: 'Pro' },
                { value: 'classic', label: 'Classic' },
              ]}
            />
          </Field>

          {form.kind === 'serverless' ? (
            <div className="db-field__hint">
              Serverless warehouses size themselves automatically and do not expose a cluster size or autoscaling
              configuration.
            </div>
          ) : (
            <Field label="Size" required>
              <div className="db-sizegrid">
                {SIZE_OPTIONS.map((option) => (
                  <button
                    key={option.value}
                    type="button"
                    aria-pressed={form.size === option.value}
                    className={form.size === option.value ? 'db-sizeopt db-sizeopt--selected' : 'db-sizeopt'}
                    onClick={() => patchForm({ size: option.value })}
                  >
                    <span className="db-sizeopt__name">{option.label}</span>
                    <span className="db-sizeopt__desc">{option.description}</span>
                  </button>
                ))}
              </div>
            </Field>
          )}

          <Field label="Auto stop" hint="The warehouse shuts down after this period without queries.">
            <Select
              aria-label="Auto stop"
              value={String(form.autoStopMinutes)}
              onChange={(value) => patchForm({ autoStopMinutes: Number(value) })}
              options={autoStopOptions(form.autoStopMinutes)}
            />
          </Field>

          {form.kind !== 'serverless' ? (
            <Field
              label="Clusters"
              error={clusterError ?? undefined}
              hint="Maximum clusters must be greater than or equal to minimum clusters."
            >
              <div className="db-clusterrow">
                <div>
                  <div className="db-field__label" style={{ marginBottom: 4 }}>
                    Minimum
                  </div>
                  <Input
                    type="number"
                    min={1}
                    value={String(form.minClusters)}
                    aria-label="Minimum clusters"
                    invalid={clusterError !== null}
                    onChange={(event) => {
                      setClusterError(null);
                      patchForm({ minClusters: Math.max(1, Math.floor(Number(event.target.value) || 1)) });
                    }}
                  />
                </div>
                <div>
                  <div className="db-field__label" style={{ marginBottom: 4 }}>
                    Maximum
                  </div>
                  <Input
                    type="number"
                    min={1}
                    value={String(form.maxClusters)}
                    aria-label="Maximum clusters"
                    invalid={clusterError !== null}
                    onChange={(event) => {
                      setClusterError(null);
                      patchForm({ maxClusters: Math.max(1, Math.floor(Number(event.target.value) || 1)) });
                    }}
                  />
                </div>
              </div>
            </Field>
          ) : null}

          <Field label="Description">
            <Textarea
              value={form.description}
              aria-label="Warehouse description"
              placeholder="What this warehouse is used for"
              onChange={(event) => patchForm({ description: event.target.value })}
            />
          </Field>
        </div>
      </Modal>

      {/* 详情抽屉 */}
      <Drawer
        open={detail !== null}
        onClose={() => setDetailId(null)}
        title={detail ? detail.name : 'Warehouse'}
        width={520}
        footer={
          <>
            <Button onClick={() => setDetailId(null)}>Close</Button>
            {detail ? (
              <>
                {detail.status === 'running' ? (
                  <Button icon="stop" onClick={() => handleStop(detail)}>
                    Stop
                  </Button>
                ) : (
                  <Button icon="play" onClick={() => handleStart(detail)}>
                    Start
                  </Button>
                )}
                <Button
                  variant="primary"
                  icon="terminal"
                  onClick={() => {
                    newTab({ warehouseId: detail.id });
                    setDetailId(null);
                  }}
                >
                  Open in SQL editor
                </Button>
              </>
            ) : null}
          </>
        }
      >
        {detail ? (
          <>
            <div className="db-drawersection">
              <div className="db-drawersection__title">Overview</div>
              <KeyValueList
                items={[
                  { label: 'Status', value: <StatusIndicator status={detail.status} /> },
                  { label: 'Type', value: <Tag tone={KIND_TONE[detail.kind]}>{KIND_LABEL[detail.kind]}</Tag> },
                  { label: 'Size', value: detail.size },
                  { label: 'Clusters', value: `${detail.activeClusters} active / ${detail.maxClusters} max` },
                  {
                    label: 'Auto stop',
                    value: detail.autoStopMinutes > 0 ? `${detail.autoStopMinutes} minutes` : 'Never',
                  },
                  { label: 'Owner', value: detail.owner },
                  { label: 'Created', value: formatDateTime(detail.createdAt) },
                  {
                    label: 'Last started',
                    value: detail.lastStartedAt ? formatDateTime(detail.lastStartedAt) : '—',
                  },
                  { label: 'Description', value: detail.description || '—' },
                  {
                    label: 'Tags',
                    value:
                      Object.keys(detail.tags).length === 0 ? (
                        '—'
                      ) : (
                        <div className="db-tags">
                          {Object.entries(detail.tags).map(([key, value]) => (
                            <Tag key={key}>
                              {key}: {value}
                            </Tag>
                          ))}
                        </div>
                      ),
                  },
                ]}
              />
            </div>

            <div className="db-drawersection">
              <div className="db-drawersection__title">Configuration</div>
              <KeyValueList
                items={[
                  { label: 'Minimum clusters', value: detail.minClusters },
                  { label: 'Maximum clusters', value: detail.maxClusters },
                  {
                    label: 'Auto stop',
                    value: detail.autoStopMinutes > 0 ? `${detail.autoStopMinutes} minutes` : 'Never',
                  },
                ]}
              />
            </div>

            <div className="db-drawersection">
              <div className="db-drawersection__title">Connection details</div>
              {(['jdbc', 'odbc'] as const).map((kind) => {
                const value = connectionStrings(detail)[kind];
                return (
                  <div className="db-connrow" key={kind}>
                    <span className="db-connrow__label">{kind.toUpperCase()}</span>
                    <span className="db-connrow__value">{value}</span>
                    <IconButton
                      icon="copy"
                      label={`Copy ${kind.toUpperCase()} URL`}
                      size="small"
                      onClick={async () => {
                        const ok = await copyText(value);
                        toast.info(ok ? `${kind.toUpperCase()} URL copied` : 'Copy failed');
                      }}
                    />
                  </div>
                );
              })}
            </div>
          </>
        ) : null}
      </Drawer>

      {/* 删除确认 */}
      <Modal
        open={deleteTarget !== null}
        onClose={() => setDeleteTarget(null)}
        title="Delete SQL warehouse"
        width={440}
        footer={
          <>
            <Button onClick={() => setDeleteTarget(null)}>Cancel</Button>
            <Button variant="danger" onClick={handleDelete}>
              Delete
            </Button>
          </>
        }
      >
        <div>
          Delete <strong>{deleteTarget?.name}</strong>? Running queries are cancelled and editor tabs that use it switch
          to another warehouse.
        </div>
      </Modal>
    </div>
  );
};
