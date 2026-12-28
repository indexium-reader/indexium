# Indexium for Linux: port plan

Written 2026-12-23 against Indexium Android 1.1.0 (`f950cbd`). Updated the same day: steps 1 to 6 are written and packaging is an AppImage. The Android source is the reference.

## Recommendation

Build a separate Kotlin desktop app with **Compose Multiplatform for Desktop**, and keep **MuPDF's Java library**, which the Android app already uses. Port the PDF code almost as it is and write the interface again for mouse, keyboard and pen.

| Toolkit | For | Against |
|---|---|---|
| **Compose Desktop 1.13 (chosen)** | Same language as the app. Its canvas is close to Android's, which helps with page drawing. Builds a self-contained app that packs into an AppImage. | Runs through XWayland on Wayland desktops. Pen pressure needs an extra library. |
| GTK 4 through Java-GI | Looks native on GNOME, runs on Wayland and has its own pen support. | Needs Java 22 or later. The bindings are still at 0.14, and drawing code would change more. |
| Swing | Mature, and MuPDF's sample viewer uses it. | A modern-looking interface takes much more work. |

## Status

- **Steps 1 to 6 are written.** The core has 37 tests. Version 0.2.0 brought the notebook, menus, Library and settings up to the Android app and gave the app a new look: one top bar, a tool rail on the left, Inter as the font. The screens were tried by hand on a virtual screen: reading, marking up, undo, saving and reopening, a locked PDF, the library and a notebook beside a book. Still to check on a real Linux desktop: smoothness, Wayland, file dialogs and a real pen.
- **Files going to and from Android:** the same `Mgn*` keys are written and tested here, but no file marked up on a real phone has been tried yet.
- **Packaging works.** The GitHub build makes one AppImage. It is `.github/workflows/linux-build.yml` at the top of the repository.
- **MuPDF is patched** (`native/undo.patch`), because undo went wrong in two ways: after a save it could lose notes, and after adding a picture or file it stopped working. Both are faults in MuPDF itself.
- **MuPDF is now 1.28.7**, not the Android app's 1.28.5. The Java API is the same, and it includes a fix for a double free in `free_char_list`, the function named in CVE-2026-112036, which the Android `security-tests/README.md` is waiting on.

## What was checked before starting

MuPDF 1.28.5, the Android app's version, was compiled from source for 64-bit desktop Linux and run on a test PDF from the Android source:

- Rendering a page, reading its text, and adding a text box and a pen stroke all worked.
- A custom `MgnArrow` value survived saving and reopening. The app uses keys like this for its own data.
- Quick save worked: the original bytes stayed untouched and the changes were added at the end.
- MuPDF's Java makefile asks for Java 7, which JDK 21 refuses, and links to the system's font library. `native/build-mupdf.sh` compiles the Java part itself and builds everything in.

## What carries over

"Android lines" counts lines that name a common Android type. It is a rough guide to the work, not an exact measure.

| Source | Android lines | Plan |
|---|---|---|
| PdfEngine | 76 of 2,389 | Port. Keep the worker thread, job priorities, `edit(...)` and undo. |
| PageOps | 10 of 179 | Port. |
| Shelf | 15 of 469 | Port the subject classifier and covers. Replace the phone storage scan with chosen folders. |
| Notebooks | 35 of 381 | Port paper and pages. Replace the public-folder sync with a normal folder. |
| Store | 178 of 902 | Keep the data shapes. Replace the storage underneath. |
| Art | 77 of 705 | Keep the saved format (`Obj`, `TextStyle`). Rewrite text layout and drawing. |
| Reflect | 0 of 49 | Drop. MuPDF is pinned, so its methods can be called directly. |
| PageScrollView, ReaderActivity, LibraryActivity, SettingsActivity, Ui, Sheets, Tools, NotePopover, PageSlider, Viewer, Share | Nearly all | Write again. Use them as the description of how things should behave. |

| Android | Linux |
|---|---|
| `Uri`, `ParcelFileDescriptor` | `java.nio.file.Path`, `RandomAccessFile` |
| `android.system.Os` read, write, rename | `FileChannel`, `Files.move` with `ATOMIC_MOVE` |
| `AndroidDrawDevice` into a `Bitmap` | `DrawDevice` into a `Pixmap`, then a Skia image |
| `Handler` on the main thread | The desktop UI dispatcher |
| `SharedPreferences` | JSON files in `~/.config/indexium` |
| `filesDir`, `cacheDir` | `~/.local/share/indexium`, `~/.cache/indexium` |
| `StaticLayout`, text spans | Skia paragraph |
| Share sheet, camera | Save as, clipboard, drag and drop, open with |

