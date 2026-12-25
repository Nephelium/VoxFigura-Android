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

    // 8. Android WebView AudioContext resilience:
    //    (a) Avoid forcing >=44.1 kHz { sampleRate } onto non-matching Android HAL/Bluetooth sinks
    //        (which on MIUI/HyperOS/EMUI/ColorOS/OriginOS WebView can silently succeed with
    //        state === 'running' while currentTime freezes at 0.000 and produces zero sound).
    //    (b) Preserve exact RIFF/WAVE PCM sample rates in decodeAudioData when hardware rate differs
    //        (e.g. 48 kHz synthesized WAV on a 44.1 kHz sink) so timeline sample counts stay exact.
    //    (c) Auto-resume suspended/interrupted live AudioContexts on user gesture & Activity resume.
    //    (d) Watchdog-detect frozen WebAudio render clocks (~320 ms) and seamlessly fall back to
    //        HTMLAudioElement (<audio> -> Android MediaPlayer, matching IPA Chart playback) with a
    //        synchronized virtual clock so playhead & vocal-tract animation stay in lockstep.
    var NativeAudioContext = G.AudioContext || G.webkitAudioContext;
    if (typeof NativeAudioContext === 'function' && !NativeAudioContext.__vfAudioCtxWrapped) {
      var BaseAudioCtxProto = (typeof G.BaseAudioContext === 'function' && G.BaseAudioContext.prototype)
        ? G.BaseAudioContext.prototype
        : NativeAudioContext.prototype;
      var nativeCurrentTimeDesc = null;
      try {
        nativeCurrentTimeDesc = Object.getOwnPropertyDescriptor(BaseAudioCtxProto, 'currentTime')
          || Object.getOwnPropertyDescriptor(NativeAudioContext.prototype, 'currentTime');
      } catch (_ctErr) {}
      var nativeCurrentTimeGetter = nativeCurrentTimeDesc && typeof nativeCurrentTimeDesc.get === 'function'
        ? nativeCurrentTimeDesc.get
        : null;
      var nativeDecodeAudioData = typeof BaseAudioCtxProto.decodeAudioData === 'function'
        ? BaseAudioCtxProto.decodeAudioData
        : NativeAudioContext.prototype.decodeAudioData;
      var nativeClose = typeof NativeAudioContext.prototype.close === 'function'
        ? NativeAudioContext.prototype.close
        : null;

      var liveAudioContexts = [];
      function registerLiveAudioContext(ctx) {
        if (liveAudioContexts.indexOf(ctx) === -1) liveAudioContexts.push(ctx);
      }
      function unregisterLiveAudioContext(ctx) {
        var idx = liveAudioContexts.indexOf(ctx);
        if (idx !== -1) liveAudioContexts.splice(idx, 1);
      }
      function resumeAllLiveAudioContexts() {
        for (var i = liveAudioContexts.length - 1; i >= 0; i--) {
          var c = liveAudioContexts[i];
          if (!c || c.state === 'closed') {
            liveAudioContexts.splice(i, 1);
            continue;
          }
          if (c.state === 'suspended' || c.state === 'interrupted') {
            try {
              var p = c.resume();
              if (p && typeof p.catch === 'function') p.catch(function () {});
            } catch (_re) {}
          }
        }
      }
      G.__VF_ON_ANDROID_RESUME__ = resumeAllLiveAudioContexts;
      if (typeof document !== 'undefined' && document && typeof document.addEventListener === 'function') {
        var gestureEvents = ['pointerdown', 'touchstart', 'click', 'keydown'];
        for (var ge = 0; ge < gestureEvents.length; ge++) {
          document.addEventListener(gestureEvents[ge], resumeAllLiveAudioContexts, { capture: true, passive: true });
        }
        document.addEventListener('visibilitychange', function () {
          if (document.visibilityState === 'visible') resumeAllLiveAudioContexts();
        }, false);
      }
      if (typeof G.addEventListener === 'function') {
        G.addEventListener('pageshow', resumeAllLiveAudioContexts, false);
      }

      function nowMs() {
        return (G.performance && typeof G.performance.now === 'function') ? G.performance.now() : Date.now();
      }

      function softLimitSample(s) {
        var a = Math.abs(s);
        if (a <= 0.8) return s;
        var sign = s < 0 ? -1 : 1;
        var t = (a - 0.8) / 0.18;
        var e2 = Math.exp(2 * Math.min(20, t));
        var th = (e2 - 1) / (e2 + 1);
        return sign * (0.8 + 0.18 * th);
      }

      function tryDecodePcmWavAtNativeRate(ctx, arrayBuf) {
        if (!arrayBuf || !(arrayBuf instanceof ArrayBuffer) || arrayBuf.byteLength < 44) return null;
        var view = new DataView(arrayBuf);
        if (
          view.getUint32(0, false) !== 0x52494646 || // 'RIFF'
          view.getUint32(8, false) !== 0x57415645    // 'WAVE'
        ) {
          return null;
        }
        var offset = 12;
        var audioFormat = 0;
        var numChannels = 0;
        var sampleRate = 0;
        var bitsPerSample = 0;
        var dataOffset = -1;
        var dataBytes = 0;
        while (offset + 8 <= arrayBuf.byteLength) {
          var chunkId = view.getUint32(offset, false);
          var chunkSize = view.getUint32(offset + 4, true);
          var payloadStart = offset + 8;
          if (payloadStart + chunkSize > arrayBuf.byteLength) {
            chunkSize = Math.max(0, arrayBuf.byteLength - payloadStart);
          }
          if (chunkId === 0x666d7420 && chunkSize >= 16) { // 'fmt '
            audioFormat = view.getUint16(payloadStart, true);
            numChannels = view.getUint16(payloadStart + 2, true);
            sampleRate = view.getUint32(payloadStart + 4, true);
            bitsPerSample = view.getUint16(payloadStart + 14, true);
            if (audioFormat === 0xFFFE && chunkSize >= 40) { // WAVE_FORMAT_EXTENSIBLE
              audioFormat = view.getUint16(payloadStart + 24, true);
            }
          } else if (chunkId === 0x64617461) { // 'data'
            dataOffset = payloadStart;
            dataBytes = chunkSize;
            break;
          }
          offset = payloadStart + chunkSize + (chunkSize & 1);
        }
        if (
          dataOffset < 0 ||
          numChannels < 1 || numChannels > 8 ||
          sampleRate < 8000 || sampleRate > 192000 ||
          sampleRate === ctx.sampleRate
        ) {
          return null;
        }
        var bytesPerSample = bitsPerSample >> 3;
        var isPcm = audioFormat === 1 && (bitsPerSample === 8 || bitsPerSample === 16 || bitsPerSample === 24 || bitsPerSample === 32);
        var isFloat = audioFormat === 3 && bitsPerSample === 32;
        if (!isPcm && !isFloat) return null;
        var frameStride = bytesPerSample * numChannels;
        if (frameStride <= 0) return null;
        var frameCount = Math.floor(dataBytes / frameStride);
        if (frameCount <= 0) return null;
        var outBuf;
        try {
          outBuf = ctx.createBuffer(numChannels, frameCount, sampleRate);
        } catch (_cbErr) {
          return null;
        }
        var channels = [];
        for (var ch = 0; ch < numChannels; ch++) channels.push(outBuf.getChannelData(ch));
        var pos = dataOffset;
        if (isPcm && bitsPerSample === 16) {
          for (var f16 = 0; f16 < frameCount; f16++) {
            for (var c16 = 0; c16 < numChannels; c16++) {
              channels[c16][f16] = view.getInt16(pos, true) / 32768;
              pos += 2;
            }
          }
        } else if (isFloat) {
          for (var ff = 0; ff < frameCount; ff++) {
            for (var cf = 0; cf < numChannels; cf++) {
              var fv = view.getFloat32(pos, true);
              channels[cf][ff] = Number.isFinite(fv) ? fv : 0;
              pos += 4;
            }
          }
        } else if (isPcm && bitsPerSample === 24) {
          for (var f24 = 0; f24 < frameCount; f24++) {
            for (var c24 = 0; c24 < numChannels; c24++) {
              var b0 = view.getUint8(pos);
              var b1 = view.getUint8(pos + 1);
              var b2 = view.getInt8(pos + 2);
              channels[c24][f24] = (b0 | (b1 << 8) | (b2 << 16)) / 8388608;
              pos += 3;
            }
          }
        } else if (isPcm && bitsPerSample === 32) {
          for (var f32 = 0; f32 < frameCount; f32++) {
            for (var c32 = 0; c32 < numChannels; c32++) {
              channels[c32][f32] = view.getInt32(pos, true) / 2147483648;
              pos += 4;
            }
          }
        } else if (isPcm && bitsPerSample === 8) {
          for (var f8 = 0; f8 < frameCount; f8++) {
            for (var c8 = 0; c8 < numChannels; c8++) {
              channels[c8][f8] = (view.getUint8(pos) - 128) / 128;
              pos += 1;
            }
          }
        }
        return outBuf;
      }

      function encodeAudioBufferSliceToWavBlob(audioBuffer, offsetSec, durationSec, linearGain) {
        var sr = Math.max(8000, Math.round(audioBuffer.sampleRate || 48000));
        var nCh = Math.max(1, Math.min(2, audioBuffer.numberOfChannels || 1));
        var totalFrames = audioBuffer.length || 0;
        var startFrame = Math.max(0, Math.min(totalFrames, Math.floor((offsetSec || 0) * sr)));
        var endFrame = (typeof durationSec === 'number' && Number.isFinite(durationSec) && durationSec > 0)
          ? Math.max(startFrame, Math.min(totalFrames, startFrame + Math.round(durationSec * sr)))
          : totalFrames;
        var numFrames = Math.max(1, endFrame - startFrame);
        var dataBytes = numFrames * nCh * 2;
        var wavBuf = new ArrayBuffer(44 + dataBytes);
        var dv = new DataView(wavBuf);
        dv.setUint32(0, 0x52494646, false); // RIFF
        dv.setUint32(4, 36 + dataBytes, true);
        dv.setUint32(8, 0x57415645, false); // WAVE
        dv.setUint32(12, 0x666d7420, false); // fmt 
        dv.setUint32(16, 16, true);
        dv.setUint16(20, 1, true); // PCM
        dv.setUint16(22, nCh, true);
        dv.setUint32(24, sr, true);
        dv.setUint32(28, sr * nCh * 2, true);
        dv.setUint16(32, nCh * 2, true);
        dv.setUint16(34, 16, true);
        dv.setUint32(36, 0x64617461, false); // data
        dv.setUint32(40, dataBytes, true);

        var chData = [];
        for (var c = 0; c < nCh; c++) chData.push(audioBuffer.getChannelData(c));
        var applyGain = (typeof linearGain === 'number' && Number.isFinite(linearGain) && linearGain > 1.001)
          ? Math.min(4.0, linearGain)
          : 1.0;
        var outPos = 44;
        for (var i = 0; i < numFrames; i++) {
          var idx = startFrame + i;
          for (var ch = 0; ch < nCh; ch++) {
            var s = idx < totalFrames ? chData[ch][idx] : 0;
            if (!Number.isFinite(s)) s = 0;
            if (applyGain > 1.001) s = softLimitSample(s * applyGain);
            if (s > 1) s = 1;
            else if (s < -1) s = -1;
            dv.setInt16(outPos, s < 0 ? Math.round(s * 32768) : Math.round(s * 32767), true);
            outPos += 2;
          }
        }
        return new Blob([wavBuf], { type: 'audio/wav' });
      }

      // Lightweight AudioNode.connect/disconnect & AudioParam ramp tracking for gain estimation
      // and MediaStreamAudioDestinationNode exclusion on live Android AudioContexts.
      var AudioNodeProto = typeof G.AudioNode === 'function' ? G.AudioNode.prototype : null;
      if (AudioNodeProto && !AudioNodeProto.__vfAudioConnectWrapped) {
        var origConnect = AudioNodeProto.connect;
        var origDisconnect = AudioNodeProto.disconnect;
        AudioNodeProto.connect = function connect(dest) {
          try {
            if (this && this.context && this.context.__vfState && dest && typeof dest === 'object') {
              if (!this.__vfTargets) this.__vfTargets = [];
              if (this.__vfTargets.indexOf(dest) === -1) this.__vfTargets.push(dest);
            }
          } catch (_cErr) {}
          return origConnect.apply(this, arguments);
        };
        AudioNodeProto.disconnect = function disconnect() {
          try {
            if (this && this.__vfTargets) this.__vfTargets = [];
          } catch (_dErr) {}
          return origDisconnect.apply(this, arguments);
        };
        AudioNodeProto.__vfAudioConnectWrapped = true;
      }

      var AudioParamProto = typeof G.AudioParam === 'function' ? G.AudioParam.prototype : null;
      if (AudioParamProto && !AudioParamProto.__vfAudioParamWrapped) {
        var origSetVal = AudioParamProto.setValueAtTime;
        var origLinRamp = AudioParamProto.linearRampToValueAtTime;
        if (typeof origSetVal === 'function') {
          AudioParamProto.setValueAtTime = function setValueAtTime(val, t) {
            if (typeof val === 'number' && Number.isFinite(val) && val > 0.01) this.__vfTargetGain = val;
            return origSetVal.apply(this, arguments);
          };
        }
        if (typeof origLinRamp === 'function') {
          AudioParamProto.linearRampToValueAtTime = function linearRampToValueAtTime(val, t) {
            if (typeof val === 'number' && Number.isFinite(val) && val > 0.01) this.__vfTargetGain = val;
            return origLinRamp.apply(this, arguments);
          };
        }
        AudioParamProto.__vfAudioParamWrapped = true;
      }

      function inspectPlaybackGraph(srcNode, ctx) {
        var visited = [];
        var queue = [srcNode];
        var gainProd = 1.0;
        var reachesDestination = false;
        var reachesMediaStream = false;
        var steps = 0;
        while (queue.length > 0 && steps < 24) {
          steps++;
          var cur = queue.shift();
          if (!cur || visited.indexOf(cur) !== -1) continue;
          visited.push(cur);
          if (cur === ctx.destination) {
            reachesDestination = true;
            continue;
          }
          if (
            typeof G.MediaStreamAudioDestinationNode === 'function' &&
            cur instanceof G.MediaStreamAudioDestinationNode
          ) {
            reachesMediaStream = true;
            continue;
          }
          if (cur !== srcNode && cur.gain && typeof cur.gain.value === 'number') {
            var gv = cur.gain.value;
            if (gv <= 0.001 && typeof cur.gain.__vfTargetGain === 'number' && cur.gain.__vfTargetGain > 0.01) {
              gv = cur.gain.__vfTargetGain;
            }
            if (Number.isFinite(gv) && gv >= 0) gainProd *= Math.min(4.0, gv);
          }
          var nexts = cur.__vfTargets;
          if (nexts && nexts.length) {
            for (var k = 0; k < nexts.length; k++) queue.push(nexts[k]);
          }
        }
        return {
          gain: Math.max(0, Math.min(4.0, gainProd)),
          reachesDestination: reachesDestination,
          reachesMediaStream: reachesMediaStream
        };
      }

      function activateVirtualClock(ctx, state, anchorReal) {
        if (state.stalled) return;
        state.stalled = true;
        state.virtualAnchorReal = Number.isFinite(anchorReal) ? anchorReal : 0;
        state.virtualAnchorPerfMs = nowMs();
        try {
          Object.defineProperty(ctx, 'currentTime', {
            configurable: true,
            enumerable: true,
            get: function () {
              if (ctx.state === 'closed') return state.virtualAnchorReal;
              return state.virtualAnchorReal + Math.max(0, (nowMs() - state.virtualAnchorPerfMs) / 1000);
            }
          });
        } catch (_defErr) {}
      }

      var BufSrcProto = typeof G.AudioBufferSourceNode === 'function'
        ? G.AudioBufferSourceNode.prototype
        : null;
      if (BufSrcProto && !BufSrcProto.__vfAndroidFallbackWrapped) {
        var origBufStart = BufSrcProto.start;
        var origBufStop = BufSrcProto.stop;

        function cleanupSourceFallback(src) {
          if (src.__vfWatchdogTimer) {
            clearTimeout(src.__vfWatchdogTimer);
            src.__vfWatchdogTimer = 0;
          }
          if (src.__vfDelayTimer) {
            clearTimeout(src.__vfDelayTimer);
            src.__vfDelayTimer = 0;
          }
          if (src.__vfHtmlAudio) {
            var a = src.__vfHtmlAudio;
            src.__vfHtmlAudio = null;
            try {
              a.onended = null;
              a.onerror = null;
              a.pause();
              a.removeAttribute('src');
              a.load();
            } catch (_ae) {}
          }
          if (src.__vfBlobUrl) {
            var u = src.__vfBlobUrl;
            src.__vfBlobUrl = null;
            try { URL.revokeObjectURL(u); } catch (_ue) {}
          }
        }

        function fireSourceEndedOnce(src) {
          if (src.__vfEnded || src.__vfStopped) return;
          src.__vfEnded = true;
          cleanupSourceFallback(src);
          var handler = src.__vfFallbackActive ? src.__vfFallbackOnEnded : src.onended;
          if (typeof handler === 'function') {
            try {
              handler.call(src, { type: 'ended', target: src, currentTarget: src });
            } catch (_he) {}
          }
        }

        function detachNativeOnEnded(src) {
          if (src.__vfFallbackActive) return;
          var existing = null;
          try { existing = src.onended; } catch (_oe) {}
          src.__vfFallbackOnEnded = typeof existing === 'function' ? existing : null;
          src.__vfFallbackActive = true;
          try { src.onended = null; } catch (_oe2) {}
          try {
            Object.defineProperty(src, 'onended', {
              configurable: true,
              enumerable: true,
              get: function () { return src.__vfFallbackOnEnded; },
              set: function (fn) { src.__vfFallbackOnEnded = typeof fn === 'function' ? fn : null; }
            });
          } catch (_oe3) {}
        }

        function startHtmlAudioFallback(src, ctx, state, delaySec, offsetSec, durationSec) {
          if (src.__vfStopped || src.__vfEnded || !src.buffer) return;
          var graph = inspectPlaybackGraph(src, ctx);
          if (graph.reachesMediaStream && !graph.reachesDestination) return;
          var linearGain = graph.gain;
          detachNativeOnEnded(src);
          // Silence the stalled native node so it cannot double-play if the audio thread wakes later.
          if (src.__vfNativeStarted) {
            src.__vfNativeStarted = false;
            try { src.disconnect(); } catch (_sd) {}
            try { origBufStop.call(src, 0); } catch (_ss) {}
          }
          var blob;
          try {
            blob = encodeAudioBufferSliceToWavBlob(src.buffer, offsetSec, durationSec, linearGain);
          } catch (_encErr) {
            fireSourceEndedOnce(src);
            return;
          }
          var blobUrl;
          try {
            blobUrl = URL.createObjectURL(blob);
          } catch (_urlErr) {
            fireSourceEndedOnce(src);
            return;
          }
          src.__vfBlobUrl = blobUrl;
          var launch = function () {
            src.__vfDelayTimer = 0;
            if (src.__vfStopped || src.__vfEnded) {
              cleanupSourceFallback(src);
              return;
            }
            var audioEl = new Audio(blobUrl);
            src.__vfHtmlAudio = audioEl;
            audioEl.preload = 'auto';
            audioEl.loop = Boolean(src.loop);
            try {
              var rate = src.playbackRate && typeof src.playbackRate.value === 'number'
                ? src.playbackRate.value : 1.0;
              audioEl.playbackRate = Math.max(0.25, Math.min(4.0, Number.isFinite(rate) ? rate : 1.0));
            } catch (_prErr) {}
            try {
              audioEl.volume = linearGain > 1.001 ? 1.0 : Math.max(0, Math.min(1, linearGain));
            } catch (_volErr) {}
            audioEl.onended = function () {
              if (!audioEl.loop) fireSourceEndedOnce(src);
            };
            audioEl.onerror = function () {
              fireSourceEndedOnce(src);
            };
            try {
              var playPromise = audioEl.play();
              if (playPromise && typeof playPromise.catch === 'function') {
                playPromise.catch(function () {
                  fireSourceEndedOnce(src);
                });
              }
            } catch (_playErr) {
              fireSourceEndedOnce(src);
            }
          };
          if (delaySec > 0.012) {
            src.__vfDelayTimer = setTimeout(launch, Math.round(delaySec * 1000));
          } else {
            launch();
          }
        }

        BufSrcProto.start = function start(when, offset, duration) {
          var ctx = this && this.context;
          var state = ctx && ctx.__vfState;
          if (!state || !this.buffer || typeof Audio !== 'function' || typeof URL === 'undefined' || !URL.createObjectURL) {
            return origBufStart.apply(this, arguments);
          }
          var graph = inspectPlaybackGraph(this, ctx);
          if (graph.reachesMediaStream && !graph.reachesDestination) {
            return origBufStart.apply(this, arguments);
          }
          var self = this;
          var reqWhen = (typeof when === 'number' && Number.isFinite(when)) ? when : 0;
          var reqOffset = (typeof offset === 'number' && Number.isFinite(offset) && offset > 0) ? offset : 0;
          var reqDuration = (typeof duration === 'number' && Number.isFinite(duration) && duration > 0) ? duration : undefined;
          self.__vfStopped = false;
          self.__vfEnded = false;

          if (state.stalled) {
            var nowVirt = ctx.currentTime;
            var delayVirt = Math.max(0, reqWhen - nowVirt);
            startHtmlAudioFallback(self, ctx, state, delayVirt, reqOffset, reqDuration);
            return;
          }

          var startReal = state.readRealCurrentTime();
          var delayReal = Math.max(0, reqWhen - startReal);
          self.__vfNativeStarted = true;
          if (typeof self.addEventListener === 'function') {
            self.addEventListener('ended', function () {
              if (!self.__vfFallbackActive) {
                self.__vfEnded = true;
                if (self.__vfWatchdogTimer) {
                  clearTimeout(self.__vfWatchdogTimer);
                  self.__vfWatchdogTimer = 0;
                }
              }
            }, { once: true });
          }
          var ret = origBufStart.apply(self, arguments);
          if (ctx.state === 'suspended' || ctx.state === 'interrupted') {
            try {
              var rp = ctx.resume();
              if (rp && typeof rp.catch === 'function') rp.catch(function () {});
            } catch (_rsErr) {}
          }
          var waitMs = Math.min(15000, Math.round(delayReal * 1000) + 320);
          self.__vfWatchdogTimer = setTimeout(function () {
            self.__vfWatchdogTimer = 0;
            if (self.__vfStopped || self.__vfEnded) return;
            var nowReal = state.readRealCurrentTime();
            if (nowReal > startReal + 0.015) return; // Healthy native WebAudio clock
            activateVirtualClock(ctx, state, startReal);
            startHtmlAudioFallback(self, ctx, state, 0, reqOffset, reqDuration);
          }, waitMs);
          return ret;
        };

        BufSrcProto.stop = function stop() {
          this.__vfStopped = true;
          cleanupSourceFallback(this);
          if (this.__vfFallbackActive && !this.__vfNativeStarted) {
            return;
          }
          this.__vfNativeStarted = false;
          return origBufStop.apply(this, arguments);
        };
        BufSrcProto.__vfAndroidFallbackWrapped = true;
      }

      function createAndroidAudioContext(options) {
        var ctx;
        if (arguments.length === 0 || options === undefined || options === null) {
          ctx = new NativeAudioContext();
        } else {
          var reqSr = (typeof options === 'object' && 'sampleRate' in options) ? Number(options.sampleRate) : NaN;
          // For playback contexts requesting >= 44.1 kHz (e.g. 48000 Hz), omit sampleRate so Android
          // WebView opens the device's native HAL rate instead of silently stalling on 44.1 kHz / BT sinks.
          var effectiveOpts = options;
          if (typeof options === 'object' && Number.isFinite(reqSr) && reqSr >= 44100) {
            var stripped = {};
            var hasOther = false;
            var oKeys = Object.keys(options);
            for (var ok = 0; ok < oKeys.length; ok++) {
              if (oKeys[ok] === 'sampleRate') continue;
              stripped[oKeys[ok]] = options[oKeys[ok]];
              hasOther = true;
            }
            effectiveOpts = hasOther ? stripped : undefined;
          }
          try {
            ctx = effectiveOpts === undefined ? new NativeAudioContext() : new NativeAudioContext(effectiveOpts);
          } catch (err) {
            var hasSampleRate = Boolean(options && typeof options === 'object' && 'sampleRate' in options);
            var errName = err && err.name ? String(err.name) : '';
            if (hasSampleRate && (errName === 'NotSupportedError' || errName === 'TypeError' || err instanceof TypeError)) {
              ctx = new NativeAudioContext();
            } else {
              throw err;
            }
          }
        }

        var ctxState = {
          stalled: false,
          virtualAnchorReal: 0,
          virtualAnchorPerfMs: 0,
          readRealCurrentTime: function () {
            try {
              if (nativeCurrentTimeGetter) {
                var v = nativeCurrentTimeGetter.call(ctx);
                if (typeof v === 'number' && Number.isFinite(v)) return v;
              }
              return Number(ctx.currentTime) || 0;
            } catch (_gErr) {
              return 0;
            }
          }
        };
        try {
          Object.defineProperty(ctx, '__vfState', {
            value: ctxState,
            writable: true,
            enumerable: false,
            configurable: true
          });
        } catch (_stErr) {
          ctx.__vfState = ctxState;
        }

        if (typeof nativeDecodeAudioData === 'function') {
          ctx.decodeAudioData = function decodeAudioData(audioData, successCb, errorCb) {
            var fastBuf = null;
            try {
              fastBuf = tryDecodePcmWavAtNativeRate(ctx, audioData);
            } catch (_fwErr) {
              fastBuf = null;
            }
            if (fastBuf) {
              if (typeof successCb === 'function') {
                setTimeout(function () { successCb(fastBuf); }, 0);
              }
              return Promise.resolve(fastBuf);
            }
            return nativeDecodeAudioData.apply(ctx, arguments);
          };
        }

        if (typeof nativeClose === 'function') {
          ctx.close = function close() {
            unregisterLiveAudioContext(ctx);
            return nativeClose.apply(ctx, arguments);
          };
        }

        registerLiveAudioContext(ctx);
        return ctx;
      }

      var WrappedAudioContext = function AudioContext(options) {
        return createAndroidAudioContext.apply(null, arguments);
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
        if (typeof G.webkitAudioContext === 'function') G.webkitAudioContext = WrappedAudioContext;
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
