import { useEffect, useState } from 'react';
import { httpWorkspaceBackend } from './httpBackend';
import { mockWorkspaceBackend } from './mockBackend';
import type { CatalogMeta, WorkspaceBackend } from './WorkspaceBackend';

function detectDefaultBackend(): WorkspaceBackend {
  // 单元测试（Vitest）或显式声明 ?mock=1 / VITE_MOCK_MODE=true 时走本地模拟引擎；
  // 其余生产及联调场景一律直连真实同源后端 /ws/api/v1/**。
  const isVitest = typeof import.meta !== 'undefined' && (import.meta as { env?: Record<string, unknown> }).env?.MODE === 'test';
  const explicitEnvMock =
    typeof import.meta !== 'undefined' && (import.meta as { env?: Record<string, unknown> }).env?.VITE_MOCK_MODE === 'true';
  const explicitQueryMock =
    typeof window !== 'undefined' && new URLSearchParams(window.location.search).get('mock') === '1';
  if (isVitest || explicitEnvMock || explicitQueryMock) {
    return mockWorkspaceBackend;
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
