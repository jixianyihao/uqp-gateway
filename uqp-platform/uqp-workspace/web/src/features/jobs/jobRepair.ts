import { WorkspaceHttpError } from '../../api/httpBackend';
import {
  engineeringApi,
  type JobRunItem,
  type RepairImpact,
  type RepairReceipt,
  type RepairRequest,
} from '../../api/lakehouse/engineering';
import { requestKey } from '../../lib/requestKey';
import { jobAccessLost } from './jobAccess';

export interface RepairPlan {
  impact: RepairImpact;
  body: RepairRequest;
}

export type RepairOutcome = { impact: RepairImpact } | { error: string };
export type RepairResult = { receipt: RepairReceipt } | 'denied' | 'rejected' | 'unknown';

const taskKey = /^[a-zA-Z][a-zA-Z0-9_]{0,63}$/;
const refreshPrompt = '无法核对运行版本或节点状态，请刷新运行详情后重新选择。';

function isKeyList(keys: unknown): keys is string[] {
  return Array.isArray(keys) && keys.every((key) => typeof key === 'string' && taskKey.test(key))
    && new Set(keys).size === keys.length;
}

export function repairScope(run: JobRunItem) {
  const { sourceRunId, selectedKeys, effectiveKeys, inheritedKeys, excludedKeys } = run;
  if (run.triggerType !== 'REPAIR' || !sourceRunId || sourceRunId === run.id || !/^[a-zA-Z0-9_-]{1,40}$/.test(sourceRunId)
      || !isKeyList(selectedKeys) || !selectedKeys.length || !isKeyList(effectiveKeys)
      || !isKeyList(inheritedKeys) || !isKeyList(excludedKeys)
      || !selectedKeys.every((key) => effectiveKeys.includes(key))
      || !isKeyList([...effectiveKeys, ...inheritedKeys, ...excludedKeys])) return;
  return { sourceRunId, selectedKeys, effectiveKeys, inheritedKeys, excludedKeys };
}

export function matchesImpact(impact: RepairImpact, selected: string[], nodes: Map<string, string>) {
  if (!impact || !isKeyList(selected) || !selected.length || selected.some((key) => nodes.get(key) !== 'FAILED')) return false;
  const { selectedKeys, effectiveKeys, blockers, outsideKeys, inheritedKeys, canSubmit, reason, previewSha256 } = impact;
  for (const keys of [selectedKeys, effectiveKeys, blockers, outsideKeys, inheritedKeys]) {
    if (!isKeyList(keys) || keys.some((key) => !nodes.has(key))) return false;
  }
  if (typeof canSubmit !== 'boolean' || typeof reason !== 'string' || typeof previewSha256 !== 'string') return false;
  if (canSubmit ? blockers.length || reason.trim() || !/^[a-f0-9]{64}$/.test(previewSha256)
    : !reason.trim() || previewSha256 !== '') return false;
  const effective = new Set(effectiveKeys);
  const outside = new Set(outsideKeys);
  // Never join a newer graph to a stale timeline. Only a server-verified ancestor may be reused.
  return selected.length === selectedKeys.length && selected.every((key) => selectedKeys.includes(key) && effective.has(key))
    && effective.size + outside.size === nodes.size && !outsideKeys.some((key) => effective.has(key))
    && effectiveKeys.every((key) => nodes.get(key) !== 'SUCCEEDED')
    && blockers.every((key) => outside.has(key) && nodes.get(key) !== 'SUCCEEDED')
    && inheritedKeys.every((key) => outside.has(key) && nodes.get(key) === 'SUCCEEDED');
}

export async function readRepairImpact(runId: string, nodes: Map<string, string>, selected: string[],
  current: () => boolean, onAccessLost: () => void): Promise<RepairOutcome | undefined> {
  if (!current() || !selected.length || new Set(selected).size !== selected.length
      || selected.some((key) => nodes.get(key) !== 'FAILED')) return;
  try {
    const impact = await engineeringApi.previewRunRepair(runId, selected);
    if (!current()) return;
    return matchesImpact(impact, selected, nodes) ? { impact } : { error: refreshPrompt };
  } catch (error) {
    if (!current()) return;
    if (jobAccessLost(error)) {
      onAccessLost();
      return;
    }
    return { error: error instanceof WorkspaceHttpError && [400, 409].includes(error.status)
      ? refreshPrompt : '暂时无法核对影响范围，请稍后重试。' };
  }
}

export function prepareRepair(impact: RepairImpact, selected: string[], nodes: Map<string, string>): RepairPlan | undefined {
  if (!matchesImpact(impact, selected, nodes) || !impact.canSubmit) return;
  const { selectedKeys, effectiveKeys, previewSha256 } = impact;
  return { impact, body: { selectedKeys: [...selectedKeys], effectiveKeys: [...effectiveKeys], previewSha256, requestKey: requestKey() } };
}

export async function submitRepair(runId: string, body: RepairRequest, current: () => boolean): Promise<RepairResult | undefined> {
  if (!current()) return;
  try {
    const receipt = await engineeringApi.submitRunRepair(runId, body);
    if (!current()) return;
    if (typeof receipt.runId !== 'string' || !/^run-fix-[a-f0-9]{12}$/.test(receipt.runId)
        || receipt.sourceRunId !== runId || receipt.runId === runId || typeof receipt.created !== 'boolean') return 'unknown';
    return { receipt };
  } catch (error) {
    if (!current()) return;
    if (jobAccessLost(error)) return 'denied';
    if (error instanceof WorkspaceHttpError && [400, 409].includes(error.status)) return 'rejected';
    return 'unknown';
  }
}
