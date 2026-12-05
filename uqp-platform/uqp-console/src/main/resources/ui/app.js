// 控制台外壳：登录、路由、接口调用、提示、右侧面板、对话框、确认框、页头。
// 各页面在 pages/ 下，按需加载；页面从这里取共用的能力。

import { h, btn } from './lib/dom.js';
import { fmtClock } from './lib/format.js';
import { tip, anyPopoverOpen } from './components/tip.js';

export const state = {
  account: null,
  expiresAt: null,
  /** 平台管理员管全部；租户管理员只管 tenants 里的租户。每次请求服务端都会重新核对。 */
  platformAdmin: false,
  /** 能看到的租户 [{id, name}]：平台管理员是全部，租户管理员是自己管的。 */
  tenants: [],
  /** 顶栏选的租户，'' 表示能看到的全部。只决定页面发什么，服务端不记。 */
  tenant: '',
  /** 网关多久重读一次配置（秒）。登录信息和概览接口会带回部署里配置的值。 */
  reloadSeconds: 10,
  /** 网关按哪个时区判断分组规则的时间段、切分“今天”。登录信息会带回部署里配置的值。 */
  dayOffset: '+08:00',
};

/** 网关判断时间段用的时区，说成人话：+08:00 是“东八区”。 */
export function zoneLabel() {
  return state.dayOffset === '+08:00' ? '东八区' : `UTC${state.dayOffset}`;
}

/** 列表接口按顶栏选的租户筛选：{ tenant } 或 {}。 */
export function tenantQuery() {
  return state.tenant ? { tenant: state.tenant } : {};
}

/** 只要名字，用在表格和句子里。 */
export function tenantName(id) {
  const t = state.tenants.find((x) => x.id === id);
  return t ? t.name : (id || '—');
}

/** 顶栏选了“全部租户”且能看到不止一个租户时，表格才需要“租户”这一列。 */
export function showTenantColumn() {
  return !state.tenant && state.tenants.length > 1;
}

/** 新建内容时可选的租户：能看到的全部，默认是顶栏选的那个。 */
export function tenantChoices() {
  return state.tenants.map((t) => ({ value: t.id, label: `${t.name}（${t.id}）` }));
}

export function defaultTenant() {
  return state.tenant || (state.tenants[0] && state.tenants[0].id) || '';
}

/** 句末补上句号，后面好接下一句。 */
export function sentence(text) {
  const t = String(text || '').trim();
  return !t || /[。！？.!?]$/.test(t) ? t : `${t}。`;
}

/** 操作后的提示里说什么时候生效：“已保存，约 10 秒后生效”。 */
export function effect(done = '已保存') {
  return `${done}，约 ${state.reloadSeconds} 秒后生效`;
}

/* ------------------------------------------------------------------ */
/* 接口调用                                                            */
/* ------------------------------------------------------------------ */

export class ApiError extends Error {
  constructor(status, code, message, field, data) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.code = code;
    this.field = field || null;
    this.data = data || null;
    /** 已由外壳处理（例如跳回登录），页面不必再提示。 */
    this.handled = false;
  }
}

// 服务端没给说明时用这些。
const CODE_MESSAGES = {
  BAD_REQUEST: '填写的内容不对，请检查后重试。',
  VALIDATION_FAILED: '有内容没填对，请按提示修改。',
  LOGIN_REQUIRED: '登录已过期，请重新登录。',
  BAD_TOKEN: '这个 token 无效或已过期，请到统一登录重新获取。',
  NOT_ADMIN: '这个账号不是控制台管理员。请平台管理员把你加为租户管理员，或换个账号登录。',
  PLATFORM_ADMIN_ONLY: '这项只有平台管理员能做。',
  NOT_YOUR_TENANT: '这条内容属于别的租户，你不是它的管理员。',
  NAME_TAKEN: '这个名字已经有了（全平台唯一），请换一个。',
  ALREADY_EXISTS: '已经有了，不用重复添加。',
  MEMBER_TAKEN: '这个部门或人已经归别的租户了。',
  NO_DEFAULT_GROUP: '这个租户还没有默认资源组，先给它建一个。',
  DEFAULT_GROUP: '租户的默认资源组不能删，也不能迁走。',
  STANDARD_ONLY: '租户管理员只能签发普通 token。',
  ENVIRONMENT_TAKEN: '这个集群标识已经属于另一个 Trino 集群。',
  ENVIRONMENT_CHANGED: '新地址上是另一个 Trino 集群，请当新集群添加。',
  TRINO_UNREACHABLE: '连不上这个 Trino 集群，请检查地址后重试。',
  BACKSTOP_NOT_APPLIED: '数值已保存，但还没在 Trino 上生效。请稍后点“重新写入”。',
  BACKSTOP_INVALID: '这些数值 Trino 用不了，没有保存。',
  BACKSTOP_BUSY: '别人正在保存这个集群的兜底，请过几秒再试。',
  NOT_RESTORABLE: '这条记录不能恢复。',
  PROTECTED: '这是控制台自用的账号，不能停用，也不能改负载类型。',
  NOT_FOUND: '要操作的内容已经不存在，可能刚被别人删了。请刷新后再试。',
  IN_USE: '还在被使用，不能删除。',
  ALREADY_REVIEWED: '该审批申请已处理，不能重复操作。',
  POOL_DATASOURCE_DENIED: '独占池无权读取未授权数据源的连接凭据。',
  PRIORITY_TAKEN: '这个优先级已被另一条规则占用，请换一个数字。',
  ACCOUNT_DISABLED: '这个服务账号已停用，先启用才能签发 token。',
  CONFLICT: '和现有内容冲突，请刷新后再试。',
  GATEWAY_ERROR: '网关没有正常响应，请稍后重试。',
  INTERNAL_ERROR: '控制台出错了，请稍后重试。',
  FORBIDDEN: '没有权限做这个操作。',
  NETWORK: '连不上控制台，请检查网络后重试。',
  TIMEOUT: '控制台太久没有响应，请稍后重试。',
};

