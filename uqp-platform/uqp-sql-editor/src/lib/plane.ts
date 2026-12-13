/**
 * 识别当前前端运行在独立管理控制面（uqp-console，路径 /ui/ 或 VITE_PLANE=console）
 * 还是独立湖仓工作台面（uqp-workspace）。
 */
export function isConsolePlane(): boolean {
  if (import.meta.env.VITE_PLANE === 'console') return true;
  if (import.meta.env.VITE_PLANE === 'workspace') return false;
  if (typeof window !== 'undefined' && /^\/ui(\/|$)/.test(window.location.pathname)) {
    return true;
  }
  return false;
}
