# Console UI direction (owner, 2026-12-02, binding for the UI cleanup)

Owner's words, in order:
- 「功能基本覆盖，再把UI好好整一下，有点乱，过程性解释性信息，改变下展示方式」
- 「UI太多显示问题了」
- 「操作流程要尽可能简化下，后续还要加上一些流程申请的操作，审计记录什么的，增加管理的灵活性，本期不做，先优化UI」

What this means for the UI work now:
- **Make every operation as short as possible:**
  - Ask only for what is required, and fill sensible defaults for the rest. Optional and advanced fields go into a collapsed "更多设置" section.
  - One primary action per page or panel.
  - Prefer editing in place or a short side panel over long multi-section forms.
  - Confirm only destructive actions, and say exactly what will happen.
- **No explanatory or process text on the page.**
  - Labels are short.
  - Something a user really needs to know becomes a one-line field hint or a small "?" tooltip.
  - Delete design rationale, implementation notes and timing remarks such as "约 10 秒生效".
- **Fix every display problem**:
  - wrapping or squeezed labels;
  - truncated table columns;
  - misplaced numbers under bars;
  - repeated error text on every row. Show one banner per page when a backend is unreachable, and "—" in the cells.
  - It must also look right in a narrow window.
- **Navigation:** clear group names; no single-character labels such as 「看」.

Not in this phase, but leave room for it:
- Approval requests (流程申请) for changes, and richer audit records.
- Do not build them now. Keep one consistent save path per object, so an approval step can be inserted later without redesigning pages.
- The existing change log (变更记录) stays as it is.
