import React, { useCallback, useEffect, useId, useRef, useState } from 'react';
import { api, ApiError, reportError } from '../api/client';
import { DataTable, type Column } from '../components/DataTable';
import { Field, FormSection, FormSheet, NumberInput, parseNumText, validateNum } from '../components/FormFields';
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
} from '../components/Primitives';
import { MoreMenu, Tip } from '../components/Tip';
import { fmtDateTime, fmtFull, fmtNum, fmtOperator } from '../lib/format';
import { crumbsFor } from '../lib/nav';
import { enc, hashFor, query } from '../lib/url';
import { confirmAction, openPanel, toast, type SheetContext } from '../store/appStore';

const ENV_RE = /^[a-z0-9][_a-z0-9]*$/;

const NUMBER_FIELDS = [
  { key: 'maxConcurrency', head: '同时最多', unit: '个', tip: 'bsConcurrency' },
  { key: 'maxQueued', head: '排队最多', unit: '个', tip: 'bsQueued' },
  { key: 'memoryMb', head: '内存（MB）', unit: 'MB', tip: 'bsMemory' },
  { key: 'weight', head: '权重', unit: '', tip: 'bsWeight' },
] as const;

type NumberFieldKey = (typeof NUMBER_FIELDS)[number]['key'];

const PART_LABEL: Record<string, string> = {
  global: '整个 Trino Engine',
  analytic: '业务查询（调度作业、智能体、人工查询）',
  serving: '在线服务',
  other: '其他',
};

interface BackstopPartDef {
  part: string;
  label?: string;
  root?: boolean;
}

interface BackstopPartValues {
  maxConcurrency?: number | null;
  maxQueued?: number | null;
  memoryMb?: number | null;
  weight?: number | null;
  [key: string]: number | null | undefined;
}

interface BackstopCluster {
  cluster: string;
  routingGroup?: string | null;
  environment?: string | null;
  registered?: boolean;
  active?: boolean;
  sync?: string;
  parts?: Record<string, BackstopPartValues>;
  updatedAt?: string;
  updatedBy?: string;
  unset?: boolean;
}

interface BackstopData {
  parts: BackstopPartDef[];
  unset: BackstopCluster[];
  clusters: BackstopCluster[];
}

export interface TrinoBackstopPageProps {
  embedded?: boolean;
  reloadKey?: number;
  onChanged?: () => void;
}

const isHandled = (e: unknown): boolean => Boolean(e && typeof e === 'object' && 'handled' in e && (e as ApiError).handled);

function renderSyncStatus(sync?: string): React.ReactNode {
  switch (sync) {
    case 'IN_SYNC':
      return <Status kind="ok">保护上限已生效</Status>;
    case 'OUT_OF_SYNC':
      return <Status kind="warn">配置不一致</Status>;
    case 'NOT_WRITTEN':
      return <Status kind="error">未写入 Trino Engine</Status>;
    case 'UNKNOWN':
      return <Status kind="error">无法读取状态</Status>;
    default:
      return sync || '—';
  }
}

async function applyAgain(c: BackstopCluster, reload: () => void): Promise<void> {
  try {
    const r = await api.post(`/api/v1/trino-backstop/${enc(c.cluster)}/apply`);
    const w = (r && r.written) || {};
    toast(w.inserted || w.updated || w.deleted ? '已重新写入，约 1 秒后生效' : 'Trino Engine 配置已一致，无需重复写入');
    reload();
  } catch (e) {
    reportError(e);
    reload();
  }
}

