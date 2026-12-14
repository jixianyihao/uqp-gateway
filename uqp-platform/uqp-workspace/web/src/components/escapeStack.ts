type DismissHandler = () => void;

const stack: DismissHandler[] = [];
let attached = false;

function onGlobalKeyDown(event: KeyboardEvent) {
  if (event.key !== 'Escape' || stack.length === 0) return;
  event.preventDefault();
  event.stopPropagation();
  const top = stack[stack.length - 1];
  top?.();
}

function syncListener() {
  if (typeof document === 'undefined') return;
  if (stack.length > 0 && !attached) {
    document.addEventListener('keydown', onGlobalKeyDown, true);
    attached = true;
  } else if (stack.length === 0 && attached) {
    document.removeEventListener('keydown', onGlobalKeyDown, true);
    attached = false;
  }
}

/**
 * 注册浮层 Escape 关闭回调，严格按后进先出（LIFO）仅关闭最顶层浮层。
 * 返回注销函数供 useEffect cleanup 调用。
 */
export function registerEscapeDismiss(handler: DismissHandler): () => void {
  stack.push(handler);
  syncListener();
  return () => {
    const idx = stack.lastIndexOf(handler);
    if (idx >= 0) stack.splice(idx, 1);
    syncListener();
  };
}
