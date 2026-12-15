import { WorkspaceHttpError } from '../../api/httpBackend';
import { analyticsApi } from '../../api/lakehouse/analytics';
import { compareAnswer, type BenchmarkCase, type BenchmarkResult } from './genieBenchmark';

export interface BenchmarkOwner {
  tenant: string;
  account: string;
  spaceId: string;
}

// Poll identity before and after each network request. The server also checks the live session
// against the original account and tenant before resolving the question or touching a business table.
export async function runBenchmark(
  entries: BenchmarkCase[],
  owner: BenchmarkOwner,
  current: () => boolean,
  stop: () => boolean,
  progress: (count: number) => void,
) {
  const results: BenchmarkResult[] = [];
  for (const entry of entries) {
    if (stop()) break;
    if (!current()) return null;
    const started = Date.now();
    try {
      const answer = await analyticsApi.benchmarkGenie(owner.spaceId, entry.question, entry.context, owner.account, owner.tenant);
      if (!current() || answer.spaceId !== owner.spaceId || answer.account !== owner.account || answer.question !== entry.question) {
        return null;
      }
      results.push(await compareAnswer(entry, answer));
    } catch (error) {
      if (!current()) return null;
      if (error instanceof WorkspaceHttpError && [401, 403, 404].includes(error.status)) {
        throw error;
      }
      results.push({ id: entry.id, status: 'UNAVAILABLE', durationMs: Math.max(0, Date.now() - started) });
      if (error instanceof WorkspaceHttpError && error.status === 429) break;
    }
    if (!current()) return null;
    progress(results.length);
  }
  return results;
}