// 用量、清零、释放占位经控制台转给网关，网关的错误原样带回；这里换成用户看得懂的话。
const GATEWAY_MESSAGES = {
  USAGE_UNAVAILABLE: '用量暂时读不到，请稍后再试。',
  SOURCE_NOT_ALLOWED: '分析网关按来源网段拒绝了控制台。请在“入口允许网段”的分析入口加上控制台所在网段。',
  ADMIN_ONLY: '网关只接受控制台自用的服务账号做这件事。',
  REVOKED: '控制台自用的服务账号被停用或吊销了，请到“服务账号”检查 svc_uqp_console。',
  TOKEN_EXPIRED: '网关认为控制台的签名已过期，请检查控制台所在机器的时间。',
  MISSING_TOKEN: '网关没收到控制台的签名，请检查控制台的签名配置。',
};

function codeForStatus(status) {
  if (status === 401) return 'LOGIN_REQUIRED';
  if (status === 403) return 'FORBIDDEN';
  if (status === 404) return 'NOT_FOUND';
  if (status === 409) return 'CONFLICT';
  if (status === 502) return 'GATEWAY_ERROR';
  if (status >= 500) return 'INTERNAL_ERROR';
  return 'BAD_REQUEST';
}

function messageFor(path, status, code, data) {
  if (GATEWAY_MESSAGES[code]) return GATEWAY_MESSAGES[code];
  if (code === 'BAD_TOKEN' && path !== '/api/v1/session') {
    return '网关不认控制台的签名，请检查控制台的签名密钥和网关上的公钥是否一致。';
  }
  return (data && typeof data.message === 'string' && data.message.trim()) || CODE_MESSAGES[code] || CODE_MESSAGES[codeForStatus(status)];
}

async function request(method, path, body, { auth = true, timeout = 30000 } = {}) {
  const headers = { Accept: 'application/json' };
  const init = { method, headers, credentials: 'same-origin', cache: 'no-store' };
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json';
    init.body = JSON.stringify(body);
  }
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), timeout);
  init.signal = ctrl.signal;
  let res;
  let text = '';
  try {
    res = await fetch(path, init);
    text = await res.text();
  } catch (e) {
    const code = e && e.name === 'AbortError' ? 'TIMEOUT' : 'NETWORK';
    if (method === 'POST' && (path === '/api/v1/usage/reset' || path === '/api/v1/slots/release')) {
      throw new ApiError(0, code, '操作结果未确认，请查看清零记录并核对当前用量或占位，再决定是否重新提交。');
    }
    throw new ApiError(0, code, CODE_MESSAGES[code]);
  } finally {
    clearTimeout(timer);
  }
  let data = null;
  if (text) {
    try { data = JSON.parse(text); } catch { data = null; }
  }
  if (res.ok) return data ?? {};

  const code = (data && typeof data.code === 'string' && data.code) || codeForStatus(res.status);
  const err = new ApiError(res.status, code, messageFor(path, res.status, code, data), data && data.field, data);
  if (auth) {
    if (res.status === 401 && (code === 'LOGIN_REQUIRED' || !(data && data.code))) {
      err.handled = true;
      sessionLost();
    } else if (res.status === 403 && code === 'NOT_ADMIN') {
      err.handled = true;
      showNotAdmin();
    }
  }
  throw err;
}

export const api = {
  get: (path) => request('GET', path),
  post: (path, body) => request('POST', path, body),
  put: (path, body) => request('PUT', path, body),
  del: (path) => request('DELETE', path),
};

/** 把错误告诉用户（已由外壳处理的跳过）。hints 按错误码追加怎么办。 */
export function reportError(err, hints) {
  if (!err || err.handled) return;
  let msg = (err && err.message) || '操作没有完成，请重试。';
  if (!(err instanceof ApiError)) {
    console.error(err);
    msg = '操作没有完成，请刷新页面后重试。';
  }
  const extra = hints && err.code && hints[err.code];
  toast(extra ? `${sentence(msg)}${extra}` : msg, { kind: 'error' });
}

