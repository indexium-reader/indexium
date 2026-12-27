## Indexium 1.1.0 — Preview 3 build

A fast, offline PDF reader for study, built natively for Android on
MuPDF 1.28.5 (Kotlin, classic Android Views, no WebView).
App id `com.indexium.reader` · Android 5.1+ (API 22) · AGPL-3.0 — free
software: if you pass this APK on, its full source must go with it
(see `COPYING` in the repo).

> ⚠️ **This is a preview build**, not a stable release. Expect rough
> edges and please report what you find.

### Fixed in preview 3

Please update if you mark up PDFs. Preview 2 could lose notes.

- **Earlier highlights are kept.** In some PDFs each save removed the
  one before it, so only the last highlight was left.
- **Notes go into your own PDF.** A new book opened from the library
  could be marked up in a private copy inside Indexium. Now the PDF you
  picked is saved. Notes already in a private copy are moved into the
  PDF the next time you open it, if the PDF hasn't changed since.

### New in preview 2

- **Diagnostics in Settings** — a persistent on-device activity and
  crash log (About → Diagnostics) with view / copy / clear, so a
  fault report can include exactly what the app recorded.
- **New minimalist Settings** — a home menu with live summaries and
  a dedicated subpage per section (Reading, Notebooks, Tools,
  Library, About).
- **Pages owns chapter extraction** — long-press a chapter in
  Contents to select it, then extract it from Pages. Collections
  have been removed; the saved tab falls back to Recent.
- **Notebook Pages panel** — paste pages into a notebook, and
  delete or drag-reorder notebook pages from a selection box.
- **Pen fix** — the first-stroke crash with the pen tool is fixed.
- **Sturdier opening** — stale or moved PDFs and lost read
  permissions now land on a recoverable error state instead of
  crashing, and read-only shares open in a private working copy so
  annotations can be saved.
- **Library rows show PDF file size** instead of a percent tag.

### Highlights

- **Library** — front-page covers, Continue reading, Recent · All ·
  Favourites · Folders · Subjects, reading progress.
- **Reading your way** — Scroll / Single page / Two pages / Crop margins;
  Day / Sepia / Night / Black page colour **per PDF**; tabs; Contents ·
  Notes · Pages · Search panel.
- **Notes that live in the PDF** — highlights (4 colours), underline,
  strike-out, squiggly, sticky notes, pen, shapes, text boxes with
  arrows, stamps, pictures on the page, file attachments and links.
  Everything is saved as standard PDF annotations, readable in other
  PDF apps.
- **Study notebooks** — a notebook beside every book (or one per
  subject): floating, docked right, or docked below; plain / lined
  paper; autosaves continuously. Drag a highlight, a piece of
  selected text or a capture straight into it — each piece keeps a
  `↩ Book · p.42` chip that jumps back to its page.
- **Capture** — choose part of the screen → Copy / Note / Picture /
  Share / Save.
- **Forms** — fill text fields, check boxes, radio buttons and lists.
- **Undo / Redo**, per-PDF layout, customisable tool bars and long-press
  menus in Settings.

### Known limits in this preview

- A PDF opened from another app, such as an email attachment, still
  keeps its notes in a private copy, because Android doesn't let
  Indexium change that file. Use **Save a copy…** to get a PDF with
  your notes.
- Some interactions may misbehave — this is a development preview
  and runtime testing is still in progress.
- Signed with the project's fixed preview key, so updates install over
  previous Indexium builds and keep your data. This is **not** a
  Play Store signed build.

### Install

1. Download `Indexium.apk` below.
2. Open it (allow install from this source if Android asks) — or open any
   PDF from Files and choose **Open with Indexium**.
3. To update later, install the new APK over the old one; your PDFs and
   notes are untouched.

### Feedback

Open an issue in the repo with your device model, Android version, the
PDF (if you can share it), and what happened. No account, no tracking —
Indexium has no internet permission and your files never leave your device
unless you share them yourself.

**Licence:** AGPL-3.0 (`COPYING`). Built on MuPDF 1.28.5
(`com.artifex.mupdf:fitz`) and the ideas/project setup of Artifex's
mupdf-android-viewer.
