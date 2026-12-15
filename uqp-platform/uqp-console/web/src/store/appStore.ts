import type { ReactNode } from 'react';
import { create } from 'zustand';
import { hashFor, parseHash, sameHash } from '../lib/url';

export interface TenantRef {
  id: string;
  name: string;
}

export interface SessionInfo {
  account: string;
  expiresAt?: string | null;
  platformAdmin?: boolean;
  tenants?: TenantRef[];
  reloadSeconds?: number;
  dayOffset?: string;
}

export interface ToastItem {
  id: string;
  message: string;
  kind: 'ok' | 'error';
}

export interface SheetContext {
  id: string;
  close: () => void;
  requestClose: () => Promise<void>;
  markDirty: () => void;
  markClean: () => void;
  setTitle: (title: string, subtitle?: string | null) => void;
}

export type LayerEntry =
  | {
      id: string;
      kind: 'panel' | 'modal';
      title: string;
      subtitle?: string | null;
      trackDirty: boolean;
      dirty: boolean;
      onBeforeClose?: () => boolean | Promise<boolean>;
      render: (ctx: SheetContext) => ReactNode;
    }
  | {
      id: string;
      kind: 'confirm';
      title: string;
      message: ReactNode | ReactNode[];
      confirmText: string;
      cancelText: string;
      danger: boolean;
      resolve: (ok: boolean) => void;
    };

export type AuthStatus = 'booting' | 'login' | 'ready' | 'not-admin';

interface AppState {
  authStatus: AuthStatus;
  loginMessage: string;
  account: string | null;
  expiresAt: string | null;
  platformAdmin: boolean;
  tenants: TenantRef[];
  tenant: string;
  reloadSeconds: number;
  dayOffset: string;
  pendingBadge: number;

  route: string;
  params: URLSearchParams;
  navSeq: number;

  toasts: ToastItem[];
  layers: LayerEntry[];

  setSession: (s: SessionInfo) => void;
  showLogin: (message?: string) => void;
  showNotAdmin: () => void;
  setTenant: (tenantId: string) => void;
  setPendingBadge: (count: number) => void;
  setReloadSeconds: (seconds: number) => void;
  syncFromLocation: () => void;
  bumpRoute: () => void;
  addToast: (message: string, kind?: 'ok' | 'error', timeout?: number) => void;
  removeToast: (id: string) => void;
  pushLayer: (layer: LayerEntry) => void;
  updateLayer: (id: string, patch: Partial<Extract<LayerEntry, { kind: 'panel' | 'modal' }>>) => void;
  removeLayer: (id: string) => void;
  closeAllLayers: () => void;
}

let uidSeq = 0;
const nextId = (p: string): string => {
  uidSeq += 1;
  return `${p}-${uidSeq}`;
};

const toastTimers = new Map<string, ReturnType<typeof setTimeout>>();

const initialHash = typeof window !== 'undefined' ? parseHash(window.location.hash) : { name: 'overview', params: new URLSearchParams() };

const signedOut = {
  loginMessage: '',
  account: null,
  expiresAt: null,
  platformAdmin: false,
  tenants: [],
  tenant: '',
  reloadSeconds: 10,
  dayOffset: '+08:00',
  pendingBadge: 0,
  toasts: [],
};

