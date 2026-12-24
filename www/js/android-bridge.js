// Android Capacitor bridge for Folio.
// Safe no-op on normal web browsers; activates only inside the native Android APK.

const CHUNK_BYTES = 1024 * 1024; // 1 MB chunks prevent WebView OOM / bridge limits on large PDFs & ZIPs

function getCap() {
  return window.Capacitor && typeof window.Capacitor.isNativePlatform === 'function' && window.Capacitor.isNativePlatform()
    ? window.Capacitor
    : null;
}

function isNative() {
  return !!getCap();
}

function plugin(name) {
  const cap = getCap();
  return cap && cap.Plugins ? cap.Plugins[name] : null;
}

function guessMime(name = '') {
  const n = name.toLowerCase();
  if (n.endsWith('.pdf')) return 'application/pdf';
  if (n.endsWith('.epub')) return 'application/epub+zip';
  if (n.endsWith('.zip')) return 'application/zip';
  if (n.endsWith('.md') || n.endsWith('.markdown')) return 'text/markdown';
  if (n.endsWith('.txt') || n.endsWith('.text')) return 'text/plain';
  return 'application/octet-stream';
}

function bytesToBase64(bytes) {
  let binary = '';
  const step = 0x8000;
  for (let i = 0; i < bytes.length; i += step) {
    binary += String.fromCharCode.apply(null, bytes.subarray(i, Math.min(i + step, bytes.length)));
  }
  return btoa(binary);
}

function base64ToBytes(b64) {
  const binary = atob(b64);
  const len = binary.length;
  const out = new Uint8Array(len);
  for (let i = 0; i < len; i++) out[i] = binary.charCodeAt(i);
  return out;
}

function applyInsets(insets) {
  if (!insets) return;
  const root = document.documentElement.style;
  if (Number.isFinite(insets.top)) root.setProperty('--android-t', `${Math.max(0, Math.round(insets.top))}px`);
  if (Number.isFinite(insets.bottom)) root.setProperty('--android-b', `${Math.max(0, Math.round(insets.bottom))}px`);
  if (Number.isFinite(insets.left)) root.setProperty('--android-l', `${Math.max(0, Math.round(insets.left))}px`);
  if (Number.isFinite(insets.right)) root.setProperty('--android-r', `${Math.max(0, Math.round(insets.right))}px`);
}

let activeApp = null;
let importQueueRunning = false;
const queuedDescriptors = [];

async function materializeImport(native, desc, onProgress) {
  const chunks = [];
  const total = Number(desc.size || 0);
  let offset = 0;
  try {
    for (;;) {
      const res = await native.readImportChunk({ id: desc.id, offset, length: CHUNK_BYTES });
      if (!res || !res.data || res.length === 0) break;
      chunks.push(base64ToBytes(res.data));
      offset += res.length;
      if (onProgress && total > 0) onProgress(Math.min(1, offset / total));
      if (res.eof) break;
    }
  } finally {
    await native.releaseImport({ id: desc.id }).catch(() => {});
  }
  const mime = desc.mime && desc.mime !== 'application/octet-stream' ? desc.mime : guessMime(desc.name);
  return new File(chunks, desc.name || 'document.pdf', { type: mime });
}

async function processIncomingDescriptors(descriptors) {
  if (!descriptors || !descriptors.length) return;
  queuedDescriptors.push(...descriptors);
  if (importQueueRunning || !activeApp) return;
  importQueueRunning = true;
  const native = plugin('FolioNative');
  try {
    while (queuedDescriptors.length) {
      const batch = queuedDescriptors.splice(0, queuedDescriptors.length);
      const files = [];
      for (let i = 0; i < batch.length; i++) {
        const d = batch[i];
        try {
          if (activeApp.ui) activeApp.ui.toast(`Opening ${d.name || 'book'}…`, 60000);
          const f = await materializeImport(native, d, (p) => {
            if (activeApp.ui && d.size > CHUNK_BYTES * 2) activeApp.ui.toast(`Loading ${d.name}…`, 60000, p);
          });
          files.push(f);
        } catch (err) {
          console.error('Android incoming import failed', d.name, err);
          if (activeApp.ui) activeApp.ui.toast(`Couldn’t open ${d.name || 'file'}`, 4000);
        }
      }
      if (files.length) await activeApp.addFiles(files);
    }
  } finally {
    importQueueRunning = false;
  }
}

async function syncStatusBarTheme(theme) {
  const statusBar = plugin('StatusBar');
  if (!statusBar) return;
  try {
    // Capacitor StatusBar Style.Dark = light icons (for dark bg), Style.Light = dark icons (for light bg)
    await statusBar.setStyle({ style: theme === 'dark' || theme === 'color' ? 'DARK' : 'LIGHT' });
  } catch {}
}

