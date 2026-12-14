// 系统运维（平台管理员）：平台运行状态、运行配置以及入口允许网段管理。

import React, { useCallback, useEffect, useRef, useState } from 'react';
import { api, ApiError } from '../api/client';
import { Btn, Card, Facts, KpiRow, PageLayout, Status, Tabs } from '../components/Primitives';
import { fmtSec } from '../lib/format';
import { crumbsFor } from '../lib/nav';
import { hashFor } from '../lib/url';
import { replaceParams, useAppStore, zoneLabel } from '../store/appStore';
import NetworksPage from './NetworksPage';

interface HealthResp {
  postgres?: { status?: string; latencyMs?: number; error?: string };
  gateway?: {
    status?: string;
    latencyMs?: number;
    configAgeSeconds?: number;
    error?: string;
    httpStatus?: number;
  };
  approvals?: { pending?: number; deliveryPending?: number };
  uptimeSeconds?: number;
  reloadSeconds?: number;
  dayOffset?: string;
}

const TABS = [
  { id: 'overview', label: '运行状态' },
  { id: 'networks', label: '入口允许网段' },
];

export default function SystemPage(): React.ReactElement {
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const reloadSeconds = useAppStore((s) => s.reloadSeconds);
  const dayOffset = useAppStore((s) => s.dayOffset);
  const params = useAppStore((s) => s.params);

  const initialTab = params.get('tab') === 'networks' ? 'networks' : 'overview';
  const [activeTab, setActiveTab] = useState<string>(initialTab);
  const [networksMounted, setNetworksMounted] = useState<boolean>(initialTab === 'networks');
  const [health, setHealth] = useState<HealthResp | null>(null);
  const [probeErr, setProbeErr] = useState<Error | null>(null);
  const [refreshing, setRefreshing] = useState<boolean>(false);
  const aliveRef = useRef(true);

  useEffect(() => {
    aliveRef.current = true;
    return () => {
      aliveRef.current = false;
    };
  }, []);

  useEffect(() => {
    const raw = params.get('tab');
    const next = raw === 'networks' ? 'networks' : 'overview';
    setActiveTab(next);
    if (next === 'networks') setNetworksMounted(true);
    if (raw === 'overview') {
      replaceParams({ tab: null });
    }
  }, [params]);

  const selectTab = useCallback((id: string, updateUrl = true) => {
    setActiveTab(id);
    if (id === 'networks') setNetworksMounted(true);
    if (updateUrl) replaceParams({ tab: id === 'networks' ? 'networks' : null });
  }, []);

  const refreshHealth = useCallback(async () => {
    setRefreshing(true);
    try {
      const data = (await api.get('/api/v1/system/health')) as HealthResp;
      if (!aliveRef.current) return;
      setHealth(data);
      setProbeErr(null);
    } catch (e) {
      if (e instanceof ApiError && e.handled) return;
      if (!aliveRef.current) return;
      setHealth(null);
      setProbeErr(e instanceof Error ? e : new Error('检测失败'));
    } finally {
      if (aliveRef.current) setRefreshing(false);
    }
  }, []);

  useEffect(() => {
    void refreshHealth();
  }, [refreshHealth]);

  const pg = health?.postgres || {};
  const gw = health?.gateway || {};
  const ap = health?.approvals || {};
  const pgUp = pg.status === 'UP';
  const gwStatus = gw.status || 'UNKNOWN';
  const pending = Number(ap.pending ?? 0);
  const deliveryPending = Number(ap.deliveryPending ?? 0);

  const pgValue = !health
    ? probeErr
      ? '检测失败'
      : '检测中…'
    : pgUp
      ? `在线${pg.latencyMs !== undefined ? ` · ${pg.latencyMs} ms` : ''}`
      : '异常';

  const gwValue = !health
    ? probeErr
      ? '检测失败'
      : '检测中…'
    : gwStatus === 'UP'
      ? `正常${gw.latencyMs !== undefined ? ` · ${gw.latencyMs} ms` : ''}`
      : gwStatus === 'DEGRADED'
        ? '降级'
        : '不可达';

  const gwSub = !health
    ? probeErr
      ? probeErr.message
      : undefined
    : gwStatus === 'UP'
      ? `配置同步于 ${gw.configAgeSeconds ?? '—'} 秒前 · 重载 ${health.reloadSeconds ?? reloadSeconds} 秒`
      : gw.error || `HTTP ${gw.httpStatus || '—'}`;

  const tabsNode = (
    <Tabs
      items={TABS}
      active={activeTab}
      label="系统运维分类"
      onSelect={(id) => selectTab(id, true)}
    />
  );

  return (
    <PageLayout
      title="系统运维"
      crumbs={crumbsFor('system')}
      actions={
        <Btn disabled={refreshing} onClick={() => void refreshHealth()}>
          刷新状态
        </Btn>
      }
    >
      <KpiRow
        items={[
          {
            label: '控制台数据库（PostgreSQL）',
            value: <Status kind={pgUp ? 'ok' : health ? 'error' : 'warn'}>{pgValue}</Status>,
            sub: pgUp ? undefined : pg.error || (probeErr ? probeErr.message : undefined),
            accent: pgUp ? 'var(--ok)' : 'var(--brick)',
          },
          {
            label: '查询网关',
            value: (
              <Status kind={gwStatus === 'UP' ? 'ok' : gwStatus === 'DEGRADED' || !health ? 'warn' : 'error'}>
                {gwValue}
              </Status>
            ),
            sub: gwSub,
            accent: gwStatus === 'UP' ? 'var(--ok)' : 'var(--amber)',
          },
          {
            label: '待办审批',
            value: health ? `${pending + deliveryPending} 条` : '—',
            sub: deliveryPending > 0 ? `含 ${deliveryPending} 条待交付` : undefined,
            accent: pending + deliveryPending > 0 ? 'var(--amber)' : 'var(--ok)',
          },
          {
            label: '控制台运行时长',
            value: health ? fmtSec(health.uptimeSeconds) : '—',
            sub: `时区 ${health?.dayOffset || dayOffset}`,
            accent: 'var(--water)',
          },
        ]}
      />

      {platformAdmin ? <div className="tabs-rail-mirrored">{tabsNode}</div> : tabsNode}

      <div className="tab-panel" role="tabpanel" hidden={activeTab !== 'overview'}>
        <div className="two-col">
          <Card title="运行配置">
            <Facts
              pairs={[
                ['配置重载周期', `约 ${reloadSeconds} 秒`],
                ['统计时区', `${zoneLabel()}（${dayOffset}）`],
                ['部署与扩缩容', 'Helm / GitOps'],
              ]}
            />
          </Card>
          <Card title="快捷入口">
            <Facts
              pairs={[
                ['Trino 路由', <a href={hashFor('trino-routing')}>路由策略与试算</a>],
                ['审批与变更', <a href={hashFor('changes', { tab: 'approvals' })}>审批管理与变更记录</a>],
                ['资源池管理', <a href={hashFor('resources')}>资源池管理</a>],
                ['查询安全红线', <a href={hashFor('query-guards')}>单查询上限与保护规则</a>],
                [
                  '入口允许网段',
                  <Btn kind="text" onClick={() => selectTab('networks', true)}>
                    入口允许网段
                  </Btn>,
                ],
              ]}
            />
          </Card>
        </div>
      </div>

      <div className="tab-panel embedded-page" role="tabpanel" hidden={activeTab !== 'networks'}>
        {networksMounted ? <NetworksPage embedded /> : null}
      </div>
    </PageLayout>
  );
}
