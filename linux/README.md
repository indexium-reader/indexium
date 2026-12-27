# Indexium for Linux

A PDF reader and notebook for Linux, ported from [Indexium for Android](../README.md). It reads and marks up PDFs, keeps a library, and has notebooks you can fill beside a book. It is new and has not been tried on many computers yet, so keep a copy of PDFs that matter. See [PORT_PLAN.md](PORT_PLAN.md) for what is left.

## Get it

Download **Indexium-x86_64.AppImage** from the newest Linux preview on the [Releases page](https://github.com/indexium-reader/indexium/releases), then:

```
chmod +x Indexium-x86_64.AppImage
./Indexium-x86_64.AppImage book.pdf
```

It needs a 64-bit Intel or AMD PC and glibc 2.35 or later, such as Ubuntu 22.04, Debian 12, Fedora 36 or newer. Alpine and other musl systems won't run it.

## Keys

| Key | Does |
|---|---|
| Ctrl+O, or drop a file | Open a PDF |
| Ctrl+W, Ctrl+Tab | Close the tab, next tab |
| Ctrl+S, Ctrl+Shift+S | Save, save a copy |
| Ctrl+F, F3 | Search, next result |
| Ctrl+Z, Ctrl+Shift+Z | Undo, redo |
| Ctrl+C, Ctrl+V, Ctrl+D | Copy text, paste on the page, duplicate a note |
| H, P, M, E, N, B, T, A | Highlight, pen, marker, eraser, note, text box, type on the page, capture |
| F8, F9, F11 | Notebook, contents, only the pages |
| Enter or double click, Delete | Edit or delete the chosen note |
| Esc | Put the tool down, let go, close the panel |
| Wheel, arrows, Page Up/Down, Space | Scroll |
| Middle button, or Space and drag | Move the page |
| Ctrl+wheel, Ctrl++ and Ctrl+- | Zoom |
| Ctrl+1, Ctrl+0 | 100%, fit width |
| Alt+Left, Alt+Right | Back and forward after a link |
| Home, End | First and last page |

Notebooks are ordinary PDFs in `Documents/Indexium Notebooks`. Change the folder in Settings.

**Pen test** in Settings shows whether your pen's pressure reaches the app.

## Build it

GitHub builds the AppImage when something in this folder changes (`.github/workflows/linux-build.yml`). The tests are off there unless you start a run by hand and tick them. Pushing a `linux-v*` tag that matches the app's version publishes a preview release, with the notes in `docs/releases/linux-preview.md`.

Needs JDK 21, git, gcc, g++ and make. The first build compiles MuPDF, which takes a few minutes.

```
./gradlew :app:run --args="/path/to/book.pdf"
./gradlew :core:test
./gradlew :app:createDistributable && packaging/build-appimage.sh
```

Use [Eclipse Temurin](https://adoptium.net) as the JDK when making the AppImage. A distro's own JDK depends on that distro's font libraries, so the script refuses it.

## Licence

AGPL-3.0, see [COPYING](COPYING). It uses [MuPDF](https://mupdf.com), also under the AGPL.
