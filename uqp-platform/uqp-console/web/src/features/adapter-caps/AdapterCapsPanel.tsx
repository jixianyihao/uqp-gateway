import React, { useEffect, useId, useReducer, useState } from 'react';
import { api, ApiError, reportError } from '../../api/client';
import { DataTable } from '../../components/DataTable';
import {
  Field,
  FormSheet,
  NumberInput,
  parseNumText,
  validateNum,
  type SelectOption,
} from '../../components/FormFields';
import {
  Btn,
  Card,
  EmptyContent,
  ErrorBlock,
  LoadingBlock,
  RowActions,
  Section,
  Status,
  Sub,
} from '../../components/Primitives';
import { MoreMenu } from '../../components/Tip';
import { ENTRY_LABEL, KIND_LABEL, fmtNum, label } from '../../lib/format';
import { query } from '../../lib/url';
import { confirmAction, effect, openModal, toast, type SheetContext } from '../../store/appStore';
import { capTargets, loadAdapterCaps, type AdapterCap, type AdapterKind, type CapData } from './model';

/** 网关在 Spark Proxy 未设置单实例上限时默认按 20 个计算。 */
const SPARK_INSTANCE_DEFAULT = 20;

export function useAdapterCaps(kind: AdapterKind) {
  const [data, setData] = useState<CapData | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [revision, reload] = useReducer((value: number) => value + 1, 0);

  useEffect(() => {
    let active = true;
    void loadAdapterCaps(kind).then(
      (next) => {
        if (!active) return;
        setData(next);
        setError(null);
      },
      (err) => {
        if (active && !(err instanceof ApiError && err.handled)) setError(err);
      },
    );
    return () => {
      active = false;
    };
  }, [kind, revision]);

  return { kind, data, error, reload };
}

type PanelProps = ReturnType<typeof useAdapterCaps> & { section?: boolean };

export function AdapterCapsPanel({ kind, data, error, reload, section }: PanelProps) {
  const title = `${kind === 'SPARK' ? 'Spark' : 'DB'} Proxy 单实例并发上限`;
  const actions = (
    <Btn kind="primary" disabled={!data || Boolean(error)} onClick={() => data && openCapDialog(null, data, reload)}>
      新建并发上限
    </Btn>
  );
  const content = error ? (
    <ErrorBlock err={error} retry={reload} what="并发上限" />
  ) : data === null ? (
    <LoadingBlock />
  ) : (
    <CapsTable data={data} reload={reload} />
  );

  return section ? (
    <Section title={title} tipKey="adapterCap" actions={actions}>
      {content}
    </Section>
  ) : (
    <Card title={title} tipKey="adapterCap" actions={actions} flush>
      {content}
    </Card>
  );
}

function dsText(cid: string, names: Record<string, string>): React.ReactNode {
  if (cid === '*') return <span className="muted">该组其余数据源</span>;
  return names[cid] ? (
    <>
      {names[cid]}
      <Sub>{`编号 ${cid}`}</Sub>
    </>
  ) : (
    `编号 ${cid}`
  );
}

const CapsTable: React.FC<{ data: CapData; reload: () => void }> = ({ data, reload }) => {
  const names: Record<string, string> = Object.fromEntries(data.datasources.map((d) => [String(d.cid), d.name]));
  const groups = Object.fromEntries(data.groups.map((g) => [g.name, g]));
  const open = (c: AdapterCap) => openCapDialog(c, data, reload);

  return (
    <DataTable
      caption="单实例并发上限"
      rows={data.caps}
      rowKey={(c) => `${c.adapterGroup}|${c.dataSource}`}
      empty={<EmptyContent message="还没有单独设置的上限。" />}
      columns={[
        {
          label: 'Proxy 组',
          render: (c) => (
            <>
              <span className="strong nowrap">{c.adapterGroup}</span>
              {groups[c.adapterGroup] ? (
                <Sub>
                  {String(groups[c.adapterGroup].entry || '').toLowerCase() === 'serving'
                    ? `${label(KIND_LABEL, groups[c.adapterGroup].kind)} · ${label(ENTRY_LABEL, groups[c.adapterGroup].entry)}`
                    : label(KIND_LABEL, groups[c.adapterGroup].kind)}
                </Sub>
              ) : (
                <Status kind="error">该 Proxy 组已不存在</Status>
              )}
            </>
          ),
        },
        {
          label: '数据源',
          render: (c) => dsText(c.dataSource, names),
        },
        {
          label: '单实例并发',
          num: true,
          render: (c) => `${fmtNum(c.maxConcurrencyPerInstance)} 个`,
        },
      ]}
      actions={(c) => (
        <RowActions>
          <Btn kind="text" ariaLabel={`编辑 ${c.adapterGroup} 的并发上限`} onClick={() => open(c)}>
            编辑
          </Btn>
          <MoreMenu
            items={[{ label: '删除', danger: true, onClick: () => void removeCap(c, names, reload) }]}
            ariaLabel="这条并发上限的更多操作"
          />
        </RowActions>
      )}
    />
  );
};

