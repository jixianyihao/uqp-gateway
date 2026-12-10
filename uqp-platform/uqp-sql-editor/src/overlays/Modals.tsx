import React, { useEffect, useState } from 'react';
import {
  Alert,
  Button,
  Field,
  Input,
  KeyValueList,
  Modal,
  Select,
  Switch,
  Tag,
  Textarea,
  toast,
} from '../components';
import { copyText, formatDateTime, formatRelativeTime } from '../lib/format';
import { nextScheduleRun, useAppStore } from '../store/appStore';
import { CURRENT_USER } from '../store/seed';
import type { QuerySchedule } from '../store/types';

interface BaseModalProps {
  onClose: () => void;
}

const SaveAsModal: React.FC<{ tabId: string; onClose: () => void }> = ({ tabId, onClose }) => {
  const tabs = useAppStore((s) => s.tabs);
  const queries = useAppStore((s) => s.queries);
  const saveTabAs = useAppStore((s) => s.saveTabAs);
  const tab = tabs.find((item) => item.id === tabId);
  const [name, setName] = useState(tab?.title === 'Untitled query' ? '' : (tab?.title ?? ''));
  const [description, setDescription] = useState('');
  const duplicate = queries.some((query) => query.name.toLowerCase() === name.trim().toLowerCase());

  return (
    <Modal
      open
      onClose={onClose}
      title="Save query"
      footer={
        <>
          <Button onClick={onClose}>Cancel</Button>
          <Button
            variant="primary"
            icon="save"
            disabled={!name.trim() || duplicate}
            onClick={() => saveTabAs(tabId, name.trim(), description.trim())}
          >
            Save
          </Button>
        </>
      }
    >
      <div className="db-form-stack">
        <Field
          label="Name"
          required
          error={duplicate ? 'A query with this name already exists.' : undefined}
        >
          <Input
            autoFocus
            value={name}
            placeholder="Query name"
            aria-label="Query name"
            onChange={(event) => setName(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === 'Enter' && name.trim() && !duplicate) saveTabAs(tabId, name.trim(), description.trim());
            }}
          />
        </Field>
        <Field label="Description" hint="Optional. Shown in the Queries list and the query details panel.">
          <Textarea
            value={description}
            placeholder="What does this query answer?"
            aria-label="Description"
            onChange={(event) => setDescription(event.target.value)}
          />
        </Field>
        <div className="muted" style={{ fontSize: 12 }}>
          Saved to /Users/{CURRENT_USER.email}/Queries
        </div>
      </div>
    </Modal>
  );
};

const TIMEZONES = [
  'UTC',
  'America/Los_Angeles',
  'America/New_York',
  'Europe/London',
  'Europe/Berlin',
  'Asia/Shanghai',
  'Asia/Singapore',
  'Asia/Tokyo',
];