/* ------------------------------------------------------------------ */
/* 提示（aria-live）                                                    */
/* ------------------------------------------------------------------ */

export function toast(message, { kind = 'ok', timeout } = {}) {
  const region = document.getElementById(kind === 'error' ? 'alerts' : 'toasts');
  if (!region) return;
  while (region.children.length >= 4) region.firstElementChild.remove();
  const close = h('button', { type: 'button', class: 'toast-close', 'aria-label': '关闭提示' }, '×');
  const el = h('div', { class: `toast toast-${kind}` }, h('span', { class: 'toast-text' }, message), close);
  let timer = 0;
  const remove = () => { clearTimeout(timer); el.remove(); };
  close.addEventListener('click', remove);
  region.append(el);
  timer = setTimeout(remove, timeout ?? (kind === 'error' ? 9000 : 4000));
}

/* ------------------------------------------------------------------ */
/* 层：右侧面板、对话框、确认框                                          */
/* ------------------------------------------------------------------ */

const layers = [];

function focusables(root) {
  return [...root.querySelectorAll('a[href], button, input, select, textarea, summary, [tabindex]:not([tabindex="-1"])')]
    .filter((el) => !el.disabled && !el.closest('[hidden]') && el.getClientRects().length > 0);
}

function refreshInert() {
  const app = document.getElementById('app');
  if (app) app.inert = layers.length > 0;
  layers.forEach((l, i) => { l.wrap.inert = i < layers.length - 1; });
  document.body.classList.toggle('has-layer', layers.length > 0);
}

function openLayer(kind, { labelledBy, onRequestClose }) {
  const prevFocus = document.activeElement;
  const backdrop = h('div', { class: 'layer-backdrop' });
  const box = h('div', { class: kind, role: 'dialog', 'aria-modal': 'true', 'aria-labelledby': labelledBy, tabindex: '-1' });
  const wrap = h('div', { class: `layer layer-${kind}` }, backdrop, box);
  const layer = {
    kind,
    wrap,
    box,
    async requestClose() {
      if (onRequestClose) {
        const ok = await onRequestClose();
        if (!ok) return;
      }
      closeLayer(layer);
    },
    restoreFocus() {
      if (prevFocus && typeof prevFocus.focus === 'function' && document.contains(prevFocus) && prevFocus !== document.body) {
        prevFocus.focus({ preventScroll: true });
        return;
      }
      // 原来的按钮随列表刷新不见了：把焦点放回正文开头，键盘用户不至于从页首重来。
      const main = document.getElementById('main');
      if (main && !layers.length) main.focus({ preventScroll: true });
    },
  };
  backdrop.addEventListener('click', () => layer.requestClose());
  layers.push(layer);
  document.getElementById('layers').append(wrap);
  refreshInert();
  return layer;
}

function closeLayer(layer) {
  const i = layers.indexOf(layer);
  if (i < 0) return;
  layers.splice(i, 1);
  layer.wrap.remove();
  refreshInert();
  layer.restoreFocus();
}

function closeAllLayers() {
  while (layers.length) {
    const l = layers.pop();
    l.wrap.remove();
  }
  refreshInert();
}

document.addEventListener('keydown', (e) => {
  // 打开着的“?”说明或“更多”菜单：Esc 先收起它们（浏览器自己处理）。
  if (e.key === 'Escape' && anyPopoverOpen()) return;
  if (!layers.length) {
    const nav = document.getElementById('sidenav');
    if (e.key === 'Escape' && nav && nav.classList.contains('open')) {
      closeMenu();
      document.getElementById('menu-toggle').focus();
    }
    return;
  }
  const top = layers[layers.length - 1];
  if (e.key === 'Escape') {
    e.preventDefault();
    top.requestClose();
  } else if (e.key === 'Tab') {
    const items = focusables(top.box);
    if (!items.length) { e.preventDefault(); top.box.focus(); return; }
    const first = items[0];
    const last = items[items.length - 1];
    if (e.shiftKey && (document.activeElement === first || !top.box.contains(document.activeElement))) {
      e.preventDefault();
      last.focus();
    } else if (!e.shiftKey && (document.activeElement === last || !top.box.contains(document.activeElement))) {
      e.preventDefault();
      first.focus();
    }
  }
});

function focusFirstField(root, fallback) {
  requestAnimationFrame(() => {
    const field = root.querySelector('input:not([type="hidden"]):not([disabled]), select:not([disabled]), textarea:not([disabled])');
    if (field && field.getClientRects().length) field.focus();
    else (focusables(root)[0] || fallback).focus();
  });
}

