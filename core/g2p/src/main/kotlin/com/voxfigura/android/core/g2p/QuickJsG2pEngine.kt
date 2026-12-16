package com.voxfigura.android.core.g2p

import android.content.Context
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream

@Serializable
data class MandarinConversionResult(
    val ipa: String,
    val tokens: List<MandarinTokenInfo>,
)

@Serializable
data class MandarinTokenInfo(
    val char: String,
    val ipa: String,
    val pinyin: String = "",
    val tone: Int = 0,
    val mapped: Boolean = true,
    val explicitTone: Boolean = false,
)

@Serializable
data class DialectLookupResult(
    val dialectId: String,
    val dialectName: String,
    val perCharChoices: List<List<String>>,
)

@Serializable
data class HistoricalLookupResult(
    val schemeId: String,
    val schemeName: String,
    val perCharChoices: List<List<String>>,
)

@Serializable
data class DialectSchemeInfo(
    val id: String,
    val name: String,
    val shortLabel: String,
    val license: String,
    val phonologyNote: String,
    val catalogOnly: Boolean = false,
)

@Serializable
data class HistoricalSchemeInfo(
    val id: String,
    val name: String,
    val shortLabel: String,
    val storageKind: String,
    val description: String,
    val epistemicTier: String = "academic",
    val derivationMode: String = "source-table",
    val hiddenByDefault: Boolean = false,
    val epistemicBadge: String = "",
    val disclaimer: String = "",
)

@Serializable
data class MultiLangResult(
    val language: String,
    val input: String,
    val ipa: String,
    val syllables: List<String> = emptyList(),
)

@Serializable
data class JapaneseMoraG2p(
    val text: String,
    val ipa: String,
    val tone: String = "L",
    val pauseMs: Float = 0f,
    val phraseEnd: Boolean = false,
    val accentPhraseEnd: Boolean = false,
    val isQuestion: Boolean = false,
)

@Serializable
data class EnglishSyllableG2p(
    val text: String,
    val ipa: String,
    val stress: String = "0",
    val language: String = "en",
)

@Serializable
data class KoreanSyllableG2p(
    val text: String,
    val ipa: String,
)

/**
 * Isolates QuickJS + upstream `g2p-core.bundle.js` on a single-thread dispatcher.
 * Exposes pure Kotlin suspend APIs to UI and feature modules.
 */