const ScheduleModal: React.FC<{ tabId: string; onClose: () => void }> = ({ tabId, onClose }) => {
  const tabs = useAppStore((s) => s.tabs);
  const queries = useAppStore((s) => s.queries);
  const setQuerySchedule = useAppStore((s) => s.setQuerySchedule);
  const setModal = useAppStore((s) => s.setModal);
  const tab = tabs.find((item) => item.id === tabId);
  const query = tab?.queryId ? queries.find((item) => item.id === tab.queryId) : undefined;

  const [cadence, setCadence] = useState<QuerySchedule['cadence']>(query?.schedule?.cadence ?? 'daily');
  const [time, setTime] = useState(query?.schedule?.time ?? '08:00');
  const [timezone, setTimezone] = useState(query?.schedule?.timezone ?? 'UTC');
  const [paused, setPaused] = useState(query?.schedule?.paused ?? false);

  if (!tab) return null;

  if (!query) {
    return (
      <Modal
        open
        onClose={onClose}
        title="Schedule"
        footer={
          <>
            <Button onClick={onClose}>Cancel</Button>
            <Button variant="primary" icon="save" onClick={() => setModal({ type: 'save-as', tabId })}>
              Save query
            </Button>
          </>
        }
      >
        <Alert tone="info" title="Save the query first">
          Schedules belong to a saved query. Save this query, then add a schedule.
        </Alert>
      </Modal>
    );
  }

  const save = () => {
    setQuerySchedule(query.id, { cadence, time, timezone, paused, nextRunAt: nextScheduleRun(cadence) });
    toast.success(paused ? 'Schedule paused' : 'Schedule saved', `${query.name} · ${cadence} at ${time} ${timezone}`);
    onClose();
  };

  return (
    <Modal
      open
      onClose={onClose}
      title={`Schedule · ${query.name}`}
      footer={
        <>
          {query.schedule ? (
            <Button
              variant="danger"
              icon="trash"
              onClick={() => {
                setQuerySchedule(query.id, null);
                toast.info('Schedule removed', query.name);
                onClose();
              }}
            >
              Remove schedule
            </Button>
          ) : (
            <span />
          )}
          <Button onClick={onClose}>Cancel</Button>
          <Button variant="primary" icon="calendar" onClick={save}>
            Save schedule
          </Button>
        </>
      }
      footerBetween={Boolean(query.schedule)}
    >
      <div className="db-form-stack">
        <Field label="Frequency">
          <Select
            aria-label="Frequency"
            value={cadence}
            options={[
              { value: 'hourly', label: 'Hourly' },
              { value: 'daily', label: 'Daily' },
              { value: 'weekly', label: 'Weekly' },
            ]}
            onChange={(value) => setCadence(value as QuerySchedule['cadence'])}
          />
        </Field>
        <div className="db-form-grid">
          <Field label="Time">
            <Input type="time" value={time} aria-label="Time" onChange={(event) => setTime(event.target.value)} />
          </Field>
          <Field label="Timezone">
            <Select
              aria-label="Timezone"
              value={timezone}
              options={TIMEZONES.map((zone) => ({ value: zone, label: zone }))}
              onChange={setTimezone}
            />
          </Field>
        </div>
        <Switch checked={paused} onChange={setPaused} label="Pause this schedule" />
        <div className="muted" style={{ fontSize: 12 }}>
          {paused ? 'The query will not run until the schedule is resumed.' : `Next run ${formatRelativeTime(nextScheduleRun(cadence))}.`}
        </div>
      </div>
    </Modal>
  );
};

interface SharePerson {
  email: string;
  permission: 'Can view' | 'Can run' | 'Can edit';
}