export const useAppStore = create<AppState>((set, get) => ({
  ...signedOut,
  authStatus: 'booting',
  route: initialHash.name,
  params: initialHash.params,
  navSeq: 1,

  layers: [],

  setSession(s) {
    const tenants = s.tenants || [];
    const curTenant = get().tenant;
    let nextTenant = curTenant;
    if (tenants.length === 1) {
      nextTenant = tenants[0].id;
    } else if (curTenant && !tenants.some((t) => t.id === curTenant)) {
      nextTenant = '';
    }
    set({
      authStatus: 'ready',
      loginMessage: '',
      account: s.account,
      expiresAt: s.expiresAt ?? null,
      platformAdmin: Boolean(s.platformAdmin),
      tenants,
      tenant: nextTenant,
      reloadSeconds: s.reloadSeconds || 10,
      dayOffset: s.dayOffset || '+08:00',
    });
  },

  showLogin(message = '') {
    get().closeAllLayers();
    set((st) => ({
      ...signedOut,
      authStatus: 'login',
      loginMessage: message,
      navSeq: st.navSeq + 1,
    }));
  },

  showNotAdmin() {
    get().closeAllLayers();
    set((st) => ({
      ...signedOut,
      authStatus: 'not-admin',
      navSeq: st.navSeq + 1,
    }));
  },

  setTenant(tenantId) {
    const { route, tenant, params } = get();
    if (tenant === tenantId) return;
    if (route === 'usage') {
      // Change the tenant and its query scope in a single render, including the reset form.
      get().closeAllLayers();
      const next = new URLSearchParams(params);
      for (const key of ['rg', 'account', 'focus']) next.delete(key);
      window.history.replaceState(window.history.state, '', hashFor(route, Object.fromEntries(next)));
      set((st) => ({ tenant: tenantId, params: next, navSeq: st.navSeq + 1 }));
      return;
    }
    set((st) => ({ tenant: tenantId, navSeq: st.navSeq + 1 }));
  },

  setPendingBadge(count) {
    set({ pendingBadge: Number(count || 0) });
  },

  setReloadSeconds(seconds) {
    if (seconds > 0) set({ reloadSeconds: seconds });
  },

  syncFromLocation() {
    const parsed = parseHash(window.location.hash);
    const routeChanged = parsed.name !== get().route;
    get().closeAllLayers();
    set((st) => ({
      route: parsed.name,
      params: parsed.params,
      navSeq: routeChanged ? st.navSeq + 1 : st.navSeq,
    }));
  },

  bumpRoute() {
    set((st) => ({ navSeq: st.navSeq + 1 }));
  },

  addToast(message, kind = 'ok', timeout) {
    const id = nextId('toast');
    set((st) => {
      const same = st.toasts.filter((t) => t.kind === kind);
      const others = st.toasts.filter((t) => t.kind !== kind);
      const trimmed = same.length >= 4 ? same.slice(same.length - 3) : same;
      return { toasts: [...others, ...trimmed, { id, message, kind }] };
    });
    const ms = timeout ?? (kind === 'error' ? 9000 : 4000);
    const timer = setTimeout(() => get().removeToast(id), ms);
    toastTimers.set(id, timer);
  },

  removeToast(id) {
    const timer = toastTimers.get(id);
    if (timer) {
      clearTimeout(timer);
      toastTimers.delete(id);
    }
    set((st) => ({ toasts: st.toasts.filter((t) => t.id !== id) }));
  },

  pushLayer(layer) {
    set((st) => ({ layers: [...st.layers, layer] }));
  },

  updateLayer(id, patch) {
    set((st) => ({
      layers: st.layers.map((l) => (l.id === id && l.kind !== 'confirm' ? { ...l, ...patch } : l)),
    }));
  },

  removeLayer(id) {
    set((st) => ({ layers: st.layers.filter((l) => l.id !== id) }));
  },

  closeAllLayers() {
    const cur = get().layers;
    for (const l of cur) {
      if (l.kind === 'confirm') l.resolve(false);
    }
    if (cur.length) set({ layers: [] });
  },
}));

/* ---------------- 跨页面共用工具函数 ---------------- */

export function zoneLabel(): string {
  const off = useAppStore.getState().dayOffset;
  return off === '+08:00' ? '东八区' : `UTC${off}`;
}

export function tenantQuery(override?: string): { tenant?: string } {
  const t = override !== undefined ? override : useAppStore.getState().tenant;
  return t ? { tenant: t } : {};
}

export function tenantName(id: string | null | undefined): string {
  const list = useAppStore.getState().tenants;
  const t = list.find((x) => x.id === id);
  if (t) return t.name;
  if (id === 'public') return '公共租户';
  return id || '—';
}

export function showTenantColumn(overrideTenant?: string): boolean {
  const st = useAppStore.getState();
  const activeTenant = overrideTenant !== undefined ? overrideTenant : st.tenant;
  return !activeTenant && st.tenants.length > 1;
}

export function tenantChoices(overrideList?: ReadonlyArray<{ id: string; name: string }>): Array<{ value: string; label: string }> {
  const list = overrideList ?? useAppStore.getState().tenants;
  return list.map((t) => ({
    value: t.id,
    label: t.id === 'public' ? t.name : `${t.name}（${t.id}）`,
  }));
}

export function defaultTenant(): string {
  const st = useAppStore.getState();
  return st.tenant || (st.tenants[0] && st.tenants[0].id) || '';
}

