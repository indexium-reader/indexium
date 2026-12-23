# Settings — balance plan (minimalist went too far)

> Status: **implemented 2026-12-22** in `indexium-work` on
> `fix/stability-diagnostics` (icon-led two-line Home rows, restored
> labels/hints, Tools counts line, fuller About with Website/Releases/
> Copy-version rows). Identity stays at the larger 48dp/21sp from the
> font-size request (`faea9db`) rather than the planned 20sp.
>
> **One line:** keep the hub-and-spoke navigation (it fixed the crowding), but
> restore the *information* minimalism stripped — icon-led two-line Home rows,
> labels that say when they apply, the one-line hints that prevented
> misreading, a Tools overview line, and a fuller About. No new `Store` keys,
> no return to the 32-control single scroll, and the user's own cuts stand
> (copied text always plain lines, paper Plain/Lined only).

## 1. Diagnosis — what became too bare

| # | Screen | Symptom in the implemented minimalist version |
|---|---|---|
| B1 | Home | Text-only rows (no icons), summary crammed right-aligned in muted 13sp beside the label. Theme card + one nav card + footnote fill ~⅓ of a tablet screen; the rest is empty ground. Reads unfinished, scans poorly. |
| B2 | Reading | Shortened labels lost their meaning: "Default layout" / "Default page colour" don't say *when* they apply (first open only); "Horizontal/Vertical" dropped *which edge*; "Tool dock" is a noun fragment. |
| B3 | Notebooks | "Tap page hides floating notebook" lost the hint explaining docked notebooks always show a ⌄ button — the switch now reads wrong for docked users. |
| B4 | Tools | Counts line deleted; Home summary shows only the bottom-bar count. The subpage has no overview of the three surfaces it edits. |
| B5 | Library | The 2 display switches sit orphaned after a divider with no label — unrecognisable as "Library display". Preview-batch segment has no hint at all. |
| B6 | About | Bare to the point of loss: Website/Releases rows gone, "Copy version & device info" demoted to a hidden dialog button, and Licence + Diagnostics both use `ic_doc` (duplicate icon). 4 rows + byline where the project-links discoverability work (`ABOUT_AND_DEVELOPER_PLAN.md`) had put 7. |

What minimalism got right (keep): hub-and-spoke navigation, back-to-Home,
notebook entry landing directly on Notebooks, theme inline on Home, one card
per subpage, live Home summaries, About's single Diagnostics row (Copy/Clear
already live in its dialog), D7/D8 notebook cuts.

## 2. Principle

Restore **information and visual anchors**, not structure. Every restored
element must either disambiguate a control or surface a current value.
Navigation, section ownership, setters and defaults are untouched.

## 3. Changes

### 3.1 Home — icon-led two-line rows

`navRow(label, summary, icon, run)`: leading 24dp icon, then a vertical
pair — label (16sp) over summary (12.5sp muted) — chevron at end.
`minHeight` 56dp. Icons (all exist in `res/drawable`):

