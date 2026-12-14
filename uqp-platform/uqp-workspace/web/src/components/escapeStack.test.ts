import { describe, expect, it, vi } from 'vitest';
import { registerEscapeDismiss } from './escapeStack';

describe('escapeStack', () => {
  it('dismisses only the topmost overlay on Escape (LIFO)', () => {
    const listeners = new Map<string, Set<(e: KeyboardEvent) => void>>();
    const prevDoc = globalThis.document;
    // 在 Node 测试环境下提供最小 document 事件桩
    Object.defineProperty(globalThis, 'document', {
      configurable: true,
      value: {
        addEventListener: (type: string, fn: (e: KeyboardEvent) => void) => {
          if (!listeners.has(type)) listeners.set(type, new Set());
          listeners.get(type)!.add(fn);
        },
        removeEventListener: (type: string, fn: (e: KeyboardEvent) => void) => {
          listeners.get(type)?.delete(fn);
        },
      },
    });
    try {
      const closeModal = vi.fn();
      const closePopover = vi.fn();
      const unsubModal = registerEscapeDismiss(closeModal);
      const unsubPopover = registerEscapeDismiss(closePopover);

      const fireEscape = () => {
        const evt = {
          key: 'Escape',
          preventDefault: vi.fn(),
          stopPropagation: vi.fn(),
        } as unknown as KeyboardEvent;
        for (const fn of [...(listeners.get('keydown') ?? [])]) fn(evt);
      };

      fireEscape();
      expect(closePopover).toHaveBeenCalledTimes(1);
      expect(closeModal).toHaveBeenCalledTimes(0);

      unsubPopover();
      fireEscape();
      expect(closeModal).toHaveBeenCalledTimes(1);

      unsubModal();
      expect(listeners.get('keydown')?.size ?? 0).toBe(0);
    } finally {
      Object.defineProperty(globalThis, 'document', { configurable: true, value: prevDoc });
    }
  });
});
