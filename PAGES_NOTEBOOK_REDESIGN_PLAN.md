# Pages controls + notebook header — redesign plan (interactive demo: `pages-notebook-redesign-demo.html`)

> Status: **plan + demo only — no app code changed yet.** Approve / adjust the
> decisions in §7 and implementation follows §6. Grounded in current source
> (`fix/stability-diagnostics` @ `027aa87`).

**One-line proposals**

1. Rebuild the Pages panel’s overlapping Select / Select-range /
   Select-chapter controls as **one merged selection toolbar**:
   Browse|Select segmented control + labelled range apply + count pill,
   where “Select chapter” is a preset that selects the **current**
   chapter only (§3).
2. **Contents always opens the original book’s contents** — even while a
   floating notebook is open/focused, Contents returns focus to the book
   and shows its outline; it never shows a notebook page list (§4).
3. The notebook pane header menu (⋯) gains **Paste pages…** and **Pages…**;
   Pages… opens a **page-selection box** for the notebook with Select /
   Delete / Paste, and pages can be **reordered by dragging** (§5).
4. Notebook placement (dock right / dock below / floating) leaves the ⋯
   text menu and becomes **one compact placement icon button** in the
   notebook header: tap cycles, long-press picks (§5.3).

---

## 1. Pages Select / Select-range today (verified in source)

`ReaderActivity.showPages()` (`ReaderActivity.kt:4249`), header row
(`:4261-4294`): one crowded row —

`[Select|Done] [from box] [to box] [Select range] …space… [n selected]`

- The two number boxes (56dp, defaults *current page* and *current+3*) have
  **no labels** — which is “from” is guesswork.
- **Select and Select range overlap**: both are ways into the same
  selection state (`pagesSelecting` + `pageSelection`) — one toggles the
  mode, the other sets a range *and* flips the mode (`:4290`). Three
  controls (Select, Select range, Select chapter) do one job.
- Two buttons compete on one row; “Select range” is tappable in Browse mode
  (it silently flips `pagesSelecting = true`, `:4290`).
- The count sits detached at the far right; there is **no Clear** — leaving
  Select mode is the only way to drop a selection.
- Selection actions (`Extract… / Copy / Notebook… / Paste…`, `:4408-4420`)
  are correct and unchanged by this plan.

## 2. Floating notebook + Contents today (verified)

- Notebook pane header (`buildNotebookPane` `:5226-5254`): switcher chip ·
  spacer · hide (docked only) · ✕ · ⋯ (`notebookMenu`, `:6025`). No Contents
  button of its own.
- Book-bar Contents (`runItem("contents")` `:1680` → `togglePanel` `:3926`
  → `showOutline(cur)` `:3967`) always targets `cur`. With a floating
  notebook merely *open* (book focused), Contents shows the **book’s**
  outline in the side panel — over/alongside the floating notebook.
  With the notebook *focused*, `cur` is the notebook, whose outline is
  empty (notebooks are blank PDFs; grafted pages bring no outline), so
  Contents just says “This PDF has no contents list.”
- Notebook ⋯ menu today (`:6028-6037`): Rename notebook… · Delete
  notebook… · Delete this page · Share PDF · Open in main tab · Dock
  right (≥480dp widths only) · Dock below · Float over book · Notebook
  settings. **No Paste pages, no Pages entry.**
- Paste of copied pages exists only in the Pages panel
  (`Paste…` when `pageClipboard != null`, `:4415`) and
  `pastePagesToNotebook()` already handles the open-pane shut/reopen
  dance (`:4711`).

## 3. Pages header redesign — one merged selection toolbar (A in the demo)

Feedback: *Select* and *Select range* overlap (same state, two controls),
and *Select chapter* means **select the current chapter**. So the three
controls collapse into **one toolbar with one apply path**:

**Row 1 — mode + count.** Segmented `[Browse | Select]` (44dp, accent
fill on the active segment) replaces Select/Done. A count pill
(`n selected`, accent-soft) sits right of the segment, hidden at 0.
Browse = tap jumps (today); Select = taps tick pages.

**Row 2 — range strip (Select mode only).** One grouped field:
`From [box] → To [box] [✓] [Clear]`, 10sp muted captions over the boxes.
The old “Select range” button becomes a small **✓ apply** (same handler;
also fires on keyboard Go in either box). Hidden in Browse mode.
**Clear** empties `pageSelection` without leaving Select mode.