const ShareModal: React.FC<{ tabId: string; onClose: () => void }> = ({ tabId, onClose }) => {
  const tabs = useAppStore((s) => s.tabs);
  const queries = useAppStore((s) => s.queries);
  const setModal = useAppStore((s) => s.setModal);
  const tab = tabs.find((item) => item.id === tabId);
  const query = tab?.queryId ? queries.find((item) => item.id === tab.queryId) : undefined;
  const [people, setPeople] = useState<SharePerson[]>([
    { email: query?.owner ?? CURRENT_USER.email, permission: 'Can edit' },
  ]);
  const [invite, setInvite] = useState('');
  const [permission, setPermission] = useState<SharePerson['permission']>('Can run');
  const [workspaceAccess, setWorkspaceAccess] = useState<'none' | 'view' | 'run'>('view');

  useEffect(() => {
    if (query) setPeople([{ email: query.owner, permission: 'Can edit' }]);
  }, [query]);

  if (!tab) return null;

  if (!query) {
    return (
      <Modal
        open
        onClose={onClose}
        title="Share"
        footer={
          <>
            <Button onClick={onClose}>Cancel</Button>
            <Button variant="primary" icon="save" onClick={() => setModal({ type: 'save-as', tabId })}>
              Save query
            </Button>
          </>
        }
      >
        <Alert tone="info" title="Save the query first">
          Sharing works on saved queries. Save this query to get a link and permissions.
        </Alert>
      </Modal>
    );
  }

  const link = `${window.location.origin}/editor/queries/${query.id}`;

  return (
    <Modal
      open
      onClose={onClose}
      title={`Share · ${query.name}`}
      footer={
        <>
          <Button
            icon="copy"
            onClick={() => {
              void copyText(link);
              toast.success('Link copied', link);
            }}
          >
            Copy link
          </Button>
          <Button variant="primary" onClick={onClose}>
            Done
          </Button>
        </>
      }
    >
      <div className="db-form-stack">
        <Field label="Link">
          <Input value={link} readOnly aria-label="Query link" onFocus={(event) => event.currentTarget.select()} />
        </Field>

        <Field label="Workspace access">
          <Select
            aria-label="Workspace access"
            value={workspaceAccess}
            options={[
              { value: 'none', label: 'Only people added below' },
              { value: 'view', label: 'Everyone in the workspace can view' },
              { value: 'run', label: 'Everyone in the workspace can run' },
            ]}
            onChange={(value) => setWorkspaceAccess(value as 'none' | 'view' | 'run')}
          />
        </Field>

        <Field label="Add people">
          <div className="row gap-2">
            <Input
              value={invite}
              placeholder="email@example.com"
              aria-label="Email address"
              onChange={(event) => setInvite(event.target.value)}
            />
            <div style={{ width: 140 }}>
              <Select
                aria-label="Permission"
                value={permission}
                options={[
                  { value: 'Can view', label: 'Can view' },
                  { value: 'Can run', label: 'Can run' },
                  { value: 'Can edit', label: 'Can edit' },
                ]}
                onChange={(value) => setPermission(value as SharePerson['permission'])}
              />
            </div>
            <Button
              disabled={!invite.trim()}
              onClick={() => {
                setPeople((current) => [...current, { email: invite.trim(), permission }]);
                setInvite('');
                toast.success('Invitation sent', invite.trim());
              }}
            >
              Add
            </Button>
          </div>
        </Field>

        <div>
          {people.map((person, index) => (
            <div key={`${person.email}-${index}`} className="row gap-2" style={{ padding: '6px 0' }}>
              <span className="truncate" style={{ flex: '1 1 auto' }}>
                {person.email}
                {index === 0 ? <Tag tone="neutral">Owner</Tag> : null}
              </span>
              {index === 0 ? (
                <span className="muted">Can edit</span>
              ) : (
                <div style={{ width: 140 }}>
                  <Select
                    size="small"
                    aria-label={`Permission for ${person.email}`}
                    value={person.permission}
                    options={[
                      { value: 'Can view', label: 'Can view' },
                      { value: 'Can run', label: 'Can run' },
                      { value: 'Can edit', label: 'Can edit' },
                    ]}
                    onChange={(value) =>
                      setPeople((current) =>
                        current.map((item, i) => (i === index ? { ...item, permission: value as SharePerson['permission'] } : item)),
                      )
                    }
                  />
                </div>
              )}
              {index === 0 ? null : (
                <Button
                  size="small"
                  variant="ghost"
                  icon="close"
                  aria-label={`Remove ${person.email}`}
                  onClick={() => setPeople((current) => current.filter((_, i) => i !== index))}
                />
              )}
            </div>
          ))}
        </div>
      </div>
    </Modal>
  );
};

const RenameQueryModal: React.FC<{ queryId: string; onClose: () => void }> = ({ queryId, onClose }) => {
  const queries = useAppStore((s) => s.queries);
  const updateQuery = useAppStore((s) => s.updateQuery);
  const query = queries.find((item) => item.id === queryId);
  const [name, setName] = useState(query?.name ?? '');
  if (!query) return null;
  const duplicate = queries.some((item) => item.id !== queryId && item.name.toLowerCase() === name.trim().toLowerCase());
  return (
    <Modal
      open
      onClose={onClose}
      title="Rename query"
      footer={
        <>
          <Button onClick={onClose}>Cancel</Button>
          <Button
            variant="primary"
            disabled={!name.trim() || duplicate}
            onClick={() => {
              updateQuery(query.id, { name: name.trim() });
              toast.success('Query renamed', name.trim());
              onClose();
            }}
          >
            Rename
          </Button>
        </>
      }
    >
      <Field label="Name" required error={duplicate ? 'A query with this name already exists.' : undefined}>
        <Input autoFocus value={name} aria-label="Query name" onChange={(event) => setName(event.target.value)} />
      </Field>
    </Modal>
  );
};

