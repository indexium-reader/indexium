# Settings — minimalist plan (interactive demo: `settings-minimalist-demo.html`)

> Status: **implemented 2026-12-21** in `indexium-work` on branch
> `fix/stability-diagnostics` (commit `916e327`, pushed). Includes the About
> slimming (§3.2b, byline rearranged), D7 (copied text always plain lines) and
> D8 (paper Plain/Lined only). `margin-opencode-v2-publish-ready` and
> `margin.prebuild-main` lag it and would be synced after. No Android SDK or
> Python on this machine: validation assertions for the changed tests were
> replicated in Node (pass); compilation verified via the branch's GitHub
> Actions Debug Build for `916e327` (see run 50845230844).
>
> **One line:** one screen, five rows. Everything on today's single long scroll
> moves behind a row — or into the place it is actually used — so Settings
> opens as a short menu (theme + 5 rows + 1 footnote), and each subpage keeps
> today's controls, `Store` keys and defaults, minus the long explanatory
> paragraphs. Nothing is deleted outright except text.

This supersedes the *grouping* half of `SETTINGS_REDESIGN_PLAN.md` (its
de-duplication, one-card and Tools-saves fixes are already in the tree). That
plan's rule was "same controls, reorganised" — which is exactly why the screen
is still crowded: it kept all 32 controls on one scroll.

---

## 1. Audit — why it feels crowded today (verified in `SettingsActivity.kt`)

| Measure | Today |
|---|---|
| Sections (`header(...)` calls) | **10** — Appearance, Annotation tools, Reading, Notebooks, Tools, Library/storage/performance, Library display, Diagnostics, Developer, About |
| Interactive controls on the one scroll | **32** — 10 switches, 10 segmented controls, 12 tappable rows |
| Explanatory paragraphs | **~13**, several 25–32 words (theme hint `:195`, copied-text hint `:102`, subjects hint `:255`, auto-save hint `:260`) |
| Non-interactive space | 1 whole card (Annotation-tools tip, `:117-130`) + a 56 dp centred icon/identity block in About (`:354-372`) |

Per section:

| Section (builder) | Controls | Dead weight |
|---|---|---|
| Appearance `:184-198` | theme segment | 3-line hint explaining what theme is *not* |
| Annotation tools `:117-130` | **none** | a full accent card that only says "colours live in the reader" |
| Reading `:214-231` | 6 (4 segments + 2 switches: slider, dock, layout, colour, hide-bars, screen-on) | 2-line layout label with a parenthetical essay |
| Notebooks `:85-112` | 7 (placement, auto-hide, direct typing, copied style, paper, first-notebook, folder) | 3 hint paragraphs; the copied-text one is ~30 words. **User cuts (2026-12-21):** copied-style segment goes (copies always Plain lines — already the default, `notebookPlainCopies=true` `Store.kt:639`) and paper drops Dotted/Squared, leaving Plain/Lined |
| Tools `:233-246` | 3 (Customize, floating capture, reset position) | counts paragraph; "Reset capture position" is meaningless while floating capture is off |
| Library, storage & perf `:248-263` | 4 (auto-scan, subjects, batch, auto-save) | 2 long hints; both switches duplicate in-context controls (Library ↻, Subjects "Turn on") |
| Library display `:266-276` | 2 | a whole header + card mirroring toggles that already live in Library's toolbar (kept intentionally in the last plan — it reads as duplication now) |
| Diagnostics `:279-299` | 3 rows (view/copy/clear log) | **not a setting at all** — support tooling given equal rank |
| Developer `:332-345` | 4 rows + 2 text lines | **not a setting** — project links |
| About `:348-378` | 2 rows (licence, feedback) | **not a setting** — identity block + legal sentence |

**The bottom cluster is the worst of it.** Diagnostics + Developer + About
(`:279-378`) stack up as 3 headers, **9 tappable rows**, 4 prose paragraphs
(diagnostics intro, byline essay, tagline, legal sentence) and a centred
56 dp icon/name/version/tagline block — roughly 40 % of the whole screen, for
zero settings. Worse, 2 of the 9 rows are pure duplicates: the log dialog
already has **Copy** and **Clear** buttons (`showDiagnosticLog()`, `:301-317`),
so Settings' separate Copy/Clear rows repeat them. §3.2b slims this cluster
to an identity line + the byline sentence + 4 rows.

