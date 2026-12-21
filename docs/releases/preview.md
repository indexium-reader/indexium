## Indexium 1.0.1 — Preview build

A fast, offline PDF reader for study, built natively for Android on
MuPDF 1.28.5 (Kotlin, classic Android Views, no WebView).
App id `com.indexium.reader` · Android 5.1+ (API 22) · AGPL-3.0 — free
software: if you pass this APK on, its full source must go with it
(see `COPYING` in the repo).

> ⚠️ **This is a preview build**, not a stable release. It is the combined
> development preview: all eleven roadmap workstreams have first-pass
> changes. Expect rough edges and please report what you find.

### Highlights

- **Library** — front-page covers, Continue reading, Recent · All ·
  Favourites · Folders · Subjects, reading progress.
- **Reading your way** — Scroll / Single page / Two pages / Crop margins;
  Day / Sepia / Night / Black page colour **per PDF**; tabs; Contents ·
  Notes · Pages · Search panel.
- **Notes that live in the PDF** — highlights (4 colours), underline,
  strike-out, squiggly, sticky notes, pen, shapes, text boxes, stamps,
  pictures on the page, file attachments and links. Everything is saved
  as standard PDF annotations, readable in other PDF apps.
- **Study notebooks (v1.0)** — a notebook beside every book (or one per
  subject): floating, docked right, or docked below; plain / lined /
  dotted / squared paper; autosaves continuously. Drag a highlight, a
  piece of selected text or a capture straight into it — each piece
  keeps a `↩ Book · p.42` chip that jumps back to its page.
- **Capture** — choose part of the screen → Copy / Note / Picture /
  Share / Save.
- **Forms** — fill text fields, check boxes, radio buttons and lists.
- **Undo / Redo**, per-PDF layout, customisable tool bars and long-press
  menus in Settings.

### Known limits in this preview

- **Callout creation is hidden** until its redesigned interaction has
  been tested. Existing callout annotations and legacy designs remain
  fully supported.
- First-pass implementation of the combined preview workstreams — some
  interactions may misbehave. Runtime testing is still in progress.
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
