(function () {
  'use strict';

  var currentProfile = window.__VF_DEVICE_PROFILE__ || window.__VF_INITIAL_DEVICE_PROFILE__ || {};
  var lastStatusBarDark = null;
  var IPA_CLICK_PLAY_USER_OFF_KEY = 'vf.android.ipaClickPlayUserOff';
  var IPA_BOTTOM_USER_STATE_KEY = 'vf.android.ipaBottomState';

  // Suppress DOMException(NotFoundError) strictly while dispatching synthetic pointer tap-to-arm events
  if (!window.__VF_SYNTH_PTR_GUARD__) {
    window.__VF_SYNTH_PTR_GUARD__ = true;
    var origSetPtrCap = Element.prototype.setPointerCapture;
    var origRelPtrCap = Element.prototype.releasePointerCapture;
    if (typeof origSetPtrCap === 'function') {
      Element.prototype.setPointerCapture = function (pointerId) {
        if (window.__VF_SYNTH_PTR__) {
          try { return origSetPtrCap.call(this, pointerId); } catch (_e) { return; }
        }
        return origSetPtrCap.call(this, pointerId);
      };
    }
    if (typeof origRelPtrCap === 'function') {
      Element.prototype.releasePointerCapture = function (pointerId) {
        if (window.__VF_SYNTH_PTR__) {
          try { return origRelPtrCap.call(this, pointerId); } catch (_e) { return; }
        }
        return origRelPtrCap.call(this, pointerId);
      };
    }
  }

  function setTextIfChanged(node, text) {
    if (node && node.textContent !== text) {
      node.textContent = text;
    }
  }

  var NAV_MATCHERS = {
    home: ['首页'],
    explore: ['发音探索'],
    main: ['语音合成'],
    ipa: ['国际音标表 Plus', '国际音标'],
    m27: ['声道动态重建', '声道动态'],
    mixer: ['发声调音台'],
    continuum: ['声道连续统', '连续统'],
    dialect: ['发音词典管理', '发音词典', '方言调型'],
    arranger: ['编曲', '逐字简谱'],
    stage: ['剪辑', '多轨剪辑']
  };

  var NAV_ART_KEYS = {
    home: 'home',
    explore: 'assistant',
    main: 'main',
    ipa: 'ipa',
    m27: 'm27',
    mixer: 'mixer',
    continuum: 'continuum',
    dialect: 'dialect',
    arranger: 'arranger',
    stage: 'studio',
    more: 'model-matrix',
    settings: 'settings',
    packs: 'storage',
    update: 'check-updates',
    about: 'help',
    'history-undo': 'history-undo',
    'history-redo': 'history-redo'
  };

  // Exact row-major coordinates from upstream src/components/common/toolbar-artwork.ts
  var ARTWORK_GRID = {
    home: [0, 0],
    assistant: [1, 0],
    main: [2, 0],
    ipa: [3, 0],
    m27: [4, 0],
    mixer: [5, 0],
    continuum: [6, 0],
    dialect: [0, 1],
    arranger: [1, 1],
    studio: [2, 1],
    'history-undo': [4, 1],
    'history-redo': [5, 1],
    settings: [1, 2],
    help: [2, 2],
    'check-updates': [1, 3],
    about: [2, 3],
    engine: [1, 4],
    storage: [0, 5],
    'model-matrix': [0, 6]
  };

  var artworkNodeCache = Object.create(null);
  var lastArtworkCacheSig = '';
  var lastToolbarArtSig = '';
  var appShellObserverBound = false;

  function buildPaintedNavArt(artKey) {
    var coords = ARTWORK_GRID[artKey] || ARTWORK_GRID.home;
    var x = coords[0];
    var y = coords[1];
    var wrap = document.createElement('span');
    wrap.className = 'nav-art nav-art--toolbar';
    wrap.setAttribute('aria-hidden', 'true');

    var glyph = document.createElement('span');
    glyph.className = 'vc-icon painted-glyph';
    glyph.setAttribute('data-art-key', artKey);
    glyph.setAttribute('aria-hidden', 'true');
    glyph.style.setProperty('--glyph-x', (100 * x / 6) + '%');
    glyph.style.setProperty('--glyph-tone-y', (100 * y / 13) + '%');
    glyph.style.setProperty('--glyph-ink-y', (100 * (y + 7) / 13) + '%');
    glyph.style.width = '100%';
    glyph.style.height = '100%';
    wrap.appendChild(glyph);
    return wrap;
  }

  function cloneCleanNavArt(srcArt) {
    var clone = srcArt.cloneNode(true);
    clone.removeAttribute('data-preview');
    return clone;
  }

  function refreshArtworkCache() {
    var root = document.documentElement;
    var btns = document.querySelectorAll('.actbar-nav .act-btn, .work-header .workspace-tabs button');
    var hasUndo = Boolean(document.querySelector('.header-tools > button[aria-label="撤销"] .nav-art'));
    var sig = (root.getAttribute('data-style') || '') + '|' + (root.getAttribute('data-theme') || '') + '|' + btns.length + '|' + (hasUndo ? '1' : '0');
    if (sig === lastArtworkCacheSig && artworkNodeCache.main) return;
    lastArtworkCacheSig = sig;
    btns.forEach(function (btn) {
      var navId = matchNavId(btn);
      if (!navId) return;
      var art = btn.querySelector('.nav-art');
      if (art) artworkNodeCache[navId] = cloneCleanNavArt(art);
    });
    var setArt = document.querySelector('.header-tools > button[aria-label="设置"] .nav-art');
    if (setArt) artworkNodeCache.settings = cloneCleanNavArt(setArt);
    var helpArt = document.querySelector('.header-tools button[aria-label="帮助与关于"] .nav-art');
    if (helpArt) artworkNodeCache.about = cloneCleanNavArt(helpArt);
    var undoArt = document.querySelector('.header-tools > button[aria-label="撤销"] .nav-art');
    if (undoArt) artworkNodeCache['history-undo'] = cloneCleanNavArt(undoArt);
    var redoArt = document.querySelector('.header-tools > button[aria-label="重做"] .nav-art');
    if (redoArt) artworkNodeCache['history-redo'] = cloneCleanNavArt(redoArt);
  }

  function resolveNavArtNode(key) {
    if (artworkNodeCache[key]) {
      return artworkNodeCache[key].cloneNode(true);
    }
    var artKey = NAV_ART_KEYS[key] || (ARTWORK_GRID[key] ? key : 'home');
    return buildPaintedNavArt(artKey);
  }

  function syncToolbarArtTokens() {
    var shell = document.querySelector('.app-shell');
    var nav = document.getElementById('vf-mobile-nav');
    var sheet = document.getElementById('vf-mobile-more-sheet');
    var localHistory = document.getElementById('vf-top-local-history');
    if (!shell || (!nav && !sheet && !localHistory)) return;

    var cs = window.getComputedStyle(shell);
    var outline = shell.style.getPropertyValue('--toolbar-art-outline') || cs.getPropertyValue('--toolbar-art-outline') || '';
    var detail = shell.style.getPropertyValue('--toolbar-art-detail') || cs.getPropertyValue('--toolbar-art-detail') || '';
    var wash = shell.style.getPropertyValue('--toolbar-art-wash') || cs.getPropertyValue('--toolbar-art-wash') || '';
    var sig = outline + '|' + detail + '|' + wash;
    if (sig === lastToolbarArtSig && (!localHistory || localHistory.dataset.vfArtSig === sig)) return;
    lastToolbarArtSig = sig;

    [nav, sheet, localHistory].forEach(function (host) {
      if (!host) return;
      if (outline) host.style.setProperty('--toolbar-art-outline', outline);
      else host.style.removeProperty('--toolbar-art-outline');
      if (detail) host.style.setProperty('--toolbar-art-detail', detail);
      else host.style.removeProperty('--toolbar-art-detail');
      if (wash) host.style.setProperty('--toolbar-art-wash', wash);
      else host.style.removeProperty('--toolbar-art-wash');
      if (host === localHistory) host.dataset.vfArtSig = sig;
    });
  }

  function syncWebNavArtwork() {
    refreshArtworkCache();
    syncToolbarArtTokens();

    var root = document.documentElement;
    var styleAttr = root.getAttribute('data-style') || 'neumorphism';
    var themeAttr = root.getAttribute('data-theme') || 'light';

    document.querySelectorAll('#vf-mobile-nav [data-vf-nav], #vf-mobile-more-sheet [data-vf-route], #vf-mobile-more-sheet [data-vf-action]').forEach(function (btn) {
      var key = btn.getAttribute('data-vf-nav') || btn.getAttribute('data-vf-route') || btn.getAttribute('data-vf-action');
      if (!key) return;
      var slot = btn.querySelector('.vf-nav-art-slot');
      if (!slot) return;
      var sourceTag = artworkNodeCache[key] ? 'cached' : 'coords';
      var sig = styleAttr + '|' + themeAttr + '|' + key + '|' + sourceTag;
      if (slot.getAttribute('data-vf-art-sig') === sig && slot.firstElementChild) return;
      slot.setAttribute('data-vf-art-sig', sig);
      slot.innerHTML = '';
      slot.appendChild(resolveNavArtNode(key));
    });
  }

  function ensureAppShellStyleObserver() {
    if (appShellObserverBound) return;
    var shell = document.querySelector('.app-shell');
    if (!shell) return;
    appShellObserverBound = true;
    var shellObs = new MutationObserver(function () {
      syncToolbarArtTokens();
    });
    shellObs.observe(shell, { attributes: true, attributeFilter: ['style'] });
  }

  function el(tag, attrs, html) {
    var node = document.createElement(tag);
    if (attrs) {
      Object.keys(attrs).forEach(function (k) {
        if (k === 'className') node.className = attrs[k];
        else node.setAttribute(k, attrs[k]);
      });
    }
    if (html !== undefined) node.innerHTML = html;
    return node;
  }

  function buttonSignature(btn) {
    if (!btn) return '';
    return ((btn.getAttribute('title') || '') + ' ' + (btn.getAttribute('aria-label') || '') + ' ' + (btn.textContent || '')).trim();
  }

  function matchNavId(btn) {
    var sig = buttonSignature(btn);
    if (!sig) return '';
    var keys = Object.keys(NAV_MATCHERS);
    for (var i = 0; i < keys.length; i++) {
      var id = keys[i];
      var needles = NAV_MATCHERS[id];
      for (var j = 0; j < needles.length; j++) {
        if (sig.indexOf(needles[j]) !== -1) return id;
      }
    }
    return '';
  }

  function findUpstreamNavBtn(navId) {
    var needles = NAV_MATCHERS[navId];
    if (!needles || !needles.length) return null;
    var btns = document.querySelectorAll('.actbar-nav .act-btn, .work-header .workspace-tabs button');
    for (var i = 0; i < btns.length; i++) {
      var sig = buttonSignature(btns[i]);
      for (var j = 0; j < needles.length; j++) {
        if (sig.indexOf(needles[j]) !== -1) return btns[i];
      }
    }
    return null;
  }

  function closeFullscreenOverlayIfOpen() {
    var overlay = document.querySelector('.settings-view, .guide-shell');
    if (!overlay) return false;
    var backBtn = overlay.querySelector('.set-nav > button.primary, .guide-nav > button.primary');
    if (backBtn) {
      backBtn.click();
    } else {
      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true }));
      window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true }));
    }
    return true;
  }

  function navigateToWorkbench(navId) {
    if (!navId) return;
    // Close any open header popup menus first
    closeOpenTopBarMenus();

    var directBtn = findUpstreamNavBtn(navId);
    if (directBtn) {
      directBtn.click();
      return;
    }

    // When Settings / About / Guide / ModelReport overlay is open, App.vue v-else unmounts .actbar.
    // Close overlay first and wait for .actbar-nav to mount before clicking the target button.
    var closed = closeFullscreenOverlayIfOpen();
    if (!closed) {
      if (navId === 'home') {
        var brandBtn = document.querySelector('.brand-home');
        if (brandBtn) brandBtn.click();
      }
      return;
    }

    var attempts = 0;
    function pollAndClick() {
      attempts += 1;
      var target = findUpstreamNavBtn(navId);
      if (target) {
        target.click();
        return;
      }
      if (attempts < 10) {
        window.requestAnimationFrame(pollAndClick);
      } else if (navId === 'home') {
        var homeFallback = document.querySelector('.brand-home');
        if (homeFallback) homeFallback.click();
      }
    }
    window.requestAnimationFrame(pollAndClick);
  }

  function closeOpenTopBarMenus() {
    var expanded = document.querySelectorAll('.header-tools [aria-expanded="true"]');
    expanded.forEach(function (btn) {
      if (btn.classList.contains('assistant-trigger')) return;
      btn.click();
    });
  }

  function getActiveWorkbenchId() {
    if (document.querySelector('.settings-view, .guide-shell')) {
      return 'overlay';
    }
    var activeBtn = document.querySelector('.actbar-nav .act-btn.active, .work-header .workspace-tabs button[aria-current="page"]');
    if (!activeBtn) return '';
    return matchNavId(activeBtn);
  }

  function closeActiveDrawers() {
    document.querySelectorAll('[data-vf-drawer]:not([data-vf-drawer=""])').forEach(function (node) {
      node.setAttribute('data-vf-drawer', '');
    });
    document.querySelectorAll('.vf-subtab-bar .vf-landscape-only:not([data-vf-tab-id]).active').forEach(function (btn) {
      btn.classList.remove('active');
    });
    syncDrawerScrim();
  }

  function syncDrawerScrim() {
    var scrim = document.getElementById('vf-drawer-scrim');
    if (!scrim) return;
    var hasOpen = Boolean(document.querySelector('[data-vf-drawer="library"], [data-vf-drawer="lyrics"], [data-vf-drawer="ctrl"], [data-vf-drawer="media"], [data-vf-drawer="inspector"]'));
    scrim.classList.toggle('open', hasOpen);
  }

  function setMoreSheetOpen(open) {
    var sheet = document.getElementById('vf-mobile-more-sheet');
    var bd = document.getElementById('vf-mobile-more-backdrop');
    if (!sheet || !bd) return;
    if (open) closeOpenTopBarMenus();
    sheet.classList.toggle('open', open);
    bd.classList.toggle('open', open);
  }

  function buildOrientationSegmentedHtml(activeMode) {
    var modes = [
      { id: 'auto', label: '自动' },
      { id: 'portrait', label: '竖屏' },
      { id: 'landscape', label: '横屏' }
    ];
    return modes.map(function (m) {
      var cls = activeMode === m.id ? ' class="active"' : '';
      return '<button type="button" data-vf-orient="' + m.id + '"' + cls + '>' + m.label + '</button>';
    }).join('');
  }

  function syncOrientationControls() {
    var mode = (currentProfile && currentProfile.defaultOrientation) || 'auto';
    document.querySelectorAll('[data-vf-orient]').forEach(function (btn) {
      btn.classList.toggle('active', btn.getAttribute('data-vf-orient') === mode);
    });
    var activeTemp = Boolean(currentProfile && currentProfile.tempOrientation === 'landscape');
    document.querySelectorAll('.vf-temp-ls-btn').forEach(function (btn) {
      var enterLbl = btn.getAttribute('data-vf-enter-label') || '横屏';
      setTextIfChanged(btn, activeTemp ? '退出横屏' : enterLbl);
    });
    var summaryEl = document.getElementById('vf-orient-summary');
    if (summaryEl && currentProfile) {
      var formLabel = currentProfile.formFactor === 'tablet' ? '平板' : '手机';
      var tierMap = { compact: '紧凑屏', standard: '标准屏', large: '大屏' };
      setTextIfChanged(
        summaryEl,
        formLabel + ' · ' + currentProfile.windowWidthDp + '×' + currentProfile.windowHeightDp + ' dp · ' + (tierMap[currentProfile.sizeTier] || '')
      );
    }
  }

  function mountMobileChrome() {
    if (!document.getElementById('vf-drawer-scrim')) {
      var scrim = el('div', { id: 'vf-drawer-scrim', className: 'vf-phone-only' });
      scrim.addEventListener('click', closeActiveDrawers);
      document.body.appendChild(scrim);
    }

    if (document.getElementById('vf-mobile-nav')) return;

    var nav = el('nav', { id: 'vf-mobile-nav', className: 'vf-phone-only', 'aria-label': '手机主导航' });
    var primaryTabs = [
      { key: 'main', label: '合成' },
      { key: 'ipa', label: '音标' },
      { key: 'dialect', label: '词典' },
      { key: 'arranger', label: '编曲' },
      { key: 'more', label: '更多' }
    ];

    primaryTabs.forEach(function (item) {
      var btn = el('button', { type: 'button', className: 'vf-nav-item', 'data-vf-nav': item.key }, '<span class="vf-nav-art-slot" aria-hidden="true"></span><span class="vf-nav-label">' + item.label + '</span>');
      btn.addEventListener('click', function () {
        closeActiveDrawers();
        if (item.key === 'more') {
          var sheet = document.getElementById('vf-mobile-more-sheet');
          setMoreSheetOpen(!(sheet && sheet.classList.contains('open')));
          return;
        }
        setMoreSheetOpen(false);
        navigateToWorkbench(item.key);
      });
      nav.appendChild(btn);
    });

    var backdrop = el('div', { id: 'vf-mobile-more-backdrop', className: 'vf-phone-only' });
    backdrop.addEventListener('click', function () { setMoreSheetOpen(false); });

    var sheet = el('section', { id: 'vf-mobile-more-sheet', className: 'vf-phone-only', role: 'dialog', 'aria-label': '更多工作台与方向设置' });
    var artSlot = '<span class="vf-nav-art-slot" aria-hidden="true"></span>';
    sheet.innerHTML = ''
      + '<div class="vf-more-head"><span>全部工作台与系统工具</span><button type="button" class="vf-subtab-btn" id="vf-more-close">收起</button></div>'
      + '<div class="vf-more-grid">'
      + '  <button type="button" class="vf-more-btn" data-vf-route="home">' + artSlot + '<span>首页</span></button>'
      + '  <button type="button" class="vf-more-btn" data-vf-route="explore">' + artSlot + '<span>发音探索</span></button>'
      + '  <button type="button" class="vf-more-btn" data-vf-route="m27">' + artSlot + '<span>声道动态重建</span></button>'
      + '  <button type="button" class="vf-more-btn" data-vf-route="mixer">' + artSlot + '<span>发声调音台</span></button>'
      + '  <button type="button" class="vf-more-btn" data-vf-route="continuum">' + artSlot + '<span>声道连续统</span></button>'
      + '  <button type="button" class="vf-more-btn" data-vf-route="stage">' + artSlot + '<span>多轨剪辑</span></button>'
      + '  <button type="button" class="vf-more-btn" data-vf-action="settings">' + artSlot + '<span>应用设置</span></button>'
      + '  <button type="button" class="vf-more-btn" data-vf-action="packs">' + artSlot + '<span>离线模型包</span></button>'
      + '  <button type="button" class="vf-more-btn" data-vf-action="update">' + artSlot + '<span>检查更新</span></button>'
      + '  <button type="button" class="vf-more-btn" data-vf-action="about">' + artSlot + '<span>使用说明与关于</span></button>'
      + '</div>'
      + '<div class="vf-orient-row">'
      + '  <span style="font-size:12px;font-weight:600;">屏幕方向</span>'
      + '  <div class="vf-orient-seg">' + buildOrientationSegmentedHtml((currentProfile && currentProfile.defaultOrientation) || 'auto') + '</div>'
      + '</div>'
      + '<div class="vf-more-desktop-note">提示：完整键盘快捷键与离线语音识别转写可在桌面 EXE 版使用；剪辑台与发音卡 MP4 导出已在安卓端原生支持。</div>';

    sheet.querySelector('#vf-more-close').addEventListener('click', function () { setMoreSheetOpen(false); });
    sheet.querySelectorAll('[data-vf-route]').forEach(function (b) {
      b.addEventListener('click', function () {
        var routeId = b.getAttribute('data-vf-route');
        setMoreSheetOpen(false);
        closeActiveDrawers();
        navigateToWorkbench(routeId);
      });
    });
    sheet.querySelectorAll('[data-vf-action]').forEach(function (b) {
      b.addEventListener('click', function () {
        var act = b.getAttribute('data-vf-action');
        setMoreSheetOpen(false);
        closeActiveDrawers();
        if (act === 'packs' && window.VoxFiguraAndroid && window.VoxFiguraAndroid.openPackManager) {
          window.VoxFiguraAndroid.openPackManager();
        } else if (act === 'update' && window.VoxFiguraAndroid && window.VoxFiguraAndroid.openAppUpdater) {
          window.VoxFiguraAndroid.openAppUpdater();
        } else if (act === 'settings') {
          var setBtn = document.querySelector('button[aria-label="设置"]');
          if (setBtn && !setBtn.classList.contains('active')) setBtn.click();
        } else if (act === 'about') {
          var helpBtn = document.querySelector('button[aria-label="帮助与关于"]');
          if (helpBtn) helpBtn.click();
        }
      });
    });
    sheet.querySelectorAll('[data-vf-orient]').forEach(function (b) {
      b.addEventListener('click', function () {
        var m = b.getAttribute('data-vf-orient');
        if (window.VoxFiguraAndroid && window.VoxFiguraAndroid.setDefaultOrientation) {
          window.VoxFiguraAndroid.setDefaultOrientation(m);
        }
      });
    });

    document.body.appendChild(nav);
    document.body.appendChild(backdrop);
    document.body.appendChild(sheet);
    ensureAppShellStyleObserver();
    syncWebNavArtwork();
    syncTopBarHistoryProxy();
  }

  function findVisibleLocalHistoryButtons() {
    var UNDO_PREFIX_RE = /^(?:撤销|undo\b)/i;
    var REDO_PREFIX_RE = /^(?:重做|redo\b)/i;
    var MODAL_SEL = '.export-modal-mask, .mx-prep-backdrop, .mg-backdrop, .vc-upd-mask, .vc-ann-mask, dialog[open]';
    function matchesPrefix(btn, re) {
      var aria = (btn.getAttribute('aria-label') || '').trim();
      var title = (btn.getAttribute('title') || '').trim();
      var text = (btn.textContent || '').replace(/\s+/g, ' ').trim();
      return (aria && re.test(aria)) || (title && re.test(title)) || (text && re.test(text));
    }
    function pickFirst(selector, re) {
      var list = document.querySelectorAll(selector);
      for (var i = 0; i < list.length; i++) {
        var btn = list[i];
        if (!btn || btn.closest('.work-header') || btn.closest('#vf-top-local-history') || btn.closest(MODAL_SEL)) continue;
        if (btn.offsetParent === null) continue;
        if (matchesPrefix(btn, re)) return btn;
      }
      return null;
    }
    var undoBtn = pickFirst('button[aria-label], button[title], button', UNDO_PREFIX_RE);
    var redoBtn = pickFirst('button[aria-label], button[title], button', REDO_PREFIX_RE);
    return { undo: undoBtn, redo: redoBtn };
  }

  function syncTopBarHistoryButtonArt(btn, artKey) {
    if (!btn) return;
    var hasNative = Boolean(artworkNodeCache[artKey]);
    if (!btn.firstElementChild || (hasNative && btn.dataset.vfNativeArt !== '1')) {
      btn.innerHTML = '';
      btn.appendChild(resolveNavArtNode(artKey));
      if (hasNative) btn.dataset.vfNativeArt = '1';
    }
  }

  function triggerHistoryAction(kind) {
    var isRedo = kind === 'redo';
    var found = findVisibleLocalHistoryButtons();
    var localBtn = isRedo ? found.redo : found.undo;
    if (localBtn && !localBtn.disabled) {
      localBtn.click();
      window.setTimeout(scheduleSync, 40);
      return;
    }
    var nativeSel = isRedo
      ? '.work-header .header-tools > button[aria-label="重做"]'
      : '.work-header .header-tools > button[aria-label="撤销"]';
    var nativeBtn = document.querySelector(nativeSel);
    if (nativeBtn && !nativeBtn.disabled) {
      nativeBtn.click();
      window.setTimeout(scheduleSync, 40);
      return;
    }
    var target = document.activeElement && document.activeElement !== document.body
      ? document.activeElement
      : document;
    target.dispatchEvent(new KeyboardEvent('keydown', {
      key: isRedo ? 'Z' : 'z',
      code: 'KeyZ',
      ctrlKey: true,
      shiftKey: isRedo,
      bubbles: true,
      cancelable: true
    }));
    window.setTimeout(scheduleSync, 40);
  }

  function syncTopBarHistoryProxy() {
    var tools = document.querySelector('.work-header .header-tools');
    if (!tools) return;

    var box = document.getElementById('vf-top-local-history');
    if (!box) {
      box = el('div', { id: 'vf-top-local-history', role: 'group', 'aria-label': '局部历史操作' });
      var undoProxy = el('button', {
        type: 'button',
        className: 'hdr-icon-btn',
        'data-vf-history': 'undo',
        'aria-label': '撤销',
        title: '撤销'
      });
      var redoProxy = el('button', {
        type: 'button',
        className: 'hdr-icon-btn',
        'data-vf-history': 'redo',
        'aria-label': '重做',
        title: '重做'
      });
      undoProxy.addEventListener('click', function () { triggerHistoryAction('undo'); });
      redoProxy.addEventListener('click', function () { triggerHistoryAction('redo'); });
      box.appendChild(undoProxy);
      box.appendChild(redoProxy);
      tools.insertBefore(box, tools.firstChild);
    } else if (box.parentElement !== tools || tools.firstChild !== box) {
      tools.insertBefore(box, tools.firstChild);
    }

    var proxyUndo = box.querySelector('[data-vf-history="undo"]');
    var proxyRedo = box.querySelector('[data-vf-history="redo"]');
    syncTopBarHistoryButtonArt(proxyUndo, 'history-undo');
    syncTopBarHistoryButtonArt(proxyRedo, 'history-redo');
    syncToolbarArtTokens();

    var local = findVisibleLocalHistoryButtons();
    var hasLocal = Boolean(local.undo || local.redo);
    document.documentElement.classList.toggle('vf-use-local-undo', hasLocal);
    if (hasLocal) {
      var nextUndoDis = !(local.undo && !local.undo.disabled);
      var nextRedoDis = !(local.redo && !local.redo.disabled);
      if (proxyUndo && proxyUndo.disabled !== nextUndoDis) proxyUndo.disabled = nextUndoDis;
      if (proxyRedo && proxyRedo.disabled !== nextRedoDis) proxyRedo.disabled = nextRedoDis;
    }
  }

  function injectDrawerCloseButton(panel, targetRoot, bothOrientations) {
    if (!panel || panel.querySelector('.vf-drawer-close-btn')) return;
    var scopeCls = bothOrientations ? 'vf-phone-only' : 'vf-landscape-only';
    var pHead = panel.querySelector(':scope > .p-head');
    var closeBtn = el('button', { type: 'button', className: 'vf-drawer-close-btn vf-subtab-btn ' + scopeCls }, '关闭');
    closeBtn.addEventListener('click', function () {
      targetRoot.setAttribute('data-vf-drawer', '');
      targetRoot.querySelectorAll('.vf-subtab-bar .vf-landscape-only:not([data-vf-tab-id]).active').forEach(function (btn) {
        btn.classList.remove('active');
      });
      syncDrawerScrim();
    });
    if (pHead) {
      pHead.appendChild(closeBtn);
    } else {
      closeBtn.className = 'vf-drawer-close-btn vf-subtab-btn ' + scopeCls;
      closeBtn.style.alignSelf = 'flex-end';
      closeBtn.style.margin = '4px 6px';
      panel.insertBefore(closeBtn, panel.firstChild);
    }
  }

  function moveRealNode(host, node) {
    if (!host || !node) return;
    if (node.parentElement !== host) {
      host.appendChild(node);
    }
  }

  function hasOpenTimelineDismissiblePopover() {
    return Boolean(document.querySelector(
      '.rt-phone-popover, .rt-phone-ctx, .rt-reading-menu, #vcSelectMenu, .rm-dict-popover, .rm-syntax-popover, .send-audio-popover, .look-menu, .help-menu, .equalize-popover, .phoneme-batch-popover'
    ));
  }

  function fitTimelineTracksToViewport(rtShell, passCount) {
    var root = document.documentElement;
    if (!rtShell || !root.classList.contains('vf-android-phone')) return;
    if (root.classList.contains('vf-ime-open') || hasOpenTimelineDismissiblePopover()) return;
    if (rtShell.dataset.vfRtUserResized === '1') return;
    if (rtShell.querySelector('.rt-hdr-f0 .rt-hdr-toggle[aria-expanded="true"], .rt-hdr-phon .rt-hdr-toggle[aria-expanded="true"], .rt-hdr-ps .rt-hdr-toggle[aria-expanded="true"]')) {
      return;
    }
    var bodyScroll = rtShell.querySelector('.rt-body-scroll');
    var lanesCanvas = rtShell.querySelector('.rt-lanes-canvas');
    if (!bodyScroll || !lanesCanvas) return;

    var availH = Math.floor(bodyScroll.clientHeight);
    if (availH < 100) return;

    var laneList = [
      { key: 'tg', el: lanesCanvas.querySelector('.rt-lane-tg'), minH: 50, maxH: 232, weight: 0.26 },
      { key: 'f0', el: lanesCanvas.querySelector('.rt-lane-f0'), minH: 54, maxH: 136, weight: 0.34 },
      { key: 'phon', el: lanesCanvas.querySelector('.rt-lane-phon'), minH: 40, maxH: 116, weight: 0.22 },
      { key: 'ps', el: lanesCanvas.querySelector('.rt-lane-ps'), minH: 32, maxH: 136, weight: 0.18 }
    ];
    var rulerEl = lanesCanvas.querySelector('.rt-ruler');
    var artEl = lanesCanvas.querySelector('.rt-lane-art');
    var usedH = (rulerEl ? rulerEl.getBoundingClientRect().height : 0)
      + (artEl ? artEl.getBoundingClientRect().height : 0);

    var validLanes = [];
    laneList.forEach(function (item) {
      if (!item.el) return;
      var h = item.el.getBoundingClientRect().height;
      usedH += h;
      var resizer = item.el.querySelector('.rt-row-resizer');
      if (h > 0 && resizer) {
        item.curH = h;
        item.resizer = resizer;
        item.delta = 0;
        validLanes.push(item);
      }
    });
    if (!validLanes.length) return;

    var surplus = availH - usedH;
    if (root.classList.contains('vf-orient-landscape') && surplus < 0) return;
    if (Math.abs(surplus) <= 6) return;

    // Reset slightly when shrinking from "大时间轴" back to balanced/tract, or expand proportionally
    var remaining = surplus;
    var wTotal = 0;
    validLanes.forEach(function (item) { wTotal += item.weight; });
    if (wTotal <= 0) return;

    validLanes.forEach(function (item) {
      var share = Math.round(surplus * (item.weight / wTotal));
      var target = Math.max(item.minH, Math.min(item.maxH, Math.round(item.curH + share)));
      item.delta = target - Math.round(item.curH);
      remaining -= item.delta;
    });

    // Spill any leftover positive surplus (e.g. in tall Big-Timeline mode) into tg lane up to maxH
    if (Math.abs(remaining) >= 2) {
      for (var pass = 0; pass < validLanes.length && Math.abs(remaining) >= 2; pass++) {
        var it = validLanes[pass];
        var nextH = Math.round(it.curH) + it.delta + remaining;
        var clamped = Math.max(it.minH, Math.min(it.maxH, nextH));
        var extra = clamped - (Math.round(it.curH) + it.delta);
        it.delta += extra;
        remaining -= extra;
      }
    }

    var applied = false;
    validLanes.forEach(function (item) {
      if (Math.abs(item.delta) < 2) return;
      applied = true;
      var rz = item.resizer;
      var rect = rz.getBoundingClientRect();
      var cx = Math.round(rect.left + rect.width * 0.5) || 80;
      var cy = Math.round(rect.top + rect.height * 0.5) || 100;
      try {
        rz.dispatchEvent(new PointerEvent('pointerdown', {
          bubbles: true, cancelable: true, clientX: cx, clientY: cy, pointerId: 1
        }));
        window.dispatchEvent(new PointerEvent('pointermove', {
          bubbles: true, cancelable: true, clientX: cx, clientY: cy + item.delta, pointerId: 1
        }));
      } finally {
        window.dispatchEvent(new PointerEvent('pointerup', {
          bubbles: true, cancelable: true, clientX: cx, clientY: cy + item.delta, pointerId: 1
        }));
      }
    });

    if (applied && (passCount || 0) < 1) {
      window.requestAnimationFrame(function () {
        fitTimelineTracksToViewport(rtShell, (passCount || 0) + 1);
      });
    }
  }

  function scheduleTimelineAutofill(rtShell, resetUserFlag) {
    if (!rtShell) return;
    if (resetUserFlag) rtShell.dataset.vfRtUserResized = '';
    if (rtShell.__vfAutofillRaf) window.cancelAnimationFrame(rtShell.__vfAutofillRaf);
    rtShell.__vfAutofillRaf = window.requestAnimationFrame(function () {
      rtShell.__vfAutofillRaf = 0;
      fitTimelineTracksToViewport(rtShell, 0);
    });
  }

  function enhanceResearchTimeline(rtShell) {
    if (!rtShell) return;
    if (rtShell.getAttribute('data-vf-rt-tray') === null) {
      rtShell.setAttribute('data-vf-rt-tray', '');
    }

    // 1. Create collapsible .vf-rt-pill-tray inside .rt-shell directly before .rt-body-scroll
    var bodyScroll = rtShell.querySelector('.rt-body-scroll');
    var tray = rtShell.querySelector(':scope > .vf-rt-pill-tray');
    if (!tray && bodyScroll) {
      tray = el('div', { className: 'vf-rt-pill-tray vf-phone-only' });
      tray.innerHTML = ''
        + '<div class="vf-rt-tray-group" data-vf-tray="f0"><span class="vf-rt-tray-lbl">F0</span><div class="vf-rt-tray-host"></div></div>'
        + '<div class="vf-rt-tray-group" data-vf-tray="phon"><span class="vf-rt-tray-lbl">发声</span><div class="vf-rt-tray-host"></div></div>'
        + '<div class="vf-rt-tray-group" data-vf-tray="ps"><span class="vf-rt-tray-lbl">下压</span><div class="vf-rt-tray-host"></div></div>'
        + '<button type="button" class="vf-rt-tray-close" aria-label="收起轨道工具">收起</button>';
      tray.querySelector('.vf-rt-tray-close').addEventListener('click', function () {
        rtShell.setAttribute('data-vf-rt-tray', '');
        syncGearActive();
        scheduleTimelineAutofill(rtShell, false);
      });
      rtShell.insertBefore(tray, bodyScroll);
    }

    var armAnchor = rtShell.querySelector(':scope > .vf-rt-arm-anchor');
    if (!armAnchor && bodyScroll) {
      armAnchor = el('div', { className: 'vf-rt-arm-anchor vf-phone-only' });
      armAnchor.innerHTML = ''
        + '<div class="vf-rt-arm-chip" role="status" aria-live="polite">'
        + '  <span class="vf-rt-arm-dot" aria-hidden="true"></span>'
        + '  <span class="vf-rt-arm-label">已激活 · 框选区间</span>'
        + '  <button type="button" class="vf-rt-arm-done">完成</button>'
        + '</div>';
      armAnchor.querySelector('.vf-rt-arm-done').addEventListener('click', function (e) {
        e.preventDefault();
        e.stopPropagation();
        disarmTimeline(rtShell);
      });
      rtShell.insertBefore(armAnchor, bodyScroll);
    }

    function syncGearActive() {
      var cur = rtShell.getAttribute('data-vf-rt-tray') || '';
      rtShell.querySelectorAll('.vf-rt-gear-btn').forEach(function (gBtn) {
        var t = gBtn.getAttribute('data-vf-tray-target');
        gBtn.classList.toggle('active', Boolean(cur && cur === t));
      });
    }

    if (tray) {
      var f0Host = tray.querySelector('[data-vf-tray="f0"] .vf-rt-tray-host');
      var phonHost = tray.querySelector('[data-vf-tray="phon"] .vf-rt-tray-host');
      var psHost = tray.querySelector('[data-vf-tray="ps"] .vf-rt-tray-host');

      // Move REAL static nodes (never cloneNode) to preserve all Vue @click/@disabled/:class bindings
      var f0Row = rtShell.querySelector('.rt-hdr-f0');
      if (f0Row && f0Host) {
        moveRealNode(f0Host, f0Row.querySelector(':scope > .rt-hdr-top > .rt-pills'));
        moveRealNode(f0Host, f0Row.querySelector(':scope > .rt-f0-capsules'));
      }
      var phonRow = rtShell.querySelector('.rt-hdr-phon');
      if (phonRow && phonHost) {
        moveRealNode(phonHost, phonRow.querySelector(':scope > .rt-hdr-top > .rt-pills'));
      }
      var psRow = rtShell.querySelector('.rt-hdr-ps');
      if (psRow && psHost) {
        moveRealNode(psHost, psRow.querySelector(':scope > .rt-hdr-top > .rt-pills'));
      }

      // Inject 1 compact gear trigger inside .rt-hdr-f0, .rt-hdr-phon, .rt-hdr-ps
      [
        { row: f0Row, key: 'f0' },
        { row: phonRow, key: 'phon' },
        { row: psRow, key: 'ps' }
      ].forEach(function (item) {
        if (!item.row || item.row.querySelector('.vf-rt-gear-btn')) return;
        var gBtn = el('button', {
          type: 'button',
          className: 'vf-rt-gear-btn vf-phone-only',
          'data-vf-tray-target': item.key,
          title: '展开或收起该轨道控制胶囊'
        }, '调▾');
        gBtn.addEventListener('click', function (e) {
          e.stopPropagation();
          var cur = rtShell.getAttribute('data-vf-rt-tray') || '';
          rtShell.setAttribute('data-vf-rt-tray', cur === item.key ? '' : item.key);
          syncGearActive();
          scheduleTimelineAutofill(rtShell, false);
        });
        var resizer = item.row.querySelector(':scope > .rt-row-resizer');
        if (resizer) item.row.insertBefore(gBtn, resizer);
        else item.row.appendChild(gBtn);
      });
      syncGearActive();
    }

    if (rtShell.dataset.vfRtAutofillBound !== '1') {
      rtShell.dataset.vfRtAutofillBound = '1';
      rtShell.addEventListener('pointerdown', function (e) {
        if (!e.isTrusted || !e.target || !e.target.closest) return;
        if (e.target.closest('.rt-hdr-art, .rt-lane-art')) return;
        var resizer = e.target.closest('.rt-row-resizer');
        if (!resizer) return;
        if (resizer.closest('.rt-lanes-canvas') && rtShell.getAttribute('data-vf-rt-armed') !== '1') return;
        rtShell.dataset.vfRtUserResized = '1';
      }, true);
      if (bodyScroll && typeof ResizeObserver !== 'undefined') {
        var lastObservedH = Math.floor(bodyScroll.clientHeight || 0);
        var rtObs = new ResizeObserver(function () {
          var root = document.documentElement;
          if (root.classList.contains('vf-ime-open') || hasOpenTimelineDismissiblePopover()) return;
          var curH = Math.floor(bodyScroll.clientHeight || 0);
          if (curH < 100 || Math.abs(curH - lastObservedH) < 8) return;
          lastObservedH = curH;
          scheduleTimelineAutofill(rtShell, false);
        });
        rtObs.observe(bodyScroll);
      }
      window.setTimeout(function () {
        if (!document.documentElement.classList.contains('vf-ime-open') && !hasOpenTimelineDismissiblePopover()) {
          scheduleTimelineAutofill(rtShell, false);
        }
      }, 120);
    }
    attachTimelineTouchController(rtShell);
    syncTimelineArmChip(rtShell);
  }

  function syncTimelineArmChip(rtShell) {
    if (!rtShell) return;
    var lbl = rtShell.querySelector('.vf-rt-arm-label');
    if (!lbl) return;
    var trk = rtShell.getAttribute('data-vf-rt-armed-track') || 'ruler';
    var f0Drawing = Boolean(rtShell.querySelector('.rt-lane-f0.is-drawing'));
    var psDrawing = Boolean(rtShell.querySelector('.rt-lane-ps.is-drawing'));
    var text = '已激活 · 框选区间';
    if (trk === 'f0') text = f0Drawing ? '已激活 · 手绘基频' : '已激活 · 基频靶点/选区';
    else if (trk === 'tg') text = '已激活 · 音节/音素边界';
    else if (trk === 'phon') text = '已激活 · 发声态锚点';
    else if (trk === 'ps') text = psDrawing ? '已激活 · 手绘下压' : '已激活 · 声门下压';
    if (lbl.textContent !== text) lbl.textContent = text;
  }

  function disarmTimeline(rtShell) {
    if (!rtShell) return;
    rtShell.removeAttribute('data-vf-rt-armed');
    rtShell.removeAttribute('data-vf-rt-armed-track');
    syncTimelineArmChip(rtShell);
  }

  function armTimeline(rtShell, trackKey) {
    if (!rtShell) return;
    rtShell.setAttribute('data-vf-rt-armed', '1');
    rtShell.setAttribute('data-vf-rt-armed-track', trackKey || 'ruler');
    syncTimelineArmChip(rtShell);
  }

  function inferTimelineTrack(target) {
    if (!target || !target.closest) return 'ruler';
    if (target.closest('.rt-lane-f0, .f0-target-dot')) return 'f0';
    if (target.closest('.rt-lane-tg, .tg-tier, .tg-phone-blk, .tg-syl-blk, .tg-gap-blk, .seg-edge-handle, .syl-edge-handle, .gap-edge-handle')) return 'tg';
    if (target.closest('.rt-lane-phon, .phon-node')) return 'phon';
    if (target.closest('.rt-lane-ps')) return 'ps';
    if (target.closest('.rt-lane-art')) return 'art';
    return 'ruler';
  }

  function attachTimelineTouchController(rtShell) {
    if (!rtShell || rtShell.dataset.vfRtTouchGuardBound === '1') return;
    rtShell.dataset.vfRtTouchGuardBound = '1';

    var rtState = window.__VF_RT_TOUCH_STATE__ || (window.__VF_RT_TOUCH_STATE__ = {
      tapCand: null,
      suppressClickUntil: 0,
      suppressClickTarget: null,
      activeTouchCount: 0,
      rtShell: null
    });
    var ART_LOCK_SEL = '.rt-hdr-art > .rt-row-resizer, .rt-lane-art > .rt-row-resizer, .rt-hdr-art .rt-hdr-toggle';

    function clearTapCand() {
      rtState.tapCand = null;
    }

    rtShell.addEventListener('pointerdown', function (e) {
      if (!currentProfile || currentProfile.formFactor !== 'phone') return;
      if (!e.isTrusted || e.pointerType === 'mouse') return;
      var t = e.target;
      if (!t || !t.closest) return;

      // Always lock "构型" row vertical scaling & resizers
      if (t.closest(ART_LOCK_SEL)) {
        e.preventDefault();
        e.stopImmediatePropagation();
        return;
      }

      var inCanvas = Boolean(t.closest('.rt-lanes-canvas'));
      if (!inCanvas) return;
      if (t.closest('.rt-playhead-handle')) return;

      if (!e.isPrimary || rtState.activeTouchCount >= 2) {
        clearTapCand();
        e.preventDefault();
        e.stopImmediatePropagation();
        return;
      }

      if (rtShell.getAttribute('data-vf-rt-armed') === '1') {
        return;
      }

      // Disarmed: stop Vue pointerdown/setPointerCapture while allowing native browser pan-x/pan-y
      e.stopImmediatePropagation();
      rtState.rtShell = rtShell;
      rtState.tapCand = {
        pointerId: e.pointerId,
        startX: e.clientX,
        startY: e.clientY,
        startTime: Date.now(),
        target: t,
        trackKey: inferTimelineTrack(t),
        moved: false,
        longPressed: false
      };
    }, true);

    rtShell.addEventListener('click', function (e) {
      if (!currentProfile || currentProfile.formFactor !== 'phone') return;
      if (!e.isTrusted) return;
      var t = e.target;
      if (!t || !t.closest) return;

      if (t.closest(ART_LOCK_SEL)) {
        e.preventDefault();
        e.stopImmediatePropagation();
        return;
      }

      // Tool toggles disarm timeline so user can pan to destination and tap once to draw/edit
      if (t.closest('.rt-cap.accent, .kf-dot')) {
        disarmTimeline(rtShell);
      }

      if (rtState.suppressClickTarget && Date.now() <= rtState.suppressClickUntil) {
        if (t === rtState.suppressClickTarget || (rtState.suppressClickTarget.contains && rtState.suppressClickTarget.contains(t))) {
          e.preventDefault();
          e.stopImmediatePropagation();
          rtState.suppressClickTarget = null;
          rtState.suppressClickUntil = 0;
        }
      }
    }, true);

    if (!window.__VF_RT_GLOBAL_GUARD__) {
      window.__VF_RT_GLOBAL_GUARD__ = true;

      document.addEventListener('touchstart', function (e) {
        rtState.activeTouchCount = e.touches ? e.touches.length : 0;
        if (rtState.activeTouchCount >= 2) clearTapCand();
      }, { capture: true, passive: true });

      document.addEventListener('touchend', function (e) {
        rtState.activeTouchCount = e.touches ? e.touches.length : 0;
      }, { capture: true, passive: true });

      document.addEventListener('touchcancel', function () {
        rtState.activeTouchCount = 0;
        clearTapCand();
      }, { capture: true, passive: true });

      document.addEventListener('contextmenu', function (e) {
        if (rtState.tapCand && e.target && e.target.closest && e.target.closest('.rt-lanes-canvas')) {
          rtState.tapCand.longPressed = true;
          clearTapCand();
        }
      }, true);

      window.addEventListener('pointermove', function (e) {
        var cand = rtState.tapCand;
        if (!cand || e.pointerId !== cand.pointerId) return;
        if (Math.hypot(e.clientX - cand.startX, e.clientY - cand.startY) > 7) {
          cand.moved = true;
        }
      }, true);

      document.addEventListener('touchmove', function (e) {
        var cand = rtState.tapCand;
        if (!cand || !e.touches || e.touches.length !== 1) return;
        var pt = e.touches[0];
        if (Math.hypot(pt.clientX - cand.startX, pt.clientY - cand.startY) > 7) {
          cand.moved = true;
        }
      }, { capture: true, passive: true });

      window.addEventListener('pointercancel', clearTapCand, true);

      window.addEventListener('pointerup', function (e) {
        var cand = rtState.tapCand;
        if (!cand || e.pointerId !== cand.pointerId) return;
        clearTapCand();
        var activeShell = rtState.rtShell;
        if (!activeShell || !activeShell.isConnected) return;
        if (cand.moved || cand.longPressed || (Date.now() - cand.startTime >= 450)) return;
        var tgt = cand.target;
        if (!tgt || !tgt.closest) return;

        // Discrete non-mutating buttons pass straight through without arming
        if (tgt.closest('.poly-tri-btn, .kf-dot')) return;

        armTimeline(activeShell, cand.trackKey);
        var isSelectableBlock = Boolean(tgt.closest('.tg-phone-blk, .tg-syl-blk')) && !tgt.closest('.seg-edge-handle, .syl-edge-handle');
        if (!isSelectableBlock) {
          rtState.suppressClickTarget = tgt;
          rtState.suppressClickUntil = Date.now() + 350;
        }
      }, true);

      document.addEventListener('pointerdown', function (e) {
        var armedShell = document.querySelector('.rt-shell[data-vf-rt-armed="1"]');
        if (!armedShell || !e.isTrusted || e.pointerType === 'mouse') return;
        var t = e.target;
        if (!t || !t.closest) {
          disarmTimeline(armedShell);
          return;
        }
        if (
          t.closest('.rt-lanes-canvas, .vf-rt-arm-chip, .rt-toolbar, .vf-rt-pill-tray, .rt-phone-popover, .rt-phone-ctx, .rt-reading-menu, .rt-edit-dialog')
        ) {
          if (!t.closest('.rt-cap.accent')) return;
        }
        disarmTimeline(armedShell);
      }, true);
    }
  }

  function enhanceSpeechSynthesisWorkspace() {
    var rmShell = document.querySelector('.rm-shell');
    var rmBody = document.querySelector('.rm-workspace-body');
    var rmDock = document.querySelector('section.rm-dock');

    if (rmShell) {
      if (!rmShell.getAttribute('data-vf-rm-more')) {
        rmShell.setAttribute('data-vf-rm-more', 'closed');
      }
      var globalRight = rmShell.querySelector('.rm-global-bar > .subbar-group:last-of-type');
      if (globalRight && !globalRight.querySelector('.vf-rm-more-btn')) {
        var rmMoreBtn = el('button', { type: 'button', className: 'vf-subtab-btn vf-rm-more-btn vf-phone-only' }, '更多 ▾');
        rmMoreBtn.addEventListener('click', function () {
          var open = rmShell.getAttribute('data-vf-rm-more') === 'open';
          rmShell.setAttribute('data-vf-rm-more', open ? 'closed' : 'open');
          rmMoreBtn.textContent = open ? '更多 ▾' : '收起 ▴';
          rmMoreBtn.classList.toggle('active', !open);
          window.requestAnimationFrame(function () {
            window.dispatchEvent(new Event('resize'));
            scheduleTimelineAutofill(document.querySelector('.rt-shell'), false);
          });
        });
        globalRight.appendChild(rmMoreBtn);
      }
    }

    if (rmBody) {
      if (!rmBody.getAttribute('data-vf-subtab')) rmBody.setAttribute('data-vf-subtab', 'tract');
      if (!rmBody.getAttribute('data-vf-rm-balance')) rmBody.setAttribute('data-vf-rm-balance', 'balanced');
      var upper = rmBody.querySelector('.rm-upper-row');
      if (upper && !rmBody.querySelector('.vf-rm-subtabs')) {
        var bar = createSubtabBar('vf-rm-subtabs', rmBody, 'data-vf-subtab', [
          { id: 'tract', label: '声道剖面' },
          { id: 'trio', label: '声学分析' },
          { id: 'ipa', label: '音素替换' }
        ]);
        var balSeg = el('div', { className: 'vf-rm-balance-seg vf-portrait-only', role: 'group', 'aria-label': '上下分屏比例' });
        [
          { id: 'tract', label: '大声道' },
          { id: 'balanced', label: '均衡' },
          { id: 'timeline', label: '大时间轴' }
        ].forEach(function (mode) {
          var b = el('button', {
            type: 'button',
            className: 'vf-rm-bal-btn' + (rmBody.getAttribute('data-vf-rm-balance') === mode.id ? ' active' : ''),
            'data-vf-bal': mode.id
          }, mode.label);
          b.addEventListener('click', function () {
            rmBody.setAttribute('data-vf-rm-balance', mode.id);
            balSeg.querySelectorAll('.vf-rm-bal-btn').forEach(function (item) {
              item.classList.toggle('active', item === b);
            });
            window.requestAnimationFrame(function () {
              window.dispatchEvent(new Event('resize'));
              scheduleTimelineAutofill(document.querySelector('.rt-shell'), true);
            });
          });
          balSeg.appendChild(b);
        });
        bar.appendChild(balSeg);
        upper.insertBefore(bar, upper.firstChild);
      }
    }

    if (rmDock) {
      if (!rmDock.getAttribute('data-vf-g2p-more')) {
        rmDock.setAttribute('data-vf-g2p-more', 'closed');
      }
      var g2pBar = rmDock.querySelector('.rm-timeline-g2p-bar');
      if (g2pBar && !g2pBar.querySelector('.vf-g2p-more-btn')) {
        var g2pMoreBtn = el('button', { type: 'button', className: 'vf-subtab-btn vf-g2p-more-btn vf-phone-only' }, '展开 ▾');
        g2pMoreBtn.addEventListener('click', function () {
          var open = rmDock.getAttribute('data-vf-g2p-more') === 'open';
          rmDock.setAttribute('data-vf-g2p-more', open ? 'closed' : 'open');
          g2pMoreBtn.textContent = open ? '展开 ▾' : '收起 ▴';
          g2pMoreBtn.classList.toggle('active', !open);
          window.requestAnimationFrame(function () {
            window.dispatchEvent(new Event('resize'));
            scheduleTimelineAutofill(document.querySelector('.rt-shell'), false);
          });
        });
        g2pBar.appendChild(g2pMoreBtn);
      }
    }

    var rtShell = document.querySelector('.rt-shell');
    if (rtShell) {
      enhanceResearchTimeline(rtShell);
    }
  }

  function enhanceIpaWorkspace(ipaShell) {
    var ipaGrid = ipaShell.querySelector('.ipa-64-grid');
    if (!ipaShell.getAttribute('data-vf-ipa-tools')) {
      ipaShell.setAttribute('data-vf-ipa-tools', 'closed');
    }
    if (!ipaShell.getAttribute('data-vf-ipa-bottom')) {
      var savedBottom = 'closed';
      try {
        var rawBottom = window.sessionStorage.getItem(IPA_BOTTOM_USER_STATE_KEY);
        if (rawBottom === 'detail' || rawBottom === 'wave') savedBottom = rawBottom;
      } catch (_e0) {}
      ipaShell.setAttribute('data-vf-ipa-bottom', savedBottom);
    }

    // Reliable auto-check for "点击音标播放" on each fresh mount unless explicitly unchecked by user
    var toggleChk = ipaShell.querySelector('.ipa-reference-toggle input[type="checkbox"]');
    if (toggleChk && !toggleChk.getAttribute('data-vf-autoplay-bound')) {
      toggleChk.setAttribute('data-vf-autoplay-bound', '1');
      toggleChk.addEventListener('change', function () {
        try {
          window.localStorage.setItem(IPA_CLICK_PLAY_USER_OFF_KEY, toggleChk.checked ? '0' : '1');
        } catch (_e) {}
      });
      var userOff = false;
      try {
        userOff = window.localStorage.getItem(IPA_CLICK_PLAY_USER_OFF_KEY) === '1';
      } catch (_e2) {}
      if (!userOff && !toggleChk.checked) {
        window.setTimeout(function () {
          if (document.body.contains(toggleChk) && !toggleChk.checked) {
            toggleChk.click();
          }
        }, 60);
      }
    }

    // Compact collapsible filter/pose/search toggle inside .ipa-topbar (portrait)
    var ipaTopbar = ipaShell.querySelector('.ipa-topbar');
    if (ipaTopbar) {
      var toolsBtn = ipaTopbar.querySelector('.vf-ipa-tools-toggle');
      if (!toolsBtn) {
        toolsBtn = el('button', { type: 'button', className: 'vf-subtab-btn vf-ipa-tools-toggle vf-portrait-only' }, '筛选 ▾');
        toolsBtn.addEventListener('click', function () {
          var open = ipaShell.getAttribute('data-vf-ipa-tools') === 'open';
          ipaShell.setAttribute('data-vf-ipa-tools', open ? 'closed' : 'open');
          toolsBtn.textContent = open ? '筛选 ▾' : '收起 ▴';
          toolsBtn.classList.toggle('active', !open);
          window.requestAnimationFrame(function () { window.dispatchEvent(new Event('resize')); });
        });
        var tbLeft = ipaTopbar.querySelector('.ipa-tb-left') || ipaTopbar;
        tbLeft.appendChild(toolsBtn);
      }
    }

    function setIpaBottomState(nextState) {
      var cur = ipaShell.getAttribute('data-vf-ipa-bottom') || 'closed';
      var resolved = nextState;
      if (nextState === cur) resolved = 'closed';
      ipaShell.setAttribute('data-vf-ipa-bottom', resolved);
      try { window.sessionStorage.setItem(IPA_BOTTOM_USER_STATE_KEY, resolved); } catch (_e3) {}
      syncIpaDockUi();
      window.requestAnimationFrame(function () { window.dispatchEvent(new Event('resize')); });
    }

    function syncIpaDockUi() {
      var state = ipaShell.getAttribute('data-vf-ipa-bottom') || 'closed';
      var symNode = ipaShell.querySelector('.ipa-right-pane .ipa-hero-glyph');
      var zhNode = ipaShell.querySelector('.ipa-right-pane .ipa-hero-zh > span:first-child');
      var sym = symNode ? symNode.textContent.trim() : '';
      var zh = zhNode ? zhNode.textContent.trim() : '';

      var dockBar = ipaShell.querySelector('.vf-ipa-dockbar');
      if (dockBar) {
        var symBtn = dockBar.querySelector('.vf-ipa-dock-sym');
        if (symBtn) {
          setTextIfChanged(symBtn, sym ? ('[' + sym + '] ' + (zh || '查看构音')) : '点击音标播放或查看详情');
        }
        var dBtn = dockBar.querySelector('[data-vf-ipa-act="detail"]');
        var wBtn = dockBar.querySelector('[data-vf-ipa-act="wave"]');
        if (dBtn) {
          dBtn.classList.toggle('active', state === 'detail');
          setTextIfChanged(dBtn, state === 'detail' ? '详情 ▾' : '声道·详情 ▴');
        }
        if (wBtn) {
          wBtn.classList.toggle('active', state === 'wave');
          setTextIfChanged(wBtn, state === 'wave' ? '波形 ▾' : '波形·下载 ▴');
        }
      }

      var sheetHdr = ipaShell.querySelector('.vf-ipa-sheet-hdr');
      if (sheetHdr) {
        var titleEl = sheetHdr.querySelector('.vf-ipa-sheet-title');
        if (titleEl) {
          setTextIfChanged(titleEl, sym ? ('[' + sym + '] ' + (zh || '构音细节与 2D 声道')) : '构音细节与 2D 声道');
        }
      }
    }

    if (ipaGrid) {
      var rightPane = ipaGrid.querySelector('.ipa-right-pane');
      if (rightPane) {
        var hdr = rightPane.querySelector('.vf-ipa-sheet-hdr');
        if (!hdr) {
          hdr = el(
            'div',
            { className: 'vf-ipa-sheet-hdr vf-subtab-bar vf-portrait-only' },
            '<span class="vf-ipa-sheet-title">构音细节与 2D 声道</span><button type="button" class="vf-subtab-btn vf-ipa-sheet-close">收起 ▾</button>'
          );
          hdr.querySelector('.vf-ipa-sheet-close').addEventListener('click', function () {
            setIpaBottomState('closed');
          });
          rightPane.insertBefore(hdr, rightPane.firstChild);
        }
      }

      // Single 36px bottom dockbar replacing stacked wave/download/detail bars in portrait
      if (!ipaGrid.querySelector('.vf-ipa-dockbar')) {
        var dock = el('div', { className: 'vf-ipa-dockbar vf-portrait-only' });
        dock.innerHTML = ''
          + '<button type="button" class="vf-ipa-dock-sym" title="查看当前音标详情"></button>'
          + '<div class="vf-ipa-dock-actions">'
          + '  <button type="button" class="vf-subtab-btn" data-vf-ipa-act="detail">声道·详情 ▴</button>'
          + '  <button type="button" class="vf-subtab-btn" data-vf-ipa-act="wave">波形·下载 ▴</button>'
          + '</div>';
        dock.querySelector('.vf-ipa-dock-sym').addEventListener('click', function () {
          setIpaBottomState('detail');
        });
        dock.querySelector('[data-vf-ipa-act="detail"]').addEventListener('click', function () {
          setIpaBottomState('detail');
        });
        dock.querySelector('[data-vf-ipa-act="wave"]').addEventListener('click', function () {
          setIpaBottomState('wave');
        });
        ipaGrid.appendChild(dock);
      }
      syncIpaDockUi();
    }
  }

  function classifyTechChartKind(titleText) {
    var t = String(titleText || '');
    if (/雷达|USC-TIMIT/i.test(t)) return { kind: 'radar' };
    if (/图\s*6|闭环.*对照|Vocoder|图\s*5|各语种|7\s*语种/i.test(t)) return { kind: 'wide-dense' };
    if (/图\s*1|图\s*2|语料|实录|预算|参数量/i.test(t)) return { kind: 'wide' };
    return { kind: 'standard' };
  }

  function syncTechChartModalsImmediate() {
    var changed = false;
    document.querySelectorAll('.tech-chart-modal').forEach(function (modal) {
      var headSpan = modal.querySelector('.p-head span');
      var info = classifyTechChartKind(headSpan ? headSpan.textContent : '');
      if (modal.getAttribute('data-vf-chart-kind') !== info.kind) {
        modal.setAttribute('data-vf-chart-kind', info.kind);
        changed = true;
      }
    });
    return changed;
  }

  function enhanceGuideAndReportHelpers() {
    var needResize = false;
    document.querySelectorAll('.tech-chart-card').forEach(function (card) {
      var titleEl = card.querySelector('.tech-chart-title-row strong');
      var info = classifyTechChartKind(titleEl ? titleEl.textContent : '');
      if (card.getAttribute('data-vf-chart-kind') !== info.kind) {
        card.setAttribute('data-vf-chart-kind', info.kind);
        needResize = true;
      }
      var stage = card.querySelector('.tech-chart-stage');
      var needsScroll = info.kind !== 'radar' && Boolean(stage && card.clientWidth > 0 && stage.scrollWidth > card.clientWidth + 4);
      var scrollAttr = needsScroll ? '1' : '0';
      if (card.getAttribute('data-vf-chart-scrollable') !== scrollAttr) {
        card.setAttribute('data-vf-chart-scrollable', scrollAttr);
      }
    });

    if (syncTechChartModalsImmediate()) {
      needResize = true;
    }

    if (needResize) {
      window.requestAnimationFrame(function () { window.dispatchEvent(new Event('resize')); });
    }

    document.querySelectorAll('.set-nav').forEach(function (nav) {
      if (nav.dataset.vfNavScrollBound === '1') return;
      nav.dataset.vfNavScrollBound = '1';
      nav.addEventListener('click', function (ev) {
        var btn = ev.target && ev.target.closest ? ev.target.closest('.nav-item, .nav-sub-btn, .rep-nav-item, .guide-nav-item') : null;
        if (!btn) return;
        window.requestAnimationFrame(function () {
          try { btn.scrollIntoView({ inline: 'nearest', block: 'nearest', behavior: 'smooth' }); } catch (_e) {}
        });
      });
    });

    document.querySelectorAll('.gib-shell').forEach(function (gib) {
      if (gib.dataset.vfGibBound === '1') return;
      gib.dataset.vfGibBound = '1';
      gib.addEventListener('click', function () {
        window.requestAnimationFrame(function () {
          var activeChip = gib.querySelector('.gib-pills .gib-chip.active');
          if (activeChip && activeChip.scrollIntoView) {
            try { activeChip.scrollIntoView({ inline: 'center', block: 'nearest', behavior: 'smooth' }); } catch (_e) {}
          }
        });
      });
    });
  }

  function enhanceWorkbenchSubtabs() {
    var isPhone = currentProfile && currentProfile.formFactor === 'phone';
    if (!isPhone) return;

    // 1. Speech Synthesis + ResearchTimeline mobile-first ergonomics
    enhanceSpeechSynthesisWorkspace();

    // 2. IPA+ Plus portrait ergonomics + click-to-play auto-init + single 36px dockbar
    var ipaShell = document.querySelector('.ipa-overlay-shell');
    if (ipaShell) {
      enhanceIpaWorkspace(ipaShell);
    }

    // 3. Dialect Dictionary sub-tabs (Portrait) + Library Drawer button (Landscape) + auto tab flow
    var pdShell = document.querySelector('.pd-shell');
    if (pdShell) {
      injectDrawerCloseButton(pdShell.querySelector('.pd-library'), pdShell);
      if (!pdShell.querySelector('.vf-pd-subtabs')) {
        if (!pdShell.getAttribute('data-vf-subtab')) pdShell.setAttribute('data-vf-subtab', 'list');
        var pdBar = createSubtabBar('vf-pd-subtabs', pdShell, 'data-vf-subtab', [
          { id: 'library', label: '词典库', portraitOnly: true },
          { id: 'list', label: '词条·音典', portraitOnly: true },
          { id: 'editor', label: '详情·编辑' },
          { id: 'tools', label: '工具·引用' }
        ]);
        var libBtn = el('button', { type: 'button', className: 'vf-subtab-btn vf-landscape-only' }, '词典抽屉');
        libBtn.addEventListener('click', function () {
          var open = pdShell.getAttribute('data-vf-drawer') === 'library';
          pdShell.setAttribute('data-vf-drawer', open ? '' : 'library');
          libBtn.classList.toggle('active', !open);
          syncDrawerScrim();
        });
        pdBar.appendChild(libBtn);
        pdShell.insertBefore(pdBar, pdShell.firstChild);
      }

      // Dynamically align right-two subtab labels when DialectStudioView (sandhi + tone studio) is mounted
      var hasDialectStudio = Boolean(pdShell.querySelector('.dia-tools, .pd-editor-tabs'));
      var pdEditorTabBtn = pdShell.querySelector('.vf-pd-subtabs [data-vf-tab-id="editor"]');
      var pdToolsTabBtn = pdShell.querySelector('.vf-pd-subtabs [data-vf-tab-id="tools"]');
      setTextIfChanged(pdEditorTabBtn, hasDialectStudio ? '编辑·变调' : '详情·编辑');
      setTextIfChanged(pdToolsTabBtn, hasDialectStudio ? '调型·工具' : '工具·引用');

      // One-time initial collapse of verbose timing details on Phone so DialectStudioView surfaces above the fold
      if (document.documentElement.classList.contains('vf-android-phone')) {
        var timingAdv = pdShell.querySelector('.pd-tools .pd-timing-advanced');
        if (timingAdv && timingAdv.dataset.vfInitCollapsed !== '1') {
          timingAdv.dataset.vfInitCollapsed = '1';
          timingAdv.removeAttribute('open');
        }
      }

      if (!pdShell.dataset.vfPdAutoNav) {
        pdShell.dataset.vfPdAutoNav = '1';
        pdShell.addEventListener('click', function (ev) {
          var t = ev.target;
          if (!t || !t.closest) return;
          var root = document.documentElement;
          var isPhone = root.classList.contains('vf-android-phone');
          var isPortrait = isPhone && root.classList.contains('vf-orient-portrait');
          var isLandscape = isPhone && root.classList.contains('vf-orient-landscape');
          if (!isPortrait && !isLandscape) return;

          var srcBtn = t.closest('.pd-library .pd-source');
          if (srcBtn && !t.closest('.pd-pin-toggle')) {
            if (isPortrait) {
              setSubtab(pdShell, 'data-vf-subtab', 'list', '.vf-pd-subtabs');
            } else if (isLandscape && pdShell.getAttribute('data-vf-drawer') === 'library') {
              pdShell.setAttribute('data-vf-drawer', '');
              var dBtn = pdShell.querySelector('.vf-pd-subtabs .vf-landscape-only:not([data-vf-tab-id])');
              if (dBtn) dBtn.classList.remove('active');
              syncDrawerScrim();
            }
            return;
          }

          var rowBtn = t.closest('.pd-list .pd-row');
          if (rowBtn && !t.closest('.pd-row-actions, button, input, select, a')) {
            if (isPortrait) {
              setSubtab(pdShell, 'data-vf-subtab', 'editor', '.vf-pd-subtabs');
            } else if (isLandscape && pdShell.getAttribute('data-vf-subtab') === 'tools') {
              setSubtab(pdShell, 'data-vf-subtab', 'editor', '.vf-pd-subtabs');
            }
            return;
          }

          // Clicking "+ 新增" in .pd-list header opens new-entry form inside .pd-editor
          var listHeadBtn = t.closest('.pd-list > .p-head button');
          if (listHeadBtn && !pdShell.querySelector('.pd-mcp-mode-bar')) {
            if (isPortrait || (isLandscape && pdShell.getAttribute('data-vf-subtab') === 'tools')) {
              setSubtab(pdShell, 'data-vf-subtab', 'editor', '.vf-pd-subtabs');
            }
            return;
          }

          // Clicking "打开已固定词典" in .pd-editor switches back to .pd-list on Portrait
          var readingActBtn = t.closest('.pd-editor .pd-reading-actions button');
          if (isPortrait && readingActBtn && (readingActBtn.textContent || '').indexOf('打开已固定词典') !== -1) {
            setSubtab(pdShell, 'data-vf-subtab', 'list', '.vf-pd-subtabs');
            return;
          }

          // Actions inside .pd-tools .pd-tool-actions
          var toolActBtn = t.closest('.pd-tools .pd-tool-actions button');
          if (toolActBtn) {
            var actTxt = (toolActBtn.textContent || '').trim();
            if (isPortrait && actTxt.indexOf('使用音典原表升级') !== -1) {
              setSubtab(pdShell, 'data-vf-subtab', 'list', '.vf-pd-subtabs');
              return;
            }
            if (actTxt.indexOf('重命名') !== -1 || actTxt.indexOf('删除词典') !== -1) {
              window.requestAnimationFrame(function () {
                window.requestAnimationFrame(function () {
                  var inlineForm = pdShell.querySelector('.pd-tools-body form.pd-form, .pd-tools-body section.pd-delete-confirm');
                  if (inlineForm && inlineForm.scrollIntoView) {
                    inlineForm.scrollIntoView({ behavior: 'smooth', block: 'center' });
                  }
                });
              });
              return;
            }
          }

          // Clicking "代入沙盒" or "运行沙盒校验" scrolls the sandbox/trace bar into view and highlights it
          var sandhiBtn = t.closest('.dia-rule-head-acts button:not(.icon-only), .dia-rule-toolbar button');
          if (sandhiBtn) {
            var sTxt = (sandhiBtn.textContent || '').trim();
            if (sTxt.indexOf('代入沙盒') !== -1 || sTxt.indexOf('运行沙盒校验') !== -1) {
              window.requestAnimationFrame(function () {
                window.requestAnimationFrame(function () {
                  var target = pdShell.querySelector('.dia-sandhi-panel .dia-trace-bar')
                    || pdShell.querySelector('.dia-sandhi-panel .sandbox-box');
                  if (target) {
                    if (target.scrollIntoView) target.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
                    target.classList.remove('vf-sandbox-flash');
                    void target.offsetWidth;
                    target.classList.add('vf-sandbox-flash');
                    window.setTimeout(function () { target.classList.remove('vf-sandbox-flash'); }, 750);
                  }
                });
              });
              return;
            }
          }

          // Clicking quick template insert ("+ 词项特例" etc.) or "新增规则" scrolls the newly appended card into view
          var addRuleBtn = t.closest('.dia-syntax-body .dia-head-ctrls button, .dia-rule-toolbar button');
          if (addRuleBtn) {
            var addTxt = (addRuleBtn.textContent || '').trim();
            if (addTxt.indexOf('新增规则') !== -1 || addTxt.indexOf('+ ') === 0) {
              window.requestAnimationFrame(function () {
                window.requestAnimationFrame(function () {
                  var cards = pdShell.querySelectorAll('.dia-sandhi-panel .dia-rule');
                  var lastCard = cards.length ? cards[cards.length - 1] : null;
                  if (lastCard && lastCard.scrollIntoView) {
                    lastCard.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
                  }
                });
              });
              return;
            }
          }

          // Clicking unpin (`已固定`) in portrait list may open confirmation inside .pd-editor/.pd-tools
          if (isPortrait && t.closest('.pd-list .pd-mcp-row .pd-row-actions button')) {
            window.requestAnimationFrame(function () {
              window.requestAnimationFrame(function () {
                var confirmEl = pdShell.querySelector('section.pd-delete-confirm[aria-label="取消固定已修改词典确认"]');
                if (confirmEl) {
                  setSubtab(pdShell, 'data-vf-subtab', confirmEl.closest('.pd-tools') ? 'tools' : 'editor', '.vf-pd-subtabs');
                }
              });
            });
          }
        });
      }

      // Inject Android file-picker guidance inside MCPDict Hub dropzone
      var mcpDropzone = pdShell.querySelector('.pd-list .pd-mcp-pad .pd-dropzone');
      if (mcpDropzone && !mcpDropzone.querySelector('.vf-mcp-android-hint')) {
        var actionsRow = mcpDropzone.querySelector('.pd-actions');
        var hint = el(
          'p',
          { className: 'vf-mcp-android-hint muted' },
          'Android 端可直接切到上方「官方仓库按点下载」在线搜索拉取单张方言/古音表，或点上方「选择本地 MCPDict.APK 或 mcpdict.db」从手机文件管理器离线挂载整包。'
        );
        if (actionsRow && actionsRow.nextSibling) {
          mcpDropzone.insertBefore(hint, actionsRow.nextSibling);
        } else {
          mcpDropzone.appendChild(hint);
        }
      }
    }

    // 4. Arranger vertical stacked collapsible + 3-mode touch controller + Temp Landscape
    var arrWs = document.querySelector('.arranger-workspace');
    var arrTb = document.querySelector('.arranger-toolbar');
    if (arrWs) {
      enhanceArrangerWorkspace(arrWs, arrTb);
    }

    // 4b. PhoneticExplore mobile-first sub-tabs, contextual audition dockbar, & reader density
    var pexView = document.querySelector('.pex-view');
    if (pexView) {
      enhancePhoneticExplore(pexView);
    }

    // 5. Mirror Reconstruction sub-tabs (Portrait) + Controls drawer (Landscape)
    var m27Root = document.querySelector('.reconstruction');
    if (m27Root) {
      injectDrawerCloseButton(m27Root.querySelector('.m27-left-col'), m27Root);
      if (!m27Root.querySelector('.vf-m27-subtabs')) {
        if (!m27Root.getAttribute('data-vf-subtab')) m27Root.setAttribute('data-vf-subtab', 'ctrl');
        var m27Bar = createSubtabBar('vf-m27-subtabs', m27Root, 'data-vf-subtab', [
          { id: 'ctrl', label: '录音与控制', portraitOnly: true },
          { id: 'center', label: '语谱与轨迹', portraitOnly: true },
          { id: 'right', label: '声道解剖', portraitOnly: true }
        ]);
        var m27DrawerBtn = el('button', { type: 'button', className: 'vf-subtab-btn vf-landscape-only' }, '录音控制抽屉');
        m27DrawerBtn.addEventListener('click', function () {
          var open = m27Root.getAttribute('data-vf-drawer') === 'ctrl';
          m27Root.setAttribute('data-vf-drawer', open ? '' : 'ctrl');
          m27DrawerBtn.classList.toggle('active', !open);
          syncDrawerScrim();
        });
        m27Bar.appendChild(m27DrawerBtn);
        m27Root.insertBefore(m27Bar, m27Root.firstChild);
      }
    }

    // 6. Voice Mixer portrait mode switcher (音源与预设 / 调制曲线 / 全览) + live preset summary chip
    var mxWs = document.querySelector('.mx-workspace');
    if (mxWs) {
      if (!mxWs.getAttribute('data-vf-mx-view')) mxWs.setAttribute('data-vf-mx-view', 'all');
      var mxBar = mxWs.querySelector('.vf-mx-rail-bar');
      if (!mxBar) {
        mxBar = createSubtabBar('vf-mx-rail-bar vf-portrait-only', mxWs, 'data-vf-mx-view', [
          { id: 'rail', label: '音源与预设' },
          { id: 'stage', label: '调制曲线' },
          { id: 'all', label: '全览' }
        ]);
        mxBar.classList.add('vf-portrait-only');
        var presetChip = el('button', {
          type: 'button',
          className: 'vf-mx-active-chip',
          title: '点击切换目标发声态或查看音源设置'
        }, '');
        presetChip.addEventListener('click', function () {
          setSubtab(mxWs, 'data-vf-mx-view', 'rail', '.vf-mx-rail-bar');
          mxWs.scrollTop = 0;
        });
        mxBar.querySelectorAll('.vf-subtab-btn[data-vf-tab-id]').forEach(function (b) {
          b.addEventListener('click', function () {
            mxWs.scrollTop = 0;
          });
        });
        mxBar.appendChild(presetChip);
        mxWs.insertBefore(mxBar, mxWs.firstChild);
      }
      var chip = mxBar.querySelector('.vf-mx-active-chip');
      if (chip) {
        var activePresetEl = mxWs.querySelector('.mx-preset-card.active strong');
        var dualTag = mxWs.querySelector('.mx-curve-head .tree-tag');
        var lbl = activePresetEl ? activePresetEl.textContent.trim()
          : (dualTag ? dualTag.textContent.trim() : 'VoQS 预设');
        if (chip.textContent !== lbl) chip.textContent = lbl;
      }
    }

    // 7. Guide Blueprints pill scroll sync & Overlay set-nav chapter scroll + TechChart crisp responsive sizing
    enhanceGuideAndReportHelpers();

    // 7. Continuum sub-tabs (Portrait) + Collapse Config (Landscape)
    var contShell = document.querySelector('.cont-shell');
    if (contShell && !contShell.querySelector('.vf-cont-subtabs')) {
      if (!contShell.getAttribute('data-vf-subtab')) contShell.setAttribute('data-vf-subtab', 'grid');
      var contBar = createSubtabBar('vf-cont-subtabs', contShell, 'data-vf-subtab', [
        { id: 'left', label: '端点与参数', portraitOnly: true },
        { id: 'grid', label: '连续统矩阵', portraitOnly: true }
      ]);
      var colBtn = el('button', { type: 'button', className: 'vf-subtab-btn vf-landscape-only' }, '收起参数栏');
      colBtn.addEventListener('click', function () {
        var c = contShell.getAttribute('data-vf-cont-collapsed') === '1';
        contShell.setAttribute('data-vf-cont-collapsed', c ? '0' : '1');
        colBtn.textContent = c ? '收起参数栏' : '展开参数栏';
      });
      contBar.appendChild(colBtn);
      contShell.insertBefore(contBar, contShell.firstChild);
    }

    // 8. Studio Stage command bar Media/Inspector drawers, Collapsible Monitor & Temp Landscape toggle
    var ssCmd = document.querySelector('.ss-commandbar');
    var ssShell = document.querySelector('.ss-shell');
    if (ssCmd && ssShell) {
      if (!ssShell.getAttribute('data-vf-stage-monitor')) ssShell.setAttribute('data-vf-stage-monitor', 'open');
      injectDrawerCloseButton(ssShell.querySelector('.ss-media'), ssShell, true);
      injectDrawerCloseButton(ssShell.querySelector('.ss-right'), ssShell, true);
      if (!ssCmd.querySelector('.vf-ss-controls')) {
        var box = el('span', { className: 'vf-ss-controls vf-phone-only', style: 'display:inline-flex;gap:4px;align-items:center;' });
        var monBtn = el('button', { type: 'button', className: 'vf-subtab-btn vf-portrait-only' }, '收起监看');
        var mBtn = el('button', { type: 'button', className: 'vf-subtab-btn' }, '素材');
        var iBtn = el('button', { type: 'button', className: 'vf-subtab-btn' }, '属性');
        monBtn.addEventListener('click', function () {
          var collapsed = ssShell.getAttribute('data-vf-stage-monitor') === 'collapsed';
          ssShell.setAttribute('data-vf-stage-monitor', collapsed ? 'open' : 'collapsed');
          monBtn.textContent = collapsed ? '收起监看' : '展开监看';
          monBtn.classList.toggle('active', !collapsed);
          window.requestAnimationFrame(function () { window.dispatchEvent(new Event('resize')); });
        });
        mBtn.addEventListener('click', function () {
          var open = ssShell.getAttribute('data-vf-drawer') === 'media';
          ssShell.setAttribute('data-vf-drawer', open ? '' : 'media');
          syncDrawerScrim();
        });
        iBtn.addEventListener('click', function () {
          var open = ssShell.getAttribute('data-vf-drawer') === 'inspector';
          ssShell.setAttribute('data-vf-drawer', open ? '' : 'inspector');
          syncDrawerScrim();
        });
        box.appendChild(monBtn);
        box.appendChild(mBtn);
        box.appendChild(iBtn);
        appendTempLandscapeButton(box, '横屏剪辑');
        ssCmd.insertBefore(box, ssCmd.firstChild);
      }
    }

    // Release temporary landscape lock when leaving Arranger & Stage
    if (!arrWs && !ssShell && currentProfile && currentProfile.tempOrientation) {
      if (window.VoxFiguraAndroid && window.VoxFiguraAndroid.setTempOrientation) {
        window.VoxFiguraAndroid.setTempOrientation('');
      }
    }
    syncDrawerScrim();
  }

  function enhanceArrangerWorkspace(arrWs, arrTb) {
    if (!arrWs) return;
    if (!arrWs.getAttribute('data-vf-arr-lyrics')) arrWs.setAttribute('data-vf-arr-lyrics', 'closed');
    if (!arrWs.getAttribute('data-vf-arr-tools')) arrWs.setAttribute('data-vf-arr-tools', 'closed');
    if (!arrWs.getAttribute('data-vf-arr-touch')) arrWs.setAttribute('data-vf-arr-touch', 'browse');
    if (!arrWs.getAttribute('data-vf-arr-armed')) arrWs.setAttribute('data-vf-arr-armed', '0');

    injectDrawerCloseButton(arrWs.querySelector('.lyrics-panel'), arrWs);

    function syncTouchUi() {
      var mode = arrWs.getAttribute('data-vf-arr-touch') || 'browse';
      arrWs.querySelectorAll('.vf-arr-touch-btn').forEach(function (btn) {
        btn.classList.toggle('active', btn.getAttribute('data-vf-arr-mode') === mode);
      });
      var armedBar = arrWs.querySelector('.vf-arr-armed-bar');
      if (armedBar) {
        var curNote = arrWs.querySelector('.roll-note.current');
        if (arrWs.getAttribute('data-vf-arr-armed') === '1' && !curNote) {
          arrWs.setAttribute('data-vf-arr-armed', '0');
        }
        var lblEl = armedBar.querySelector('.vf-arr-armed-lbl');
        if (lblEl && curNote) {
          var nTxt = (curNote.textContent || '').trim().replace(/\s+/g, ' ');
          setTextIfChanged(lblEl, nTxt ? ('已选: ' + nTxt.slice(0, 14)) : '已选音符');
        }
      }
    }

    function setArrTouchMode(nextMode, syncUpstreamTools) {
      arrWs.setAttribute('data-vf-arr-touch', nextMode);
      if (syncUpstreamTools) {
        var toolBtns = [].slice.call(arrWs.querySelectorAll('.roll-tools-seg button'));
        var selectBtn = toolBtns[0];
        var pencilBtn = toolBtns[1];
        if (nextMode === 'browse' || nextMode === 'edit') {
          arrWs.querySelectorAll('.lyric-assist-bar button.primary').forEach(function (b) {
            if (/逐字画旋律/.test(b.textContent || '') || (nextMode === 'browse' && /拖选音符配词/.test(b.textContent || ''))) {
              b.click();
            }
          });
          if (selectBtn && !selectBtn.classList.contains('active')) selectBtn.click();
        } else if (nextMode === 'draw') {
          var assistDraw = [].slice.call(arrWs.querySelectorAll('.lyric-assist-bar button:not(:disabled)')).find(function (b) {
            return /逐字画旋律/.test(b.textContent || '');
          });
          if (assistDraw) {
            if (!assistDraw.classList.contains('primary')) assistDraw.click();
          } else if (pencilBtn && !pencilBtn.classList.contains('active')) {
            pencilBtn.click();
          }
        }
      }
      syncTouchUi();
    }

    if (!arrWs.querySelector('.vf-arr-subtabs')) {
      var arrBar = el('div', { className: 'vf-subtab-bar vf-phone-only vf-arr-subtabs' });

      var lyricsBtn = el('button', { type: 'button', className: 'vf-subtab-btn vf-portrait-only' }, '歌词·声部 ▾');
      lyricsBtn.addEventListener('click', function () {
        var open = arrWs.getAttribute('data-vf-arr-lyrics') === 'open';
        arrWs.setAttribute('data-vf-arr-lyrics', open ? 'closed' : 'open');
        lyricsBtn.textContent = open ? '歌词·声部 ▾' : '收起歌词 ▴';
        lyricsBtn.classList.toggle('active', !open);
        window.requestAnimationFrame(function () { window.dispatchEvent(new Event('resize')); });
      });
      arrBar.appendChild(lyricsBtn);

      var arrToolsBtn = el('button', { type: 'button', className: 'vf-subtab-btn' }, '工具·缩放 ▾');
      arrToolsBtn.addEventListener('click', function () {
        var open = arrWs.getAttribute('data-vf-arr-tools') === 'open';
        arrWs.setAttribute('data-vf-arr-tools', open ? 'closed' : 'open');
        arrToolsBtn.textContent = open ? '工具·缩放 ▾' : '收起缩放 ▴';
        arrToolsBtn.classList.toggle('active', !open);
        window.requestAnimationFrame(function () { window.dispatchEvent(new Event('resize')); });
      });
      arrBar.appendChild(arrToolsBtn);

      var lyricsDrawerBtn = el('button', { type: 'button', className: 'vf-subtab-btn vf-landscape-only' }, '轨/词抽屉');
      lyricsDrawerBtn.addEventListener('click', function () {
        var open = arrWs.getAttribute('data-vf-drawer') === 'lyrics';
        arrWs.setAttribute('data-vf-drawer', open ? '' : 'lyrics');
        lyricsDrawerBtn.classList.toggle('active', !open);
        syncDrawerScrim();
      });
      arrBar.appendChild(lyricsDrawerBtn);
      if (arrTb) appendTempLandscapeButton(arrBar, '横屏编曲');

      var touchSeg = el('div', { className: 'vf-arr-touch-seg', role: 'group', 'aria-label': '触控模式' });
      [
        { id: 'browse', label: '浏览' },
        { id: 'edit', label: '编辑' },
        { id: 'draw', label: '画笔' }
      ].forEach(function (m) {
        var tBtn = el('button', { type: 'button', className: 'vf-arr-touch-btn', 'data-vf-arr-mode': m.id }, m.label);
        tBtn.addEventListener('click', function () {
          if (m.id !== 'browse') arrWs.setAttribute('data-vf-arr-armed', '0');
          setArrTouchMode(m.id, true);
        });
        touchSeg.appendChild(tBtn);
      });
      arrBar.appendChild(touchSeg);
      arrWs.insertBefore(arrBar, arrWs.firstChild);
    }

    var rollPanel = arrWs.querySelector('.roll-panel');
    if (rollPanel && !rollPanel.querySelector('.vf-arr-armed-bar')) {
      var armedBar = el('div', { className: 'vf-arr-armed-bar vf-phone-only', role: 'toolbar', 'aria-label': '音符微调' });
      armedBar.innerHTML = ''
        + '<span class="vf-arr-armed-lbl">已选音符</span>'
        + '<div class="vf-arr-armed-acts">'
        + '  <button type="button" class="vf-arr-act-btn" data-vf-note-act="down">-1</button>'
        + '  <button type="button" class="vf-arr-act-btn" data-vf-note-act="up">+1</button>'
        + '  <button type="button" class="vf-arr-act-btn" data-vf-note-act="voice">微调</button>'
        + '  <button type="button" class="vf-arr-act-btn" data-vf-note-act="lyric">改词</button>'
        + '  <button type="button" class="vf-arr-act-btn danger" data-vf-note-act="del">删音</button>'
        + '  <button type="button" class="vf-arr-act-btn" data-vf-note-act="done" aria-label="完成选择">完成</button>'
        + '</div>';
      armedBar.addEventListener('click', function (ev) {
        var b = ev.target && ev.target.closest ? ev.target.closest('[data-vf-note-act]') : null;
        if (!b) return;
        var act = b.getAttribute('data-vf-note-act');
        var curNote = arrWs.querySelector('.roll-note.current');
        if (act === 'done') {
          arrWs.setAttribute('data-vf-arr-armed', '0');
          syncTouchUi();
          return;
        }
        if (!curNote) {
          arrWs.setAttribute('data-vf-arr-armed', '0');
          syncTouchUi();
          return;
        }
        if (act === 'down') {
          curNote.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', code: 'ArrowDown', bubbles: true, cancelable: true }));
        } else if (act === 'up') {
          curNote.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowUp', code: 'ArrowUp', bubbles: true, cancelable: true }));
        } else if (act === 'voice') {
          curNote.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', bubbles: true, cancelable: true }));
        } else if (act === 'lyric') {
          window.__VF_ALLOW_DBLCLICK__ = true;
          try {
            curNote.dispatchEvent(new MouseEvent('dblclick', { bubbles: true, cancelable: true }));
          } finally {
            window.__VF_ALLOW_DBLCLICK__ = false;
          }
        } else if (act === 'del') {
          curNote.dispatchEvent(new KeyboardEvent('keydown', { key: 'Delete', code: 'Delete', bubbles: true, cancelable: true }));
          arrWs.setAttribute('data-vf-arr-armed', '0');
        }
        window.requestAnimationFrame(syncTouchUi);
      });
      var rollHelp = rollPanel.querySelector('.roll-help');
      if (rollHelp) rollPanel.insertBefore(armedBar, rollHelp);
      else rollPanel.appendChild(armedBar);
    }

    if (arrWs.dataset.vfArrControllerBound !== '1') {
      arrWs.dataset.vfArrControllerBound = '1';

      // Bidirectional sync with upstream roll tool buttons & track switching
      arrWs.addEventListener('click', function (e) {
        if (!e.isTrusted) return;
        var t = e.target;
        if (!t || !t.closest) return;
        if (t.closest('.track-row')) {
          arrWs.setAttribute('data-vf-arr-armed', '0');
          arrWs.setAttribute('data-vf-arr-touch', 'browse');
          window.requestAnimationFrame(syncTouchUi);
          return;
        }
        if (t.closest('.roll-tools-seg button, .lyric-assist-bar button')) {
          window.requestAnimationFrame(function () {
            var activeTool = arrWs.querySelector('.roll-tools-seg button.active');
            var toolLbl = activeTool ? (activeTool.textContent || '') : '';
            var assistActive = [].slice.call(arrWs.querySelectorAll('.lyric-assist-bar button.primary'));
            var assistLbl = assistActive.map(function (b) { return b.textContent || ''; }).join(' ');
            if (/逐字画旋律/.test(assistLbl) || /画音符|手绘|擦除/.test(toolLbl)) {
              arrWs.setAttribute('data-vf-arr-touch', 'draw');
            } else if (/拖选音符配词/.test(assistLbl) || /选段/.test(toolLbl)) {
              arrWs.setAttribute('data-vf-arr-touch', 'edit');
            } else if (/选择/.test(toolLbl)) {
              arrWs.setAttribute('data-vf-arr-touch', 'browse');
            }
            syncTouchUi();
          });
        }
      });

      var rollSyncRaf = 0;
      var rollObs = new MutationObserver(function () {
        if (rollSyncRaf) return;
        rollSyncRaf = window.requestAnimationFrame(function () {
          rollSyncRaf = 0;
          syncTouchUi();
        });
      });
      var obsHost = arrWs.querySelector('.piano-scroll') || rollPanel;
      if (obsHost) {
        rollObs.observe(obsHost, { subtree: true, childList: true, attributes: true, attributeFilter: ['class'] });
      }
    }

    var scroller = arrWs.querySelector('.piano-scroll');
    if (scroller && scroller.dataset.vfArrTouchBound !== '1') {
      scroller.dataset.vfArrTouchBound = '1';

      var arrState = window.__VF_ARR_TOUCH_STATE__ || (window.__VF_ARR_TOUCH_STATE__ = {
        tapState: null,
        pinch: null,
        waitAllUp: false,
        pinchCooldownUntil: 0,
        arrWs: null,
        syncTouchUi: null
      });
      arrState.arrWs = arrWs;
      arrState.syncTouchUi = syncTouchUi;
      var firstTouchTarget = null;
      var firstPointerId = null;

      function cancelFingerOne() {
        if (!firstTouchTarget || !firstTouchTarget.isConnected) return;
        try {
          firstTouchTarget.dispatchEvent(new PointerEvent('pointercancel', {
            bubbles: true, cancelable: true, pointerId: firstPointerId || 1
          }));
          firstTouchTarget.dispatchEvent(new PointerEvent('lostpointercapture', {
            bubbles: true, pointerId: firstPointerId || 1
          }));
        } catch (_e) {}
        firstTouchTarget = null;
        firstPointerId = null;
      }

      // 2-finger pinch + 2-finger pan engine (dedicated capture + passive:false)
      scroller.addEventListener('touchstart', function (e) {
        if (!currentProfile || currentProfile.formFactor !== 'phone') return;
        arrState.arrWs = arrWs;
        arrState.syncTouchUi = syncTouchUi;
        if (e.touches.length === 1) {
          firstTouchTarget = e.target;
        } else if (e.touches.length >= 2) {
          e.preventDefault();
          arrState.tapState = null;
          cancelFingerOne();
          arrState.waitAllUp = false;
          var t0 = e.touches[0];
          var t1 = e.touches[1];
          var dx = t1.clientX - t0.clientX;
          var dy = t1.clientY - t0.clientY;
          arrState.pinch = {
            startDist: Math.hypot(dx, dy),
            prevDist: Math.hypot(dx, dy),
            prevMidX: (t0.clientX + t1.clientX) * 0.5,
            prevMidY: (t0.clientY + t1.clientY) * 0.5,
            lockAxis: null,
            yAccum: 0
          };
        }
      }, { capture: true, passive: false });

      scroller.addEventListener('touchmove', function (e) {
        if (!currentProfile || currentProfile.formFactor !== 'phone') return;
        if (arrState.waitAllUp && e.touches.length === 1) {
          e.preventDefault();
          return;
        }
        var pinch = arrState.pinch;
        if (pinch && e.touches.length >= 2) {
          e.preventDefault();
          var t0 = e.touches[0];
          var t1 = e.touches[1];
          var midX = (t0.clientX + t1.clientX) * 0.5;
          var midY = (t0.clientY + t1.clientY) * 0.5;
          var dist = Math.hypot(t1.clientX - t0.clientX, t1.clientY - t0.clientY);

          // 2-finger pan
          scroller.scrollLeft -= (midX - pinch.prevMidX);
          scroller.scrollTop -= (midY - pinch.prevMidY);
          pinch.prevMidX = midX;
          pinch.prevMidY = midY;

          if (!pinch.lockAxis && Math.abs(dist - pinch.startDist) >= 12) {
            var spanX = Math.abs(t1.clientX - t0.clientX);
            var spanY = Math.abs(t1.clientY - t0.clientY);
            pinch.lockAxis = (spanY > spanX * 1.35) ? 'y' : 'x';
          }

          var dDelta = dist - pinch.prevDist;
          pinch.prevDist = dist;
          if (pinch.lockAxis === 'x' && Math.abs(dDelta) >= 2) {
            var keysEl = scroller.querySelector('.piano-keys');
            var actualKeyW = keysEl ? keysEl.getBoundingClientRect().width : 52;
            scroller.dispatchEvent(new WheelEvent('wheel', {
              bubbles: true,
              cancelable: true,
              clientX: midX + (104 - actualKeyW),
              clientY: midY,
              deltaY: -dDelta * 2.4,
              ctrlKey: true
            }));
          } else if (pinch.lockAxis === 'y') {
            pinch.yAccum += dDelta;
            if (Math.abs(pinch.yAccum) >= 18) {
              var stepDelta = pinch.yAccum > 0 ? -120 : 120;
              pinch.yAccum = 0;
              scroller.dispatchEvent(new WheelEvent('wheel', {
                bubbles: true,
                cancelable: true,
                clientX: midX,
                clientY: midY,
                deltaY: stepDelta,
                altKey: true
              }));
            }
          }
        }
      }, { capture: true, passive: false });

      function finishPinchTouches(e) {
        if (arrState.pinch && e.touches.length === 1) {
          arrState.pinch = null;
          arrState.waitAllUp = true;
          arrState.pinchCooldownUntil = performance.now() + 180;
        } else if (e.touches.length === 0) {
          if (arrState.pinch || arrState.waitAllUp) {
            arrState.pinchCooldownUntil = performance.now() + 180;
          }
          arrState.pinch = null;
          arrState.waitAllUp = false;
          firstTouchTarget = null;
          firstPointerId = null;
        }
      }
      scroller.addEventListener('touchend', finishPinchTouches, true);
      scroller.addEventListener('touchcancel', finishPinchTouches, true);

      // Single-finger browse/edit/draw arbitration
      scroller.addEventListener('pointerdown', function (e) {
        if (!currentProfile || currentProfile.formFactor !== 'phone') return;
        if (!e.isTrusted || e.pointerType === 'mouse') return;
        var t = e.target;
        if (!t || !t.closest) return;

        arrState.arrWs = arrWs;
        arrState.syncTouchUi = syncTouchUi;
        firstTouchTarget = t;
        firstPointerId = e.pointerId;

        if (arrState.pinch || arrState.waitAllUp || performance.now() < arrState.pinchCooldownUntil || !e.isPrimary) {
          e.preventDefault();
          e.stopImmediatePropagation();
          return;
        }

        var mode = arrWs.getAttribute('data-vf-arr-touch') || 'browse';
        var armed = arrWs.getAttribute('data-vf-arr-armed') === '1';
        var noteEl = t.closest('.roll-note');
        var handleEl = t.closest('.note-start, .note-end');
        var rulerEl = t.closest('.piano-ruler');
        var wordOrPhone = t.closest('.sung-word-span, .phone-span');
        var keyEl = t.closest('.piano-key');

        if (mode === 'browse') {
          if (armed && noteEl && noteEl.classList.contains('current')) {
            // Track clean 2nd tap on armed note so pointerup opens .voice-popup cleanly if zero drag
            if (!handleEl) {
              arrState.tapState = {
                pointerId: e.pointerId,
                startX: e.clientX,
                startY: e.clientY,
                startTime: Date.now(),
                kind: 'armed-note',
                target: noteEl,
                moved: false
              };
            }
            return;
          }
          // Pass interactive word/phone taps & corner buttons
          if (wordOrPhone || t.closest('.corner-tools button')) return;
          e.stopPropagation();
          arrState.tapState = {
            pointerId: e.pointerId,
            startX: e.clientX,
            startY: e.clientY,
            startTime: Date.now(),
            kind: noteEl ? 'arm-note' : (keyEl ? 'key-blocked' : (rulerEl ? 'ruler' : 'grid')),
            target: noteEl || rulerEl || t,
            moved: false
          };
        } else if (mode === 'edit') {
          if (noteEl) {
            arrWs.setAttribute('data-vf-arr-armed', '1');
            window.requestAnimationFrame(syncTouchUi);
          }
        }
      }, true);

      if (!window.__VF_ARR_GLOBAL_GUARD__) {
        window.__VF_ARR_GLOBAL_GUARD__ = true;

        window.addEventListener('pointermove', function (e) {
          var ts = arrState.tapState;
          if (!ts || e.pointerId !== ts.pointerId) return;
          if (Math.hypot(e.clientX - ts.startX, e.clientY - ts.startY) > 8) {
            ts.moved = true;
          }
        }, true);

        window.addEventListener('pointercancel', function () {
          arrState.tapState = null;
        }, true);

        window.addEventListener('pointerup', function (e) {
          var st = arrState.tapState;
          if (!st || e.pointerId !== st.pointerId) return;
          arrState.tapState = null;
          if (arrState.pinch || arrState.waitAllUp || performance.now() < arrState.pinchCooldownUntil) return;
          if (st.moved || Date.now() - st.startTime >= 350) return;
          var activeWs = arrState.arrWs;
          var activeSync = arrState.syncTouchUi;
          if (!activeWs || !activeWs.isConnected) return;

          if (st.kind === 'arm-note' && st.target && st.target.isConnected) {
            window.__VF_SYNTH_PTR__ = true;
            try {
              st.target.dispatchEvent(new PointerEvent('pointerdown', {
                bubbles: true, cancelable: true, button: 0, pointerId: 99, pointerType: 'mouse',
                clientX: st.startX, clientY: st.startY
              }));
              st.target.dispatchEvent(new PointerEvent('pointercancel', {
                bubbles: true, cancelable: true, pointerId: 99, pointerType: 'mouse',
                clientX: st.startX, clientY: st.startY
              }));
            } finally {
              window.__VF_SYNTH_PTR__ = false;
            }
            activeWs.setAttribute('data-vf-arr-armed', '1');
            if (activeSync) window.requestAnimationFrame(activeSync);
          } else if (st.kind === 'armed-note' && st.target && st.target.isConnected) {
            var armedTarget = st.target;
            window.requestAnimationFrame(function () {
              if (!activeWs.querySelector('.voice-popup') && armedTarget.isConnected) {
                armedTarget.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', bubbles: true, cancelable: true }));
              }
            });
          } else if (st.kind === 'ruler' && st.target && st.target.isConnected) {
            window.__VF_SYNTH_PTR__ = true;
            try {
              st.target.dispatchEvent(new PointerEvent('pointerdown', {
                bubbles: true, cancelable: true, button: 0, pointerId: 99, pointerType: 'mouse',
                clientX: st.startX, clientY: st.startY
              }));
              st.target.dispatchEvent(new PointerEvent('pointerup', {
                bubbles: true, cancelable: true, button: 0, pointerId: 99, pointerType: 'mouse',
                clientX: st.startX, clientY: st.startY
              }));
            } finally {
              window.__VF_SYNTH_PTR__ = false;
            }
          } else if (st.kind === 'grid') {
            activeWs.setAttribute('data-vf-arr-armed', '0');
            if (activeSync) activeSync();
          }
        }, true);
      }

      scroller.addEventListener('click', function (e) {
        if (!currentProfile || currentProfile.formFactor !== 'phone') return;
        if (!e.isTrusted) return;
        var mode = arrWs.getAttribute('data-vf-arr-touch') || 'browse';
        var keyEl = e.target && e.target.closest ? e.target.closest('.piano-key') : null;
        if (keyEl && mode === 'browse') {
          e.preventDefault();
          e.stopImmediatePropagation();
          var seg = arrWs.querySelector('.vf-arr-touch-seg');
          if (seg) {
            seg.setAttribute('title', '请切至「编辑」点琴键定音');
          }
        }
      }, true);

      scroller.addEventListener('dblclick', function (e) {
        if (!currentProfile || currentProfile.formFactor !== 'phone') return;
        if (window.__VF_ALLOW_DBLCLICK__) return;
        if (e.isTrusted) {
          e.preventDefault();
          e.stopImmediatePropagation();
        }
      }, true);
    }

    syncTouchUi();
  }

  function enhancePhoneticExplore(pexView) {
    if (!pexView) return;
    if (!pexView.getAttribute('data-vf-pex-tab')) pexView.setAttribute('data-vf-pex-tab', 'reader');
    if (!pexView.getAttribute('data-vf-pex-search')) pexView.setAttribute('data-vf-pex-search', 'closed');
    if (!pexView.getAttribute('data-vf-pex-filter')) pexView.setAttribute('data-vf-pex-filter', 'closed');
    if (!pexView.getAttribute('data-vf-pex-has-target')) pexView.setAttribute('data-vf-pex-has-target', '0');

    var split = pexView.querySelector('.pex-split');
    var topbar = pexView.querySelector('.pex-topbar');

    function clickVueExploreMode(kind) {
      var tabs = pexView.querySelectorAll('.pex-controls [role="tab"]');
      var targetTab = kind === 'compare' ? tabs[1] : tabs[0];
      if (targetTab && targetTab.getAttribute('aria-selected') !== 'true') {
        targetTab.click();
      }
      var dockToggle = pexView.querySelector('.pex-controls > button.btn.sm');
      if (dockToggle && !dockToggle.classList.contains('active')) {
        dockToggle.click();
      }
    }

    function syncExploreState() {
      var curTab = pexView.getAttribute('data-vf-pex-tab') || 'reader';
      var ipaInp = pexView.querySelector('.eap-ipa-inp');
      var statusEl = pexView.querySelector('.eap-status');
      var ipaVal = ipaInp ? (ipaInp.value || '').trim() : '';
      var hasAlert = Boolean(pexView.querySelector('.eap-alert'));
      var hasTarget = Boolean(ipaVal || hasAlert);
      pexView.setAttribute('data-vf-pex-has-target', hasTarget ? '1' : '0');

      var abBadge = pexView.querySelector('.pex-controls [role="tab"]:nth-of-type(2) .tree-tag');
      var abCount = abBadge ? (abBadge.textContent || '').trim() : '';

      pexView.querySelectorAll('.vf-pex-bar .vf-subtab-btn[data-vf-pex-nav]').forEach(function (btn) {
        var nav = btn.getAttribute('data-vf-pex-nav');
        btn.classList.toggle('active', nav === curTab);
        var badge = btn.querySelector('.vf-subtab-badge');
        if (badge) {
          if (nav === 'audition') setTextIfChanged(badge, ipaVal ? ('[' + ipaVal.slice(0, 8) + ']') : '');
          if (nav === 'compare') setTextIfChanged(badge, abCount);
        }
      });

      var searchOpen = pexView.getAttribute('data-vf-pex-search') === 'open';
      var filterOpen = pexView.getAttribute('data-vf-pex-filter') === 'open';
      var indocInp = pexView.querySelector('.er-indoc-inp');
      var onlyIpaBtn = pexView.querySelector('.er-reader-tools > button.btn.xs');
      var filterActive = filterOpen || Boolean(indocInp && indocInp.value.trim()) || Boolean(onlyIpaBtn && onlyIpaBtn.classList.contains('active'));

      pexView.querySelectorAll('[data-vf-pex-act="search"]').forEach(function (b) {
        setTextIfChanged(b, searchOpen ? '收起检索 ▴' : '检索·导入 ▾');
        b.classList.toggle('active', searchOpen);
      });
      pexView.querySelectorAll('[data-vf-pex-act="filter"]').forEach(function (b) {
        setTextIfChanged(b, filterOpen ? '收起筛选 ▴' : '筛选 ▾');
        b.classList.toggle('active', filterActive);
      });

      var dockBar = pexView.querySelector('.vf-pex-dockbar');
      if (dockBar) {
        var dIpa = dockBar.querySelector('.vf-pex-dock-ipa');
        var dSt = dockBar.querySelector('.vf-pex-dock-status');
        var dPlay = dockBar.querySelector('[data-vf-pex-dock="play"]');
        var dPinA = dockBar.querySelector('[data-vf-pex-dock="pinA"]');
        var dPinB = dockBar.querySelector('[data-vf-pex-dock="pinB"]');
        var vuePlay = pexView.querySelector('.eap-play-row > button.primary');
        var vuePinA = pexView.querySelector('.eap-foot-actions > button:nth-child(1)');
        var vuePinB = pexView.querySelector('.eap-foot-actions > button:nth-child(2)');
        setTextIfChanged(dIpa, ipaVal ? ('[' + ipaVal + ']') : '[IPA]');
        setTextIfChanged(dSt, statusEl ? (statusEl.textContent || '').trim() : '');
        if (dPlay && vuePlay) setTextIfChanged(dPlay, (vuePlay.textContent || '').trim() || '试听');
        if (dPlay) {
          var nextPlayDis = Boolean(vuePlay && vuePlay.disabled);
          if (dPlay.disabled !== nextPlayDis) dPlay.disabled = nextPlayDis;
        }
        if (dPinA) {
          var nextPinADis = Boolean(!vuePinA || vuePinA.disabled);
          if (dPinA.disabled !== nextPinADis) dPinA.disabled = nextPinADis;
        }
        if (dPinB) {
          var nextPinBDis = Boolean(!vuePinB || vuePinB.disabled);
          if (dPinB.disabled !== nextPinBDis) dPinB.disabled = nextPinBDis;
        }
      }
    }

    if (!pexView.querySelector('.vf-pex-bar') && split) {
      var pexBar = el('div', { className: 'vf-subtab-bar vf-phone-only vf-portrait-only vf-pex-bar' });
      pexBar.innerHTML = ''
        + '<div class="vf-pex-bar-group">'
        + '  <button type="button" class="vf-subtab-btn active" data-vf-pex-nav="reader">阅读</button>'
        + '  <button type="button" class="vf-subtab-btn" data-vf-pex-nav="audition">声道<span class="vf-subtab-badge"></span></button>'
        + '  <button type="button" class="vf-subtab-btn" data-vf-pex-nav="compare">双音对比<span class="vf-subtab-badge"></span></button>'
        + '</div>'
        + '<div class="vf-pex-bar-group">'
        + '  <button type="button" class="vf-subtab-btn" data-vf-pex-act="search">检索·导入 ▾</button>'
        + '  <button type="button" class="vf-subtab-btn" data-vf-pex-act="filter">筛选 ▾</button>'
        + '  <button type="button" class="vf-subtab-btn" data-vf-pex-act="guide">说明</button>'
        + '</div>';
      pexBar.addEventListener('click', function (ev) {
        var navBtn = ev.target && ev.target.closest ? ev.target.closest('[data-vf-pex-nav]') : null;
        if (navBtn) {
          var nextTab = navBtn.getAttribute('data-vf-pex-nav');
          pexView.setAttribute('data-vf-pex-tab', nextTab);
          if (nextTab === 'compare') clickVueExploreMode('compare');
          else clickVueExploreMode('reader');
          syncExploreState();
          window.requestAnimationFrame(function () { window.dispatchEvent(new Event('resize')); });
          return;
        }
        var actBtn = ev.target && ev.target.closest ? ev.target.closest('[data-vf-pex-act]') : null;
        if (!actBtn) return;
        var act = actBtn.getAttribute('data-vf-pex-act');
        if (act === 'search') {
          var so = pexView.getAttribute('data-vf-pex-search') === 'open';
          pexView.setAttribute('data-vf-pex-search', so ? 'closed' : 'open');
          syncExploreState();
        } else if (act === 'filter') {
          var fo = pexView.getAttribute('data-vf-pex-filter') === 'open';
          pexView.setAttribute('data-vf-pex-filter', fo ? 'closed' : 'open');
          syncExploreState();
        } else if (act === 'guide') {
          var gBtn = pexView.querySelector('.pex-controls > .module-guide-btn');
          if (gBtn) gBtn.click();
        }
      });
      var pexMain = pexView.querySelector('.pex-main');
      pexView.insertBefore(pexBar, pexMain || pexView.firstChild);
    }

    if (topbar) {
      var pexCtrl = topbar.querySelector('.pex-controls');
      if (pexCtrl && !pexCtrl.querySelector('.vf-pex-ls-tools')) {
        var lsBox = el('span', { className: 'vf-pex-ls-tools vf-landscape-only', style: 'display:inline-flex;gap:4px;' });
        var lsSearch = el('button', { type: 'button', className: 'vf-subtab-btn', 'data-vf-pex-act': 'search' }, '检索·导入 ▾');
        var lsFilter = el('button', { type: 'button', className: 'vf-subtab-btn', 'data-vf-pex-act': 'filter' }, '筛选 ▾');
        lsSearch.addEventListener('click', function () {
          var so = pexView.getAttribute('data-vf-pex-search') === 'open';
          pexView.setAttribute('data-vf-pex-search', so ? 'closed' : 'open');
          syncExploreState();
        });
        lsFilter.addEventListener('click', function () {
          var fo = pexView.getAttribute('data-vf-pex-filter') === 'open';
          pexView.setAttribute('data-vf-pex-filter', fo ? 'closed' : 'open');
          syncExploreState();
        });
        lsBox.appendChild(lsSearch);
        lsBox.appendChild(lsFilter);
        pexCtrl.insertBefore(lsBox, pexCtrl.firstChild);
      }
    }

    if (!pexView.querySelector('.vf-pex-dockbar')) {
      var dockBar = el('div', { className: 'vf-pex-dockbar vf-phone-only vf-portrait-only' });
      dockBar.innerHTML = ''
        + '<button type="button" class="vf-pex-dock-main" data-vf-pex-dock="open">'
        + '  <span class="vf-pex-dock-ipa">[IPA]</span>'
        + '  <span class="vf-pex-dock-status"></span>'
        + '</button>'
        + '<div class="vf-pex-dock-actions">'
        + '  <button type="button" class="vf-subtab-btn" data-vf-pex-dock="play">试听</button>'
        + '  <button type="button" class="vf-subtab-btn" data-vf-pex-dock="pinA">设为 A</button>'
        + '  <button type="button" class="vf-subtab-btn" data-vf-pex-dock="pinB">设为 B</button>'
        + '  <button type="button" class="vf-subtab-btn active" data-vf-pex-dock="open">声道·韵律 ▸</button>'
        + '</div>';
      dockBar.addEventListener('click', function (ev) {
        var btn = ev.target && ev.target.closest ? ev.target.closest('[data-vf-pex-dock]') : null;
        if (!btn) return;
        var kind = btn.getAttribute('data-vf-pex-dock');
        if (kind === 'open') {
          pexView.setAttribute('data-vf-pex-tab', 'audition');
          clickVueExploreMode('reader');
          syncExploreState();
          window.requestAnimationFrame(function () { window.dispatchEvent(new Event('resize')); });
        } else if (kind === 'play') {
          var pBtn = pexView.querySelector('.eap-play-row > button.primary');
          if (pBtn) pBtn.click();
        } else if (kind === 'pinA') {
          var aBtn = pexView.querySelector('.eap-foot-actions > button:nth-child(1)');
          if (aBtn) aBtn.click();
        } else if (kind === 'pinB') {
          var bBtn = pexView.querySelector('.eap-foot-actions > button:nth-child(2)');
          if (bBtn) bBtn.click();
        }
      });
      pexView.appendChild(dockBar);
    }

    if (pexView.dataset.vfPexBound !== '1') {
      pexView.dataset.vfPexBound = '1';

      // Auto-collapse search drawer when user clicks a search hit result
      pexView.addEventListener('click', function (ev) {
        if (!ev.target || !ev.target.closest) return;
        if (ev.target.closest('.er-hit-card')) {
          pexView.setAttribute('data-vf-pex-search', 'closed');
          window.requestAnimationFrame(syncExploreState);
        } else if (ev.target.closest('.pex-controls [role="tab"]')) {
          window.requestAnimationFrame(function () {
            var compareSel = pexView.querySelector('.pex-controls [role="tab"]:nth-of-type(2)[aria-selected="true"]');
            if (compareSel && currentProfile && currentProfile.orientation !== 'landscape') {
              pexView.setAttribute('data-vf-pex-tab', 'compare');
            }
            syncExploreState();
          });
        }
      });

      var pexSyncRaf = 0;
      var pexObs = new MutationObserver(function () {
        if (pexSyncRaf) return;
        pexSyncRaf = window.requestAnimationFrame(function () {
          pexSyncRaf = 0;
          syncExploreState();
        });
      });
      pexObs.observe(pexView, { childList: true, subtree: true, characterData: true, attributes: true, attributeFilter: ['class', 'aria-selected'] });
    }

    // Bridge Android WebView selectionchange -> mouseup for bare IPA token conversion popover
    if (!window.__VF_PEX_SEL_BRIDGE__) {
      window.__VF_PEX_SEL_BRIDGE__ = true;
      var selTimer = 0;
      document.addEventListener('selectionchange', function () {
        window.clearTimeout(selTimer);
        selTimer = window.setTimeout(function () {
          var sel = window.getSelection ? window.getSelection() : null;
          if (!sel || sel.isCollapsed || !sel.rangeCount) {
            var activeEl = document.activeElement;
            if (activeEl && activeEl.closest && activeEl.closest('.er-sel-popover')) return;
            var stalePop = document.querySelector('.er-reader-scroll .er-sel-popover');
            var staleHost = stalePop ? stalePop.closest('.er-reader-scroll') : null;
            if (staleHost) {
              staleHost.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, cancelable: true }));
            }
            return;
          }
          var anchorNode = sel.anchorNode && sel.anchorNode.nodeType === 1 ? sel.anchorNode : (sel.anchorNode && sel.anchorNode.parentElement);
          if (!anchorNode || !anchorNode.closest) return;
          if (anchorNode.closest('.er-sel-popover')) return;
          var scrollHost = anchorNode.closest('.er-reader-scroll');
          if (!scrollHost) return;
          scrollHost.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, cancelable: true }));
        }, 160);
      });
    }

    syncExploreState();
  }

  function appendTempLandscapeButton(container, enterLabel) {
    var btn = el('button', {
      type: 'button',
      className: 'vf-temp-ls-btn vf-phone-only',
      'data-vf-enter-label': enterLabel
    });
    function syncLbl() {
      var activeTemp = currentProfile && currentProfile.tempOrientation === 'landscape';
      setTextIfChanged(btn, activeTemp ? '退出横屏' : enterLabel);
    }
    syncLbl();
    btn.addEventListener('click', function () {
      var activeTemp = currentProfile && currentProfile.tempOrientation === 'landscape';
      if (window.VoxFiguraAndroid && window.VoxFiguraAndroid.setTempOrientation) {
        window.VoxFiguraAndroid.setTempOrientation(activeTemp ? '' : 'landscape');
      }
      window.setTimeout(syncLbl, 60);
    });
    container.appendChild(btn);
  }

  function setSubtab(targetRoot, attrName, id, barSel) {
    if (!targetRoot) return;
    targetRoot.setAttribute(attrName, id);
    var bar = barSel ? targetRoot.querySelector(barSel) : targetRoot.querySelector('.vf-subtab-bar');
    if (bar) {
      bar.querySelectorAll('.vf-subtab-btn[data-vf-tab-id]').forEach(function (b) {
        b.classList.toggle('active', b.getAttribute('data-vf-tab-id') === id);
      });
    }
    window.requestAnimationFrame(function () { window.dispatchEvent(new Event('resize')); });
  }

  function createSubtabBar(extraClass, targetRoot, attrName, tabs) {
    var bar = el('div', { className: 'vf-subtab-bar vf-phone-only ' + extraClass });
    var currentVal = targetRoot.getAttribute(attrName) || tabs[0].id;
    tabs.forEach(function (t) {
      var scopeCls = t.portraitOnly ? ' vf-portrait-only' : (t.landscapeOnly ? ' vf-landscape-only' : '');
      var btn = el('button', {
        type: 'button',
        'data-vf-tab-id': t.id,
        className: 'vf-subtab-btn' + (t.id === currentVal ? ' active' : '') + scopeCls
      }, t.label);
      btn.addEventListener('click', function () {
        setSubtab(targetRoot, attrName, t.id, null);
        bar.querySelectorAll('.vf-subtab-btn[data-vf-tab-id]').forEach(function (b) {
          b.classList.toggle('active', b === btn);
        });
      });
      bar.appendChild(btn);
    });
    return bar;
  }

  function enhanceSettingsView() {
    var settingsView = document.querySelector('.settings-view');
    if (!settingsView) return;

    // Hide desktop Shortcuts tab button on phone (no data-tab attr upstream -> match button text)
    if (currentProfile && currentProfile.formFactor === 'phone') {
      settingsView.querySelectorAll('.set-nav .nav-item').forEach(function (btn) {
        var txt = (btn.textContent || '').trim();
        if (txt.indexOf('快捷键') !== -1) {
          btn.classList.add('vf-desktop-only-setting');
        }
      });
    }

    var fullPane = settingsView.querySelector('.set-content > .set-full-pane');
    if (!fullPane) return;

    fullPane.querySelectorAll('.setting-row').forEach(function (row) {
      var label = (row.querySelector('.setting-k') && row.querySelector('.setting-k').textContent) || '';
      if (
        label.indexOf('导航栏位置') !== -1 ||
        label.indexOf('AI 抽屉') !== -1 ||
        label.indexOf('AI 助手抽屉') !== -1 ||
        label.indexOf('显示器') !== -1 ||
        label.indexOf('缩放') !== -1
      ) {
        row.classList.add('vf-desktop-only-setting');
      }
      if (label.indexOf('应用更新下载源') !== -1) {
        var webSel = row.querySelector('[aria-label="应用更新下载源"], .vc-sel');
        if (webSel) webSel.classList.add('vf-android-hidden-web-update-source');
        var descEl = row.querySelector('.setting-desc');
        if (descEl) {
          setTextIfChanged(
            descEl,
            'Android 端更新下载源（自动双源 / 官方服务器国内推荐 / GitHub 海外或代理）请在右侧「检查更新」原生更新面板中切换，国内直连异常时可一键切回官方服务器。'
          );
        }
      }
    });
    fullPane.querySelectorAll('.panel').forEach(function (p) {
      if (p.querySelector('.splitter-group-card')) {
        p.classList.add('vf-desktop-only-setting');
      }
    });

    var fullText = fullPane.textContent || '';

    // Inject Mobile Orientation & Pack Manager panel at top of Layout tab
    var isLayoutTab = fullText.indexOf('工作区信息密度') !== -1;
    if (isLayoutTab && !document.getElementById('vf-mobile-orient-panel')) {
      var panel = el('div', { id: 'vf-mobile-orient-panel', className: 'panel' });
      panel.innerHTML = ''
        + '<div class="p-head"><span>Android 设备形态与屏幕方向</span><span id="vf-orient-summary" class="mono muted"></span></div>'
        + '<div class="p-body" style="padding:12px;display:flex;flex-direction:column;gap:10px;">'
        + '  <div class="setting-row">'
        + '    <div><div class="setting-k">默认屏幕方向</div><div class="setting-desc">支持自动旋转或锁定竖屏/横屏，切换时保留全部编辑进度</div></div>'
        + '    <div class="vf-orient-seg">' + buildOrientationSegmentedHtml((currentProfile && currentProfile.defaultOrientation) || 'auto') + '</div>'
        + '  </div>'
        + '  <div class="setting-row">'
        + '    <div><div class="setting-k">离线神经网络模型包管理</div><div class="setting-desc">查看内置模型状态、分包下载进度或挂载自定义 ONNX 权重</div></div>'
        + '    <button type="button" class="btn sm" id="vf-open-packs-btn">管理模型包</button>'
        + '  </div>'
        + '</div>';
      panel.querySelectorAll('[data-vf-orient]').forEach(function (b) {
        b.addEventListener('click', function () {
          if (window.VoxFiguraAndroid && window.VoxFiguraAndroid.setDefaultOrientation) {
            window.VoxFiguraAndroid.setDefaultOrientation(b.getAttribute('data-vf-orient'));
          }
        });
      });
      var packBtn = panel.querySelector('#vf-open-packs-btn');
      if (packBtn) {
        packBtn.addEventListener('click', function () {
          if (window.VoxFiguraAndroid && window.VoxFiguraAndroid.openPackManager) {
            window.VoxFiguraAndroid.openPackManager();
          }
        });
      }
      fullPane.insertBefore(panel, fullPane.firstChild);
      syncOrientationControls();
    }

    // Also surface Pack Manager directly on Engine & Models tab
    var isEngineTab = fullText.indexOf('本地轻量化模型矩阵') !== -1;
    if (isEngineTab && !document.getElementById('vf-engine-packs-card')) {
      var engineCard = el('div', { id: 'vf-engine-packs-card', className: 'editorial-card vf-engine-packs-card' });
      engineCard.innerHTML = ''
        + '<div><div class="setting-k">Android 离线模型包安装与同步</div><div class="setting-desc">管理分包下载（核心合成 / 声道重建 / 48 kHz 降噪 / 声纹）或从手机存储导入自定义模型包</div></div>'
        + '<button type="button" class="btn sm primary" id="vf-engine-open-packs-btn">打开模型包管理器</button>';
      var epBtn = engineCard.querySelector('#vf-engine-open-packs-btn');
      if (epBtn) {
        epBtn.addEventListener('click', function () {
          if (window.VoxFiguraAndroid && window.VoxFiguraAndroid.openPackManager) {
            window.VoxFiguraAndroid.openPackManager();
          }
        });
      }
      fullPane.insertBefore(engineCard, fullPane.firstChild);
    }
  }

  function syncNavHighlightAndTheme() {
    var overlayOpen = Boolean(document.querySelector('.settings-view, .guide-shell'));
    var activeId = getActiveWorkbenchId();
    var primarySet = { main: true, ipa: true, dialect: true, arranger: true };
    var isMoreActive = overlayOpen || (Boolean(activeId) && !primarySet[activeId]);

    document.querySelectorAll('#vf-mobile-nav [data-vf-nav]').forEach(function (btn) {
      var k = btn.getAttribute('data-vf-nav');
      var hit = k === 'more' ? isMoreActive : (!overlayOpen && activeId === k);
      btn.classList.toggle('active', Boolean(hit));
    });

    document.querySelectorAll('#vf-mobile-more-sheet [data-vf-route]').forEach(function (btn) {
      var r = btn.getAttribute('data-vf-route');
      btn.classList.toggle('active', !overlayOpen && activeId === r);
    });

    var themeAttr = document.documentElement.getAttribute('data-theme');
    var isDark = themeAttr === 'dark';
    if (isDark !== lastStatusBarDark) {
      lastStatusBarDark = isDark;
      if (window.VoxFiguraAndroid && window.VoxFiguraAndroid.setStatusBarStyle) {
        window.VoxFiguraAndroid.setStatusBarStyle(isDark);
      }
    }
    ensureAppShellStyleObserver();
    syncWebNavArtwork();
    syncTopBarHistoryProxy();
  }

  function installTouchBridges() {
    // 1. Pinch-to-wheel on verified zoomable timeline / pitch / NLE plots (Arranger .piano-scroll has its own non-passive engine)
    var pinchTargetSel = '.rt-body-scroll, .curves-plot-col, .align-timeline, .ss-nle-viewport';
    var pinchState = null;
    document.addEventListener('touchstart', function (e) {
      if (e.touches.length !== 2) { pinchState = null; return; }
      var host = e.target && e.target.closest ? e.target.closest(pinchTargetSel) : null;
      if (!host) return;
      var dx = e.touches[1].clientX - e.touches[0].clientX;
      var dy = e.touches[1].clientY - e.touches[0].clientY;
      pinchState = { host: host, target: e.target || host, dist: Math.hypot(dx, dy), absDx: Math.abs(dx), absDy: Math.abs(dy) };
    }, { passive: true });

    document.addEventListener('touchmove', function (e) {
      if (!pinchState || e.touches.length !== 2) return;
      var dx = e.touches[1].clientX - e.touches[0].clientX;
      var dy = e.touches[1].clientY - e.touches[0].clientY;
      var dist = Math.hypot(dx, dy);
      var delta = dist - pinchState.dist;
      if (Math.abs(delta) < 6) return;
      var cx = (e.touches[0].clientX + e.touches[1].clientX) * 0.5;
      var cy = (e.touches[0].clientY + e.touches[1].clientY) * 0.5;
      var vertical = pinchState.absDy > pinchState.absDx * 1.4;
      var dispatchEl = (pinchState.target && pinchState.target.isConnected) ? pinchState.target : pinchState.host;
      dispatchEl.dispatchEvent(new WheelEvent('wheel', {
        bubbles: true,
        cancelable: true,
        clientX: cx,
        clientY: cy,
        deltaY: -delta * 2.5,
        ctrlKey: !vertical,
        altKey: vertical
      }));
      pinchState.dist = dist;
    }, { passive: true });

    document.addEventListener('touchend', function () {
      pinchState = null;
    }, { passive: true });

    // 2. Scoped stationary 600ms long-press -> synthetic contextmenu (only on content items, never drag handles/buttons)
    var lpTimer = 0;
    var lpStart = null;
    var lpAllowSel = '.tg-phone-blk, .nle-clip, .nle-kf-dot, .stage-actor, .mx-canvas-host canvas';
    var lpDenySel = 'button, input, textarea, select, a, .chao-handle-node, .seg-edge-handle, .syl-edge-handle, .gap-edge-handle, .f0-target-dot, .phon-node, .note-start, .note-end, .phone-boundary, .nle-trim, .rt-playhead-handle, .rt-row-resizer, .stage-canvas-box';
    function clearLp() {
      window.clearTimeout(lpTimer);
      lpStart = null;
    }
    document.addEventListener('contextmenu', function (e) {
      if (e.isTrusted) clearLp();
    }, true);
    document.addEventListener('touchstart', function (e) {
      clearLp();
      if (e.touches.length !== 1) return;
      var rawTarget = e.target;
      if (!rawTarget || !rawTarget.closest) return;
      if (rawTarget.closest(lpDenySel)) return;
      var ctxTarget = rawTarget.closest(lpAllowSel);
      if (!ctxTarget) return;
      var t = e.touches[0];
      lpStart = { x: t.clientX, y: t.clientY, target: ctxTarget };
      lpTimer = window.setTimeout(function () {
        if (!lpStart || !lpStart.target) return;
        lpStart.target.dispatchEvent(new MouseEvent('contextmenu', {
          bubbles: true,
          cancelable: true,
          clientX: lpStart.x,
          clientY: lpStart.y,
          button: 2
        }));
        lpStart = null;
      }, 600);
    }, { passive: true });

    document.addEventListener('touchmove', function (e) {
      if (!lpStart || e.touches.length !== 1) { clearLp(); return; }
      var t = e.touches[0];
      if (Math.hypot(t.clientX - lpStart.x, t.clientY - lpStart.y) > 8) clearLp();
    }, { passive: true });

    document.addEventListener('pointermove', function (e) {
      if (!lpStart) return;
      if (Math.hypot(e.clientX - lpStart.x, e.clientY - lpStart.y) > 8) clearLp();
    }, { passive: true });

    document.addEventListener('touchend', clearLp, { passive: true });
    document.addEventListener('touchcancel', clearLp, { passive: true });

    // 3. Keep focused inputs inside mobile popovers scrolled cleanly above IME
    document.addEventListener('focusin', function (e) {
      var inp = e.target;
      if (!inp || !inp.closest || !document.documentElement.classList.contains('vf-android-phone')) return;
      if (!inp.closest('.rt-phone-popover, .phoneme-batch-popover, .equalize-popover, .voice-popup')) return;
      window.setTimeout(function () {
        if (inp.isConnected && document.activeElement === inp && typeof inp.scrollIntoView === 'function') {
          try { inp.scrollIntoView({ block: 'nearest', inline: 'nearest' }); } catch (_e) {}
        }
      }, 140);
    }, true);
  }

  var exportToastTimer = 0;
  window.__VF_EXPORT_RESULT__ = function (ok, message, opts) {
    var toast = document.getElementById('vf-android-export-toast');
    if (opts && opts.dismiss) {
      window.clearTimeout(exportToastTimer);
      if (toast) toast.classList.remove('open');
      return;
    }
    var txt = String(message || (ok ? '已保存导出文件' : '导出未完成'));
    if (!toast) {
      toast = el('div', { id: 'vf-android-export-toast', role: 'status', 'aria-live': 'polite' });
      document.body.appendChild(toast);
    }
    toast.classList.toggle('is-error', !ok);
    setTextIfChanged(toast, txt);
    toast.classList.add('open');
    window.clearTimeout(exportToastTimer);
    var durationMs = opts && opts.persist ? 60000 : 2600;
    exportToastTimer = window.setTimeout(function () {
      toast.classList.remove('open');
    }, durationMs);
  };

  window.__VF_APPLY_DEVICE_PROFILE__ = function (profile) {
    if (!profile) return;
    currentProfile = profile;
    window.__VF_DEVICE_PROFILE__ = profile;
    if (window.__VF_APPLY_ROOT_CLASSES__) {
      window.__VF_APPLY_ROOT_CLASSES__(profile);
    }
    syncOrientationControls();
    enhanceWorkbenchSubtabs();
    window.requestAnimationFrame(function () {
      window.dispatchEvent(new Event('resize'));
    });
  };

  window.__VF_HANDLE_BACK__ = function () {
    // 1. More bottom sheet
    var sheet = document.getElementById('vf-mobile-more-sheet');
    if (sheet && sheet.classList.contains('open')) {
      setMoreSheetOpen(false);
      return 'handled';
    }
    // 2. Header menus (.look-menu / .help-menu)
    if (document.querySelector('.look-menu, .help-menu')) {
      closeOpenTopBarMenus();
      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true }));
      return 'handled';
    }
    // 3. Context menus & popovers (innermost menus first, avoid leaking Escape to Settings/AI Drawer)
    var popover = document.querySelector('#vcSelectMenu')
      || document.querySelector('.phoneme-batch-popover, .equalize-popover')
      || document.querySelector('.send-audio-popover, .ss-clip-ctx-menu, .rt-phone-ctx, .rt-phone-popover, .voice-popup, .phonation-popup, .dict-popover, .roll-more-popover, .rm-dict-popover, .rm-syntax-popover, #tgReadingMenu, .rt-reading-menu, .er-sel-popover, .er-ctx-menu');
    if (popover) {
      var pClose = popover.querySelector('button[aria-label*="关闭"], button[title*="关闭"]');
      if (pClose) {
        pClose.click();
        return 'handled';
      }
      if (document.activeElement && popover.contains(document.activeElement) && typeof document.activeElement.blur === 'function') {
        document.activeElement.blur();
      }
      document.body.dispatchEvent(new PointerEvent('pointerdown', {
        bubbles: true, cancelable: true, clientX: 0, clientY: 0, pointerId: 1
      }));
      if (popover.isConnected) {
        popover.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: false }));
      }
      if (popover.isConnected && !document.querySelector('.settings-view, .guide-shell, .assistant-pane')) {
        document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true }));
        window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true }));
      }
      return 'handled';
    }
    // 4. Modals, StyleLab & Tour overlay
    var tourConfirm = document.querySelector('.vc-tour-confirm-mask');
    if (tourConfirm) {
      var tcCancel = tourConfirm.querySelector('button[aria-label="取消"], button[title="取消"], button[aria-label*="关闭"]');
      if (tcCancel) {
        tcCancel.click();
      } else {
        document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true }));
      }
      return 'handled';
    }
    var modalMasks = document.querySelectorAll('dialog[open], .export-modal-mask, .mx-prep-backdrop, .mg-backdrop, .vc-upd-mask, .vc-ann-mask, .vc-tour-root, .kf-popover, .pd-import-modal, .ap-modal-card, .midi-modal-card, .batch-fill-card, .missing-ipa-modal-card, .rm-reconstruct-dialog, .style-lab-float');
    var modalMask = modalMasks.length ? modalMasks[modalMasks.length - 1] : null;
    if (modalMask) {
      var mClose = modalMask.querySelector('button[aria-label*="关闭"], button[title*="关闭"], .vc-tour-icon-close');
      if (mClose) {
        mClose.click();
      } else if (modalMask.tagName === 'DIALOG' && typeof modalMask.close === 'function') {
        modalMask.close();
      } else {
        document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true }));
        window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true }));
      }
      return 'handled';
    }
    // 5. AI Assistant Drawer
    var aiPane = document.querySelector('.assistant-pane');
    if (aiPane) {
      var aiBtn = document.querySelector('.assistant-trigger');
      if (aiBtn) aiBtn.click();
      else document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true }));
      return 'handled';
    }
    // 5b. Timeline Pill Tray, Timeline Arm Gate, Arranger Arm Gate, PhoneticExplore drawers & IPA Bottom Dock
    var openTray = document.querySelector('.rt-shell[data-vf-rt-tray]:not([data-vf-rt-tray=""])');
    if (openTray) {
      openTray.setAttribute('data-vf-rt-tray', '');
      openTray.querySelectorAll('.vf-rt-gear-btn').forEach(function (b) { b.classList.remove('active'); });
      return 'handled';
    }
    var armedTimeline = document.querySelector('.rt-shell[data-vf-rt-armed="1"]');
    if (armedTimeline) {
      disarmTimeline(armedTimeline);
      return 'handled';
    }
    var armedArranger = document.querySelector('.arranger-workspace[data-vf-arr-armed="1"]');
    if (armedArranger) {
      armedArranger.setAttribute('data-vf-arr-armed', '0');
      return 'handled';
    }
    var pexSearchOpen = document.querySelector('.pex-view[data-vf-pex-search="open"]');
    if (pexSearchOpen) {
      pexSearchOpen.setAttribute('data-vf-pex-search', 'closed');
      enhancePhoneticExplore(pexSearchOpen);
      return 'handled';
    }
    var pexFilterOpen = document.querySelector('.pex-view[data-vf-pex-filter="open"]');
    if (pexFilterOpen) {
      pexFilterOpen.setAttribute('data-vf-pex-filter', 'closed');
      enhancePhoneticExplore(pexFilterOpen);
      return 'handled';
    }
    var pexSubTabOpen = document.querySelector('.vf-orient-portrait .pex-view[data-vf-pex-tab="audition"], .vf-orient-portrait .pex-view[data-vf-pex-tab="compare"]');
    if (pexSubTabOpen) {
      pexSubTabOpen.setAttribute('data-vf-pex-tab', 'reader');
      var rTab = pexSubTabOpen.querySelector('.pex-controls [role="tab"]:nth-of-type(1)');
      if (rTab && rTab.getAttribute('aria-selected') !== 'true') rTab.click();
      enhancePhoneticExplore(pexSubTabOpen);
      return 'handled';
    }
    var ipaBottomOpen = document.querySelector('.ipa-overlay-shell[data-vf-ipa-bottom="detail"], .ipa-overlay-shell[data-vf-ipa-bottom="wave"]');
    if (ipaBottomOpen) {
      ipaBottomOpen.setAttribute('data-vf-ipa-bottom', 'closed');
      try { window.sessionStorage.setItem(IPA_BOTTOM_USER_STATE_KEY, 'closed'); } catch (_e) {}
      enhanceIpaWorkspace(ipaBottomOpen);
      return 'handled';
    }
    var ipaToolsOpen = document.querySelector('.ipa-overlay-shell[data-vf-ipa-tools="open"]');
    if (ipaToolsOpen) {
      ipaToolsOpen.setAttribute('data-vf-ipa-tools', 'closed');
      var tBtn = ipaToolsOpen.querySelector('.vf-ipa-tools-toggle');
      if (tBtn) { tBtn.textContent = '筛选 ▾'; tBtn.classList.remove('active'); }
      return 'handled';
    }
    var arrLyricsOpen = document.querySelector('.vf-orient-portrait .arranger-workspace[data-vf-arr-lyrics="open"]');
    if (arrLyricsOpen) {
      arrLyricsOpen.setAttribute('data-vf-arr-lyrics', 'closed');
      var lBtn = arrLyricsOpen.querySelector('.vf-arr-subtabs .vf-portrait-only');
      if (lBtn) { lBtn.textContent = '歌词·声部 ▾'; lBtn.classList.remove('active'); }
      window.requestAnimationFrame(function () { window.dispatchEvent(new Event('resize')); });
      return 'handled';
    }
    // 7. Open slide-out workbench drawers & corpus drawer
    var corpusDrawer = document.querySelector('.rm-corpus-drawer');
    if (corpusDrawer) {
      var corpusClose = document.querySelector('button[aria-label="收起语料目录"]');
      if (corpusClose) corpusClose.click();
      else window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true }));
      return 'handled';
    }
    var openDrawer = document.querySelector('[data-vf-drawer="library"], [data-vf-drawer="lyrics"], [data-vf-drawer="ctrl"], [data-vf-drawer="media"], [data-vf-drawer="inspector"]');
    if (openDrawer) {
      closeActiveDrawers();
      return 'handled';
    }
    // 8. Full-screen overlays (.settings-view, .guide-shell — includes Settings/About/Guide/ModelReport)
    if (closeFullscreenOverlayIfOpen()) {
      return 'handled';
    }
    return 'exit';
  };

  var cachedNativeVersion = null;
  function getNativeAndroidVersion() {
    if (cachedNativeVersion !== null) return cachedNativeVersion;
    var ver = '';
    try {
      if (window.VoxFiguraAndroid && typeof window.VoxFiguraAndroid.getEngineInfo === 'function') {
        var raw = window.VoxFiguraAndroid.getEngineInfo();
        var info = raw ? JSON.parse(raw) : null;
        if (info && info.versionName) {
          ver = String(info.versionName).trim().replace(/^[vV]/, '').replace(/-(?:lite|offline[-_]?full)$/i, '');
        }
      }
    } catch (_e) {
      ver = '';
    }
    cachedNativeVersion = ver;
    return ver;
  }

  function syncAndroidVersionAndSuppressWebUpdateModal() {
    var nativeVer = getNativeAndroidVersion();
    if (nativeVer) {
      var targetTag = 'v' + nativeVer;
      document.querySelectorAll('.settings-view .set-nav button .mono').forEach(function (el) {
        var txt = (el.textContent || '').trim();
        if (/^v\d+\.\d+\.\d+$/.test(txt) && txt !== targetTag) {
          el.textContent = targetTag;
        }
      });
      document.querySelectorAll('.about-pane .tree-tag.mono').forEach(function (el) {
        var txt = (el.textContent || '').trim();
        if (/^v\d+\.\d+\.\d+/.test(txt) && txt.indexOf(targetTag) !== 0) {
          el.textContent = txt.replace(/^v\d+\.\d+\.\d+/, targetTag);
        }
      });
    }
    var masks = document.querySelectorAll('.vc-upd-mask');
    for (var i = 0; i < masks.length; i++) {
      var mask = masks[i];
      if (!mask || mask.dataset.vfAutoClosed === '1') continue;
      mask.dataset.vfAutoClosed = '1';
      var closeBtn = mask.querySelector('button[aria-label="关闭检查更新弹窗"]');
      if (closeBtn) closeBtn.click();
      if (window.VoxFiguraAndroid && typeof window.VoxFiguraAndroid.openAppUpdater === 'function') {
        window.VoxFiguraAndroid.openAppUpdater();
      }
    }
  }

  var lastKeepScreenOn = false;
  function syncExportWakeLock() {
    var exporting = Boolean(document.querySelector('.movie-export .movie-progress, .phonetic-card-studio .export-progress-track'));
    if (exporting === lastKeepScreenOn) return;
    lastKeepScreenOn = exporting;
    if (window.VoxFiguraAndroid && typeof window.VoxFiguraAndroid.setKeepScreenOn === 'function') {
      try {
        window.VoxFiguraAndroid.setKeepScreenOn(exporting);
      } catch (_e) {}
    }
  }

  var rafScheduled = false;
  function scheduleSync() {
    if (rafScheduled) return;
    rafScheduled = true;
    window.requestAnimationFrame(function () {
      rafScheduled = false;
      mountMobileChrome();
      syncOrientationControls();
      enhanceWorkbenchSubtabs();
      enhanceSettingsView();
      syncAndroidVersionAndSuppressWebUpdateModal();
      syncExportWakeLock();
      syncNavHighlightAndTheme();
    });
  }

  function syncFromNativeOrWindow(ev) {
    if (ev && ev.type === 'resize' && ev.isTrusted === false) return;
    var nextProfile = null;
    try {
      if (window.VoxFiguraAndroid && typeof window.VoxFiguraAndroid.getDeviceProfile === 'function') {
        var raw = window.VoxFiguraAndroid.getDeviceProfile();
        if (raw) nextProfile = JSON.parse(raw);
      }
    } catch (_e) {
      nextProfile = null;
    }
    var w = Math.max(1, window.innerWidth || document.documentElement.clientWidth || 390);
    var h = Math.max(1, window.innerHeight || document.documentElement.clientHeight || 844);
    var imeActive = Boolean(
      (nextProfile && (nextProfile.imeOpen || Number(nextProfile.imeBottomDp || 0) > 80)) ||
      document.documentElement.classList.contains('vf-ime-open')
    );
    if (!nextProfile) {
      var shortEdge = Math.min(w, h);
      nextProfile = Object.assign({}, currentProfile || {}, {
        formFactor: shortEdge >= 600 ? 'tablet' : 'phone',
        smallestWidthDp: shortEdge,
        windowWidthDp: w,
        windowHeightDp: h,
        orientation: imeActive && currentProfile && currentProfile.orientation ? currentProfile.orientation : (w >= h ? 'landscape' : 'portrait'),
        sizeTier: shortEdge <= 375 ? 'compact' : (shortEdge <= 420 ? 'standard' : 'large')
      });
    } else if (!imeActive && (nextProfile.windowWidthDp >= nextProfile.windowHeightDp) !== (w >= h)) {
      nextProfile = Object.assign({}, nextProfile, {
        windowWidthDp: w,
        windowHeightDp: h,
        orientation: w >= h ? 'landscape' : 'portrait'
      });
    }
    if (window.__VF_APPLY_ROOT_CLASSES__) {
      window.__VF_APPLY_ROOT_CLASSES__(nextProfile);
    }
    currentProfile = nextProfile;
    window.__VF_DEVICE_PROFILE__ = nextProfile;
    syncOrientationControls();
    enhanceWorkbenchSubtabs();
  }

  function installDialectTourAndModalBridge() {
    if (window.__VF_DIALECT_TOUR_BRIDGE__) return;
    window.__VF_DIALECT_TOUR_BRIDGE__ = true;

    function setLandscapeLibraryDrawer(pdShell, open) {
      if (!pdShell) return;
      pdShell.setAttribute('data-vf-drawer', open ? 'library' : '');
      var dBtn = pdShell.querySelector('.vf-pd-subtabs .vf-landscape-only:not([data-vf-tab-id])');
      if (dBtn) dBtn.classList.toggle('active', Boolean(open));
      syncDrawerScrim();
    }

    // Sync Phone subtabs / landscape drawer before PronunciationDictionaryView scrolls tour target into view
    window.addEventListener('vocalcut:tour-action', function (ev) {
      var detail = ev && ev.detail;
      if (!detail || detail.pageId !== 'dialect') return;
      var root = document.documentElement;
      if (!root.classList.contains('vf-android-phone')) return;
      var pdShell = document.querySelector('.pd-shell');
      if (!pdShell) return;

      var isPortrait = root.classList.contains('vf-orient-portrait');
      var isLandscape = root.classList.contains('vf-orient-landscape');
      var actionId = detail.actionId || '';
      var stepId = detail.stepId || '';

      if (actionId === 'dialect-tour-show-default' || actionId === 'dialect-tour-show-mcpdict') {
        if (isPortrait) setSubtab(pdShell, 'data-vf-subtab', 'library', '.vf-pd-subtabs');
        else if (isLandscape) setLandscapeLibraryDrawer(pdShell, true);
      } else if (actionId === 'dialect-tour-show-entry') {
        if (stepId === 'dialect-list') {
          if (isPortrait) setSubtab(pdShell, 'data-vf-subtab', 'list', '.vf-pd-subtabs');
          else if (isLandscape) setLandscapeLibraryDrawer(pdShell, false);
        } else {
          if (isPortrait) setSubtab(pdShell, 'data-vf-subtab', 'editor', '.vf-pd-subtabs');
          else if (isLandscape) {
            setLandscapeLibraryDrawer(pdShell, false);
            setSubtab(pdShell, 'data-vf-subtab', 'editor', '.vf-pd-subtabs');
          }
        }
      } else if (actionId === 'dialect-tour-show-tools' || actionId === 'dialect-tour-open-yue-tone') {
        if (isPortrait) setSubtab(pdShell, 'data-vf-subtab', 'tools', '.vf-pd-subtabs');
        else if (isLandscape) {
          setLandscapeLibraryDrawer(pdShell, false);
          setSubtab(pdShell, 'data-vf-subtab', 'tools', '.vf-pd-subtabs');
        }
      } else if (actionId === 'dialect-tour-open-yue-sandhi') {
        if (isPortrait) setSubtab(pdShell, 'data-vf-subtab', 'editor', '.vf-pd-subtabs');
        else if (isLandscape) {
          setLandscapeLibraryDrawer(pdShell, false);
          setSubtab(pdShell, 'data-vf-subtab', 'editor', '.vf-pd-subtabs');
        }
      } else if (actionId === 'dialect-open-mcpdict') {
        if (isPortrait) setSubtab(pdShell, 'data-vf-subtab', 'list', '.vf-pd-subtabs');
        else if (isLandscape) {
          setLandscapeLibraryDrawer(pdShell, false);
          setSubtab(pdShell, 'data-vf-subtab', 'editor', '.vf-pd-subtabs');
        }
      }

      window.setTimeout(function () {
        window.dispatchEvent(new Event('resize'));
      }, 120);
    });

    // Teleported .pd-import-modal "前往汉字音典面板" lives outside .pd-shell: switch Portrait to list
    document.addEventListener('click', function (ev) {
      var btn = ev.target && ev.target.closest ? ev.target.closest('.pd-import-modal button') : null;
      if (!btn || (btn.textContent || '').indexOf('前往汉字音典面板') === -1) return;
      var root = document.documentElement;
      if (!root.classList.contains('vf-android-phone') || !root.classList.contains('vf-orient-portrait')) return;
      var pdShell = document.querySelector('.pd-shell');
      if (pdShell) setSubtab(pdShell, 'data-vf-subtab', 'list', '.vf-pd-subtabs');
    });
  }

  function startOverlayObserver() {
    syncFromNativeOrWindow();
    scheduleSync();
    installTouchBridges();
    installDialectTourAndModalBridge();
    if (!window.__VF_UPDATE_BTN_HOOKED__) {
      window.__VF_UPDATE_BTN_HOOKED__ = true;
      document.addEventListener('click', function (ev) {
        if (!window.VoxFiguraAndroid || typeof window.VoxFiguraAndroid.openAppUpdater !== 'function') return;
        var btn = ev.target && ev.target.closest ? ev.target.closest('button') : null;
        if (!btn || btn.closest('.vc-upd-dialog') || btn.closest('#vf-mobile-more-sheet')) return;
        var label = (btn.textContent || '').replace(/\s+/g, ' ').trim();
        if (btn.classList.contains('hdr-update-trigger') || /^(?:检查更新|检查更新与说明|发现新版本\s+v)/.test(label)) {
          ev.preventDefault();
          ev.stopPropagation();
          closeOpenTopBarMenus();
          window.VoxFiguraAndroid.openAppUpdater();
        }
      }, true);
    }
    window.addEventListener('pagehide', function () {
      if (lastKeepScreenOn && window.VoxFiguraAndroid && typeof window.VoxFiguraAndroid.setKeepScreenOn === 'function') {
        lastKeepScreenOn = false;
        try { window.VoxFiguraAndroid.setKeepScreenOn(false); } catch (_e) {}
      }
    });
    window.addEventListener('resize', syncFromNativeOrWindow);
    window.addEventListener('orientationchange', function () {
      window.setTimeout(syncFromNativeOrWindow, 60);
    });
    var obs = new MutationObserver(function () {
      syncTechChartModalsImmediate();
      scheduleSync();
    });
    obs.observe(document.documentElement, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ['class', 'data-theme', 'data-style', 'data-bg', 'disabled']
    });
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', startOverlayObserver, { once: true });
  } else {
    startOverlayObserver();
  }
})();
