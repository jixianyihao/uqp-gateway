import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it, vi } from 'vitest';
import { ConsoleLink } from './ConsoleLink';

const viewer = { userRole: 'member', tenantId: 'sales', adminTenants: [] as string[], consolePublicUrl: '' };
vi.mock('../store/appStore', () => ({
  useAppStore: (selector: (state: typeof viewer) => unknown) => selector(viewer),
}));

function render(userRole: string, consolePublicUrl: string, adminTenants: string[] = []) {
  Object.assign(viewer, { userRole, consolePublicUrl, adminTenants });
  return renderToStaticMarkup(<ConsoleLink />);
}

describe('Workspace link to the independent console', () => {
  it.each(['platform_admin', 'tenant_admin'])('opens the configured public URL for %s in a separate tab', (role) => {
    for (const url of ['https://console.example.org/ui/', 'http://localhost:28081/ui/']) {
      const html = render(role, url, role === 'tenant_admin' ? ['sales'] : []);
      expect(html).toContain(`href="${url}"`);
      expect(html).toContain('target="_blank"');
      expect(html).toContain('rel="noopener noreferrer"');
    }
  });

  it('does not expose a management link to members or unknown roles', () => {
    expect(render('member', 'https://console.example.org/')).toBe('');
    expect(render('unknown', 'https://console.example.org/')).toBe('');
    expect(render('tenant_admin', 'https://console.example.org/', ['finance'])).toBe('');
  });

  it.each([
    '',
    '/ui/',
    '//other.example.org/',
    'javascript:alert(1)',
    'https://user:password@console.example.org/',
    'https://console.example.org/ui/?token=example',
    'https://console.example.org/ui/#token=example',
  ])('rejects invalid or credential-bearing addresses (%s)', (url) => {
    expect(render('platform_admin', url)).toBe('');
  });
});