function buildSheet(kind, { title, subtitle, onBeforeClose, trackDirty = true }) {
  const titleId = `${kind}-title-${Math.random().toString(36).slice(2, 8)}`;
  let dirty = false;
  const layer = openLayer(kind, {
    labelledBy: titleId,
    onRequestClose: async () => {
      if (onBeforeClose) {
        const ok = await onBeforeClose();
        if (ok === false) return false;
      }
      if (trackDirty && dirty) {
        return confirmAction({
          title: '放弃没保存的修改？',
          message: '关闭后，这次填写的内容不会保存。',
          confirmText: '放弃修改',
          cancelText: '继续编辑',
        });
      }
      return true;
    },
  });
  const titleEl = h('h2', { id: titleId, class: `${kind}-title` }, title);
  const subEl = h('p', { class: `${kind}-sub`, hidden: !subtitle }, subtitle || '');
  const closeBtn = h('button', { type: 'button', class: 'btn btn-ghost btn-icon sheet-close', 'aria-label': '关闭', onClick: () => layer.requestClose() }, '×');
  const tabsSlot = h('div', { class: 'panel-tabs', hidden: true });
  const body = h('div', { class: `${kind}-body` });
  const start = h('div', { class: 'footer-start' });
  const footer = h('div', { class: `${kind}-footer`, hidden: true });
  layer.box.append(h('div', { class: `${kind}-head` }, h('div', { class: 'sheet-titles' }, titleEl, subEl), closeBtn), tabsSlot, body, footer);
  if (trackDirty) {
    body.addEventListener('input', () => { dirty = true; });
    body.addEventListener('change', () => { dirty = true; });
  }
  const syncFooter = (nodes) => {
    footer.replaceChildren(start, ...nodes);
    footer.hidden = nodes.length === 0 && start.childElementCount === 0;
  };
  let endNodes = [];
  const sheet = {
    box: layer.box,
    body,
    footer,
    setTitle(t, s) {
      titleEl.textContent = t;
      if (s !== undefined) { subEl.textContent = s || ''; subEl.hidden = !s; }
    },
    /** 面板里的页签条（components/table.js 的 tabs().el）。 */
    setTabs(el) {
      tabsSlot.replaceChildren(...(el ? [el] : []));
      tabsSlot.hidden = !el;
    },
    setContent(...nodes) {
      body.replaceChildren(...nodes.flat().filter(Boolean));
      dirty = false;
      focusFirstField(body, layer.box);
    },
    /** 底部靠右的按钮，顺序就是显示顺序：[取消] [保存]。 */
    setFooter(...nodes) {
      endNodes = nodes.flat().filter(Boolean);
      syncFooter(endNodes);
    },
    /** 底部最左边的删除类操作；传 null 清掉。 */
    setFooterStart(node) {
      start.replaceChildren(...(node ? [node] : []));
      syncFooter(endNodes);
    },
    markDirty() { dirty = true; },
    markClean() { dirty = false; },
    get isDirty() { return dirty; },
    close() { closeLayer(layer); },
    requestClose() { return layer.requestClose(); },
    get isOpen() { return layers.includes(layer); },
  };
  layer.box.focus();
  return sheet;
}

/** 右侧面板：有好几节内容的对象。 */
export function openPanel(opts) {
  return buildSheet('panel', opts);
}

/** 居中的对话框：一到三个字段，或者确认。 */
export function openModal(opts) {
  return buildSheet('modal', opts);
}

/**
 * 确认框。title 是关于这个对象的问题，message 一两句说后果（字符串、节点或数组，每段一行）。
 * 按钮顺序 [取消] [动词]。返回 Promise<boolean>。
 */
export function confirmAction({ title, message, confirmText = '确定', cancelText = '取消', danger = true }) {
  return new Promise((resolve) => {
    let settled = false;
    const titleId = `confirm-title-${Math.random().toString(36).slice(2, 8)}`;
    const layer = openLayer('modal', {
      labelledBy: titleId,
      onRequestClose: async () => { finish(false); return false; },
    });
    function finish(v) {
      if (settled) return;
      settled = true;
      closeLayer(layer);
      resolve(v);
    }
    const parts = (Array.isArray(message) ? message : [message]).filter(Boolean)
      .map((m) => (m instanceof Node ? m : h('p', null, m)));
    const ok = btn(confirmText, () => finish(true), { kind: danger ? 'danger' : 'primary' });
    const cancel = btn(cancelText, () => finish(false));
    const bodyId = `${titleId}-body`;
    layer.box.classList.add('confirm');
    layer.box.setAttribute('role', 'alertdialog');
    layer.box.setAttribute('aria-describedby', bodyId);
    layer.box.append(
      h('div', { class: 'modal-head' }, h('div', { class: 'sheet-titles' }, h('h2', { id: titleId, class: 'modal-title' }, title))),
      h('div', { id: bodyId, class: 'modal-body' }, parts),
      h('div', { class: 'modal-footer' }, cancel, ok),
    );
    requestAnimationFrame(() => (danger ? cancel : ok).focus());
  });
}

/**
 * 把 Form 接到面板或对话框上：底部 [取消] [保存]（remove 时最左边再放一个删除），
 * 提交时校验、调用 onSubmit，成功后关闭并提示何时生效，失败时把错误显示在表单里。
 * remove: { label, onClick, disabled: '不能删的原因' }
 */
