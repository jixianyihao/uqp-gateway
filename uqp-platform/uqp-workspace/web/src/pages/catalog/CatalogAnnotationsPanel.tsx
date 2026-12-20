import React, { useEffect, useState } from 'react';
import {
  catalogApi,
  type CatalogAnnotation,
  type CatalogCertification,
  type CatalogObjectKind,
} from '../../api/lakehouse/catalog';
import { Button, Input, Select, Tag, Textarea, toast } from '../../components';
import { formatDateTime } from '../../lib/format';
import { safeErrMsg } from '../lakehouse/shared';

interface MetaRow {
  label: string;
  value: React.ReactNode;
}

interface Props {
  title: string;
  cid: string;
  objectKind: CatalogObjectKind;
  objectFqn: string;
  annotation: CatalogAnnotation | null;
  canEdit: boolean;
  metaRows: MetaRow[];
  onSaved: (next: CatalogAnnotation) => void;
}

const CERT_LABELS: Record<CatalogCertification, { label: string; tone: 'neutral' | 'success' | 'danger' }> = {
  NONE: { label: '未认证', tone: 'neutral' },
  CERTIFIED: { label: '已认证', tone: 'success' },
  DEPRECATED: { label: '已废弃', tone: 'danger' },
};

export const CatalogAnnotationsPanel: React.FC<Props> = ({
  title,
  cid,
  objectKind,
  objectFqn,
  annotation,
  canEdit,
  metaRows,
  onSaved,
}) => {
  const [editingDesc, setEditingDesc] = useState(false);
  const [descDraft, setDescDraft] = useState(annotation?.comment ?? '');
  const [cert, setCert] = useState<CatalogCertification>(annotation?.certification ?? 'NONE');
  const [tags, setTags] = useState<Record<string, string>>(annotation?.tags ?? {});
  const [tagKey, setTagKey] = useState('');
  const [tagVal, setTagVal] = useState('');
  const [addingTag, setAddingTag] = useState(false);
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    setDescDraft(annotation?.comment ?? '');
    setCert(annotation?.certification ?? 'NONE');
    setTags(annotation?.tags ?? {});
    setEditingDesc(false);
    setAddingTag(false);
  }, [annotation, objectFqn]);

  const persist = async (nextComment: string, nextTags: Record<string, string>, nextCert: CatalogCertification) => {
    if (!canEdit) return;
    setSaving(true);
    try {
      const saved = await catalogApi.upsertAnnotation({
        cid,
        objectKind,
        objectFqn,
        comment: nextComment,
        tags: nextTags,
        certification: nextCert,
      });
      onSaved(saved);
      toast.success('已保存目录治理属性', objectFqn);
    } catch (err) {
      toast.error('保存治理属性失败', safeErrMsg(err));
    } finally {
      setSaving(false);
    }
  };

  const addTag = async () => {
    const k = tagKey.trim();
    if (!k) return;
    const next = { ...tags, [k]: tagVal.trim() || 'true' };
    setTags(next);
    setTagKey('');
    setTagVal('');
    setAddingTag(false);
    await persist(descDraft, next, cert);
  };

  const removeTag = async (key: string) => {
    const next = { ...tags };
    delete next[key];
    setTags(next);
    await persist(descDraft, next, cert);
  };

  const certMeta = CERT_LABELS[cert] ?? CERT_LABELS.NONE;

  return (
    <aside className="db-cat-aside" aria-label={title}>
      <div className="db-cat-aside__section">
        <div className="db-cat-aside__title">{title}</div>
        {metaRows.map((row) => (
          <div key={row.label} className="db-cat-kv">
            <span className="db-cat-kv__label">{row.label}</span>
            <span className="db-cat-kv__val">{row.value}</span>
          </div>
        ))}
        <div className="db-cat-kv" style={{ alignItems: 'center' }}>
          <span className="db-cat-kv__label">资产认证</span>
          <span className="db-cat-kv__val">
            {canEdit ? (
              <Select
                aria-label="资产认证状态"
                value={cert}
                disabled={saving}
                options={[
                  { value: 'NONE', label: '未认证' },
                  { value: 'CERTIFIED', label: '已认证' },
                  { value: 'DEPRECATED', label: '已废弃' },
                ]}
                onChange={(v) => {
                  const nextCert = v as CatalogCertification;
                  setCert(nextCert);
                  void persist(descDraft, tags, nextCert);
                }}
              />
            ) : (
              <Tag tone={certMeta.tone}>{certMeta.label}</Tag>
            )}
          </span>
        </div>
      </div>

      <div className="db-cat-aside__section">
        <div className="row" style={{ justifyContent: 'space-between' }}>
          <span className="db-cat-aside__title">业务描述</span>
          {canEdit && !editingDesc ? (
            <Button size="small" variant="ghost" icon="edit" onClick={() => setEditingDesc(true)}>
              编辑
            </Button>
          ) : null}
        </div>
        {editingDesc ? (
          <div className="db-form-stack" style={{ gap: 8 }}>
            <Textarea
              value={descDraft}
              placeholder="补充数据口径、更新频次、业务归属说明…"
              style={{ minHeight: 72 }}
              onChange={(e) => setDescDraft(e.target.value)}
            />
            <div className="row gap-2" style={{ justifyContent: 'flex-end' }}>
              <Button
                size="small"
                onClick={() => {
                  setDescDraft(annotation?.comment ?? '');
                  setEditingDesc(false);
                }}
              >
                取消
              </Button>
              <Button
                size="small"
                variant="primary"
                loading={saving}
                onClick={async () => {
                  await persist(descDraft, tags, cert);
                  setEditingDesc(false);
                }}
              >
                保存
              </Button>
            </div>
          </div>
        ) : (
          <div style={{ fontSize: 12.5, color: descDraft ? 'var(--db-text-primary)' : 'var(--db-text-subtle)', whiteSpace: 'pre-wrap' }}>
            {descDraft || '暂无描述，点击「编辑」补充业务口径与负责人信息。'}
          </div>
        )}
      </div>

      <div className="db-cat-aside__section">
        <div className="row" style={{ justifyContent: 'space-between' }}>
          <span className="db-cat-aside__title">治理标签（Tags）</span>
          {canEdit && !addingTag ? (
            <Button size="small" variant="ghost" icon="plus" onClick={() => setAddingTag(true)}>
              添加标签
            </Button>
          ) : null}
        </div>
        <div className="row gap-1" style={{ flexWrap: 'wrap' }}>
          {Object.keys(tags).length === 0 ? (
            <span className="db-explorer__hint">暂无治理标签</span>
          ) : (
            Object.entries(tags).map(([k, v]) => (
              <span key={k} className="row gap-1" style={{ alignItems: 'center' }}>
                <Tag tone="accent" icon="tag">
                  {k}: {v}
                </Tag>
                {canEdit ? (
                  <button
                    type="button"
                    aria-label={`移除标签 ${k}`}
                    style={{ border: 'none', background: 'transparent', cursor: 'pointer', color: 'var(--db-text-subtle)', padding: '0 2px' }}
                    onClick={() => void removeTag(k)}
                  >
                    ×
                  </button>
                ) : null}
              </span>
            ))
          )}
        </div>
        {addingTag ? (
          <div className="db-form-stack" style={{ gap: 6, marginTop: 4 }}>
            <Input value={tagKey} placeholder="标签键（如 domain / pii）" onChange={(e) => setTagKey(e.target.value)} />
            <Input value={tagVal} placeholder="标签值（如 finance / masked）" onChange={(e) => setTagVal(e.target.value)} />
            <div className="row gap-2" style={{ justifyContent: 'flex-end' }}>
              <Button size="small" onClick={() => setAddingTag(false)}>
                取消
              </Button>
              <Button size="small" variant="primary" disabled={!tagKey.trim()} loading={saving} onClick={() => void addTag()}>
                确认添加
              </Button>
            </div>
          </div>
        ) : null}
      </div>

      {annotation?.updatedAt ? (
        <div className="db-explorer__hint" style={{ borderTop: '1px solid var(--db-border-base)', paddingTop: 8 }}>
          最近维护：{annotation.updatedBy || '—'} · {formatDateTime(annotation.updatedAt)}
        </div>
      ) : null}
    </aside>
  );
};
