# Indexium for Linux

A PDF reader and notebook for Linux, ported from [Indexium for Android](../README.md). It reads and marks up PDFs, keeps a library, and has notebooks you can fill beside a book. It is new and has not been tried on many computers yet, so keep a copy of PDFs that matter. See [PORT_PLAN.md](PORT_PLAN.md) for what is left.

## Get it

Take a file from the newest Linux preview on the [Releases page](https://github.com/indexium-reader/indexium/releases). Names with `x86_64` are for Intel and AMD PCs, and names with `aarch64` are for 64-bit ARM, such as a Raspberry Pi 4 or 5 with a 64-bit system.

**AppImage:** one file, nothing to install. It needs glibc 2.28 or later, such as Ubuntu 20.04, Debian 10, RHEL 8 or newer.

```
chmod +x Indexium-x86_64.AppImage
./Indexium-x86_64.AppImage book.pdf
```

**Flatpak:** for any distro that has [Flatpak](https://flatpak.org/setup/), also older ones and Alpine. The first install downloads a runtime from Flathub.

```
flatpak install --user ./Indexium-x86_64.flatpak
flatpak run io.github.indexium_reader.Indexium
```

32-bit PCs are not supported.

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

## Pen and touch

- The width of a line follows how hard you press and how far the pen leans. You can turn this off in Settings.
- The pen's eraser end rubs out, whatever tool is chosen.
- With the pen, marker or eraser, hold the button on the pen's side to rub out. With other tools it is the right mouse button.
- Once a pen has been used, only the pen draws and a finger scrolls. A palm on the screen does nothing while the pen is in use.

**Pen test** in Settings > Tools shows what arrives from your pen: which end, pressure, tilt, the side button and the number of points in a line.

## Build it

GitHub builds the AppImages and Flatpaks when something in this folder changes (`.github/workflows/linux-build.yml`). The tests are off there unless you start a run by hand and tick them. Pushing a `linux-v*` tag that matches the app's version publishes a preview release, with the notes in `docs/releases/linux-preview.md`.

Needs JDK 21, git, gcc, g++ and make. The first build compiles MuPDF, which takes a few minutes.

```
./gradlew :app:run --args="/path/to/book.pdf"
./gradlew :core:test
./gradlew :app:createDistributable && packaging/build-appimage.sh
packaging/build-flatpak.sh
```

Use [Eclipse Temurin](https://adoptium.net) as the JDK when making the AppImage. A distro's own JDK depends on that distro's font libraries, so the script refuses it.

## Licence

AGPL-3.0, see [COPYING](COPYING). It uses [MuPDF](https://mupdf.com), also under the AGPL.
