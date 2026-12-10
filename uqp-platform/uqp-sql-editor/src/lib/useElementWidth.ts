import { useLayoutEffect, useRef, useState } from 'react';

/**
 * 观察元素自身的宽度，供窄栏布局切换使用。
 *
 * 初始值是 0（尚未测量）。调用方应把 0 当作「未知」，按宽布局渲染一次；
 * `useLayoutEffect` 在首次绘制前就会写入真实宽度，所以不会闪烁。
 */
export function useElementWidth<T extends HTMLElement>() {
  const ref = useRef<T | null>(null);
  const [width, setWidth] = useState(0);

  useLayoutEffect(() => {
    const node = ref.current;
    if (!node) return;
    setWidth(node.clientWidth);
    if (typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver(() => setWidth(node.clientWidth));
    observer.observe(node);
    return () => observer.disconnect();
  }, []);

  return [ref, width] as const;
}
