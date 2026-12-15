import type { PrepQualityResult, PrepStep } from '../../api/lakehouse/engineering';
import { Tag } from '../../components';
import { prepQualityActions } from './prepStages';

const integer = (v: unknown): v is string => typeof v === 'string' && /^(?:0|[1-9][0-9]{0,18})$/.test(v);

export function checkQualityResults(steps: PrepStep[], results: PrepQualityResult[] = []) {
  const rules = steps.filter(step => step.type === 'QUALITY');
  if (!Array.isArray(results) || rules.length !== results.length || rules.some((step, index) => {
    const result = results[index];
    return !result || !step.ruleKey || !step.action || result.ruleKey !== step.ruleKey || result.action !== step.action
      || !integer(result.checkedRows) || !integer(result.failedRows)
      || BigInt(result.checkedRows) > BigInt('9223372036854775807')
      || BigInt(result.failedRows) > BigInt(result.checkedRows)
      || (step.action === 'FAIL' && result.failedRows !== '0');
  })) throw new Error('质量统计缺失或与本次规则不符，已停止预览。');
  return results;
}

export function PrepQualitySummary({ results }: { results: PrepQualityResult[] }) {
  if (!results.length) return null;
  return (
    <section aria-label="质量统计" className="prep-profile">
      <strong>质量检查 · {results.length} 条</strong>
      <p className="muted">每条规则分别扫描该步骤的完整输入。输入可能不同，异常行数不能相加。</p>
      <table className="db-table">
        <thead><tr><th>规则</th><th>检查行数</th><th>异常行数</th><th>通过率</th><th>处理动作</th></tr></thead>
        <tbody>
          {results.map(({ ruleKey, action, checkedRows, failedRows }) => {
            const checked = BigInt(checkedRows);
            const failed = BigInt(failedRows);
            // Do not round a small nonzero failure count into an apparent 100% pass.
            const basisPoints = checked ? Number(((checked - failed) * BigInt(10000)) / checked) : 0;
            return (
              <tr key={ruleKey}>
                <td><code>{ruleKey}</code></td>
                <td>{checked.toLocaleString('zh-CN')}</td>
                <td><Tag tone={failed ? 'warning' : 'neutral'}>{failed.toLocaleString('zh-CN')}</Tag></td>
                <td>{checked ? (basisPoints / 100).toFixed(2) + '%' : '无输入'}</td>
                <td>{prepQualityActions[action]}</td>
              </tr>
            );
          })}
        </tbody>
      </table>
    </section>
  );
}
