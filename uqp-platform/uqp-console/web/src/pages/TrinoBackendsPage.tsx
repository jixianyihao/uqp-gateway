import React, { useCallback, useEffect, useId, useState } from 'react';
import { api, ApiError, reportError } from '../api/client';
import { DataTable, type Column } from '../components/DataTable';
import { Field, FormSheet, NumberInput, parseNumText, validateNum } from '../components/FormFields';
import {
  Attention,
  Btn,
  EmptyState,
  ErrorBlock,
  LoadingBlock,
  NameCell,
  PageLayout,
  RowActions,
  Section,
  Status,
  type AttentionItem,
} from '../components/Primitives';
import { MoreMenu } from '../components/Tip';
import { crumbsFor } from '../lib/nav';
import { enc, hashFor } from '../lib/url';
import { confirmAction, effect, openPanel, toast, type SheetContext } from '../store/appStore';

const NAME_RE = /^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$/;
const GROUP_RE = /^[A-Za-z0-9_.-]{1,64}$/;
const URL_RE = /^https?:\/\/[^\s/?#]+(:\d+)?(\/\S*)?$/;

interface TrinoBackend {
  name: string;
  proxyTo?: string;
  externalUrl?: string | null;
  routingGroup?: string;
  active?: boolean;
}

interface ResourceGroupBrief {
  name: string;
  trinoGroup?: string | null;
}

interface BackendsData {
  backends: TrinoBackend[];
  groups: ResourceGroupBrief[];
}

export interface TrinoBackendsPageProps {
  embedded?: boolean;
  onChanged?: () => void;
}

const groupOf = (b: TrinoBackend): string => b.routingGroup || '';
const isHandled = (e: unknown): boolean => Boolean(e && typeof e === 'object' && 'handled' in e && (e as ApiError).handled);

function usedByMap(groups: ResourceGroupBrief[]): Map<string, string[]> {
  const m = new Map<string, string[]>();
  for (const rg of groups) {
    const g = rg.trinoGroup;
    if (!g) continue;
    const list = m.get(g) || [];
    list.push(rg.name);
    m.set(g, list);
  }
  return m;
}

function lastActiveWarning(b: TrinoBackend, data: BackendsData): string | null {
  if (!b.active) return null;
  const g = groupOf(b);
  const others = data.backends.filter((x) => x.name !== b.name && groupOf(x) === g && x.active);
  if (others.length) return null;
  const rgs = usedByMap(data.groups).get(g) || [];
  return rgs.length
    ? `它是路由组 ${g} 里最后一个启用的 Trino Engine，资源组 ${rgs.join('、')} 的 Trino 查询会失败。`
    : `它是路由组 ${g} 里最后一个启用的 Trino Engine。`;
}

async function setActive(b: TrinoBackend, active: boolean, data: BackendsData, reload: () => void): Promise<void> {
  const ok = active
    ? await confirmAction({
        title: `启用 Trino Engine ${b.name}？`,
        message: `路由组 ${groupOf(b)} 会开始往它发新查询。请先确认它能正常接查询。`,
        confirmText: '启用',
        danger: false,
      })
    : await confirmAction({
        title: `停用 Trino Engine ${b.name}？`,
        message: [
          `路由组 ${groupOf(b)} 不再往它发新查询；正在跑的查询不受影响。`,
          lastActiveWarning(b, data),
        ].filter(Boolean) as string[],
        confirmText: '停用',
      });
  if (!ok) return;
  try {
    await api.post(`/api/v1/trino-backends/${enc(b.name)}/${active ? 'activate' : 'deactivate'}`);
    toast(effect(active ? '已启用' : '已停用'));
    reload();
  } catch (e) {
    reportError(e);
  }
}

async function removeBackend(
  b: TrinoBackend,
  data: BackendsData,
  reload: () => void,
  sheet?: SheetContext,
): Promise<void> {
  const ok = await confirmAction({
    title: `删除 Trino Engine ${b.name}？`,
    message: [
      `不能恢复，路由组 ${groupOf(b)} 不再往它发新查询；正在跑的查询不受影响。`,
      lastActiveWarning(b, data),
    ].filter(Boolean) as string[],
    confirmText: '删除',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/trino-backends/${enc(b.name)}`);
    if (sheet) {
      sheet.markClean();
      sheet.close();
    }
    toast(effect('已删除'));
    reload();
  } catch (e) {
    reportError(e);
  }
}

const BackendFormBody: React.FC<{
  backend: TrinoBackend | null;
  data: BackendsData;
  reload: () => void;
  sheet: SheetContext;
}> = ({ backend: b, data, reload, sheet }) => {
  const isNew = !b;
  const listId = useId();
  const nameId = useId();
  const proxyId = useId();
  const extId = useId();
  const rgId = useId();
  const memId = useId();

  const existingNames = new Set(data.backends.map((x) => x.name));
  const groups = [
    ...new Set([...data.backends.map(groupOf), ...data.groups.map((g) => g.trinoGroup || '')].filter(Boolean)),
  ].sort();

  const [name, setName] = useState('');
  const [proxyTo, setProxyTo] = useState(b ? b.proxyTo || '' : '');
  const [externalUrl, setExternalUrl] = useState(b && b.externalUrl !== b.proxyTo ? b.externalUrl || '' : '');
  const [routingGroup, setRoutingGroup] = useState(b ? groupOf(b) : groups[0] || '');
  const [active, setActive] = useState(b ? Boolean(b.active) : true);
  const [memoryMb, setMemoryMb] = useState('');
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  const clearErr = (k: string) => {
    if (errors[k]) setErrors((prev) => ({ ...prev, [k]: null }));
  };

  const validate = () => {
    const next: Record<string, string | null> = {};
    if (isNew) {
      const n = name.trim();
      if (!n) next.name = '请填写这一项。';
      else if (!NAME_RE.test(n)) {
        next.name = '以字母或数字开头，只能用字母、数字、下划线和短横线（不能有点），最多 64 个字符。';
      } else if (existingNames.has(n)) {
        next.name = '这个名称已经有了，请直接编辑它。';
      }
    }
    const p = proxyTo.trim();
    if (!p) next.proxyTo = '请填写这一项。';
    else if (!URL_RE.test(p)) next.proxyTo = '请填 http:// 或 https:// 开头的地址。';

    const ext = externalUrl.trim();
    if (ext && !URL_RE.test(ext)) next.externalUrl = '请填 http:// 或 https:// 开头的地址，或留空。';

    const rg = routingGroup.trim();
    if (!rg) next.routingGroup = '请填写这一项。';
    else if (!GROUP_RE.test(rg)) next.routingGroup = '只能用字母、数字、点、下划线和短横线。';

    if (isNew) {
      const mv = parseNumText(memoryMb, true);
      const mErr = validateNum(mv, { integer: true, min: 1, required: false });
      if (mErr) next.memoryMb = mErr;
    }

    setErrors(next);
    return { fieldErrors: next };
  };

  const handleSubmit = async () => {
    const mv = isNew ? parseNumText(memoryMb, true) : null;
    await api.put('/api/v1/trino-backends', {
      name: isNew ? name.trim() : b.name,
      proxyTo: proxyTo.trim(),
      externalUrl: externalUrl.trim() || null,
      routingGroup: routingGroup.trim(),
      active,
      ...(isNew && mv ? { memoryMb: mv } : {}),
    });
    reload();
  };

  const renderedErrorFields = new Set([
    'proxyTo',
    'externalUrl',
    'routingGroup',
    ...(isNew ? ['name', 'memoryMb'] : []),
  ]);

  return (
    <FormSheet
      sheet={sheet}
      fieldForCode={{ ENVIRONMENT_TAKEN: 'proxyTo', ENVIRONMENT_CHANGED: 'proxyTo', TRINO_UNREACHABLE: 'proxyTo' }}
      remove={isNew ? null : { label: '删除 Trino Engine', onClick: () => void removeBackend(b, data, reload, sheet) }}
      onValidate={validate}
      onApiFieldError={(f, msg) => {
        if (!renderedErrorFields.has(f)) return false;
        setErrors((prev) => ({ ...prev, [f]: msg }));
        return true;
      }}
      onSubmit={handleSubmit}
    >
      {isNew ? (
        <Field
          label="名称"
          htmlFor={nameId}
          required
          hint="字母或数字开头，最多 64 位；建好后不能改"
          error={errors.name}
          name="name"
        >
          <input
            id={nameId}
            type="text"
            className="input"
            maxLength={64}
            placeholder="比如 trino-bi-1"
            autoComplete="off"
            aria-invalid={errors.name ? 'true' : undefined}
            value={name}
            onChange={(e) => {
              setName(e.target.value);
              clearErr('name');
            }}
          />
        </Field>
      ) : null}

      <Field label="内部接入地址" htmlFor={proxyId} required error={errors.proxyTo} name="proxyTo">
        <input
          id={proxyId}
          type="text"
          className="input input-wide"
          maxLength={512}
          placeholder="http://trino-bi-1.trino.svc.cluster.local:8080"
          autoComplete="off"
          aria-invalid={errors.proxyTo ? 'true' : undefined}
          value={proxyTo}
          onChange={(e) => {
            setProxyTo(e.target.value);
            clearErr('proxyTo');
          }}
        />
      </Field>

      <Field label="外部访问地址（可选）" htmlFor={extId} error={errors.externalUrl} name="externalUrl">
        <input
          id={extId}
          type="text"
          className="input input-wide"
          maxLength={512}
          placeholder="留空则同内部接入地址"
          autoComplete="off"
          aria-invalid={errors.externalUrl ? 'true' : undefined}
          value={externalUrl}
          onChange={(e) => {
            setExternalUrl(e.target.value);
            clearErr('externalUrl');
          }}
        />
      </Field>

      <datalist id={listId}>
        {groups.map((g) => (
          <option key={g} value={g} />
        ))}
      </datalist>

      <Field label="Trino 路由组" htmlFor={rgId} required error={errors.routingGroup} name="routingGroup">
        <input
          id={rgId}
          type="text"
          className="input"
          list={listId}
          maxLength={64}
          placeholder="选已有的或填新的"
          autoComplete="off"
          aria-invalid={errors.routingGroup ? 'true' : undefined}
          value={routingGroup}
          onChange={(e) => {
            setRoutingGroup(e.target.value);
            clearErr('routingGroup');
          }}
        />
      </Field>

      <Field name="active">
        <label className="choice">
          <input type="checkbox" checked={active} onChange={(e) => setActive(e.target.checked)} />
          <span>启用</span>
        </label>
      </Field>

      {isNew ? (
        <Field
          label="可用内存"
          htmlFor={memId}
          hint="用于生成保护上限建议值，可留空"
          error={errors.memoryMb}
          name="memoryMb"
        >
          <NumberInput
            id={memId}
            value={memoryMb}
            onChange={(raw) => {
              setMemoryMb(raw);
              clearErr('memoryMb');
            }}
            placeholder=""
            suffix="MB"
          />
        </Field>
      ) : null}
    </FormSheet>
  );
};

function openBackendPanel(b: TrinoBackend | null, data: BackendsData, reload: () => void): void {
  const isNew = !b;
  openPanel({
    title: isNew ? '添加 Trino Engine' : `编辑 Trino Engine ${b.name}`,
    subtitle: isNew ? null : `路由组 ${groupOf(b)} · ${b.active ? '启用' : '停用'}`,
    render: (sheet) => <BackendFormBody backend={b} data={data} reload={reload} sheet={sheet} />,
  });
}

const TrinoBackendsPage: React.FC<TrinoBackendsPageProps> = ({ embedded = false, onChanged }) => {
  const [data, setData] = useState<BackendsData | null>(null);
  const [error, setError] = useState<unknown>(null);

  const load = useCallback(async () => {
    setError(null);
    try {
      const [tb, rg] = await Promise.all([
        api.get('/api/v1/trino-backends'),
        api.get('/api/v1/resource-groups').catch((e: unknown) => {
          if (isHandled(e)) throw e;
          return null;
        }),
      ]);
      setData({
        backends: ((tb && tb.backends) || []) as TrinoBackend[],
        groups: ((rg && rg.resourceGroups) || []) as ResourceGroupBrief[],
      });
    } catch (e) {
      if (!isHandled(e)) setError(e);
    }
  }, []);

  useEffect(() => {
    void load();
  }, [load]);

  const handleMutated = useCallback(() => {
    void load();
    onChanged?.();
  }, [load, onChanged]);

  const addBtn = (
    <Btn kind="primary" disabled={!data} onClick={() => data && openBackendPanel(null, data, handleMutated)}>
      添加 Trino Engine
    </Btn>
  );

  let content: React.ReactNode;
  if (error) {
    content = <ErrorBlock err={error} retry={() => void load()} what="Trino Engine 列表" />;
  } else if (!data) {
    content = <LoadingBlock />;
  } else {
    const byGroup = new Map<string, TrinoBackend[]>();
    for (const b of data.backends) {
      const g = groupOf(b);
      const list = byGroup.get(g) || [];
      list.push(b);
      byGroup.set(g, list);
    }
    const usedBy = usedByMap(data.groups);
    const items: AttentionItem[] = [];
    const unset = data.groups.filter((rg) => !rg.trinoGroup).map((rg) => rg.name);
    if (unset.length) {
      items.push({
        level: 'error',
        text: `资源组 ${unset.join('、')} 没选 Trino 路由组，Trino 查询会被拒绝`,
        action: { label: '去资源组', href: hashFor('resources', { tab: 'groups' }) },
      });
    }
    if (data.backends.length) {
      for (const [g, rgs] of usedBy) {
        const list = byGroup.get(g) || [];
        if (!list.some((b) => b.active)) {
          items.push({
            level: 'error',
            text: `路由组 ${g} ${list.length ? '没有启用的 Trino Engine' : '还没有 Trino Engine'}，资源组 ${rgs.join('、')} 的 Trino 查询会失败`,
          });
        }
      }
    }

    const columns: Column<TrinoBackend>[] = [
      {
        label: 'Trino Engine',
        render: (b) => (
          <NameCell
            name={b.name}
            onOpen={() => openBackendPanel(b, data, handleMutated)}
            ariaLabel={`编辑 Trino Engine ${b.name}`}
          />
        ),
      },
      {
        label: '内部接入地址',
        render: (b) => <span className="break">{b.proxyTo || '—'}</span>,
      },
      {
        label: '外部访问地址',
        priority: 3,
        render: (b) =>
          !b.externalUrl || b.externalUrl === b.proxyTo ? (
            <span className="muted nowrap">同内部接入地址</span>
          ) : (
            <span className="break">{b.externalUrl}</span>
          ),
      },
      {
        label: '状态',
        render: (b) => (b.active ? <Status kind="ok">启用</Status> : <Status kind="off">停用</Status>),
      },
    ];

    content = (
      <>
        <Attention items={items} />
        {!data.backends.length ? (
          <EmptyState message="还没有 Trino Engine，Trino 查询会失败。" />
        ) : (
          [...byGroup.keys()].sort().map((g) => {
            const list = byGroup.get(g) || [];
            const activeCount = list.filter((b) => b.active).length;
            const rgs = usedBy.get(g) || [];
            const noteNode: React.ReactNode =
              rgs.length > 3 ? (
                <span className="muted" title={`使用该路由组的资源组：${rgs.join('、')}`}>
                  {`${list.length} 个 Trino Engine，${activeCount} 个启用 · ${rgs.length} 个资源组在用（${rgs.slice(0, 3).join('、')} 等）`}
                </span>
              ) : (
                `${list.length} 个 Trino Engine，${activeCount} 个启用 · ${rgs.length ? `资源组 ${rgs.join('、')} 在用` : '还没有资源组在用'}`
              );
            return (
              <Section key={g} title={`路由组 ${g}`} note={noteNode}>
                <DataTable
                  caption={`路由组 ${g} 的 Trino Engine`}
                  rows={list}
                  rowKey={(b) => b.name}
                  columns={columns}
                  actions={(b) => (
                    <RowActions>
                      <Btn
                        kind="text"
                        ariaLabel={`编辑 Trino Engine ${b.name}`}
                        onClick={() => openBackendPanel(b, data, handleMutated)}
                      >
                        编辑
                      </Btn>
                      <MoreMenu
                        ariaLabel={`Trino Engine ${b.name} 的更多操作`}
                        items={[
                          b.active
                            ? { label: '停用', onClick: () => void setActive(b, false, data, handleMutated) }
                            : { label: '启用', onClick: () => void setActive(b, true, data, handleMutated) },
                          { label: '删除', danger: true, onClick: () => void removeBackend(b, data, handleMutated) },
                        ]}
                      />
                    </RowActions>
                  )}
                />
              </Section>
            );
          })
        )}
      </>
    );
  }

  if (embedded) {
    return (
      <Section title="Trino Engine" note="按路由组登记 Trino Engine。" actions={addBtn}>
        {content}
      </Section>
    );
  }

  return (
    <PageLayout
      title="Trino Engine"
      desc="按路由组登记 Trino Engine。"
      crumbs={crumbsFor('trino-backends')}
      actions={addBtn}
    >
      {content}
    </PageLayout>
  );
};

export default TrinoBackendsPage;
