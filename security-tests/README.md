# Security canaries and MuPDF watch

## MuPDF watch (app uses MuPDF 1.28.5)
| CVE | Status | Action |
|---|---|---|
| CVE-2026-112036 (double free, signature locking) | Fixed upstream, no Android release yet | Bump `com.artifex.mupdf:fitz` as soon as a release after 1.28.5 appears on maven.ghostscript.com |
| CVE-2026-7233 | Unfixed | Recheck the Debian tracker on every release |

Check before each tagged release: https://maven.ghostscript.com/com/artifex/mupdf/fitz/maven-metadata.xml

## Canary PDFs (open each in Indexium on the Fire before every release)
| File | Expected |
|---|---|
| canary-links.pdf | https / HTTPS / mailto show "Open this link?" with the full address. intent:, javascript:, file:, market: do nothing |
| canary-attachments.pdf | canary.apk is refused (Share still works). canary.txt asks before opening |
| canary-javascript.pdf | No popup ever. MuPDF JS must stay off |
| canary-cbz-renamed.pdf | Clean "could not open" message, no crash |

Also: "Open with Indexium" from Files for a PDF must open it but not add it to the Library.
