import { useEffect } from 'react';
import { useAppStore } from '../store/appStore';

/** 列表再次可见时，同步在 CLI 或其他页面保存的查询。 */
export function useSavedQueryRefresh(queryId?: string) {
  const refresh = useAppStore((s) => s.refreshSavedQueries);
  useEffect(() => {
    void refresh();
    window.addEventListener('focus', refresh);
    return () => window.removeEventListener('focus', refresh);
  }, [refresh, queryId]);
  return refresh;
}
