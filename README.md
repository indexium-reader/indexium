# Indexium

**PDF reading, annotation and study notes — together in one Android app.**

[![Build Indexium APK](https://github.com/indexium-reader/indexium/actions/workflows/build.yml/badge.svg)](https://github.com/indexium-reader/indexium/actions/workflows/build.yml)
[![License: AGPL-3.0](https://img.shields.io/badge/License-AGPL--3.0-blue.svg)](COPYING)
![Android 5.1+](https://img.shields.io/badge/Android-5.1%2B-green.svg)

[Website](https://indexium-reader.github.io/indexium/) · [Download](https://github.com/indexium-reader/indexium/releases) · [Source code](https://github.com/indexium-reader/indexium)

Indexium is a native Android PDF reader designed for reading, marking up documents and organising study material. Read a book, annotate its pages, and work in a notebook alongside it without leaving the document.

The app is built with Kotlin and Android Views, using MuPDF 1.28.5 for PDF rendering and document operations.

> **Preview software:** Indexium is under active development. Features and behaviour may change, and the current preview has not yet completed broad device testing. Back up important documents before testing or updating.

> **Linux preview:** there is also an early version for Linux PCs. Its code and instructions are in [`linux/`](linux/README.md). The rest of this page is about the Android app.

## What you can do

- **Read PDFs:** open documents from your device, use tabs, follow reading progress and choose a page layout that suits the screen.
- **Annotate pages:** highlight and mark text, draw, add notes, insert shapes and place other annotation objects.
- **Keep a notebook beside a book:** use a floating notebook or dock it beside or below the PDF.
- **Collect material while reading:** send selected text, highlights and captures to a notebook, with a reference back to the source page.
- **Review annotations:** browse notes and marked passages from the document's Notes panel.
- **Work locally:** Indexium does not require an account.

## PDF library and reading

### Organise your documents

The Library provides views for:

- Recent documents
- All PDFs
- Favourites
- Folders
- Subjects
- Notebooks

The library can scan for PDFs on the device and display document covers and reading progress. You can move documents into subjects and return to recently opened files.

### Reading controls

- Open multiple PDFs in tabs.
- Switch between continuous scrolling, single-page and two-page layouts.
- Adjust page appearance with Day, Sepia, Night and Black themes.
- Navigate by page number, document contents or search.
- Use the page slider and the document panels to move through longer books.
- Adjust page margins with crop settings. Crop settings change the displayed page area; they do not destructively remove the original page content.

## Annotate and mark up PDFs

Indexium supports a range of PDF reading and annotation tools, including:

- Text highlighting in configurable colours
- Underline, strike-through and squiggly text marks
- Freehand pen and eraser
- Shapes such as rectangles, ovals, lines and arrows
- Sticky notes and notes attached to highlighted text
- Text boxes and typewriter text
- Stamps
- Pictures and file attachments
- Links to document locations, other PDFs and websites
- PDF form fields

You can select text to access relevant actions, or use the annotation tools to add material directly to a page. Annotation changes are saved into the PDF, so supported standard annotations can also be viewed in other PDF applications. Some Indexium-specific visual elements may look different in third-party readers.

### Stylus and palm rejection

- Once Indexium has seen a stylus on the device, only the stylus draws and fingers scroll.
- A palm that touches the screen while the stylus is writing is ignored.
- Stroke width follows pressure and tilt.
- Holding the pen's button, or using its eraser end, erases.
- Without a stylus, you can draw with a finger.

### Review your notes

The Notes panel collects document annotations and organises them by page. It provides filters for annotation types and colours, and lets you revisit, copy or share note content. Page markers help locate annotated pages while reading.

## Study notebook

The notebook is a writing space that can be used alongside the PDF.

### Flexible workspace

Choose how the notebook appears:

- **Floating:** move and resize the notebook over the document.
- **Docked right:** keep the notebook beside the PDF.
- **Docked below:** place the notebook below the PDF, useful on narrower screens.

The notebook and PDF remain separate work areas. Switch between them to decide which side receives the next action.

### Write and organise

- Type directly on notebook pages with live text editing.
- Add pages and choose paper styles, including plain, lined, dotted and squared.
- Use the notebook's PDF-based page and annotation tools.
- Keep a notebook for an individual book or share a notebook across a subject.
- Rename, share or export notebook content.

### Collect information from a PDF

Send selected text, highlights and captures from a book to its notebook. The copied material can retain a source reference showing the book and page, allowing you to return to the original passage. A marker on the PDF page can also provide a route back to the related notebook content.

Notebooks are stored separately from the original PDF documents. They can be opened as PDF documents and shared or exported.

## Saving, sharing and backups

PDF annotations are saved in the document. Notebooks are stored as separate PDF files.

Export formats:

| What | Format |
|---|---|
| A copy of the document with its annotations | PDF |
| Chosen pages or a chapter | PDF |
| A notebook | PDF |
| The notes of a document, shared as text | Plain text |
| A captured part of a page | PNG |

You can save changes, save a copy, share documents and export notebook material. Before installing a preview update or moving to another device, make a backup of important PDFs and notebooks. Do not rely on an app update as your only backup.

## Privacy

Indexium is designed for local document work and does not require an account. Your PDFs and notebooks are stored on your device. Review Android file-access prompts and your device's backup settings when managing document privacy.

## Download and install

1. Open the [GitHub Releases page](https://github.com/indexium-reader/indexium/releases).
2. Download **Indexium.apk** from the newest Android release. Android tags start with `v`, and Linux tags with `linux-v`.
3. Open the APK on your Android device. If Android requests permission to install apps from that source, allow it and continue.
4. Open a PDF from Indexium's Library or choose Indexium from Android's **Open with** menu.

To update, install the newer APK over the existing installation when its signing key is compatible. If Android reports that the update cannot be installed, do not uninstall the existing app until you have backed up your PDFs and notebooks and checked the release instructions.

## Build from source

Indexium is an Android project built with Kotlin and Gradle.

### Requirements

- Android Studio, or the Android command-line tools, with SDK platform 34
- JDK 17
- Git

### Build a debug APK

Clone the repository:

```bash
git clone https://github.com/indexium-reader/indexium.git
cd indexium
```

Build the debug APK:

```bash
./gradlew assembleDebug
```

The APK is generated under:

```
app/build/outputs/apk/debug/
```

On Windows, use `gradlew.bat assembleDebug`.

### Automated builds and releases

The GitHub Actions workflow builds the Android app. Tagged releases can publish a signed APK through the repository's release workflow. Release signing credentials are managed through GitHub Actions secrets and should never be committed to the repository.

## Technology

- Kotlin
- Android SDK and classic Android Views
- MuPDF 1.28.5
- Gradle
- GitHub Actions

## Contributing and reporting issues

Bug reports and suggestions are welcome. When reporting a problem, include:

- Android version and device model
- Indexium version or release tag
- Steps to reproduce the issue
- What you expected to happen and what happened instead
- A sample PDF only when you have permission to share it and it contains no sensitive information

Please do not attach private documents, personal records or confidential material to public issues.

## License

Indexium is distributed under the **GNU Affero General Public License v3.0 (AGPL-3.0)**. See [COPYING](COPYING) for the complete license text.

The project includes MuPDF and related components subject to their respective license terms. Review the applicable third-party notices and source files before redistributing modified builds.
