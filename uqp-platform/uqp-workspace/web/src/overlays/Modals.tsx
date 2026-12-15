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
import { getWorkspaceBackend } from '../api/backend';
import { httpWorkspaceBackend } from '../api/httpBackend';
import { QueryScheduleModal, ScheduleSummary } from '../features/scheduling/QueryScheduleModal';
import type { AclEntry } from '../api/WorkspaceBackend';
import { copyText, formatDateTime, formatRelativeTime } from '../lib/format';
import { buildRouteHash } from '../lib/router';
import { queryContextChanged, queryWarehouse } from '../store/savedQueries';
import { nextScheduleRun, useAppStore } from '../store/appStore';
import { CURRENT_USER } from '../store/seed';
import type { QuerySchedule, SavedQuery } from '../store/types';

interface BaseModalProps {
  onClose: () => void;
}

const CADENCE_CN: Record<QuerySchedule['cadence'], string> = {
  hourly: '每小时',
  daily: '每天',
  weekly: '每周',
};

const SaveAsModal: React.FC<{ tabId: string; onClose: () => void }> = ({ tabId, onClose }) => {
  const tabs = useAppStore((s) => s.tabs);
  const queries = useAppStore((s) => s.queries);
  const userAccount = useAppStore((s) => s.userAccount);
  const saveTabAs = useAppStore((s) => s.saveTabAs);
  const tab = tabs.find((item) => item.id === tabId);
  const [name, setName] = useState(tab?.title === '未命名查询' || tab?.title === '新建查询' ? '' : (tab?.title ?? ''));
  const [description, setDescription] = useState('');
  const duplicate = queries.some((query) => query.name.toLowerCase() === name.trim().toLowerCase());

  return (
    <Modal
      open
      onClose={onClose}
      title="保存查询"
      footer={
        <>
          <Button onClick={onClose}>取消</Button>
          <Button
            variant="primary"
            icon="save"
            disabled={!name.trim() || duplicate}
            onClick={() => saveTabAs(tabId, name.trim(), description.trim())}
          >
            保存
          </Button>
        </>
      }
    >
      <div className="db-form-stack">
        <Field label="查询名称" required error={duplicate ? '已存在同名查询，请更换名称。' : undefined}>
          <Input
            autoFocus
            value={name}
            placeholder="请输入查询名称"
            aria-label="查询名称"
            onChange={(event) => setName(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === 'Enter' && name.trim() && !duplicate) saveTabAs(tabId, name.trim(), description.trim());
            }}
          />
        </Field>
        <Field label="说明" hint="选填，将展示在已保存查询列表与右侧查询详情中。">
          <Textarea
            value={description}
            placeholder="补充查询用途、统计口径或使用说明"
            aria-label="查询说明"
            onChange={(event) => setDescription(event.target.value)}
          />
        </Field>
        <div className="muted" style={{ fontSize: 12 }}>
          保存路径：/个人目录/{userAccount || CURRENT_USER.account}/我的查询
        </div>
      </div>
    </Modal>
  );
};

const TIMEZONES = ['Asia/Shanghai', 'UTC', 'Asia/Singapore', 'Asia/Tokyo'];

