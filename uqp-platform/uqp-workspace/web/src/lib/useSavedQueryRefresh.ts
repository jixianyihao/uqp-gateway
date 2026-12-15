import { useCallback, useEffect } from 'react';
import { useAppStore } from '../store/appStore';

/** 列表再次可见时，同步在 CLI 或其他页面保存的查询。 */
export function useSavedQueryRefresh(queryId?: string, includeFolders = false) {
  const refreshQueries = useAppStore((s) => s.refreshSavedQueries);
  const refresh = useCallback(() => refreshQueries(includeFolders), [refreshQueries, includeFolders]);
  useEffect(() => {
    void refresh();
    window.addEventListener('focus', refresh);
    return () => window.removeEventListener('focus', refresh);
  }, [refresh, queryId]);
  return refresh;
}
