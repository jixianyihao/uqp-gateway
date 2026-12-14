import { describe, expect, it } from 'vitest';
import { currentTenantRole, isCurrentTenantAdmin } from './tenantAccess';

describe('Workspace administrative scope', () => {
  it.each([
    ['platform_admin', 'sales', [], 'platform_admin'],
    ['tenant_admin', 'sales', ['finance', 'sales'], 'tenant_admin'],
    ['tenant_admin', 'sales', ['finance'], 'member'],
    ['tenant_admin', '', [''], 'member'],
    ['member', 'sales', ['sales'], 'member'],
  ] as const)('resolves %s in %s against %j', (userRole, tenantId, adminTenants, expected) => {
    const identity = { userRole, tenantId, adminTenants };
    expect(currentTenantRole(identity)).toBe(expected);
    expect(isCurrentTenantAdmin(identity)).toBe(expected !== 'member');
  });
});
