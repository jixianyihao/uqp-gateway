export const enc = encodeURIComponent;

/** 构建查询字符串，跳过空值。 */
export function query(params?: Record<string, string | number | boolean | null | undefined>): string {
  const q = new URLSearchParams();
  for (const [k, v] of Object.entries(params || {})) {
    if (v === null || v === undefined || v === '') continue;
    q.set(k, String(v));
  }
  const s = q.toString();
  return s ? `?${s}` : '';
}

export interface ParsedHash {
  name: string;
  params: URLSearchParams;
}

export function parseHash(hashStr: string = window.location.hash): ParsedHash {
  const raw = hashStr.replace(/^#\/?/, '');
  const i = raw.indexOf('?');
  const name = (i < 0 ? raw : raw.slice(0, i)) || 'overview';
  const params = new URLSearchParams(i < 0 ? '' : raw.slice(i + 1));
  return { name, params };
}

export function hashFor(name: string, params?: Record<string, string | number | boolean | null | undefined>): string {
  const q = new URLSearchParams();
  for (const [k, v] of Object.entries(params || {})) {
    if (v !== null && v !== undefined && v !== '') q.set(k, String(v));
  }
  const s = q.toString();
  return `#/${name}${s ? `?${s}` : ''}`;
}

export function sameHash(a: string, b: string): boolean {
  try {
    return decodeURIComponent(a) === decodeURIComponent(b);
  } catch {
    return a === b;
  }
}

export function navHref(route: string, tab?: string): string {
  return tab ? `#/${route}?tab=${encodeURIComponent(tab)}` : `#/${route}`;
}