## Layout of this folder

```
linux/
  PORT_PLAN.md
  core/      PDF engine, page operations, notebooks, classifier, settings. No UI imports.
  app/       Compose windows, page view, dialogs
  native/    script that builds MuPDF at the pinned version
  packaging/ AppImage build and check
  testdata/  small PDFs; add some marked up on Android in step 2
```

Copy code into `core/` rather than sharing it with Android at first. Sharing would mean restructuring the released Android app before the Linux one has proved itself.

## Build order

Each step ends with something that can be checked.

1. **Prove the base (written).** The project, the MuPDF build script, the AppImage build and one window that shows a PDF, with a pen test. *Done when* a PDF scrolls smoothly on a real Linux desktop and the pen result is known.
2. **Core (written).** Port the rest of `PdfEngine` and `PageOps`, with tests that run without a window. *Done when* open, search, annotate, undo and save pass, and a file marked up on Android keeps all its `Mgn*` data.
3. **Reader (written).** Page layouts, zoom, text selection, search, outline, links, tabs and keyboard shortcuts. *Done when* it is a usable read-only PDF reader.
4. **Marking up (written).** Highlights, pen, eraser, shapes, notes, text boxes, arrows, pictures, stamps, attachments and saving. *Done when* files go from Android to Linux and back with nothing lost. This is the first version worth using daily.
5. **Library (written).** Folders, covers, subjects, recent books and settings.
6. **Notebooks (written).** Paper, pages, notes beside the book, and dragging pieces across.
7. **Release.** Publish the AppImage as a GitHub release, with the source offer the licence requires. Then list it on Flathub.

## Packaging

**AppImage first**, because one file runs on most distros with nothing to install, and GitHub can build it on every push. It is built on AlmaLinux 8, so it needs glibc 2.28 or later. Musl distros such as Alpine are not covered.

**Flatpak too, since 0.4.1.** It covers more systems, among them musl ones. It packs the finished app from the AppImage and may read and write the user's files. A Flathub listing would add updates, but Flathub builds everything offline from source, so it needs its own manifest.

Steps 3 and 4 are the largest, because the page view and reader screen hold more than half of the Android code.

## Rules that must not change

- Keep every PDF key the app writes: `MgnStyle`, `MgnSize`, `MgnPics`, `MgnObj`, `MgnLink`, `MgnFiles`, `MgnCat`, `MgnArrow`.
- Only the engine's worker thread touches an open MuPDF document.
- Save by adding to the end of the file when MuPDF allows it. Otherwise write a temporary file, verify it, then replace the original.
- PDFs must pass the cases in the Android `security-tests/` folder. Copies are in `testdata/`.
- The licence stays AGPL-3.0, so anyone who gets the app must be able to get its source.

## Risks

| Risk | Answer |
|---|---|
| **Pen.** Compose sees a pen only as a mouse, and Java merges the movements that wait while the window is busy, so strokes turned into straight lines on a Surface. The stylus library tried first never saw the pen through XWayland. | `PenReader.kt` reads the pen's device from XInput 2, on its own thread, and `Pen.kt` hands every point to the window. Tried with a simulated pen on XWayland 23.2 and 24.1, and not yet with a real one. |
| **Text boxes look different.** They are saved with a picture of the text, so Android ones should display the same. Editing one on Linux redraws it with Linux fonts. | Ship fixed fonts with the app and compare edited boxes in step 4. |
| **Wayland.** Compose goes through XWayland, so fractional scaling may look soft. | Check in step 1 on GNOME and KDE. |
| **Other distros.** Anything built on a new system may not start on an older one. | Build on AlmaLinux 8 with the Temurin JDK, which carries its own font libraries. A distro's JDK does not, and the packaging script refuses it. |

## Assumptions to correct

- 64-bit Intel/AMD PCs and 64-bit ARM.
- Any distro with glibc 2.28 or later, from about 2019.
- Books and notebooks are ordinary files. No syncing between phone and PC in the first version.

## Sources

- [MuPDF with Java](https://mupdf.readthedocs.io/en/1.28.0/guide/using-with-java.html)
- [Compose Multiplatform changelog](https://raw.githubusercontent.com/JetBrains/compose-jb/master/CHANGELOG.md)
- [Compose on X11, developer discussion](https://slack-chats.kotlinlang.org/t/34118029/i-got-frustrated-by-compose-desktop-being-x11-only-on-linux-)
- [Java-GI](https://java-gi.codeberg.page/)
