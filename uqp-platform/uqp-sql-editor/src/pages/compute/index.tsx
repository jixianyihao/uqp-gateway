import React, { useMemo, useState } from 'react';
import { Button, Drawer, Dropdown, Input, KeyValueList, Menu, MenuItem, Modal, Select, StatusIndicator, toast } from '../../components';
import { Icon } from '../../icons/Icon';
import { copyText, formatDate } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import '../../styles/pages-compute.css';
import {
  CellText,
  ListPage,
  LpCard,
  LpCards,
  LpEmpty,
  LpPager,
  LpTable,
  LpTabs,
  PageTitle,
  RowLink,
  type LpColumn,
} from '../shared';
import {
  useComputeStore,
  type ResourceKind,
  type ServerlessCompute,
  type ServerlessType,
  type SimpleResource,
  type SqlWarehouse,
  type WarehouseClusterType,
} from './store';

type ComputeTab = 'serverless' | 'sql-warehouses' | 'ai-search' | 'apps' | 'lakebase';

const SERVERLESS_TABS: Array<{ id: ComputeTab; label: string; badge?: React.ReactNode }> = [
  { id: 'serverless', label: 'Serverless' },
  { id: 'sql-warehouses', label: 'SQL warehouses' },
  { id: 'ai-search', label: 'AI Search' },
  { id: 'apps', label: 'Apps' },
  { id: 'lakebase', label: 'Lakebase', badge: 'Preview' },
];

/** 主按钮文案随标签页变化；Serverless 标签页的文案来自原版采集。 */
const PRIMARY_ACTION: Record<ComputeTab, string> = {
  serverless: 'Create serverless compute',
  'sql-warehouses': 'Create SQL warehouse',
  'ai-search': 'Create AI Search index',
  apps: 'Create app',
  lakebase: 'Create database',
};

const EMPTY_TABS: Record<'ai-search' | 'apps' | 'lakebase', { title: string; description: string; action: string }> = {
  'ai-search': {
    title: 'No AI Search indexes',
    description: 'Create an index to make unstructured data searchable across the workspace.',
    action: 'Create index',
  },
  apps: {
    title: 'No apps yet',
    description: 'Create an app to bundle notebooks, dashboards and queries into a single entry point.',
    action: 'Create app',
  },
  lakebase: {
    title: 'No Lakebase databases',
    description: 'Create a Lakebase database to run Postgres-compatible transactional workloads.',
    action: 'Create database',
  },
};

const RESOURCE_TAB_KIND: Record<'ai-search' | 'apps' | 'lakebase', ResourceKind> = {
  'ai-search': 'searchIndexes',
  apps: 'apps',
  lakebase: 'lakebaseDatabases',
};

const WAREHOUSE_SIZES = ['2X Small', '4X Medium', '8X Large', '4X Large', '16X Large'];

const STATE_LABEL: Record<SqlWarehouse['state'], string> = {
  running: 'Running',
  starting: 'Starting',
  stopping: 'Stopping',
  stopped: 'Stopped',
};

/**
 * Compute（`/compute/serverless`）。
 *
 * 结构按 `.refs/compute.md` 对齐：H2「Compute - Serverless」+ 副标题、五个标签页（Lakebase 带
 * Preview 徽标）、主按钮「Create serverless compute」、Serverless 表格（Name / Type / Creator）、
 * 行内 `Actions` 菜单（Edit permissions / Copy compute ID / Delete）以及 Previous / Next + `20 / page`
 * 分页。其余四个标签页的字段原版未采集，由本文件自行设计。
 */
