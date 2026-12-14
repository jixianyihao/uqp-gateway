import type { UserRole } from '../../store/types';

interface TenantAccess {
  userRole: UserRole;
  tenantId: string;
  adminTenants: readonly string[];
}

/** Only the current tenant counts. Older servers may label an administrator of another tenant as tenant_admin. */
export function isCurrentTenantAdmin({ userRole, tenantId, adminTenants }: TenantAccess): boolean {
  return userRole === 'platform_admin' ||
    (userRole === 'tenant_admin' && !!tenantId && adminTenants.includes(tenantId));
}

export function currentTenantRole(access: TenantAccess): UserRole {
  return isCurrentTenantAdmin(access) ? access.userRole : 'member';
}
