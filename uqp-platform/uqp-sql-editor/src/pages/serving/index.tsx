import React, { useMemo, useState } from 'react';
import {
  Button,
  Drawer,
  Dropdown,
  Input,
  KeyValueList,
  Menu,
  MenuItem,
  Modal,
  Tag,
  toast,
} from '../../components';
import { Icon } from '../../icons/Icon';
import { copyText, formatNumber, formatRelativeTime } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { CURRENT_USER } from '../../store/seed';
import {
  CellText,
  Chip,
  ChipMenu,
  LinkButton,
  ListPage,
  LpBody,
  LpControls,
  LpEmpty,
  LpMain,
  LpSearch,
  LpTable,
  LpToolbar,
  PageTitle,
  RowLink,
  SectionRow,
  SectionTitle,
  TagList,
  type LpColumn,
  type LpSort,
} from '../shared';
import {
  ENDPOINT_TASKS,
  useServingStore,
  type EndpointState,
  type ServingEndpointRow,
} from './store';
import '../../styles/pages-serving.css';

type OptionalColumnKey =
  | 'servedEntities'
  | 'tags'
  | 'task'
  | 'createdBy'
  | 'modified'
  | 'inferenceTables'
  | 'usageTracking'
  | 'rateLimits';

const OPTIONAL_COLUMNS: Array<{
  key: OptionalColumnKey;
  label: string;
  grow: number;
  defaultVisible: boolean;
}> = [
  { key: 'servedEntities', label: 'Served entities', grow: 220, defaultVisible: true },
  { key: 'tags', label: 'Tags', grow: 180, defaultVisible: true },
  { key: 'task', label: 'Task', grow: 140, defaultVisible: true },
  { key: 'createdBy', label: 'Created by', grow: 200, defaultVisible: true },
  { key: 'modified', label: 'Last modified', grow: 160, defaultVisible: true },
  { key: 'inferenceTables', label: 'Inference tables', grow: 240, defaultVisible: false },
  { key: 'usageTracking', label: 'Usage tracking', grow: 200, defaultVisible: false },
  { key: 'rateLimits', label: 'Rate limits', grow: 180, defaultVisible: false },
];

const STATE_TONE: Record<EndpointState, 'success' | 'danger' | 'warning' | 'neutral'> = {
  Ready: 'success',
  'Not ready': 'danger',
  Updating: 'warning',
  Stopped: 'neutral',
};

const initialColumns = (): Record<OptionalColumnKey, boolean> =>
  OPTIONAL_COLUMNS.reduce(
    (acc, column) => ({ ...acc, [column.key]: column.defaultVisible }),
    {} as Record<OptionalColumnKey, boolean>,
  );

/**
 * Serving（`/ml/endpoints`）。
 *
 * 结构按 `.refs/serving.md` 对齐：H2「Serving endpoints」+ 紧跟的 `Send feedback`、
 * `Create serving endpoint` 主按钮、两条不可关闭的信息横幅、
 * `Owned by me` 过滤片、`Filter serving endpoints by name` 搜索框、右侧 `Select columns` 菜单
 * （8 个可选列，默认勾选前 5 个；`Name` 与 `State` 是固定列），
 * 以及 `Name | State | Served entities | Tags | Task | Created by | Last modified` 表格与空态。
 *
 * 行内 ⋮ 菜单、详情抽屉、创建弹窗与 endpoint 数据都是自行设计的（参考里未采集）。
 */
