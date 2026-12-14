import { useEffect, useRef } from 'react';

export interface Hotkey {
  /** 例如 `mod+shift+p`、`mod+alt+c`、`mod+enter`、`ctrl+e`。 */
  combo: string;
  handler: (event: KeyboardEvent) => void;
  /** 返回 false 时跳过。 */
  when?: () => boolean;
  /** 输入框聚焦时是否仍然生效，默认 false。 */
  allowInInput?: boolean;
  preventDefault?: boolean;
}

interface ParsedCombo {
  mod: boolean;
  ctrl: boolean;
  alt: boolean;
  shift: boolean;
  key: string;
}

const isMac = typeof navigator !== 'undefined' && /Mac|iPhone|iPad/.test(navigator.platform);

function parse(combo: string): ParsedCombo {
  const parts = combo.toLowerCase().split('+');
  const key = parts[parts.length - 1] ?? '';
  return {
    mod: parts.includes('mod'),
    ctrl: parts.includes('ctrl'),
    alt: parts.includes('alt'),
    shift: parts.includes('shift'),
    key,
  };
}

function matches(event: KeyboardEvent, combo: ParsedCombo): boolean {
  // mod 在 Windows/Linux 上是 Ctrl，在 macOS 上是 ⌘；显式写了 ctrl 的组合才单独比对 ctrlKey。
  const primary = isMac ? event.metaKey : event.ctrlKey;
  if (combo.mod) {
    if (!primary) return false;
  } else if (combo.ctrl !== event.ctrlKey) {
    return false;
  }
  if (combo.alt !== event.altKey) return false;
  if (combo.shift !== event.shiftKey) return false;
  const key = event.key.toLowerCase();
  if (key === combo.key) return true;
  // 数字键在按住 Alt 时可能给出符号，回退到 event.code
  if (combo.key.length === 1 && event.code.toLowerCase() === `key${combo.key}`) return true;
  if (combo.key === '\\' && event.code === 'Backslash') return true;
  return false;
}

function isEditable(target: EventTarget | null): boolean {
  if (!(target instanceof HTMLElement)) return false;
  const tag = target.tagName;
  return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || target.isContentEditable;
}

/** 注册全局快捷键。combos 变化时重新绑定。 */
export function useHotkeys(hotkeys: Hotkey[]): void {
  const ref = useRef(hotkeys);
  ref.current = hotkeys;
  useEffect(() => {
    const parsed = ref.current.map((hotkey) => ({ hotkey, combo: parse(hotkey.combo) }));
    const onKeyDown = (event: KeyboardEvent) => {
      for (const { hotkey, combo } of parsed) {
        if (!matches(event, combo)) continue;
        if (hotkey.when && !hotkey.when()) continue;
        if (!hotkey.allowInInput && isEditable(event.target)) continue;
        if (hotkey.preventDefault !== false) event.preventDefault();
        hotkey.handler(event);
        return;
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, []);
}

/** 把快捷键组合转换成展示文本，例如 `Ctrl+Shift+P`。 */
export function formatCombo(combo: string): string {
  const parts = combo.split('+');
  const pretty = parts.map((part) => {
    const lower = part.toLowerCase();
    if (lower === 'mod') return isMac ? '⌘' : 'Ctrl';
    if (lower === 'ctrl') return 'Ctrl';
    if (lower === 'alt') return isMac ? '⌥' : 'Alt';
    if (lower === 'shift') return isMac ? '⇧' : 'Shift';
    if (lower === 'enter') return 'Enter';
    if (lower === 'escape') return 'Esc';
    if (lower === 'backslash') return '\\';
    return part.length === 1 ? part.toUpperCase() : part[0].toUpperCase() + part.slice(1);
  });
  return isMac ? pretty.join('') : pretty.join('+');
}