const FolioAndroid = {
  isNative: isNative(),

  async init(app) {
    if (!isNative()) return;
    activeApp = app;

    // Never keep stale service workers inside the offline APK
    if ('serviceWorker' in navigator) {
      navigator.serviceWorker.getRegistrations().then((regs) => regs.forEach((r) => r.unregister())).catch(() => {});
    }

    const native = plugin('FolioNative');
    const capApp = plugin('App');
    const splash = plugin('SplashScreen');

    // Match system status bar icons to Folio's wall theme
    syncStatusBarTheme(app.theme);
    const origSetTheme = app.setTheme.bind(app);
    app.setTheme = (look, now = false) => {
      origSetTheme(look, now);
      syncStatusBarTheme(app.theme);
    };

    // Safe area insets for notches, status bar, nav bar, foldables, split screen
    if (native) {
      try {
        const initial = await native.getWindowInsets();
        applyInsets(initial);
      } catch {}
      native.addListener('windowInsets', (insets) => {
        applyInsets(insets);
        if (app.ui) app.ui.placePop();
      });
      native.addListener('appBackground', () => {
        try {
          app.saveNow();
        } catch {}
      });
      native.addListener('incomingFiles', (ev) => {
        if (ev && Array.isArray(ev.files)) processIncomingDescriptors(ev.files);
      });
    }

    // Capacitor App lifecycle: back button hierarchy + flush state on background
    if (capApp) {
      capApp.addListener('appStateChange', ({ isActive }) => {
        if (!isActive) {
          try {
            app.saveNow();
          } catch {}
        } else {
          app.lastT = performance.now() / 1000;
          app.invalidate();
        }
      });
      capApp.addListener('pause', () => {
        try {
          app.saveNow();
        } catch {}
      });
      capApp.addListener('backButton', () => {
        // 1. Close open popover -> 2. Close open panel -> 3. Clear raised flag -> 4. Close book -> 5. Exit from shelf
        if (app.ui && app.ui.closePopovers()) return;
        if (app.ui && app.ui.panelMode) {
          app.ui.closePanel();
          return;
        }
        if (app.peek) {
          app.clearPeek();
          return;
        }
        if (app.reader && app.reader.isOpen) {
          app.reader.close();
          return;
        }
        capApp.exitApp();
      });
    }

    // Hide splash smoothly once UI and library are ready
    if (splash) {
      setTimeout(() => splash.hide().catch(() => {}), 120);
    }

    // Drain any cold-start "Open with" / "Share to" files
    if (native) {
      try {
        const pending = await native.consumePendingImports();
        if (pending && Array.isArray(pending.files) && pending.files.length) {
          await processIncomingDescriptors(pending.files);
        }
      } catch (err) {
        console.warn('consumePendingImports', err);
      }
    }
  },

  async giveFile(file, title) {
    const native = plugin('FolioNative');
    if (!native) return false;
    const name = file.name || 'export.bin';
    const mime = file.type || guessMime(name);
    const size = file.size || 0;
    const { id } = await native.beginExport({ name, mime, size });
    try {
      for (let off = 0; off < size; off += CHUNK_BYTES) {
        const slice = file.slice(off, Math.min(size, off + CHUNK_BYTES));
        const bytes = new Uint8Array(await slice.arrayBuffer());
        await native.appendExportChunk({ id, data: bytesToBase64(bytes) });
        if (activeApp && activeApp.ui && size > CHUNK_BYTES * 2) {
          activeApp.ui.toast(`Preparing ${name}…`, 60000, Math.min(1, (off + bytes.length) / size));
        }
      }
      if (activeApp && activeApp.ui) activeApp.ui.hideToast();
      const res = await native.presentExport({ id, name, mime, title: title || name });
      return !!(res && !res.cancelled);
    } catch (err) {
      await native.abortExport({ id }).catch(() => {});
      throw err;
    }
  },

  async pickFiles(app) {
    const native = plugin('FolioNative');
    if (!native) return;
    try {
      const res = await native.pickFiles();
      const list = (res && res.files) || [];
      if (!list.length) return;
      const files = [];
      for (let i = 0; i < list.length; i++) {
        const d = list[i];
        app.ui.toast(`Loading ${d.name || 'file'}…`, 60000, (i + 0.2) / list.length);
        files.push(await materializeImport(native, d));
      }
      if (files.length) await app.addFiles(files);
    } catch (err) {
      console.error('pickFiles', err);
      app.ui.toast('Could not pick files: ' + (err.message || err), 4500);
    }
  },

  async pickBackup(app) {
    const native = plugin('FolioNative');
    if (!native) return;
    try {
      const res = await native.pickBackup();
      const list = (res && res.files) || [];
      if (!list.length) return;
      const d = list[0];
      app.ui.toast(`Loading ${d.name || 'backup'}…`, 60000);
      const file = await materializeImport(native, d, (p) => app.ui.toast(`Loading ${d.name}…`, 60000, p));
      await app.bringBack(file);
    } catch (err) {
      console.error('pickBackup', err);
      app.ui.toast('Could not open backup: ' + (err.message || err), 4500);
    }
  },

  async pickFolder(app) {
    const native = plugin('FolioNative');
    if (!native) return;
    try {
      app.ui.toast('Scanning folder…', 60000);
      const res = await native.pickFolder();
      const list = (res && res.files) || [];
      if (!list.length) {
        app.ui.toast(res && res.cancelled ? '' : 'No books in that folder', res && res.cancelled ? 1 : 2600);
        if (res && res.cancelled) app.ui.hideToast();
        return;
      }
      const files = [];
      const paths = new Map();
      for (let i = 0; i < list.length; i++) {
        const d = list[i];
        app.ui.toast(`Reading ${d.name}…`, 60000, (i + 0.2) / list.length);
        const f = await materializeImport(native, d);
        files.push(f);
        paths.set(f, d.relativePath || d.name);
      }
      await app.addFolder(files, (f) => paths.get(f) || f.name);
    } catch (err) {
      console.error('pickFolder', err);
      app.ui.toast('Could not open folder: ' + (err.message || err), 4500);
    }
  },
};

window.FolioAndroid = FolioAndroid;
