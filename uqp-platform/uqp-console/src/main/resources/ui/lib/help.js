// 概念说明：每个概念只在这里写一次，页面上用“?”按钮引用（components/tip.js）。
// 每条最多两句，说用户关心的事，不说实现。

import { state } from '../app.js';

const zone = () => (state.dayOffset === '+08:00' ? '东八区' : `UTC${state.dayOffset}`);

export const HELP = {
  // 租户
  quota: '租户在一种引擎上最多同时跑几个查询。',
  allowList: '资源组只能用清单里的 Trino 转发组和 Spark 池。只给一个租户用就是独占，给几个用就是共用。',
  tenantAdmins: '租户管理员能管本租户的资源组及其临时提额、分组规则、用量和服务账号（只签普通 token）。租户并发由平台管理员临时增加，可供全租户共享或仅供指定账号使用。',
  builtInTenant: '没归任何租户的人都算公共租户，它不能删除。',
  members: '人按部门归属（含下级部门），也可以单独指定某个人。服务账号在新建时选租户。',
  defaultGroup: '没命中分组规则的查询进这个组。',

  // 资源组、用量
  concurrency: '同时在跑的查询个数，各引擎一起算。',
  usageLimits: () => `Trino 按 CPU 时间算，Spark 按占用时长算；“今天”按${zone()}的自然日。`,
  queryLimits: '超过就停掉这个查询。运行时长留空按平台上限，其余留空表示不限。',
  sparkPool: '所有资源组的 Spark 查询一起占用 Spark 池的并发，满了新的 Spark 查询会被拒绝。',
  releaseSlot: '查询结束后会自动释放；只在查询已经结束、并发却一直不降时用。',
  submitting: '还在提交中，60 秒内会自己释放或转为正式查询。',

  // 分组规则
  rules: '先按归属确定账号属于哪个租户，再按这个租户的规则从优先级小到大逐条看，第一条条件全部满足的说了算。',
  ruleConditions: '填了的条件要同时满足；一个条件填多个值，满足其一即可。',
  ruleWorkload: '人发起的查询都算人工查询；服务账号按登记的负载类型。',

  // 临时提额
  raiseValues: '只填要改的项，留空的保持原样。',

  // 服务账号、入口
  workload: '决定走哪个入口：调度作业和智能体走分析入口，网站走网站入口。',
  trusted: '受信 token 不查来源网段，每次使用都记审计。',
  personRevoke: '让这个人现在的 token 失效；重新登录拿到的新 token 仍可用。要长期挡住，请在统一登录停用账号。',
  analyticEntry: 'Trino 客户端、bd-cli、调度作业和智能体走这里。',
  servingEntry: '网站、看板等服务端程序走这里。',

  // 平台
  queryCeiling: '单个查询最长能跑多久，各租户都一样；资源组里填得更长也按这里算。',
  other: '没有专门规则的数据源或负载类型按“其余”。',
  guardCap: '给这个数据源的 Adapter 组单独设了并发上限时，以那里为准。',
  adapterCap: '每台 Adapter 同时最多跑几个查询。没单独设时，扩展库按护库规则，Spark 按 20 个。',
  strategy: '组里有多台 Adapter 时，新查询怎么分给它们。',
  catalog: 'Trino 填它自己的 catalog 名；其他引擎可以不填，默认用 c 加 cid。',
  permissionName: '同一张表经 Trino、Spark 查时填一样的权限名，只管一份权限。留空同 catalog 名。',
  secret: '加密保存，页面不显示。',
  backstop: '不分租户，管整个集群：一个总上限，下面分析、网站、其他三层各有上限。转发组的总并发是组里各集群“分析”层的同时最多之和。',
  suggested: '按集群内存给出：整个集群 80%、分析 60%、网站 30%、其他 10%。',
  bsConcurrency: '这一层同时最多跑几个查询；填 0 的层只排队不跑。',
  bsQueued: '排满后新查询直接被拒绝。',
  bsMemory: '这一层最多用多少内存。',
  bsWeight: '各层抢名额的先后，越大越先。',
  changeLog: '密码等敏感内容不记录。',
};

export function helpText(key) {
  const v = HELP[key];
  return typeof v === 'function' ? v() : (v || '');
}