class QuickJsG2pEngine(private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true }
    private val initMutex = Mutex()
    private val asyncCallMutex = Mutex()
    private val asyncSeq = AtomicLong(0L)
    private val jsExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "voxfigura-quickjs-g2p").apply { isDaemon = true }
    }
    private val jsDispatcher = jsExecutor.asCoroutineDispatcher()
    private val closeScope = CoroutineScope(SupervisorJob() + jsDispatcher)

    @Volatile
    private var runtime: QuickJs? = null

    @Volatile
    private var closed: Boolean = false

    private suspend fun ensureRuntime(): QuickJs = withContext(jsDispatcher) {
        check(!closed) { "QuickJsG2pEngine has been closed" }
        runtime?.let { return@withContext it }
        initMutex.withLock {
            check(!closed) { "QuickJsG2pEngine has been closed" }
            runtime?.let { return@withLock it }
            val qjs = QuickJs.create(jsDispatcher)
            try {
                qjs.maxStackSize = 1024L * 1024L
                qjs.memoryLimit = 128L * 1024L * 1024L
                qjs.function("__vfReadJsonTextSync") { args ->
                    val name = args.firstOrNull()?.toString() ?: ""
                    readAssetText("dicts/$name")
                }

                qjs.asyncFunction("__vfReadAssetUrl") { args ->
                    val url = args.firstOrNull()?.toString() ?: ""
                    readAssetTextFromUrl(url)
                }

                qjs.evaluate<Any?>(
                """
                globalThis.window = globalThis;
                if (typeof globalThis.console === 'undefined') {
                    globalThis.console = { log() {}, warn() {}, error() {} };
                }
                globalThis.__vfLoadJsonSync = function(name) {
                    return JSON.parse(__vfReadJsonTextSync(String(name)));
                };
                if (typeof globalThis.TextEncoder === 'undefined') {
                    globalThis.TextEncoder = class TextEncoder {
                        encode(str) {
                            const s = String(str ?? '');
                            const out = [];
                            for (let i = 0; i < s.length; i++) {
                                let cp = s.charCodeAt(i);
                                if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < s.length) {
                                    const lo = s.charCodeAt(i + 1);
                                    if (lo >= 0xDC00 && lo <= 0xDFFF) {
                                        cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                                        i++;
                                    } else {
                                        cp = 0xFFFD;
                                    }
                                } else if (cp >= 0xD800 && cp <= 0xDFFF) {
                                    cp = 0xFFFD;
                                }
                                if (cp < 0x80) {
                                    out.push(cp);
                                } else if (cp < 0x800) {
                                    out.push(0xC0 | (cp >> 6), 0x80 | (cp & 0x3F));
                                } else if (cp < 0x10000) {
                                    out.push(0xE0 | (cp >> 12), 0x80 | ((cp >> 6) & 0x3F), 0x80 | (cp & 0x3F));
                                } else {
                                    out.push(
                                        0xF0 | (cp >> 18),
                                        0x80 | ((cp >> 12) & 0x3F),
                                        0x80 | ((cp >> 6) & 0x3F),
                                        0x80 | (cp & 0x3F)
                                    );
                                }
                            }
                            return new Uint8Array(out);
                        }
                    };
                }
                if (typeof globalThis.TextDecoder === 'undefined') {
                    globalThis.TextDecoder = class TextDecoder {
                        decode(input) {
                            if (input == null) return '';
                            const view = ArrayBuffer.isView(input)
                                ? new Uint8Array(input.buffer, input.byteOffset, input.byteLength)
                                : new Uint8Array(input);
                            let out = '';
                            let i = 0;
                            while (i < view.length) {
                                const b0 = view[i++];
                                if (b0 < 0x80) {
                                    out += String.fromCharCode(b0);
                                } else if ((b0 & 0xE0) === 0xC0 && i < view.length) {
                                    const b1 = view[i++];
                                    if ((b1 & 0xC0) !== 0x80) { out += '\uFFFD'; continue; }
                                    const cp = ((b0 & 0x1F) << 6) | (b1 & 0x3F);
                                    out += cp >= 0x80 ? String.fromCharCode(cp) : '\uFFFD';
                                } else if ((b0 & 0xF0) === 0xE0 && i + 1 < view.length) {
                                    const b1 = view[i++];
                                    const b2 = view[i++];
                                    if ((b1 & 0xC0) !== 0x80 || (b2 & 0xC0) !== 0x80) { out += '\uFFFD'; continue; }
                                    const cp = ((b0 & 0x0F) << 12) | ((b1 & 0x3F) << 6) | (b2 & 0x3F);
                                    out += (cp >= 0x800 && (cp < 0xD800 || cp > 0xDFFF)) ? String.fromCharCode(cp) : '\uFFFD';
                                } else if ((b0 & 0xF8) === 0xF0 && i + 2 < view.length) {
                                    const b1 = view[i++];
                                    const b2 = view[i++];
                                    const b3 = view[i++];
                                    if ((b1 & 0xC0) !== 0x80 || (b2 & 0xC0) !== 0x80 || (b3 & 0xC0) !== 0x80) { out += '\uFFFD'; continue; }
                                    const cp = ((b0 & 0x07) << 18) | ((b1 & 0x3F) << 12) | ((b2 & 0x3F) << 6) | (b3 & 0x3F);
                                    if (cp >= 0x10000 && cp <= 0x10FFFF) {
                                        const u = cp - 0x10000;
                                        out += String.fromCharCode(0xD800 + (u >> 10), 0xDC00 + (u & 0x3FF));
                                    } else {
                                        out += '\uFFFD';
                                    }
                                } else {
                                    out += '\uFFFD';
                                }
                            }
                            return out;
                        }
                    };
                }
                if (typeof globalThis.AbortSignal === 'undefined') {
                    globalThis.AbortSignal = {
                        timeout() { return undefined; },
                        abort() { return undefined; },
                    };
                }
                globalThis.fetch = async function(url) {
                    const txt = await __vfReadAssetUrl(String(url));
                    return {
                        ok: true,
                        status: 200,
                        async text() { return txt; },
                        async blob() {
                            return {
                                slice() {
                                    return {
                                        async arrayBuffer() {
                                            return new Uint8Array([0x23, 0x20]).buffer;
                                        }
                                    };
                                },
                                async text() { return txt; }
                            };
                        }
                    };
                };
                undefined;
                """.trimIndent(),
                )

                val bundleCode = context.assets.open("voxfigura/js/g2p-core.bundle.js")
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
                qjs.evaluate<Any?>(bundleCode)

                // Install thin Kotlin-JSON helper wrappers inside QuickJS
                qjs.evaluate<Any?>(
                """
                globalThis.__vfApi = {
                    convertMandarin(text, standard, showTone) {
                        const raw = String(text || '');
                        const hanParenRe = /([\u3400-\u4dbf\u4e00-\u9fff])(?:\(([^()]{1,10})\)|（([^（）]{1,10})）)/gu;
                        const strippedParts = [];
                        const overrideByIdx = new Map();
                        let strippedLen = 0;
                        let lastIdx = 0;
                        for (const m of raw.matchAll(hanParenRe)) {
                            const mIdx = m.index ?? 0;
                            if (mIdx > lastIdx) {
                                const seg = raw.slice(lastIdx, mIdx);
                                strippedParts.push(seg);
                                strippedLen += Array.from(seg).length;
                            }
                            const han = m[1];
                            const inner = m[2] ?? m[3] ?? '';
                            const parsed = VoxG2pCore.g2p.parseMandarinParenAnnotation(inner);
                            const resolved = parsed ? VoxG2pCore.g2p.resolveMandarinPinyinOverride(han, parsed, standard) : null;
                            if (parsed && resolved) {
                                overrideByIdx.set(strippedLen, { han, parsed, resolved });
                                strippedParts.push(han);
                                strippedLen += 1;
                            } else {
                                strippedParts.push(m[0]);
                                strippedLen += Array.from(m[0]).length;
                            }
                            lastIdx = mIdx + m[0].length;
                        }
                        if (lastIdx < raw.length) {
                            strippedParts.push(raw.slice(lastIdx));
                        }
                        const strippedText = strippedParts.join('');
                        const tokens = VoxG2pCore.g2p.convertText(strippedText, standard, {}, Boolean(showTone));
                        const mappedTokens = tokens.map((t, idx) => {
                            const ov = overrideByIdx.get(idx);
                            if (ov && t.char === ov.han) {
                                const rawPrimary = String(ov.resolved.primary || '');
                                const ipaVal = showTone ? rawPrimary : rawPrimary.replace(/[˥˦˧˨˩]+$/gu, '');
                                const canonMatch = String(ov.resolved.canonical || '').match(/([0-5])$/);
                                const toneNum = ov.parsed.tone !== undefined
                                    ? ov.parsed.tone
                                    : (canonMatch ? (Number(canonMatch[1]) === 5 ? 0 : Number(canonMatch[1])) : 0);
                                return {
                                    char: t.char,
                                    ipa: ipaVal || (t.kind === 'mapped' ? t.value : t.char),
                                    pinyin: ov.parsed.pinyin || (t.kind === 'mapped' ? (t.entry.pinyin || '') : ''),
                                    tone: toneNum,
                                    mapped: true,
                                    explicitTone: true
                                };
                            }
                            return t.kind === 'mapped'
                                ? { char: t.char, ipa: t.value, pinyin: t.entry.pinyin || '', tone: t.entry.tone || 0, mapped: true, explicitTone: false }
                                : { char: t.char, ipa: t.char, pinyin: '', tone: 0, mapped: false, explicitTone: false };
                        });
                        const ipa = mappedTokens.map(t => t.ipa).join(' ').replace(/\s+/g, ' ').trim();
                        return JSON.stringify({ ipa, tokens: mappedTokens });
                    },
                    tokenizeIpa(rawIpa) {
                        const cleaned = String(rawIpa || '').trim().replace(/^\[|\]$/g, '');
                        if (!cleaned) return JSON.stringify([]);
                        const segs = VoxG2pCore.frontend.splitPhoneNotation(cleaned);
                        if (Array.isArray(segs) && segs.length > 0) {
                            return JSON.stringify(segs);
                        }
                        return JSON.stringify([]);
                    },
                    parseVoqs(rawText) {
                        return JSON.stringify(VoxG2pCore.frontend.parseVoqsScopedText(String(rawText || '')));
                    },
                    listDialects() {
                        return JSON.stringify(VoxG2pCore.g2p.SINITIC_DIALECT_SCHEMES.map(s => ({
                            id: s.id, name: s.name, shortLabel: s.shortLabel, license: s.license, phonologyNote: s.phonologyNote, catalogOnly: Boolean(s.catalogOnly)
                        })));
                    },
                    listHistorical() {
                        return JSON.stringify(VoxG2pCore.g2p.HISTORICAL_CHINESE_SCHEMES.map(s => ({
                            id: s.id,
                            name: s.name,
                            shortLabel: s.shortLabel,
                            storageKind: s.storageKind,
                            description: s.description,
                            epistemicTier: s.epistemicTier || 'academic',
                            derivationMode: s.derivationMode || 'source-table',
                            hiddenByDefault: Boolean(s.hiddenByDefault),
                            epistemicBadge: s.epistemicBadge || '',
                            disclaimer: s.disclaimer || ''
                        })));
                    },
                    async lookupDialect(dialectId, hanText) {
                        const lex = await VoxG2pCore.g2p.loadSiniticDialectDictionary(dialectId);
                        const hits = VoxG2pCore.g2p.lookupSiniticDialectHanRun(hanText, lex);
                        return JSON.stringify({
                            dialectId,
                            dialectName: lex.meta.name,
                            perCharChoices: hits.map(arr => Array.from(arr))
                        });
                    },
                    async lookupHistorical(schemeId, hanText) {
                        const lex = await VoxG2pCore.g2p.loadHistoricalChineseDictionary(schemeId);
                        const hits = VoxG2pCore.g2p.lookupHistoricalChineseHanRun(hanText, lex);
                        const meta = VoxG2pCore.g2p.HISTORICAL_CHINESE_SCHEMES.find(s => s.id === schemeId);
                        return JSON.stringify({
                            schemeId,
                            schemeName: meta ? meta.name : schemeId,
                            perCharChoices: hits.map(arr => Array.from(arr))
                        });
                    },
                    async lookupCantonese(text) {
                        const trimmed = String(text || '').trim();
                        if (!trimmed) {
                            return JSON.stringify({ language: 'yue', input: '', ipa: '', syllables: [] });
                        }
                        const spaceTokens = trimmed.split(/\s+/u).filter(Boolean);
                        if (spaceTokens.length > 0 && spaceTokens.every(tok => VoxG2pCore.g2p.isJyutpingToken(tok))) {
                            const syls = spaceTokens.map(tok => VoxG2pCore.g2p.jyutpingToNarrowIpa(tok, true) || tok);
                            return JSON.stringify({ language: 'yue', input: trimmed, ipa: syls.join(' '), syllables: syls });
                        }
                        const lex = await VoxG2pCore.g2p.loadCantoneseDictionary();
                        const perChar = VoxG2pCore.g2p.lookupCantoneseHanRun(trimmed, lex);
                        const syls = perChar.map(ch => ch[0] ? (VoxG2pCore.g2p.jyutpingToNarrowIpa(ch[0], true) || ch[0]) : '?');
                        return JSON.stringify({ language: 'yue', input: trimmed, ipa: syls.join(' '), syllables: syls });
                    },
                    async analyzeJapaneseMoras(text) {
                        const plan = await VoxG2pCore.g2p.analyzeJapaneseAccent(String(text || ''));
                        const moras = (plan && Array.isArray(plan.moras)) ? plan.moras.map(m => ({
                            text: String(m.text || ''),
                            ipa: String(m.ipa || '').trim() || 'a',
                            tone: String(m.tone || 'L').trim() || 'L',
                            pauseMs: Number.isFinite(Number(m.pauseMs)) ? Math.max(0, Number(m.pauseMs)) : 0,
                            phraseEnd: Boolean(m.phraseEnd),
                            accentPhraseEnd: Boolean(m.accentPhraseEnd),
                            isQuestion: Boolean(m.isQuestion)
                        })) : [];
                        return JSON.stringify(moras);
                    },
                    async analyzeEnglishSyllables(text) {
                        const cmu = await VoxG2pCore.g2p.loadCmu();
                        const rows = VoxG2pCore.g2p.reviewText(
                            String(text || ''),
                            'Standard Chinese (Beijing)严',
                            cmu,
                            new Map(),
                            undefined,
                            { splitEnglishSyllables: false, primaryLang: 'en' }
                        );
                        const out = [];
                        for (const r of rows) {
                            if (!r || !r.word || !r.ipa) continue;
                            if (r.language === 'ipa') {
                                out.push({ text: String(r.word), ipa: String(r.ipa).trim(), stress: '', language: 'ipa' });
                            } else {
                                const rawIpa = String(r.ipa);
                                const stress = rawIpa.includes('ˈ') ? '1' : (rawIpa.includes('ˌ') ? '2' : '0');
                                const cleaned = rawIpa.replace(/[ˈˌ]/g, '').trim() || 'ə';
                                out.push({ text: String(r.word), ipa: cleaned, stress, language: String(r.language || 'en') });
                            }
                        }
                        return JSON.stringify(out);
                    },
                    async lookupEnglish(text) {
                        const cmu = await VoxG2pCore.g2p.loadCmu();
                        const words = String(text || '').trim().toLowerCase().split(/\s+/u).filter(Boolean);
                        const syls = [];
                        for (const w of words) {
                            const clean = w.replace(/[^a-z'-]/g, '');
                            if (!clean) continue;
                            const hits = cmu.get(clean);
                            if (hits && hits.length > 0) {
                                syls.push(VoxG2pCore.g2p.arpaToIpa(hits[0]));
                            }
                        }
                        return JSON.stringify({ language: 'en', input: text, ipa: syls.join(' '), syllables: syls });
                    },
                    async lookupJapanese(text) {
                        const plan = await VoxG2pCore.g2p.analyzeJapaneseAccent(String(text || ''));
                        const syls = plan.moras.map(m => m.ipa + (m.tone === 'H↘' ? 'ꜜ' : ''));
                        return JSON.stringify({ language: 'ja', input: text, ipa: syls.join(' '), syllables: syls });
                    },
                    lookupKorean(text) {
                        const runs = String(text || '').match(/[\uac00-\ud7af]+/gu) || [];
                        const syls = [];
                        for (const run of runs) {
                            const res = VoxG2pCore.g2p.koreanWordToNarrowIpaSyllables(run);
                            if (res && Array.isArray(res.syllables)) {
                                syls.push(...res.syllables);
                            }
                        }
                        return JSON.stringify({ language: 'ko', input: text, ipa: syls.join(' '), syllables: syls });
                    },
                    analyzeKoreanSyllables(text) {
                        const runs = String(text || '').match(/[\uac00-\ud7af]+/gu) || [];
                        const out = [];
                        for (const run of runs) {
                            const rows = VoxG2pCore.g2p.reviewKoreanWord(run);
                            if (Array.isArray(rows)) {
                                for (const r of rows) {
                                    if (r && r.ipa) {
                                        out.push({ text: String(r.word || ''), ipa: String(r.ipa).trim() });
                                    }
                                }
                            }
                        }
                        return JSON.stringify(out);
                    },
                    lookupSpanish(text) {
                        const words = String(text || '').trim().split(/\s+/u).filter(Boolean);
                        const syls = [];
                        for (const w of words) {
                            if (!/[a-zA-ZáéíóúüñÁÉÍÓÚÜÑ]/u.test(w)) continue;
                            const res = VoxG2pCore.g2p.spanishWordToNarrowIpaSyllables(w);
                            if (res && Array.isArray(res.syllables)) {
                                syls.push(...res.syllables);
                            }
                        }
                        return JSON.stringify({ language: 'es', input: text, ipa: syls.join(' '), syllables: syls });
                    }
                };
                globalThis.__vfAsyncSlots = Object.create(null);
                globalThis.__vfRunAsync = function(id, promise) {
                    Promise.resolve(promise).then(
                        function(v) { globalThis.__vfAsyncSlots[id] = { ok: true, val: String(v) }; },
                        function(e) { globalThis.__vfAsyncSlots[id] = { ok: false, err: String((e && (e.stack || e.message)) || e) }; }
                    );
                    return undefined;
                };
                globalThis.__vfTakeAsync = function(id) {
                    const slot = globalThis.__vfAsyncSlots[id];
                    delete globalThis.__vfAsyncSlots[id];
                    return slot ? JSON.stringify(slot) : '';
                };
                undefined;
                """.trimIndent(),
                )

                runtime = qjs
                qjs
            } catch (t: Throwable) {
                runCatching { qjs.close() }
                throw t
            }
        }
    }

    private fun readAssetTextFromUrl(url: String): String {
        val clean = url.substringBefore('?').trimStart('/', '.')
        val mapped = if (clean.startsWith("vocal-tract/assets/")) {
            "dicts/" + clean.removePrefix("vocal-tract/assets/")
        } else {
            clean
        }
        return readAssetText(mapped)
    }

    private fun readAssetText(relUnderVoxfigura: String): String {
        val clean = relUnderVoxfigura.trimStart('/', '.')
        val noGz = clean.removeSuffix(".gz").removeSuffix(".vfgz")
        val candidates = listOf(
            clean,
            "$clean.vfgz",
            "$noGz.vfgz",
            noGz,
            "$clean.gz",
        ).distinct()

        val assetManager = context.assets
        var bytes: ByteArray? = null
        for (candidate in candidates) {
            val loaded = runCatching {
                assetManager.open("voxfigura/$candidate").use { it.readBytes() }
            }.getOrNull()
            if (loaded != null) {
                bytes = loaded
                break
            }
        }
        val payload = bytes ?: throw FileNotFoundException("QuickJS G2P asset not found: voxfigura/$clean")
        return if (payload.size >= 2 && payload[0] == 0x1f.toByte() && payload[1] == 0x8b.toByte()) {
            GZIPInputStream(payload.inputStream()).use { gz ->
                val out = ByteArrayOutputStream(payload.size * 2)
                gz.copyTo(out)
                out.toString(Charsets.UTF_8.name())
            }
        } else {
            payload.toString(Charsets.UTF_8)
        }
    }

    suspend fun convertMandarin(
        text: String,
        standard: String = "Standard Chinese (Beijing)严",
        showTone: Boolean = true,
    ): MandarinConversionResult = withContext(jsDispatcher) {
        val qjs = ensureRuntime()
        val rawJson = qjs.evaluate<String>(
            "__vfApi.convertMandarin(${jsonLiteral(text)}, ${jsonLiteral(standard)}, $showTone)",
        )
        json.decodeFromString(rawJson)
    }

    suspend fun tokenizeIpa(ipa: String): List<String> = withContext(jsDispatcher) {
        val qjs = ensureRuntime()
        val rawJson = qjs.evaluate<String>("__vfApi.tokenizeIpa(${jsonLiteral(ipa)})")
        json.decodeFromString(rawJson)
    }

    suspend fun parseVoqsRawJson(rawText: String): String = withContext(jsDispatcher) {
        val qjs = ensureRuntime()
        qjs.evaluate<String>("__vfApi.parseVoqs(${jsonLiteral(rawText)})")
    }

    suspend fun listDialectSchemes(): List<DialectSchemeInfo> = withContext(jsDispatcher) {
        val qjs = ensureRuntime()
        val rawJson = qjs.evaluate<String>("__vfApi.listDialects()")
        json.decodeFromString(rawJson)
    }

    suspend fun listHistoricalSchemes(): List<HistoricalSchemeInfo> = withContext(jsDispatcher) {
        val qjs = ensureRuntime()
        val rawJson = qjs.evaluate<String>("__vfApi.listHistorical()")
        json.decodeFromString(rawJson)
    }

    private suspend fun evalAsyncJson(qjs: QuickJs, promiseExpr: String): String = asyncCallMutex.withLock {
        val id = asyncSeq.incrementAndGet().toString()
        val idLit = jsonLiteral(id)
        var slotRaw = ""
        try {
            qjs.evaluate<Any?>("__vfRunAsync($idLit, $promiseExpr); undefined;")
        } finally {
            slotRaw = withContext(NonCancellable) {
                runCatching { qjs.evaluate<String>("__vfTakeAsync($idLit)") }.getOrDefault("")
            }
        }
        check(slotRaw.isNotEmpty()) { "QuickJS async Promise did not settle for $promiseExpr" }
        val obj = json.parseToJsonElement(slotRaw).jsonObject
        val ok = obj["ok"]?.jsonPrimitive?.booleanOrNull == true
        if (!ok) {
            val err = obj["err"]?.jsonPrimitive?.content ?: "QuickJS async error"
            throw IllegalStateException(err)
        }
        obj["val"]?.jsonPrimitive?.content ?: throw IllegalStateException("Missing resolved QuickJS async payload")
    }

    suspend fun lookupDialect(dialectId: String, hanText: String): DialectLookupResult = withContext(jsDispatcher) {
        val qjs = ensureRuntime()
        val rawJson = evalAsyncJson(qjs, "__vfApi.lookupDialect(${jsonLiteral(dialectId)}, ${jsonLiteral(hanText)})")
        json.decodeFromString(rawJson)
    }

    suspend fun lookupHistorical(schemeId: String, hanText: String): HistoricalLookupResult = withContext(jsDispatcher) {
        val qjs = ensureRuntime()
        val rawJson = evalAsyncJson(qjs, "__vfApi.lookupHistorical(${jsonLiteral(schemeId)}, ${jsonLiteral(hanText)})")
        json.decodeFromString(rawJson)
    }

    suspend fun lookupCantonese(text: String): MultiLangResult = withContext(jsDispatcher) {
        val qjs = ensureRuntime()
        val rawJson = evalAsyncJson(qjs, "__vfApi.lookupCantonese(${jsonLiteral(text)})")
        json.decodeFromString(rawJson)
    }

    suspend fun lookupEnglish(text: String): MultiLangResult = withContext(jsDispatcher) {
        val qjs = ensureRuntime()
        val rawJson = evalAsyncJson(qjs, "__vfApi.lookupEnglish(${jsonLiteral(text)})")
        json.decodeFromString(rawJson)
    }

    suspend fun analyzeJapaneseMoras(text: String): List<JapaneseMoraG2p> = withContext(jsDispatcher) {
        val qjs = ensureRuntime()
        val rawJson = evalAsyncJson(qjs, "__vfApi.analyzeJapaneseMoras(${jsonLiteral(text)})")
        json.decodeFromString(rawJson)
    }

    suspend fun analyzeEnglishSyllables(text: String): List<EnglishSyllableG2p> = withContext(jsDispatcher) {
        val qjs = ensureRuntime()
        val rawJson = evalAsyncJson(qjs, "__vfApi.analyzeEnglishSyllables(${jsonLiteral(text)})")
        json.decodeFromString(rawJson)
    }

    suspend fun lookupJapanese(text: String): MultiLangResult = withContext(jsDispatcher) {
        val qjs = ensureRuntime()
        val rawJson = evalAsyncJson(qjs, "__vfApi.lookupJapanese(${jsonLiteral(text)})")
        json.decodeFromString(rawJson)
    }

    suspend fun lookupKorean(text: String): MultiLangResult = withContext(jsDispatcher) {
        val qjs = ensureRuntime()
        val rawJson = qjs.evaluate<String>("__vfApi.lookupKorean(${jsonLiteral(text)})")
        json.decodeFromString(rawJson)
    }

    suspend fun analyzeKoreanSyllables(text: String): List<KoreanSyllableG2p> = withContext(jsDispatcher) {
        val qjs = ensureRuntime()
        val rawJson = qjs.evaluate<String>("__vfApi.analyzeKoreanSyllables(${jsonLiteral(text)})")
        json.decodeFromString(rawJson)
    }

    suspend fun lookupSpanish(text: String): MultiLangResult = withContext(jsDispatcher) {
        val qjs = ensureRuntime()
        val rawJson = qjs.evaluate<String>("__vfApi.lookupSpanish(${jsonLiteral(text)})")
        json.decodeFromString(rawJson)
    }

    suspend fun trimMemory() {
        if (closed) return
        val active = runtime ?: return
        runCatching {
            withContext(jsDispatcher) {
                asyncCallMutex.withLock {
                    if (runtime === active && !closed) {
                        active.evaluate<Any?>("globalThis.__vfAsyncSlots = Object.create(null); undefined;")
                    }
                }
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        closeScope.launch {
            asyncCallMutex.withLock {
                initMutex.withLock {
                    runCatching { runtime?.close() }
                    runtime = null
                }
            }
        }.invokeOnCompletion {
            runCatching { jsExecutor.shutdown() }
        }
    }

    private fun jsonLiteral(value: String): String = kotlinx.serialization.json.JsonPrimitive(value).toString()
}