const DeleteQueryModal: React.FC<{ queryId: string; onClose: () => void }> = ({ queryId, onClose }) => {
  const queries = useAppStore((s) => s.queries);
  const deleteQuery = useAppStore((s) => s.deleteQuery);
  const query = queries.find((item) => item.id === queryId);
  if (!query) return null;
  return (
    <Modal
      open
      onClose={onClose}
      title="Delete query"
      footer={
        <>
          <Button onClick={onClose}>Cancel</Button>
          <Button
            variant="danger"
            icon="trash"
            onClick={() => {
              deleteQuery(query.id);
              toast.success('Query deleted', query.name);
              onClose();
            }}
          >
            Delete
          </Button>
        </>
      }
    >
      <p>
        Delete <strong>{query.name}</strong>? This removes the query, its version history and its workspace file. Open tabs
        keep their SQL as an untitled query.
      </p>
    </Modal>
  );
};

const QueryDetailsModal: React.FC<{ queryId: string; onClose: () => void }> = ({ queryId, onClose }) => {
  const queries = useAppStore((s) => s.queries);
  const warehouses = useAppStore((s) => s.warehouses);
  const openQueryInTab = useAppStore((s) => s.openQueryInTab);
  const query = queries.find((item) => item.id === queryId);
  if (!query) return null;
  const warehouse = warehouses.find((item) => item.id === query.warehouseId);
  return (
    <Modal
      open
      onClose={onClose}
      title={query.name}
      width={640}
      footer={
        <>
          <Button onClick={onClose}>Close</Button>
          <Button
            variant="primary"
            icon="terminal"
            onClick={() => {
              openQueryInTab(query.id);
              onClose();
            }}
          >
            Open in SQL editor
          </Button>
        </>
      }
    >
      <div className="db-form-stack">
        {query.description ? <p>{query.description}</p> : null}
        <KeyValueList
          items={[
            { label: 'Owner', value: query.owner },
            { label: 'Catalog', value: query.catalog },
            { label: 'Schema', value: query.schema },
            { label: 'Warehouse', value: warehouse?.name ?? '—' },
            { label: 'Created', value: formatDateTime(query.createdAt) },
            { label: 'Updated', value: formatRelativeTime(query.updatedAt) },
            { label: 'Runs', value: String(query.runCount) },
            { label: 'Versions', value: String(query.versions.length) },
            {
              label: 'Schedule',
              value: query.schedule ? `${query.schedule.cadence} at ${query.schedule.time} ${query.schedule.timezone}` : 'Not scheduled',
            },
            {
              label: 'Tags',
              value: query.tags.length ? (
                <span className="row gap-1" style={{ flexWrap: 'wrap' }}>
                  {query.tags.map((tag) => (
                    <Tag key={tag} tone="indigo">
                      {tag}
                    </Tag>
                  ))}
                </span>
              ) : (
                '—'
              ),
            },
          ]}
        />
        <pre className="db-genie__sql" style={{ maxHeight: 260, overflow: 'auto' }}>
          {query.sql}
        </pre>
      </div>
    </Modal>
  );
};

