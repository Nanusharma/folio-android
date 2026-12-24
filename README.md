# Folio for Android

Offline Android app wrapper (Capacitor 9) for [proclus381/folio](https://github.com/proclus381/folio) — a 3D bookshelf and reader for PDF, EPUB, TXT, and MD documents with highlighter, pen, and pencil annotations.

- **Package ID:** `com.nanusharma.folio`
- **App Name:** `Folio`
- **Offline:** All web assets (~35.9 MB), fonts, paper textures, `three.js`, `pdf.js`, `pdf-lib`, and module Web Worker (`js/type/worker.js`) are bundled directly inside the APK. Does not load GitHub Pages and does not register `sw.js`.
- **Source Commit:** Recorded in [SOURCE_COMMIT.md](SOURCE_COMMIT.md).

## Android Features Implemented

1. **Streaming Export & Backup** (`FolioNativePlugin` + `js/android-bridge.js`): replaces `navigator.share` / blob download in `giveFile()` with 1 MB chunked disk streaming, offering native **Save to device** (`ACTION_CREATE_DOCUMENT`) and **Share** (`FileProvider` + `ACTION_SEND`) for annotated PDFs and backup ZIPs (safe for large files).
2. **Back Button / Gesture Hierarchy**: closes open popover → open panel → raised flag peek → open book → exits only from the shelf.
3. **Native Import Pickers**: multi-select SAF file picker (PDF, EPUB, TXT, MD, ZIP with `application/octet-stream` fallback), native backup ZIP picker, and recursive SAF folder picker (`ACTION_OPEN_DOCUMENT_TREE`) preserving subfolder sections as shelves/sections.
4. **"Open with" & "Share to" Folio**: `ACTION_VIEW`, `ACTION_SEND`, and `ACTION_SEND_MULTIPLE` for PDF, EPUB, TXT, and MD on both cold start and warm start (`singleTask` + `onNewIntent`).
5. **Background Persistence**: flushes current spread, zoom spot, and ink marks on `onPause`, `onStop`, `appStateChange`, `pause`, and `visibilitychange`.
6. **Preserves Library on Updates**: consistent `com.nanusharma.folio` package ID, single signing keystore in GitHub Secrets, fixed `https://localhost` Capacitor origin.
7. **Adaptive Screens & Stylus**: unlocked orientation, `resizeableActivity="true"`, full `configChanges` to avoid Activity restart on rotation/fold/resize, edge-to-edge `WindowInsetsCompat` CSS safe-area variables (`--android-t/b/l/r`), and untouched pointer/stylus pressure & palm rejection handling.

## Device Testing Checklist

- [ ] Install APK on phone and tablet; confirm Folio icon and splash screen look crisp.
- [ ] Confirm airplane-mode launch works 100% offline (3D shelf renders, fonts load).
- [ ] **PDF import & open**: add a PDF via Files, open it, flip pages, bookmark, draw marks.
- [ ] **EPUB / TXT / MD import & open**: confirm module Web Worker typesets properly offline.
- [ ] **Add a folder**: pick a folder containing nested subfolders; verify shelf & sections are created.
- [ ] **"Open with" & "Share to" Folio**: test PDF, EPUB, and TXT both when Folio is closed (cold start) and already open (warm start).
- [ ] **Rotate / fold / split screen**: confirm app does not restart and reading position stays exact; check bars stay clear of notches, status bar, and nav bar.
- [ ] **Back button / gesture**: popover → panel → book → shelf → exit.
- [ ] **Stylus**: verify pressure-sensitive pen/pencil width and palm rejection while resting hand on screen.
- [ ] **Background save**: turn a page + draw a mark, immediately switch apps / lock screen, force-close from recents, reopen — verify page & mark survived.
- [ ] **Export annotated PDF**: test both **Save to device** and **Share** (including a large PDF).
- [ ] **Backup & restore**: export full library backup ZIP, verify it opens/saves cleanly, restore onto a clean install or after adding a book.
- [ ] **Update preservation**: install a newer build signed with the same keystore over the existing app and confirm all books and annotations remain intact.