export function sentence(text: string): string {
  const t = String(text || '').trim();
  return !t || /[。！？.!?]$/.test(t) ? t : `${t}。`;
}

export function effect(done = '已保存'): string {
  return `${done}，约 ${useAppStore.getState().reloadSeconds} 秒后生效`;
}

export function toast(message: string, opts?: { kind?: 'ok' | 'error'; timeout?: number }): void {
  useAppStore.getState().addToast(message, opts?.kind ?? 'ok', opts?.timeout);
}

export function go(name: string, params?: Record<string, string | number | boolean | null | undefined>): void {
  const hash = hashFor(name, params);
  if (sameHash(window.location.hash, hash)) {
    useAppStore.getState().syncFromLocation();
  } else {
    window.location.hash = hash;
  }
}

export function replaceParams(params: Record<string, string | number | boolean | null | undefined>): void {
  const { name, params: cur } = parseHash(window.location.hash);
  const merged: Record<string, string | number | boolean | null | undefined> = Object.fromEntries(cur.entries());
  Object.assign(merged, params);
  window.history.replaceState(null, '', hashFor(name, merged));
  const next = parseHash(window.location.hash);
  useAppStore.setState({ route: next.name, params: next.params });
}

export function setTenantFilter(tenantId: string): void {
  const st = useAppStore.getState();
  if (!st.tenants.some((t) => t.id === tenantId)) return;
  st.setTenant(tenantId);
}

/* ---------------- 层控制（右侧面板 / 对话框 / 确认框） ---------------- */

export function confirmAction(opts: {
  title: string;
  message: ReactNode | ReactNode[];
  confirmText?: string;
  cancelText?: string;
  danger?: boolean;
}): Promise<boolean> {
  return new Promise((resolve) => {
    const id = nextId('confirm');
    useAppStore.getState().pushLayer({
      id,
      kind: 'confirm',
      title: opts.title,
      message: opts.message,
      confirmText: opts.confirmText ?? '确定',
      cancelText: opts.cancelText ?? '取消',
      danger: opts.danger ?? true,
      resolve: (ok) => {
        useAppStore.getState().removeLayer(id);
        resolve(ok);
      },
    });
  });
}

export async function requestCloseLayer(id: string): Promise<void> {
  const layer = useAppStore.getState().layers.find((l) => l.id === id);
  if (!layer) return;
  if (layer.kind === 'confirm') {
    layer.resolve(false);
    return;
  }
  if (layer.onBeforeClose) {
    const ok = await layer.onBeforeClose();
    if (ok === false) return;
  }
  if (layer.trackDirty && layer.dirty) {
    const ok = await confirmAction({
      title: '放弃未保存的修改？',
      message: '关闭后，当前填写的内容将不会保存。',
      confirmText: '放弃修改',
      cancelText: '继续编辑',
    });
    if (!ok) return;
  }
  useAppStore.getState().removeLayer(id);
}

export interface OpenSheetOptions {
  title: string;
  subtitle?: string | null;
  trackDirty?: boolean;
  onBeforeClose?: () => boolean | Promise<boolean>;
  render: (ctx: SheetContext) => ReactNode;
}

export interface SheetHandle {
  id: string;
  close: () => void;
  setTitle: (title: string, subtitle?: string | null) => void;
}

function openSheet(kind: 'panel' | 'modal', opts: OpenSheetOptions): SheetHandle {
  const id = nextId(kind);
  useAppStore.getState().pushLayer({
    id,
    kind,
    title: opts.title,
    subtitle: opts.subtitle ?? null,
    trackDirty: opts.trackDirty ?? true,
    dirty: false,
    onBeforeClose: opts.onBeforeClose,
    render: opts.render,
  });
  return {
    id,
    close: () => useAppStore.getState().removeLayer(id),
    setTitle: (title, subtitle) => {
      const patch: Partial<Extract<LayerEntry, { kind: 'panel' | 'modal' }>> = { title };
      if (subtitle !== undefined) patch.subtitle = subtitle;
      useAppStore.getState().updateLayer(id, patch);
    },
  };
}

export function openPanel(opts: OpenSheetOptions): SheetHandle {
  return openSheet('panel', opts);
}

export function openModal(opts: OpenSheetOptions): SheetHandle {
  return openSheet('modal', opts);
}