const CapDialogForm: React.FC<{ sheet: SheetContext; cap: AdapterCap | null; data: CapData; reload: () => void }> = ({
  sheet,
  cap,
  data,
  reload,
}) => {
  const isNew = !cap;
  const groupId = useId();
  const dsId = useId();
  const concId = useId();

  const byName = Object.fromEntries(data.groups.map((g) => [g.name, g]));
  const exists = new Set(data.caps.map((c) => `${c.adapterGroup}|${c.dataSource}`));

  const [adapterGroup, setAdapterGroup] = useState('');
  const [dataSource, setDataSource] = useState('');
  const [maxCapText, setMaxCapText] = useState(String(cap ? cap.maxConcurrencyPerInstance : 10));
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  const groupOptions: SelectOption[] = [
    { value: '', label: '请选择' },
    ...data.groups.map((g) => ({
      value: g.name,
      label:
        String(g.entry || '').toLowerCase() === 'serving'
          ? `${g.name}（${label(KIND_LABEL, g.kind)}，${label(ENTRY_LABEL, g.entry)}）`
          : `${g.name}（${label(KIND_LABEL, g.kind)}）`,
    })),
  ];
  const dsOptions: SelectOption[] = [
    { value: '', label: '请选择' },
    { value: '*', label: '该组其余数据源' },
    ...capTargets(byName[adapterGroup], data.datasources).map((d) => ({
      value: String(d.cid),
      label: `${d.name}（${d.cid}）`,
    })),
  ];

  return (
    <FormSheet
      sheet={sheet}
      kind="modal"
      onValidate={() => {
        const next: Record<string, string | null> = {};
        if (isNew) {
          if (!adapterGroup) next.adapterGroup = '请选择。';
          if (!dataSource) next.dataSource = '请选择。';
          else if (exists.has(`${adapterGroup}|${dataSource}`)) {
            next.dataSource = '该 Proxy 组与数据源已配置过上限，请直接编辑。';
          }
        }
        const capVal = parseNumText(maxCapText, true);
        const capErr = validateNum(capVal, { min: 1, required: true });
        if (capErr) next.maxConcurrencyPerInstance = capVal === null ? '请填写。' : capErr;
        setErrors(next);
        return { fieldErrors: next };
      }}
      onApiFieldError={(field, msg) => {
        const rendered = isNew
          ? ['adapterGroup', 'dataSource', 'maxConcurrencyPerInstance']
          : ['maxConcurrencyPerInstance'];
        if (!rendered.includes(field)) return false;
        setErrors((prev) => ({ ...prev, [field]: msg }));
        return true;
      }}
      onSubmit={async () => {
        await api.put('/api/v1/adapter-caps', {
          adapterGroup: isNew ? adapterGroup : cap.adapterGroup,
          dataSource: isNew ? dataSource : String(cap.dataSource),
          maxConcurrencyPerInstance: parseNumText(maxCapText, true),
        });
        reload();
      }}
    >
      {isNew ? (
        <>
          <Field name="adapterGroup" label="Proxy 组" htmlFor={groupId} required error={errors.adapterGroup}>
            <select
              id={groupId}
              className="input"
              value={adapterGroup}
              onChange={(e) => {
                setAdapterGroup(e.target.value);
                setDataSource('');
                if (errors.adapterGroup || errors.dataSource) {
                  setErrors((prev) => ({ ...prev, adapterGroup: null, dataSource: null }));
                }
              }}
            >
              {groupOptions.map((o) => (
                <option key={o.value} value={o.value}>
                  {o.label}
                </option>
              ))}
            </select>
          </Field>
          <Field
            name="dataSource"
            label="数据源"
            htmlFor={dsId}
            required
            hint="仅列出经过该 Proxy 组的数据源"
            error={errors.dataSource}
          >
            <select
              id={dsId}
              className="input"
              value={dataSource}
              onChange={(e) => {
                setDataSource(e.target.value);
                if (errors.dataSource) setErrors((prev) => ({ ...prev, dataSource: null }));
              }}
            >
              {dsOptions.map((o) => (
                <option key={o.value} value={o.value}>
                  {o.label}
                </option>
              ))}
            </select>
          </Field>
        </>
      ) : null}
      <Field
        name="maxConcurrencyPerInstance"
        label="单实例并发上限"
        htmlFor={concId}
        tipKey="adapterCap"
        required
        error={errors.maxConcurrencyPerInstance}
      >
        <NumberInput
          id={concId}
          value={maxCapText}
          onChange={(v) => {
            setMaxCapText(v);
            if (errors.maxConcurrencyPerInstance) {
              setErrors((prev) => ({ ...prev, maxConcurrencyPerInstance: null }));
            }
          }}
          placeholder=""
          suffix="个"
        />
      </Field>
    </FormSheet>
  );
};

function openCapDialog(cap: AdapterCap | null, data: CapData, reload: () => void): void {
  const isNew = !cap;
  const names: Record<string, string> = Object.fromEntries(data.datasources.map((d) => [String(d.cid), d.name]));
  openModal({
    title: isNew ? '新建并发上限' : `编辑 ${cap.adapterGroup} 的并发上限`,
    subtitle: cap
      ? cap.dataSource === '*'
        ? '该组其余数据源'
        : names[cap.dataSource] || `编号 ${cap.dataSource}`
      : null,
    render: (sheet) => <CapDialogForm sheet={sheet} cap={cap} data={data} reload={reload} />,
  });
}

async function removeCap(c: AdapterCap, names: Record<string, string>, reload: () => void): Promise<void> {
  const ds =
    c.dataSource === '*'
      ? '其余数据源'
      : names[c.dataSource]
        ? `${names[c.dataSource]}（${c.dataSource}）`
        : `编号 ${c.dataSource}`;
  const ok = await confirmAction({
    title: '删除这条并发上限？',
    message: `${c.adapterGroup} · ${ds}：删除后按该组的“其余”上限、直连库保护规则或默认值（Spark ${SPARK_INSTANCE_DEFAULT} 个）生效。`,
    confirmText: '删除',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/adapter-caps${query({ adapterGroup: c.adapterGroup, dataSource: c.dataSource })}`);
    toast(effect('已删除'));
    reload();
  } catch (e) {
    reportError(e);
  }
}
