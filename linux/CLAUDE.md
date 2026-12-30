# Indexium for Linux: working notes for Claude

Kotlin 2.4, Compose Desktop 1.13, MuPDF 1.28.7 built from source, JDK 21. `PORT_PLAN.md` has the build order and what is done.

## Spend few tokens
- The Android source is the reference. It is `../app`, a much larger project: open only the line ranges you need.
- Don't read `COPYING`, `gradlew*`, `native/mupdf/` or `build/`.
- Cap output: `./gradlew ... 2>&1 | grep -E '^e:|FAILED|BUILD'`.
- One plan step or feature per chat. Give `file:line` in replies instead of pasting code.

## Where things are
| Path | What it holds |
|---|---|
| `core/.../PdfEngine.kt` | All MuPDF work, on one worker thread: `edit(...)` for changes, undo, saving |
| `core/.../PageOps.kt` | Copying pages between files, with their notes |
| `core/.../Model.kt`, `Art.kt`, `Pictures.kt` | Notes and their saved form; drawing text boxes, stamps, pictures |
| `core/.../PageLayout.kt`, `TextPage.kt`, `Hits.kt`, `Geometry.kt` | Page positions, text, what is under the pointer |
| `core/.../Library.kt`, `Subjects.kt`, `Notebooks.kt` | Book list, subject classifier, notebook paper and pages |
| `app/.../AppState.kt`, `DocState.kt` | The window's state; one open PDF: scroll, zoom, selection |
| `app/.../PageView.kt`, `Gestures.kt`, `Tools.kt` | Drawing pages, mouse and pen, tools |
| `app/.../PenReader.kt`, `Pen.kt` | The pen: its device read from X11 on its own thread, then sent into the window as mouse events. Java's own events for it are dropped |
| `app/.../Look.kt`, `Widgets.kt`, `Icons.kt` | Colours, font (Inter), corners; small parts used everywhere |
| `app/.../Bars.kt`, `PageBar.kt`, `SidePanel.kt`, `PagesPanel.kt` | Top bar, tool rail, tool options; page slider and right-click menu; side panel |
| `app/.../NotebookPane.kt`, `Typing.kt` | The notebook (beside, below, floating) and its lists; typing on the page |
| `app/.../LibraryView.kt`, `Dialogs.kt`, `CropDialog.kt`, `SettingsView.kt` | Library, dialogs, cropping by hand, settings |
| `app/.../Settings.kt`, `Files.kt` | Settings and folders; file dialogs and clipboard |
| `app/.../X11Clipboard.kt` | Pictures from the clipboard, read from X11 (Java's own reader loses large ones) |
| `app/.../NoteCard.kt` | The card beside a note: writing it, and reading it |
| `core/.../Bullets.kt` | Bullet points in plain text, the same form as on Android |
| `app/.../Preview.kt` | A picture in large, and the small pictures of notes |
| `app/.../Main.kt` | Window, keys, `--check` |
| `app/.../PenTest.kt` | Window that shows what arrives from the pen |
| `native/undo.patch` | Our fixes to MuPDF's undo. Changing it rebuilds MuPDF |
| `native/build-mupdf.sh` | Builds MuPDF at a pinned commit into `native/out/` |
| `packaging/` | AppImage and Flatpak builds and checks |

## Rules
- `core` never imports UI code. MuPDF objects are touched only on the engine's worker, and callbacks come back on the UI thread.
- Keep every `Mgn*` PDF key the Android app writes.
- Never load a document that isn't a PDF, and leave MuPDF's JavaScript off.
- Quick saves must go through `GrowingFile`: MuPDF otherwise cuts off what earlier quick saves added.
- `graftPage` leaves out notes. Copy pages with `PageOps`.
- Never call `PDFDocument.addObject`: it returns an object without a number and frees it twice. Use `createObject()` and `writeObject()`.
- Menus use `Menu(...)` from `Widgets.kt`, so that Esc closes them.
- Files use tabs.

## Checks
- `./gradlew :core:test`
- GitHub builds without tests (`../.github/workflows/linux-build.yml`); start a run by hand to include them.
- `./gradlew :app:createDistributable && packaging/build-appimage.sh && packaging/check-appimage.sh`
