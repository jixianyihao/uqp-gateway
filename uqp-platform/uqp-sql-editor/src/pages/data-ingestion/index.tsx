import React, { useId, useMemo, useRef, useState } from 'react';
import { Button, Dropdown, Input, KeyValueList, Modal, Popover, Tag, toast, type TagTone } from '../../components';
import { Icon } from '../../icons/Icon';
import { formatRelativeTime } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import {
  CellText,
  LinkButton,
  ListPage,
  LpBody,
  LpCard,
  LpCards,
  LpEmpty,
  LpMain,
  LpSection,
  LpSectionHead,
  LpTable,
  LpTabs,
  LpToolbar,
  PageTitle,
  RowIconButton,
  RowLink,
  SectionTitle,
  type LpColumn,
} from '../shared';
import {
  FILE_ENTRIES,
  SOURCE_OPTIONS,
  useDataIngestionStore,
  type Connection,
  type Connector,
  type ConnectorBadge,
  type PipelineRunStatus,
} from './store';
import '../../styles/pages-data-ingestion.css';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

type TabId = 'add-data' | 'connections';

/** 连接器徽标配色（`Genie Code` / `Preview`）。 */
const BADGE_TONE: Record<ConnectorBadge, TagTone> = {
  'genie-code': 'purple',
  preview: 'lemon',
};

/** 管道运行状态配色。 */
const STATUS_TONE: Record<PipelineRunStatus, TagTone> = {
  Succeeded: 'success',
  Running: 'accent',
  Failed: 'danger',
  Pending: 'warning',
  Cancelled: 'neutral',
  Starting: 'teal',
  Stopped: 'neutral',
};

/**
 * Data Ingestion（`/ingestion`）。
 *
 * 结构按 `.refs/data-ingestion.md` 对齐：标题 + 右上 `Send feedback`、两个标签页
 * （Add data / Connections & Pipelines）。Add data 标签页是引导文案 + 带 `Show suggestions`
 * 的搜索框、`Files` 分区的两张入口卡、`Databricks connectors` 分区的连接器卡片网格；
 * Connections & Pipelines 标签页是 `Source` 多选列表 + `Filter connections` 输入框
 * 和连接表格。
 */
