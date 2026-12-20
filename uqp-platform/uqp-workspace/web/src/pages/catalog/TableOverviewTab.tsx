import React, { useMemo, useState } from 'react';
import {
  catalogApi,
  type CatalogAnnotation,
  type ColumnProfilePayload,
} from '../../api/lakehouse/catalog';
import type { ColumnMeta, TableMeta } from '../../api/WorkspaceBackend';
import {
  Alert,
  Button,
  Drawer,
  EmptyState,
  KeyValueList,
  SearchInput,
  Spinner,
  Tag,
  Textarea,
  toast,
} from '../../components';
import { Icon } from '../../icons/Icon';
import { formatDateTime, formatNumber } from '../../lib/format';
import { safeErrMsg } from '../lakehouse/shared';
import { CatalogAnnotationsPanel } from './CatalogAnnotationsPanel';

interface Props {
  cid: string;
  engine: string;
  isHttp: boolean;
  meta: TableMeta;
  tableAnnotation: CatalogAnnotation | null;
  columnAnnotations: Record<string, CatalogAnnotation>;
  onAnnotationSaved: (next: CatalogAnnotation) => void;
}

export const TableOverviewTab: React.FC<Props> = ({
  cid,
  engine,
  isHttp,
  meta,
  tableAnnotation,
  columnAnnotations,
  onAnnotationSaved,
}) => {
  const fqn = `${meta.catalog}.${meta.schema}.${meta.name}`;
  const [query, setQuery] = useState('');
  const [showComment, setShowComment] = useState(true);
  const [showTags, setShowTags] = useState(true);
  const [activeCol, setActiveCol] = useState<ColumnMeta | null>(null);
  const [profile, setProfile] = useState<ColumnProfilePayload | null>(null);
  const [profileLoading, setProfileLoading] = useState(false);
  const [profileError, setProfileError] = useState<string | null>(null);
  const [colCommentDraft, setColCommentDraft] = useState('');
  const [savingCol, setSavingCol] = useState(false);

  const filtered = useMemo(() => {
    const needle = query.trim().toLowerCase();
    if (!needle) return meta.columns;
    return meta.columns.filter((col) => {
      const colFqn = `${fqn}.${col.name}`;
      const ann = columnAnnotations[colFqn];
      const comment = (ann?.comment || col.comment || '').toLowerCase();
      return (
        col.name.toLowerCase().includes(needle) ||
        col.type.toLowerCase().includes(needle) ||
        comment.includes(needle)
      );
    });
  }, [meta.columns, query, fqn, columnAnnotations]);

  const openColumnDrawer = (col: ColumnMeta) => {
    const colFqn = `${fqn}.${col.name}`;
    const ann = columnAnnotations[colFqn];
    setActiveCol(col);
    setColCommentDraft(ann?.comment || col.comment || '');
    setProfile(null);
    setProfileError(null);
  };

  const runProfile = async (col: ColumnMeta) => {
    if (!isHttp) {
      toast.info('本地演示模式', '连接真实 Trino 网关后将按表读权执行字段画像探查。');
      return;
    }
    setProfileLoading(true);
    setProfileError(null);
    try {
      const res = await catalogApi.columnProfile(cid, {
        engine,
        catalog: meta.catalog,
        schema: meta.schema,
        table: meta.name,
        column: col.name,
      });
      setProfile(res);
    } catch (err) {
      setProfileError(safeErrMsg(err));
    } finally {
      setProfileLoading(false);
    }
  };

  const saveColumnComment = async () => {
    if (!activeCol || !isHttp) return;
    const colFqn = `${fqn}.${activeCol.name}`;
    const existing = columnAnnotations[colFqn];
    setSavingCol(true);
    try {
      const saved = await catalogApi.upsertAnnotation({
        cid,
        objectKind: 'COLUMN',
        objectFqn: colFqn,
        comment: colCommentDraft,
        tags: existing?.tags ?? {},
        certification: existing?.certification ?? 'NONE',
      });
      onAnnotationSaved(saved);
      toast.success('已更新字段备注', activeCol.name);
    } catch (err) {
      toast.error('保存字段备注失败', safeErrMsg(err));
    } finally {
      setSavingCol(false);
    }
  };

  return (
    <div className="db-cat-two-col">
      <div>
        <div className="row" style={{ justifyContent: 'space-between', flexWrap: 'wrap', gap: 8, marginBottom: 10 }}>
          <div style={{ width: 280 }}>
            <SearchInput value={query} onChange={setQuery} placeholder="搜索字段名、数据类型或备注…" aria-label="搜索字段" />
          </div>
          <div className="row gap-2" style={{ fontSize: 12.5 }}>
            <label className="row gap-1" style={{ cursor: 'pointer' }}>
              <input type="checkbox" checked={showComment} onChange={(e) => setShowComment(e.target.checked)} />
              显示备注
            </label>
            <label className="row gap-1" style={{ cursor: 'pointer' }}>
              <input type="checkbox" checked={showTags} onChange={(e) => setShowTags(e.target.checked)} />
              显示标签
            </label>
            <Tag tone="neutral">{filtered.length} / {meta.columns.length} 列</Tag>
          </div>
        </div>

        <div className="db-page__tablewrap">
          <table className="db-table">
            <thead>
              <tr>
                <th scope="col">字段名</th>
                <th scope="col">数据类型</th>
                <th scope="col">允许为空</th>
                {showComment ? <th scope="col">备注</th> : null}
                {showTags ? <th scope="col">治理标签</th> : null}
                <th scope="col" style={{ textAlign: 'right' }}>详情与画像</th>
              </tr>
            </thead>
            <tbody>
              {filtered.map((col) => {
                const colFqn = `${fqn}.${col.name}`;
                const ann = columnAnnotations[colFqn];
                const comment = ann?.comment || col.comment || '';
                const colTags = Object.entries(ann?.tags ?? {});
                return (
                  <tr key={col.name}>
                    <td>
                      <button
                        type="button"
                        className="db-namecell__link"
                        style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}
                        onClick={() => openColumnDrawer(col)}
                      >
                        <Icon name="column" size={14} />
                        {col.name}
                      </button>
                    </td>
                    <td><code>{col.type.toUpperCase()}</code></td>
                    <td>{col.nullable ? '是' : '否'}</td>
                    {showComment ? (
                      <td style={{ maxWidth: 260, whiteSpace: 'normal', color: comment ? 'var(--db-text-primary)' : 'var(--db-text-subtle)' }}>
                        {comment || '—'}
                      </td>
                    ) : null}
                    {showTags ? (
                      <td>
                        <div className="row gap-1" style={{ flexWrap: 'wrap' }}>
                          {colTags.length === 0 ? (
                            <span className="muted">—</span>
                          ) : (
                            colTags.map(([k, v]) => <Tag key={k}>{k}: {v}</Tag>)
                          )}
                        </div>
                      </td>
                    ) : null}
                    <td style={{ textAlign: 'right' }}>
                      <Button size="small" variant="ghost" icon="chart-bar" onClick={() => openColumnDrawer(col)}>
                        字段详情
                      </Button>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>

        {filtered.length === 0 ? (
          <EmptyState icon="search-empty" title="未找到字段" description="没有匹配当前搜索条件的字段。" compact />
        ) : null}
      </div>

      <CatalogAnnotationsPanel
        title="关于此表"
        cid={cid}
        objectKind="TABLE"
        objectFqn={fqn}
        annotation={tableAnnotation}
        canEdit={isHttp}
        onSaved={onAnnotationSaved}
        metaRows={[
          { label: '状态', value: <Tag tone="success">活跃</Tag> },
          { label: '所属数据源', value: meta.owner || '—' },
          { label: '对象类型', value: meta.kind === 'view' ? '视图 (VIEW)' : '数据表 (TABLE)' },
          { label: '引擎 / 格式', value: meta.format.toUpperCase() },
          { label: '字段总数', value: `${meta.columns.length} 列` },
          ...(meta.rowCount > 0 ? [{ label: '估算行数', value: formatNumber(meta.rowCount) }] : []),
          ...(meta.createdAt ? [{ label: '创建时间', value: formatDateTime(meta.createdAt) }] : []),
        ]}
      />

      <Drawer
        open={Boolean(activeCol)}
        onClose={() => setActiveCol(null)}
        title={activeCol ? `字段详情与画像 · ${activeCol.name}` : '字段详情'}
        width={480}
      >
        {activeCol ? (
          <div className="db-form-stack" style={{ gap: 16 }}>
            <section>
              <div className="db-page__section-title">字段定义</div>
              <KeyValueList
                items={[
                  { label: '完整路径', value: `${fqn}.${activeCol.name}` },
                  { label: '数据类型', value: activeCol.type.toUpperCase() },
                  { label: '允许为空', value: activeCol.nullable ? '是' : '否' },
                ]}
              />
            </section>

            <section>
              <div className="row" style={{ justifyContent: 'space-between', marginBottom: 8 }}>
                <div className="db-page__section-title" style={{ margin: 0 }}>数据画像（实时只读探查）</div>
                <Button
                  size="small"
                  variant="primary"
                  icon="chart-bar"
                  loading={profileLoading}
                  onClick={() => void runProfile(activeCol)}
                >
                  {profile ? '重新探查' : '运行字段画像'}
                </Button>
              </div>
              {profileLoading ? (
                <div style={{ padding: 24, textAlign: 'center' }}>
                  <Spinner size={20} label="正在按当前账号表权限统计非空率与极值…" />
                </div>
              ) : profileError ? (
                <Alert tone="error" title="字段画像执行失败">
                  {profileError}
                </Alert>
              ) : profile ? (
                <div className="lh-card" style={{ padding: 12 }}>
                  <div className="row" style={{ justifyContent: 'space-between', fontSize: 12.5, marginBottom: 6 }}>
                    <span>非空率 <strong>{profile.nonNullPct}%</strong></span>
                    <span className="muted">空值率 {profile.nullPct}%</span>
                  </div>
                  <div className="db-cat-profile-bar" style={{ marginBottom: 12 }}>
                    <div className="db-cat-profile-bar__fill" style={{ width: `${Math.min(100, Math.max(0, profile.nonNullPct))}%` }} />
                  </div>
                  <KeyValueList
                    items={[
                      { label: '总行数', value: formatNumber(profile.totalRows) },
                      { label: '非空行数 / 空值数', value: `${formatNumber(profile.nonNullRows)} / ${formatNumber(profile.nullRows)}` },
                      { label: '近似去重数 (NDV)', value: profile.distinctCount !== null ? formatNumber(profile.distinctCount) : '—' },
                      { label: '最小值', value: profile.minValue ?? '—' },
                      { label: '最大值', value: profile.maxValue ?? '—' },
                      { label: '平均 / 最大字符长度', value: profile.avgLength !== null ? `${profile.avgLength} / ${profile.maxLength ?? '—'}` : '—' },
                    ]}
                  />
                </div>
              ) : (
                <div className="db-explorer__hint">
                  按需点击「运行字段画像」将通过分析网关发起只读聚合统计（非空率、去重值数、极值、长度），避免默认打开页面即触发全表扫描。
                </div>
              )}
            </section>

            {isHttp ? (
              <section>
                <div className="db-page__section-title">字段业务备注（租户内持久化）</div>
                <Textarea
                  value={colCommentDraft}
                  placeholder="填写该字段的业务含义、枚举值或脱敏说明…"
                  style={{ minHeight: 80 }}
                  onChange={(e) => setColCommentDraft(e.target.value)}
                />
                <div className="row" style={{ justifyContent: 'flex-end', marginTop: 8 }}>
                  <Button size="small" variant="primary" loading={savingCol} onClick={() => void saveColumnComment()}>
                    保存字段备注
                  </Button>
                </div>
              </section>
            ) : null}
          </div>
        ) : null}
      </Drawer>
    </div>
  );
};
