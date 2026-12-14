import React, { useState } from 'react';
import { engineeringApi, JOB_PROJECT_ID, type JobProjectMembers } from '../../api/lakehouse/engineering';
import { Alert, Button, Checkbox, Field, Input, Modal, Textarea, toast } from '../../components';
import { safeErrMsg } from '../../pages/lakehouse/shared';
import { jobAccessLost, jobEditConflict, projectMemberChange, saveProjectMembers } from './jobAccess';

interface Props {
  tenantId: string;
  onClose: () => void;
  onRefresh: () => void;
}

export const JobProjectMembersModal: React.FC<Props> = ({ tenantId, onClose, onRefresh }) => {
  const [projectId, setProjectId] = useState('');
  const [loaded, setLoaded] = useState<JobProjectMembers | null>(null);
  const [draft, setDraft] = useState('');
  const [confirmed, setConfirmed] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const valid = JOB_PROJECT_ID.test(projectId);
  const change = projectMemberChange(projectId, loaded, draft);
  const invalidMember = change?.members.some((account) => account.length > 128);
  const canSave = change && !invalidMember && (!change.needsConfirmation || confirmed);

  const reset = () => {
    setLoaded(null);
    setDraft('');
    setConfirmed(false);
    setError('');
  };

  const load = async () => {
    if (busy || !valid || loaded) return;
    setBusy(true);
    reset();
    try {
      const data = await engineeringApi.getProjectMembers(projectId);
      setLoaded(data);
      setDraft(data.members.join('\n'));
    } catch (err) {
      setError(safeErrMsg(err));
    } finally {
      setBusy(false);
    }
  };

  const save = async () => {
    if (busy || !loaded || !canSave || !change) return;
    setBusy(true);
    setError('');
    try {
      const { saved, data } = await saveProjectMembers(loaded, change.members);
      if (!saved) {
        setLoaded(data);
        setDraft(data.members.join('\n'));
        setConfirmed(false);
        setError('其他管理员已更新名单。本次未保存，已载入最新名单，请重新编辑。');
        return;
      }
      toast.success('已更新项目成员', `${projectId} · ${data.members.length} 人`);
      onRefresh();
    } catch (err) {
      if (jobEditConflict(err)) {
        reset();
        setError('项目成员已被其他管理员修改，本次未保存。请重新加载成员后再编辑。');
      } else {
        if (jobAccessLost(err)) reset();
        setError(safeErrMsg(err));
      }
    } finally {
      setBusy(false);
    }
  };

  return (
    <Modal
      open
      title={`项目成员 · 当前租户 ${tenantId}`}
      onClose={() => { if (!busy) onClose(); }}
      footer={
        <>
          <Button disabled={busy} onClick={onClose}>取消</Button>
          <Button variant="primary" disabled={!canSave} loading={busy && !!loaded} onClick={() => void save()}>
            保存成员
          </Button>
        </>
      }
    >
      <div className="db-form-stack">
        <Field
          label="项目 ID"
          hint="先加载成员名单。新项目会在首次保存时创建。"
          error={projectId && !valid ? '请以字母或数字开头，最长 64 位，可包含下划线、点和短横线。' : undefined}
        >
          <div className="row gap-2">
            <Input
              aria-label="项目 ID"
              placeholder="例如 retail"
              value={projectId}
              disabled={busy || !!loaded}
              onChange={(e) => { setProjectId(e.target.value.trim()); setError(''); }}
            />
            {loaded ? (
              <Button disabled={busy} onClick={reset}>切换项目</Button>
            ) : (
              <Button disabled={!valid} loading={busy} onClick={() => void load()}>加载成员</Button>
            )}
          </div>
        </Field>
        {change && (
          <>
            <Field
              label={`成员账号（${change.members.length} 人）`}
              hint="每行一个账号。保存将替换本项目的完整名单。新增成员仍需获得作业授权。"
              error={invalidMember ? '单个账号不能超过 128 个字符' : undefined}
            >
              <Textarea
                aria-label="成员账号"
                rows={7}
                value={draft}
                placeholder="当前暂无成员"
                disabled={busy}
                onChange={(e) => { setDraft(e.target.value); setConfirmed(false); setError(''); }}
              />
            </Field>
            {change.needsConfirmation && (
              <Alert tone="warning" title={change.members.length ? `将移除 ${change.removed.length} 名成员` : '将保存空成员名单'}>
                {change.removed.length > 0 && <div style={{ overflowWrap: 'anywhere' }}>{change.removed.join('、')}</div>}
                <p>移除成员会影响该项目下的全部作业，并清除被移除成员的个人授权。重新加入项目后需重新授权。</p>
                <Checkbox
                  label={change.members.length ? '确认移除以上成员' : '确认保存空名单'}
                  checked={confirmed}
                  disabled={busy}
                  onChange={setConfirmed}
                />
              </Alert>
            )}
          </>
        )}
        {error && <Alert tone="error" title={error} />}
      </div>
    </Modal>
  );
};