export function bindForm(sheet, form, {
  submitText = '保存',
  busyText,
  doneText,
  cancelText = '取消',
  onSubmit,
  confirm,
  fieldForCode = {},
  closeOnDone = true,
  danger = false,
  remove,
} = {}) {
  const submit = h('button', { type: 'submit', class: ['btn', danger ? 'btn-danger' : 'btn-primary'], form: form.id }, submitText);
  const cancel = btn(cancelText, () => sheet.requestClose());
  sheet.setFooter(cancel, submit);
  let del = null;
  /** 删除按钮能不能点；reason 为空表示能点。 */
  const setRemoveDisabled = (reason) => {
    if (!del) return;
    remove.disabled = reason || null;
    del.title = reason || '';
    if (reason) {
      del.setAttribute('aria-disabled', 'true');
      del.setAttribute('aria-description', reason);
    } else {
      del.removeAttribute('aria-disabled');
      del.removeAttribute('aria-description');
    }
  };
  if (remove) {
    del = btn(remove.label, () => (remove.disabled ? toast(remove.disabled) : remove.onClick()), { kind: 'text-danger' });
    setRemoveDisabled(remove.disabled);
    sheet.setFooterStart(del);
  }
  form.refresh();
  const done = doneText === undefined ? effect('已保存') : doneText;
  let confirming = false;
  form.onSubmit = async () => {
    if (submit.disabled || confirming) return;
    if (!form.validate()) return;
    if (confirm) {
      // 先问清后果，再进入“提交中”。
      confirming = true;
      let ok = false;
      try { ok = await confirm(form.values()); } finally { confirming = false; }
      if (!ok) return;
    }
    submit.disabled = true;
    submit.textContent = busyText || `${submitText}中…`;
    try {
      const result = await onSubmit(form.values());
      if (result === false) return;
      sheet.markClean();
      if (closeOnDone) sheet.close();
      const text = typeof done === 'function' ? done(result) : done;
      if (text) toast(text);
    } catch (err) {
      if (err && err.handled) return;
      if (err instanceof ApiError) form.applyApiError(err, err.field || fieldForCode[err.code]);
      else {
        console.error(err);
        form.showError('操作没有完成，请刷新页面后重试。');
      }
    } finally {
      submit.disabled = false;
      submit.textContent = submitText;
    }
  };
  return { submit, cancel, remove: del, setRemoveDisabled };
}

/** 打开一个装着表单的右侧面板。 */
export function formPanel({ title, subtitle, form, onBeforeClose, ...bindOpts }) {
  const sheet = openPanel({ title, subtitle, onBeforeClose });
  sheet.setContent(form.el);
  bindForm(sheet, form, bindOpts);
  return sheet;
}

/** 打开一个装着表单的对话框（字段少时用）。 */
export function formDialog({ title, subtitle, form, onBeforeClose, ...bindOpts }) {
  const sheet = openModal({ title, subtitle, onBeforeClose });
  sheet.setContent(form.el);
  bindForm(sheet, form, bindOpts);
  return sheet;
}

/* ------------------------------------------------------------------ */
/* 页头                                                                */
/* ------------------------------------------------------------------ */

/**
 * 页头：标题（和导航里的名字一样，需要时带一个“?”），一行说这页做什么（可省），右侧操作。
 */
export function pageHeader(root, { title, desc, tip: tipKey, actions }) {
  const h1 = h('h1', { class: 'page-title', tabindex: '-1' }, title);
  const actionsEl = h('div', { class: 'page-actions' }, actions || []);
  const head = h('div', { class: 'page-head' },
    h('div', { class: 'page-head-text' },
      h('div', { class: 'page-title-row' }, h1, tipKey ? tip(tipKey, { label: `${title}说明` }) : null),
      desc ? h('p', { class: 'page-desc' }, desc) : null),
    actionsEl);
  actionsEl.hidden = !(actions && actions.length);
  const body = h('div', { class: 'page-body' });
  root.append(head, body);
  return {
    head,
    body,
    h1,
    setActions(nodes) {
      actionsEl.replaceChildren(...(nodes || []).filter(Boolean));
      actionsEl.hidden = actionsEl.childElementCount === 0;
    },
  };
}

/* ------------------------------------------------------------------ */
/* 路由                                                                */
/* ------------------------------------------------------------------ */

// 平台管理员 9 项导航、租户管理员 5 项导航；旧路由仍在 PAGES 中保留，兼容书签与自动化回归。
const PLATFORM_NAV = [
  { items: [['overview', '概览']] },
  { group: '租户与资源', items: [['tenants', '租户管理'], ['resources', '资源池管理'], ['trino-routing', 'Trino 路由']] },
  { group: '数据与接入', items: [['datasources', '数据源管理'], ['accounts', '账号管理']] },
  { group: '审计与运维', items: [['usage', '用量审计'], ['changes', '审批与变更记录'], ['system', '系统运维']] },
];

const TENANT_NAV = [
  { items: [['overview', '概览'], ['my-resources', '我的资源'], ['trino-routing', 'Trino 路由'], ['accounts', '账号管理'], ['usage', '用量审计']] },
];

