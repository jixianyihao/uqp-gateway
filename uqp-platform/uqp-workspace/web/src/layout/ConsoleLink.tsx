import { Icon } from '../icons/Icon';
import { isCurrentTenantAdmin } from '../features/access/tenantAccess';
import { useAppStore } from '../store/appStore';

function consoleHref(value: string): string | null {
  if (!value) return null;
  try {
    const url = new URL(value);
    if (url.protocol !== 'https:' && url.protocol !== 'http:') return null;
    if (url.username || url.password || url.search || url.hash) return null;
    return url.href;
  } catch {
    return null;
  }
}

/** 只打开服务端配置的公开入口，由目标站点处理登录。 */
export function ConsoleLink({ compact = false }: { compact?: boolean }) {
  const allowed = useAppStore(isCurrentTenantAdmin);
  const publicUrl = useAppStore((s) => s.consolePublicUrl);
  if (!allowed) return null;
  const href = consoleHref(publicUrl);
  if (!href) return null;
  return (
    <a
      href={href}
      target="_blank"
      rel="noopener noreferrer"
      className={compact ? 'db-btn db-btn--ghost' : 'db-btn'}
      style={{ textDecoration: 'none' }}
      title="在新标签页打开独立管理控制台"
    >
      <Icon name="external-link" />
      <span className={compact ? 'db-editor-toolbar__label' : undefined}>管理控制台</span>
    </a>
  );
}