async function removeNumbers(c: BackstopCluster, reload: () => void, sheet?: SheetContext): Promise<void> {
  const ok = await confirmAction({
    title: `清除 ${c.cluster} 的保护上限托管记录？`,
    message: '仅清除控制台中的托管记录，不会影响 Trino Engine 当前运行的配置。',
    confirmText: '清除托管记录',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/trino-backstop/${enc(c.cluster)}`);
    if (sheet) {
      sheet.markClean();
      sheet.close();
    }
    toast('已清除托管记录');
    reload();
  } catch (e) {
    reportError(e);
  }
}

const BackstopFormBody: React.FC<{
  cluster: string;
  current: BackstopCluster | null;
  parts: BackstopPartDef[];
  reload: () => void;
  row: BackstopCluster;
  sheet: SheetContext;
}> = ({ cluster, current, parts, reload, row, sheet }) => {
  const envId = useId();
  const memInputRef = useRef<HTMLDivElement>(null);

  const [environment, setEnvironment] = useState(current?.environment || '');
  const [readingEnv, setReadingEnv] = useState(false);
  const [memoryText, setMemoryText] = useState('');
  const [suggesting, setSuggesting] = useState(false);

  const [values, setValues] = useState<Record<string, string>>(() => {
    const init: Record<string, string> = {};
    for (const p of parts) {
      const n = (current?.parts && current.parts[p.part]) || {};
      for (const f of NUMBER_FIELDS) {
        if (f.key === 'weight' && p.root) continue;
        const name = `parts.${p.part}.${f.key}`;
        const v = n[f.key];
        init[name] = v !== undefined && v !== null ? String(v) : '';
      }
    }
    return init;
  });
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  const clearErr = (k: string) => {
    if (errors[k]) setErrors((prev) => ({ ...prev, [k]: null }));
  };

  const fillNumbers = (suggested: Record<string, BackstopPartValues>) => {
    setValues((prev) => {
      const next = { ...prev };
      for (const p of parts) {
        const src = suggested[p.part];
        if (!src) continue;
        for (const f of NUMBER_FIELDS) {
          if (f.key === 'weight' && p.root) continue;
          const v = src[f.key];
          if (v !== undefined && v !== null) {
            next[`parts.${p.part}.${f.key}`] = String(v);
          }
        }
      }
      return next;
    });
    setErrors((prev) => {
      const next = { ...prev };
      for (const k of Object.keys(next)) {
        if (k.startsWith('parts.')) next[k] = null;
      }
      return next;
    });
  };

  const handleReadEnv = async () => {
    setReadingEnv(true);
    try {
      const r = await api.get(`/api/v1/trino-backstop/${enc(cluster)}/environment`);
      setEnvironment(r.environment || '');
      if (r.existing && !current) fillNumbers(r.existing as Record<string, BackstopPartValues>);
      sheet.markDirty();
      setErrors((prev) => ({ ...prev, environment: null }));
    } catch (e) {
      if (!isHandled(e)) {
        const msg = e instanceof Error ? e.message : '读取失败';
        setErrors((prev) => ({ ...prev, environment: msg }));
      }
    } finally {
      setReadingEnv(false);
    }
  };

  const handleSuggest = async () => {
    const v = parseNumText(memoryText, true);
    if (!v || validateNum(v, { integer: true, min: 1, required: true })) {
      toast('请先填写 Trino Engine 可用内存（MB）。', { kind: 'error' });
      memInputRef.current?.querySelector('input')?.focus();
      return;
    }
    setSuggesting(true);
    try {
      const r = await api.get(`/api/v1/trino-backstop/suggested${query({ memoryMb: v })}`);
      fillNumbers((r.parts || {}) as Record<string, BackstopPartValues>);
      sheet.markDirty();
    } catch (e) {
      reportError(e);
    } finally {
      setSuggesting(false);
    }
  };

  const minFor = (p: BackstopPartDef, key: NumberFieldKey): number =>
    (key === 'maxConcurrency' && p.root) || key === 'memoryMb' || key === 'weight' ? 1 : 0;

  const coreParts = parts.filter((p) => p.part !== 'serving');
  const servingPart = parts.find((p) => p.part === 'serving') || null;
  const hasServingErr = Boolean(
    servingPart && NUMBER_FIELDS.some((f) => Boolean(errors[`parts.${servingPart.part}.${f.key}`])),
  );

  const fallbackServingNum = (key: NumberFieldKey): number => {
    const globalMem = parseNumText(values['parts.global.memoryMb'] || '', true);
    if (key === 'maxConcurrency') return 6;
    if (key === 'maxQueued') return 20;
    if (key === 'memoryMb') return Math.max(1, Math.round(((globalMem && globalMem > 0 ? globalMem : 1024) * 3) / 8));
    return 2;
  };

  const validate = () => {
    const next: Record<string, string | null> = {};
    const envTrim = environment.trim();
    if (!envTrim) next.environment = '请填写这一项。';
    else if (!ENV_RE.test(envTrim)) next.environment = '只能用小写字母、数字和下划线，以字母或数字开头。';

    for (const p of parts) {
      for (const f of NUMBER_FIELDS) {
        if (f.key === 'weight' && p.root) continue;
        const name = `parts.${p.part}.${f.key}`;
        const raw = (values[name] || '').trim();
        // 高级选项中的 serving 层留空时在提交时自动按建议比例补全，不阻断主流程保存
        if (p.part === 'serving' && !raw) continue;
        const num = parseNumText(raw, true);
        const err = validateNum(num, { integer: true, min: minFor(p, f.key), required: true });
        if (err) next[name] = err;
      }
    }
    setErrors(next);
    return { fieldErrors: next };
  };

  const handleSubmit = async () => {
    const partPayload: Record<string, Record<string, number>> = {};
    for (const p of parts) {
      const one: Record<string, number> = {};
      for (const f of NUMBER_FIELDS) {
        if (f.key === 'weight' && p.root) continue;
        const name = `parts.${p.part}.${f.key}`;
        const raw = (values[name] || '').trim();
        const num = p.part === 'serving' && !raw ? fallbackServingNum(f.key) : parseNumText(raw, true);
        if (num !== null && !Number.isNaN(num)) one[f.key] = num;
      }
      partPayload[p.part] = one;
    }
    const body = { environment: environment.trim(), parts: partPayload };
    try {
      const r = await api.put(`/api/v1/trino-backstop/${enc(cluster)}`, body);
      const w = (r && r.written) || {};
      toast(w.inserted || w.updated || w.deleted ? '已保存并写入 Trino Engine，约 1 秒后生效' : '已保存，Trino Engine 配置已一致');
    } catch (e) {
      if (!(e instanceof ApiError) || e.code !== 'BACKSTOP_NOT_APPLIED') throw e;
      toast(e.message, { kind: 'error' });
    }
    reload();
  };

  const validErrorFields = new Set<string>(['environment']);
  for (const p of parts) {
    for (const f of NUMBER_FIELDS) {
      if (f.key === 'weight' && p.root) continue;
      validErrorFields.add(`parts.${p.part}.${f.key}`);
    }
  }

  return (
    <FormSheet
      sheet={sheet}
      doneText={null}
      remove={
        current
          ? { label: '清除托管记录', onClick: () => void removeNumbers(row || { cluster }, reload, sheet) }
          : null
      }
      onValidate={validate}
      onApiFieldError={(f, msg) => {
        if (!validErrorFields.has(f)) return false;
        setErrors((prev) => ({ ...prev, [f]: msg }));
        return true;
      }}
      onSubmit={handleSubmit}
    >
      <Field
        label="环境标识"
        htmlFor={envId}
        required
        hint="与 Trino Engine 配置保持一致，可直接从引擎读取"
        error={errors.environment}
        name="environment"
      >
        <div className="inline-add">
          <input
            id={envId}
            type="text"
            className="input input-short"
            maxLength={128}
            placeholder="例如 trino_bi_1"
            autoComplete="off"
            aria-invalid={errors.environment ? 'true' : undefined}
            value={environment}
            onChange={(e) => {
              setEnvironment(e.target.value);
              clearErr('environment');
            }}
          />
          <Btn disabled={readingEnv} onClick={() => void handleReadEnv()}>
            从 Trino Engine 读取
          </Btn>
        </div>
      </Field>

      <FormSection title="按内存生成建议值" tipKey="suggested" />
      <div className="inline-add" ref={memInputRef}>
        <span className="compound">
          <input
            type="text"
            className="input input-num"
            inputMode="numeric"
            placeholder="例如 409600"
            autoComplete="off"
            value={memoryText}
            aria-label="Trino Engine 可用内存（MB）"
            data-no-dirty="true"
            onChange={(e) => setMemoryText(e.target.value)}
          />
          <span className="suffix">MB</span>
        </span>
        <Btn disabled={suggesting} onClick={() => void handleSuggest()}>
          填充建议值
        </Btn>
      </div>

      <FormSection title="分层上限配置" />
      <div className="grid-form is-wide" style={{ '--cols': 4 } as React.CSSProperties}>
        <span className="gf-head" aria-hidden="true" />
        {NUMBER_FIELDS.map((f) => (
          <span key={f.key} className="gf-head">
            {f.head}
            <Tip helpKey={f.tip} label={`${f.head}说明`} />
          </span>
        ))}
        {coreParts.map((p) => {
          const partLabel = PART_LABEL[p.part] || p.label || p.part;
          const m = /^(.+?)（(.+)）$/.exec(partLabel);
          return (
            <React.Fragment key={p.part}>
              {m ? (
                <span className="gf-label has-tip">
                  {m[1]}
                  <Tip text={`包括${m[2]}`} label={`${m[1]}包括哪些`} />
                </span>
              ) : (
                <span className="gf-label" aria-hidden="true">
                  {partLabel}
                </span>
              )}
              {NUMBER_FIELDS.map((f) => {
                const name = `parts.${p.part}.${f.key}`;
                if (f.key === 'weight' && p.root) {
                  return (
                    <span key={name} className="muted" aria-hidden="true">
                      —
                    </span>
                  );
                }
                const cellId = `bs-${p.part}-${f.key}`;
                return (
                  <Field
                    key={name}
                    label={f.head}
                    labelPrefix={partLabel}
                    labelClass="gf-cell-label"
                    htmlFor={cellId}
                    required
                    error={errors[name]}
                    name={name}
                  >
                    <NumberInput
                      id={cellId}
                      value={values[name] ?? ''}
                      onChange={(raw) => {
                        setValues((prev) => ({ ...prev, [name]: raw }));
                        clearErr(name);
                      }}
                      placeholder=""
                    />
                  </Field>
                );
              })}
            </React.Fragment>
          );
        })}
      </div>

      {servingPart ? (
        <details className="more" open={hasServingErr}>
          <summary>旧版在线入口预留层（兼容配置）</summary>
          <p className="more-hint">
            这里保留旧版预留层配置，留空保存时沿用建议比例。此设置不会部署在线查询网关。
          </p>
          <div className="grid-form is-wide" style={{ '--cols': 4 } as React.CSSProperties}>
            <span className="gf-head" aria-hidden="true" />
            {NUMBER_FIELDS.map((f) => (
              <span key={f.key} className="gf-head">
                {f.head}
              </span>
            ))}
            <span className="gf-label" aria-hidden="true">
              {PART_LABEL[servingPart.part] || servingPart.label || servingPart.part}
            </span>
            {NUMBER_FIELDS.map((f) => {
              const name = `parts.${servingPart.part}.${f.key}`;
              const cellId = `bs-${servingPart.part}-${f.key}`;
              return (
                <Field
                  key={name}
                  label={f.head}
                  labelPrefix={PART_LABEL[servingPart.part] || servingPart.part}
                  labelClass="gf-cell-label"
                  htmlFor={cellId}
                  error={errors[name]}
                  name={name}
                >
                  <NumberInput
                    id={cellId}
                    value={values[name] ?? ''}
                    onChange={(raw) => {
                      setValues((prev) => ({ ...prev, [name]: raw }));
                      clearErr(name);
                    }}
                    placeholder="自动"
                  />
                </Field>
              );
            })}
          </div>
        </details>
      ) : null}
    </FormSheet>
  );
};

function openBackstopPanel(
  cluster: string,
  current: BackstopCluster | null,
  parts: BackstopPartDef[],
  reload: () => void,
  row: BackstopCluster,
): void {
  openPanel({
    title: `${current ? '编辑' : '配置'} ${cluster} 的保护上限`,
    subtitle: row && row.routingGroup ? `路由组 ${row.routingGroup}` : null,
    render: (sheet) => (
      <BackstopFormBody cluster={cluster} current={current} parts={parts} reload={reload} row={row} sheet={sheet} />
    ),
  });
}

const TrinoBackstopPage: React.FC<TrinoBackstopPageProps> = ({ embedded = false, reloadKey = 0, onChanged }) => {
  const [data, setData] = useState<BackstopData | null>(null);
  const [error, setError] = useState<unknown>(null);

  const load = useCallback(async () => {
    setError(null);
    try {
      const res = await api.get('/api/v1/trino-backstop');
      setData({
        parts: ((res && res.parts) || []) as BackstopPartDef[],
        unset: ((res && res.unset) || []) as BackstopCluster[],
        clusters: ((res && res.clusters) || []) as BackstopCluster[],
      });
    } catch (e) {
      if (!isHandled(e)) setError(e);
    }
  }, []);

  useEffect(() => {
    void load();
  }, [load, reloadKey]);

  const handleMutated = useCallback(() => {
    void load();
    onChanged?.();
  }, [load, onChanged]);

  let content: React.ReactNode;
  if (error) {
    content = <ErrorBlock err={error} retry={() => void load()} what="Trino Engine 保护上限" />;
  } else if (!data) {
    content = <LoadingBlock />;
  } else {
    const { parts, unset, clusters } = data;
    if (!clusters.length && !unset.length) {
      content = (
        <EmptyState
          message="还没有 Trino Engine。"
          action={
            embedded ? undefined : (
              <a className="btn btn-primary" href={hashFor('trino-backends')}>
                去添加 Trino Engine
              </a>
            )
          }
        />
      );
    } else {
      const rows: BackstopCluster[] = [
        ...unset.map((u) => ({ ...u, unset: true, registered: true })),
        ...clusters,
      ];
      const open = (c: BackstopCluster) => openBackstopPanel(c.cluster, c.unset ? null : c, parts, handleMutated, c);

      const columns: Column<BackstopCluster>[] = [
        {
          label: 'Trino Engine',
          render: (c) => (
            <NameCell
              name={c.cluster}
              onOpen={() => open(c)}
              ariaLabel={`${c.unset ? '配置' : '编辑'} ${c.cluster} 的保护上限`}
            />
          ),
        },
        {
          label: '路由组',
          render: (c) =>
            c.registered === false ? (
              <span className="muted">未登记 Trino Engine</span>
            ) : (
              <>
                {c.routingGroup || '—'}
                {c.active === false ? <span className="sub">已停用</span> : null}
              </>
            ),
        },
        {
          label: '环境标识',
          priority: 2,
          render: (c) => (c.environment ? <span className="mono">{c.environment}</span> : <span className="muted">—</span>),
        },
        {
          label: '整个 Trino Engine',
          priority: 2,
          render: (c) => {
            const g = c.parts?.global;
            return g ? (
              <span className="nowrap">{`并发 ${fmtNum(g.maxConcurrency)} 个 · 排队 ${fmtNum(g.maxQueued)} 个`}</span>
            ) : (
              <span className="muted">—</span>
            );
          },
        },
        {
          label: '状态',
          render: (c) => (c.unset ? <Status kind="error">未配置</Status> : renderSyncStatus(c.sync)),
        },
        {
          label: '最后修改',
          priority: 3,
          render: (c) =>
            c.updatedAt ? (
              <span className="nowrap" title={fmtFull(c.updatedAt)}>
                {`${fmtDateTime(c.updatedAt)} ${c.updatedBy ? fmtOperator(c.updatedBy) : ''}`.trim()}
              </span>
            ) : (
              <span className="muted">—</span>
            ),
        },
      ];

      content = (
        <>
          <Attention
            items={unset.map((u) => ({
              level: 'error' as const,
              text: `Trino Engine ${u.cluster} 尚未配置保护上限，查询将被拒绝`,
              action: {
                label: '配置',
                onClick: () => openBackstopPanel(u.cluster, null, parts, handleMutated, u),
              },
            }))}
          />
          <DataTable
            caption="Trino Engine 保护上限"
            rows={rows}
            rowKey={(c) => c.cluster}
            columns={columns}
            actions={(c) =>
              c.unset ? (
                <Btn kind="text" ariaLabel={`配置 ${c.cluster} 的保护上限`} onClick={() => open(c)}>
                  配置
                </Btn>
              ) : (
                <RowActions>
                  <Btn kind="text" ariaLabel={`编辑 ${c.cluster} 的保护上限`} onClick={() => open(c)}>
                    编辑
                  </Btn>
                  <MoreMenu
                    ariaLabel={`${c.cluster} 保护上限的更多操作`}
                    items={[
                      { label: '重新写入', onClick: () => void applyAgain(c, handleMutated) },
                      { label: '清除托管记录', danger: true, onClick: () => void removeNumbers(c, handleMutated) },
                    ]}
                  />
                </RowActions>
              )
            }
          />
        </>
      );
    }
  }

  if (embedded) {
    return (
      <Section
        title="Trino Engine 保护上限"
        tipKey="backstop"
        note="控制单个 Trino Engine 整体的最大并发、排队与内存保护上限。"
      >
        {content}
      </Section>
    );
  }

  return (
    <PageLayout
      title="Trino Engine 保护上限"
      tipKey="backstop"
      desc="控制单个 Trino Engine 整体的最大并发、排队与内存保护上限。"
      crumbs={crumbsFor('trino-backstop')}
    >
      {content}
    </PageLayout>
  );
};

export default TrinoBackstopPage;
