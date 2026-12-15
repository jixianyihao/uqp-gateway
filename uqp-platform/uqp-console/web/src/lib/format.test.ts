import { describe, expect, it } from 'vitest';
import { fmtQueryCancellation } from './format';

describe('终止查询审计', () => {
  it('保留已确认的取消结果，明确标出待核对的占位', () => {
    const canceled = { backendCanceled: true, slotReleased: false };
    expect(fmtQueryCancellation({ ...canceled, code: 'SLOT_RELEASE_UNCONFIRMED' }))
      .toBe('Trino 查询已取消，并发占位释放结果未确认');
    expect(fmtQueryCancellation(canceled)).toBe('Trino 查询已取消');
  });

  it('区分未确认、查询已结束和其他用量操作', () => {
    expect(fmtQueryCancellation({ code: 'CANCEL_UNCONFIRMED', backendCanceled: false })).toBe('终止结果未确认');
    expect(fmtQueryCancellation({ code: 'QUERY_ALREADY_FINISHED' })).toContain('查询已结束');
    expect(fmtQueryCancellation({ code: 'RESET_UNCONFIRMED' })).toBeNull();
  });
});
