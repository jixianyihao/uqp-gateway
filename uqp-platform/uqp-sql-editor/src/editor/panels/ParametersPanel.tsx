import React, { useMemo } from 'react';
import { Button, EmptyState, IconButton, Input, Select, Tooltip } from '../../components';
import { detectParameters, useAppStore } from '../../store/appStore';
import type { EditorTab, ParameterType, QueryParameter } from '../../store/types';
import { SidePanel } from './SidePanel';

const TYPE_OPTIONS = [
  { value: 'string', label: 'String' },
  { value: 'number', label: 'Number' },
  { value: 'date', label: 'Date' },
  { value: 'boolean', label: 'Boolean' },
];

export const ParametersPanel: React.FC<{ tab: EditorTab | null }> = ({ tab }) => {
  const setTabParameters = useAppStore((s) => s.setTabParameters);
  const setLeftPanel = useAppStore((s) => s.setLeftPanel);

  const detected = useMemo(() => (tab ? detectParameters(tab.sql) : []), [tab]);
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
      title="Parameters"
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
          Add parameter
        </Button>
      }
    >
      {!tab ? null : rows.length === 0 ? (
        <EmptyState
          compact
          icon="sliders"
          title="No parameters"
          description="Use :name or {{name}} in the query and the parameter shows up here with a value."
        />
      ) : (
        <>
          <div className="muted" style={{ fontSize: 12, padding: '0 4px 6px' }}>
            Values are substituted when the query runs. Parameters that appear in the SQL are detected automatically.
          </div>
          {rows.map((row, index) => (
            <div className="db-param-row" key={`${row.name}-${index}`}>
              {row.detected ? (
                <span className="truncate" title={row.name} style={{ fontFamily: 'var(--db-mono)', fontSize: 12 }}>
                  :{row.name}
                </span>
              ) : (
                <Input
                  size="small"
                  value={row.name}
                  aria-label="Parameter name"
                  onChange={(e) => update(index, { name: e.target.value.replace(/[^\w]/g, '') })}
                />
              )}
              <Select
                size="small"
                aria-label={`Type for ${row.name}`}
                value={row.type}
                options={TYPE_OPTIONS}
                onChange={(value) => update(index, { type: value as ParameterType })}
              />
              <Input
                size="small"
                aria-label={`Value for ${row.name}`}
                type={row.type === 'date' ? 'date' : row.type === 'number' ? 'number' : 'text'}
                value={row.value}
                placeholder={row.type === 'boolean' ? 'true / false' : 'value'}
                onChange={(e) => update(index, { value: e.target.value })}
              />
              {row.detected ? (
                <Tooltip content="Used in the query">
                  <span className="muted" style={{ display: 'inline-flex', justifyContent: 'center' }}>
                    <IconButton icon="link" label="Used in the query" size="small" disabled />
                  </span>
                </Tooltip>
              ) : (
                <IconButton
                  icon="close"
                  label={`Remove ${row.name}`}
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
