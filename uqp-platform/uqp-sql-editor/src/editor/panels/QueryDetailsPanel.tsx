import React, { useEffect, useState } from 'react';
import { Button, Field, Input, KeyValueList, Select, Tag, Textarea, toast } from '../../components';
import { formatDateTime, formatRelativeTime } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { CURRENT_USER } from '../../store/seed';
import type { EditorTab } from '../../store/types';
import { SidePanel } from './SidePanel';

export const QueryDetailsPanel: React.FC<{ tab: EditorTab | null }> = ({ tab }) => {
  const queries = useAppStore((s) => s.queries);
  const warehouses = useAppStore((s) => s.warehouses);
  const updateTab = useAppStore((s) => s.updateTab);
  const updateQuery = useAppStore((s) => s.updateQuery);
  const setRightPanel = useAppStore((s) => s.setRightPanel);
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
      <SidePanel title="Query details" icon="info" right onClose={() => setRightPanel(null)}>
        <div className="muted" style={{ padding: 8 }}>
          Open a query to see its details.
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

  return (
    <SidePanel title="Query details" icon="info" right onClose={() => setRightPanel(null)}>
      <div className="db-panel-section">
        <Field label="Name">
          <Input
            value={name}
            aria-label="Query name"
            onChange={(e) => setName(e.target.value)}
            onBlur={commitName}
            onKeyDown={(e) => {
              if (e.key === 'Enter') commitName();
            }}
          />
        </Field>
      </div>

      <div className="db-panel-section">
        <Field label="Description" hint={query ? undefined : 'Save the query to keep a description.'}>
          <Textarea
            value={description}
            disabled={!query}
            placeholder="What does this query answer?"
            aria-label="Query description"
            onChange={(e) => setDescription(e.target.value)}
            onBlur={commitDescription}
          />
        </Field>
      </div>

      <div className="db-panel-section">
        <Field label="SQL warehouse">
          <Select
            aria-label="SQL warehouse"
            value={tab.warehouseId ?? ''}
            options={[
              { value: '', label: 'None' },
              ...warehouses.map((warehouse) => ({ value: warehouse.id, label: warehouse.name })),
            ]}
            onChange={(value) => updateTab(tab.id, { warehouseId: value || null })}
          />
        </Field>
      </div>

      <div className="db-panel-section">
        <KeyValueList
          items={[
            { label: 'Owner', value: query?.owner ?? CURRENT_USER.email },
            { label: 'Catalog', value: tab.catalog },
            { label: 'Schema', value: tab.schema },
            { label: 'Default limit', value: tab.limit.toLocaleString('en-US') },
            { label: 'Created', value: query ? formatDateTime(query.createdAt) : formatDateTime(tab.createdAt) },
            {
              label: 'Updated',
              value: query ? formatRelativeTime(query.updatedAt) : formatRelativeTime(tab.createdAt),
            },
            { label: 'Runs', value: query ? String(query.runCount) : '—' },
            { label: 'Last run', value: query?.lastRunAt ? formatRelativeTime(query.lastRunAt) : '—' },
            { label: 'Versions', value: String(tab.versions.length) },
            { label: 'Query ID', value: query?.id ?? 'Not saved' },
          ]}
        />
      </div>

      <div className="db-panel-section">
        <div className="db-panel-section__title">Schedule</div>
        {query?.schedule ? (
          <div className="col gap-1">
            <div>
              <Tag tone="teal" icon="calendar">
                {query.schedule.paused ? 'Paused' : `Runs ${query.schedule.cadence}`}
              </Tag>
            </div>
            <div className="muted" style={{ fontSize: 12 }}>
              {query.schedule.paused
                ? 'The schedule is paused.'
                : `Next run ${formatRelativeTime(query.schedule.nextRunAt)} at ${query.schedule.time} (${query.schedule.timezone})`}
            </div>
          </div>
        ) : (
          <div className="muted" style={{ fontSize: 12 }}>
            Not scheduled.
          </div>
        )}
        <div style={{ marginTop: 8 }}>
          <Button
            size="small"
            icon="calendar"
            disabled={!query}
            onClick={() => setModal({ type: 'schedule', tabId: tab.id })}
          >
            {query?.schedule ? 'Edit schedule' : 'Add schedule'}
          </Button>
        </div>
      </div>

      {query && query.tags.length ? (
        <div className="db-panel-section">
          <div className="db-panel-section__title">Tags</div>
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
              toast.info(query.favorite ? 'Removed from favorites' : 'Added to favorites', query.name);
            }}
          >
            {query.favorite ? 'Remove from favorites' : 'Add to favorites'}
          </Button>
        </div>
      ) : null}
    </SidePanel>
  );
};
