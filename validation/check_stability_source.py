"""Source-only regression checks: NOT Kotlin compilation or Android device testing."""
import re
import unittest
from pathlib import Path
from zipfile import ZipFile

D=Path(__file__).resolve().parents[1]/"app/src/main/java/com/indexium/reader"

class StabilityChecks(unittest.TestCase):
    def text(self,name): return (D/name).read_text()
    def test_pdf_margin_has_no_reserved_gutter(self):
        s=self.text("PageScrollView.kt")
        self.assertNotRegex(s,r"val gutter\s*=")
        self.assertIn("val x = sx(pr[p * 4 + 2]) - r",s)
        self.assertIn("W / cw",s)
        self.assertIn("Navigation overlays must never resize",s)
        self.assertIn("top + cell * step",s)
    def test_arrow_is_property_not_purged_kind(self):
        # The old separate callout kind stays purged; the arrow is now a property
        # of the existing note / text box (MgnArrow on notes, Obj JSON on text boxes).
        for name in ("ReaderActivity.kt","PageScrollView.kt","PdfEngine.kt","Art.kt","Store.kt","SettingsActivity.kt"):
            s=self.text(name)
            self.assertNotRegex(s,r"(?i)callout",name)
            self.assertNotIn("CALLOUT_UI_ENABLED",s)
            self.assertNotIn("MgnCallout",s)
            self.assertNotIn("ic_callout",s)
        self.assertNotIn("Obj.CALLOUT",self.text("Art.kt"))
        self.assertNotIn("Obj.NOTE_ARROW",self.text("Art.kt"))
        e=self.text("PdfEngine.kt")
        self.assertIn('"MgnArrow"',e)
        self.assertIn("fun setArrow(",e)
        # Moving an object moves its arrow geometry too (the old tip stayed behind).
        self.assertIn("o.elbowX += dx",e)
        self.assertIn("ar.tx += dx",e)
        a=self.text("Art.kt")
        # The saved appearance covers the arrow, not just the box.
        self.assertIn("fun drawArrow(",a)
        self.assertIn("r.union(tp[0], tp[1])",a)
        # Annotations can be dragged to another visible page, without a shadow behind them.
        self.assertIn("fun moveAnnotAcross(",e)
        p=self.text("PageScrollView.kt")
        # Elbow handle is hit-tested first (touch order: elbow, then target).
        self.assertIn("dragging = 15; editArrow = ar0.copy()",p)
        self.assertIn("dragging = 16; editArrow = ar0.copy()",p)
        self.assertIn("beginDragFilter(sa.second.id)",p)
        self.assertIn("onMoveAnnotAcross(sa.first, sa.second.id",p)
        r=self.text("ReaderActivity.kt")
        self.assertIn('"Delete arrow"',r)
        self.assertIn('"Add arrow"',r)
        # Objects are still fitted on save.
        self.assertIn("if (o.isText || o.kind == Obj.STAMP) Art.fit(o)",e)
    def test_textbox_arrow_drag_has_no_pdf_ghost(self):
        # Mode-6 move of an arrow host must not drag a screen-crop bitmap: shot()
        # over the box+arrow span carried a rectangle of the PDF page along.
        p=self.text("PageScrollView.kt")
        # Preview copies mirror PdfEngine.moveAnnot: elbow always, target unless pinned.
        h=p[p.index("private fun movedCopy"):p.index("The arrow of an annotation, whichever host")]
        self.assertIn("box.offset(dx, dy)",h)
        self.assertIn("!arrowAnchored",h)
        # Grab: arrow text box snapshots for a live draw; a note's shot is host-only.
        gi=p.index("if (sa.second.movable)")
        g=p[gi:p.index("val pt = toPage(ev.x, ev.y) ?: return false",gi)]
        self.assertIn("o.hasArrow",g)
        self.assertIn("editObj = if (o != null && o.hasArrow) o.copy() else null",g)
        self.assertIn("hostCoverScreenRect(p, sa.second)",g)
        # Draw: the live branch precedes the bitmap in drawSelection's mode-6 case.
        d=p[p.index("private fun drawSelection"):p.index("private val headPaint")]
        self.assertLess(d.index("movedCopy(live, moveDx / scaleOf(p), moveDy / scaleOf(p))"),d.index("canvas.drawBitmap(shot, null, r, null)"))
        # Drop: the live path ghosts the object itself, never the bitmap.
        ui=p.index("private fun ownUp()")
        u=p[ui:p.index("15, 16 -> {",ui)]
        seg=u[u.index("6 -> {"):]
        self.assertIn("startGhost(sa.first, cover, RectF(), null, movedCopy(live, moveDx / s, moveDy / s))",seg)
        # Plain and picture shot paths are preserved.
        self.assertIn("dragShot = shot(whole)",p)
        self.assertIn("dragShot = shot(annotScreenRect(p, sa.second))",p)
        # Note overlay: an anchored arrow stays drawn (tip pinned), never skipped.
        o=p[p.index("private fun drawArrowOverlay"):p.index("private fun drawSelection")]
        self.assertNotIn("ar.anchored) continue",o)
        self.assertIn("arrowPts(an, effAr, effHost)",o)
    def test_other_book_notebooks_open_here(self):
        # The picker offers other books' notebooks ("From other books") and opens
        # them here WITHOUT transferring ownership (no bookKey assignment).
        r=self.text("ReaderActivity.kt")
        s=r[r.index("private fun chooseNotebook"):r.index("fun notebookRowMenu")]
        # Main list filter unchanged; others are the disjoint complement, on-disk, sorted.
        self.assertIn(".filter { mine(it.bookKey) || it.subject || it.bookKey.isBlank() }",s)
        self.assertIn("!mine(nb.bookKey)",s)
        self.assertIn("sortedWith(compareBy",s)
        # use() (this book's own rows) is still the only bookKey assignment.
        self.assertEqual(s.count("nb.bookKey = b.key"),1)
        # openHere: mappings only, then show — subject-notebook pattern.
        h=s[s.index("fun openHere"):s.index("fun make(")]
        self.assertIn("Store.setNotebookFor(c, b.key, nb.id)",h)
        self.assertIn("Store.setNotebookFor(c, b.name, nb.id)",h)
        self.assertIn("showNotebook(nb, then)",h)
        self.assertNotIn("bookKey =",h)
        # Section header, per-book subtitle, and height counting the new rows.
        self.assertIn('"FROM OTHER BOOKS"',s)
        self.assertIn('else "For " + forBook',s)
        self.assertIn("all.size + others.size + 3",s)
        self.assertIn("rowFor(nb, sub, selected) { openHere(nb) }",s)
        self.assertIn("rowFor(nb, sub, selected) { use(nb) }",s)
        # Subject folder suffix on other-book rows: explicit folder, else the book's subject.
        self.assertIn("val folderLabel = notebookFolderLabel(nb)",s)
        self.assertIn("private fun notebookFolderLabel",r)
        self.assertIn("nb.folder.ifBlank",r)
        self.assertIn("Shelf.subjectOf(it, subs, learnedWords, aliases, subjectsOn)",r)
        self.assertIn('" · " + folderLabel',s)
        # Renamed creation row (label only; flow unchanged).
        self.assertNotIn("New book notebook in a subject folder",s)
        self.assertIn('"New notebook in a subject folder…"',s)
    def test_send_targets_include_notebook_tabs(self):
        # Tap-send considers notebooks open as tabs (not just the pane), asks
        # when several are open with the original first, and delivers into
        # the tab's own engine without switching tabs.
        r=self.text("ReaderActivity.kt")
        # Candidates: original (notebookForBook) added before pane/tabs, de-duped by id.
        s=r[r.index("private fun sendTargets"):r.index("private fun ensureTabEngine")]
        self.assertLess(s.index("add(original, paneDoc, false)"),s.index("add(paneNb, paneDoc, false)"))
        self.assertLess(s.index("add(paneNb, paneDoc, false)"),s.index("for (d in tabDocs)"))
        self.assertIn("docs.filter { it.notebookTabId != null && it !== noteDoc }",s)
        self.assertIn("!seen.add(nb.id)",s)
        self.assertIn("lastOpenedNotebook()",s)
        # Resolution: direct only for a single open candidate, original prioritised.
        t=r[r.index("private fun sendToNotebook"):r.index("private fun putInNotebook")]
        self.assertIn("val targets = sendTargets(b)",t)
        self.assertIn("open.singleOrNull()",t)
        self.assertIn("original.id == direct.nb.id",t)
        self.assertIn("showSendTargetPopup(b, targets, text, pic, page, rect)",t)
        # Drag-drop onto the pane is unchanged and never asks.
        self.assertIn("notePages.pointAtScreen",t)
        # Popup iterates the candidates with the original highlighted first.
        p=r[r.index("private fun showSendTargetPopup"):r.index("private fun sendToNotebook")]
        self.assertIn("targets.forEach { t ->",p)
        self.assertIn('"Original · For "',p)
        self.assertIn('"Open in tab · "',p)
        self.assertIn('"Open in pane · "',p)
        self.assertIn("sendToTarget(text, pic, page, rect, t)",p)
        # Tab delivery: background engine open (never startOpen), parked state dropped.
        e=r[r.index("private fun ensureTabEngine"):r.index("private fun sendToTarget")]
        self.assertNotIn("startOpen(d",e)
        self.assertIn("PdfEngine(applicationContext)",e)
        pl=r[r.index("private fun placeInTarget"):r.index("private fun sendToTarget")]
        self.assertIn("d.parked = null",pl)
        self.assertIn("saveDoc(d, force = true, compact = true)",pl)
        self.assertIn("Notebooks.changePages(applicationContext, nb.id",pl)
    def test_notebook_plain_copies(self):
        # Copied text always lands as plain lines (tiny source line, tighter
        # stacking); the Cards choice was removed (SETTINGS_MINIMALIST_PLAN D7),
        # so the reader has no plain/cards branch left. The stored pref key is
        # retained but ignored. Old pieces are untouched: EXCERPT drawing is
        # preserved verbatim in Art.
        st=self.text("Store.kt")
        self.assertIn('getBoolean("notebookPlainCopies", true)',st)
        self.assertIn("fun setNotebookPlainCopies",st)
        r=self.text("ReaderActivity.kt")
        # Source label: page only for the book's own notebook, short book name otherwise.
        s=r[r.index("private fun sourceLabel"):r.index("private fun sendToTarget")]
        self.assertIn("notebookForBook(b)?.id == nb.id",s)
        self.assertIn('"↩ p."',s)
        self.assertIn("substringBefore(' ')",s)
        self.assertNotIn("Image ·",s)
        self.assertNotIn("notebookPlainCopies",r)
        # Landing: always the plain design, for text and pictures alike.
        p=r[r.index("private fun putInNotebook"):r.index("private fun loadMarks")]
        self.assertIn("design = Art.PLAIN_SRC",p)
        self.assertIn("ex, Art.PLAIN_SRC)",p)
        self.assertNotIn("Art.EXCERPT",p)
        # Tighter stacking gap for plain copies, on both delivery paths.
        self.assertIn("private fun sendGap() = 6f",r)
        self.assertIn("nextPlaceFor(e, anchor, est, sendGap())",r)
        self.assertIn("nextPlace(est, sendGap())",r)
        # Drawing: plain source = muted text in the chip rect (no pill); excerpt pill preserved.
        a=self.text("Art.kt")
        self.assertIn("const val PLAIN_SRC = 3",a)
        self.assertIn("fun isPlainSource(o: Obj)",a)
        self.assertIn("if (o.design == EXCERPT)",a)
        chip=a[a.index("private fun drawBackChip"):a.index("fun textInset")]
        self.assertIn("isPlainSource(o)",chip)
        self.assertIn("drawRoundRect(r, CHIP_H / 2f, CHIP_H / 2f, bg)",chip)
        # Pictures: plain copies get the source strip under the image at placement.
        e=self.text("PdfEngine.kt")
        ap=e[e.index("fun addPicture"):e.index("fun moveAnnot")]
        self.assertIn("Art.PLAIN_SRC",ap)
        self.assertIn("Art.CHIP_H + 2f",ap)
        self.assertIn("o.design == Art.PLAIN_SRC) 0f else 0.9f",e)
        # Settings: no copied-text choice anymore (always plain lines).
        sa=self.text("SettingsActivity.kt")
        self.assertNotIn('"Copied text into notebook"',sa)
        self.assertNotIn('arrayOf("Plain lines", "Cards")',sa)
        self.assertNotIn("Store.setNotebookPlainCopies(c, it == 0)",sa)
    def test_underline_look(self):
        # Underlines get Indexium's own appearance (MuPDF's height/16 rule has no
        # width setting): user-chosen defaults 1.41 pt thick at 10 pt text
        # (quad x 1.41/11.6, floor 2/3 pt), centred 2.00 pt below the baseline.
        e=self.text("PdfEngine.kt")
        self.assertIn("private val UNDERLINE_W_SCALE = 1.41f / 11.6f",e)
        self.assertIn("private val UNDERLINE_GAP_PT = 2.0f",e)
        u=e[e.index("private fun upd(a: PDFAnnotation)"):e.index("private fun noteLook")]
        # Applied in upd(), after MuPDF regenerates its appearance, underline only.
        self.assertLess(u.index("a.update()"),u.index("underlineLook(a)"))
        self.assertIn("a.type == PDFAnnotation.TYPE_UNDERLINE",u)
        # The helper: quad-scaled width with the 2/3 pt floor, gap clamped to the quad.
        self.assertIn("Math.max(h * UNDERLINE_W_SCALE, 2f / 3f)",e)
        self.assertIn("UNDERLINE_DESCENT - UNDERLINE_GAP_PT",e)
        self.assertIn("coerceIn(0f, 0.3f)",e)
        lk=e[e.index("private fun underlineLook"):e.index("private fun noteLook")]
        self.assertIn('" RG"',lk)
        self.assertIn('buf.writeLine("S")',lk)
        self.assertNotIn("setBorderWidth",lk)
        # Rect is put at the expanded box before the appearance is set last (writeObj pattern).
        self.assertLess(lk.index("a.setRect(Rect(x0, y0, x1, y1))"),lk.index("a.setAppearance(Rect(0f, 0f, bw, bh)"))
        # Creation still goes through the shared markup path (no new entry points).
        self.assertIn("fun addMarkup(",e)
    def test_arrow_slot_visible_first(self):
        # Note/Box + arrow from selected text lands in view: beside the selection
        # first (inside the visible page rect), page-margin slot only as fallback.
        p=self.text("PageScrollView.kt")
        v=p[p.index("fun visiblePageRect"):p.index("fun linesOf")]
        self.assertIn("toScreen(p, area)",v)
        self.assertIn("intersect(RectF(0f, 0f, width.toFloat(), height.toFloat()))",v)
        # Direct inverse of this page's transform (toPage's nearest-page search misfires
        # at reading zoom in scroll mode, where screen corners sit on neighbouring pages).
        self.assertIn("cr[p * 4] + ((offX + (vx - screenDx) / zoom) - pr[p * 4]) / ps[p]",v)
        self.assertIn("cr[p * 4 + 1] + ((offY + (vy - screenDy) / zoom) - pr[p * 4 + 1]) / ps[p]",v)
        self.assertNotIn("toPage(scr.left",v)
        self.assertIn("r.intersect(area)",v)
        r=self.text("ReaderActivity.kt")
        s=r[r.index("private fun nextArrowSlot"):r.index("private fun nextMarginSlot")]
        # Candidate order: beside -> below -> left -> visible right -> margin fallback.
        self.assertLess(s.index("val beside"),s.index("val below"))
        self.assertLess(s.index("val below"),s.index("val left"))
        self.assertLess(s.index("val left"),s.index("val visRightX"))
        self.assertLess(s.index("val visRightX"),s.index("return nextMarginSlot(page, w, h, cy)"))
        # Box wider than the viewport shrinks to fit (96 pt floor); a 44 pt note never grows.
        self.assertIn("minOf(w, maxOf(96f, vis.right - vis.left))",s)
        # Both arrow creations use it with the selection union rect; old helper kept as fallback.
        self.assertIn("nextArrowSlot(sel.page, 150f, 56f, quadUnion(quads))",r)
        self.assertIn("nextArrowSlot(sel.page, 44f, 44f, quadUnion(quads))",r)
        self.assertIn("private fun nextMarginSlot(",r)
        self.assertIn("private fun quadUnion(",r)
    def test_floating_notebook_tab_conflict(self):
        # Opening a notebook floating while the SAME notebook is open in a tab
        # prompts + highlights the tab (never a second engine / black pane);
        # opening while a previous notebook is closing queues instead of dropping.
        r=self.text("ReaderActivity.kt")
        # Guard: tab check (id or file path) in showNotebook, before any shutNotebook { … }.
        s=r[r.index("private fun showNotebook"):r.index("private fun showNotebookPane")]
        self.assertLess(s.index("tabDocForNotebook(nb)"),s.index("shutNotebook {"))
        self.assertIn("promptNotebookAlreadyInTab(nb, tabDoc, then, page)",s)
        # Second defence: a held engine lock prompts the same way (no black pane behind it).
        self.assertLess(s.index("PdfEngine.notebookOpenElsewhere(nbFile)"),s.index("shutNotebook {"))
        self.assertIn("promptNotebookAlreadyInTab(nb, null, then, page)",s)
        self.assertIn("afterNotebookClosed.add { showNotebook(nb, then, page) }",s)
        self.assertNotIn("try again shortly",s)
        # Prompt: Switch to tab / Revert to floating / Open new notebook… (picker) / Cancel — no “anyway”.
        p=r[r.index("private fun promptNotebookAlreadyInTab"):r.index("private fun showNotebookPane")]
        self.assertIn('"Switch to tab"',p)
        self.assertIn('"Revert to floating"',p)
        self.assertIn('"Open new notebook…"',p)
        self.assertIn("chooseNotebook(b, null)",p)
        self.assertNotIn("Open here anyway",r)
        self.assertIn("highlightNotebookTab(tabDoc)",p)
        # Revert: save the tab, close it, then open floating — in that order.
        rv=p[p.index("private fun revertNotebookTabToFloating"):]
        self.assertLess(rv.index("saveDoc(tabDoc, force = true)"),rv.index("closeTab(tabDoc)"))
        self.assertLess(rv.index("closeTab(tabDoc)"),rv.index("showNotebook(nb, then, page)"))
        # Highlight plumbing in renderTabs.
        t=r[r.index("private fun renderTabs"):r.index("private fun tabMenu")]
        self.assertIn("highlightedTabId",t)
        # Closing queue: shutNotebook enqueues while closing; both exits drain.
        sh=r[r.index("private fun shutNotebook"):r.index("private fun closeNotebook")]
        self.assertIn("afterNotebookClosed.add(then)",sh)
        self.assertEqual(sh.count("drainAfterNotebookClosed()"),2)
        # Force-tail: a forced send to a tab-open notebook delivers to the tab.
        sd=r[r.index("private fun sendToNotebook"):r.index("private fun putInNotebook")]
        self.assertIn("tabDocForNotebook(it)",sd)
        self.assertIn("SendTarget(tabNb, tabDoc, true)",sd)
        # Engine safety net: bounded lock wait, never an indefinite acquire; lock-busy probe for the guard.
        e=self.text("PdfEngine.kt")
        self.assertIn("tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS)",e)
        self.assertNotIn("lock.acquire()",e)
        self.assertIn("fun notebookOpenElsewhere(source: File): Boolean",e)
        self.assertIn("lock.availablePermits() <= 0",e)
    def test_rotation_geometry(self):
        s=self.text("ReaderActivity.kt")
        r=s[s.index("override fun onConfigurationChanged"):s.index("override fun onTrimMemory")]
        self.assertIn("applyBarGeometry()",r)
        self.assertIn("OnGlobalLayoutListener",r)
        self.assertNotIn("closePanel()",r)
        self.assertIn("bottomBar.animate().cancel()",r)
    def test_save_barrier(self):
        s=self.text("ReaderActivity.kt")
        r=s[s.index("private fun saveDoc("):s.index("private fun saveProblem")]
        self.assertIn("d.saveWaiters.add(done)",r)
        self.assertIn("e.pendingEdits",r)
        self.assertIn("if (d.saveAgain || e.dirty || e.pendingEdits",r)
        self.assertNotIn("done?.invoke(err)",r)
        self.assertIn("waiters.forEach { it(err) }",r)
        e=self.text("PdfEngine.kt")
        self.assertNotIn("Job(if (first)",e)
        self.assertIn("mutationCount.incrementAndGet()",e)
        self.assertIn("finally { mutationCount.decrementAndGet() }",e)
        self.assertIn("saveAndClose",e)
    def test_snapshot_export(self):
        # No Export-PDF-copy flow any more (notebooks autosave and sync to the
        # chosen folder); Share PDF still snapshots through the verified writer.
        s=self.text("ReaderActivity.kt")
        self.assertNotIn("pendingNotebookExport",s)
        self.assertNotIn("Export PDF copy",s)
        self.assertIn("e.snapshotSaved",s)
        n=self.text("Notebooks.kt")
        self.assertIn("fun writeVerified",n)
        self.assertIn('MessageDigest.getInstance("SHA-256")',n)
        self.assertIn("publicExecutor",n)
        self.assertIn("snapshotClosed",n)
    def test_atomic_full_save_and_close(self):
        s=self.text("PdfEngine.kt")
        self.assertIn("Os.rename(tmp.absolutePath,notebook.absolutePath)",s)
        self.assertIn("Notebooks.verifyPdf(tmp)",s)
        self.assertIn("notebookLock?.release()",s)
        self.assertIn("notebookLocks.computeIfAbsent",s)
        r=self.text("ReaderActivity.kt")
        self.assertIn("e.saveAndClose(d.notebookId)",r)
        self.assertIn("e.close { closed() }",r)
        self.assertIn("effectiveCompact",s)
        self.assertIn("shouldCompactNotebook",s)
        self.assertIn("fun sweepStale",self.text("Notebooks.kt"))
        self.assertIn("syncDue",r)
    def test_quick_saves_keep_earlier_ones(self):
        # MuPDF asks to cut the file back to its opened length before each incremental save.
        # Doing so deleted every earlier save of the session.
        e=self.text("PdfEngine.kt")
        st=e[e.index("private class FdStream"):]
        self.assertIn("override fun truncate() { pos = Os.fstat(fd).st_size }",st)
        self.assertNotIn("Os.ftruncate",st)
        # A quick save that fails halfway leaves the file at its old length.
        self.assertIn("Os.ftruncate(fd.fileDescriptor, before)",e)
    def test_picked_books_are_saved_in_place(self):
        # The Library opens books through an intent too. Treating them as guests kept their notes in
        # a private copy while the book itself never changed.
        r=self.text("ReaderActivity.kt"); s=self.text("Store.kt")
        o=r[r.index("private fun startOpen"):r.index("private fun onOpened")]
        self.assertLess(o.index("if (writable) d.fromView = false"),o.index("Files.workingCopy("))
        self.assertIn("Files.putBackWorkingCopy(this, origUri)",o)
        self.assertIn("isWritePermission",s)
        self.assertIn("FLAG_SUPPORTS_WRITE",s)
        # A copy with notes in it is not thrown away.
        self.assertIn("&& untouched) it.delete()",s)
    def test_full_save_reopen_cannot_brick_document(self):
        # Regression (Full-bio-129443.pdf log): opening fell back to the cache copy because
        # /proc/self/fd/N was permission-denied, the damaged file was repaired and written back,
        # then fullSave reopened via /proc/self/fd again AFTER destroying the live Document. The
        # reopen failed the same way, leaving the engine pointing at a destroyed Document, so every
        # later job (draw/text/delete/outline) failed with "cannot use already destroyed Document".
        e=self.text("PdfEngine.kt")
        fs=e[e.index("private fun fullSave"):e.index("private fun openAfterSave")]
        # The replacement is opened before the old document is destroyed, and swapped in only then.
        self.assertLess(fs.index("openAfterSave("),fs.index("oldDoc?.destroy()"))
        # A failed reopen keeps the live document instead of propagating a bricked state.
        self.assertIn("keeping the open document",fs)
        h=e[e.index("private fun openAfterSave"):e.index("/** The open file as a stream")]
        # /proc/self/fd is retried only when it worked at open time (openedInPlace)…
        self.assertIn("u.scheme == \"content\" && openedInPlace",h)
        self.assertIn('"/proc/self/fd/" + newFd.fd',h)
        self.assertIn("reopen in place failed, reopening the saved copy from the cache",h)
        # …otherwise (and as fallback) the just-saved tmp becomes the cache copy the doc opens from.
        self.assertIn("repacked-",h)
        self.assertIn("tmp.renameTo(f)",h)
        self.assertIn("reopen from a fresh copy failed",h)
        # The cache copy is deleted with the engine, after its document is destroyed.
        q=e[e.index("private inner class QuitJob"):]
        self.assertLess(q.index("doc?.destroy()"),q.index("repackedCopy?.delete()"))
        # copyOnce must not serve a same-size stale copy: its cache name carries size+modified
        # (from Files.Meta), and a successful full save purges this URI's cached provider copies.
        co=e[e.index("private fun copyOnce"):e.index("/* ---------- pages (worker only) ---------- */")]
        self.assertIn('"-" + meta.size + "-" + meta.modified',co)
        self.assertIn("it.name.startsWith(stale)",fs)
        st=self.text("Store.kt")
        self.assertIn("val modified: Long = -1L",st)
        self.assertIn('"last_modified"',st)
        # Shelf.prepare (covers/metadata) had the same /proc-only open: copy fallback there too.
        sh=self.text("Shelf.kt")
        prep=sh[sh.index("fun prepare("):sh.index("/** Outline (contents) titles")]
        self.assertLess(prep.index('"/proc/self/fd/"'),prep.index("createTempFile"))
        self.assertIn("copy?.delete()",prep)
    def test_annotation_gesture_navigation_handoff(self):
        s=self.text("PageScrollView.kt")
        self.assertIn("private var annotationGesture = false",s)
        self.assertIn("private var suppressGestureTap = false",s)
        self.assertIn("annotationGesture && !multiTouch",s)
        self.assertIn("// Always feed the full pointer sequence to both detectors.",s)
        touch=s[s.index("override fun onTouchEvent(ev: MotionEvent): Boolean {"):s.index("/** The notes known for a page")]
        self.assertIn("scales.onTouchEvent(ev)",touch)
        self.assertIn("gestures.onTouchEvent(ev)",touch)
        self.assertNotIn("ownMove(ev); return true",touch)

    def test_annotation_preview_text_is_bounded(self):
        s=self.text("ReaderActivity.kt")
        self.assertIn("val textLimit = maxOf(Ui.dp(c, 64f), (h * 0.3f).toInt())",s)
        self.assertIn("View.MeasureSpec.AT_MOST",s)
        self.assertIn("FrameLayout.LayoutParams(w, h)",s)
        self.assertNotIn("frame.post {",s[s.index("private fun showViewer"):s.index("private fun savePicture")])

    def test_notebook_ui_redesign(self):
        # Reimagined notebook UI: one bar inside the pane, book bar never swaps,
        # no Type button (Settings governs typing), add-page in the lower bar,
        # conditional hide button, trimmed menu, storage folder in Settings.
        r=self.text("ReaderActivity.kt")
        self.assertNotIn("notebookTop",r)
        self.assertIn("bookTop.visibility = View.VISIBLE",r)
        self.assertIn("bookTop = top",r)
        pane=r[r.index("private fun buildNotebookPane()"):r.index("private fun placeNotebookPane()")]
        self.assertIn("setOnClickListener { switchNotebook() }",pane)
        self.assertIn("nbHideBtn.visibility = if (!noteFloat) View.VISIBLE else View.GONE",r)
        self.assertIn('"Close notebook"',pane)
        self.assertIn("Add page after current page",pane)
        self.assertNotIn('"Resize',pane)
        self.assertNotIn("noteTypeButton",r)
        self.assertNotIn("updateNotebookTyping",r)
        self.assertIn("!Store.directTyping(this)",r)
        self.assertIn("private fun activateNotebook()",r)
        self.assertIn("if (have.opened) { activateNotebook(); then?.invoke() }",r)
        self.assertIn("background = Ui.round(Ui.PANEL, Ui.dpf(c, 16f), Ui.dp(c, 1f), Ui.LINE)",r)
        self.assertIn("android.view.ViewOutlineProvider.BACKGROUND",r)
        self.assertIn("clipToOutline = true",r)
        self.assertIn("val edge = Ui.dpf(this, 12f)",r)
        self.assertIn("Choose a notebook for this book",r)
        self.assertIn("Current notebook",r)
        self.assertIn("Create notebook in subject…",r)
        self.assertIn("Delete notebook…",r)
        self.assertIn("Notebook settings",r)
        self.assertNotIn("Search in notebook",r)
        self.assertIn("Open in main tab",r)
        self.assertIn("showSendTargetPopup",r)
        self.assertIn("notebookTabId",r)
        self.assertIn("notebookSelectFirstTap",self.text("PageScrollView.kt"))
        self.assertIn("!notebookSelectFirstTap && an != null",self.text("PageScrollView.kt"))
        self.assertIn("!notebookSelectFirstTap && !readOnly",self.text("PageScrollView.kt"))
        self.assertIn("notebookSelectFirstTap && !readOnly && tool == Tool.NONE",self.text("PageScrollView.kt"))
        self.assertIn("notePages.notebookSelectFirstTap = true",r)
        self.assertIn("pages !== notePages && !((an.isNote",r)
        self.assertNotIn("(this session)",r)
        self.assertNotIn("Save & close",r)
        self.assertIn("private fun deleteNotebook(nb: Store.Notebook)",r)
        self.assertIn("private object NotebookMotion",r)
        self.assertNotIn("fun dock(",r)
        self.assertIn("android.provider.Settings.Global.ANIMATOR_DURATION_SCALE",r)
        panel=r[r.index("private fun openPanel("):r.index("private fun closePanel()")]
        self.assertNotIn("hideNotebook",panel)
        self.assertIn("panel.bringToFront()",panel)
        self.assertIn("panel.translationZ = Ui.dpf(this, 12f)",panel)
        self.assertIn("if (notesOpen()) { hideNotebook(); return }",r)
        self.assertIn("PLACE_BOTTOM",r)
        self.assertIn("ic_place_below",r)  # placement is a header icon now, not menu text
        st=self.text("Store.kt")
        self.assertIn("fun notebookPlacement",st)
        self.assertIn("fun dockBottomHeight",st)
        menu=r[r.index("private fun notebookMenu("):r.index("private fun deleteNotebook(")]
        self.assertNotIn("Layout…",menu)
        self.assertNotIn("Contents / Notes panel",menu)
        self.assertNotIn("Choose SD card",menu)
        self.assertIn("widthPixels >= Ui.dp(this, 480f)",r)  # placement cycle/picker skip dock-right on phones
        self.assertIn('"Paste pages…"',menu)
        self.assertIn('"Pages…"',menu)
        self.assertNotIn('"Dock below"',menu)
        self.assertNotIn('"Float over book"',menu)
        s=self.text("SettingsActivity.kt")
        self.assertIn("private fun notebookCard()",s)
        self.assertIn("ACTION_OPEN_DOCUMENT_TREE",s)
        self.assertIn("fun dropMarksFor(ctx: Context, id: String)",self.text("Store.kt"))

    def test_annotation_colours_live_on_the_tool_strip(self):
        # Colours are edited in the reader: tap the selected dot again (or hold any dot)
        # opens the picker with instant apply. Settings carries no colour editing,
        # colour sets or colour names anymore (user decision, ANNOTATION_COLORS_PLAN §0).
        s=self.text("SettingsActivity.kt")
        # Minimalist Settings: no annotation-tools card — one muted footnote on Home.
        self.assertEqual(s.count("private fun annotationToolsSection()"),0)
        self.assertIn("Annotation colours are set on the reader's tool strip.",s)
        self.assertNotIn("Colours are edited in the reader",s)
        self.assertNotIn("Save as favourite",s)
        self.assertNotIn("Colour sets",s)
        self.assertNotIn("private fun setChip(",s)
        self.assertNotIn("private fun saveFavourite(",s)
        r=self.text("ReaderActivity.kt")
        self.assertIn("private fun editSlotColour(i: Int, applyToSelection: Boolean = false)",r)
        self.assertIn("applyOnSwatch = true",r)
        self.assertIn("if (enabled && i == sel && !useCustom) { editSlotColour(i); return@setOnClickListener }",r)
        self.assertIn("setOnLongClickListener { editSlotColour(i); true }",r)
        self.assertIn("Store.setColours(c, all)",r)
        sh=self.text("Sheets.kt")
        self.assertIn("applyOnSwatch: Boolean = false",sh)
        self.assertIn("if (applyOnSwatch) { finish(chosen); dlg?.dismiss() }",sh)

    def test_settings_single_build_and_tools_save(self):
        # Minimalist Settings (SETTINGS_MINIMALIST_PLAN): Home menu + subpages in
        # one Activity; opening from a notebook opens the Notebooks subpage
        # directly instead of scrolling/flashing a buried card.
        s=self.text("SettingsActivity.kt")
        self.assertEqual(s.count("private fun build()"),1)
        self.assertIn("private fun showHome()",s)
        self.assertIn("private fun showSection(",s)
        self.assertIn('showSection("notebooks")',s)
        self.assertNotIn("smoothScrollTo",s)
        self.assertNotIn("notebookScrolled",s)
        self.assertNotIn("scrollToNotebooks",s)
        self.assertNotIn("restoreScrollY",s)
        self.assertIn('"Page colour for new PDFs"',s)
        self.assertIn("Store.setDefaultColour(c, it)",s)
        self.assertIn("Store.largeFolderText(c)",s)
        self.assertNotIn("Long-press text:",s)
        # Reading is one card (no loose controls, no section header).
        r=s[s.index("private fun readingSection()"):s.index("private fun toolsSection()")]
        self.assertNotIn('header("',r)
        self.assertIn('arrayOf("Horizontal (bottom)", "Vertical (right edge)")',r)
        self.assertIn('"Layout for new PDFs"',r)
        # Side-margin annotation markers were removed entirely.
        self.assertNotIn("Annotation margin markers",r)
        self.assertNotIn("Store.setMarginMarkers(c, it)",r)
        # No bottom-bar size option: Standard is the only size (no preference).
        self.assertNotIn("Bottom bar size",r)
        self.assertNotIn("toolDockSize",self.text("Store.kt"))
        self.assertNotIn("toolDockSize",self.text("ReaderActivity.kt"))
        self.assertIn("private fun sliderRowDp() = 46f",self.text("ReaderActivity.kt"))
        # Customize Tools: Done persists all three surfaces; Cancel discards.
        t=self.text("Tools.kt")
        self.assertIn("bar.save(c, bar.cur); text.save(c, text.cur); empty.save(c, empty.cur)",t)
        self.assertIn('"Cancel"',t)
        # Dead arranger removed.
        self.assertNotIn("fun arrange(",self.text("Sheets.kt"))

    def test_settings_minimalist_home(self):
        # SETTINGS_MINIMALIST_PLAN: Home = theme segment + 5 nav rows + footnote;
        # every section control from the old single scroll survives on exactly
        # one subpage (D7/D8 cuts excepted); no section headers anywhere.
        s=self.text("SettingsActivity.kt")
        self.assertIn("private fun navRow(",s)
        for dest in ("reading","notebooks","tools","library","about"):
            self.assertIn('showSection("%s")'%dest,s)
        self.assertIn('arrayOf("Light", "Dark", "System")',s)  # theme stays inline on Home
        self.assertIn("Annotation colours are set on the reader's tool strip.",s)
        self.assertNotIn('header("',s)
        self.assertNotIn("annotationToolsSection",s)
        self.assertNotIn("appearanceSection",s)
        self.assertNotIn("diagnosticsSection",s)
        self.assertNotIn("developerSection",s)
        self.assertNotIn("libraryDisplaySection",s)
        # Every preserved setter still present in Settings.
        for setter in ("Store.setThemeMode(c, it)","Store.setSliderVertical(c, it == 1)","Store.setToolDockPos(c, it)",
                       "Store.setDefaultLayout(c, it)","Store.setDefaultColour(c, it)","Store.setHideBars(c, it)",
                       "Store.setKeepScreenOn(c, it)","Store.setNotebookAutoHide(c, it)","Store.setDirectTyping(c, it)",
                       "Store.setPaper(c, it)","Store.setSubjectNotebooks(c, it == 1)","Store.setAutoScan(c, it)",
                       "Store.setSubjectsOn(c, it)","Store.setInitialRenderBatch(c, batches[it])","Store.setAutoSave(c, it)",
                       "Store.setLargeFolderText(c, it)","Store.setLibraryList(c, it)","Store.setFloatingCapture(c, it)"):
            self.assertIn(setter,s)
        # Tools: reset-capture row only while floating capture is on.
        t=s[s.index("private fun toolsSection()"):s.index("private fun librarySection()")]
        self.assertIn("if (Store.floatingCapture(c))",t)
        self.assertIn('"Reset capture button position"',t)
        # D8: paper is Plain/Lined only; a stored dotted/squared reads as lined.
        self.assertIn('val PAPERS = listOf("Plain", "Lined")',self.text("Notebooks.kt"))
        self.assertIn('getInt("paper", 1).coerceIn(0, 1)',self.text("Store.kt"))
        # Back behaviour: subpage -> Home, Home -> finish.
        self.assertIn("if (section != null) showHome() else finish()",s)
        self.assertIn("override fun onBackPressed()",s)

    def test_settings_balance(self):
        # SETTINGS_BALANCE_PLAN: minimalist navigation kept, information restored.
        s=self.text("SettingsActivity.kt")
        # Home rows are icon-led (label over summary).
        self.assertIn("private fun navRow(label: String, summary: String, icon: Int",s)
        for ic in ("ic_outline","ic_notebook","ic_settings","ic_library","ic_launcher"):
            self.assertIn(ic,s)
        self.assertIn('"Scan on" else "Scan off"',s)
        # Restored labels/hints (§3.2).
        self.assertIn('"App theme"',s)
        self.assertIn("System follows your device light/dark setting.",s)
        self.assertIn('arrayOf("Horizontal (bottom)", "Vertical (right edge)")',s)
        self.assertIn('"Tool dock position"',s)
        self.assertIn('"Layout for new PDFs"',s)
        self.assertIn('"Page colour for new PDFs"',s)
        self.assertIn('"Hide floating Notebook when touching main PDF"',s)
        self.assertIn("A docked notebook always shows its",s)
        self.assertIn("Pages prepared when a PDF first opens.",s)
        self.assertIn('"Library display"',s)
        # Tools overview counts line inside the Tools subpage.
        t=s[s.index("private fun toolsSection()"):s.index("private fun librarySection()")]
        self.assertIn("Long-press text: ",t)
        self.assertIn("Empty space: ",t)
        # Still no section headers / single scroll.
        self.assertNotIn('header("',s)

    def test_annotation_colours_phase2(self):
        st=self.text("Store.kt")
        self.assertIn("fun toolCustomColour(",st)
        self.assertIn("fun toolUseCustom(",st)
        self.assertIn("class MarkerStyle(",st)
        self.assertIn("class NoteStyle(",st)
        self.assertIn("fun recentColours(",st)
        self.assertIn("fun favouriteColours(",st)
        self.assertIn('o.optInt("rgb", 0)',st)
        r=self.text("ReaderActivity.kt")
        self.assertIn("private fun editCustomColour(key: String)",r)
        self.assertIn("Store.toolUseCustom(this, tool)",r)
        self.assertIn("private fun markerStyleChip(",r)
        self.assertIn("private fun noteStyleChip(",r)
        self.assertIn("Store.setMarkerStyles(c, l.takeLast(6))",r)
        self.assertIn("Store.setNoteStyles(c, l.takeLast(6))",r)
        self.assertIn("editColour = { i -> editSlotColour(i, true) }",r)
        sh=self.text("Sheets.kt")
        self.assertIn("Store.favouriteColours(c)",sh)
        self.assertIn("Store.recentColours(c)",sh)
        np=self.text("NotePopover.kt")
        self.assertIn("val editColour: ((Int) -> Unit)? = null",np)
        self.assertIn("selColourIdx",np)

    def test_subject_intelligence_phase1(self):
        # Subject classification: prepare() harvests metadata + outline titles + a first-pages
        # text sample into Book.meta (marked sections, weighted 3/2/1); classifyScored accepts a
        # built-in subject only confidently and reports why; words learned from hand-placed books
        # persist in Store.learnedWords. Manual subjects always win (subjectOf unchanged).
        sh=self.text("Shelf.kt")
        self.assertIn("const val META_MARK",sh)
        self.assertIn("outlineTitles(d)",sh)
        self.assertIn("sampleText(d)",sh)
        self.assertIn("toStructuredText",sh)
        self.assertIn("class Scored(",sh)
        self.assertIn("fun classifyScored(",sh)
        self.assertIn("best.score >= 2.0",sh)
        self.assertIn("fun learnFromManual(",sh)
        self.assertIn("Store.setLearnedWords(ctx, learned)",sh)
        st=self.text("Store.kt")
        self.assertIn("fun learnedWords(",st)
        self.assertIn("fun setLearnedWords(",st)
        lib=self.text("LibraryActivity.kt")
        self.assertIn("b.meta.startsWith(Shelf.META_MARK)",lib)
        self.assertIn("Shelf.learnFromManual(this, b)",lib)
        self.assertIn("Shelf.subjectScored(b,",lib)
        self.assertIn("Store.learnedWords(this)",lib)
        # Perf pass (the harvest/classify above made the Library slow): one shared split
        # regex, binary-search prefix matching over sorted unique tokens, a per-book
        # subjectOf cache, the text sample skipped when name+metadata+contents already
        # classify confidently, and harvested metas written in one debounced putAll batch
        # instead of a full books-JSON rewrite per book.
        self.assertIn("val WORD_SPLIT = Regex(",sh)
        self.assertIn("prefixHit(sec.uniq, k)",sh)
        self.assertIn("subjectCache",sh)
        self.assertIn("classifyScored(probe, Store.subjects(ctx), Store.learnedWords(ctx)).score >= 2.0",sh)
        self.assertIn("pendingMeta",lib)
        self.assertIn("subjectsBanner(hsDone, hsTotal)",lib)
        self.assertIn("fun pendingHarvest()",lib)
        self.assertIn("preparedKeys.add(x.key)",lib)
        self.assertIn('"Rename…"',lib)
        self.assertIn("fun renameSubject(",lib)
        self.assertIn("Store.setLearnedWords(c, lw)",lib)
        self.assertIn("fun subjectAliases(",st)
        self.assertIn("fun renameBook(",st)
        self.assertIn("fun canonicalSubject(",sh)
        self.assertIn("fun renameBuiltinSubject(",lib)
        self.assertIn("fun renameBookDialog(",lib)
        self.assertIn('"Rename PDF"',lib)
        self.assertIn("fun subjectsOn(",st)
        self.assertIn("fun notebookStorageAsked(",st)
        self.assertIn("val harvesting = Store.subjectsOn(ctx)",sh)
        self.assertIn("fun subjectsPromptCard(",lib)
        self.assertIn('"Sort PDFs by subject automatically"',self.text("SettingsActivity.kt"))
        self.assertIn("REQ_NB_STORAGE",r)
        self.assertIn('"Where should notebooks be saved?"',r)
        self.assertIn('"Indexium\'s folder"',r)
        self.assertNotIn('"This device"',r)
        self.assertIn("Store.putAll(this, ArrayList(pendingMeta))",lib)
        self.assertNotIn('+ "% read"',lib)
        self.assertNotIn("frac * 100",lib)
        # Perf pass 2 (startup/close slowness): staged harvesting skips outline+text when
        # name+metadata already classify confidently; Reader onPause writes books in one
        # putAll; harvest completions skip view-tree work while the Library is paused.
        self.assertIn("classifyScored(Files.prettyName(b.name)",sh)
        r=self.text("ReaderActivity.kt")
        self.assertIn("Store.putAll(this, pauseBooks)",r)
        self.assertIn("val hadCover = cover.exists()",lib)
        self.assertIn("resumed && !hadCover",lib)
        self.assertNotIn("x.meta = words; Store.put(this, x)",lib)

    def test_panel_navigation_closes_in_wide(self):
        # Selecting a chapter (Contents), page (Pages grid) or note jumps via jumpTo(),
        # which must close the panel in landscape/wide too — not only when !isWide().
        r=self.text("ReaderActivity.kt")
        j=r[r.index("private fun jumpTo(page: Int)"):r.index("private fun showOutline(")]
        self.assertIn("pages.goToPage(page)",j)
        self.assertIn("closePanel()",j)
        self.assertNotIn("isWide()",j)

    def test_floating_capture_button(self):
        # Settings › Tools switch activates a draggable capture button over the page;
        # tap runs the existing capture(), drag persists the spot as root fractions.
        st=self.text("Store.kt")
        self.assertIn("fun floatingCapture(ctx: Context)",st)
        self.assertIn("fun setFloatingCapture(ctx: Context",st)
        self.assertIn("fun captureBtnX(ctx: Context)",st)
        self.assertIn("fun setCaptureBtnPosition(ctx: Context",st)
        s=self.text("SettingsActivity.kt")
        self.assertIn('"Floating capture button"',s)
        self.assertIn("Store.setFloatingCapture(c, it)",s)
        self.assertIn('"Reset capture button position"',s)
        r=self.text("ReaderActivity.kt")
        f=r[r.index("private fun buildFloatingCapture()"):r.index("/* ---------- Capture ---------- */")]
        self.assertIn('contentDescription = "Capture"',f)
        self.assertIn("capture()",f)
        self.assertIn("Store.setCaptureBtnPosition(c, v.translationX / w, v.translationY / h)",f)
        self.assertIn("private fun placeFloatingCapture()",f)
        self.assertIn("private fun refreshFloatingCapture()",f)
        self.assertIn("refreshFloatingCapture()",r[r.index("override fun onResume()"):r.index("/* ---------- building the screen ---------- */")])
        # The highlighter bottom-bar button is untouched by this change.
        self.assertIn('"highlighter"',st[st.index("val BAR_DEFAULT"):st.index("\n",st.index("val BAR_DEFAULT"))])

    def test_pages_editor_copy_out_only(self):
        # Pages editor: selection copy-out (Extract / Copy / paste into Notebook).
        # Collections were omitted (ambiguous next to notebooks), so no code path
        # for them remains. No Cut, no voice, and no code path in the editor
        # writes to any book or pastes into an existing book; the notebook-scoped
        # Delete/Paste/Drag rewrite the notebook's own file only (mutateNotebook).
        po=self.text("PageOps.kt")
        self.assertIn("object PageOps",po)
        self.assertNotIn("object Collections",po)
        self.assertIn("Notebooks.verifyPdf(tmp)",po)
        self.assertIn("android.system.Os.rename(tmp.absolutePath, out.absolutePath)",po)
        self.assertNotIn('File(ctx.filesDir, "collections")',po)
        self.assertNotIn("deletePage(",po)
        st=self.text("Store.kt")
        self.assertNotIn("class Collection(",st)
        self.assertNotIn("putCollection",st)
        self.assertIn('"/notebook-pdfs/"',st)  # notebook working copies are not Library books (Notebooks.dir)
        self.assertIn('"pages"',st[st.index("val BAR_ITEMS"):st.index("\n",st.index("val BAR_ITEMS"))])
        self.assertIn('"pages" -> "Pages"',st)
        self.assertIn('"pages" -> R.drawable.ic_pages',st)
        self.assertNotIn('"listen"',st)
        r=self.text("ReaderActivity.kt")
        self.assertIn("REQ_PAGE_EXPORT = 35",r)
        self.assertIn("pagesSelecting",r)
        self.assertIn("pageSelection",r)
        self.assertIn("exportPagesFromUri",r)
        self.assertIn("Notebooks.appendSourcePages(",r)
        self.assertNotIn("Collections.addPages(",r)
        self.assertNotIn("To collection",r)
        # Chapter extraction lives in Pages: Contents long-press only hands the
        # chapter to the Pages selection, and Pages' Extract opens the contents picker.
        self.assertIn("Select chapter pages in Pages",r)
        self.assertIn("fun showChapterPicker",r)
        self.assertIn('"pages" -> { pagesSelecting = true; openPanel(P_PAGES) }',r)
        self.assertIn("fun mutateNotebook",r)
        self.assertIn("fun deleteSelectedPages",r)
        self.assertIn("A notebook keeps at least one page",r)
        self.assertIn("fun rebuild(",po)
        self.assertNotIn('"listen"',r)
        e=self.text("PdfEngine.kt")
        self.assertIn("fun exportPagesFromUri(",e)
        l=self.text("LibraryActivity.kt")
        self.assertNotIn("T_COLLECTIONS",l)
        self.assertIn("T_NOTEBOOKS",l[l.index("private val TAB_ORDER"):l.index("\n",l.index("private val TAB_ORDER"))])
        self.assertNotIn("showCollections",l)
        self.assertNotIn("REQ_COLLECTION_SHARE",l)
        man=(D.parents[3]/"AndroidManifest.xml").read_text()
        self.assertNotIn("INTERNET",man)

    def test_feedback_option_opens_webpage(self):
        # Settings › About Feedback row prompts, then opens the webpage
        # #feedback section in the browser; the app stays offline
        # (no INTERNET permission is ever added for this).
        s=self.text("SettingsActivity.kt")
        self.assertIn('"Feedback"',s)
        self.assertIn("R.drawable.ic_n_comment",s)
        self.assertIn("promptFeedbackBrowser()",s)
        self.assertIn("https://indexium-reader.github.io/#feedback",s)
        self.assertIn("Intent.ACTION_VIEW",s)
        self.assertIn('"Open browser"',s)
        self.assertIn("No app can open this link",s)
        man=(D.parents[3]/"AndroidManifest.xml").read_text()
        self.assertNotIn("android.permission.INTERNET",man)

    def test_about_and_developer_sections(self):
        # Balanced About (SETTINGS_BALANCE_PLAN §3.3): identity line, the
        # rearranged byline sentence, then Feedback / Licence / Source code /
        # Website / Releases / Copy version & device info / Diagnostics.
        # The legal text still lives only in the licence dialog.
        s=self.text("SettingsActivity.kt")
        self.assertNotIn("private fun developerSection()",s)
        self.assertNotIn('header("DEVELOPER")',s)
        self.assertNotIn('header("ABOUT")',s)
        # Rearranged byline (what -> builder -> audience), verbatim wording.
        self.assertIn("An independent, free & open-source project (AGPL-3.0), built by a user, enthusiast and educator — for readers, students and teachers everywhere.",s)
        self.assertIn("by Faisol Kabir",s)
        self.assertNotIn('"Indexium Reader project by Faisol Kabir"',s)
        # Source/website/releases/licence URLs all present (balance restored
        # the Website + Releases rows and the visible copy-version row).
        for u in ("https://github.com/indexium-reader/indexium\"",
                  "https://indexium-reader.github.io/\"",
                  "https://github.com/indexium-reader/indexium/releases",
                  "https://github.com/indexium-reader/indexium/blob/main/COPYING"):
            self.assertIn(u,s)
        self.assertIn('"Website"',s)
        self.assertIn('"Releases"',s)
        self.assertIn('"Copy version & device info"',s)
        self.assertNotIn('"Copy version info"',s)
        self.assertIn("copyDiagnostics()",s)
        self.assertIn("ClipboardManager",s)
        self.assertIn("openBrowser(",s)
        # No repeats: the legal/MuPDF text lives only in the licence dialog;
        # About carries versionCode display but not the old legal sentence.
        self.assertIn("Built on MuPDF 1.28.5",s)
        self.assertNotIn("built on MuPDF. Licence: GNU AGPL 3.0. If you give this app to anyone, you must also give them its full source code.",s)
        self.assertIn("longVersionCode",s)
        self.assertIn('"Licence (GNU AGPL 3.0)"',s)
        self.assertEqual(s.count('"Source code"'),1)
        about=s[s.index("private fun aboutSection()"):s.index("private fun versionNameCode()")]
        self.assertIn('"Feedback"',about)
        self.assertIn('"Source code"',about)
        self.assertIn('"Website"',about)
        self.assertIn('"Releases"',about)
        self.assertIn('"Copy version & device info"',about)
        self.assertIn('"Diagnostics"',about)
        self.assertIn("ic_view",about)
        self.assertIn("by Faisol Kabir",about)
        # About is shown larger: 48dp icon, 21sp name, 17sp rows (aboutRow).
        self.assertIn("Ui.dp(c, 48f), Ui.dp(c, 48f)",about)
        self.assertIn('Ui.text(c, "Indexium", 21f',about)
        self.assertIn("private fun aboutRow(",s)
        self.assertIn("textSize = 17f",s)
        # Still offline: no INTERNET permission was added for any link.
        man=(D.parents[3]/"AndroidManifest.xml").read_text()
        self.assertNotIn("android.permission.INTERNET",man)

    def test_text_menu_has_no_share_or_capture(self):
        # User decision: the highlighting (text-selection) menu carries no Share-text
        # or Capture entries. Capture stays in the bar/More, empty-place menu and on
        # the floating button; sharing stays in Notes/capture actions.
        st=self.text("Store.kt")
        seg=st[st.index("val TEXT_ITEMS"):st.index("\n",st.index("val TEXT_ITEMS"))]
        self.assertNotIn('"share"',seg)
        self.assertNotIn('"capture"',seg)
        self.assertIn('"capture"',st[st.index("val BAR_ITEMS"):st.index("\n",st.index("val BAR_ITEMS"))])
        self.assertIn('"capture"',st[st.index("val EMPTY_ITEMS"):st.index("\n",st.index("val EMPTY_ITEMS"))])
        r=self.text("ReaderActivity.kt")
        self.assertNotIn("capture(pages.selectionRect())",r)
        self.assertNotIn("shareText(this, pages.selectionText()",r)
        self.assertNotIn('"share" -> barIcon(R.drawable.ic_share_w) { v -> textAction(id, v) }',r)

    def test_modern_android_scan_permissions(self):
        # READ_MEDIA_DOCUMENTS is not a real Android permission (requesting it is an
        # instant deny). READ_EXTERNAL_STORAGE shows other apps' PDFs only up to
        # Android 10 (with legacy storage); Android 11+ needs all-files access.
        man=(D.parents[3]/"AndroidManifest.xml").read_text()
        self.assertNotIn("READ_MEDIA_DOCUMENTS",man)
        self.assertIn('READ_EXTERNAL_STORAGE" android:maxSdkVersion="32"',man)
        lib=self.text("LibraryActivity.kt")
        self.assertNotIn("READ_MEDIA_DOCUMENTS",lib)
        self.assertIn('"android.permission.MANAGE_EXTERNAL_STORAGE"',man)
        self.assertIn('android:requestLegacyExternalStorage="true"',man)
        self.assertNotIn("VERSION.SDK_INT >= 33",lib)
        self.assertIn("SDK_INT >= 30) return android.os.Environment.isExternalStorageManager()",lib)
        self.assertIn("ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION",lib)
        self.assertIn("askStorageOnce()",lib)
        self.assertIn('Folders → Add a folder…',lib)
        sh=self.text("Shelf.kt")
        self.assertIn("val uri: String = \"\"",sh)
        self.assertIn("RELATIVE_PATH",sh)
        self.assertIn("withAppendedId",sh)
        self.assertIn("if (n == NOTEBOOK_FOLDER) continue",sh)

    def test_app_theme(self):
        # App theme (THEME_PLAN.md): a runtime Palette in Ui.kt replaces the old
        # const colours; the choice is a new Store pref (existing keys untouched),
        # picked in Settings, and every screen recreates when the resolved
        # palette changes. Page colour prefs are unchanged.
        ui=self.text("Ui.kt")
        self.assertIn("data class Palette(",ui)
        self.assertIn("private val LIGHT = Palette(",ui)
        self.assertIn("private val DARK = Palette(",ui)
        self.assertIn("fun isDark(c: Context)",ui)
        self.assertIn("fun applyTheme(c: Context)",ui)
        self.assertNotIn("const val GROUND",ui)
        self.assertNotIn("const val ACCENT",ui)
        st=self.text("Store.kt")
        self.assertIn('fun themeMode(ctx: Context)',st)
        self.assertIn('"themeMode"',st)
        self.assertIn("const val THEME_SYSTEM",st)
        # Existing page-colour pref untouched.
        self.assertIn('prefs(ctx).getInt("colour", DAY)',st)
        s=self.text("SettingsActivity.kt")
        # Minimalist Settings: no APPEARANCE header — the theme segment is
        # inline on Home under a plain "Theme" label.
        self.assertNotIn('"APPEARANCE"',s)
        self.assertIn('"App theme"',s)
        self.assertIn('arrayOf("Light", "Dark", "System")',s)
        self.assertIn("Store.setThemeMode(c, it)",s)
        self.assertIn("recreate()",s)
        r=self.text("ReaderActivity.kt")
        self.assertIn("appliedDark = Ui.applyTheme(this)",r)
        self.assertIn("Ui.isDark(this) != appliedDark",r)
        self.assertNotIn("R.style.IndexiumDialog)",r)
        lib=self.text("LibraryActivity.kt")
        self.assertIn("appliedDark = Ui.applyTheme(this)",lib)
        self.assertNotIn("R.style.IndexiumDialog)",lib)
        self.assertIn("Ui.dialogStyle(a)",self.text("Sheets.kt"))
        self.assertIn("(Ui.ACCENT and 0x00FFFFFF) or 0x40000000",self.text("PageScrollView.kt"))
        styles=(D.parents[3]/"res/values/styles.xml").read_text()
        self.assertIn('name="IndexiumThemeDark"',styles)
        self.assertIn('name="IndexiumDialogDark"',styles)
        self.assertIn('name="IndexiumPopupDark"',styles)
        man=(D.parents[3]/"AndroidManifest.xml").read_text()
        seg=man[man.index('android:name=".ReaderActivity"'):man.index("/activity>",man.index('android:name=".ReaderActivity"'))]
        self.assertIn("uiMode",seg)

    def test_pdf_missing_recovery_pen_guard_and_diagnostics(self):
        # A stale URI must not throw in openTab before startOpen can render
        # the recoverable "file missing / permission denied" state.
        reader=self.text("ReaderActivity.kt")
        open_tab=reader[reader.index("private fun openTab("):reader.index("private fun activate(",reader.index("private fun openTab("))]
        self.assertIn("val meta = try",open_tab)
        self.assertIn("PDF METADATA UNAVAILABLE",open_tab)
        start_open=reader[reader.index("private fun startOpen("):reader.index("private fun onOpened(",reader.index("private fun startOpen("))]
        self.assertIn("FileNotFoundException",start_open)
        self.assertIn("openFileDescriptor",start_open)
        self.assertIn("PDF OPEN FAILED before MuPDF",start_open)

        # Pen activation must not request annotation data from a missing/closed
        # engine or from a page range that has not been laid out yet.
        pages=self.text("PageScrollView.kt")
        set_tool=pages[pages.index("fun setTool("):pages.index("fun setPageColour(",pages.index("fun setTool("))]
        self.assertIn("activeEngine != null && !activeEngine.closed && n > 0",set_tool)
        self.assertIn("b in a until n",set_tool)
        self.assertIn("activeEngine.annots(i)",set_tool)
        self.assertIn("PEN ACTIVATION COMPLETE",reader)
        self.assertIn("catch (e: Throwable)",reader)

        # Diagnostics are local, persistent, bounded, and visible from Settings.
        diag=self.text("AppDiagnostics.kt")
        self.assertIn("getHistoricalProcessExitReasons",diag)  # includes native crashes / ANRs on Android 11+
        self.assertIn("FATAL on thread",diag)
        self.assertIn("MAX_BYTES",diag)
        self.assertIn("APP OPEN:",diag)
        settings=self.text("SettingsActivity.kt")
        # Minimalist Settings: one Diagnostics row in About opens the log
        # dialog, which carries its own Copy/Clear (no separate rows/header).
        self.assertNotIn("DIAGNOSTICS",settings)
        self.assertIn('"Diagnostics"',settings)
        self.assertIn("showDiagnosticLog()",settings)
        dlg=settings[settings.index("private fun showDiagnosticLog()"):settings.index("private fun copyFullDiagnosticLog()")]
        self.assertIn('"Copy"',dlg)
        self.assertIn('"Clear"',dlg)
        self.assertIn("Clear diagnostic log?",dlg)

    def test_library_shows_size_not_percent(self):
        # Library meta lines show the PDF file size, not a % progress number
        # (user decision: % is vague). The thin progress bar stays.
        lib=self.text("LibraryActivity.kt")
        self.assertIn("private fun sizeText(b: Book)",lib)
        self.assertIn('String.format("%.1f MB", b.size / 1048576.0)',lib)
        self.assertNotIn("Math.round(b.progress * 100)",lib)
        self.assertNotIn("Math.round(known.progress * 100)",lib)
        self.assertGreaterEqual(lib.count("sizeText(b)"),3)
        self.assertIn("ProgressLine(c, b.progress)",lib)

    def test_tools_available_tiles_fixed_size(self):
        # Available-tools tiles are a fixed 96x88dp wrapped by available width,
        # not a stretched square grid (giant tiles on tablets).
        t=self.text("Tools.kt")
        self.assertIn("Ui.dp(c, 96f), Ui.dp(c, 88f)",t)
        self.assertIn("availDp",t)
        self.assertNotIn("super.onMeasure(w, w)",t)
        self.assertNotIn("screenWidthDp >= 600) 4 else 3",t)

    def test_drawables_exist(self):
        res=D.parents[3]/"res"
        found={f.stem for f in res.glob("drawable*/*")}
        for f in D.glob("*.kt"):
            refs=set(re.findall(r"(?<!android\.)R\.drawable\.(\w+)",f.read_text()))
            self.assertEqual(refs-found,set(),f.name)

if __name__=="__main__":
    unittest.main(verbosity=2)
