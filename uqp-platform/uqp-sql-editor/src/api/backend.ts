import { useEffect, useState } from 'react';
import { httpWorkspaceBackend } from './httpBackend';
import { mockWorkspaceBackend } from './mockBackend';
import type { CatalogMeta, WorkspaceBackend } from './WorkspaceBackend';

function isMockAllowed(): boolean {
  const env = typeof import.meta !== 'undefined' ? (import.meta as { env?: Record<string, unknown> }).env : undefined;
  return env?.MODE === 'test' || env?.VITE_MOCK_MODE === 'true';
}

function detectDefaultBackend(): WorkspaceBackend {
  // 仅在单元测试（Vitest）或显式构建期启用 VITE_MOCK_MODE=true 时允许使用本地模拟后端；
  // 生产与联调构建中完全禁止通过 URL ?mock=1 激活模拟模式，一律直连同源真实后端 /ws/api/v1/**。
  if (isMockAllowed() && mockWorkspaceBackend) {
    const env = (import.meta as { env?: Record<string, unknown> }).env;
    if (env?.MODE === 'test' || env?.VITE_MOCK_MODE === 'true') {
      return mockWorkspaceBackend;
    }
  }
  return httpWorkspaceBackend;
}

let activeBackend: WorkspaceBackend = detectDefaultBackend();

/** 获取当前生效的工作区后端实现（生产默认 HttpWorkspaceBackend，单测默认 MockWorkspaceBackend）。 */
export function getWorkspaceBackend(): WorkspaceBackend {
  return activeBackend;
}

/** 替换全局工作区后端实现（用于测试注入或显式模式切换）。 */
export function setWorkspaceBackend(backend: WorkspaceBackend): void {
  activeBackend = backend;
}

/** 异步拉取当前租户的 Catalog 列表，带加载态与错误态。 */
export function useCatalogs(tenantId: string, refreshKey = 0): {
  catalogs: CatalogMeta[];
  loading: boolean;
  error: string | null;
} {
  const [catalogs, setCatalogs] = useState<CatalogMeta[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let cancelled = false;
    setLoading(true);
    setError(null);
    getWorkspaceBackend()
      .getCatalogs(tenantId)
      .then((list) => {
        if (!cancelled) {
          setCatalogs(list);
          setLoading(false);
        }
      })
      .catch((err: unknown) => {
        if (!cancelled) {
          setError(err instanceof Error ? err.message : '加载数据目录失败');
          setLoading(false);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [tenantId, refreshKey]);

  return { catalogs, loading, error };
}
