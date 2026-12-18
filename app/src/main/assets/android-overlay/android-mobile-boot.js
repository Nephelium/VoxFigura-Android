(function () {
  'use strict';

  // Zero-overhead ES5 compatibility polyfills for legacy Android System WebView (Chrome 85-118)
  (function installLegacyWebViewPolyfills() {
    var G = typeof globalThis !== 'undefined' ? globalThis : window;
    if (!G) return;

    function defineNonEnum(obj, name, fn) {
      if (!obj || typeof obj[name] === 'function') return;
      try {
        Object.defineProperty(obj, name, {
          value: fn,
          writable: true,
          configurable: true,
          enumerable: false
        });
      } catch (_e) {
        try { obj[name] = fn; } catch (_e2) {}
      }
    }

    function toIntegerOrInfinity(val) {
      var n = Number(val);
      if (isNaN(n) || n === 0) return 0;
      if (n === Infinity || n === -Infinity) return n;
      return n > 0 ? Math.floor(n) : Math.ceil(n);
    }

    function toArrayEs5(iterable) {
      if (iterable === null || iterable === undefined) {
        throw new TypeError('Value is not iterable');
      }
      if (Array.isArray(iterable)) return iterable.slice();
      if (typeof Array.from === 'function') return Array.from(iterable);
      var out = [];
      if (typeof Symbol === 'function' && Symbol.iterator && typeof iterable[Symbol.iterator] === 'function') {
        var it = iterable[Symbol.iterator]();
        var step;
        while (!(step = it.next()).done) {
          out.push(step.value);
        }
        return out;
      }
      if (typeof iterable.length === 'number') {
        for (var i = 0; i < iterable.length; i++) out.push(iterable[i]);
        return out;
      }
      throw new TypeError('Value is not iterable');
    }

    function makeDomException(message, name) {
      try {
        if (typeof G.DOMException === 'function') {
          return new G.DOMException(message, name);
        }
      } catch (_e) {}
      var err = new Error(message);
      err.name = name || 'Error';
      return err;
    }

    function abortControllerWithReason(controller, reason) {
      if (!controller) return;
      var sig = controller.signal;
      if (sig && !('reason' in sig) && reason !== undefined) {
        try {
          Object.defineProperty(sig, 'reason', {
            value: reason,
            configurable: true,
            enumerable: true,
            writable: false
          });
        } catch (_e0) {}
      }
      try {
        controller.abort(reason);
      } catch (_e1) {
        try { controller.abort(); } catch (_e2) {}
      }
      if (sig && sig.reason === undefined && reason !== undefined) {
        try {
          Object.defineProperty(sig, 'reason', {
            value: reason,
            configurable: true,
            enumerable: true,
            writable: false
          });
        } catch (_e3) {}
      }
    }

    // 1. AbortSignal.timeout / AbortSignal.any / AbortSignal.prototype.throwIfAborted
    if (typeof G.AbortSignal === 'function') {
      if (typeof G.AbortController === 'function') {
        defineNonEnum(G.AbortSignal, 'timeout', function timeout(ms) {
          var delay = Number(ms);
          if (isNaN(delay) || delay < 0) delay = 0;
          var controller = new G.AbortController();
          if (isFinite(delay)) {
            var capped = delay > 2147483647 ? 2147483647 : delay;
            G.setTimeout(function () {
              abortControllerWithReason(
                controller,
                makeDomException('The operation was aborted due to timeout', 'TimeoutError')
              );
            }, capped);
          }
          return controller.signal;
        });

        defineNonEnum(G.AbortSignal, 'any', function any(signals) {
          var controller = new G.AbortController();
          var list = toArrayEs5(signals);
          var i;
          for (i = 0; i < list.length; i++) {
            var entry = list[i];
            if (!entry || typeof entry !== 'object' || !('aborted' in entry)) {
              throw new TypeError('Failed to execute "any" on "AbortSignal": member is not an AbortSignal.');
            }
          }
          for (i = 0; i < list.length; i++) {
            if (list[i].aborted) {
              var existingReason = list[i].reason !== undefined
                ? list[i].reason
                : makeDomException('Aborted', 'AbortError');
              abortControllerWithReason(controller, existingReason);
              return controller.signal;
            }
          }
          if (list.length === 0) {
            return controller.signal;
          }
          var bound = [];
          var settled = false;
          function cleanup() {
            for (var j = 0; j < bound.length; j++) {
              try {
                bound[j].signal.removeEventListener('abort', bound[j].handler);
              } catch (_e) {}
            }
            bound.length = 0;
          }
          for (i = 0; i < list.length; i++) {
            (function (src) {
              function onAbort() {
                if (settled) return;
                settled = true;
                cleanup();
                var reason = src.reason !== undefined
                  ? src.reason
                  : makeDomException('Aborted', 'AbortError');
                abortControllerWithReason(controller, reason);
              }
              bound.push({ signal: src, handler: onAbort });
              if (typeof src.addEventListener === 'function') {
                src.addEventListener('abort', onAbort, { once: true });
              }
            })(list[i]);
          }
          return controller.signal;
        });
      }

      if (G.AbortSignal.prototype) {
        defineNonEnum(G.AbortSignal.prototype, 'throwIfAborted', function throwIfAborted() {
          if (this && this.aborted) {
            throw this.reason !== undefined
              ? this.reason
              : makeDomException('Aborted', 'AbortError');
          }
        });
      }
    }

    // 2. Array.prototype ES2022/ES2023 non-enumerable methods (+ String / TypedArray .at)
    function atImpl(index) {
      if (this === null || this === undefined) {
        throw new TypeError('Cannot convert undefined or null to object');
      }
      var o = Object(this);
      var len = o.length >>> 0;
      var k = toIntegerOrInfinity(index);
      if (k < 0) k += len;
      if (k < 0 || k >= len) return undefined;
      return o[k];
    }

    defineNonEnum(Array.prototype, 'at', atImpl);
    defineNonEnum(String.prototype, 'at', function at(index) {
      if (this === null || this === undefined) {
        throw new TypeError('Cannot convert undefined or null to object');
      }
      var s = String(this);
      var len = s.length;
      var k = toIntegerOrInfinity(index);
      if (k < 0) k += len;
      if (k < 0 || k >= len) return undefined;
      return s.charAt(k);
    });
    if (typeof Int8Array === 'function' && typeof Object.getPrototypeOf === 'function') {
      var typedArrayProto = Object.getPrototypeOf(Int8Array.prototype);
      if (typedArrayProto && typedArrayProto !== Object.prototype) {
        defineNonEnum(typedArrayProto, 'at', atImpl);
      }
    }

    defineNonEnum(Array.prototype, 'toReversed', function toReversed() {
      if (this === null || this === undefined) {
        throw new TypeError('Cannot convert undefined or null to object');
      }
      var o = Object(this);
      var len = o.length >>> 0;
      var out = new Array(len);
      for (var k = 0; k < len; k++) {
        out[k] = o[len - 1 - k];
      }
      return out;
    });

    defineNonEnum(Array.prototype, 'toSorted', function toSorted(compareFn) {
      if (compareFn !== undefined && typeof compareFn !== 'function') {
        throw new TypeError('The comparison function must be either a function or undefined');
      }
      if (this === null || this === undefined) {
        throw new TypeError('Cannot convert undefined or null to object');
      }
      var o = Object(this);
      var len = o.length >>> 0;
      var out = new Array(len);
      for (var k = 0; k < len; k++) {
        out[k] = o[k];
      }
      return compareFn === undefined ? out.sort() : out.sort(compareFn);
    });

    defineNonEnum(Array.prototype, 'toSpliced', function toSpliced(start, deleteCount) {
      if (this === null || this === undefined) {
        throw new TypeError('Cannot convert undefined or null to object');
      }
      var o = Object(this);
      var len = o.length >>> 0;
      var relStart = toIntegerOrInfinity(start);
      var actualStart = relStart < 0 ? Math.max(len + relStart, 0) : Math.min(relStart, len);
      var insertCount = arguments.length > 2 ? arguments.length - 2 : 0;
      var actualSkip;
      if (arguments.length === 0) {
        actualSkip = 0;
      } else if (arguments.length === 1) {
        actualSkip = len - actualStart;
      } else {
        var dc = toIntegerOrInfinity(deleteCount);
        actualSkip = Math.min(Math.max(dc, 0), len - actualStart);
      }
      var newLen = len - actualSkip + insertCount;
      var out = new Array(newLen);
      var idx = 0;
      var k;
      for (k = 0; k < actualStart; k++) {
        out[idx++] = o[k];
      }
      for (k = 2; k < arguments.length; k++) {
        out[idx++] = arguments[k];
      }
      for (k = actualStart + actualSkip; k < len; k++) {
        out[idx++] = o[k];
      }
      return out;
    });

    defineNonEnum(Array.prototype, 'findLast', function findLast(predicate, thisArg) {
      if (this === null || this === undefined) {
        throw new TypeError('Cannot convert undefined or null to object');
      }
      if (typeof predicate !== 'function') {
        throw new TypeError('predicate must be a function');
      }
      var o = Object(this);
      var len = o.length >>> 0;
      for (var k = len - 1; k >= 0; k--) {
        var val = o[k];
        if (predicate.call(thisArg, val, k, o)) {
          return val;
        }
      }
      return undefined;
    });

    defineNonEnum(Array.prototype, 'findLastIndex', function findLastIndex(predicate, thisArg) {
      if (this === null || this === undefined) {
        throw new TypeError('Cannot convert undefined or null to object');
      }
      if (typeof predicate !== 'function') {
        throw new TypeError('predicate must be a function');
      }
      var o = Object(this);
      var len = o.length >>> 0;
      for (var k = len - 1; k >= 0; k--) {
        var val = o[k];
        if (predicate.call(thisArg, val, k, o)) {
          return k;
        }
      }
      return -1;
    });

    // 3. Object.hasOwn
    var ownHasProp = Object.prototype.hasOwnProperty;
    defineNonEnum(Object, 'hasOwn', function hasOwn(obj, prop) {
      if (obj === null || obj === undefined) {
        throw new TypeError('Cannot convert undefined or null to object');
      }
      return ownHasProp.call(Object(obj), prop);
    });

    // 4. String.prototype.replaceAll
    defineNonEnum(String.prototype, 'replaceAll', function replaceAll(searchValue, replaceValue) {
      if (this === null || this === undefined) {
        throw new TypeError('String.prototype.replaceAll called on null or undefined');
      }
      var str = String(this);
      var isRegExp = searchValue instanceof RegExp || Object.prototype.toString.call(searchValue) === '[object RegExp]';
      if (isRegExp) {
        var flags = typeof searchValue.flags === 'string' ? searchValue.flags : '';
        if (!searchValue.global && flags.indexOf('g') === -1) {
          throw new TypeError('String.prototype.replaceAll called with a non-global RegExp argument');
        }
        return str.replace(searchValue, replaceValue);
      }
      var search = String(searchValue);
      var escaped = search.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
      return str.replace(new RegExp(escaped, 'g'), replaceValue);
    });

    // 5. Promise.withResolvers
    if (typeof Promise === 'function') {
      defineNonEnum(Promise, 'withResolvers', function withResolvers() {
        var resolve, reject;
        var C = this;
        var promise = new C(function (res, rej) {
          resolve = res;
          reject = rej;
        });
        return { promise: promise, resolve: resolve, reject: reject };
      });
    }

    // 6. crypto.randomUUID (RFC 4122 v4 fallback via crypto.getRandomValues)
    var cryptoObj = G.crypto;
    if (cryptoObj && typeof cryptoObj === 'object' && typeof cryptoObj.randomUUID !== 'function' && typeof cryptoObj.getRandomValues === 'function') {
      var randomUUIDImpl = function randomUUID() {
        var bytes = new Uint8Array(16);
        cryptoObj.getRandomValues(bytes);
        bytes[6] = (bytes[6] & 0x0f) | 0x40;
        bytes[8] = (bytes[8] & 0x3f) | 0x80;
        var hex = [];
        for (var i = 0; i < 16; i++) {
          var h = bytes[i].toString(16);
          hex.push(h.length === 1 ? '0' + h : h);
        }
        return (
          hex[0] + hex[1] + hex[2] + hex[3] + '-' +
          hex[4] + hex[5] + '-' +
          hex[6] + hex[7] + '-' +
          hex[8] + hex[9] + '-' +
          hex[10] + hex[11] + hex[12] + hex[13] + hex[14] + hex[15]
        );
      };
      if (typeof G.Crypto === 'function' && G.Crypto.prototype && cryptoObj instanceof G.Crypto) {
        defineNonEnum(G.Crypto.prototype, 'randomUUID', randomUUIDImpl);
      }
      if (typeof cryptoObj.randomUUID !== 'function') {
        defineNonEnum(cryptoObj, 'randomUUID', randomUUIDImpl);
      }
    }

    // 7. CanvasRenderingContext2D / OffscreenCanvasRenderingContext2D / Path2D .roundRect
    function parseCornerRadius(val) {
      if (val && typeof val === 'object') {
        var rx = Number(val.x);
        var ry = Number(val.y);
        if (!isFinite(rx) || !isFinite(ry)) return NaN;
        var mr = Math.min(rx, ry);
        return mr < 0 ? 0 : mr;
      }
      var n = Number(val);
      if (!isFinite(n)) return NaN;
      return n < 0 ? 0 : n;
    }

    function roundRectImpl(x, y, w, h, radii) {
      x = Number(x);
      y = Number(y);
      w = Number(w);
      h = Number(h);
      if (!isFinite(x) || !isFinite(y) || !isFinite(w) || !isFinite(h)) return;

      var tl = 0, tr = 0, br = 0, bl = 0;
      if (radii !== undefined) {
        var isList = Array.isArray(radii)
          || (radii && typeof radii === 'object' && (
            typeof radii.length === 'number'
            || (typeof Symbol === 'function' && Symbol.iterator && typeof radii[Symbol.iterator] === 'function')
          ));
        if (isList) {
          var arr = toArrayEs5(radii);
          if (arr.length === 1) {
            tl = tr = br = bl = parseCornerRadius(arr[0]);
          } else if (arr.length === 2) {
            tl = br = parseCornerRadius(arr[0]);
            tr = bl = parseCornerRadius(arr[1]);
          } else if (arr.length === 3) {
            tl = parseCornerRadius(arr[0]);
            tr = bl = parseCornerRadius(arr[1]);
            br = parseCornerRadius(arr[2]);
          } else if (arr.length >= 4) {
            tl = parseCornerRadius(arr[0]);
            tr = parseCornerRadius(arr[1]);
            br = parseCornerRadius(arr[2]);
            bl = parseCornerRadius(arr[3]);
          }
        } else {
          tl = tr = br = bl = parseCornerRadius(radii);
        }
      }
      if (!isFinite(tl) || !isFinite(tr) || !isFinite(br) || !isFinite(bl)) return;

      var x0 = w < 0 ? x + w : x;
      var y0 = h < 0 ? y + h : y;
      var aw = Math.abs(w);
      var ah = Math.abs(h);
      var scale = Math.min(
        1,
        tl + tr > 0 ? aw / (tl + tr) : 1,
        tr + br > 0 ? ah / (tr + br) : 1,
        br + bl > 0 ? aw / (br + bl) : 1,
        bl + tl > 0 ? ah / (bl + tl) : 1
      );
      if (scale < 1) {
        tl *= scale;
        tr *= scale;
        br *= scale;
        bl *= scale;
      }

      this.moveTo(x0 + tl, y0);
      this.lineTo(x0 + aw - tr, y0);
      if (tr > 0) this.arcTo(x0 + aw, y0, x0 + aw, y0 + tr, tr);
      this.lineTo(x0 + aw, y0 + ah - br);
      if (br > 0) this.arcTo(x0 + aw, y0 + ah, x0 + aw - br, y0 + ah, br);
      this.lineTo(x0 + bl, y0 + ah);
      if (bl > 0) this.arcTo(x0, y0 + ah, x0, y0 + ah - bl, bl);
      this.lineTo(x0, y0 + tl);
      if (tl > 0) this.arcTo(x0, y0, x0 + tl, y0, tl);
      this.closePath();
    }

    if (typeof G.CanvasRenderingContext2D === 'function' && G.CanvasRenderingContext2D.prototype) {
      defineNonEnum(G.CanvasRenderingContext2D.prototype, 'roundRect', roundRectImpl);
    }
    if (typeof G.OffscreenCanvasRenderingContext2D === 'function' && G.OffscreenCanvasRenderingContext2D.prototype) {
      defineNonEnum(G.OffscreenCanvasRenderingContext2D.prototype, 'roundRect', roundRectImpl);
    }
    if (typeof G.Path2D === 'function' && G.Path2D.prototype) {
      defineNonEnum(G.Path2D.prototype, 'roundRect', roundRectImpl);
    }

    // 8. Lightweight AudioContext constructor fallback when { sampleRate } fails on legacy ROM/WebView
    var NativeAudioContext = G.AudioContext || G.webkitAudioContext;
    if (typeof NativeAudioContext === 'function' && !NativeAudioContext.__vfAudioCtxWrapped) {
      var WrappedAudioContext = function AudioContext(options) {
        if (arguments.length === 0 || options === undefined) {
          return new NativeAudioContext();
        }
        try {
          return new NativeAudioContext(options);
        } catch (err) {
          var hasSampleRate = Boolean(options && typeof options === 'object' && 'sampleRate' in options);
          var errName = err && err.name ? String(err.name) : '';
          if (hasSampleRate && (errName === 'NotSupportedError' || errName === 'TypeError' || err instanceof TypeError)) {
            return new NativeAudioContext();
          }
          throw err;
        }
      };
      WrappedAudioContext.prototype = NativeAudioContext.prototype;
      if (typeof Object.setPrototypeOf === 'function') {
        try { Object.setPrototypeOf(WrappedAudioContext, NativeAudioContext); } catch (_e) {}
      }
      try {
        var staticKeys = Object.getOwnPropertyNames(NativeAudioContext);
        for (var si = 0; si < staticKeys.length; si++) {
          var sk = staticKeys[si];
          if (sk === 'prototype' || sk === 'length' || sk === 'name' || sk === 'arguments' || sk === 'caller') continue;
          if (!ownHasProp.call(WrappedAudioContext, sk)) {
            var desc = Object.getOwnPropertyDescriptor(NativeAudioContext, sk);
            if (desc) Object.defineProperty(WrappedAudioContext, sk, desc);
          }
        }
      } catch (_e2) {}
      WrappedAudioContext.__vfAudioCtxWrapped = true;
      try {
        G.AudioContext = WrappedAudioContext;
      } catch (_e3) {}
    }
  })();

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
      var prefsChanged = !prefsRaw;
      if (prefsRaw) {
        try {
          var parsed = JSON.parse(prefsRaw);
          if (parsed && typeof parsed === 'object') {
            prefs = parsed;
          } else {
            prefsChanged = true;
          }
        } catch (_e) {
          prefs = {};
          prefsChanged = true;
        }
      }
      if (!prefs.defaultTractViewMode) {
        prefs.defaultTractViewMode = '2d';
        prefsChanged = true;
      }
      if (profile.formFactor === 'phone') {
        if (!window.localStorage.getItem('vocalcut.zoom.v1')) {
          window.localStorage.setItem('vocalcut.zoom.v1', JSON.stringify({ scale: 1, auto: false }));
        }
        if (!prefs.navPlacement) {
          prefs.navPlacement = 'left';
          prefsChanged = true;
        }
        if (!prefs.aiDrawerDockMode) {
          prefs.aiDrawerDockMode = 'overlay';
          prefsChanged = true;
        }
        if (!window.localStorage.getItem('vc.onboarding.v1')) {
          window.localStorage.setItem('vc.onboarding.v1', JSON.stringify({ autoEnabled: false, completedPages: {} }));
        }
      }
      if (prefsChanged) {
        window.localStorage.setItem('vocalcut.prefs.v1', JSON.stringify(prefs));
      }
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

    // Suppress upstream desktop App.vue false-positive "saved to default Downloads folder" Toast before Android SAF opens
    window.addEventListener('vocalcut:download-requested', function (e) {
      e.stopImmediatePropagation();
    }, true);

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
