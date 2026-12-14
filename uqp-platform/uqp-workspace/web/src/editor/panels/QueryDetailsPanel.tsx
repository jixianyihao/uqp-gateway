import React, { useEffect, useState } from 'react';
import { Button, Field, Input, KeyValueList, Select, Tag, Textarea, toast } from '../../components';
import { formatDateTime, formatRelativeTime } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { CURRENT_USER } from '../../store/seed';
import type { EditorTab } from '../../store/types';
import { getWorkspaceBackend } from '../../api/backend';
import { ScheduleSummary } from '../../features/scheduling/QueryScheduleModal';
import { SidePanel } from './SidePanel';

export const QueryDetailsPanel: React.FC<{ tab: EditorTab | null }> = ({ tab }) => {
  const queries = useAppStore((s) => s.queries);
  const warehouses = useAppStore((s) => s.warehouses);
  const updateTab = useAppStore((s) => s.updateTab);
  const updateQuery = useAppStore((s) => s.updateQuery);
  const setRightPanel = useAppStore((s) => s.setRightPanel);
  const scheduleOpen = useAppStore(s => s.modal?.type === 'schedule');
  const setModal = useAppStore((s) => s.setModal);

  const query = tab?.queryId ? queries.find((item) => item.id === tab.queryId) : undefined;
  const [name, setName] = useState(tab?.title ?? '');
  const [description, setDescription] = useState(query?.description ?? '');

  useEffect(() => {
    setName(tab?.title ?? '');
    setDescription(query?.description ?? '');
  }, [tab?.id, tab?.title, query?.description]);

  if (!tab) {
    return (
      <SidePanel title="查询详情" icon="info" right onClose={() => setRightPanel(null)}>
        <div className="muted" style={{ padding: 8 }}>
          请先打开一个查询以查看详情。
        </div>
      </SidePanel>
    );
  }

  const commitName = () => {
    const next = name.trim();
    if (!next || next === tab.title) return;
    updateTab(tab.id, { title: next });
    if (query) updateQuery(query.id, { name: next });
  };

  const commitDescription = () => {
    if (!query || description === query.description) return;
    updateQuery(query.id, { description });
  };

  const http = getWorkspaceBackend().mode === 'http';
  const CADENCE_TEXT = { hourly: '每小时', daily: '每天', weekly: '每周' } as const;

  return (
    <SidePanel title="查询详情" icon="info" right onClose={() => setRightPanel(null)}>
      <div className="db-panel-section">
        <Field label="名称">
          <Input
            value={name}
            aria-label="查询名称"
            onChange={(e) => setName(e.target.value)}
            onBlur={commitName}
            onKeyDown={(e) => {
              if (e.key === 'Enter') commitName();
            }}
          />
        </Field>
      </div>

      <div className="db-panel-section">
        <Field label="说明" hint={query ? undefined : '保存查询后可维护业务说明。'}>
          <Textarea
            value={description}
            disabled={!query}
            placeholder="补充该查询的业务口径与用途说明"
            aria-label="查询说明"
            onChange={(e) => setDescription(e.target.value)}
            onBlur={commitDescription}
          />
        </Field>
      </div>

      <div className="db-panel-section">
        <Field label="数据源引擎">
          <Select
            aria-label="数据源引擎"
            value={tab.warehouseId ?? ''}
            options={[
              { value: '', label: '未选择' },
              ...warehouses.map((warehouse) => ({ value: warehouse.id, label: `[${warehouse.engine}] ${warehouse.name}` })),
            ]}
            onChange={(value) => updateTab(tab.id, { warehouseId: value || null })}
          />
        </Field>
      </div>

      <div className="db-panel-section">
        <KeyValueList
          items={[
            { label: '负责人', value: query?.owner ?? CURRENT_USER.account },
            { label: '数据目录', value: tab.catalog },
            { label: '默认库（Schema）', value: tab.schema },
            { label: '默认行数上限', value: tab.limit.toLocaleString('zh-CN') },
            { label: '执行保护', value: tab.readOnly ? '仅允许只读（X-Uqp-Read-Only）' : '标准分析模式' },
            { label: '创建时间', value: query ? formatDateTime(query.createdAt) : formatDateTime(tab.createdAt) },
            {
              label: '最近修改',
              value: query ? formatRelativeTime(query.updatedAt) : formatRelativeTime(tab.createdAt),
            },
            { label: '累计运行', value: query ? `${query.runCount} 次` : '—' },
            { label: '最近运行', value: query?.lastRunAt ? formatRelativeTime(query.lastRunAt) : '—' },
            { label: '历史版本', value: `${tab.versions.length} 个` },
            { label: '查询编号', value: query?.id ?? '尚未保存' },
          ]}
        />
      </div>

      <div className="db-panel-section">
        <div className="db-panel-section__title">定时调度</div>
        {query && http ? <ScheduleSummary key={JSON.stringify([query.id, scheduleOpen])} id={query.id} /> : query?.schedule ? (
          <div className="col gap-1">
            <div>
              <Tag tone="teal" icon="calendar">
                {query.schedule.paused ? '已暂停' : `${CADENCE_TEXT[query.schedule.cadence]}运行`}
              </Tag>
            </div>
            <div className="muted" style={{ fontSize: 12 }}>
              {query.schedule.paused
                ? '当前调度已暂停。'
                : `下次执行：${formatRelativeTime(query.schedule.nextRunAt)}（${query.schedule.time} ${query.schedule.timezone}）`}
            </div>
          </div>
        ) : (
          <div className="muted" style={{ fontSize: 12 }}>
            暂未配置定时调度。
          </div>
        )}
        <div style={{ marginTop: 8 }}>
          <Button
            size="small"
            icon="calendar"
            disabled={!query}
            onClick={() => setModal({ type: 'schedule', tabId: tab.id })}
          >
            {http ? '管理计划' : query?.schedule ? '编辑调度' : '配置调度'}
          </Button>
        </div>
      </div>

      {query && query.tags.length ? (
        <div className="db-panel-section">
          <div className="db-panel-section__title">标签</div>
          <div className="row gap-1" style={{ flexWrap: 'wrap' }}>
            {query.tags.map((tag) => (
              <Tag key={tag} tone="indigo">
                {tag}
              </Tag>
            ))}
          </div>
        </div>
      ) : null}

      {query ? (
        <div className="db-panel-section">
          <Button
            size="small"
            icon="star"
            onClick={() => {
              updateQuery(query.id, { favorite: !query.favorite });
              toast.info(query.favorite ? '已取消收藏' : '已加入收藏', query.name);
            }}
          >
            {query.favorite ? '取消收藏' : '收藏查询'}
          </Button>
        </div>
      ) : null}
    </SidePanel>
  );
};