const SHORTCUTS: Array<{ group: string; items: Array<[string, string]> }> = [
  {
    group: 'Query',
    items: [
      ['Run query', 'Ctrl+Enter'],
      ['Cancel running query', 'Ctrl+Enter (while running)'],
      ['Save query', 'Ctrl+S'],
      ['Generate SQL with Genie Code', 'Ctrl+I'],
      ['Format query', 'Edit › Format query'],
    ],
  },
  {
    group: 'Panels',
    items: [
      ['Catalog panel', 'Ctrl+Alt+C'],
      ['Workspace panel', 'Ctrl+Alt+E'],
      ['Parameters panel', 'Ctrl+Alt+R'],
      ['Toggle navigation', 'Ctrl+Alt+S'],
      ['Command palette', 'Ctrl+Shift+P'],
      ['Global search', 'Ctrl+P'],
    ],
  },
  {
    group: 'Tabs and views',
    items: [
      ['Close current tab', 'Ctrl+Alt+W'],
      ['Switch to recent tab', 'Ctrl+E'],
      ['Add split view', 'Ctrl+Alt+\\'],
      ['Find in editor', 'Ctrl+F'],
      ['Toggle comment', 'Ctrl+/'],
    ],
  },
];

const ShortcutsModal: React.FC<BaseModalProps> = ({ onClose }) => (
  <Modal
    open
    onClose={onClose}
    title="Keyboard shortcuts"
    width={520}
    footer={
      <Button variant="primary" onClick={onClose}>
        Done
      </Button>
    }
  >
    <table className="db-shortcut-table">
      <tbody>
        {SHORTCUTS.map((section) => (
          <React.Fragment key={section.group}>
            <tr>
              <td colSpan={2} className="db-shortcut-group">
                {section.group}
              </td>
            </tr>
            {section.items.map(([label, keys]) => (
              <tr key={label}>
                <td>{label}</td>
                <td>
                  <span className="db-kbd">{keys}</span>
                </td>
              </tr>
            ))}
          </React.Fragment>
        ))}
      </tbody>
    </table>
  </Modal>
);

const FeedbackModal: React.FC<BaseModalProps> = ({ onClose }) => {
  const [kind, setKind] = useState('feedback');
  const [message, setMessage] = useState('');
  return (
    <Modal
      open
      onClose={onClose}
      title="Send feedback"
      footer={
        <>
          <Button onClick={onClose}>Cancel</Button>
          <Button
            variant="primary"
            icon="send"
            disabled={!message.trim()}
            onClick={() => {
              toast.success('Thanks for the feedback', 'It was recorded locally in this mock.');
              onClose();
            }}
          >
            Send
          </Button>
        </>
      }
    >
      <div className="db-form-stack">
        <Field label="Type">
          <Select
            aria-label="Feedback type"
            value={kind}
            options={[
              { value: 'feedback', label: 'General feedback' },
              { value: 'bug', label: 'Bug report' },
              { value: 'feature', label: 'Feature request' },
            ]}
            onChange={setKind}
          />
        </Field>
        <Field label="Message" required>
          <Textarea
            autoFocus
            value={message}
            placeholder="What worked well? What was confusing?"
            aria-label="Message"
            onChange={(event) => setMessage(event.target.value)}
          />
        </Field>
      </div>
    </Modal>
  );
};

/** 全局弹窗：按 store.modal 的类型渲染。仓库与工作区文件类弹窗由对应页面自行实现。 */
export const Modals: React.FC = () => {
  const modal = useAppStore((s) => s.modal);
  const setModal = useAppStore((s) => s.setModal);
  const close = () => setModal(null);
  if (!modal) return null;
  switch (modal.type) {
    case 'save-as':
      return <SaveAsModal tabId={modal.tabId} onClose={close} />;
    case 'schedule':
      return <ScheduleModal tabId={modal.tabId} onClose={close} />;
    case 'share':
      return <ShareModal tabId={modal.tabId} onClose={close} />;
    case 'rename-query':
      return <RenameQueryModal queryId={modal.queryId} onClose={close} />;
    case 'delete-query':
      return <DeleteQueryModal queryId={modal.queryId} onClose={close} />;
    case 'query-details':
      return <QueryDetailsModal queryId={modal.queryId} onClose={close} />;
    case 'keyboard-shortcuts':
      return <ShortcutsModal onClose={close} />;
    case 'feedback':
      return <FeedbackModal onClose={close} />;
    default:
      return null;
  }
};
