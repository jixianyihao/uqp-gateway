import React, { useCallback, useEffect, useState } from 'react';
import {
  engineeringApi,
  type ExternalAirflowDagItem,
  type JobItem,
} from '../../api/lakehouse/engineering';
import {
  Alert,
  Button,
  EmptyState,
  Field,
  Input,
  Modal,
  SearchInput,
  Spinner,
  Tag,
  Textarea,
  toast,
} from '../../components';
import { safeErrMsg } from '../../pages/lakehouse/shared';

interface Props {
  open: boolean;
  onClose: () => void;
  onBound: (job: JobItem) => void;
}

export const BindAirflowDagModal: React.FC<Props> = ({ open, onClose, onBound }) => {
  const [search, setSearch] = useState('');
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [dags, setDags] = useState<ExternalAirflowDagItem[]>([]);
  const [selected, setSelected] = useState<ExternalAirflowDagItem | null>(null);
  const [name, setName] = useState('');
  const [description, setDescription] = useState('');
  const [projectId, setProjectId] = useState('');
  const [binding, setBinding] = useState(false);

  const loadDags = useCallback(async (query: string) => {
    setLoading(true);
    setError('');
    try {
      const list = await engineeringApi.listExternalAirflowDags(query.trim(), 100);
      setDags(list);
    } catch (err) {
      setError(safeErrMsg(err));
      setDags([]);
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    if (!open) return;
    setSearch('');
    setError('');
    setSelected(null);
    setName('');
    setDescription('');
    setProjectId('');
    void loadDags('');
  }, [open, loadDags]);

  const choose = (dag: ExternalAirflowDagItem) => {
    if (dag.bound) return;
    setSelected(dag);
    setName(dag.dagDisplayName && dag.dagDisplayName !== dag.dagId ? dag.dagDisplayName : dag.dagId);
    setDescription(dag.description ?? '');
  };

  const handleBind = async () => {
    if (!selected || binding) return;
    setBinding(true);
    setError('');
    try {
      const created = await engineeringApi.bindExternalAirflowDag({
        dagId: selected.dagId,
        name: name.trim() || selected.dagId,
        description: description.trim(),
        projectId: projectId.trim() || undefined,
      });
      toast.success('已纳管外部 Airflow 3 DAG', `${created.name}（${selected.dagId}）`);
      onBound(created);
      onClose();
    } catch (err) {
      setError(safeErrMsg(err));
    } finally {
      setBinding(false);
    }
  };

  return (
    <Modal
      open={open}
      width={760}
      title="纳管自建 Airflow 3 既有 DAG"
      onClose={binding ? () => {} : onClose}
      hideClose={binding}
      footer={
        <>
          <Button disabled={binding} onClick={onClose}>取消</Button>
          <Button
            variant="primary"
            disabled={!selected || binding}
            loading={binding}
            onClick={() => void handleBind()}
          >
            确认纳管为工作台作业
          </Button>
        </>
      }
    >
      <div className="db-form-stack" style={{ gap: 12 }}>
        <div className="db-field__hint">
          发现自建 Apache Airflow 3.4.1 中的存量 Python / Spark / dbt DAG 并纳管至当前租户工作台。每个外部 DAG 仅允许单租户独占绑定，纳管后自动受工作台 ACL（查看 / 触发 / 补数 / 脱敏日志）管控。
        </div>

        <div className="row gap-2">
          <div style={{ flex: 1 }}>
            <SearchInput
              value={search}
              placeholder="按 DAG ID 搜索（回车或点击查询）…"
              onChange={setSearch}
              onKeyDown={(e) => {
                if (e.key === 'Enter') void loadDags(search);
              }}
            />
          </div>
          <Button icon="refresh" loading={loading} onClick={() => void loadDags(search)}>
            查询 DAG
          </Button>
        </div>

        {error ? <Alert tone="error">{error}</Alert> : null}

        {loading ? (
          <Spinner label="正在从 Airflow 3 拉取存量 DAG…" />
        ) : dags.length === 0 ? (
          <EmptyState
            icon="workflow"
            title="未发现可纳管的外部 Airflow DAG"
            description="仅展示非平台内部托管（非 uqp_*）的活跃 DAG；请确认自建 Airflow 3 已加载对应 DAG 文件。"
          />
        ) : (
          <div
            style={{
              maxHeight: 260,
              overflowY: 'auto',
              border: '1px solid var(--db-border-base)',
              borderRadius: 6,
            }}
          >
            <table className="db-table" style={{ margin: 0 }}>
              <thead>
                <tr>
                  <th>DAG ID</th>
                  <th>调度计划</th>
                  <th>标签</th>
                  <th>状态</th>
                  <th style={{ textAlign: 'right' }}>操作</th>
                </tr>
              </thead>
              <tbody>
                {dags.map((dag) => {
                  const isSelected = selected?.dagId === dag.dagId;
                  return (
                    <tr
                      key={dag.dagId}
                      style={{
                        background: isSelected ? 'var(--db-bg-accent-subtle, rgba(34, 114, 180, 0.08))' : undefined,
                        cursor: dag.bound ? 'default' : 'pointer',
                      }}
                      onClick={() => choose(dag)}
                    >
                      <td>
                        <div style={{ fontWeight: 600 }}><code>{dag.dagId}</code></div>
                        {dag.description ? (
                          <div className="db-muted" style={{ fontSize: 11 }}>{dag.description}</div>
                        ) : null}
                      </td>
                      <td className="db-nowrap">
                        <code>{dag.schedule || '按需触发'}</code>
                      </td>
                      <td>
                        <div className="db-tags">
                          {(dag.tags ?? []).slice(0, 4).map((t) => <Tag key={t}>{t}</Tag>)}
                        </div>
                      </td>
                      <td className="db-nowrap">
                        <div className="row gap-1">
                          <Tag tone={dag.isPaused ? 'neutral' : 'success'}>
                            {dag.isPaused ? '已暂停' : '运行中'}
                          </Tag>
                          {dag.bound ? (
                            <Tag tone="warning">
                              {dag.boundInCurrentTenant ? '本租户已绑' : '已被他租户占用'}
                            </Tag>
                          ) : null}
                        </div>
                      </td>
                      <td style={{ textAlign: 'right' }} className="db-nowrap">
                        <Button
                          size="small"
                          variant={isSelected ? 'primary' : 'ghost'}
                          disabled={dag.bound}
                          onClick={(e) => {
                            e.stopPropagation();
                            choose(dag);
                          }}
                        >
                          {dag.bound ? '已占用' : isSelected ? '已选中' : '选择'}
                        </Button>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}

        {selected ? (
          <div className="lh-card" style={{ padding: 12 }}>
            <div style={{ fontWeight: 600, fontSize: 13, marginBottom: 8 }}>
              纳管配置 · <code>{selected.dagId}</code>
            </div>
            <div className="db-form-stack" style={{ gap: 10 }}>
              <Field label="工作台显示名称" required>
                <Input
                  aria-label="外部 DAG 显示名称"
                  value={name}
                  onChange={(e) => setName(e.target.value)}
                  placeholder="例如：销售域 DBT 日报"
                />
              </Field>
              <Field label="项目 ID（可选，用于项目成员级 ACL 隔离）">
                <Input
                  aria-label="外部 DAG 项目 ID"
                  value={projectId}
                  onChange={(e) => setProjectId(e.target.value)}
                  placeholder="留空则按作业个人/租户 ACL 控制"
                />
              </Field>
              <Field label="说明">
                <Textarea
                  rows={2}
                  value={description}
                  onChange={(e) => setDescription(e.target.value)}
                  placeholder="补充该外部 DAG 的业务说明与责任人"
                />
              </Field>
            </div>
          </div>
        ) : null}
      </div>
    </Modal>
  );
};
