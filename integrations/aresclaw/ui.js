'use strict';
const $ = selector => document.querySelector(selector);
if (location.hash) {
  sessionStorage.setItem('live', location.hash.slice(1));
  history.replaceState(null, '', location.pathname);
}
const auth = sessionStorage.getItem('live');
const escape = value => String(value).replace(/[&<>"']/g, x =>
  ({'&':'&amp;', '<':'&lt;', '>':'&gt;', '"':'&quot;', "'":'&#39;'}[x]));
const tabs = [
  ['统计分组', ['model','按机型','合并同机型的系统版本'], ['version','按机型和版本','分别比较每个版本的解锁率']],
  ['质量检查', ['simple','直接汇总','仅执行成功率统计'], ['check','先检查，再汇总','单列异常行数，保留全部记录']],
  ['每日排期', ['early','每天 08:00','上海时间 · 前一自然日'], ['later','每天 08:15','上海时间 · 前一自然日']]
];
const tools = {plan_daily:'读取 Workspace 周报 · 核对草稿', save_draft:'创建作业 · 回读草稿',
  submit_review:'提交本地审批 · 回读申请', read_status:'回查 Workspace 作业与审批'};
let state, tab = 0, node = -1, sending = false, pending, timer, start = 0;
async function post(path, input = {}) {
  const response = await fetch(path, {method:'POST', cache:'no-store', body:JSON.stringify(input),
    headers:{'Content-Type':'application/json','X-Session':auth || ''}});
  if (!response.ok) throw new Error(response.status);
  return response.json();
}
function historyView(s) {
  const box = $('#history');
  if (!s.turns.length && s.receipt.jobId) {
    if (s.receipt.approvalId) {
      box.innerHTML='<div class="empty"><h2>核对已提交的审批</h2><p>右侧是从 Workspace 读取的作业和审批单。点击查询审批进度，重新向工作台核实状态。</p></div>';
      return;
    }
    box.innerHTML='<div class="empty"><h2>继续核对已保存的作业</h2><p>已从 Workspace 读取停用草稿，请检查右侧的名称、节点和排期。你可以先询问作业状态，再决定是否提审。</p></div>';
    return;
  }
  if (!s.turns.length) {
    box.innerHTML = '<div class="empty"><h2>把一次分析变成每日任务</h2><p>从工作台里已保存的折叠屏解锁周报开始。先描述需要的日报，再核对右侧生成的 SQL。</p><button class="card" data-suggest>用折叠屏解锁周报生成每日任务 ↗<small>填入对话框，发送后读取周报</small></button></div>';
    return;
  }
  const markup = s.turns.map((item,i) => {
    const working = i === s.turns.length-1 && s.busy;
    const status = item.receiptAnswer ? '✓ Workspace 实时回执' : item.verified ? '✓ '+tools[item.tool] : item.stage;
    return '<div class="user">'+escape(item.question)+'</div><div class="sender"><span class="mark">A</span>AresClaw</div>'+
      '<div class="tool '+(working?'work':'')+'">'+escape(status)+
      (working?'<span id="elapsed"></span>':'')+'</div><div class="bot">'+escape(item.answer)+'</div>';
  }).join('');
  if (markup !== box.dataset.last) {
    box.innerHTML = markup;
    box.dataset.last = markup;
    box.scrollTop = box.scrollHeight;
  }
  if ($('#elapsed')) $('#elapsed').textContent = ' · '+Math.max(0,Math.floor((performance.now()-start)/1000))+' 秒';
}
function panel(s, old = {}) {
  const d=s.draft, r=s.receipt, x=s.spec;
  const phase = s.uncertain ? '待核实' : !d ? '等待需求' : !r.jobId ? '尚未保存' : r.status==='DRAFT' ? '已保存 · 停用' :
    r.status==='PENDING' ? '等待人工审核' : r.status;
  $('#phase').innerHTML='<span class="pill '+(!r.jobId?'amber':'')+'">'+escape(phase)+'</span>';
  if (!d) {
    $('#draft').innerHTML='<div class="box"><h3>折叠屏指纹解锁</h3><p>在对话中确认分组、质量检查和每日排期。收到工具返回后，这里会显示源表和执行节点。</p><div class="note">只有明确确认保存后，工作台才会创建作业。</div></div>';
    return;
  }
  const row = (label, val, change=false) => '<div class="row'+(change?' flash':'')+'"><span>'+label+'</span><b>'+escape(val)+'</b></div>';
  const changed = k => old.spec && old.draft && old.spec[k]!==x[k];
  $('#draft').innerHTML='<div class="box"><h3>'+escape(d.name)+'</h3><small>来源 · '+escape(s.source.name)+'　/　Trino · 只读</small>'+
    '<div class="source"><b>'+escape(s.source.table)+'</b><span>Iceberg</span></div>'+
    '<div class="props">'+row('统计窗口','前一自然日')+row('分组',x.group==='version'?'机型和版本':'机型',changed('group'))+
    row('每日排期',x.at+' 上海',changed('at'))+row('失败重试',x.retries+' 次',changed('retries'))+'</div><hr>'+
    '<div class="row"><b>执行节点</b><span class="grow"></span><small>顺序执行 · 不落表</small></div>'+
    d.tasks.map((task,i)=>'<div class="node"><button data-node="'+i+'" aria-expanded="'+(node===i)+'"><span class="num">0'+(i+1)+'</span><b>'+
      escape(task.name)+'</b><span>SQL '+(node===i?'−':'+')+'</span></button>'+(node===i?'<pre>'+escape(task.sql)+'</pre>':'')+'</div>').join('')+
    (x.check && node<0 ? '<div class="note">异常只计数，全部记录继续汇总。空数据需另外核对。</div>':'')+
    '<div class="meta"><span>调度关闭'+(r.jobId&&!r.ran?' · 未运行':'')+'</span><span>草稿指纹　'+s.digest.slice(0,12)+'</span></div></div>'+
    (r.jobId?'<div class="receipt box">'+row('作业编号',r.jobId)+(r.approvalId?
      row('审批单号',r.approvalId)+row('审批版本摘要',r.digest):row('发布审批',s.uncertain?'待核实':'未提交'))+'</div>':'');
}
function choices(s) {
  const box=$('#choices'), r=s.receipt;
  if (!s.draft || s.uncertain) {box.replaceChildren();return;}
  const current = [s.spec.group,s.spec.check?'check':'simple',s.spec.at==='08:00'?'early':s.spec.at==='08:15'?'later':''];
  const buttons = '<div class="tabs" role="tablist">'+tabs.map(([title],i)=>
    '<button role="tab" data-tab="'+i+'" aria-selected="'+(tab===i)+'">'+title+'</button>').join('')+'</div>'+
    '<div class="options">'+tabs[tab].slice(1).map(([key,title,desc]) =>
      '<button data-action="'+key+'" class="card '+(current.includes(key)?'active':'')+'" '+(s.busy||current.includes(key)?'disabled':'')+'><b>'+
      title+'</b><small>'+desc+'</small></button>').join('')+'</div>';
  const op = !r.jobId?'save':r.status==='DRAFT'?'submit':'read';
  const label = {save:'核对并保存草稿',submit:'核对并提交审批',read:'查询审批进度'}[op];
  const note = {save:'选择卡片即发送到当前会话',submit:'已保存停用作业，提审需要单独确认。',read:'本地审批 · 外部发布未接通'}[op];
  box.innerHTML=(!r.jobId?buttons:'')+'<div class="actions"><small>'+note+'</small><button class="primary" data-action="'+op+'" '+(s.busy?'disabled':'')+'>'+label+'　→</button></div>';
}
function update(s) {
  const old=state||{};
  const last=s.turns.at(-1);
  if (s.digest!==old.digest || s.receipt.status!==old.receipt?.status || s.uncertain!==old.uncertain) {
    node=-1;
    if (['version','model'].includes(last?.action)) tab=1;
    if (['check','simple'].includes(last?.action)) tab=2;
    panel(s,old);
  }
  state=s;
  $('#online').textContent=s.busy?'会话处理中':'实时会话';
  $('#session').textContent=s.session?'会话 · '+s.session:'';
  $('#error').hidden=!s.uncertain;
  if (s.uncertain) $('#error').textContent=last?.answer.includes('TOKEN_EXPIRED')
    ? '登录凭证过期，请重新登录，并核对原作业的审批情况。'
    : '写入结果待核实，已停止操作。';
  historyView(s);
  choices(s);
  $('#send').disabled=$('textarea').disabled=s.busy||s.uncertain;
  document.body.dataset.busy=String(s.busy);
  document.body.dataset.revision=String(s.revision);
  if (s.busy) timer=setTimeout(()=>request('/state'),230);
}
async function request(path, data) {
  clearTimeout(timer);
  try {update(await post(path,data));}
  catch {
    $('#error').hidden=false;
    $('#error').textContent='连接中断或版本已变化。请刷新核对最新状态，操作不会自动重试。';
    $('#online').textContent='需要刷新';
    $('#send').disabled=true;
    $('#choices').replaceChildren();
    document.body.dataset.busy='error';
  } finally {sending=false;}
}
function turn(action,text='',snapshot=state) {
  if (!state || sending || state.busy || state.uncertain || !$('#error').hidden) return;
  start=performance.now();
  sending=true;
  request('/turn',{action,text,revision:snapshot.revision,digest:snapshot.digest});
}
$('form').onsubmit=e=>{
  e.preventDefault();
  const input=$('textarea'),val=input.value.trim();
  if (!val||sending||state?.busy) return;
  turn('chat',val);
  input.value='';
  input.rows=1;
};
$('textarea').onkeydown=e=>{
  if (e.key==='Enter' && !e.shiftKey && !e.isComposing) {
    e.preventDefault();$('form').requestSubmit();
  }
};
$('textarea').oninput=e=>{e.target.rows=e.target.value.length>33?2:1;};
$('main').onclick=e=>{
  const b=e.target.closest('button');
  if (!b||b.disabled) return;
  const {tab:t,node:n,action:a,suggest}=b.dataset;
  if (suggest!==undefined) {
    $('textarea').value='把折叠屏解锁周报做成每日任务，先给我看草稿。';
    $('textarea').focus();
  } else if (t!==undefined) {tab=Number(t);choices(state);}
  else if (n!==undefined) {
    node=node===Number(n)?-1:Number(n);
    panel(state);
    if (node>=0) $('pre').scrollIntoView({block:'nearest',behavior:'smooth'});
  } else if (a==='save'||a==='submit') {
    pending={action:a,snapshot:state};
    const d=state.draft;
    $('#confirm-title').textContent=a==='save'?'确认保存停用草稿？':'确认提交本地发布审批？';
    $('#summary').textContent=[d.name,'每天 '+state.spec.at+'（上海） · 失败重试 '+d.maxRetries+' 次',
      d.tasks.map(x=>x.name).join(' → '),'草稿指纹　'+state.digest.slice(0,12),
      a==='save'?'仅新建停用作业。不会提审或运行。':
      '作业编号　'+state.receipt.jobId+'\n交由独立审核人复核，不启用调度。'].join('\n');
    $('#confirm').textContent=a==='save'?'仅保存草稿':'仅提交审批';
    $('dialog').showModal();
  } else if (a) turn(a);
};
$('#cancel').onclick=()=>$('dialog').close();
$('#confirm').onclick=()=>{
  $('dialog').close();turn(pending.action,'',pending.snapshot);
};
request('/state');
