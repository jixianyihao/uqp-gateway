import React, { useEffect, useRef } from 'react';
import { requestCloseLayer, useAppStore, type LayerEntry, type SheetContext } from '../store/appStore';
import { Btn } from './Primitives';
import { anyPopoverOpen } from './Tip';

function focusables(root: HTMLElement): HTMLElement[] {
  return [
    ...root.querySelectorAll<HTMLElement>(
      'a[href], button, input, select, textarea, summary, [tabindex]:not([tabindex="-1"])',
    ),
  ].filter((el) => !(el as HTMLButtonElement).disabled && !el.closest('[hidden]') && el.getClientRects().length > 0);
}

const LayerItem: React.FC<{ layer: LayerEntry; isTop: boolean }> = ({ layer, isTop }) => {
  const boxRef = useRef<HTMLDivElement>(null);

  const isDangerConfirm = layer.kind === 'confirm' && Boolean(layer.danger);

  useEffect(() => {
    const box = boxRef.current;
    if (!box) return;
    const raf = requestAnimationFrame(() => {
      if (layer.kind === 'confirm') {
        const target = box.querySelector<HTMLElement>(isDangerConfirm ? '.confirm-cancel' : '.confirm-ok') || box;
        target.focus();
      } else {
        const field = box.querySelector<HTMLElement>(
          'input:not([type="hidden"]):not([disabled]), select:not([disabled]), textarea:not([disabled])',
        );
        if (field && field.getClientRects().length) field.focus();
        else (focusables(box)[0] || box).focus();
      }
    });
    return () => cancelAnimationFrame(raf);
  }, [layer.id, layer.kind, isDangerConfirm]);

  if (layer.kind === 'confirm') {
    const titleId = `title-${layer.id}`;
    const bodyId = `body-${layer.id}`;
    const parts = (Array.isArray(layer.message) ? layer.message : [layer.message]).filter(Boolean);
    return (
      <div className="layer layer-modal" inert={!isTop || undefined}>
        <div className="layer-backdrop" onClick={() => layer.resolve(false)} />
        <div
          ref={boxRef}
          className="modal confirm"
          role="alertdialog"
          aria-modal="true"
          aria-labelledby={titleId}
          aria-describedby={bodyId}
          tabIndex={-1}
        >
          <div className="modal-head">
            <div className="sheet-titles">
              <h2 id={titleId} className="modal-title">
                {layer.title}
              </h2>
            </div>
          </div>
          <div id={bodyId} className="modal-body">
            {parts.map((p, i) => (typeof p === 'string' ? <p key={i}>{p}</p> : <React.Fragment key={i}>{p}</React.Fragment>))}
          </div>
          <div className="modal-footer">
            <Btn className="confirm-cancel" onClick={() => layer.resolve(false)}>
              {layer.cancelText}
            </Btn>
            <Btn className="confirm-ok" kind={layer.danger ? 'danger' : 'primary'} onClick={() => layer.resolve(true)}>
              {layer.confirmText}
            </Btn>
          </div>
        </div>
      </div>
    );
  }

  const titleId = `title-${layer.id}`;
  const ctx: SheetContext = {
    id: layer.id,
    close: () => useAppStore.getState().removeLayer(layer.id),
    requestClose: () => requestCloseLayer(layer.id),
    markDirty: () => useAppStore.getState().updateLayer(layer.id, { dirty: true }),
    markClean: () => useAppStore.getState().updateLayer(layer.id, { dirty: false }),
    setTitle: (title, subtitle) => {
      const patch: Partial<Extract<LayerEntry, { kind: 'panel' | 'modal' }>> = { title };
      if (subtitle !== undefined) patch.subtitle = subtitle;
      useAppStore.getState().updateLayer(layer.id, patch);
    },
  };

  return (
    <div className={`layer layer-${layer.kind}`} inert={!isTop || undefined}>
      <div className="layer-backdrop" onClick={() => void requestCloseLayer(layer.id)} />
      <div
        ref={boxRef}
        className={layer.kind}
        role="dialog"
        aria-modal="true"
        aria-labelledby={titleId}
        tabIndex={-1}
      >
        <div className={`${layer.kind}-head`}>
          <div className="sheet-titles">
            <h2 id={titleId} className={`${layer.kind}-title`}>
              {layer.title}
            </h2>
            {layer.subtitle ? <p className={`${layer.kind}-sub`}>{layer.subtitle}</p> : null}
          </div>
          <button
            type="button"
            className="btn btn-ghost btn-icon sheet-close"
            aria-label="关闭"
            onClick={() => void requestCloseLayer(layer.id)}
          >
            ×
          </button>
        </div>
        {layer.render(ctx)}
      </div>
    </div>
  );
};

export const LayerHost: React.FC = () => {
  const layers = useAppStore((s) => s.layers);

  useEffect(() => {
    document.body.classList.toggle('has-layer', layers.length > 0);
    return () => {
      document.body.classList.remove('has-layer');
    };
  }, [layers.length]);

  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape' && anyPopoverOpen()) return;
      const cur = useAppStore.getState().layers;
      if (!cur.length) return;
      const top = cur[cur.length - 1];
      if (e.key === 'Escape') {
        e.preventDefault();
        void requestCloseLayer(top.id);
      } else if (e.key === 'Tab') {
        const host = document.getElementById('layers');
        const dialogs = host?.querySelectorAll<HTMLElement>('[role="dialog"], [role="alertdialog"]');
        const box = dialogs && dialogs.length ? dialogs[dialogs.length - 1] : null;
        if (!box) return;
        const items = focusables(box);
        if (!items.length) {
          e.preventDefault();
          box.focus();
          return;
        }
        const first = items[0];
        const last = items[items.length - 1];
        if (e.shiftKey && (document.activeElement === first || !box.contains(document.activeElement))) {
          e.preventDefault();
          last.focus();
        } else if (!e.shiftKey && (document.activeElement === last || !box.contains(document.activeElement))) {
          e.preventDefault();
          first.focus();
        }
      }
    };
    document.addEventListener('keydown', onKeyDown);
    return () => document.removeEventListener('keydown', onKeyDown);
  }, []);

  return (
    <div id="layers">
      {layers.map((layer, idx) => (
        <LayerItem key={layer.id} layer={layer} isTop={idx === layers.length - 1} />
      ))}
    </div>
  );
};