const ScheduleModal: React.FC<{ tabId: string; onClose: () => void }> = ({ tabId, onClose }) => {
  const tabs = useAppStore((s) => s.tabs);
  const queries = useAppStore((s) => s.queries);
  const warehouses = useAppStore((s) => s.warehouses);
  const setQuerySchedule = useAppStore((s) => s.setQuerySchedule);
  const setModal = useAppStore((s) => s.setModal);
  const tab = tabs.find((item) => item.id === tabId);
  const query = tab?.queryId ? queries.find((item) => item.id === tab.queryId) : undefined;

  const [cadence, setCadence] = useState<QuerySchedule['cadence']>(query?.schedule?.cadence ?? 'daily');
  const [time, setTime] = useState(query?.schedule?.time ?? '08:00');
  const [timezone, setTimezone] = useState(query?.schedule?.timezone ?? 'Asia/Shanghai');
  const [paused, setPaused] = useState(query?.schedule?.paused ?? false);

  if (!tab) return null;

  if (!query) {
    return (
      <Modal
        open
        onClose={onClose}
        title="定时调度"
        footer={
          <>
            <Button onClick={onClose}>取消</Button>
            <Button variant="primary" icon="save" onClick={() => setModal({ type: 'save-as', tabId })}>
              先保存查询
            </Button>
          </>
        }
      >
        <Alert tone="info" title="请先保存查询">
          定时调度需绑定已保存查询。请先保存当前 SQL，再配置调度计划。
        </Alert>
      </Modal>
    );
  }

  if (getWorkspaceBackend().mode === 'http') {
    return (
      <QueryScheduleModal
        key={JSON.stringify([query.tenantId, query.id, query.updatedAt])}
        query={query}
        unsaved={tab.sql !== query.sql || queryContextChanged(tab, query, warehouses)}
        onClose={onClose}
      />
    );
  }

  // The local demo store does not have a scheduler.
  const save = () => {
    setQuerySchedule(query.id, { cadence, time, timezone, paused, nextRunAt: nextScheduleRun(cadence) });
    toast.success(paused ? '调度已暂停' : '调度已保存', `${query.name} · ${CADENCE_CN[cadence]} ${time}（${timezone}）`);
    onClose();
  };

  return (
    <Modal
      open
      onClose={onClose}
      title={`定时调度 · ${query.name}`}
      footer={
        <>
          {query.schedule ? (
            <Button
              variant="danger"
              icon="trash"
              onClick={() => {
                setQuerySchedule(query.id, null);
                toast.info('已移除调度', query.name);
                onClose();
              }}
            >
              移除调度
            </Button>
          ) : (
            <span />
          )}
          <Button onClick={onClose}>取消</Button>
          <Button variant="primary" icon="calendar" onClick={() => void save()}>
            保存调度
          </Button>
        </>
      }
      footerBetween={Boolean(query.schedule)}
    >
      <div className="db-form-stack">
        <Field label="执行频率">
          <Select
            aria-label="执行频率"
            value={cadence}
            options={[
              { value: 'hourly', label: '每小时' },
              { value: 'daily', label: '每天' },
              { value: 'weekly', label: '每周' },
            ]}
            onChange={(value) => setCadence(value as QuerySchedule['cadence'])}
          />
        </Field>
        <div className="db-form-grid">
          <Field label="触发时间">
            <Input type="time" value={time} aria-label="触发时间" onChange={(event) => setTime(event.target.value)} />
          </Field>
          <Field label="时区">
            <Select
              aria-label="时区"
              value={timezone}
              options={TIMEZONES.map((zone) => ({ value: zone, label: zone === 'Asia/Shanghai' ? '东八区（Asia/Shanghai）' : zone }))}
              onChange={setTimezone}
            />
          </Field>
        </div>
        <Switch checked={paused} onChange={setPaused} label="暂停该定时调度" />
        <div className="muted" style={{ fontSize: 12 }}>
          {paused ? '调度已暂停，恢复前不会自动触发。' : `预计下次执行：${formatRelativeTime(nextScheduleRun(cadence))}。`}
        </div>
      </div>
    </Modal>
  );
};

interface SharePerson {
  account: string;
  permission: '只读查看' | '允许运行' | '允许编辑';
}

const ShareModal: React.FC<{ tabId: string; onClose: () => void }> = ({ tabId, onClose }) => {
  const tabs = useAppStore((s) => s.tabs);
  const queries = useAppStore((s) => s.queries);
  const tenantId = useAppStore((s) => s.tenantId);
  const userAccount = useAppStore((s) => s.userAccount);
  const setModal = useAppStore((s) => s.setModal);
  const tab = tabs.find((item) => item.id === tabId);
  const query = tab?.queryId ? queries.find((item) => item.id === tab.queryId) : undefined;

  if (!tab) return null;
  if (!query) {
    return (
      <Modal
        open
        onClose={onClose}
        title="分享查询"
        footer={
          <>
            <Button onClick={onClose}>取消</Button>
            <Button variant="primary" icon="save" onClick={() => setModal({ type: 'save-as', tabId })}>
              先保存查询
            </Button>
          </>
        }
      >
        <Alert tone="info" title="请先保存查询">
          仅已保存查询支持生成分享链接与配置同租户协作权限。
        </Alert>
      </Modal>
    );
  }

  return <QueryShare key={JSON.stringify([tenantId, userAccount, query.id, query.owner])}
    query={query} tenantId={tenantId} onClose={onClose} />;
};

interface ShareProps extends BaseModalProps {
  query: Pick<SavedQuery, 'id' | 'name' | 'owner'>;
  tenantId: string;
}

const CopyShareLink = ({ link }: { link: string }) => (
  <Button icon="copy" onClick={() => {
    void copyText(link);
    toast.success('已复制分享链接', link);
  }}>
    复制链接
  </Button>
);