## 2. What's wrong

| # | Problem |
|---|---|
| P1 | **No hierarchy.** Theme (changed often), preview batch size (changed never), crash-log clearing and the licence all sit at the same level, one after another. |
| P2 | **Three of ten sections aren't settings** (Diagnostics, Developer, About) but take ~40 % of the scroll. |
| P3 | **Prose instead of labels.** Hints carry the explanation the labels should carry; two labels are full sentences with parentheticals. |
| P4 | **Duplicates at top level.** Library display mirrors Library's A−/A+ and Tiles/List; "Reset capture position" shows even when capture is off. |
| P5 | **Entry-point hack taxes the layout.** Opening from a notebook needs scroll-restore + smooth-scroll + background flash (`scrollToNotebooks()` `:201-212`, `restoreScrollY` `:37-43,176-179`) purely because Notebooks is buried mid-scroll. |

Non-problems (keep): one `build()` with one fixed order; every control saves
immediately; `Sheets.segment/switchRow/row` APIs; the Tools dialog; colours on
the reader strip (decided, `ANNOTATION_COLORS_PLAN.md` §0).

## 3. Proposal

### 3.1 Home — the whole top level (fits one screen; no headers, no cards-per-section)

```
‹  Settings

   Theme        [ Light | Dark | System ]        ← inline, as today

   Reading      Scroll · Day                    ›
   Notebooks    Floating · Lined                ›
   Tools        5 / 6 tools                     ›
   Library      Auto-save on                    ›
   About        v1.0.1                          ›

   Annotation colours are set on the reader's tool strip.
```

- **1 segment + 5 rows + 1 muted footnote.** First screen shows everything;
  on a phone it still fits without scrolling (theme row + 5×~52 dp rows).
- Rows are a new *private* `navRow()` helper inside `SettingsActivity`
  (label + muted summary + `›`) — `Sheets.row` has no summary/chevron slot and
  the reader uses it, so `Sheets.kt` stays untouched.
- Summaries are read fresh every time Home is (re)built, from the same getters
  the subpages use — e.g. Reading = `["Scroll","Single page","Two pages"][Store.defaultLayout]` + `["Day","Sepia","Night","Black"][Store.defaultColour]`; Notebooks = placement name + `Notebooks.PAPERS[Store.paper]`; Tools = `"${Store.mainBar(c).size} / 6 tools"`.
- Theme stays inline on Home (✦ D2): it is the most-changed setting and the
  only one that recreates the screen, so it should not hide behind a row.

### 3.2 Subpages — today's builders, minus headers and prose

One Activity, no navigation library: `showHome()` / `showSection(id)` swap the
`body` children and the top-bar title (`Settings` → `Reading` …). Back from a
subpage returns Home; back on Home finishes. Each subpage is the section's
existing card body, verbatim controls and setters, with three changes only:

1. **No `header(...)`** — the top-bar title is the header.
2. **Text diet** — every hint ≤ 1 short line or gone; labels shortened:

   | Today | Minimalist |
   |---|---|
   | "Layout for PDFs opened for the first time (the layout button at the top changes the open PDF: layout, page colour)" | "Default layout" |
   | "Horizontal (bottom)" / "Vertical (right edge)" | "Horizontal" / "Vertical" |
   | "Find new PDFs when Indexium opens (Library → ↻ does it any time)" | "Scan for new PDFs on open" |
   | "Hide floating Notebook when touching main PDF" + 15-word hint | "Tap page hides floating notebook" (hint deleted) |
   | Copied-text segment + hint (~30 words) | **Segment deleted** — copies are always Plain lines (✦ D7); no setting remains |
   | Theme hint (3 lines) | deleted — Light/Dark/System needs none |
   | Subjects hint (2 lines) | "Off: Subjects stays empty." |
   | Auto-save hint (~32 words) | "Off: saved on tab switch or close." |
   | Tools counts paragraph | deleted — it's the Home row summary now |

