import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import type { PrepFlowItem } from '../api/lakehouse/engineering';
import type { DatasourceEntry } from '../api/WorkspaceBackend';
import { newPrepForm, prepFlowBody, PrepFlowRow, selectPrepSource } from './VisualDataPrepPage';

const lake: DatasourceEntry = { cid: '82', engine: 'TRINO', catalog: 'datalake', name: '湖仓', dialect: 'TRINO' };
const other = { ...lake, cid: '12', catalog: 'warehouse' };

describe('new preparation flow', () => {
  it('starts empty, prefers a real datalake catalog and never adds a sampling step', () => {
    const sources = [other, lake];
    const fresh = newPrepForm(sources);
    expect(fresh).toMatchObject({ name: '', description: '', schema: '', table: '' });
    expect(prepFlowBody(fresh, sources)).toBeNull();
    const form = { ...fresh, name: ' 终端激活 ', schema: ' ods ', table: ' device_activation ' };
    expect(prepFlowBody(form, sources)).toEqual({
      name: '终端激活', description: '', sourceCid: lake.cid, sourceEngine: 'TRINO', sourceCatalog: 'datalake',
      sourceSchema: 'ods', sourceTable: 'device_activation', steps: [],
    });
  });

  it('clears table selection on source changes and never silently replaces an unavailable source', () => {
    const form = { ...newPrepForm([lake]), name: '激活', schema: 'ods', table: 'activation' };
    expect(prepFlowBody(form, [other])).toBeNull();
    expect(prepFlowBody(form, [{ ...lake, engine: 'SPARK' }])).toBeNull();
    const changed = selectPrepSource(form, newPrepForm([other]).sourceKey);
    expect(changed).toMatchObject({ name: '激活', schema: '', table: '' });
    expect(prepFlowBody(changed, [other, lake])).toBeNull();
    expect(prepFlowBody({ ...changed, schema: 'ods', table: 'new_source' }, [lake, other])?.sourceCid).toBe(other.cid);
    expect(prepFlowBody({ ...form, ...newPrepForm([]), name: '维测', schema: 'ods', table: 'events' }, [])).toBeNull();
  });
});

describe('preparation flow access', () => {
  const row = (grants: Record<string, unknown>) => {
    const flow = {
      id: 'p1', tenantId: 't1', name: '解锁率', description: '', owner: 'owner', domain: '',
      certified: false, deprecated: false, favorite: true, sourceCid: '82', sourceEngine: 'TRINO',
      sourceCatalog: 'datalake', sourceSchema: 'ods', sourceTable: 'unlock_events', steps: [], compiledSql: '',
      createdAt: '', updatedAt: '2026-12-12T00:00:00Z', ...grants,
    } as PrepFlowItem;
    return renderToStaticMarkup(
      <table><tbody><PrepFlowRow flow={flow} onOpen={() => {}} onReload={async () => {}} /></tbody></table>,
    );
  };

  it.each([{}, { canEdit: false, canDelete: false }, { canEdit: 'true', canDelete: 1 }])(
    'allows viewing but hides mutations without explicit permissions (%j)', (grants) => {
      const html = row(grants);
      expect(html).toContain('查看流程');
      expect(html).toContain('解锁率');
      expect(html).not.toContain('进入编排');
      expect(html).not.toContain('aria-label="收藏"');
      expect(html).not.toContain('删除准备流');
    },
  );

  it('checks edit and delete grants independently', () => {
    const editor = row({ canEdit: true, canDelete: false });
    expect(editor).toContain('进入编排');
    expect(editor).toContain('aria-label="收藏"');
    expect(editor).not.toContain('删除准备流');
    const removal = row({ canEdit: false, canDelete: true });
    expect(removal).toContain('查看流程');
    expect(removal).not.toContain('aria-label="收藏"');
    expect(removal).toContain('删除准备流');
  });

  it('shows how many checks can block a job without exposing actions to a read-only member', () => {
    const html = row({ steps: [
      { type: 'QUALITY', action: 'KEEP' }, { type: 'LIMIT', limit: 10 },
      { type: 'QUALITY', action: 'DROP' }, { type: 'QUALITY', action: 'FAIL' },
    ] });
    expect(html).toContain('4 步');
    expect(html).toContain('3 项质量检查 · 1 项阻断');
    expect(html).toContain('查看流程');
    expect(html).not.toContain('进入编排');
  });
});
