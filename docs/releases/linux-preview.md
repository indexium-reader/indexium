## Indexium for Linux 0.4.2, preview

A PDF reader and notebook for Linux, ported from Indexium for Android. It marks up PDFs, keeps a library, and has notebooks you can fill beside a book.

> **This is an early preview.** The automatic tests of the PDF, library and notebook code pass, but pens have been tried on few devices and the ARM files have had very little testing. Use copies of PDFs that matter, and please report what you find.

### New in 0.4.2

- Pen strokes keep their shape. Before, a stroke could turn into one straight line.
- The width of a line follows the pen's pressure and tilt, now on ARM too.
- The pen's eraser end rubs out. So does holding the side button with the pen, marker or eraser; with other tools it is a right-click.
- Once you have used a pen, a finger scrolls instead of drawing, and your palm is ignored while you write.
- **Pen test** in Settings > Tools shows what arrives from your pen.

### Which file

| | Intel or AMD PC | 64-bit ARM |
|---|---|---|
| **AppImage**, nothing to install | `Indexium-x86_64.AppImage` | `Indexium-aarch64.AppImage` |
| **Flatpak**, for any distro with Flatpak | `Indexium-x86_64.flatpak` | `Indexium-aarch64.flatpak` |

**AppImage:**

```
chmod +x Indexium-x86_64.AppImage
./Indexium-x86_64.AppImage
```

If it says that FUSE is missing, start it with `APPIMAGE_EXTRACT_AND_RUN=1 ./Indexium-x86_64.AppImage`.

**Flatpak:** [set up Flatpak](https://flatpak.org/setup/) if your distro doesn't have it. The first install downloads a runtime from Flathub.

```
flatpak install --user ./Indexium-x86_64.flatpak
flatpak run io.github.indexium_reader.Indexium
```

### Known limits

- 32-bit PCs are not supported.

### Feedback

[Open an issue](https://github.com/indexium-reader/indexium/issues) with your distro, your desktop and what happened.

**Licence:** AGPL-3.0. The source is in the `linux` folder of this tag. Built on MuPDF 1.28.7, compiled from source by `linux/native/build-mupdf.sh`.