**Current-chapter preset.** A chip under the strip (Select mode; tapping
it in Browse enters Select first):
`◎ Select current chapter · &lt;title&gt; · pp. X–Y` — from
`chapterRangeOf` (`:4463`), i.e. the chapter of the *current* page only.
Tapping it just fills From/To and applies — it is a preset of the same
range apply, not a picker. (Contrast **Extract chapter…**, which opens
the contents picker to choose *any* chapter, §5/previous change.) The
existing chapter box keeps its title line + Extract…/Notebook… buttons;
only its “Select chapter” button moves into the toolbar as this preset.

Defaults stay: From = current page, To = current+4 (clamped), swapped
if reversed (`:4284-4291` logic kept, now inside the shared
`applyRange(a, b)`). No steppers — labelled boxes + keyboard at phone
width (demo at 360dp). Selection actions row unchanged.

Touchpoints: `showPages` head block + chapter box (`:4261-4325`);
`pagesSelecting`/`pageSelection`/`pagesHeadRefresh` unchanged; the
Contents long-press handoff (previous change) lands in this same
toolbar already in Select mode.

## 4. Contents click — always the original book (B in the demo)

Rule (corrected per feedback — the notebook-contents idea is dropped):
**Contents always opens the original book’s contents.**

1. Notebook open but **book focused** (the usual floating case): nothing
   changes — Contents already shows the book outline (`:1680` → `:3967`).
2. Notebook **focused** (`notesActive`, `cur === noteDoc`): Contents
   first returns focus to the book — `focusPane(false)` (`:5456`, which
   restores `cur`/`pages` to the book side and leaves the floating
   notebook open) — then opens `P_CONTENTS`. The panel therefore shows
   the original book’s outline, never an empty notebook outline.
3. Notebook-as-tab current (`notebookTabId` doc, no book focused):
   Contents opens the original book (`originalBookForNotebook`, cf.
   `openOriginalForNotebookTab` `:5577`) and its contents panel.
4. Tapping a chapter jumps in the **book** (`jumpTo`, `:3976`) exactly as
   today; long-press handoff to Pages (§3 of the previous change) is
   likewise book-scoped.

Implementation: `runItem("contents")` (`:1680`) gains the focus check —
if `notesActive`, `focusPane(false)` before `togglePanel(P_CONTENTS)`;
notebook-tab edge via `openOriginalForNotebookTab` first. No new
contents UI; `showOutline` unchanged (it already renders `cur`, which
is the book again after the focus swap).

## 5. Notebook header menu additions + placement icon (C in the demo)

### 5.1 New ⋯ items (after Share PDF, `:6031`)

| Item | Behaviour | Notes |
|---|---|---|
| **Paste pages…** | `showPageTargetPopup("paste", clip.uri, clip.pages)` | Shown always; disabled (“nothing copied”) when `pageClipboard == null`. Reuses the existing shut/reopen-safe `pastePagesToNotebook` path. |
| **Pages…** | `focusPane(true)` + `openPanel(P_PAGES)` (in Select mode) | Opens the notebook’s **page-selection box**: Select / Delete / Paste + drag-to-reorder (§5.2). |

### 5.2 The notebook page-selection box: Select / Delete / Paste + drag-reorder

`Pages…` opens the Pages panel **scoped to the notebook and already in
Select mode** (`focusPane(true)`, `pagesSelecting = true`). Extract
(existing copy-out) still works on any doc; **Delete, Paste-position and
reorder are new** and scoped *only* to notebooks (books stay read-only
by design — the Pages editor’s copy-out invariant):

- **Select** — the §3 segmented control; tick pages (range strip
  included), count pill shows the selection.
- **Delete…** (warn-styled, in the action row beside Extract/Copy):
  confirm dialog (“Remove n pages from &lt;notebook&gt;? The book it
  belongs to is not changed.”) → save + shut the notebook engine (pane
  or tab, the `pastePagesToNotebook` pattern `:4711`) → rebuild the
  notebook file without the selected pages → reopen, clear selection.
  Guard: deleting **all** pages is refused (“A notebook keeps at least
  one page”, toast).
