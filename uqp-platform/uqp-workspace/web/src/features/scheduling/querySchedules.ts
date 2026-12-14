import type { JobItem } from '../../api/lakehouse/engineering';
import { enc, lhRequest } from '../../api/lakehouse/http';
import type { SavedQuery } from '../../store/types';

export type Plan = Pick<JobItem, 'name' | 'scheduleCron' | 'timezone' | 'enabled'>;
type Revision = Pick<JobItem, 'id' | 'updatedAt'>;

const endpoint = (id: string) => `/ws/api/v1/queries/${enc(id)}/schedules`;
const fields = ({ name, scheduleCron, timezone, enabled }: Plan): Plan => ({
  name: name.trim(),
  scheduleCron: scheduleCron.trim(),
  timezone,
  enabled,
});

function checked(job: JobItem, id?: string): JobItem {
  if (
    !job?.id ||
    !job.updatedAt ||
    (id !== undefined && job.id !== id) ||
    typeof job.name !== 'string' ||
    typeof job.scheduleCron !== 'string' ||
    typeof job.timezone !== 'string' ||
    typeof job.enabled !== 'boolean'
  ) {
    throw new Error('无法核对计划回执，请重新加载后确认实际状态。');
  }
  return job;
}

export async function scheduledQueryIds(): Promise<Set<string>> {
  const { queryIds } = await lhRequest<{ queryIds: string[] }>('GET', '/ws/api/v1/query-schedules');
  if (!Array.isArray(queryIds) || queryIds.some((id) => typeof id !== 'string')) throw new Error('无法核对调度清单。');
  return new Set(queryIds);
}

export async function listSchedules(queryId: string): Promise<JobItem[]> {
  const { jobs } = await lhRequest<{ jobs: JobItem[] }>('GET', endpoint(queryId));
  if (!Array.isArray(jobs)) throw new Error('无法读取查询计划，请重新加载。');
  return jobs.map((job) => checked(job));
}

export async function createSchedule(query: Pick<SavedQuery, 'id' | 'updatedAt'>, plan: Plan) {
  return checked(
    await lhRequest<JobItem>('POST', endpoint(query.id), {
      ...fields(plan),
      expectedQueryUpdatedAt: query.updatedAt,
    }),
  );
}

export async function updateSchedule(queryId: string, job: Revision, plan: Plan) {
  return checked(
    await lhRequest<JobItem>('PUT', `${endpoint(queryId)}/${enc(job.id)}`, {
      ...fields(plan),
      expectedUpdatedAt: job.updatedAt,
    }),
    job.id,
  );
}