const TITLES = {
  overview: '概览',
  tenants: '租户管理',
  resources: '资源池管理',
  'trino-routing': 'Trino 路由',
  datasources: '数据源管理',
  accounts: '账号管理',
  usage: '用量审计',
  changes: '审批与变更记录',
  system: '系统运维',
  'my-resources': '我的资源',
  'resource-groups': '资源组',
  rules: '分组规则',
  overrides: '临时提额',
  'service-accounts': '服务账号',
  'person-revocations': '按人吊销',
  networks: '入口允许网段',
  'trino-backends': 'Trino 转发组',
  'trino-backstop': 'Trino 集群兜底',
  protection: '保护上限',
};

const PLATFORM_PAGES = new Set([
  'tenants', 'resources', 'datasources', 'system',
  'person-revocations', 'networks', 'trino-backends', 'trino-backstop', 'protection',
]);
/** 顶栏的租户筛选只在会按它筛选的页面上显示。 */
const TENANT_PAGES = new Set([
  'overview', 'my-resources', 'trino-routing', 'accounts', 'usage',
  'resource-groups', 'rules', 'overrides', 'service-accounts', 'changes',
]);

const PAGES = {
  overview: () => import('./pages/overview.js'),
  usage: () => import('./pages/usage.js'),
  tenants: () => import('./pages/tenants.js'),
  resources: () => import('./pages/resources.js'),
  'trino-routing': () => import('./pages/trino-routing.js'),
  accounts: () => import('./pages/accounts.js'),
  'my-resources': () => import('./pages/my-resources.js'),
  system: () => import('./pages/system.js'),
  'resource-groups': () => import('./pages/resource-groups.js'),
  rules: () => import('./pages/rules.js'),
  overrides: () => import('./pages/overrides.js'),
  protection: () => import('./pages/protection.js'),
  'service-accounts': () => import('./pages/service-accounts.js'),
  'person-revocations': () => import('./pages/person-revocations.js'),
  networks: () => import('./pages/networks.js'),
  datasources: () => import('./pages/datasources.js'),
  'trino-backends': () => import('./pages/trino-backends.js'),
  'trino-backstop': () => import('./pages/trino-backstop.js'),
  changes: () => import('./pages/changes.js'),
};

let navSeq = 0;
let cleanups = [];
let currentRoute = '';

function runCleanups() {
  const list = cleanups;
  cleanups = [];
  for (const fn of list) {
    try { fn(); } catch (e) { console.error(e); }
  }
}

