(function () {
  'use strict';

  function readInitialProfile() {
    try {
      if (window.VoxFiguraAndroid && typeof window.VoxFiguraAndroid.getDeviceProfile === 'function') {
        var raw = window.VoxFiguraAndroid.getDeviceProfile();
        if (raw) {
          var parsed = JSON.parse(raw);
          if (parsed && parsed.formFactor) return parsed;
        }
      }
    } catch (_err) {
      // Fallback to window metrics below
    }
    var w = Math.max(1, window.innerWidth || document.documentElement.clientWidth || 390);
    var h = Math.max(1, window.innerHeight || document.documentElement.clientHeight || 844);
    var shortEdge = Math.min(w, h);
    return {
      formFactor: shortEdge >= 600 ? 'tablet' : 'phone',
      smallestWidthDp: shortEdge,
      windowWidthDp: w,
      windowHeightDp: h,
      orientation: w >= h ? 'landscape' : 'portrait',
      sizeTier: shortEdge <= 375 ? 'compact' : (shortEdge <= 420 ? 'standard' : 'large'),
      defaultOrientation: 'auto',
      tempOrientation: null,
      safeTopDp: 0,
      safeBottomDp: 0,
      safeLeftDp: 0,
      safeRightDp: 0,
      imeBottomDp: 0
    };
  }

  function applyRootProfileClasses(profile) {
    var root = document.documentElement;
    if (!root || !profile) return;
    root.classList.add('vf-android');

    var isTablet = profile.formFactor === 'tablet';
    root.classList.toggle('vf-android-tablet', isTablet);
    root.classList.toggle('vf-android-phone', !isTablet);

    var isLandscape = profile.orientation === 'landscape';
    root.classList.toggle('vf-orient-landscape', isLandscape);
    root.classList.toggle('vf-orient-portrait', !isLandscape);

    var tier = profile.sizeTier || 'standard';
    root.classList.toggle('vf-size-compact', tier === 'compact');
    root.classList.toggle('vf-size-standard', tier === 'standard');
    root.classList.toggle('vf-size-large', tier === 'large');

    var imeOpen = profile.imeOpen !== undefined
      ? Boolean(profile.imeOpen)
      : (Number(profile.imeBottomDp || 0) > 80);
    root.classList.toggle('vf-ime-open', imeOpen);

    root.style.setProperty('--android-safe-top', (Number(profile.safeTopDp || 0)) + 'px');
    root.style.setProperty('--android-safe-bottom', (Number(profile.safeBottomDp || 0)) + 'px');
    root.style.setProperty('--android-safe-left', (Number(profile.safeLeftDp || 0)) + 'px');
    root.style.setProperty('--android-safe-right', (Number(profile.safeRightDp || 0)) + 'px');
    root.style.setProperty('--android-ime-bottom', (Number(profile.imeBottomDp || 0)) + 'px');
  }

  function hydrateSavedAppearance() {
    try {
      var raw = window.localStorage.getItem('vocalcut.appearance.v1');
      if (!raw) return;
      var parsed = JSON.parse(raw);
      if (!parsed || typeof parsed !== 'object') return;
      var root = document.documentElement;
      if (!root) return;
      var savedTheme = parsed.themeMode || parsed.theme;
      if (savedTheme === 'dark' || savedTheme === 'light') {
        root.dataset.theme = savedTheme;
      } else if (savedTheme === 'system' && window.matchMedia) {
        root.dataset.theme = window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
      }
      var savedStyle = parsed.surfaceStyle || parsed.style;
      if (typeof savedStyle === 'string' && savedStyle) {
        root.dataset.style = savedStyle;
      }
    } catch (_err) {
      // Ignore invalid or restricted storage
    }
  }

  function seedInitialPreferences(profile) {
    try {
      var prefsRaw = window.localStorage.getItem('vocalcut.prefs.v1');
      var prefs = {};
      if (prefsRaw) {
        try {
          prefs = JSON.parse(prefsRaw) || {};
        } catch (_e) {
          prefs = {};
        }
      }
      if (!prefs.defaultTractViewMode) {
        prefs.defaultTractViewMode = '2d';
      }
      if (profile.formFactor === 'phone') {
        window.localStorage.setItem('vocalcut.zoom.v1', JSON.stringify({ scale: 1, auto: false }));
        prefs.navPlacement = 'left';
        prefs.aiDrawerDockMode = 'overlay';
        if (!window.localStorage.getItem('vc.onboarding.v1')) {
          window.localStorage.setItem('vc.onboarding.v1', JSON.stringify({ autoEnabled: false, completedPages: {} }));
        }
      }
      window.localStorage.setItem('vocalcut.prefs.v1', JSON.stringify(prefs));
    } catch (_err) {
      // Ignore restricted storage failures
    }
  }

  function guessMimeType(filename) {
    var ext = String(filename || '').split('.').pop().toLowerCase();
    switch (ext) {
      case 'wav': return 'audio/wav';
      case 'flac': return 'audio/flac';
      case 'm4a': return 'audio/mp4';
      case 'mp3': return 'audio/mpeg';
      case 'mid':
      case 'midi': return 'audio/midi';
      case 'vsqx':
      case 'xml': return 'application/xml';
      case 'svp':
      case 'json':
      case 'vcproj': return 'application/json';
      case 'zip': return 'application/zip';
      case 'webm': return 'video/webm';
      case 'mp4': return 'video/mp4';
      case 'gif': return 'image/gif';
      case 'png': return 'image/png';
      case 'csv': return 'text/csv';
      case 'textgrid':
      case 'srt':
      case 'ass':
      case 'txt': return 'text/plain';
      default: return 'application/octet-stream';
    }
  }

  function notifyExportStatus(ok, message, opts) {
    if (typeof window.__VF_EXPORT_RESULT__ === 'function') {
      try {
        window.__VF_EXPORT_RESULT__(Boolean(ok), String(message || ''), opts || null);
      } catch (_e) {}
    }
  }

  function detectUiLocale() {
    try {
      var raw = (document.documentElement && (document.documentElement.dataset.locale || document.documentElement.lang))
        || window.localStorage.getItem('vc.locale.v1')
        || navigator.language
        || 'zh-CN';
      var norm = String(raw).trim().toLowerCase().replace(/_/g, '-');
      if (norm === 'ja' || norm.indexOf('ja-') === 0 || norm === 'jp') return 'ja';
      if (norm === 'en' || norm.indexOf('en-') === 0) return 'en';
      if (norm === 'zh' || norm.indexOf('zh-') === 0) return 'zh-CN';
    } catch (_e) {}
    return 'zh-CN';
  }

  function bootText(key, arg) {
    var loc = detectUiLocale();
    var map = {
      readFailed: {
        'zh-CN': '读取导出数据失败 (HTTP ' + arg + ')',
        en: 'Failed to read export data (HTTP ' + arg + ')',
        ja: '書き出しデータの読み取りに失敗しました (HTTP ' + arg + ')'
      },
      emptyExport: {
        'zh-CN': '导出内容为空',
        en: 'Export payload is empty',
        ja: '書き出しデータが空です'
      },
      preparing: {
        'zh-CN': '正在准备保存文件…',
        en: 'Preparing file to save…',
        ja: '保存ファイルを準備中…'
      },
      stageFailed: {
        'zh-CN': '保存暂存失败 (HTTP ' + arg + ')',
        en: 'Failed to stage file for saving (HTTP ' + arg + ')',
        ja: '一時保存に失敗しました (HTTP ' + arg + ')'
      },
      exportFailed: {
        'zh-CN': '导出保存失败：' + (arg || '请重试'),
        en: 'Export failed: ' + (arg || 'please retry'),
        ja: '書き出し保存に失敗しました：' + (arg || '再試行してください')
      }
    };
    return (map[key] && (map[key][loc] || map[key]['zh-CN'])) || '';
  }

  async function saveUrlViaAndroidSaf(href, filenameHint, mimeHint) {
    var bridge = window.VoxFiguraAndroid;
    if (!bridge || typeof bridge.saveExport !== 'function' || !href) return false;
    var filename = String(filenameHint || 'voxfigura-export.bin').trim() || 'voxfigura-export.bin';
    var resp = await window.fetch(href);
    if (!resp.ok) throw new Error(bootText('readFailed', resp.status));
    var blob = await resp.blob();
    if (!blob || !blob.size) throw new Error(bootText('emptyExport'));
    var showedPreparing = false;
    if (blob.size > 4 * 1024 * 1024) {
      showedPreparing = true;
      notifyExportStatus(true, bootText('preparing'), { persist: true });
    }
    var mime = blob.type || mimeHint || guessMimeType(filename);
    var uploadUrl = '/api/android/export-temp?filename=' + encodeURIComponent(filename) + '&mime=' + encodeURIComponent(mime);
    var upResp = await window.fetch(uploadUrl, {
      method: 'POST',
      headers: { 'Content-Type': 'application/octet-stream' },
      body: blob
    });
    var meta = await upResp.json().catch(function () { return null; });
    if (upResp.ok && meta && meta.ok && meta.token) {
      if (showedPreparing) {
        notifyExportStatus(true, '', { dismiss: true });
      }
      bridge.saveExport(String(meta.token), String(meta.filename || filename), String(meta.mimeType || mime));
      return true;
    }
    var errMsg = (meta && (meta.hint || (meta.error && meta.error.hint))) || bootText('stageFailed', upResp.status);
    notifyExportStatus(false, errMsg);
    return false;
  }

  function installDownloadInterceptor() {
    var bridge = window.VoxFiguraAndroid;
    if (!bridge || typeof bridge.saveExport !== 'function') return;
    window.__VF_SAVE_URL_EXPORT__ = function (url, filename, mimeHint) {
      return saveUrlViaAndroidSaf(url, filename, mimeHint).catch(function (err) {
        console.warn('[VoxFiguraAndroid] SAF export failed', err);
        notifyExportStatus(false, bootText('exportFailed', err && err.message));
        return false;
      });
    };

    var nativeAnchorClick = HTMLAnchorElement.prototype.click;
    HTMLAnchorElement.prototype.click = function () {
      var anchor = this;
      if (!anchor.hasAttribute('download')) {
        return nativeAnchorClick.apply(anchor, arguments);
      }
      var href = anchor.getAttribute('href') || anchor.href || '';
      var filename = (anchor.getAttribute('download') || 'voxfigura-export.bin').trim() || 'voxfigura-export.bin';
      if (!href) return;

      saveUrlViaAndroidSaf(href, filename, '').catch(function (err) {
        console.warn('[VoxFiguraAndroid] Export intercept failed', err);
        notifyExportStatus(false, bootText('exportFailed', err && err.message));
        if (!/^blob:/i.test(href)) {
          nativeAnchorClick.call(anchor);
        }
      });
    };

    // Also intercept real user taps on rendered <a download> elements (e.g. VoiceMixerView / IPA ZIP links)
    document.addEventListener('click', function (e) {
      var target = e.target && e.target.closest ? e.target.closest('a[download]') : null;
      if (!target) return;
      var href = target.getAttribute('href') || target.href || '';
      if (!href) return;
      e.preventDefault();
      e.stopPropagation();
      var filename = (target.getAttribute('download') || 'voxfigura-export.bin').trim() || 'voxfigura-export.bin';
      saveUrlViaAndroidSaf(href, filename, '').catch(function (err) {
        console.warn('[VoxFiguraAndroid] Direct anchor download failed', err);
        notifyExportStatus(false, bootText('exportFailed', err && err.message));
      });
    }, true);
  }

  function installAndroidAudioSourceFallback() {
    if (window.__VF_GUM_FALLBACK_INSTALLED__) return;
    var md = navigator.mediaDevices;
    if (!md || typeof md.getUserMedia !== 'function') return;
    window.__VF_GUM_FALLBACK_INSTALLED__ = true;
    var nativeGetUserMedia = md.getUserMedia.bind(md);
    function isAudioSourceStartFailure(err) {
      if (!err) return false;
      var name = String(err.name || '');
      if (name === 'NotAllowedError' || name === 'SecurityError' || name === 'PermissionDeniedError') {
        return false;
      }
      var msg = String(err.message || err);
      return name === 'NotReadableError' || name === 'OverconstrainedError' || name === 'AbortError' || /could not start audio source/i.test(msg);
    }
    md.getUserMedia = async function (constraints) {
      var audioOnly = Boolean(constraints && constraints.audio && !constraints.video);
      try {
        return await nativeGetUserMedia(constraints);
      } catch (err) {
        if (!audioOnly || !isAudioSourceStartFailure(err)) throw err;
        try {
          return await nativeGetUserMedia({
            audio: {
              channelCount: 1,
              echoCancellation: false,
              noiseSuppression: false,
              autoGainControl: false
            }
          });
        } catch (err2) {
          if (!isAudioSourceStartFailure(err2)) throw err2;
          return await nativeGetUserMedia({ audio: true });
        }
      }
    };
  }

  function prewarmStageIpaFonts() {
    function warm() {
      try {
        if (!document.fonts || typeof document.fonts.load !== 'function') return;
        document.fonts.load('400 24px "Doulos SIL"').catch(function () {});
        document.fonts.load('400 24px "PTBIPAPlus"').catch(function () {});
      } catch (_e) {}
    }
    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', warm, { once: true });
    } else {
      warm();
    }
  }

  var initial = readInitialProfile();
  window.__VF_INITIAL_DEVICE_PROFILE__ = initial;
  window.__VF_DEVICE_PROFILE__ = initial;
  window.__VF_APPLY_ROOT_CLASSES__ = applyRootProfileClasses;
  applyRootProfileClasses(initial);
  hydrateSavedAppearance();
  seedInitialPreferences(initial);
  installDownloadInterceptor();
  installAndroidAudioSourceFallback();
  prewarmStageIpaFonts();
})();