export const ComputePage: React.FC = () => {
  const navParams = useAppStore((state) => state.navParams);

  const computes = useComputeStore((state) => state.computes);
  const warehouses = useComputeStore((state) => state.warehouses);
  const searchIndexes = useComputeStore((state) => state.searchIndexes);
  const apps = useComputeStore((state) => state.apps);
  const lakebaseDatabases = useComputeStore((state) => state.lakebaseDatabases);
  const addCompute = useComputeStore((state) => state.addCompute);
  const deleteCompute = useComputeStore((state) => state.deleteCompute);
  const addWarehouse = useComputeStore((state) => state.addWarehouse);
  const addResource = useComputeStore((state) => state.addResource);

  const [tab, setTab] = useState<ComputeTab>('serverless');
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const [detailId, setDetailId] = useState<string | null>(navParams.id ?? null);
  const [pendingDelete, setPendingDelete] = useState<ServerlessCompute | null>(null);
  const [createOpen, setCreateOpen] = useState(false);
  const [createName, setCreateName] = useState('');
  const [createType, setCreateType] = useState('');
  const [createSize, setCreateSize] = useState('2X Small');
  const [createDescription, setCreateDescription] = useState('');

  const pageCount = Math.max(1, Math.ceil(computes.length / pageSize));
  const currentPage = Math.min(Math.max(1, page), pageCount);
  const pagedComputes = computes.slice((currentPage - 1) * pageSize, currentPage * pageSize);

  const warehousePageCount = Math.max(1, Math.ceil(warehouses.length / pageSize));
  const warehousePage = Math.min(Math.max(1, page), warehousePageCount);
  const pagedWarehouses = warehouses.slice((warehousePage - 1) * pageSize, warehousePage * pageSize);

  const computeColumns = useMemo<Array<LpColumn<ServerlessCompute>>>(
    () => [
      {
        key: 'name',
        label: 'Name',
        grow: 3,
        render: (row) => <RowLink onClick={() => setDetailId(row.id)}>{row.name}</RowLink>,
      },
      { key: 'type', label: 'Type', grow: 1, render: (row) => <CellText>{row.type}</CellText> },
      { key: 'creator', label: 'Creator', grow: 2, render: (row) => <CellText>{row.creator}</CellText> },
    ],
    [],
  );

  const warehouseColumns = useMemo<Array<LpColumn<SqlWarehouse>>>(
    () => [
      {
        key: 'name',
        label: 'Name',
        grow: 3,
        render: (row) => <RowLink onClick={() => setDetailId(row.id)}>{row.name}</RowLink>,
      },
      { key: 'size', label: 'Size', grow: 1, render: (row) => <CellText>{row.size}</CellText> },
      {
        key: 'clusterType',
        label: 'Cluster Type',
        grow: 1,
        render: (row) => <CellText>{row.clusterType}</CellText>,
      },
      {
        key: 'state',
        label: 'State',
        grow: 1,
        render: (row) => <StatusIndicator status={row.state} label={STATE_LABEL[row.state]} />,
      },
      { key: 'creator', label: 'Creator', grow: 2, render: (row) => <CellText>{row.creator}</CellText> },
    ],
    [],
  );

  const rowActions = (row: ServerlessCompute) => (
    <Dropdown
      align="end"
      trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
        <button
          type="button"
          className="db-lp__iconbtn"
          aria-label="Actions"
          aria-expanded={expanded}
          aria-haspopup={haspopup}
        >
          <Icon name="more-vertical" size={16} />
        </button>
      )}
    >
      <Menu>
        <MenuItem
          label="Edit permissions"
          onSelect={() => toast.info('Edit permissions', `${row.name} permissions are not editable in this replica.`)}
        />
        <MenuItem
          label="Copy compute ID"
          onSelect={() => {
            void copyText(row.id).then((ok) =>
              ok
                ? toast.success('Compute ID copied', row.id)
                : toast.error('Could not copy compute ID', row.id),
            );
          }}
        />
        <MenuItem label="Delete" danger onSelect={() => setPendingDelete(row)} />
      </Menu>
    </Dropdown>
  );

  const openCreate = () => {
    setCreateName('');
    setCreateDescription('');
    setCreateSize('2X Small');
    if (tab === 'serverless') setCreateType('Interactive');
    else if (tab === 'sql-warehouses') setCreateType('Serverless');
    else setCreateType('');
    setCreateOpen(true);
  };

  const submitCreate = () => {
    const name = createName.trim();
    if (!name) {
      toast.warning('Name is required', 'Enter a name for the new resource.');
      return;
    }
    if (tab === 'serverless') {
      addCompute({ name, type: (createType || 'Interactive') as ServerlessType });
    } else if (tab === 'sql-warehouses') {
      addWarehouse({
        name,
        size: createSize,
        clusterType: (createType || 'Serverless') as WarehouseClusterType,
      });
    } else {
      addResource(RESOURCE_TAB_KIND[tab], { name, description: createDescription.trim() });
    }
    setCreateOpen(false);
    toast.success('Created', name);
  };

  const confirmDelete = () => {
    if (!pendingDelete) return;
    deleteCompute(pendingDelete.id);
    toast.success('Deleted serverless compute', pendingDelete.name);
    setPendingDelete(null);
  };

  const detailCompute = detailId ? computes.find((compute) => compute.id === detailId) ?? null : null;
  const detailWarehouse = detailId ? warehouses.find((warehouse) => warehouse.id === detailId) ?? null : null;

  const renderResourceTab = (kind: 'ai-search' | 'apps' | 'lakebase') => {
    const all: SimpleResource[] = kind === 'ai-search' ? searchIndexes : kind === 'apps' ? apps : lakebaseDatabases;
    const copy = EMPTY_TABS[kind];
    return (
      <>
        {all.length === 0 ? (
          <LpEmpty
            title={copy.title}
            description={copy.description}
            actions={
              <Button variant="primary" icon="plus" onClick={openCreate}>
                {copy.action}
              </Button>
            }
          />
        ) : (
          <LpCards>
            {all.map((resource) => (
              <LpCard
                key={resource.id}
                icon="package"
                title={resource.name}
                description={resource.description}
                meta={`${resource.creator} · ${formatDate(resource.createdAt)}`}
              />
            ))}
          </LpCards>
        )}
      </>
    );
  };

  return (
    <ListPage className="db-compute">
      <PageTitle
        title="Compute - Serverless"
        subtitle={
          <>
            Manage serverless compute usage across your workspace.{' '}
            <a
              href="#"
              onClick={(event) => {
                event.preventDefault();
                toast.info('Serverless compute documentation', 'This replica does not link to external documentation.');
              }}
            >
              Learn more
            </a>
          </>
        }
        actions={
          <Button variant="primary" icon="plus" onClick={openCreate}>
            {PRIMARY_ACTION[tab]}
          </Button>
        }
      />

      <LpTabs
        ariaLabel="Compute"
        value={tab}
        onChange={(id) => {
          setTab(id as ComputeTab);
          setPage(1);
        }}
        tabs={SERVERLESS_TABS}
      />

      <div className="db-compute__panel">
        {tab === 'serverless' ? (
          <>
            <LpTable
              ariaLabel="Serverless compute"
              columns={computeColumns}
              rows={pagedComputes}
              getRowKey={(row) => row.id}
              rowActions={rowActions}
              empty={<LpEmpty title="No serverless compute found" />}
            />
            <LpPager
              page={currentPage}
              pageCount={pageCount}
              onPageChange={setPage}
              pageSize={pageSize}
              onPageSizeChange={(size) => {
                setPageSize(size);
                setPage(1);
              }}
            />
          </>
        ) : null}

        {tab === 'sql-warehouses' ? (
          <>
            <LpTable
              ariaLabel="SQL warehouses"
              columns={warehouseColumns}
              rows={pagedWarehouses}
              getRowKey={(row) => row.id}
              empty={<LpEmpty title="No SQL warehouses found" />}
            />
            <LpPager
              page={warehousePage}
              pageCount={warehousePageCount}
              onPageChange={setPage}
              pageSize={pageSize}
              onPageSizeChange={(size) => {
                setPageSize(size);
                setPage(1);
              }}
            />
          </>
        ) : null}

        {tab === 'ai-search' ? renderResourceTab('ai-search') : null}
        {tab === 'apps' ? renderResourceTab('apps') : null}
        {tab === 'lakebase' ? renderResourceTab('lakebase') : null}
      </div>

      <Modal
        open={createOpen}
        onClose={() => setCreateOpen(false)}
        title={PRIMARY_ACTION[tab]}
        width={480}
        footer={
          <>
            <Button onClick={() => setCreateOpen(false)}>Cancel</Button>
            <Button variant="primary" onClick={submitCreate}>
              Create
            </Button>
          </>
        }
      >
        <div className="db-compute__form">
          <Input
            placeholder="Name"
            aria-label="Name"
            value={createName}
            onChange={(event) => setCreateName(event.target.value)}
          />
          {tab === 'serverless' ? (
            <Select
              aria-label="Type"
              value={createType}
              options={[
                { value: 'Interactive', label: 'Interactive' },
                { value: 'Automated', label: 'Automated' },
              ]}
              onChange={setCreateType}
            />
          ) : null}
          {tab === 'sql-warehouses' ? (
            <>
              <Select
                aria-label="Cluster Type"
                value={createType}
                options={[
                  { value: 'Serverless', label: 'Serverless' },
                  { value: 'Pro', label: 'Pro' },
                  { value: 'Classic', label: 'Classic' },
                ]}
                onChange={setCreateType}
              />
              <Select
                aria-label="Size"
                value={createSize}
                options={WAREHOUSE_SIZES.map((size) => ({ value: size, label: size }))}
                onChange={setCreateSize}
              />
            </>
          ) : null}
          {tab === 'ai-search' || tab === 'apps' || tab === 'lakebase' ? (
            <Input
              placeholder="Description"
              aria-label="Description"
              value={createDescription}
              onChange={(event) => setCreateDescription(event.target.value)}
            />
          ) : null}
        </div>
      </Modal>

      <Modal
        open={pendingDelete !== null}
        onClose={() => setPendingDelete(null)}
        title="Delete serverless compute"
        width={480}
        footer={
          <>
            <Button onClick={() => setPendingDelete(null)}>Cancel</Button>
            <Button variant="danger" onClick={confirmDelete}>
              Delete
            </Button>
          </>
        }
      >
        <p>
          Delete <strong>{pendingDelete?.name}</strong>? Existing queries that reference this compute keep
          running until they finish.
        </p>
      </Modal>

      <Drawer
        open={detailCompute !== null || detailWarehouse !== null}
        onClose={() => setDetailId(null)}
        title={detailCompute?.name ?? detailWarehouse?.name}
        width={420}
        footer={<Button onClick={() => setDetailId(null)}>Close</Button>}
      >
        {detailCompute ? (
          <KeyValueList
            items={[
              { label: 'Type', value: detailCompute.type },
              { label: 'Creator', value: detailCompute.creator },
              { label: 'Compute ID', value: detailCompute.id },
              { label: 'Policy', value: detailCompute.policy },
              { label: 'Created', value: formatDate(detailCompute.createdAt) },
              { label: 'Description', value: detailCompute.description },
            ]}
          />
        ) : null}
        {detailWarehouse ? (
          <KeyValueList
            items={[
              { label: 'Size', value: detailWarehouse.size },
              { label: 'Cluster Type', value: detailWarehouse.clusterType },
              { label: 'State', value: STATE_LABEL[detailWarehouse.state] },
              { label: 'Creator', value: detailWarehouse.creator },
              { label: 'Auto stop', value: `${detailWarehouse.autoStopMinutes} minutes` },
              { label: 'Created', value: formatDate(detailWarehouse.createdAt) },
            ]}
          />
        ) : null}
      </Drawer>
    </ListPage>
  );
};