function parseHash() {
  const raw = location.hash.replace(/^#\/?/, '');
  const i = raw.indexOf('?');
  const name = (i < 0 ? raw : raw.slice(0, i)) || 'overview';
  const params = new URLSearchParams(i < 0 ? '' : raw.slice(i + 1));
  return { name, params };
}

function hashFor(name, params) {
  const q = new URLSearchParams();
  for (const [k, v] of Object.entries(params || {})) {
    if (v !== null && v !== undefined && v !== '') q.set(k, String(v));
  }
  const s = q.toString();
  return `#/${name}${s ? `?${s}` : ''}`;
}

/** 跳到某个页面；地址没变时也重新渲染。 */
export function go(name, params) {
  const hash = hashFor(name, params);
  if (sameHash(location.hash, hash)) renderRoute(true);
  else location.hash = hash;
}

/** 只改地址里的参数（例如当前页签），不重新渲染；刷新后还在同一个页签。 */
export function replaceParams(params) {
  const { name, params: cur } = parseHash();
  const merged = Object.fromEntries(cur.entries());
  Object.assign(merged, params);
  history.replaceState(null, '', hashFor(name, merged));
}

function sameHash(a, b) {
  try {
    return decodeURIComponent(a) === decodeURIComponent(b);
  } catch {
    return a === b;
  }
}

async function renderRoute(userNav) {
  if (!state.account) return;
  const { name, params } = parseHash();
  if (!PAGES[name] || (PLATFORM_PAGES.has(name) && !state.platformAdmin)) {
    location.replace('#/overview');
    return;
  }
  closeAllLayers();
  runCleanups();
  closeMenu();
  const seq = ++navSeq;
  currentRoute = name;
  document.title = `${TITLES[name]} · 统一查询平台控制台`;
  for (const a of document.querySelectorAll('.nav-link')) {
    if (a.dataset.route === name) a.setAttribute('aria-current', 'page');
    else a.removeAttribute('aria-current');
  }
  syncTenantSwitch();
  const content = document.getElementById('content');
  if (!content) return;
  const pageEl = h('div', { class: 'page' });
  content.replaceChildren(pageEl);
  if (userNav) window.scrollTo(0, 0);
  const ctx = {
    name,
    params,
    isCurrent: () => seq === navSeq,
    onCleanup(fn) {
      if (seq === navSeq) cleanups.push(fn);
      else fn();
    },
    reload: () => { if (seq === navSeq) renderRoute(false); },
  };
  try {
    const mod = await PAGES[name]();
    if (seq !== navSeq) return;
    const done = mod.render(pageEl, ctx);
    if (userNav) {
      const h1 = pageEl.querySelector('.page-title');
      if (h1) h1.focus({ preventScroll: true });
    }
    await done;
  } catch (e) {
    if (seq !== navSeq || (e && e.handled)) return;
    console.error(e);
    pageEl.replaceChildren(h('div', { class: 'error-block', role: 'alert' },
      h('p', null, e instanceof ApiError ? e.message : '页面没有加载成功，请刷新后重试。'),
      btn('重试', () => renderRoute(false))));
  }
}

/* ------------------------------------------------------------------ */
/* 外壳：顶栏、导航、登录、无权限                                          */
/* ------------------------------------------------------------------ */

const TENANT_KEY = 'uqp-console-tenant';

function setSession(s) {
  state.account = s.account;
  state.expiresAt = s.expiresAt || null;
  state.platformAdmin = Boolean(s.platformAdmin);
  state.tenants = Array.isArray(s.tenants) ? s.tenants : [];
  if (Number(s.reloadSeconds) > 0) state.reloadSeconds = Number(s.reloadSeconds);
  if (typeof s.dayOffset === 'string' && /^[+-]\d{2}:\d{2}$/.test(s.dayOffset)) state.dayOffset = s.dayOffset;
  let saved = '';
  try { saved = localStorage.getItem(TENANT_KEY) || ''; } catch { saved = ''; }
  const visible = (id) => state.tenants.some((t) => t.id === id);
  if (visible(state.tenant)) return;
  state.tenant = visible(saved) ? saved : '';
  // 只管一个租户的租户管理员直接选中它，页面不用再选。
  if (!state.platformAdmin && state.tenants.length === 1) state.tenant = state.tenants[0].id;
}

/** 租户有增删、管理员有变动后重读登录信息，顶栏的租户列表跟着更新。 */
export async function refreshSession() {
  try {
    const s = await request('GET', '/api/v1/session', undefined, { auth: false });
    setSession(s);
    renderTenantSwitcher();
  } catch {
    // 下一次接口调用会说明情况。
  }
}

/** 把顶栏的租户筛选切到某个租户（例如从“需要处理”跳去给它建资源组）。 */
export function setTenantFilter(id) {
  state.tenant = state.tenants.some((t) => t.id === id) ? id : '';
  try { localStorage.setItem(TENANT_KEY, state.tenant); } catch { /* 浏览器不让存也照常用 */ }
  renderTenantSwitcher();
}

function syncTenantSwitch() {
  const slot = document.getElementById('tenant-switch');
  if (slot) slot.hidden = !TENANT_PAGES.has(currentRoute);
}

function renderTenantSwitcher() {
  const slot = document.getElementById('tenant-switch');
  if (!slot) return;
  const label = h('label', { class: 'tenant-label', for: 'tenant-filter' }, '租户');
  if (!state.platformAdmin && state.tenants.length === 1) {
    // 只管一个租户：不用选，直接写出来。
    slot.replaceChildren(h('span', { class: 'tenant-label' }, '租户'), h('span', { class: 'tenant-one' }, state.tenants[0].name));
    syncTenantSwitch();
    return;
  }
  const options = [h('option', { value: '' }, state.platformAdmin ? '全部租户' : '我管的全部租户')];
  for (const t of state.tenants) options.push(h('option', { value: t.id }, t.name));
  const select = h('select', { id: 'tenant-filter', class: 'input tenant-filter' }, options);
  select.value = state.tenant;
  select.addEventListener('change', () => {
    state.tenant = select.value;
    try { localStorage.setItem(TENANT_KEY, state.tenant); } catch { /* 浏览器不让存也照常用 */ }
    renderRoute(false);
  });
  slot.replaceChildren(label, select);
  syncTenantSwitch();
}

function closeMenu() {
  const nav = document.getElementById('sidenav');
  const toggle = document.getElementById('menu-toggle');
  if (nav) nav.classList.remove('open');
  if (toggle) toggle.setAttribute('aria-expanded', 'false');
}

function renderShell() {
  const app = document.getElementById('app');
  app.removeAttribute('aria-busy');
  const toggle = h('button', {
    type: 'button',
    id: 'menu-toggle',
    class: 'btn btn-secondary menu-toggle',
    'aria-expanded': 'false',
    'aria-controls': 'sidenav',
    onClick: () => {
      const nav = document.getElementById('sidenav');
      const open = !nav.classList.contains('open');
      nav.classList.toggle('open', open);
      toggle.setAttribute('aria-expanded', String(open));
    },
  }, '菜单');
  const groups = state.platformAdmin ? PLATFORM_NAV : TENANT_NAV;
  const nav = h('nav', { id: 'sidenav', class: 'sidenav', 'aria-label': '主导航' },
    groups.map((g) => {
      const gid = `nav-${g.items[0][0]}`;
      return h('div', { class: 'nav-group' },
        g.group ? h('div', { class: 'nav-group-title', id: gid }, g.group) : null,
        h('ul', { class: 'nav-list', 'aria-labelledby': g.group ? gid : null },
          g.items.map(([key, text]) => h('li', null, h('a', { class: 'nav-link', href: `#/${key}`, dataset: { route: key } }, text)))));
    }));
  nav.addEventListener('click', (e) => { if (e.target.closest('a')) closeMenu(); });
  const who = h('div', { class: 'who' },
    h('div', { id: 'tenant-switch', class: 'tenant-switch', hidden: true }),
    h('span', { class: 'who-name', title: state.expiresAt ? `登录有效到 ${fmtClock(state.expiresAt)}` : null },
      state.account, h('span', { class: 'who-role' }, state.platformAdmin ? '平台管理员' : '租户管理员')),
    btn('退出', logout, { kind: 'text' }));
  const skip = h('button', {
    type: 'button',
    class: 'skip-link',
    onClick: () => document.getElementById('main').focus(),
  }, '跳到正文');
  const header = h('header', { class: 'topbar' },
    skip,
    toggle,
    h('a', { class: 'brand', href: '#/overview' }, h('span', { class: 'brand-main' }, '统一查询平台'), h('span', { class: 'brand-sub' }, '控制台')),
    who);
  const main = h('main', { id: 'main', class: 'main', tabindex: '-1' }, h('div', { id: 'content', class: 'content' }));
  app.replaceChildren(header, h('div', { class: 'shell' }, nav, main));
  renderTenantSwitcher();
}

function sessionLost() {
  if (!state.account) return;
  showLogin('登录已过期，请重新登录。');
}

async function logout() {
  try {
    await request('DELETE', '/api/v1/session', undefined, { auth: false });
  } catch {
    // 服务端会话清不掉也照样回到登录页；cookie 到期后自然失效。
  }
  showLogin('');
  toast('已退出');
}

function loginErrorText(err) {
  if (err.code === 'NOT_ADMIN' || err.status === 403) return CODE_MESSAGES.NOT_ADMIN;
  if (err.code === 'BAD_TOKEN' || err.status === 401) return CODE_MESSAGES.BAD_TOKEN;
  return err.message;
}

export function showLogin(message) {
  state.account = null;
  state.expiresAt = null;
  state.platformAdmin = false;
  state.tenants = [];
  state.tenant = '';
  currentRoute = '';
  navSeq += 1;
  closeAllLayers();
  runCleanups();
  document.title = '登录 · 统一查询平台控制台';
  const app = document.getElementById('app');
  app.removeAttribute('aria-busy');
  const errEl = h('p', { id: 'login-error', class: 'login-error', role: 'alert', hidden: !message }, message || '');
  const showErr = (m) => { errEl.textContent = m || ''; errEl.hidden = !m; };
  const tokenInput = h('input', {
    id: 'login-token',
    class: 'input',
    type: 'password',
    autocomplete: 'off',
    spellcheck: 'false',
    'aria-describedby': 'login-hint login-error',
  });
  const submit = h('button', { type: 'submit', class: 'btn btn-primary btn-block' }, '登录');
  const form = h('form', { class: 'login-form', novalidate: true },
    h('label', { class: 'field-label', for: 'login-token' }, '统一登录 token'),
    tokenInput,
    h('p', { id: 'login-hint', class: 'field-hint' }, '粘贴统一登录的 token'),
    errEl,
    submit);
  form.addEventListener('submit', async (e) => {
    e.preventDefault();
    const token = tokenInput.value.trim();
    if (!token) {
      showErr('请先粘贴 token。');
      tokenInput.focus();
      return;
    }
    submit.disabled = true;
    submit.textContent = '登录中…';
    showErr('');
    try {
      const s = await request('POST', '/api/v1/session', { token }, { auth: false });
      setSession(s);
      renderShell();
      renderRoute(false);
    } catch (err) {
      showErr(loginErrorText(err));
      submit.disabled = false;
      submit.textContent = '登录';
      tokenInput.focus();
      tokenInput.select();
    }
  });
  app.replaceChildren(h('main', { class: 'login' },
    h('div', { class: 'login-box' },
      h('h1', { class: 'login-title' }, '统一查询平台控制台'),
      form)));
  tokenInput.focus();
}

function showNotAdmin() {
  closeAllLayers();
  runCleanups();
  navSeq += 1;
  const target = document.getElementById('content') || document.getElementById('app');
  target.replaceChildren(h('div', { class: 'page' },
    h('div', { class: 'no-access' },
      h('h1', { class: 'page-title' }, '没有控制台管理权限'),
      h('p', null, '这个账号已不是控制台管理员。'),
      btn('换个账号登录', logout, { kind: 'primary' }))));
}

async function boot() {
  window.addEventListener('hashchange', () => { if (state.account) renderRoute(true); });
  try {
    const s = await request('GET', '/api/v1/session', undefined, { auth: false });
    setSession(s);
    renderShell();
    renderRoute(false);
  } catch (e) {
    showLogin(e.status === 401 ? '' : e.message);
  }
}

boot();