| Row | Icon | Summary (live, as today + Library's second fact) |
|---|---|---|
| Reading | `ic_outline` | `Scroll · Day` |
| Notebooks | `ic_notebook` | `Floating · Lined` |
| Tools | `ic_settings` | `5 / 6 tools` |
| Library | `ic_library` | `Auto-save on · Scan off` (auto-save + auto-scan states) |
| About | `ic_launcher` | `v1.0.1` |

Theme card unchanged except label/hint in §3.2. Footnote unchanged.

```
‹  Settings
   App theme        [ Light | Dark | System ]
   System follows your device light/dark setting.

   [▦] Reading
       Scroll · Day                                   ›
   [▤] Notebooks
       Floating · Lined                               ›
   [⚙] Tools
       5 / 6 tools                                    ›
   [▣] Library
       Auto-save on · Scan off                        ›
   [I] About
       v1.0.1                                         ›

   Annotation colours are set on the reader's tool strip.
```

### 3.2 Labels & one-line hints restored (selectively)

| Today (minimalist) | Balanced | Why |
|---|---|---|
| "Theme" (no hint) | "App theme" + hint *"System follows your device light/dark setting."* | The 3-line original explained a negative; one line suffices |
| Segment "Horizontal / Vertical" | "Horizontal (bottom) / Vertical (right edge)" | Which edge is the actual choice |
| "Tool dock" | "Tool dock position" | Fragment → label |
| "Default layout" | "Layout for new PDFs" | Says *when* it applies (first open; per-book Layout sheet still wins) |
| "Default page colour" | "Page colour for new PDFs" | Same |
| "Tap page hides floating notebook" (no hint) | "Hide floating Notebook when touching main PDF" + hint *"A docked notebook always shows its ⌄ hide button."* | Prevents the docked-user misreading |
| Preview batch (no hint) | + hint *"Pages prepared when a PDF first opens."* | The number alone means nothing |
| Tools (no overview) | Muted line at card top: *"Bottom bar: n/6 · Long-press text: n/7 · Empty space: n/8"* (live counts, display-only) | Restores the deleted overview inside the subpage that edits them |
| Display switches (orphaned) | Muted sub-label *"Library display"* above them, divider kept | Names the group; toolbar toggles in Library stay in sync |

Not restored: auto-save hint stays the short *"Off: saved on tab switch or
close."*; subjects hint stays *"Off: Subjects stays empty."*; folder status
line unchanged.

### 3.3 About — fuller, still slim (identity + byline + 7 rows)

- Identity row grows slightly: 48dp icon, name 20sp serif, version/byline
  line as today. Byline sentence unchanged (rearranged wording, §3.2b of the
  minimalist plan).
- Rows, with their pre-minimalist icons: **Feedback** (`ic_n_comment`),
  **Licence (GNU AGPL 3.0)** (`ic_doc`), **Source code** (`ic_link`),
  **Website** (`ic_open`, `WEBSITE_URL` restored), **Releases** (`ic_doc` as
  before — three rows below Licence, so the repeat doesn't read adjacent),
  **Copy version & device info** (`ic_copy`, visible row again; the neutral
  dialog button is removed to avoid duplication), **Diagnostics** (`ic_view`
  — new, replaces the duplicate `ic_doc`; opens the log dialog as today).
- Diagnostics stays **one** row (its dialog already carries Copy/Clear);
  tagline and the card-bottom legal sentence stay deleted (the Licence
  dialog carries the legal text — no repeats).

Middle ground vs both extremes: old cluster was 9 rows + 4 prose blocks +
centred identity across 3 sections; minimalist About is 4 rows; balanced is
7 rows + byline in one subpage, no prose paragraphs.

### 3.4 Explicitly not restored

Single-scroll layout · section headers · copied-text Plain/Cards segment (D7)
· Dotted/Squared paper (D8) · separate Copy/Clear log rows · tagline · legal
sentence on the card · scroll/flash notebook-entry plumbing.

## 4. Preservation matrix

| Element | Balanced location | Notes |
|---|---|---|
| Home rows | icon + two-line label/summary | same destinations, same live getters (+ auto-scan in Library summary) |
| Theme | Home card, "App theme" + 1-line hint | same segment/setter/recreate |
| Reading labels | restored wording (§3.2) | same setters/defaults |
| Notebooks auto-hide | restored label + docked hint | same setter |
| Tools overview | muted counts line in Tools subpage | display-only, same getters as old summary |
| Library display switches | under "Library display" sub-label in Library subpage | same keys; Library toolbar toggles untouched |
| Website / Releases | About rows again (`WEBSITE_URL`/`RELEASES_URL` constants restored) | `openBrowser` unchanged |
| Copy version & device info | visible About row (`ic_copy`); Feedback dialog neutral button removed | `copyDiagnostics()` unchanged |
| Diagnostics | 1 row (`ic_view`) → existing log dialog | unchanged from minimalist |
| Everything else | as implemented (`916e327`) | no `Store`/`Sheets`/reader changes |

## 5. Implementation (when approved) — `SettingsActivity.kt` + validation only

| Step | Change |
|---|---|
| 1. Home rows | `navRow(label, summary, icon)` with two-line layout; pass `ic_outline/ic_notebook/ic_settings/ic_library/ic_launcher`; Library summary gains auto-scan state (`Store.autoScan(c)`). |
| 2. Labels/hints | Apply §3.2 table verbatim (reading segment labels, "Layout/Page colour for new PDFs", auto-hide label+hint, theme hint, preview-batch hint, Tools counts line, "Library display" sub-label). |
| 3. About | Icon 40→48dp, name 18→20sp; add Website (`ic_open`), Releases, Copy-version rows; Diagnostics icon `ic_doc`→`ic_view`; restore `WEBSITE_URL`/`RELEASES_URL` constants; remove neutral button from `promptFeedbackBrowser()`. |
| 4. Validation | Update `test_settings_minimalist_home` (navRow icon param, restored labels), `test_about_and_developer_sections` (Website/Releases/copy-version asserts flip back to present; keep rearranged-byline, no-legal-sentence-on-card, single-Diagnostics-row asserts), `test_annotation_colours_live_on_the_tool_strip` unchanged. Add `test_settings_balance`: Home rows carry icons, Tools counts line present, no `header("` reintroduced. |

No `Store` key/default changes; no other file touched.

## 6. Acceptance checklist

- [ ] Home: 5 icon rows, two-line label+summary, chevron; summaries still live (change layout/paper/auto-scan/tools count → back Home → updated); theme segment + hint present.
- [ ] Reading labels say "for new PDFs"; slider segment shows edges; dock label is "Tool dock position".
- [ ] Notebooks: auto-hide label restored with docked-hint; D7/D8 unchanged (no copied-text control; paper Plain/Lined).
- [ ] Tools subpage opens with the three-surface counts line; Customize/floating-capture/conditional-reset behave as implemented.
- [ ] Library: preview-batch hint present; display switches under a "Library display" sub-label; toolbar toggles in Library still in sync.
- [ ] About: 48dp identity, byline verbatim (rearranged), 7 rows with distinct icons; copy-version works from the row and no longer duplicates in the Feedback dialog; Diagnostics still opens the log dialog with Copy/Clear inside.
- [ ] No section headers, no single scroll, no new Store keys; `check_stability_source.py` green incl. new test; Debug Build green.

## 7. Decisions

| # | Decision | Default | Alternative |
|---|---|---|---|
| D1 | Home rows become icon-led two-line rows | **Yes** | Keep one-line text rows, icons only |
| D2 | Restore Website + Releases rows in About | **Yes** | Keep Source-code-only (minimalist D6) |
| D3 | Restore visible "Copy version & device info" row; remove Feedback-dialog neutral button | **Row, no dialog button** | Keep both (duplicate affordance) |
| D4 | Restore the §3.2 label/hint set | **Yes, as tabled** | Labels only, no hints |
| D5 | About identity grows 40dp/18sp → 48dp/20sp | **Yes** | Keep the compact identity row |

Note on icons: pre-minimalist rows reused `ic_doc` for Licence/Releases/View-log
(in separate sections). Balanced About co-locates them, so only Diagnostics
changes (`ic_view`); Licence/Releases keep `ic_doc` three rows apart.
