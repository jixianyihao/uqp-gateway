import { useEffect, useRef, useState } from 'react';
import { type GenieSpaceItem } from '../../api/lakehouse/analytics';
import { toast } from '../../components';
import { downloadText } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { parseBenchmarkFile, serializeBenchmarkFile, validateBenchmarkText } from './benchmarkFile';
import { captureBaseline, hashText, type BenchmarkSuite } from './genieBenchmark';
import type { Turn } from './genieThread';
import { runBenchmark } from './runBenchmark';

type Mode = 'idle' | 'capture' | 'import' | 'run';

export function useBenchmark(space: GenieSpaceItem, onAccessLost: () => void) {
  const account = useAppStore(state => state.userAccount);
  const [suite, setSuite] = useState<BenchmarkSuite>({ version: 1, scope: '', cases: [], history: [] });
  const [open, setOpen] = useState(false);
  const [mode, setMode] = useState<Mode>('idle');
  const [progress, setProgress] = useState(0);
  const lock = useRef(false);
  const stop = useRef(false);
  const alive = useRef(false);
  useEffect(() => {
    alive.current = true;
    return () => {
      alive.current = false;
      stop.current = true;
    };
  }, []);

  const invalidate = () => {
    alive.current = false;
    stop.current = true;
    setOpen(false);
    setSuite({ version: 1, scope: '', cases: [], history: [] });
    onAccessLost();
  };
  const current = () => {
    const state = useAppStore.getState();
    return alive.current && !!account && account === state.userAccount && space.tenantId === state.tenantId;
  };
  const scope = () => hashText(JSON.stringify([space.tenantId, account, space.id]));
  const operation = async (kind: Mode, perform: () => Promise<void>) => {
    if (!current() || lock.current) return;
    lock.current = true;
    setMode(kind);
    try {
      if (!globalThis.crypto?.subtle) {
        toast.error('评测需要 HTTPS 或可信本机环境');
        return;
      }
      await perform();
    } catch (error) {
      if (!current()) return;
      if (kind === 'run') {
        invalidate();
      } else {
        toast.error(error instanceof Error ? error.message : '无法核对评测数据');
      }
    } finally {
      lock.current = false;
      if (alive.current) setMode('idle');
    }
  };
  const capture = (turn: Turn) => operation('capture', async () => {
    const message = turn.response;
    if (!message || message.account !== account || message.spaceId !== space.id || message.question !== turn.question) {
      throw new Error('回答与当前问数空间或账号不匹配');
    }
    if (suite.cases.length >= 20) throw new Error('已达 20 题上限，请先整理题库');
    validateBenchmarkText(turn.question, true);
    const entry = await captureBaseline(turn.question, turn.context, message);
    const fingerprint = await scope();
    if (!current()) return;
    if (suite.cases.some(item => item.id === entry.id)) {
      toast.warning('这道题已有基准。若要替换，请先移除原题及其记录。');
    } else {
      setSuite({ ...suite, scope: fingerprint, cases: [...suite.cases, entry] });
      toast.success('已设为基准', '仅在本页保留，离开前可从问数评测导出。');
    }
  });
  const run = (name: string) => operation('run', async () => {
    const label = name.trim();
    if (!suite.cases.length || !label || label.length > 48) return;
    try {
      validateBenchmarkText(label);
    } catch {
      toast.error('评测名称请使用普通文本，移除代码及控制字符');
      return;
    }
    stop.current = false;
    setProgress(0);
    if (await scope() !== suite.scope) throw new Error();
    const owner = { account, tenant: space.tenantId, spaceId: space.id };
    const results = await runBenchmark(suite.cases, owner, current, () => stop.current, setProgress);
    if (!current()) return;
    if (!results) throw new Error();
    if (results.length < suite.cases.length) toast.warning(`已停止，仅完成 ${results.length} / ${suite.cases.length} 题`);
    if (!results.length) return;
    const history = [{ at: new Date().toISOString(), label, results }, ...suite.history].slice(0, 20);
    setSuite({ ...suite, history });
  });
  const remove = (id: string) => {
    if (!current() || lock.current) return;
    const cases = suite.cases.filter(item => item.id !== id);
    const history = suite.history.map(run => ({ ...run, results: run.results.filter(r => r.id !== id) }))
      .filter(run => run.results.length);
    setSuite({ ...suite, cases, history });
  };
  const importFile = (file: File) => operation('import', async () => {
    if (file.size > 1024 * 1024) throw new Error('评测文件不能超过 1 MiB');
    const loaded = await parseBenchmarkFile(await file.text(), await scope());
    if (current()) {
      setSuite(loaded);
      setProgress(0);
      toast.success('已导入评测文件', '核对题目后再运行。');
    }
  });
  const exportFile = () => {
    if (!current() || lock.current || !suite.cases.length) return;
    try {
      downloadText('uqp-benchmark.json', serializeBenchmarkFile(suite), 'application/json;charset=utf-8');
    } catch {
      toast.error('无法导出当前评测文件');
    }
  };
  return {
    open, capture, invalidate, count: suite.cases.length, show: () => setOpen(true), pending: mode !== 'idle',
    panel: {
      suite, progress, busy: mode !== 'idle', running: mode === 'run', onRun: run, onStop: () => { stop.current = true; },
      onImport: importFile, onExport: exportFile, onRemove: remove,
      onClose: () => { if (!lock.current) setOpen(false); },
    },
  };
}
