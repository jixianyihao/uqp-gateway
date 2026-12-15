import { useEffect, useRef, useState } from 'react';
import { engineeringApi, type PrepFlowItem, type PrepQualityResult, type PrepQualityCheck } from '../../api/lakehouse/engineering';
import { toQueryResult } from '../../api/lakehouse/http';
import type { ColumnType } from '../../api/WorkspaceBackend';
import { Alert, Button, DataGrid, EmptyState, Tag, toast } from '../../components';
import { formatCell, formatDuration } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { checkQualityResults, PrepQualitySummary } from './PrepQualitySummary';
import { prepQualityError } from './prepJob';
import { PrepJobModal } from './PrepJobModal';
import { PREP_STEP_LABELS } from './PrepStepModal';
import { columnProfile, inspectPreview, jobStatement, stageDefinition } from './prepStages';
import { openSqlInEditor, safeErrMsg } from './shared';

type View = '数据' | '字段' | 'SQL';
type Preview = ReturnType<typeof inspectPreview> & { quality: PrepQualityResult[] };
interface Props {
  flow: PrepFlowItem;
  saved: boolean;
  selected: number;
  ready: boolean;
  onSelect: (stage: number) => void;
}

// The parent keys this inspector by the entire source + ordered steps.
// Navigating between stages never changes the recipe or launches queries.
export function PrepInspector({ flow, saved, selected, ready, onSelect }: Props) {
  const navigate = useAppStore((s) => s.navigate);
  const [inputOf, setInputOf] = useState<number | null>(null);
  const [view, setView] = useState<View>('数据');
  const [previews, setPreviews] = useState<Record<number, Preview>>({});
  const [busy, setBusy] = useState<number | 'job' | null>(null);
  const [failure, setFailure] = useState<{ stage: number; message: string } | null>(null);
  const [checks, setChecks] = useState<PrepQualityCheck[]>([]);
  const [jobSql, setJobSql] = useState('');
  const active = useRef(false);
  useEffect(() => {
    active.current = true;
    return () => {
      active.current = false;
    };
  }, []);
  useEffect(() => {
    setInputOf(null);
  }, [selected]);
  const last = flow.steps.length;
  const stage = selected > 0 && inputOf === selected ? selected - 1 : selected;
  const preview = previews[stage];
  const result = toQueryResult(preview?.result, preview?.sql);
  const editable = flow.canEdit === true;
  const complete = Boolean(previews[last]);
  const stageTitle = (n: number) => (n === 0 ? '源表' : `第 ${n} 步 · ${PREP_STEP_LABELS[flow.steps[n - 1].type]}`);
  const run = async (target: number) => {
    if (!ready || busy !== null) return;
    setFailure(null);
    setBusy(target);
    setPreviews((prev) => {
      const rest = { ...prev };
      delete rest[target];
      return rest;
    });
    try {
      const response = await engineeringApi.previewPrepFlow(stageDefinition(flow, target));
      const quality = checkQualityResults(flow.steps.slice(0, target), response.qualityResults);
      const next = { ...inspectPreview(response), quality };
      if (active.current) setPreviews((prev) => ({ ...prev, [target]: next }));
    } catch (error) {
      if (active.current) {
        setPreviews({});
        setJobSql('');
        setFailure({ stage: target, message: safeErrMsg(error) });
      }
    } finally {
      if (active.current) setBusy(null);
    }
  };

  const review = async () => {
    if (!editable || !saved || !ready || !complete || busy !== null) return;
    setBusy('job');
    try {
      const compiled = await engineeringApi.compilePrepFlow({ ...stageDefinition(flow), purpose: 'JOB' });
      const error = prepQualityError(flow.steps, compiled.qualityChecks);
      if (error) throw new Error(error);
      const sql = jobStatement(compiled);
      if (active.current) {
        setChecks(compiled.qualityChecks ?? []);
        setJobSql(sql);
      }
    } catch (error) {
      if (active.current) {
        setPreviews({});
        setJobSql('');
        toast.error('无法生成作业', safeErrMsg(error));
      }
    } finally {
      if (active.current) setBusy(null);
    }
  };
  return (
    <section className="lh-pane">
      <div className="lh-pane__head prep-row">
        <span>{stageTitle(selected)}</span>
        <div className="row gap-1">
          {selected > 0 &&
            (['输入', '输出'] as const).map((label, index) => (
              <Button
                size="small"
                key={label}
                aria-pressed={index === Number(stage === selected)}
                variant={index === Number(stage === selected) ? 'default' : 'ghost'}
                onClick={() => setInputOf(index === 0 ? selected : null)}
              >
                {label}
              </Button>
            ))}
          <Button
            size="small"
            icon="play"
            disabled={!ready || busy !== null}
            loading={busy === stage}
            onClick={() => void run(stage)}
          >
            {stage === 0 ? '预览源表' : `预览至第 ${stage} 步`}
          </Button>
        </div>
      </div>
      <div className="lh-pane__body prep-inspect">
        <div className="prep-row">
          <div className="row gap-1">
            {(['数据', '字段', 'SQL'] as const).map((label) => (
              <Button
                size="small"
                key={label}
                variant={view === label ? 'default' : 'ghost'}
                aria-pressed={view === label}
                onClick={() => setView(label)}
              >
                {label}
              </Button>
            ))}
          </div>
          <span className="muted" role="status">
            {busy === stage
              ? '正在执行只读查询…'
              : result
                ? `${result.columns.length} 列 · 返回 ${result.rows.length} 行 · ${formatDuration(result.durationMs ?? 0)}`
                : `${stageTitle(stage)} · 最多 200 行`}
          </span>
        </div>
        {preview && <PrepQualitySummary results={preview.quality} />}
        {failure?.stage === stage ? (
          <Alert tone="error" title={`${stageTitle(stage)} 预览失败`}>
            {failure.message}
          </Alert>
        ) : !result ? (
          <EmptyState
            icon="play-circle"
            title={busy === stage ? '正在预览' : ready ? '查看这一步的数据' : '请选择数据源和表'}
            description={
              !ready
                ? '选择有权访问的数据表后即可预览。'
                : stage !== selected
                  ? '输入取自上一步输出，点击预览可独立查询。'
                  : '点击预览只执行到当前节点。修改源表或转换步骤后需要重新预览。'
            }
          />
        ) : view === '数据' ? (
          <div className="prep-result">
            <DataGrid
              ariaLabel="数据准备预览结果"
              columns={result.columns}
              rows={result.rows}
              formatCell={(value, col) => formatCell(value, (col.type ?? 'string') as ColumnType)}
            />
          </div>
        ) : view === '字段' ? (
          <div className="prep-profile">
            <table className="db-table">
              <thead>
                <tr>
                  <th>字段</th>
                  <th>类型</th>
                  <th>空值</th>
                  <th>非空去重数</th>
                </tr>
              </thead>
              <tbody>
                {result.columns.map((col, i) => {
                  const profile = columnProfile(result.rows, i);
                  return (
                    <tr key={i}>
                      <td>{col.name}</td>
                      <td>{col.type}</td>
                      <td>{profile.missing}</td>
                      <td>{profile.distinct}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        ) : (
          <>
            <pre className="db-sqlblock">{preview.sql}</pre>
            <div>
              <Button
                size="small"
                icon="terminal"
                disabled={flow.sourceEngine.toUpperCase() !== 'TRINO'}
                title="SQL 编辑器仅支持 Trino，Spark SQL 请在数据准备中预览"
                onClick={() =>
                  openSqlInEditor(`${flow.name} · ${stageTitle(stage)}预览`, preview.sql, {
                    cid: flow.sourceCid,
                    engine: flow.sourceEngine,
                    catalog: flow.sourceCatalog,
                    schema: flow.sourceSchema,
                  })
                }
              >
                在编辑器打开预览 SQL
              </Button>
            </div>
          </>
        )}
        {result && (
          <small className="muted">本次预览最多返回 200 行。字段统计只覆盖返回的行，输入和输出分别执行查询。</small>
        )}
      </div>
      <div className="prep-row prep-handoff">
        <div>
          <Tag tone={complete ? 'success' : 'neutral'}>{complete ? '全流程已预览' : '待预览全流程'}</Tag>
          <p className="muted">
            {!editable
              ? '仅查看 · 预览使用本人的表权限。'
              : !saved
                ? '创建作业前请先保存当前流程。'
                : complete
                  ? '可核对正式 SQL 和执行时间。'
                  : '运行至最后一步后可核对作业。'}
          </p>
        </div>
        <div className="row gap-2">
          {stage !== last && (
            <Button
              disabled={busy !== null || !ready}
              loading={busy === last}
              onClick={() => {
                setInputOf(null);
                onSelect(last);
                void run(last);
              }}
            >
              预览全流程
            </Button>
          )}
          {editable && (
            <Button
              variant="primary"
              icon="nav-jobs"
              disabled={!ready || !saved || !complete || busy !== null}
              loading={busy === 'job'}
              onClick={() => void review()}
            >
              核对作业
            </Button>
          )}
        </div>
      </div>
      {editable && jobSql && (
        <PrepJobModal
          flow={flow}
          sql={jobSql}
          qualityChecks={checks}
          onClose={() => setJobSql('')}
          onSaved={(job) => {
            if (!active.current) return;
            toast.success('作业草稿已保存', job.name);
            navigate('jobs');
          }}
        />
      )}
    </section>
  );
}
