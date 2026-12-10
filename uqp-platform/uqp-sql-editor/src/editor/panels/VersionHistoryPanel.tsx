import React, { useState } from 'react';
import { Button, EmptyState, IconButton, Tag, toast } from '../../components';
import { copyText, formatDateTime, formatRelativeTime } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import type { EditorTab } from '../../store/types';
import { SidePanel } from './SidePanel';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

export const VersionHistoryPanel: React.FC<{ tab: EditorTab | null }> = ({ tab }) => {
  const revertTabToVersion = useAppStore((s) => s.revertTabToVersion);
  const saveTab = useAppStore((s) => s.saveTab);
  const setRightPanel = useAppStore((s) => s.setRightPanel);
  const [expandedId, setExpandedId] = useState<string | null>(null);

  const versions = tab ? [...tab.versions].sort((a, b) => b.version - a.version) : [];
  const latest = versions[0];

  return (
    <SidePanel title="Version history" icon="history" right onClose={() => setRightPanel(null)}>
      {!tab || versions.length === 0 ? (
        <EmptyState
          compact
          icon="history"
          title="No versions yet"
          description="Save the query to create the first version. Every save adds an entry here."
          actions={
            tab ? (
              <Button size="small" variant="primary" icon="save" onClick={() => saveTab(tab.id)}>
                Save
              </Button>
            ) : undefined
          }
        />
      ) : (
        versions.map((version) => {
          const expanded = expandedId === version.id;
          const isLatest = latest?.id === version.id;
          return (
            <div
              key={version.id}
              className={cx('db-version-row', isLatest && 'db-version-row--current')}
              onClick={() => setExpandedId(expanded ? null : version.id)}
              role="button"
              tabIndex={0}
              aria-expanded={expanded}
              onKeyDown={(e) => {
                if (e.key === 'Enter' || e.key === ' ') {
                  e.preventDefault();
                  setExpandedId(expanded ? null : version.id);
                }
              }}
            >
              <div className="row gap-2">
                <strong>Version {version.version}</strong>
                {isLatest ? (
                  <Tag tone="accent" icon="check">
                    Current
                  </Tag>
                ) : null}
                <span className="spacer" />
                <IconButton
                  icon="copy"
                  label="Copy SQL"
                  size="small"
                  onClick={(e) => {
                    e.stopPropagation();
                    void copyText(version.sql);
                    toast.success('Copied', `Version ${version.version}`);
                  }}
                />
                <IconButton
                  icon="history"
                  label={`Restore version ${version.version}`}
                  size="small"
                  disabled={isLatest}
                  onClick={(e) => {
                    e.stopPropagation();
                    revertTabToVersion(tab.id, version.id);
                  }}
                />
              </div>
              <div className="db-version-row__meta">
                <span>{version.author}</span>
                <span>·</span>
                <span title={formatDateTime(version.savedAt)}>{formatRelativeTime(version.savedAt)}</span>
              </div>
              {version.comment ? <div className="muted">{version.comment}</div> : null}
              <pre className="db-version-row__sql" style={expanded ? { maxHeight: 320, overflow: 'auto' } : undefined}>
                {expanded ? version.sql : version.sql.split('\n').slice(0, 5).join('\n')}
              </pre>
            </div>
          );
        })
      )}
    </SidePanel>
  );
};