- **Paste…** — pastes the clipboard pages into the notebook: appended
  at the end (existing `pastePagesToNotebook`), or inserted **after
  the last selected page** when a selection exists (rebuild with the
  clipboard pages grafted at that position).
- **Drag to reorder** — long-press-drag (or drag in Select mode) a
  thumbnail; the grid live-gaps and the tiles renumber. On drop the
  notebook file is rebuilt in the new order (same shut/rebuild/reopen
  flow; toast “Pages reordered”). Dragging never touches selection
  ticks — a selected page can be dragged too.

One rebuild primitive serves all three mutations: **rewrite the
notebook file from an ordered page list** — new
`PageOps.rebuildNotebook(ctx, notebookFile, srcUri, orderedPages)`
built on `extractToFile`’s publish-atomically pattern (`PageOps.kt:99`):
Delete = list minus selection, Paste-insert = list with clipboard
pages spliced in, Reorder = permuted list. After any rewrite the
notebook reopens at `min(oldPage, newCount-1)`; `noteCounts`/thumbs for
shifted pages are invalidated (`thumbRevision++`, cf. `edited`).

Existing “Delete this page” (`:6030`, `:6201`) stays as the quick
single-page path in the ⋯ menu.

### 5.3 Placement as one compact icon

Replace the three text items (`:6034-6036`) with a single 44dp icon
button in `noteHead`, left of ✕:

- Glyph = current placement: **float** (small window over page),
  **right** (page docked right), **below** (strip at bottom) — three new
  24dp vectors `ic_place_float / ic_place_right / ic_place_below`.
- **Tap cycles** Float → Right → Below → Float (Right skipped under
  480dp width, the current rule `:6033`). `contentDescription` spells
  out state + next action; the existing placement toast (`:6016`) fires.
- **Long-press** opens a 3-row picker (icon + label + ✓) for direct
  choice — same actions as today’s menu items, readable at a glance.
- Settings › Notebooks keeps its text segment (`SettingsActivity:193-195`)
  — settings tolerate words; the header should not. (D4.)

Touchpoints: `buildNotebookPane` header (`:5251-5254`), `notebookMenu`
(remove `:6034-6036` + handlers `17/18/19`), `applyNotebookPlacement`
unchanged, new drawables, `updateNotebookBar` to refresh the glyph.

## 6. Implementation order (when approved)

1. Merged selection toolbar (§3) — `showPages` head + chapter box;
   manual check: Browse tap-jump, Select tick, ✓ range apply,
   current-chapter preset, Clear.
2. Notebook menu Paste/Pages (§5.1) + placement icon (§5.3) — header +
   `notebookMenu`; check menu, cycle order, phone-width skip.
3. Contents-always-original (§4) — `runItem("contents")` focus check;
   verify with floating notebook focused and with notebook-as-tab.
4. Notebook page-selection box (§5.2) — `PageOps.rebuildNotebook`,
   Select/Delete/Paste actions in notebook scope, GridView drag-reorder
   in `showPages`; update validation (`test_pages_editor_copy_out_only`:
   allow delete/reorder *only* on the notebook-scoped path; books still
   assert no `deletePage(`).
5. Device pass: floating + docked-below + dock-right notebooks; paste
   into open floating notebook; delete pages then reopen; pen stroke
   still fine (regression from `11506d7`).

## 7. Decisions needed

- **D1 — Contents scope:** *decided* — always the original book (§4);
  no notebook contents list.
- **D2 — Delete guard:** refuse deleting all pages (proposed), or allow
  down to a fresh blank page?
- **D6 — Drag-reorder apply timing:** rebuild on drop (proposed —
  one write per drag) vs explicit Apply button after arranging?
  Related: Paste inserts after last selected page (proposed) vs always
  at the end?
- **D3 — Placement picker:** long-press menu (proposed) vs tap cycles
  only with the cycle order Float→Below→Right?
- **D4 — Settings segment stays text** (proposed) or also icon-only?
- **D5 — Copy-out invariant:** exempt notebook-scoped Pages from
  “never writes” (proposed, books unaffected) — confirm.

**Assumptions stated:** one-line summaries §3–§5 as written (Contents
corrected per feedback: original book, §4); “page view option in menu”
= the notebook’s page-selection box (Select / Delete / Paste +
drag-reorder, §5.2); placement compaction applies to the notebook
header/menu (not Settings).
