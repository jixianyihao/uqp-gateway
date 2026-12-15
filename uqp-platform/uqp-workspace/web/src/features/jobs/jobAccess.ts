import { WorkspaceHttpError } from '../../api/httpBackend';
import { engineeringApi, JOB_PROJECT_ID, type AirflowLogsResp, type JobAcl, type JobGrant, type JobProjectMembers, type JobRunItem } from '../../api/lakehouse/engineering';

export function projectMemberChange(projectId: string, loaded: JobProjectMembers | null, draft: string) {
  if (!loaded || projectId !== loaded.projectId || !JOB_PROJECT_ID.test(projectId)) return null;
  const next = new Set(draft.split(/\r?\n/).map((line) => line.trim()).filter(Boolean));
  const members = [...next];
  const removed = loaded.members.filter((id) => !next.has(id));
  return { members, removed, needsConfirmation: !members.length || !!removed.length };
}

export async function saveProjectMembers(loaded: JobProjectMembers, members: string[]) {
  const { projectId, revision } = loaded;
  // Older servers have no revision check. Compare the list before replacing it on those servers only.
  if (revision === undefined) {
    const latest = await engineeringApi.getProjectMembers(projectId);
    const before = new Set(loaded.members);
    if (latest.revision !== undefined || latest.members.length !== before.size || latest.members.some((id) => !before.has(id))) {
      return { saved: false, data: latest };
    }
  }
  return { saved: true, data: await engineeringApi.replaceProjectMembers({ projectId, members, revision }) };
}

export function jobEditConflict(error: unknown) {
  return error instanceof WorkspaceHttpError && error.status === 409;
}

export function jobAccessLost(error: unknown) {
  return error instanceof WorkspaceHttpError && [401, 403, 404].includes(error.status);
}

/** Changing a principal must not silently transfer another person's grants to the entire tenant. */
export function editGrant(entry: JobGrant, changes: Partial<JobGrant>, tenantId: string): JobGrant {
  const next = { ...entry, ...changes };
  if (entry.granteeKind !== next.granteeKind) {
    return {
      granteeKind: next.granteeKind,
      granteeId: next.granteeKind === 'TENANT' ? tenantId : '',
      permission: 'VIEWER',
      actions: [],
    };
  }
  if (next.permission === 'OWNER') next.actions = [];
  if (next.permission === 'VIEWER') next.actions = next.actions.filter((action) => action === 'LOG');
  return next;
}

export function prepareJobAcl(acl: JobAcl, tenantId: string): JobAcl {
  const projectId = acl.projectId?.trim() || null;
  if (projectId && !JOB_PROJECT_ID.test(projectId)) throw new Error('项目 ID 应以字母或数字开头，最长 64 位，可包含下划线、点和短横线');
  const seen = new Set<string>();
  const entries = acl.entries.map((entry) => {
    const tenant = entry.granteeKind === 'TENANT';
    const granteeId = tenant ? tenantId : entry.granteeId.trim();
    const key = `${entry.granteeKind}:${granteeId}`;
    if (!granteeId) throw new Error('请填写授权账号或移除空行');
    if (seen.has(key)) throw new Error('授权对象重复，请合并同一对象的权限');
    if (tenant && entry.permission === 'OWNER') throw new Error('仅可向个人授予所有者权限');
    seen.add(key);
    return editGrant(entry, { granteeId }, tenantId);
  });
  return { projectId, entries, revision: acl.revision };
}

export type RunDetailLogs = AirflowLogsResp | 'unverified' | null;

/** Always recheck this run's current access before requesting its separately authorized logs. */
export async function readRunDetail(id: string, current: () => boolean, show: (run: JobRunItem) => void): Promise<RunDetailLogs> {
  const run = await engineeringApi.getRun(id);
  if (!current()) return null;
  if (run.id !== id) throw new Error('返回的运行记录与请求不符');
  show(run);
  if (!run.canViewLogs || !run.hasAirflowLogs) return null;
  const logs = await engineeringApi.getRunAirflowLogs(id).catch((error: unknown) => {
    // Only the separately authorized log endpoint can signal an unverifiable historical binding.
    if (error instanceof WorkspaceHttpError && error.status === 404 && error.code === 'HOSTED_LOG_BINDING_UNAVAILABLE') {
      return 'unverified' as const;
    }
    throw error;
  });
  if (!current()) return null;
  if (logs === 'unverified') return logs;
  if (logs.runId !== id) throw new Error('返回的日志与运行记录不符');
  return logs;
}
