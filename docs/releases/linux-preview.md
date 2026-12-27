## Indexium for Linux 0.4.1, preview

A PDF reader and notebook for Linux, ported from Indexium for Android. It marks up PDFs, keeps a library, and has notebooks you can fill beside a book.

> **This is an early preview.** The automatic tests were not run on this version, and the ARM and Flatpak files are new and have not been opened yet. Use copies of PDFs that matter, and please report what you find.

### New in 0.4.1

- Runs on older distros: glibc 2.28 or later, such as Ubuntu 20.04, Debian 10 and RHEL 8.
- A Flatpak, for nearly any distro.
- Versions for 64-bit ARM, such as a Raspberry Pi 4 or 5 with a 64-bit system.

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

- On ARM, pens draw at one width, because the pen library has no ARM version.
- 32-bit PCs are not supported.

### Feedback

[Open an issue](https://github.com/indexium-reader/indexium/issues) with your distro, your desktop and what happened.

**Licence:** AGPL-3.0. The source is in the `linux` folder of this tag. Built on MuPDF 1.28.7, compiled from source by `linux/native/build-mupdf.sh`.