export const DataIngestionPage: React.FC = () => {
  const connectors = useDataIngestionStore((state) => state.connectors);
  const connections = useDataIngestionStore((state) => state.connections);
  const runPipeline = useDataIngestionStore((state) => state.runPipeline);
  const navParams = useAppStore((state) => state.navParams);

  const [tab, setTab] = useState<TabId>(() => (navParams.filter === 'connections' ? 'connections' : 'add-data'));
  const [search, setSearch] = useState(() => navParams.q ?? '');
  const [suggestOpen, setSuggestOpen] = useState(false);
  const [sourceFilter, setSourceFilter] = useState<string[]>([]);
  const [filterText, setFilterText] = useState('');
  const [detailId, setDetailId] = useState<string | null>(navParams.id ?? null);

  const searchAnchorRef = useRef<HTMLDivElement | null>(null);
  const suggestListId = useId();

  /* ---------------- Add data：搜索与过滤 ---------------- */

  const term = search.trim().toLowerCase();

  const visibleFiles = useMemo(
    () =>
      FILE_ENTRIES.filter(
        (file) =>
          !term || file.title.toLowerCase().includes(term) || file.description.toLowerCase().includes(term),
      ),
    [term],
  );

  const visibleConnectors = useMemo(
    () => connectors.filter((connector) => !term || connector.name.toLowerCase().includes(term)),
    [connectors, term],
  );

  /** `Show suggestions` 列表：空搜索时给出默认推荐，搜索时给出命中的条目。 */
  const suggestions = useMemo(() => {
    const names = term
      ? [...visibleFiles.map((file) => file.title), ...visibleConnectors.map((connector) => connector.name)]
      : [...FILE_ENTRIES.map((file) => file.title), ...connectors.slice(0, 6).map((connector) => connector.name)];
    return names.slice(0, 8);
  }, [term, visibleFiles, visibleConnectors, connectors]);

  /* ---------------- Connections & Pipelines：过滤 ---------------- */

  const filteredConnections = useMemo(() => {
    const query = filterText.trim().toLowerCase();
    return connections.filter((connection) => {
      if (sourceFilter.length > 0 && !sourceFilter.includes(connection.source)) return false;
      if (!query) return true;
      return (
        connection.name.toLowerCase().includes(query) || connection.source.toLowerCase().includes(query)
      );
    });
  }, [connections, sourceFilter, filterText]);

  const toggleSource = (source: string) =>
    setSourceFilter((prev) => (prev.includes(source) ? prev.filter((item) => item !== source) : [...prev, source]));

  /* ---------------- 连接表格 ---------------- */

  const columns = useMemo<Array<LpColumn<Connection>>>(
    () => [
      {
        key: 'name',
        label: 'Connection',
        grow: 220,
        render: (row) => <RowLink onClick={() => setDetailId(row.id)}>{row.name}</RowLink>,
      },
      {
        key: 'source',
        label: 'Source',
        grow: 180,
        render: (row) => <CellText>{row.source}</CellText>,
      },
      {
        key: 'pipelines',
        label: 'Pipelines',
        grow: 100,
        align: 'end',
        render: (row) => <CellText>{row.pipelines}</CellText>,
      },
      {
        key: 'tables',
        label: 'Tables',
        grow: 100,
        align: 'end',
        render: (row) => <CellText>{row.tables}</CellText>,
      },
      {
        key: 'status',
        label: 'Pipeline run status',
        grow: 170,
        render: (row) => (
          <Tag tone={STATUS_TONE[row.pipelineRunStatus]}>{row.pipelineRunStatus}</Tag>
        ),
      },
      {
        key: 'sync',
        label: 'Most recent sync',
        grow: 170,
        render: (row) => <CellText>{formatRelativeTime(row.mostRecentSync)}</CellText>,
      },
    ],
    [],
  );

  const detail = detailId ? (connections.find((connection) => connection.id === detailId) ?? null) : null;

  const connectorCard = (connector: Connector) => (
    <LpCard
      key={connector.id}
      title={connector.name}
      meta={connector.provider}
      badge={connector.badge ? <Tag tone={BADGE_TONE[connector.badge]}>{connector.badge === 'genie-code' ? 'Genie Code' : 'Preview'}</Tag> : null}
      onClick={() =>
        toast.info(
          connector.name,
          'Setting up a connector is not available in this replica of the Databricks workspace.',
        )
      }
    />
  );

  const addDataEmpty = (
    <LpEmpty
      title="No data sources found"
      description="No data source matches your search. Try a different term or clear the search box."
    />
  );

  const connectionsEmpty = (
    <LpEmpty
      title="No connections found"
      description="Connections you create to ingest data will appear here."
    />
  );

  return (
    <ListPage>
      <PageTitle
        title="Data Ingestion"
        actions={
          <LinkButton
            onClick={() => toast.info('Send feedback', 'This replica does not submit feedback.')}
          >
            Send feedback
          </LinkButton>
        }
      />

      <LpTabs
        ariaLabel="Data ingestion"
        value={tab}
        onChange={(id) => setTab(id as TabId)}
        tabs={[
          { id: 'add-data', label: 'Add data' },
          { id: 'connections', label: 'Connections & Pipelines' },
        ]}
      />

      <LpBody>
        <LpMain>
          {tab === 'add-data' ? (
            <>
              <p className="db-data-ingestion-intro">
                Get started by connecting to a data source or uploading a local file.
              </p>

              <div className="db-data-ingestion-search" ref={searchAnchorRef}>
                <Icon name="search" />
                <input
                  value={search}
                  placeholder="Search data sources"
                  aria-label="Search data sources"
                  role="combobox"
                  aria-expanded={suggestOpen}
                  aria-controls={suggestOpen ? suggestListId : undefined}
                  aria-autocomplete="list"
                  onChange={(event) => setSearch(event.target.value)}
                  onKeyDown={(event) => {
                    if (event.key === 'ArrowDown' || event.key === 'Enter') {
                      event.preventDefault();
                      setSuggestOpen(true);
                    }
                  }}
                />
                <button
                  type="button"
                  className="db-data-ingestion-search__suggest"
                  aria-label="Show suggestions"
                  aria-haspopup="listbox"
                  aria-expanded={suggestOpen}
                  onClick={() => setSuggestOpen((value) => !value)}
                >
                  Show suggestions
                </button>
              </div>

              <Popover
                open={suggestOpen}
                anchor={searchAnchorRef.current}
                side="bottom"
                align="start"
                offset={4}
                matchWidth
                className="db-data-ingestion-suggestions"
              >
                <div
                  id={suggestListId}
                  role="listbox"
                  aria-label="Show suggestions"
                  className="db-data-ingestion-suggestions__list"
                >
                  {suggestions.length === 0 ? (
                    <div className="db-data-ingestion-suggestions__empty">No suggestions</div>
                  ) : (
                    suggestions.map((name) => (
                      <div
                        key={name}
                        role="option"
                        aria-selected={name === search}
                        tabIndex={0}
                        className="db-data-ingestion-suggestions__option"
                        onClick={() => {
                          setSearch(name);
                          setSuggestOpen(false);
                        }}
                        onKeyDown={(event) => {
                          if (event.key === 'Enter' || event.key === ' ') {
                            event.preventDefault();
                            setSearch(name);
                            setSuggestOpen(false);
                          }
                        }}
                      >
                        <Icon name="search" size={12} />
                        <span className="db-data-ingestion-suggestions__label">{name}</span>
                      </div>
                    ))
                  )}
                </div>
              </Popover>

              {visibleFiles.length > 0 ? (
                <LpSection>
                  <LpSectionHead>
                    <SectionTitle>Files</SectionTitle>
                  </LpSectionHead>
                  <LpCards className="db-data-ingestion-files">
                    {visibleFiles.map((file) => (
                      <LpCard
                        key={file.id}
                        icon={file.id === 'file-create-or-modify-table' ? 'table-import' : 'upload'}
                        title={file.title}
                        description={file.description}
                        onClick={() =>
                          toast.info(
                            file.title,
                            'This replica does not open the file upload flow.',
                          )
                        }
                      />
                    ))}
                  </LpCards>
                </LpSection>
              ) : null}

              <LpSection>
                <LpSectionHead>
                  <SectionTitle>Databricks connectors</SectionTitle>
                </LpSectionHead>
                {visibleConnectors.length === 0 ? (
                  addDataEmpty
                ) : (
                  <LpCards>{visibleConnectors.map(connectorCard)}</LpCards>
                )}
              </LpSection>
            </>
          ) : (
            <>
              <LpToolbar>
                <Dropdown
                  align="start"
                  menuClassName="db-data-ingestion-panel"
                  trigger={({ 'aria-expanded': expanded }) => (
                    <button
                      type="button"
                      className={cx('db-chip', 'db-chip--menu', sourceFilter.length > 0 && 'db-chip--active')}
                      aria-label={`Source, multiselectable, ${sourceFilter.length} options selected`}
                      aria-haspopup="listbox"
                      aria-expanded={expanded}
                    >
                      <span>Source</span>
                      <Icon name="chevron-down" />
                    </button>
                  )}
                >
                  <div
                    role="listbox"
                    aria-multiselectable="true"
                    aria-label="Source"
                    className="db-data-ingestion-listbox"
                  >
                    {SOURCE_OPTIONS.map((source) => {
                      const selected = sourceFilter.includes(source);
                      return (
                        <div
                          key={source}
                          role="option"
                          aria-selected={selected}
                          tabIndex={0}
                          className={cx(
                            'db-data-ingestion-option',
                            selected && 'db-data-ingestion-option--selected',
                          )}
                          onClick={() => toggleSource(source)}
                          onKeyDown={(event) => {
                            if (event.key === 'Enter' || event.key === ' ') {
                              event.preventDefault();
                              toggleSource(source);
                            }
                          }}
                        >
                          <span className="db-data-ingestion-option__box">
                            {selected ? <Icon name="check" size={12} strokeWidth={2} /> : null}
                          </span>
                          <span className="db-data-ingestion-option__label">{source}</span>
                        </div>
                      );
                    })}
                  </div>
                </Dropdown>

                <span className="db-data-ingestion-toolbar-spacer" />

                <div className="db-data-ingestion-filter">
                  <Input
                    icon="search"
                    placeholder="Filter connections"
                    aria-label="Filter connections"
                    value={filterText}
                    onChange={(event) => setFilterText(event.target.value)}
                  />
                </div>
              </LpToolbar>

              <LpTable
                ariaLabel="Connections and pipelines"
                columns={columns}
                rows={filteredConnections}
                getRowKey={(row) => row.id}
                headerActions={<span>Actions</span>}
                rowActions={(row) => (
                  <>
                    <RowIconButton
                      icon="play"
                      label="Run pipeline"
                      onClick={() => {
                        runPipeline(row.id);
                        toast.info(`Pipeline started for ${row.name}`);
                      }}
                    />
                    <RowIconButton
                      icon="eye"
                      label="View connection details"
                      onClick={() => setDetailId(row.id)}
                    />
                  </>
                )}
                empty={connectionsEmpty}
              />
            </>
          )}
        </LpMain>
      </LpBody>

      <Modal
        open={detail !== null}
        onClose={() => setDetailId(null)}
        title={detail?.name}
        width={560}
        footer={<Button onClick={() => setDetailId(null)}>Close</Button>}
      >
        {detail ? (
          <KeyValueList
            items={[
              { label: 'Source', value: detail.source },
              { label: 'Pipelines', value: String(detail.pipelines) },
              { label: 'Tables', value: String(detail.tables) },
              {
                label: 'Pipeline run status',
                value: <Tag tone={STATUS_TONE[detail.pipelineRunStatus]}>{detail.pipelineRunStatus}</Tag>,
              },
              { label: 'Most recent sync', value: formatRelativeTime(detail.mostRecentSync) },
            ]}
          />
        ) : null}
      </Modal>
    </ListPage>
  );
};
