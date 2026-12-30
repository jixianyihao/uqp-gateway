import React, { useMemo } from 'react';
import { getWorkspaceBackend } from '../../api/backend';
import { Button, EmptyState, IconButton, Input, Select, Tooltip } from '../../components';
import { detectParameters, useAppStore } from '../../store/appStore';
import { savedQueryParameters } from '../../store/savedQueries';
import type { EditorTab, ParameterType, QueryParameter } from '../../store/types';
import { SidePanel } from './SidePanel';

const TYPE_OPTIONS = [
  { value: 'string', label: '字符串' },
  { value: 'number', label: '数值' },
  { value: 'date', label: '日期' },
  { value: 'boolean', label: '布尔值' },
];

export const ParametersPanel: React.FC<{ tab: EditorTab | null }> = ({ tab }) => {
  const setTabParameters = useAppStore((s) => s.setTabParameters);
  const setLeftPanel = useAppStore((s) => s.setLeftPanel);

  const isHttp = getWorkspaceBackend().mode === 'http';
  const detected = useMemo(
    () => (tab ? (isHttp ? savedQueryParameters(tab.sql) : detectParameters(tab.sql)) : []),
    [tab, isHttp],
  );
  const rows = useMemo(() => {
    if (!tab) return [];
    const byName = new Map(tab.parameters.map((param) => [param.name, param]));
    const list: Array<QueryParameter & { detected: boolean }> = detected.map(
      (name) => ({ ...(byName.get(name) ?? { name, type: 'string' as ParameterType, value: '' }), detected: true }),
    );
    for (const param of tab.parameters) {
      if (!detected.includes(param.name)) list.push({ ...param, detected: false });
    }
    return list;
  }, [tab, detected]);

  const commit = (next: Array<QueryParameter & { detected: boolean }>) => {
    if (!tab) return;
    setTabParameters(
      tab.id,
      next.map(({ name, type, value }) => ({ name, type, value })),
    );
  };

  const update = (index: number, patch: Partial<QueryParameter>) => {
    commit(rows.map((row, i) => (i === index ? { ...row, ...patch } : row)));
  };

  return (
    <SidePanel
      title="查询参数"
      icon="sliders"
      onClose={() => setLeftPanel(null)}
      toolbar={
        <Button
          size="small"
          icon="plus"
          disabled={!tab}
          onClick={() => {
            if (!tab) return;
            let index = rows.length + 1;
            let name = `param${index}`;
            while (rows.some((row) => row.name === name)) {
              index += 1;
              name = `param${index}`;
            }
            commit([...rows, { name, type: 'string', value: '', detected: false }]);
          }}
        >
          新增参数
        </Button>
      }
    >
      {!tab ? null : rows.length === 0 ? (
        <EmptyState
          compact
          icon="sliders"
          title="暂无查询参数"
          description={
            isHttp
              ? "在 SQL 中使用 ${参数名}（字符串请写成 '${参数名}'，数值直接写 ${参数名}）后，参数会自动出现在此处。"
              : "在 SQL 中使用 ${参数名}（文本用 '${参数名}'，兼容 :参数名 / {{参数名}}）后，参数会自动出现在此处。"
          }
        />
      ) : (
        <>
          <div className="muted" style={{ fontSize: 12, padding: '0 4px 6px' }}>
            执行查询时将按词法安全替换参数值，SQL 中出现的参数会被自动识别。
          </div>
          {rows.map((row, index) => (
            <div className="db-param-row" key={row.detected ? `detected-${row.name}` : `manual-${index}`}>
              {row.detected ? (
                <span className="truncate" title={row.name} style={{ fontFamily: 'var(--db-mono)', fontSize: 12 }}>
                  {`\${${row.name}}`}
                </span>
              ) : (
                <Input
                  size="small"
                  value={row.name}
                  aria-label="参数名称"
                  onChange={(e) => update(index, { name: e.target.value.replace(/[^\w]/g, '') })}
                />
              )}
              <Select
                size="small"
                aria-label={`参数 ${row.name} 的类型`}
                value={row.type}
                options={TYPE_OPTIONS}
                onChange={(value) => update(index, { type: value as ParameterType })}
              />
              <Input
                size="small"
                aria-label={`参数 ${row.name} 的取值`}
                type={row.type === 'date' ? 'date' : row.type === 'number' ? 'number' : 'text'}
                value={row.value}
                placeholder={row.type === 'boolean' ? 'true / false' : '请输入取值'}
                onChange={(e) => update(index, { value: e.target.value })}
              />
              {row.detected ? (
                <Tooltip content="已在 SQL 中引用">
                  <span className="muted" style={{ display: 'inline-flex', justifyContent: 'center' }}>
                    <IconButton icon="link" label="已在 SQL 中引用" size="small" disabled />
                  </span>
                </Tooltip>
              ) : (
                <IconButton
                  icon="close"
                  label={`删除参数 ${row.name}`}
                  size="small"
                  onClick={() => commit(rows.filter((_, i) => i !== index))}
                />
              )}
            </div>
          ))}
        </>
      )}
    </SidePanel>
  );
};
