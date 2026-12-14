import React, { useState } from 'react';
import { engineeringApi, type JobAcl, type JobGrant, type JobItem } from '../../api/lakehouse/engineering';
import { Alert, Button, Checkbox, Field, IconButton, Input, Modal, Select, toast } from '../../components';
import { safeErrMsg } from '../../pages/lakehouse/shared';
import { editGrant, jobAccessLost, jobEditConflict, prepareJobAcl } from './jobAccess';

interface Props {
  job: JobItem;
  initial: JobAcl;
  onClose: () => void;
  onRefresh: () => void;
}

export const JobAclModal: React.FC<Props> = ({ job, initial, onClose, onRefresh }) => {
  const [project, setProject] = useState(initial.projectId ?? '');
  const [entries, setEntries] = useState(initial.entries);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const scoped = !!project.trim();

  const change = (index: number, patch: Partial<JobGrant>) => {
    setEntries((prev) => prev.map((entry, i) => i === index ? editGrant(entry, patch, job.tenantId) : entry));
    setError('');
  };

  const save = async () => {
    setSaving(true);
    setError('');
    try {
      const acl = prepareJobAcl({
        projectId: job.canBindProject ? project : initial.projectId,
        entries,
        revision: initial.revision,
      }, job.tenantId);
      await engineeringApi.replaceJobAcl(job.id, acl);
      toast.success('已更新作业授权', job.name);
      onRefresh();
    } catch (err) {
      if (jobEditConflict(err)) {
        toast.error('作业授权已被他人修改，本次未保存', '请重新打开授权窗口，核对最新权限后再编辑。');
        onRefresh();
      } else if (jobAccessLost(err)) {
        toast.error('无法更新作业授权', safeErrMsg(err));
        onRefresh();
      } else {
        setError(safeErrMsg(err));
      }
    } finally {
      setSaving(false);
    }
  };

  return (
    <Modal
      open
      title={`作业授权 · ${job.name}`}
      width={720}
      onClose={() => { if (!saving) onClose(); }}
      footer={
        <>
          <Button disabled={saving} onClick={onClose}>取消</Button>
          <Button variant="primary" loading={saving} onClick={() => void save()}>保存授权</Button>
        </>
      }
    >
      <div className="db-form-stack">
        <Field
          label={`项目 ID（可选） · 作业所有者 ${job.owner}`}
          hint={job.canBindProject ? '项目 ID 由管理员提供，留空可解除绑定。' : '仅作业的原始所有者可以更改项目绑定。'}
        >
          <Input
            aria-label="项目 ID"
            maxLength={64}
            value={project}
            placeholder="未绑定项目"
            disabled={saving || !job.canBindProject}
            onChange={(e) => setProject(e.target.value)}
          />
        </Field>
        <div className="row" style={{ justifyContent: 'space-between' }}>
          <strong>授权对象</strong>
          <Button
            size="small"
            icon="plus"
            disabled={saving}
            onClick={() => setEntries([...entries, { granteeKind: 'USER', granteeId: '', permission: 'VIEWER', actions: [] }])}
          >
            添加授权
          </Button>
        </div>
        {entries.map((entry, index) => {
          const owner = entry.permission === 'OWNER';
          const tenant = entry.granteeKind === 'TENANT';
          const toggle = (action: 'RUN' | 'LOG', checked: boolean) =>
            change(index, { actions: checked ? [...entry.actions, action] : entry.actions.filter((a) => a !== action) });
          return (
            <div className="db-job-grant row gap-2" key={index}>
              <Select
                aria-label={`授权对象 ${index + 1}`}
                value={entry.granteeKind}
                options={[{ value: 'USER', label: '个人' }, { value: 'TENANT', label: '全租户' }]}
                disabled={saving}
                onChange={(value) => change(index, { granteeKind: value as JobGrant['granteeKind'] })}
              />
              <div style={{ flex: '1 0 120px' }}>
                <Input
                  aria-label={`授权账号 ${index + 1}`}
                  maxLength={128}
                  value={tenant ? job.tenantId : entry.granteeId}
                  placeholder="输入账号"
                  disabled={saving || tenant}
                  onChange={(e) => change(index, { granteeId: e.target.value })}
                />
              </div>
              <Select
                aria-label={`权限级别 ${index + 1}`}
                value={entry.permission}
                options={[
                  { value: 'VIEWER', label: '查看者' },
                  { value: 'EDITOR', label: '编辑者' },
                  { value: 'OWNER', label: '所有者', disabled: tenant },
                ]}
                disabled={saving}
                onChange={(value) => change(index, { permission: value as JobGrant['permission'] })}
              />
              <Checkbox
                label="运行"
                checked={owner || entry.actions.includes('RUN')}
                disabled={saving || entry.permission !== 'EDITOR'}
                onChange={(checked) => toggle('RUN', checked)}
              />
              <Checkbox
                label="看日志"
                checked={owner || entry.actions.includes('LOG')}
                disabled={saving || owner}
                onChange={(checked) => toggle('LOG', checked)}
              />
              <IconButton
                icon="trash"
                label={`移除授权 ${entry.granteeId || index + 1}`}
                disabled={saving}
                onClick={() => setEntries(entries.filter((_, i) => i !== index))}
              />
            </div>
          );
        })}
        {!entries.length ? (
          <Alert tone="info" title="保存后仅作业所有者可访问" />
        ) : (
          <div className="db-muted">
            {scoped
              ? '个人账号必须属于该项目。全租户授权仅适用于当前租户中该项目的成员。'
              : '全租户授权适用于当前租户的所有成员。'}
            查看者可单独获准看日志。编辑者可分别获准运行和看日志。所有者拥有全部作业权限，包括删除和管理授权。
          </div>
        )}
        {error && <Alert tone="error" title="保存失败">{error}</Alert>}
      </div>
    </Modal>
  );
};
