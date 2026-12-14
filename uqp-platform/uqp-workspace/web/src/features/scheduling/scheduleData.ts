import { useEffect, useState } from 'react';
import { useAppStore } from '../../store/appStore';

/** Never surface another query's plans while changing tenants, accounts or tabs. */
export function useScheduleData<T>(id: string | undefined, load: (id: string) => Promise<T>) {
  const tenant = useAppStore((s) => s.tenantId);
  const account = useAppStore((s) => s.userAccount);
  const [version, setVersion] = useState(0);
  const [result, setResult] = useState<{ key: string; value?: T; error?: string }>();
  const key = JSON.stringify([tenant, account, id, version]);
  useEffect(() => {
    if (!id) return;
    let current = true;
    void load(id).then(
      (value) => {
        if (current) setResult({ key, value });
      },
      (error) => {
        if (current) setResult({ key, error: error instanceof Error ? error.message : '计划读取失败' });
      },
    );
    return () => {
      current = false;
    };
  }, [key, id, load]);
  const active = id && result?.key === key ? result : undefined;
  return {
    data: active?.value,
    error: active?.error,
    loading: Boolean(id && !active),
    reload: () => setVersion((v) => v + 1),
  };
}
