// 平台模型说明页：概念、查询链路、分层限额、审批与权限、已生效 vs 仅声明及可搜索术语速查。

import React, { useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../api/client';
import { DataTable, type Column } from '../components/DataTable';
import { Card, Notice, PageLayout, Status, Tag } from '../components/Primitives';
import { fmtNum } from '../lib/format';
import {
  GLOSSARY,
  GUIDE_SECTIONS,
  LIMITS_DB,
  LIMITS_SPARK,
  LIMITS_TRINO,
  RAISE_KINDS,
  RAISE_WAYS,
  ROLE_ROWS,
  STATUS_ROWS,
  type FeatureStatus,
  type LimitRow,
} from '../lib/guide';
import { crumbsFor } from '../lib/nav';
import { replaceParams, useAppStore } from '../store/appStore';

interface LiveCapacity {
  trinoPromised: number;
  sparkPromised: number;
  trinoPhysical: number | null;
  sparkPhysical: number | null;
}

const STATUS_BADGE: Record<FeatureStatus, { kind: 'ok' | 'warn' | 'off'; label: string }> = {
  live: { kind: 'ok', label: '已生效' },
  partial: { kind: 'warn', label: '部分生效' },
  declared: { kind: 'off', label: '仅声明' },
};

const LIMIT_COLUMNS: Column<LimitRow>[] = [
  { label: '层级', key: 'layer', render: (r) => <strong>{r.layer}</strong> },
  { label: '配置项', key: 'item' },
  { label: '在哪配', key: 'where', priority: 2 },
  { label: '谁能改', key: 'who', priority: 3 },
  { label: '超限表现', key: 'onHit', priority: 2 },
];

export default function ModelGuidePage(): React.ReactElement {
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const params = useAppStore((s) => s.params);
  const targetSection = params.get('s') || '';

  const [flashId, setFlashId] = useState<string>('');
  const [glossaryQuery, setGlossaryQuery] = useState('');
  const [liveCap, setLiveCap] = useState<LiveCapacity | null>(null);
  const flashTimerRef = useRef<number | null>(null);

  // 深度链接到具体章节：滚动定位 + 1.5s 高亮闪烁（兼容同路由切换，无整页重挂载）
  useEffect(() => {
    if (!targetSection) return;
    const elId = `guide-${targetSection}`;
    const run = () => {
      const el = document.getElementById(elId);
      if (el) {
        el.scrollIntoView({ block: 'start', behavior: 'smooth' });
        setFlashId(targetSection);
        if (flashTimerRef.current !== null) window.clearTimeout(flashTimerRef.current);
        flashTimerRef.current = window.setTimeout(() => {
          setFlashId((cur) => (cur === targetSection ? '' : cur));
        }, 1500);
      }
    };
    const raf = window.requestAnimationFrame(run);
    return () => {
      window.cancelAnimationFrame(raf);
      if (flashTimerRef.current !== null) {
        window.clearTimeout(flashTimerRef.current);
        flashTimerRef.current = null;
      }
    };
  }, [targetSection]);

  // 平台管理员可选展示当前承诺配额 vs 物理容量一行实时对照
  useEffect(() => {
    if (!platformAdmin) {
      setLiveCap(null);
      return;
    }
    let alive = true;
    Promise.all([
      api.get('/api/v1/overview').catch(() => null),
      api.get('/api/v1/trino-backstop').catch(() => null),
    ]).then(([ov, bs]) => {
      if (!alive || !ov) return;
      const tenants: any[] = ov.tenants || [];
      const sparkPools: any[] = ov.sparkPools || [];
      const trinoPromised = tenants.reduce((s, t) => s + Number(t.trinoQuota || 0), 0);
      const sparkPromised = tenants.reduce((s, t) => s + Number(t.sparkQuota || 0), 0);
      const sparkCaps = sparkPools.map((p) => Number(p.maxConcurrency || 0)).filter((n) => n > 0);
      const sparkPhysical = sparkCaps.length ? sparkCaps.reduce((a, b) => a + b, 0) : null;
      let trinoPhysical: number | null = null;
      if (bs && Array.isArray(bs.clusters)) {
        const activeCaps = bs.clusters
          .filter((c: any) => c.active !== false && c.parts)
          .map((c: any) => Number(c.parts?.analytic?.maxConcurrency ?? c.parts?.global?.maxConcurrency ?? 0))
          .filter((n: number) => n > 0);
        if (activeCaps.length) trinoPhysical = activeCaps.reduce((a: number, b: number) => a + b, 0);
      }
      setLiveCap({ trinoPromised, sparkPromised, trinoPhysical, sparkPhysical });
    });
    return () => {
      alive = false;
    };
  }, [platformAdmin]);

  const filteredGlossary = useMemo(() => {
    const q = glossaryQuery.trim().toLowerCase();
    if (!q) return [...GLOSSARY];
    return GLOSSARY.filter(
      (g) =>
        g.term.toLowerCase().includes(q) ||
        g.code.toLowerCase().includes(q) ||
        g.def.toLowerCase().includes(q),
    );
  }, [glossaryQuery]);

  const jumpTo = (id: string) => {
    replaceParams({ s: id });
    const el = document.getElementById(`guide-${id}`);
    if (el) {
      el.scrollIntoView({ block: 'start', behavior: 'smooth' });
      setFlashId(id);
      if (flashTimerRef.current !== null) window.clearTimeout(flashTimerRef.current);
      flashTimerRef.current = window.setTimeout(() => {
        setFlashId((cur) => (cur === id ? '' : cur));
      }, 1500);
    }
  };

  const sectionClass = (id: string) => (flashId === id ? 'guide-section guide-flash' : 'guide-section');

  return (
    <PageLayout
      title="平台模型说明"
      desc="平台概念、查询链路、分层限额与权限的统一说明；完整版见仓库 docs/concepts.md。"
      crumbs={crumbsFor('guide')}
    >
      <nav className="guide-toc" aria-label="章节目录">
        {GUIDE_SECTIONS.map((sec) => (
          <a
            key={sec.id}
            href={`#/guide?s=${sec.id}`}
            className={targetSection === sec.id ? 'guide-toc-item is-active' : 'guide-toc-item'}
            onClick={(e) => {
              e.preventDefault();
              jumpTo(sec.id);
            }}
          >
            {sec.title}
          </a>
        ))}
      </nav>

      {/* 1. 一条查询怎么走 */}
      <section id="guide-flow" className={sectionClass('flow')}>
        <Card title="1. 一条查询怎么走" sub="所有客户端统一使用标准 Trino 协议接入统一查询网关，按 8 步治理链路由至底层计算引擎">
          <div className="guide-lanes is-single">
            <div className="guide-lane is-analytic">
              <div className="guide-lane-head">
                <span className="guide-lane-title">统一查询主链路</span>
                <Tag>查询网关 uqp-gateway</Tag>
              </div>
              <p className="guide-lane-sub">面向人工查询（ADHOC）、调度作业（ETL）、智能体（AGENT）</p>
              <ol className="guide-steps">
                <li className="guide-step">
                  <span className="guide-step-num">1</span>
                  <div className="guide-step-body">
                    <strong>入口允许网段 + 认证与吊销</strong>
                    <p>校验来源 CIDR、个人 SSO Token 或服务账号 JWT，并检查个人 Token 吊销时间点。</p>
                  </div>
                </li>
                <li className="guide-step">
                  <span className="guide-step-num">2</span>
                  <div className="guide-step-body">
                    <strong>定租户 + 独占网关校验</strong>
                    <p>服务账号取绑定租户；个人按「个人归属 → 最深部门归属 → 公共租户」确定租户。随后执行独占网关双向门禁：独占实例拒绝非本租户（403 TENANT_GATEWAY_MISMATCH），共享实例拒绝已交付独占网关的租户并提示独占入口地址（403 USE_DEDICATED_GATEWAY）。</p>
                  </div>
                </li>
                <li className="guide-step">
                  <span className="guide-step-num">3</span>
                  <div className="guide-step-body">
                    <strong>定资源组</strong>
                    <p>在本租户分组规则中按优先级首条命中，兜底进默认资源组并叠加生效中的临时提额。</p>
                  </div>
                </li>
                <li className="guide-step">
                  <span className="guide-step-num">4</span>
                  <div className="guide-step-body">
                    <strong>定数据源与表级权限</strong>
                    <p>按 cid 或 catalog 定位数据源，执行只读策略与表级数据角色校验。</p>
                  </div>
                </li>
                <li className="guide-step">
                  <span className="guide-step-num">5</span>
                  <div className="guide-step-body">
                    <strong>按数据源引擎选目标</strong>
                    <div className="guide-split">
                      <div className="guide-engine-box is-trino">
                        <div className="guide-engine-name">Trino 数据源</div>
                        <div className="guide-engine-path">资源组的 Trino 路由组（可选 Trino 路由策略）→ Trino Engine</div>
                      </div>
                      <div className="guide-engine-box is-spark">
                        <div className="guide-engine-name">Spark 数据源</div>
                        <div className="guide-engine-path">资源组的 Spark Engine → Spark Proxy</div>
                      </div>
                      <div className="guide-engine-box is-db">
                        <div className="guide-engine-name">MySQL / Doris / ClickHouse</div>
                        <div className="guide-engine-path">数据源绑定的 DB Proxy</div>
                      </div>
                    </div>
                  </div>
                </li>
                <li className="guide-step">
                  <span className="guide-step-num">6</span>
                  <div className="guide-step-body">
                    <strong>逐层限额与 Redis 占位</strong>
                    <p>按 &#123;rg&#125; → &#123;tenant&#125; → &#123;pool&#125; 原子检查分引擎并发与 1 天 / 7 天用量并写占位（元数据 / 探测语句免占位）。</p>
                  </div>
                </li>
                <li className="guide-step">
                  <span className="guide-step-num">7</span>
                  <div className="guide-step-body">
                    <strong>零拷贝流式执行与翻页</strong>
                    <p>流式透传结果页，窥探流头 ≤ 4KB 识别终态即刻释放占位。</p>
                  </div>
                </li>
                <li className="guide-step">
                  <span className="guide-step-num">8</span>
                  <div className="guide-step-body">
                    <strong>Kafka 异步计量与兜底释放</strong>
                    <p>Trino 与 Proxy 写入完成事件，uqp-usage-meter 幂等累加今日 / 近 7 天用量并兜底释放占位。</p>
                  </div>
                </li>
              </ol>
            </div>
          </div>

          <details className="adv-details" style={{ marginTop: '14px' }}>
            <summary>高级扩展：独立在线只读入口模式（可选）</summary>
            <div className="adv-body">
              <p className="muted" style={{ marginTop: 0 }}>
                当部分服务端应用需要与主查询网关物理隔离、且零 PostgreSQL / 零 Redis 依赖的轻量只读链路时，可通过同一镜像以{' '}
                <code>uqp.mode=serving</code> 额外部署 <code>uqp-gateway-serving</code>，仅接受 <code>SERVING</code>{' '}
                负载类型服务账号，按约 30 秒同步的 Console 只读快照执行数据源白名单与只读拦截；各配置页均已将该模式收口在「高级选项」折叠区内，不影响默认主架构使用。
              </p>
            </div>
          </details>
        </Card>
      </section>

      {/* 2. 定租户 */}
      <section id="guide-tenant" className={sectionClass('tenant')}>
        <Card title="2. 定租户" sub="网关先定租户，后续所有分组规则与配额均严格隔离在本租户内">
          <ol className="guide-ordered">
            <li>
              <strong>服务账号</strong>：直接使用服务账号登记时绑定的租户（<code>uqp_service_account.tenant</code>，缺失时回退公共租户）。
            </li>
            <li>
              <strong>个人账号 · 个人归属优先</strong>：查询 <code>uqp_tenant_member</code> 中 <code>PERSON</code> 类型的精确匹配。
            </li>
            <li>
              <strong>个人账号 · 部门归属次之</strong>：沿企业身份 <code>deptPath</code>（从根部门到本人直属部门）<strong>从最深（直属）向上遍历</strong>，命中首个 <code>DEPT</code> 映射即定租户（绑定上级部门自动覆盖所有下级部门，子部门映射优先于上级部门）。
            </li>
            <li>
              <strong>兜底归入公共租户</strong>：以上均未命中时，归入平台内置「公共租户」（<code>public</code>）。
            </li>
          </ol>
        </Card>
      </section>

      {/* 3. 定资源组与分组规则 */}
      <section id="guide-rg" className={sectionClass('rg')}>
        <Card title="3. 定资源组与分组规则" sub="分组规则决定 Trino / Spark / 直连 DB 三类查询归属哪个资源组">
          <ul className="guide-list">
            <li>
              <strong>租户隔离匹配</strong>：仅所属资源组属于当前租户的分组规则参与匹配，其他租户的规则与默认资源组绝不生效。
            </li>
            <li>
              <strong>优先级顺序</strong>：按 <code>priority</code> 升序、同优先级按规则 <code>id</code> 升序，<strong>首条命中即生效</strong>。
            </li>
            <li>
              <strong>条件逻辑（维度间 AND，维度内 OR）</strong>：账号、负载类型、数据源、数据角色、部门、时间段 6 个维度全部满足才命中；任一维度列表内命中一项即可，留空表示不限该维度。部门规则自动包含下级部门。
            </li>
            <li>
              <strong>时间段规则</strong>：按东八区（<code>+08:00</code>）本地时间判断，支持跨午夜区间（如 <code>22:00-06:00</code>）。
            </li>
            <li>
              <strong>默认资源组兜底与拒单</strong>：未命中任何规则时进入本租户 <code>is_default=1</code> 的默认资源组；若本租户未配置默认资源组，网关拒绝查询并返回 <code>503 RESOURCE_GROUP_NOT_CONFIGURED</code>。
            </li>
            <li>
              <strong>临时提额叠加</strong>：命中资源组后，将当前未过期的本组临时提额（<code>uqp_quota_override</code>）按 <code>id</code> 升序依次叠加覆盖。
            </li>
          </ul>
          <Notice kind="info">
            注意：控制台里「分组规则」位于「路由与分组」页下方，覆盖 <strong>Trino、Spark 与直连 DB</strong> 全部三类查询；同页的「Trino 路由策略」仅作用于 Trino 查询的动态路由。
          </Notice>
        </Card>
      </section>

      {/* 4. 按数据源引擎选目标 */}
      <section id="guide-target" className={sectionClass('target')}>
        <Card title="4. 按数据源引擎选目标" sub="Trino / Spark 按资源组决定算力池，直连 DB 按数据源绑定物理代理">
          <div className="guide-split">
            <div className="guide-engine-box is-trino">
              <div className="guide-engine-name">Trino 数据源（按资源组）</div>
              <p className="guide-engine-path">
                取当前资源组的 <strong>Trino 路由组</strong>（可选叠加 Trino 路由策略，受租户允许清单护栏约束）→ 路由组内健康的 <strong>Trino Engine</strong>。
              </p>
            </div>
            <div className="guide-engine-box is-spark">
              <div className="guide-engine-name">Spark 数据源（按资源组）</div>
              <p className="guide-engine-path">
                取当前资源组的 <strong>Spark Engine</strong>（来自租户允许清单）→ 关联的 <strong>Spark Proxy</strong> → Spark Connect。
              </p>
            </div>
            <div className="guide-engine-box is-db">
              <div className="guide-engine-name">MySQL / Doris / ClickHouse（按数据源）</div>
              <p className="guide-engine-path">
                取数据源自身绑定的 <strong>DB Proxy</strong>（<code>adapterGroupAnalytic</code>）直连业务库。
              </p>
            </div>
          </div>
          <p className="guide-explain">
            <strong>为什么划分方式不同？</strong> Trino 与 Spark 是存算分离的多租户计算引擎，同一个湖仓数据源需要按租户和负载场景（如人工查询 vs 调度作业）路由到不同规格的计算池，因此绑定在「资源组」上；而 MySQL / Doris / ClickHouse 是存算一体的确定数据库实例，其网络可达性与凭据拉取权限绑定在具体 DB Proxy 上，因此直接绑定在「数据源」上。
          </p>
        </Card>
      </section>

      {/* 5. 分层限额 */}
      <section id="guide-limits" className={sectionClass('limits')}>
        <Card title="5. 分层限额" sub="资源组并发按 Trino / Spark / DB 三引擎独立配置（V8），逐层校验，任一层触顶即拦截或排队">
          <Notice kind="info">
            <strong>免占位豁免语句：</strong>
            <code>SHOW</code>、<code>DESCRIBE</code>、系统表 schema 探测，以及租户配额大于 0 时的平凡常量探测（如 <code>SELECT 1</code>）不占用并发占位；业务表查询、非平凡计算（如 <code>UNNEST</code> / 递归 CTE / 函数 / JOIN）以及零配额租户查询必须获取占位。
          </Notice>

          <h3 className="guide-h3">Trino Engine 查询分层限额</h3>
          <DataTable
            caption="Trino 查询分层限额"
            rows={[...LIMITS_TRINO]}
            rowKey={(r) => r.layer}
            columns={LIMIT_COLUMNS}
          />

          <h3 className="guide-h3">Spark Engine 查询分层限额</h3>
          <DataTable
            caption="Spark 查询分层限额"
            rows={[...LIMITS_SPARK]}
            rowKey={(r) => r.layer}
            columns={LIMIT_COLUMNS}
          />

          <h3 className="guide-h3">直连 DB（MySQL / Doris / ClickHouse）分层限额</h3>
          <DataTable
            caption="直连 DB 查询分层限额"
            rows={[...LIMITS_DB]}
            rowKey={(r) => r.layer}
            columns={LIMIT_COLUMNS}
          />

          <div className="guide-callout">
            <strong>超卖说明（承诺配额 vs 物理容量）：</strong>
            平台允许各租户并发配额之和（Σ 租户配额）高于底层物理引擎容量，以支持多业务线错峰复用。当多租户同时打满时，底层的 Trino Engine 保护上限（排队/拒单）与 Spark Engine 并发上限（<code>429 POOL_FULL</code>）将作为最终物理护栏生效。
            {platformAdmin && liveCap ? (
              <div className="guide-live-cap">
                当前环境实时对照：承诺总配额 <strong>Trino {fmtNum(liveCap.trinoPromised)}</strong> /{' '}
                <strong>Spark {fmtNum(liveCap.sparkPromised)}</strong>；底层物理上限{' '}
                <strong>
                  Trino Engine 业务查询层 {liveCap.trinoPhysical !== null ? fmtNum(liveCap.trinoPhysical) : '未配置'}
                </strong>{' '}
                /{' '}
                <strong>
                  Spark Engine {liveCap.sparkPhysical !== null ? fmtNum(liveCap.sparkPhysical) : '未配置'}
                </strong>
                。
              </div>
            ) : null}
          </div>
        </Card>
      </section>

      {/* 6. 提额与审批 */}
      <section id="guide-raise" className={sectionClass('raise')}>
        <Card title="6. 提额与审批" sub="区分 3 种提额路径与 4 类审批申请的自动生效 / 待交付边界">
          <h3 className="guide-h3">三种提额方式对比</h3>
          <DataTable
            caption="三种提额方式对比"
            rows={[...RAISE_WAYS]}
            rowKey={(r) => r.way}
            columns={[
              { label: '方式', key: 'way', render: (r) => <strong>{r.way}</strong> },
              { label: '发起人', key: 'initiator', priority: 2 },
              { label: '是否需要审批', key: 'approval' },
              { label: '作用范围', key: 'scope', priority: 2 },
              { label: '操作入口', key: 'where', priority: 3 },
            ]}
          />

          <h3 className="guide-h3">四类审批申请处理行为</h3>
          <DataTable
            caption="四类审批申请"
            rows={[...RAISE_KINDS]}
            rowKey={(r) => r.kind}
            columns={[
              { label: '申请类型', key: 'name', render: (r) => <><strong>{r.name}</strong> <span className="mono muted">{r.kind}</span></> },
              { label: '批准后是否自动生效', key: 'autoApply' },
              { label: '批准后状态与后续动作', key: 'afterApprove', priority: 2 },
            ]}
          />
        </Card>
      </section>

      {/* 7. 角色与权限 */}
      <section id="guide-roles" className={sectionClass('roles')}>
        <Card
          title="7. 角色与权限"
          sub={`当前登录身份：${platformAdmin ? '平台管理员' : '租户管理员'}（下方对应列已高亮标出）`}
        >
          <DataTable
            caption="平台管理员与租户管理员权限矩阵"
            rows={[...ROLE_ROWS]}
            rowKey={(r) => r.capability}
            columns={[
              { label: '能力 / 页面', key: 'capability', render: (r) => <strong>{r.capability}</strong> },
              {
                label: platformAdmin ? '平台管理员（当前）' : '平台管理员',
                key: 'platform',
                render: (r) => <span className={platformAdmin ? 'guide-role-cur' : undefined}>{r.platform}</span>,
              },
              {
                label: !platformAdmin ? '租户管理员（当前）' : '租户管理员',
                key: 'tenant',
                render: (r) => <span className={!platformAdmin ? 'guide-role-cur' : undefined}>{r.tenant}</span>,
              },
            ]}
          />
        </Card>
      </section>

      {/* 8. 已生效 vs 仅声明 */}
      <section id="guide-status" className={sectionClass('status')}>
        <Card title="8. 已生效 vs 仅声明（诚实现状）" sub="逐项对照网关与控制台真实运行态行为，不把未闭环配置包装为已生效能力">
          <DataTable
            caption="功能生效状态对照"
            rows={[...STATUS_ROWS]}
            rowKey={(r) => r.item}
            columns={[
              { label: '配置项', key: 'item', render: (r) => <strong>{r.item}</strong> },
              {
                label: '状态',
                key: 'status',
                render: (r) => {
                  const b = STATUS_BADGE[r.status];
                  return <Status kind={b.kind}>{b.label}</Status>;
                },
              },
              { label: '真实运行态机制说明', key: 'note', priority: 2 },
            ]}
          />
        </Card>
      </section>

      {/* 9. 术语速查 */}
      <section id="guide-glossary" className={sectionClass('glossary')}>
        <Card
          title="9. 术语速查"
          sub="与 docs/concepts.md §2 术语表保持完全一致"
          actions={
            <div className="guide-search-wrap">
              <input
                type="search"
                className="input guide-search"
                aria-label="搜索术语"
                placeholder="搜索术语名称、字段名或说明…"
                value={glossaryQuery}
                onChange={(e) => setGlossaryQuery(e.target.value)}
              />
              <span className="muted nowrap">
                {glossaryQuery.trim()
                  ? `显示 ${filteredGlossary.length} / ${GLOSSARY.length} 项`
                  : `共 ${GLOSSARY.length} 项`}
              </span>
            </div>
          }
        >
          <DataTable
            caption="标准术语速查表"
            rows={filteredGlossary}
            rowKey={(r) => r.term}
            empty={<p className="muted">没有匹配“{glossaryQuery}”的术语。</p>}
            columns={[
              { label: '名称', key: 'term', render: (r) => <strong>{r.term}</strong> },
              { label: '代码 / 字段', key: 'code', priority: 2, render: (r) => <code className="guide-code">{r.code}</code> },
              { label: '含义', key: 'def' },
              { label: '在哪配', key: 'where', priority: 3 },
              { label: '谁能改', key: 'who', priority: 3 },
            ]}
          />
        </Card>
      </section>
    </PageLayout>
  );
}