type QueryAcl = 'loading' | 'failed' | AclEntry[];

const QueryShare: React.FC<ShareProps> = (props) => {
  const [acl, setAcl] = useState<QueryAcl>(() => getWorkspaceBackend().mode === 'http' ? 'loading' : []);
  const id = props.query.id;
  useEffect(() => {
    if (acl !== 'loading') return;
    let active = true;
    void httpWorkspaceBackend.listQueryAcl(id).then(
      (entries) => { if (active) setAcl(entries); },
      () => { if (active) setAcl('failed'); },
    );
    return () => { active = false; };
  }, [id, acl]);

  return <QueryShareDialog {...props} acl={acl} retry={() => setAcl('loading')} />;
};

// The editor can replace every grant. Do not mount it until the current query has a complete ACL.
export const QueryShareDialog: React.FC<ShareProps & { acl: QueryAcl; retry: () => void }> = ({ acl, retry, ...props }) => {
  const link = `${window.location.origin}${window.location.pathname}${buildRouteHash('sql-editor', { id: props.query.id })}`;
  if (Array.isArray(acl)) return <ShareEditor {...props} link={link} entries={acl} />;
  return (
    <Modal open title={`分享 · ${props.query.name}`} onClose={props.onClose}
      footer={<>
        <CopyShareLink link={link} />
        <Button onClick={props.onClose}>取消</Button>
        {acl === 'failed' && <Button variant="primary" onClick={retry}>重新加载</Button>}
      </>}>
      {acl === 'failed'
        ? <Alert tone="error" title="共享权限加载失败">原有权限未更改，请重新加载后再编辑。</Alert>
        : <div role="status">正在加载共享权限…</div>}
    </Modal>
  );
};

