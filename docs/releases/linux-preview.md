## Indexium for Linux 0.4.0, preview

A PDF reader and notebook for Linux, ported from Indexium for Android. It marks up PDFs, keeps a library, and has notebooks you can fill beside a book.

> **This is an early preview.** The automatic tests were not run on this version, and it has not been tried on a real Linux desktop or with a real pen. Use copies of PDFs that matter, and please report what you find.

### New in 0.4.0

- A new card for notes, beside the note itself. Esc keeps what you wrote.
- Bullet points in notes.
- Change a colour where you use it, with the **+** in the colour row.
- Stamp and shape tools let go after one use.

### Install

1. Download `Indexium-x86_64.AppImage` below.
2. Make it runnable and open it:

```
chmod +x Indexium-x86_64.AppImage
./Indexium-x86_64.AppImage
```

It needs a 64-bit Intel or AMD PC and glibc 2.35 or later, such as Ubuntu 22.04, Debian 12, Fedora 36 or newer. Alpine and other musl systems won't run it. If it says that FUSE is missing, start it with `APPIMAGE_EXTRACT_AND_RUN=1 ./Indexium-x86_64.AppImage`.

### Feedback

[Open an issue](https://github.com/indexium-reader/indexium/issues) with your distro, your desktop and what happened.

**Licence:** AGPL-3.0. The source is in the `linux` folder of this tag. Built on MuPDF 1.28.7, compiled from source by `linux/native/build-mupdf.sh`.
