// 按人吊销：让某人现在的 token 失效；之后重新登录拿到的新 token 照常认。

import { api, pageHeader, formDialog, confirmAction, toast, reportError, effect } from '../app.js';
import { h, btn, enc } from '../lib/dom.js';
import { dataTable, loadingBlock, errorBlock, emptyContent } from '../components/table.js';
import { Form, textInput, textArea } from '../components/form.js';
import { fmtDateTime, fmtFull } from '../lib/format.js';

export async function render(root) {
  let loaded = false;
  const addBtn = btn('吊销一个人的 token', () => openAddDialog(load), { kind: 'primary', disabled: true });
  const page = pageHeader(root, { title: '按人吊销', tip: 'personRevoke', actions: [addBtn] });

  async function load() {
    if (!loaded) page.body.replaceChildren(loadingBlock());
    try {
      const d = await api.get('/api/v1/person-revocations');
      loaded = true;
      addBtn.disabled = false;
      page.body.replaceChildren(listView(d.revocations || [], load));
    } catch (e) {
      if (!e.handled) page.body.replaceChildren(errorBlock(e, load, '按人吊销列表'));
    }
  }
  await load();
}

function listView(list, reload) {
  const rows = [...list].sort((a, b) => String(b.revokedBefore).localeCompare(String(a.revokedBefore)));
  return dataTable({
    caption: '被吊销的人',
    rows,
    empty: emptyContent('现在没有被吊销的人。'),
    columns: [
      { label: '账号', render: (r) => h('span', { class: 'strong' }, r.account) },
      { label: '吊销时间点', render: (r) => h('span', { class: 'nowrap', title: fmtFull(r.revokedBefore) }, fmtDateTime(r.revokedBefore)) },
    ],
    actions: (r) => btn('移除', () => remove(r, reload), { kind: 'text-danger', ariaLabel: `移除 ${r.account} 的吊销` }),
  });
}

function openAddDialog(reload) {
  const form = new Form();
  form.add('account', textInput({ placeholder: '统一登录的账号名，比如 alice', maxLength: 128 }), {
    label: '账号',
    required: true,
    hint: '再次吊销会把时间点更新到现在',
  });
  form.add('reason', textArea({ rows: 2, maxLength: 255, placeholder: '比如：token 可能泄露 / 已离职' }), {
    label: '原因',
    required: true,
  });
  formDialog({
    title: '吊销一个人的 token',
    form,
    submitText: '吊销',
    busyText: '吊销中…',
    danger: true,
    doneText: effect('已吊销'),
    onSubmit: async (v) => {
      const r = await api.post('/api/v1/person-revocations', { account: v.account, reason: v.reason });
      reload();
      return r;
    },
  });
}

async function remove(r, reload) {
  const ok = await confirmAction({
    title: `移除 ${r.account} 的吊销？`,
    message: `${r.account} 在 ${fmtDateTime(r.revokedBefore)} 之前拿到、还没过期的 token 会重新能用。`,
    confirmText: '移除',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/person-revocations/${enc(r.account)}`);
    toast(effect('已移除'));
    reload();
  } catch (e) {
    reportError(e);
  }
}