3. **Merges** (headers deleted, controls kept):

   | Subpage | Contains |
   |---|---|
   | Reading | slider, tool dock, default layout, default page colour, hide-bars, screen-on (unchanged 6, shorter labels) |
   | Notebooks | placement, auto-hide, direct typing, paper (**Plain/Lined only**, ✦ D8), first-notebook suggestion, synced folder (6 controls; copied-text style removed — always Plain lines; folder status line kept — it's state, not prose) |
   | Tools | Customize Tools · Floating capture switch · **Reset capture position, shown only while floating capture is on** |
   | Library | auto-scan, subjects, preview batch, auto-save **+ the 2 Library-display switches** (header gone; the Library toolbar toggles stay and stay in sync — same keys) |
   | About | **identity line + byline sentence + 4 rows** — see §3.2b (revised 2026-12-21; an earlier draft of this plan merged Developer+Diagnostics into About, which over-populated it) |

Annotation tools becomes the single muted footnote on Home (§3.1) — the accent
tip card and `annotationToolsSection()` go.

### 3.2b About — slimmed to identity + byline + 4 rows

```
‹  About

[icon]  Indexium
        Version 1.0.1 (12) · by Faisol Kabir
An independent, free & open-source project (AGPL-3.0), built
by a user, enthusiast and educator — for readers, students
and teachers everywhere.
──────────────────────────────
Feedback                       ›
Licence (GNU AGPL 3.0)         ›
Source code                    ›
Diagnostics                    ›
```

- **Identity + byline (rearranged, user-requested 2026-12-21):** one left-aligned row (40 dp icon, name, `Version <v> (<code>) · by Faisol Kabir`), then the byline, **rearranged** — what it is → who built it → who it's for — as a muted line directly underneath, About's only paragraph, worded: *“An independent, free & open-source project (AGPL-3.0), built by a user, enthusiast and educator — for readers, students and teachers everywhere.”* It replaces Developer section's old title+essay stack (`:337-338`): the "Indexium Reader project by Faisol Kabir" title line goes (the name is already in the identity line). The centred 56 dp block and tagline sentence go.
- **4 rows only.** `Diagnostics` opens the existing log dialog — its Copy/Clear buttons already do what the two deleted Settings rows did (verified `:301-317`); the clear-confirm dialog is unchanged.
- **Displaced, not lost:**

  | Was in the cluster | Goes to |
  |---|---|
  | Copy version & device info row (`:342`) | Neutral button “Copy version info” in the Feedback dialog — the exact place it's used (paste into the form) |
  | Copy / Clear log rows (`:287-296`) | Already buttons inside the log dialog; Settings rows deleted |
  | Website, Releases rows (`:340-341`) | Removed from Settings (✦ D6) — reachable from the Feedback page and the source repo; only **Source code** stays in-app (the AGPL offer) |
  | Legal sentence at card bottom (`:375`) | Deleted from the screen — the Licence dialog already carries it verbatim plus the MuPDF notice (`:397-404`); one fact, one place |
  | Diagnostics intro, tagline (`:284,368`) | Deleted — prose about the app, not settings; the website already says these things |
  | Byline sentence (`:338`) | **Rearranged** (what → builder → audience, §3.2b), moved under the About identity line (replaces the Developer title+essay stack, `:337-338`) |

This supersedes the layout half of `ABOUT_AND_DEVELOPER_PLAN.md` §3.2–3.3
(expanded Developer identity + separate Diagnostics section). Its §3.5
no-repeats rule is *kept* — it's what justifies deleting the duplicate
legal sentence and log rows.

### 3.3 Entry points

- Library gear / Reader › More › Settings → Home (unchanged callers).
- Notebook menu "Notebook settings" (`notebook_section=true`) → **opens the
  Notebooks subpage directly**. Caller unchanged; deletes
  `scrollToNotebooks()`, the flash, `notebookCardView/notebookSectionView/
  notebookScrolled`, and — since Home now fits one screen and subpages are
  short — the `restoreScrollY`/`onSaveInstanceState` plumbing (theme recreate
  lands on Home; acceptable, it's the screen you changed it from).

### 3.4 Rules (so it stays minimalist)

1. Home never exceeds ~7 rows; a new setting defaults to the subpage it
   belongs to, never to Home (theme is the one grandfathered exception).
2. One level deep only — no sub-subpages (Tools dialog is a dialog, not a page).
3. Hints: ≤ 1 line, and only when the consequence isn't obvious from the label.
4. No new `Store` keys, no default changes, no `Sheets` API changes.
5. Anything changed **in context** (Library toolbar, Subjects tab, reader
   strip) does not get a Settings duplicate unless it's undiscoverable there.

## 4. Function-preservation matrix

| Today | Minimalist location | Store call |
|---|---|---|
| Theme segment `:190-194` | Home, inline (unchanged) | `setThemeMode` + recreate |
| Annotation tip card `:121-128` | Home footnote, one muted line | — (colours still on reader strip) |
| Reading 6 controls `:219-228` | Reading subpage | same setters |
| Notebooks controls `:88-109` (placement, auto-hide, direct typing, first-notebook, folder) | Notebooks subpage | same setters; folder picker flow unchanged |
| Copied-text style segment `:100-102` | **Removed** (✦ D7) — copies always Plain lines; existing copies in notebooks unaffected | `notebookPlainCopies` key left stored but ignored; plain/cards branches in `ReaderActivity` collapse to plain |
| Paper options `:103-104` (`Notebooks.PAPERS`, `Notebooks.kt:25`) | Notebooks subpage, **Plain/Lined only** (✦ D8) | `Store.paper` coerced to 0..1 on read; existing notebook PDFs keep their drawn paper (baked in at creation, `Notebooks.paper()`) |
| Customize Tools row `:239` | Tools subpage (`onSaved` → `showHome()`) | Tools dialog unchanged |
| Floating capture `:241` · Reset position `:243` | Tools subpage; reset row only when on | `setFloatingCapture` · `setCaptureBtnPosition` (unchanged) |
| Auto-scan, subjects, batch, auto-save `:253-259` | Library subpage | same setters |
| Large folder text, list/tiles `:271-272` | Library subpage (toolbar toggles in Library stay) | `setLargeFolderText` · `setLibraryList` |
| Diagnostics view/copy/clear `:285-296` | About subpage, **1 row** (“Diagnostics” → existing log dialog; its Copy/Clear buttons replace the 2 duplicate rows) | `AppDiagnostics.*` unchanged |
| Source code `:339` | About subpage row | `openBrowser(SOURCE_URL)` unchanged |
| Website `:340` · Releases `:341` | **Removed from Settings** (✦ D6) — via Feedback page / source repo | — |
| Copy version & device info `:342` | Neutral button in Feedback dialog | `copyDiagnostics()` unchanged |
| Licence `:373` · Feedback `:374` | About subpage rows | `showLicence`/`promptFeedbackBrowser` unchanged (dialogs keep the legal text verbatim) |
| Byline sentence `:338` | About subpage, muted line under identity, **rearranged wording** (§3.2b) | — |
| Tagline `:368`, legal sentence `:375`, diagnostics intro `:284` | Deleted from screen (prose/duplicates, §3.2b) | — |
| 3 entry points; back = `finish()` | unchanged; back on subpage = Home | `notebook_section` now opens Notebooks directly |

Out of scope: reader tool-strip settings, per-book Layout sheet, the Tools
dialog internals, colour editing, theming/scroll aesthetics.

## 5. Implementation (when approved) — `SettingsActivity.kt` + validation only

| Step | Change |
|---|---|
| 1. Shell | Add `showHome()` + `showSection(id)`, `var section: String?` state, top-bar title `TextView` kept as a field; back icon and `onBackPressed()` branch on `section`; `build()` becomes `showHome()` (keep the name `build()` as the Home builder to minimise churn in callbacks). |
| 2. Home | Theme card (label “Theme”, segment, no hint) + one card with 5 `navRow()`s + summaries per §3.1 + footnote line. Delete `annotationToolsSection()`, `scrollToNotebooks()` and scroll-restore fields. |
| 3. Subpages | Strip `header(...)` from `readingSection/toolsSection/librarySection/aboutSection`; delete `diagnosticsSection/developerSection/libraryDisplaySection` bodies; fold the 2 Library-display switches into Library; rebuild `aboutSection()` to §3.2b (identity row + rearranged byline sentence under it + Feedback/Licence/Source code/Diagnostics rows; Diagnostics → existing `showDiagnosticLog()`); add neutral “Copy version info” button (`copyDiagnostics()`) to `promptFeedbackBrowser()`; apply the §3.2 label/hint diet; conditional reset-capture row in Tools. In `notebookCard()`: delete the copied-text segment+hint (`:100-102`, ✦ D7) and trim paper to Plain/Lined (✦ D8). Collateral: `Notebooks.PAPERS` → `listOf("Plain","Lined")` (`Notebooks.kt:25` — its only consumer is this segment); `Store.paper()` coerces read value to 0..1 (`Store.kt:766`); `ReaderActivity` copied-text plain/cards branches (`:6246,6355,6370,6497,6527`) collapse to the plain path. `Notebooks.paper()` kinds 2/3 become unreachable (existing PDFs already have paper drawn in — untouched). |
| 4. Validation | Update the tests that pin the old structure: `test_settings_single_build_and_tools_save` (order/`smoothScrollTo`/`notebookScrolled`/`header("READING")` assertions), `test_annotation_colours_live_on_the_tool_strip` (`annotationToolsSection` count → footnote assertion), the Developer-order test (`header("DEVELOPER")`/build order), the diagnostics test (`DIAGNOSTICS` header). Add `test_settings_minimalist_home`: Home has the 5 `navRow` destinations + theme; every §4 Store setter still present exactly once in Settings; no `header(` calls on subpages. |

Migration: none — same keys/defaults, except stored `paper` 2/3 reads as
Lined (0..1) and a stored `notebookPlainCopies=false` is ignored (always
plain). `Sheets.kt`, `LibraryActivity.kt`, `Tools.kt`: **no change**;
`Store.kt` one-line coerce in `paper()`; `Notebooks.kt` one-line `PAPERS` trim.

## 6. Acceptance checklist

- [ ] Opening Settings from all 3 entry points: from Library/Reader → Home (theme + 5 rows + footnote, fits one screen, no scroll on phone or tablet); from a notebook → Notebooks subpage directly.
- [ ] Back from any subpage → Home; back on Home exits. Top-bar title matches the subpage.
- [ ] Home summaries track changes (change layout/paper/tools count, return Home, summary updated).
- [ ] Every §4 control present once, same setter, same default; Tools dialog still saves; folder picker + sync toasts unchanged.
- [ ] Reset-capture row absent while floating capture is off, present when on.
- [ ] Library toggles (A−/A+, Tiles/List) and the Library-subpage switches stay in sync.
- [ ] No hint paragraph over one line; no label over ~5 words except retained-long ones listed in §3.2.
- [ ] About page = identity line + byline sentence (rearranged wording in §3.2b, under identity) + 4 rows (Feedback, Licence, Source code, Diagnostics), no other paragraphs; Feedback dialog's neutral button copies version/device info; log dialog still offers Copy + Clear.
- [ ] Notebooks subpage has no copied-text control; a copied passage lands as plain lines even if Cards was previously selected; paper segment offers only Plain/Lined, a previously-stored Dotted/Squared default reads as Lined, and existing dotted/squared notebooks open unchanged.
- [ ] `check_stability_source.py` green incl. the new test; no `Store` key/default changed (diff-verifiable).

## 7. Decisions

| # | Decision | Default | Alternative |
|---|---|---|---|
| D1 | Home rows carry live summaries (layout·colour, placement·paper, tool count…) | **Yes** | Label only, plainer |
| D2 | Theme inline on Home vs inside Reading | **Inline on Home** | Its own tiny "Appearance" subpage (back to a header) |
| D3 | Diagnostics: one row in About (opens log dialog with Copy/Clear inside) vs its own Home row / 3 rows in About | **One row in About** | 6th Home row "Diagnostics" |
| D6 | Website + Releases rows: remove from Settings (Source code row stays for AGPL) | **Remove** | Keep all 3 project links in About (About grows back to 6 rows) |
| D4 | Annotation footnote line on Home vs nothing at all | **One muted line** | Delete entirely — colours discoverable on the strip |
| D5 | Reset-capture row conditional on floating-capture being on | **Conditional** | Always shown (today) |
| D7 | Copied text into notebook: remove Plain/Cards choice, always Plain lines | **Always plain** (user, 2026-12-21) | Keep segment |
| D8 | Paper for new pages: Plain/Lined only, delete Dotted + Squared options | **Plain/Lined** (user, 2026-12-21) | Keep 4 options |