const ShareEditor: React.FC<ShareProps & { entries: AclEntry[]; link: string }> = ({ query, tenantId, onClose, entries, link }) => {
  const [people, setPeople] = useState<SharePerson[]>(() => [
    { account: query.owner, permission: '允许编辑' },
    ...entries.filter((e) => e.granteeKind === 'USER' && e.granteeId !== query.owner)
      .map<SharePerson>((e) => ({ account: e.granteeId, permission: e.permission === 'EDIT' ? '允许编辑' : '只读查看' })),
  ]);
  const [invite, setInvite] = useState('');
  const [permission, setPermission] = useState<SharePerson['permission']>('允许运行');
  const [tenantAccess, setTenantAccess] = useState<'none' | 'view' | 'edit'>(() => {
    const tenant = entries.find((e) => e.granteeKind === 'TENANT');
    return tenant ? (tenant.permission === 'EDIT' ? 'edit' : 'view') : 'none';
  });
  const [savingAcl, setSavingAcl] = useState(false);

  const saveShareSettings = async () => {
    if (getWorkspaceBackend().mode !== 'http') {
      onClose();
      return;
    }
    setSavingAcl(true);
    try {
      const entries: AclEntry[] = [];
      if (tenantAccess !== 'none') {
        entries.push({ granteeKind: 'TENANT', granteeId: tenantId, permission: tenantAccess === 'edit' ? 'EDIT' : 'VIEW' });
      }
      for (const person of people.slice(1)) {
        entries.push({
          granteeKind: 'USER',
          granteeId: person.account,
          permission: person.permission === '允许编辑' ? 'EDIT' : 'VIEW',
        });
      }
      await httpWorkspaceBackend.replaceQueryAcl(query.id, entries);
      toast.success('同租户共享权限已保存', '变更已持久化并写入审计日志。');
      onClose();
    } catch (err: unknown) {
      toast.error('保存共享权限失败', err instanceof Error ? err.message : '请稍后重试');
    } finally {
      setSavingAcl(false);
    }
  };

  return (
    <Modal
      open
      onClose={onClose}
      title={`分享 · ${query.name}`}
      footer={
        <>
          <CopyShareLink link={link} />
          <Button variant="primary" loading={savingAcl} onClick={() => void saveShareSettings()}>
            保存并完成
          </Button>
        </>
      }
    >
      <div className="db-form-stack">
        <Field label="访问链接" hint={`仅限所属租户（${tenantId}）内有权限成员打开。`}>
          <Input value={link} readOnly aria-label="查询分享链接" onFocus={(event) => event.currentTarget.select()} />
        </Field>

        <Field label="同租户默认权限">
          <Select
            aria-label="同租户默认权限"
            value={tenantAccess}
            options={[
              { value: 'none', label: '仅下方指定人员可见（私有）' },
              { value: 'view', label: '同租户成员可只读查看与运行（按各自表权限校验）' },
              { value: 'edit', label: '同租户成员可共同编辑与保存版本' },
            ]}
            onChange={(value) => setTenantAccess(value as 'none' | 'view' | 'edit')}
          />
        </Field>

        <Field label="添加同租户协作者">
          <div className="row gap-2">
            <Input
              value={invite}
              placeholder="输入企业账号或工号"
              aria-label="协作者账号"
              onChange={(event) => setInvite(event.target.value)}
            />
            <div style={{ width: 130 }}>
              <Select
                aria-label="协作权限"
                value={permission}
                options={[
                  { value: '只读查看', label: '只读查看' },
                  { value: '允许运行', label: '允许运行' },
                  { value: '允许编辑', label: '允许编辑' },
                ]}
                onChange={(value) => setPermission(value as SharePerson['permission'])}
              />
            </div>
            <Button
              disabled={!invite.trim()}
              onClick={() => {
                setPeople((current) => [...current, { account: invite.trim(), permission }]);
                setInvite('');
                toast.success('已添加协作者', invite.trim());
              }}
            >
              添加
            </Button>
          </div>
        </Field>

        <div>
          {people.map((person, index) => (
            <div key={`${person.account}-${index}`} className="row gap-2" style={{ padding: '6px 0' }}>
              <span className="truncate" style={{ flex: '1 1 auto' }}>
                {person.account}
                {index === 0 ? <Tag tone="neutral">负责人</Tag> : null}
              </span>
              {index === 0 ? (
                <span className="muted">允许编辑</span>
              ) : (
                <div style={{ width: 130 }}>
                  <Select
                    size="small"
                    aria-label={`${person.account} 的权限`}
                    value={person.permission}
                    options={[
                      { value: '只读查看', label: '只读查看' },
                      { value: '允许运行', label: '允许运行' },
                      { value: '允许编辑', label: '允许编辑' },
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
                  aria-label={`移除 ${person.account}`}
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
      title="重命名查询"
      footer={
        <>
          <Button onClick={onClose}>取消</Button>
          <Button
            variant="primary"
            disabled={!name.trim() || duplicate}
            onClick={() => {
              updateQuery(query.id, { name: name.trim() });
              toast.success('已重命名查询', name.trim());
              onClose();
            }}
          >
            确定
          </Button>
        </>
      }
    >
      <Field label="查询名称" required error={duplicate ? '已存在同名查询，请更换名称。' : undefined}>
        <Input autoFocus value={name} aria-label="查询名称" onChange={(event) => setName(event.target.value)} />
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
      title="删除查询"
      footer={
        <>
          <Button onClick={onClose}>取消</Button>
          <Button
            variant="danger"
            icon="trash"
            onClick={() => {
              deleteQuery(query.id);
              toast.success('已删除查询', query.name);
              onClose();
            }}
          >
            确认删除
          </Button>
        </>
      }
    >
      <p>
        确定删除 <strong>{query.name}</strong> 吗？该操作将同时移除其版本历史与工作区文件记录，当前已打开的标签页内容会保留为未命名草稿。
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
  const warehouse = queryWarehouse(query, warehouses);
  return (
    <Modal
      open
      onClose={onClose}
      title={query.name}
      width={640}
      footer={
        <>
          <Button onClick={onClose}>关闭</Button>
          <Button
            variant="primary"
            icon="terminal"
            onClick={() => {
              openQueryInTab(query.id);
              onClose();
            }}
          >
            在 SQL 编辑器中打开
          </Button>
        </>
      }
    >
      <div className="db-form-stack">
        {query.description ? <p>{query.description}</p> : null}
        <KeyValueList
          items={[
            { label: '所属租户', value: query.tenantId },
            { label: '负责人', value: query.owner },
            { label: '数据目录', value: query.catalog },
            { label: '默认库（Schema）', value: query.schema },
            { label: '数据源引擎', value: warehouse ? `[${warehouse.engine}] ${warehouse.name}` : query.engine || '—' },
            { label: '创建时间', value: formatDateTime(query.createdAt) },
            { label: '最近修改', value: formatRelativeTime(query.updatedAt) },
            { label: '累计运行', value: `${query.runCount} 次` },
            { label: '历史版本', value: `${query.versions.length} 个` },
            {
              label: '定时调度',
              value: getWorkspaceBackend().mode === 'http' ? <ScheduleSummary id={query.id} /> : query.schedule ? `${CADENCE_CN[query.schedule.cadence]} ${query.schedule.time}（${query.schedule.timezone}）` : '未配置',
            },
            {
              label: '标签',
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
        <pre className="db-assistant__sql" style={{ maxHeight: 260, overflow: 'auto' }}>
          {query.sql}
        </pre>
      </div>
    </Modal>
  );
};

const SHORTCUTS: Array<{ group: string; items: Array<[string, string]> }> = [
  {
    group: '查询执行',
    items: [
      ['执行查询', 'Ctrl+Enter'],
      ['保存查询', 'Ctrl+S'],
      ['打开 SQL 助手', 'Ctrl+I'],
      ['格式化 SQL', '更多操作 › 编辑 › 格式化 SQL'],
    ],
  },
  {
    group: '面板与导航',
    items: [
      ['数据目录面板', 'Ctrl+Alt+C'],
      ['工作区文件面板', 'Ctrl+Alt+E'],
      ['查询参数面板', 'Ctrl+Alt+R'],
      ['展开 / 折叠侧边栏', 'Ctrl+Alt+S'],
      ['命令面板', 'Ctrl+Shift+P'],
      ['全局搜索', 'Ctrl+P'],
    ],
  },
  {
    group: '标签页与编辑',
    items: [
      ['关闭当前标签页', 'Ctrl+Alt+W'],
      ['切换到最近标签页', 'Ctrl+E'],
      ['开启分屏视图', 'Ctrl+Alt+\\'],
      ['编辑器内查找', 'Ctrl+F'],
      ['切换行注释', 'Ctrl+/'],
    ],
  },
];

const ShortcutsModal: React.FC<BaseModalProps> = ({ onClose }) => (
  <Modal
    open
    onClose={onClose}
    title="快捷键说明"
    width={520}
    footer={
      <Button variant="primary" onClick={onClose}>
        知道了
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
      title="问题反馈"
      footer={
        <>
          <Button onClick={onClose}>取消</Button>
          <Button
            variant="primary"
            icon="send"
            disabled={!message.trim()}
            onClick={() => {
              toast.success('已收到反馈', '平台团队将跟进处理你的建议或问题。');
              onClose();
            }}
          >
            提交
          </Button>
        </>
      }
    >
      <div className="db-form-stack">
        <Field label="反馈类型">
          <Select
            aria-label="反馈类型"
            value={kind}
            options={[
              { value: 'feedback', label: '使用建议' },
              { value: 'bug', label: '缺陷上报' },
              { value: 'feature', label: '新功能需求' },
            ]}
            onChange={setKind}
          />
        </Field>
        <Field label="详细描述" required>
          <Textarea
            autoFocus
            value={message}
            placeholder="请描述遇到的问题、查询编号（queryId）或改进建议…"
            aria-label="反馈内容"
            onChange={(event) => setMessage(event.target.value)}
          />
        </Field>
      </div>
    </Modal>
  );
};

const NewFolderModal: React.FC<{ parentId: string | null; onClose: () => void }> = ({ parentId, onClose }) => {
  const createFolder = useAppStore((s) => s.createFolder);
  const [name, setName] = useState('');
  const submit = async () => {
    const trimmed = name.trim();
    if (!trimmed) return;
    onClose();
    if (await createFolder(parentId, trimmed)) toast.success('已新建工作区文件夹', trimmed);
  };
  return (
    <Modal
      open
      onClose={onClose}
      title="新建工作区文件夹"
      footer={
        <>
          <Button onClick={onClose}>取消</Button>
          <Button variant="primary" icon="folder-plus" disabled={!name.trim()} onClick={submit}>
            创建
          </Button>
        </>
      }
    >
      <Field label="文件夹名称" required>
        <Input
          autoFocus
          value={name}
          placeholder="请输入文件夹名称，例如：经营分析"
          aria-label="文件夹名称"
          onChange={(e) => setName(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === 'Enter' && name.trim()) submit();
          }}
        />
      </Field>
    </Modal>
  );
};

/** 全局弹窗：按 store.modal 的类型渲染。 */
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
    case 'new-folder':
      return <NewFolderModal parentId={modal.parentId} onClose={close} />;
    case 'keyboard-shortcuts':
      return <ShortcutsModal onClose={close} />;
    case 'feedback':
      return <FeedbackModal onClose={close} />;
    default:
      return null;
  }
};
