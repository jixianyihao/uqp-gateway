import type { QueryError, QueryResult, RunOptions, RunOutcome } from '../types';
import { buildPlan, createExecutionContext, executeStatement } from './executor';
import { parseStatement, SqlError } from './parser';
import { splitStatementSlices } from './tokenizer';

/** 1-based line and column of an offset inside the original SQL text. */
export function positionOf(sql: string, offset: number): { line: number; column: number } {
  let line = 1;
  let lastNewline = -1;
  const limit = Math.min(offset, sql.length);
  for (let index = 0; index < limit; index += 1) {
    if (sql[index] === '\n') {
      line += 1;
      lastNewline = index;
    }
  }
  return { line, column: limit - lastNewline };
}

/** 将引擎内部异常转换为统一查询错误结构。 */
export function toQueryError(sql: string, error: SqlError, statementIndex: number): QueryError {
  const { line, column } = positionOf(sql, error.pos);
  const message =
    error.code === 'PARSE_SYNTAX_ERROR'
      ? `[${error.code}] ${error.message} (line ${line}, pos ${column})`
      : `[${error.code}] ${error.message}`;
  return { message, line, column, statementIndex, code: error.code };
}

function cancelledError(statementIndex: number): QueryError {
  return {
    message: '[CANCELLED] The query was cancelled.',
    line: 1,
    column: 1,
    statementIndex,
    code: 'CANCELLED',
  };
}

/** Waits for the simulated latency. Resolves to `true` when the run was cancelled. */
function waitForDelay(ms: number, signal?: AbortSignal): Promise<boolean> {
  if (signal?.aborted) return Promise.resolve(true);
  if (ms <= 0) return Promise.resolve(false);
  return new Promise((resolve) => {
    const onAbort = (): void => {
      clearTimeout(timer);
      signal?.removeEventListener('abort', onAbort);
      resolve(true);
    };
    const timer = setTimeout(() => {
      signal?.removeEventListener('abort', onAbort);
      resolve(false);
    }, ms);
    signal?.addEventListener('abort', onAbort, { once: true });
  });
}

/**
 * Runs a SQL script against the in-memory sample data.
 *
 * The run stops at the first failing statement and returns the results that
 * were produced so far together with the error.
 */
export async function runQuery(sql: string, options: RunOptions = {}): Promise<RunOutcome> {
  const slices = splitStatementSlices(sql);

  const cancelled = await waitForDelay(options.delayMs ?? 900, options.signal);
  if (cancelled) return { results: [], error: cancelledError(0) };

  const ctx = createExecutionContext({
    defaultCatalog: options.defaultCatalog,
    defaultSchema: options.defaultSchema,
    parameters: options.parameters,
    sourceSql: sql,
  });

  const results: QueryResult[] = [];

  for (let index = 0; index < slices.length; index += 1) {
    if (options.signal?.aborted) {
      return { results, error: cancelledError(index) };
    }
    const slice = slices[index];
    const started = Date.now();
    try {
      const statement = parseStatement(slice.text, slice.start, options.parameters ?? {});
      const executed = executeStatement(statement, ctx, options.limit);
      results.push({
        columns: executed.columns,
        rows: executed.rows,
        rowCount: executed.rows.length,
        truncated: executed.truncated,
        durationMs: Date.now() - started,
        statementIndex: index,
        statementText: slice.text,
      });
    } catch (error) {
      if (error instanceof SqlError) {
        return { results, error: toQueryError(sql, error, index) };
      }
      const message = error instanceof Error ? error.message : String(error);
      return {
        results,
        error: toQueryError(sql, new SqlError('EXECUTION_ERROR', message || '查询执行异常', slice.start), index),
      };
    }
  }

  return { results };
}

/** Returns a readable physical plan for a statement. */
export function explain(
  sql: string,
  options: Pick<RunOptions, 'defaultCatalog' | 'defaultSchema' | 'parameters'> = {},
): { plan: string; error?: QueryError } {
  const slices = splitStatementSlices(sql);
  if (!slices.length) return { plan: '' };
  const slice = slices[0];
  try {
    const statement = parseStatement(slice.text, slice.start, options.parameters ?? {});
    const ctx = createExecutionContext({
      defaultCatalog: options.defaultCatalog,
      defaultSchema: options.defaultSchema,
      parameters: options.parameters,
      sourceSql: sql,
    });
    return { plan: buildPlan(statement, ctx) };
  } catch (error) {
    if (error instanceof SqlError) {
      return { plan: '', error: toQueryError(sql, error, 0) };
    }
    const message = error instanceof Error ? error.message : String(error);
    return {
      plan: '',
      error: toQueryError(sql, new SqlError('EXECUTION_ERROR', message || '执行计划生成异常', slice.start), 0),
    };
  }
}