export const ServingPage: React.FC = () => {
  const endpoints = useServingStore((state) => state.endpoints);
  const createEndpoint = useServingStore((state) => state.createEndpoint);
  const deleteEndpoint = useServingStore((state) => state.deleteEndpoint);
  const navParams = useAppStore((state) => state.navParams);

  const [search, setSearch] = useState(navParams.q ?? '');
  const [ownedByMe, setOwnedByMe] = useState(navParams.filter === 'owned-by-me');
  const [visibleColumns, setVisibleColumns] = useState<Record<OptionalColumnKey, boolean>>(initialColumns);
  const [sort, setSort] = useState<LpSort | null>(null);
  const [detailId, setDetailId] = useState<string | null>(navParams.id ?? null);
  const [createOpen, setCreateOpen] = useState(false);
  const [createName, setCreateName] = useState('');
  const [createTask, setCreateTask] = useState(ENDPOINT_TASKS[0]);
  const [createEntities, setCreateEntities] = useState('');
  const [createTags, setCreateTags] = useState('');
  const [createDescription, setCreateDescription] = useState('');
  const [pendingDelete, setPendingDelete] = useState<string | null>(null);

  const rows = useMemo(() => {
    const term = search.trim().toLowerCase();
    const filtered = endpoints.filter((endpoint) => {
      if (ownedByMe && endpoint.owner !== CURRENT_USER.email) return false;
      if (!term) return true;
      return (
        endpoint.name.toLowerCase().includes(term) ||
        endpoint.task.toLowerCase().includes(term) ||
        endpoint.description.toLowerCase().includes(term) ||
        endpoint.servedEntities.some((entity) => entity.toLowerCase().includes(term)) ||
        endpoint.tags.some((tag) => tag.toLowerCase().includes(term))
      );
    });
    if (!sort) return filtered;
    const direction = sort.direction === 'asc' ? 1 : -1;
    const compare = (a: ServingEndpointRow, b: ServingEndpointRow): number => {
      switch (sort.key) {
        case 'task':
          return a.task.localeCompare(b.task);
        case 'createdBy':
          return a.createdBy.localeCompare(b.createdBy);
        case 'modified':
          return new Date(a.modifiedAt).getTime() - new Date(b.modifiedAt).getTime();
        case 'state':
          return a.state.localeCompare(b.state);
        default:
          return a.name.localeCompare(b.name);
      }
    };
    return [...filtered].sort((a, b) => compare(a, b) * direction);
  }, [endpoints, search, ownedByMe, sort]);

  const columns = useMemo<Array<LpColumn<ServingEndpointRow>>>(() => {
    const list: Array<LpColumn<ServingEndpointRow>> = [
      {
        key: 'name',
        label: 'Name',
        grow: 260,
        sortable: true,
        render: (row) => <RowLink onClick={() => setDetailId(row.id)}>{row.name}</RowLink>,
      },
      {
        key: 'state',
        label: 'State',
        grow: 140,
        sortable: true,
        render: (row) => <Tag tone={STATE_TONE[row.state]}>{row.state}</Tag>,
      },
    ];
    for (const column of OPTIONAL_COLUMNS) {
      if (!visibleColumns[column.key]) continue;
      switch (column.key) {
        case 'servedEntities':
          list.push({
            key: 'servedEntities',
            label: column.label,
            grow: column.grow,
            render: (row) =>
              row.servedEntities.length > 0 ? (
                <TagList tags={row.servedEntities} max={2} />
              ) : (
                <CellText>—</CellText>
              ),
          });
          break;
        case 'tags':
          list.push({
            key: 'tags',
            label: column.label,
            grow: column.grow,
            render: (row) => (row.tags.length > 0 ? <TagList tags={row.tags} max={2} /> : <CellText>—</CellText>),
          });
          break;
        case 'task':
          list.push({
            key: 'task',
            label: column.label,
            grow: column.grow,
            sortable: true,
            render: (row) => <CellText>{row.task}</CellText>,
          });
          break;
        case 'createdBy':
          list.push({
            key: 'createdBy',
            label: column.label,
            grow: column.grow,
            sortable: true,
            render: (row) => <CellText>{row.createdBy}</CellText>,
          });
          break;
        case 'modified':
          list.push({
            key: 'modified',
            label: column.label,
            grow: column.grow,
            sortable: true,
            render: (row) => <CellText>{formatRelativeTime(row.modifiedAt)}</CellText>,
          });
          break;
        case 'inferenceTables':
          list.push({
            key: 'inferenceTables',
            label: column.label,
            grow: column.grow,
            render: (row) =>
              row.inferenceTables.length > 0 ? (
                <TagList tags={row.inferenceTables} max={1} />
              ) : (
                <CellText>—</CellText>
              ),
          });
          break;
        case 'usageTracking':
          list.push({
            key: 'usageTracking',
            label: column.label,
            grow: column.grow,
            align: 'end',
            render: (row) => (
              <CellText title={`${formatNumber(row.usageTracking.requests)} requests`}>
                {formatNumber(row.usageTracking.tokens)}
              </CellText>
            ),
          });
          break;
        case 'rateLimits':
          list.push({
            key: 'rateLimits',
            label: column.label,
            grow: column.grow,
            align: 'end',
            render: (row) => (
              <CellText title={`${formatNumber(row.rateLimits.tpm)} tokens per minute`}>
                {formatNumber(row.rateLimits.rpm)} / min
              </CellText>
            ),
          });
          break;
      }
    }
    return list;
  }, [visibleColumns]);

  const rowMenu = (row: ServingEndpointRow) => (
    <Dropdown
      align="end"
      trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
        <button
          type="button"
          className="db-lp__iconbtn"
          aria-label={`More actions for ${row.name}`}
          aria-expanded={expanded}
          aria-haspopup={haspopup}
        >
          <Icon name="more-vertical" size={16} />
        </button>
      )}
    >
      <Menu>
        <MenuItem label="View details" onSelect={() => setDetailId(row.id)} />
        <MenuItem
          label="Copy endpoint name"
          onSelect={() => {
            void copyText(row.name);
            toast.success('Copied', `${row.name} copied to the clipboard.`);
          }}
        />
        <MenuItem
          label="Delete endpoint"
          danger
          onSelect={() => setPendingDelete(row.id)}
        />
      </Menu>
    </Dropdown>
  );

  const empty =
    endpoints.length === 0 ? (
      <LpEmpty
        title="No endpoints found"
        description={
          <>
            There are no endpoints created yet.{' '}
            <a
              href="#"
              onClick={(event) => {
                event.preventDefault();
                toast.info('Model Serving documentation', 'This replica does not link to external documentation.');
              }}
            >
              Learn more about Model Serving.
            </a>
          </>
        }
        actions={<Button onClick={() => setCreateOpen(true)}>Create an endpoint</Button>}
      />
    ) : (
      <LpEmpty
        title="No endpoints found"
        description="No serving endpoint matches the current search or filters."
      />
    );

  const detail = detailId ? (endpoints.find((endpoint) => endpoint.id === detailId) ?? null) : null;
  const pending = pendingDelete ? (endpoints.find((endpoint) => endpoint.id === pendingDelete) ?? null) : null;

  const submitCreate = () => {
    const name = createName.trim();
    if (!name) {
      toast.warning('Endpoint name is required', 'Enter a name for the serving endpoint.');
      return;
    }
    const splitList = (value: string): string[] =>
      value
        .split(',')
        .map((item) => item.trim())
        .filter(Boolean);
    createEndpoint({
      name,
      task: createTask,
      servedEntities: splitList(createEntities),
      tags: splitList(createTags),
      description: createDescription.trim(),
    });
    setCreateName('');
    setCreateEntities('');
    setCreateTags('');
    setCreateDescription('');
    setCreateOpen(false);
    toast.success('Serving endpoint created', `${name} is being provisioned.`);
  };

  return (
    <ListPage className="db-serving">
      <PageTitle
        title={
          <>
            Serving endpoints{' '}
            <span className="db-serving__feedback">
              <LinkButton onClick={() => toast.info('Send feedback', 'This replica does not submit feedback.')}>
                Send feedback
              </LinkButton>
            </span>
          </>
        }
        actions={
          <Button variant="primary" onClick={() => setCreateOpen(true)}>
            Create serving endpoint
          </Button>
        }
      />

      <div className="db-lp__banner db-serving__banner" role="status">
        <div className="db-lp__banner-body">
          <p>
            Important: Foundation model serving (e.g. GPT 5.2) has moved to Unity Gateway. Click{' '}
            <a
              href="#"
              onClick={(event) => {
                event.preventDefault();
                toast.info('Unity Gateway', 'This replica does not open the legacy serving experience.');
              }}
            >
              here
            </a>{' '}
            to access the legacy experience.
          </p>
          <p>
            New foundation models launched after October 15 will only be available in Unity Gateway.{' '}
            <a
              href="#"
              onClick={(event) => {
                event.preventDefault();
                toast.info('Migration guide', 'This replica does not link to external documentation.');
              }}
            >
              Learn how to migrate.
            </a>
          </p>
        </div>
      </div>

      <LpToolbar className="db-serving__toolbar">
        <Chip label="Owned by me" active={ownedByMe} onClick={() => setOwnedByMe((value) => !value)} />
        <LpSearch
          className="db-serving__search"
          compact
          value={search}
          onChange={setSearch}
          placeholder="Filter serving endpoints by name"
          ariaLabel="Filter serving endpoints by name"
        />
        <span className="db-serving__toolbar-spacer" />
        {/* 原版实测 `aria-haspopup="menu"`（`.refs/serving.md`）：列定制是菜单，不是过滤片的 listbox。 */}
        <ChipMenu label="Select columns" ariaLabel="Select columns" popupRole="menu">
          {OPTIONAL_COLUMNS.map((column) => (
            <MenuItem
              key={column.key}
              checkable
              checked={visibleColumns[column.key]}
              label={column.label}
              closeOnSelect={false}
              onSelect={() =>
                setVisibleColumns((prev) => ({ ...prev, [column.key]: !prev[column.key] }))
              }
            />
          ))}
        </ChipMenu>
      </LpToolbar>

      <LpBody>
        <LpMain>
          <SectionRow>
            <SectionTitle count={rows.length > 0 ? rows.length : undefined}>Serving endpoints</SectionTitle>
            <LpControls>
              <LinkButton onClick={() => toast.info('Send feedback', 'This replica does not submit feedback.')}>
                Send feedback
              </LinkButton>
            </LpControls>
          </SectionRow>

          <LpTable
            ariaLabel="Serving endpoints"
            columns={columns}
            rows={rows}
            getRowKey={(row) => row.id}
            onRowClick={(row) => setDetailId(row.id)}
            rowActions={rowMenu}
            sort={sort}
            onSortChange={setSort}
            empty={empty}
          />
        </LpMain>
      </LpBody>

      <Drawer
        open={detail !== null}
        onClose={() => setDetailId(null)}
        title={detail?.name}
        width={480}
        footer={<Button onClick={() => setDetailId(null)}>Close</Button>}
      >
        {detail ? (
          <div className="db-serving__detail">
            <div>{detail.description}</div>
            <KeyValueList
              items={[
                { label: 'State', value: <Tag tone={STATE_TONE[detail.state]}>{detail.state}</Tag> },
                { label: 'Task', value: detail.task },
                { label: 'Created by', value: detail.createdBy },
                { label: 'Last modified', value: formatRelativeTime(detail.modifiedAt) },
                {
                  label: 'Served entities',
                  value:
                    detail.servedEntities.length > 0 ? (
                      <TagList tags={detail.servedEntities} max={8} />
                    ) : (
                      '—'
                    ),
                },
                { label: 'Tags', value: <TagList tags={detail.tags} max={8} /> },
                {
                  label: 'Inference tables',
                  value:
                    detail.inferenceTables.length > 0 ? (
                      <TagList tags={detail.inferenceTables} max={8} />
                    ) : (
                      '—'
                    ),
                },
                {
                  label: 'Usage tracking',
                  value: `${formatNumber(detail.usageTracking.tokens)} tokens · ${formatNumber(
                    detail.usageTracking.requests,
                  )} requests (7d)`,
                },
                {
                  label: 'Rate limits',
                  value: `${formatNumber(detail.rateLimits.rpm)} requests/min · ${formatNumber(
                    detail.rateLimits.tpm,
                  )} tokens/min`,
                },
              ]}
            />
          </div>
        ) : null}
      </Drawer>

      <Modal
        open={createOpen}
        onClose={() => setCreateOpen(false)}
        title="Create serving endpoint"
        width={560}
        footer={
          <>
            <Button onClick={() => setCreateOpen(false)}>Cancel</Button>
            <Button variant="primary" onClick={submitCreate}>
              Create
            </Button>
          </>
        }
      >
        <div className="db-serving__form">
          <label className="db-serving__field">
            <span>Name</span>
            <Input
              value={createName}
              aria-label="Endpoint name"
              placeholder="my-serving-endpoint"
              onChange={(event) => setCreateName(event.target.value)}
            />
          </label>
          <label className="db-serving__field">
            <span>Task</span>
            <Input
              value={createTask}
              aria-label="Endpoint task"
              placeholder="chat"
              onChange={(event) => setCreateTask(event.target.value)}
            />
          </label>
          <label className="db-serving__field">
            <span>Served entities</span>
            <Input
              value={createEntities}
              aria-label="Served entities"
              placeholder="support-agent, docs-assistant"
              onChange={(event) => setCreateEntities(event.target.value)}
            />
          </label>
          <label className="db-serving__field">
            <span>Tags</span>
            <Input
              value={createTags}
              aria-label="Endpoint tags"
              placeholder="production, chat"
              onChange={(event) => setCreateTags(event.target.value)}
            />
          </label>
          <label className="db-serving__field">
            <span>Description</span>
            <Input
              value={createDescription}
              aria-label="Endpoint description"
              placeholder="What this endpoint serves"
              onChange={(event) => setCreateDescription(event.target.value)}
            />
          </label>
        </div>
      </Modal>

      <Modal
        open={pending !== null}
        onClose={() => setPendingDelete(null)}
        title="Delete serving endpoint"
        width={480}
        footer={
          <>
            <Button onClick={() => setPendingDelete(null)}>Cancel</Button>
            <Button
              variant="danger"
              onClick={() => {
                if (pending) {
                  deleteEndpoint(pending.id);
                  toast.success('Serving endpoint deleted', `${pending.name} was removed.`);
                }
                setPendingDelete(null);
              }}
            >
              Delete
            </Button>
          </>
        }
      >
        <div className="db-serving__confirm">
          Delete <strong>{pending?.name}</strong>? Entities served by this endpoint stop working immediately.
        </div>
      </Modal>
    </ListPage>
  );
};
