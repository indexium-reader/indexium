# Publishing Indexium — copy-paste kit

Everything needed to publish the **preview** build on GitHub, plus what's
still needed before Google Play / F-Droid. Facts below come from the repo:
`app/build.gradle` (versionName 1.0.1, versionCode 12, minSdk 22,
targetSdk 34, app id `com.indexium.reader`), `AndroidManifest.xml`
(storage permissions only — no INTERNET permission), and `README.md`.

---

## 1. GitHub — repo About (the empty box on the right of the repo page)

**Description** (paste exactly; 136 chars, limit is 350):

```
Fast, offline Android PDF reader for study — highlights, notes, pen and notebooks beside every book. Built on MuPDF in Kotlin. AGPL-3.0.
```

**Website:** `https://indexium-reader.github.io/`
(served from its own repo,
[indexium-reader.github.io](https://github.com/indexium-reader/indexium-reader.github.io);
the page doubles as the privacy policy). The HTML files in this repo's
`docs/` only forward the old `/indexium/` address, so keep Pages on:
Settings → Pages → Branch `main`, folder `/docs`.

**Topics** (paste all; GitHub allows 20):

```
pdf-reader pdf-viewer android kotlin mupdf pdf-annotation annotation study-notes notebooks note-taking offline-first e-reader document-reader productivity highlight handwritten-notes open-source agpl
```

Fast way — after installing the GitHub CLI (`gh auth login` once):

```powershell
gh repo edit indexium-reader/indexium `
  --description "Fast, offline Android PDF reader for study — highlights, notes, pen and notebooks beside every book. Built on MuPDF in Kotlin. AGPL-3.0." `
  --add-topic pdf-reader,pdf-viewer,android,kotlin,mupdf,pdf-annotation,annotation,study-notes,notebooks,note-taking,offline-first,e-reader,document-reader,productivity,highlight,handwritten-notes,open-source,agpl
```

Or by hand: repo page → gear icon next to **About** → paste → Save.

## 2. GitHub Release — preview build

- **Tag:** `v1.0.1-preview.1` (versioned preview; bump the suffix per preview)
- **Title:** `Indexium 1.0.1 — Preview build (native Android)`
- **Mark as:** ☑ Set this release as a pre-release
- **Body:** paste [`docs/releases/preview.md`](releases/preview.md)
- **Asset:** `Indexium.apk` from the *Build Indexium APK* workflow run

> The workflow (`.github/workflows/build.yml`) has been updated for this:
> it publishes tag `latest` as a **pre-release** with the notes above.
> For a stable release later, set `prerelease: false`, restore
> `make_latest: true`, and replace the body file. Until then, do not
> present the `latest` release as a stable version.

## 3. Store listing copy (Play / F-Droid / mirrors)

Files are ready to upload in `fastlane/metadata/android/en-US/`
(Play Console and F-Droid read this layout; F-Droid needs no account):

| Field | Value |
|---|---|
| Title (≤30) | `Indexium — PDF Reader & Notes` |
| Short description (≤80) | `Read PDFs, highlight and take notes — with a notebook beside every book.` |
| Full description (≤4000) | see `full_description.txt` |
| Release notes (≤500, per versionCode) | see `changelogs/12.txt` |
| Category | Books & Reference (Play) / Reading (F-Droid) |
| Tags | pdf, reader, notes, study, annotation |

### Still needed before Play Console accepts anything

1. **Release signing + AAB.** Releases are signed with a private PKCS12 key
   that lives only in GitHub Secrets (`MARGIN_RELEASE_KEYSTORE_B64`,
   `MARGIN_RELEASE_PASSWORD`) plus the maintainer's offline backup — never
   in the repo. The `build` job produces an unsigned APK; only the
   tag-triggered, environment-gated `publish` job decodes the key, signs,
   verifies the certificate fingerprint against repo variable
   `MARGIN_RELEASE_CERT_SHA256`, and publishes. (The former fixed public
   debug key was removed and must be treated as burned; pre‑1.1.0 installs
   cannot be updated in place — users uninstall once, after exporting
   internal notebooks.) Still needed for Play: sign a release `.aab` and
   enrol in Play App Signing.
2. **targetSdk 34 → 35+.** Play requires new apps/updates to target a
   recent API level; 34 will be rejected for new submissions.
3. **Screenshots + graphics** (none exist in the repo yet — see shot list
   in §4). Play needs at least 2 phone screenshots, a 512×512 icon and a
   1024×500 feature graphic.
4. **Forms:** Data safety (truthful answer from the manifest: files stay
   on-device, no internet permission, no account, no tracking), content
   rating questionnaire, target-audience declaration, privacy policy URL
   (required if any data is collected/shared later; a short page on the
   repo's GitHub Pages works).
5. **Install test:** fresh-install the exact preview APK on a clean
   device/emulator and open a PDF via Files → Open with Indexium before
   submitting.

### F-Droid notes

F-Droid builds from source itself (your debug key is irrelevant there),
uses the `fastlane/metadata/` files in this repo, checks the license
(AGPL-3.0 is accepted), and scans for non-free assets (`third_party/`
MuPDF viewer commit must stay source-only). Submit via
f-droid.org/requests once a tagged versioned release exists.

## 4. Screenshots — shot list (capture on the Fire HD 10 or emulator)

Save into `docs/screenshots/`; add 3–5 to the README once they exist.
Do not publish listing screenshots you haven't actually captured.

1. **Library home** — covers visible, Continue reading on top.
2. **Reading** — a real book page, two-page or scroll, sepia/night tint.
3. **Highlight + note** — selected text with colours, note open.
4. **Notebook beside the book** — floating popup or docked, a note dragged in with its `↩ Book · p.42` chip.
5. **Notes panel** — grouped by page with filters.
6. **Settings → Notebooks** — opening mode / paper choices (optional).

Captions: one short line each, e.g. "Your library, with your place kept",
"Every note stays linked to its page".

## 5. Social / announcement blurb

**One-liner:** Indexium is a free, offline Android PDF reader for study —
your highlights and notes are saved into the PDF itself, and every book
gets a notebook beside it.

**Short post:**
> Preview build of Indexium (native Android) is out: a fast, offline PDF
> reader built on MuPDF. Highlight, underline, take sticky notes, draw
> with the pen, and keep a study notebook next to every book — all saved
> as standard PDF annotations. AGPL-3.0, no account, no tracking.
> Feedback welcome: github.com/indexium-reader/indexium

## 6. Publish checklist — preview (GitHub)

- [ ] Push this commit (README header + `docs/` + `fastlane/`)
- [ ] Actions → *Build Indexium APK* → green run
- [ ] Release `latest` shows the preview notes, marked Pre-release
- [ ] Repo **About** filled (description + topics above)
- [ ] Download `Indexium.apk`, fresh-install over nothing, open a PDF
- [ ] Existing PDFs/notes from previous release-key build still open (same signing key); pre‑1.1.0 preview users prompted to uninstall/reinstall
- [ ] Capture screenshots (§4), add to README + repo social preview
- [ ] Pin an issue: "Preview feedback — known limits" with the limits from the release notes

## Honesty rules for all copy

- This is a **preview / development build**, not a stable 1.0 release —
  say so everywhere (release notes already do).
- Callout *creation* is currently hidden until its redesigned interaction
  is tested (see README preview status); existing callouts still work.
  Don't headline callout creation in store copy.
- "Saved into the PDF" = standard annotations readable in other PDF apps.
- No claims about sync/cloud: synced copies are an optional local folder.
