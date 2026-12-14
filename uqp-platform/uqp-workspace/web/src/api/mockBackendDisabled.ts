import type { WorkspaceBackend } from './WorkspaceBackend';

/**
 * 生产构建占位模块：通过 vite.config.ts 替换 mockBackend，确保 4000+ 行本地模拟 SQL 引擎与种子数据
 * 不会进入生产静态产物，也不允许通过 ?mock=1 在线上伪造身份。
 */
export const mockWorkspaceBackend: WorkspaceBackend | null = null;
