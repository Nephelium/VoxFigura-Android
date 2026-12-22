#!/usr/bin/env node
import { readFileSync, existsSync } from 'node:fs';
import { gunzipSync } from 'node:zlib';
import path from 'node:path';
import vm from 'node:vm';
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const assetsRoot = path.join(repoRoot, 'app', 'src', 'main', 'assets', 'voxfigura');
const bundlePath = path.join(assetsRoot, 'js', 'g2p-core.bundle.js');

assert.ok(existsSync(bundlePath), `Missing bundle: ${bundlePath}`);
const bundleCode = readFileSync(bundlePath, 'utf8');
assert.ok(bundleCode.length < 1_000_000, `Bundle unexpectedly large (${bundleCode.length} bytes); check ipa-data.json externalization`);

function readTextAsset(rel) {
  const clean = rel.replace(/^\.?\//, '');
  let mapped = clean;
  if (clean.startsWith('vocal-tract/assets/')) {
    mapped = path.join('dicts', clean.slice('vocal-tract/assets/'.length));
  }
  const stemNoGz = mapped.endsWith('.gz') ? mapped.slice(0, -3) : mapped;
  const candidates = [
    path.join(assetsRoot, mapped),
    path.join(assetsRoot, mapped + '.vfgz'),
    path.join(assetsRoot, stemNoGz + '.vfgz'),
    path.join(assetsRoot, stemNoGz),
    path.join(assetsRoot, mapped + '.gz'),
  ];
  for (const p of candidates) {
    if (existsSync(p)) {
      const raw = readFileSync(p);
      return (raw[0] === 0x1f && raw[1] === 0x8b ? gunzipSync(raw) : raw).toString('utf8');
    }
  }
  throw new Error(`Asset not found for URL ${rel} (mapped=${mapped})`);
}

// Mirror the exact Android QuickJS host shim
const sandbox = {
  console,
  TextEncoder,
  TextDecoder,
  AbortSignal: globalThis.AbortSignal,
  __vfLoadJsonSync(name) {
    return JSON.parse(readTextAsset(path.join('dicts', name)));
  },
  async fetch(url) {
    const txt = readTextAsset(String(url));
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
              },
            };
          },
          async text() { return txt; },
        };
      },
    };
  },
};
sandbox.globalThis = sandbox;
sandbox.window = sandbox;

vm.createContext(sandbox);
vm.runInContext(bundleCode, sandbox, { filename: 'g2p-core.bundle.js' });

const api = sandbox.VoxG2pCore;
assert.ok(api && api.g2p && api.core && api.frontend, 'VoxG2pCore.g2p, .core and .frontend must be exported');

// 1. Mandarin
const zhTokens = api.g2p.convertText('你好世界', 'Standard Chinese (Beijing)严', {}, true);
const zhIpa = zhTokens.map(t => t.kind === 'mapped' ? t.value : t.char).join(' ').trim();
assert.ok(zhIpa.length > 0 && zhIpa.includes('x'), `Unexpected Mandarin IPA: ${zhIpa}`);

// 2. Cantonese
const yueSyl = api.g2p.jyutpingToNarrowIpa('gwong2');
assert.ok(yueSyl && yueSyl.includes('kʷ'), `Unexpected Cantonese Jyutping IPA: ${yueSyl}`);
const yueLex = await api.g2p.loadCantoneseDictionary();
const yueRes = api.g2p.lookupCantoneseHanRun('香港', yueLex);
assert.ok(yueRes.length === 2 && yueRes[0].length > 0, 'Cantonese dictionary lookup failed');
const yueIpa = yueRes.map((choices) => api.g2p.jyutpingToNarrowIpa(choices[0])).join(' ');

// 3. Sinitic Dialects (Shanghai Wu + restored Beida 18-dialect catalog-only shard)
assert.strictEqual(api.g2p.SINITIC_DIALECT_SCHEMES.length, 5, 'Expected 5 built-in Sinitic dialect schemes');
assert.strictEqual(api.g2p.resolveLegacySiniticDialectId('beida-18'), 'beida-18');
const wuLex = await api.g2p.loadSiniticDialectDictionary('wuu-sh');
const wuHits = api.g2p.lookupSiniticDialectHanRun('上海', wuLex);
assert.ok(wuHits && wuHits.length > 0 && wuHits[0].length > 0, 'Shanghai Wu lookup failed');
const beidaLex = await api.g2p.loadSiniticDialectDictionary('beida-18');
assert.strictEqual(beidaLex.catalogOnly, true, 'beida-18 must remain catalogOnly');
assert.ok(beidaLex.orderedKeys.length > 15000, `Unexpected beida-18 entry count: ${beidaLex.orderedKeys.length}`);
assert.deepStrictEqual(
  Array.from(api.g2p.lookupSiniticDialectHanRun('北京上海', beidaLex), (arr) => Array.from(arr)),
  [[], [], [], []],
  'catalogOnly beida-18 must return empty per-char results for free-sentence lookup',
);

// 4. Historical Chinese (21 chronological schemes incl. Zhengzhang, NullI/PBOC, Polyhedron 2022/2014 & unt 2026 RTR; no experimental schemes)
const zhengLex = await api.g2p.loadHistoricalChineseDictionary('zhengzhang');
const zhengHits = api.g2p.lookupHistoricalChineseHanRun('天', zhengLex);
assert.ok(zhengHits && zhengHits.length > 0 && zhengHits[0].length > 0, 'Historical Zhengzhang lookup failed');
const pbocLex = await api.g2p.loadHistoricalChineseDictionary('pboc');
const pbocHits = api.g2p.lookupHistoricalChineseHanRun('天', pbocLex);
assert.ok(pbocHits && pbocHits.length > 0 && pbocHits[0].length > 0, 'Historical NullI (PBOC) lookup failed');
const poly2022Lex = await api.g2p.loadHistoricalChineseDictionary('polyhedron');
const poly2022Hits = api.g2p.lookupHistoricalChineseHanRun('天', poly2022Lex);
assert.ok(poly2022Hits && poly2022Hits.length > 0 && poly2022Hits[0].length > 0, 'Historical Polyhedron 2022 lookup failed');
const poly2014Lex = await api.g2p.loadHistoricalChineseDictionary('polyhedron-2014');
const poly2014Hits = api.g2p.lookupHistoricalChineseHanRun('天', poly2014Lex);
assert.ok(poly2014Hits && poly2014Hits.length > 0 && poly2014Hits[0].length > 0, 'Historical Polyhedron 2014 lookup failed');
const histSchemes = Array.from(api.g2p.HISTORICAL_CHINESE_SCHEMES);
assert.strictEqual(histSchemes.length, 21, `Expected 21 historical schemes, got ${histSchemes.length}`);
const untMeta = histSchemes.find((s) => s.id === 'unt');
assert.ok(
  untMeta && untMeta.storageKind === 'qieyun' && untMeta.shortLabel.includes('2026') && untMeta.name.includes('RTR'),
  `Unexpected unt metadata: ${JSON.stringify(untMeta)}`,
);
const poly2022Meta = histSchemes.find((s) => s.id === 'polyhedron');
const poly2014Meta = histSchemes.find((s) => s.id === 'polyhedron-2014');
assert.ok(poly2022Meta && poly2022Meta.name.includes('2022'), `Unexpected polyhedron metadata: ${JSON.stringify(poly2022Meta)}`);
assert.ok(poly2014Meta && poly2014Meta.name.includes('2014'), `Unexpected polyhedron-2014 metadata: ${JSON.stringify(poly2014Meta)}`);
assert.ok(!histSchemes.some((s) => s.id === 'yec-en-hua' || s.id === 'beijing-2075'), 'Experimental schemes must be removed');
const expectedHistAttributions = [
  ['high-tang', ['unt']],
  ['mid-tang', ['unt']],
  ['n-song', ['unt']],
  ['mongol', ['unt 2023']],
  ['zhongyuan', ['unt 2021']],
  ['onp', ['赵元任', '307587']],
];
for (const [schemeId, requiredTokens] of expectedHistAttributions) {
  const meta = histSchemes.find((s) => s.id === schemeId);
  assert.ok(meta, `Missing historical scheme metadata: ${schemeId}`);
  for (const token of requiredTokens) {
    assert.ok(
      typeof meta.name === 'string' && meta.name.includes(token),
      `Historical scheme ${schemeId} name must include "${token}", got: ${JSON.stringify(meta.name)}`,
    );
  }
}

// 5. Japanese, Korean, English, Spanish
const jaEntries = await api.g2p.searchJapaneseWords('あい');
assert.ok(jaEntries && jaEntries.length > 0, 'Japanese MFA dictionary lookup failed');
const jaAccent = await api.g2p.analyzeJapaneseAccent('日本語');
assert.ok(jaAccent && jaAccent.moras.length > 0, 'Japanese accent lookup failed');

const koRes = api.g2p.koreanWordToNarrowIpaSyllables('한국');
assert.ok(koRes && koRes.syllables.length === 2 && koRes.syllables[0].includes('h'), `Korean G2P failed: ${JSON.stringify(koRes)}`);
const koWords = ['안녕', '하세요'].flatMap(w => api.g2p.reviewKoreanWord(w) || []);
assert.equal(koWords.map(r => r.word).join(''), '안녕하세요', 'Korean reviewKoreanWord split check failed');

const cmu = await api.g2p.loadCmu();
assert.ok(cmu.has('hello'), 'CMUdict lookup failed');
const enRows = api.g2p.reviewText('hello, banana chatbots!', 'Standard Chinese (Beijing)严', cmu, new Map(), undefined, {
  splitEnglishSyllables: false,
  primaryLang: 'en',
});
assert.strictEqual(enRows.map(r => r.word).join('|'), 'hello|banana|chatbots', `Unsplit English reviewText mismatch: ${JSON.stringify(enRows)}`);

const baLowerRows = api.g2p.reviewText('ba', 'Standard Chinese (Beijing)严', cmu, new Map(), undefined, {
  splitEnglishSyllables: true,
  primaryLang: 'en',
});
assert.strictEqual(baLowerRows.length, 1, `Lowercase 'ba' should resolve as single syllable: ${JSON.stringify(baLowerRows)}`);
const baUpperRows = api.g2p.reviewText('BA', 'Standard Chinese (Beijing)严', cmu, new Map(), undefined, {
  splitEnglishSyllables: true,
  primaryLang: 'en',
});
assert.strictEqual(baUpperRows.length, 2, `Uppercase 'BA' should keep acronym two-syllable reading first: ${JSON.stringify(baUpperRows)}`);

const buParsed = api.g2p.parseMandarinParenAnnotation('bu2');
const buResolved = buParsed ? api.g2p.resolveMandarinPinyinOverride('不', buParsed, 'Standard Chinese (Beijing)严') : null;
assert.ok(buResolved && buResolved.primary.includes('˧˥') && buResolved.canonical === 'bu2', `Mandarin paren override failed: ${JSON.stringify(buResolved)}`);

const esRes = api.g2p.spanishWordToNarrowIpaSyllables('hola');
assert.ok(esRes && esRes.syllables.length > 0, 'Spanish G2P failed');

assert.equal(typeof api.core.evalF0, 'function', 'core-ts evalF0 export check failed');
assert.equal(typeof api.core.evalQtaSegmentAt, 'function', 'core-ts evalQtaSegmentAt export check failed');

// 6. Frontend utilities (IPA segmentation, sentence splitting, VoQS brace parser)
const segs = api.frontend.splitPhoneNotation('t͡ɕʰi˥˩');
assert.ok(Array.isArray(segs) && segs.includes('t͡ɕʰ') && segs.includes('i'), `Unexpected IPA split: ${JSON.stringify(segs)}`);
const voqsParsed = api.frontend.parseVoqsScopedText('{3V̤ a 3V̤}');
assert.ok(voqsParsed && voqsParsed.hasBraces && Array.isArray(voqsParsed.chunks) && voqsParsed.chunks.length > 0, 'parseVoqsScopedText failed');
const sents = api.frontend.splitTextIntoSentences('你好。Hello!');
assert.ok(Array.isArray(sents) && sents.length === 2, `Unexpected sentence split: ${JSON.stringify(sents)}`);

// 7. IPA bare-token guard, dotted-circle stripping, affricate ligands, and diacritic trait parity
for (const tok of ['pã˨˧˩', 'ɯᵝ', 'tʰⁿa', 'aː̆', 'aːː']) {
  assert.strictEqual(api.g2p.looksLikeBareIpaToken(tok), true, `Expected bare IPA token: ${tok}`);
}
for (const tok of ['café', 'naïve', 'résumé']) {
  assert.strictEqual(api.g2p.looksLikeBareIpaToken(tok), false, `Expected orthographic word, not IPA: ${tok}`);
}
const spanTokens = Array.from(api.g2p.splitIpaSpanTokens('t◌ᶣ ɯ◌ᵝ'));
assert.deepStrictEqual(spanTokens, ['[tᶣ]', '[ɯᵝ]'], `Unexpected splitIpaSpanTokens: ${JSON.stringify(spanTokens)}`);
for (const af of ['ȡʑ', 'ʥ', 'ꭧ', 'p̪f', 'k͡p']) {
  assert.deepStrictEqual(Array.from(api.frontend.splitPhoneNotation(af)), [af], `Affricate ${af} must stay single segment`);
}
assert.strictEqual(api.frontend.phoneTraits('aː̆').lengthScale, 1.0, 'ː + breve should cancel lengthScale to 1.0');
assert.strictEqual(api.frontend.phoneTraits('aːː').lengthScale, 2.4, 'ːː lengthScale should clamp at 2.4');
assert.strictEqual(api.frontend.normalizedPhone('ɔ˒'), 'ɔ\u0339', 'ɔ˒ must normalize to more-rounded U+0339');
assert.strictEqual(api.frontend.normalizedPhone('ɔ˓'), 'ɔ\u031c', 'ɔ˓ must normalize to less-rounded U+031C');
for (const tm of ['\u1dc4', '\u1dc5', '\u1dc6', '\u1dc7', '\u1dc8', '\u1dc9']) {
  assert.strictEqual(api.g2p.looksLikeBareIpaToken(`a${tm}`), true, `Expected tone-marked bare IPA token: a${tm}`);
}

// 8. Phonetics A1 & zh-fold alternate Traditional expansion checks
assert.strictEqual(api.g2p.parseLanguageBracketTag('【法语】'), 'other', 'Expected 【法语】 bracket tag -> other');
const fallbackWords = Array.from(api.g2p.zhScriptFallbackWords('着眼点'));
assert.ok(fallbackWords.includes('著眼點'), `Expected zhScriptFallbackWords('着眼点') to include '著眼點', got: ${JSON.stringify(fallbackWords)}`);
assert.deepStrictEqual(Array.from(api.frontend.splitPhoneNotation('pʰʰa')), ['pʰʰ', 'a'], 'Double aspiration pʰʰ must stay single segment');
assert.strictEqual(api.frontend.phoneTraits('pʰʰ').aspirationLevel, 2, 'Expected aspirationLevel=2 for pʰʰ');

// 9. Mandarin UntPhesoca erhua & non-erhua lexicon checks
assert.ok(api.g2p.mandarinNonErhuaMeta && api.g2p.mandarinNonErhuaMeta.nonErhuaEndingCount > 0, 'mandarinNonErhuaMeta must be populated');
const erhuaFlower = api.g2p.reviewText('花儿', 'UntPhesoca严', cmu, new Map(), undefined, { erhuaMode: 'unt' });
assert.strictEqual(erhuaFlower.length, 1, `Expected 花儿 to merge under erhuaMode=unt: ${JSON.stringify(erhuaFlower)}`);
assert.strictEqual(erhuaFlower[0].erhua, true, 'Expected 花儿 row.erhua === true');
const erhuaDaughter = api.g2p.reviewText('女儿', 'UntPhesoca严', cmu, new Map(), undefined, { erhuaMode: 'unt' });
assert.strictEqual(erhuaDaughter.length, 2, `Expected 女儿 to stay split under erhuaMode=unt: ${JSON.stringify(erhuaDaughter)}`);
const erhuaSplitOverride = api.g2p.reviewText('花儿', 'UntPhesoca严', cmu, new Map(), undefined, {
  erhuaMode: 'unt',
  erhuaOverrides: { [erhuaFlower[0].erhuaPairKey]: false },
});
assert.strictEqual(erhuaSplitOverride.length, 2, `Expected erhuaOverrides=false to split 花儿: ${JSON.stringify(erhuaSplitOverride)}`);

// 10. ATR/RTR opposite tongue-root modifiers must not merge untied affricates
assert.deepStrictEqual(Array.from(api.frontend.splitPhoneNotation('t\u0318s\u0319')), ['t\u0318', 's\u0319'], 'Opposite ATR/RTR must split t̘s̙');
assert.deepStrictEqual(Array.from(api.frontend.splitPhoneNotation('t\u0318s\u0318')), ['t\u0318s\u0318'], 'Matching ATR should keep t̘s̘ merged');

// 11. Upstream v1.1.9 IPA segment & coda-release parity
assert.deepStrictEqual(Array.from(api.frontend.splitPhoneNotation('mʰa')), ['m', 'h', 'a'], 'Non-stop voiceless aspiration mʰ must decompose into m + h');
assert.deepStrictEqual(Array.from(api.frontend.splitPhoneNotation('lʰʰa')), ['l', 'hː', 'a'], 'Non-stop double aspiration lʰʰ must decompose into l + hː');
assert.deepStrictEqual(Array.from(api.frontend.splitPhoneNotation('aʰ')), ['a', 'h'], 'Vowel voiceless aspiration aʰ must decompose into a + h');
assert.deepStrictEqual(Array.from(api.frontend.splitPhoneNotation('hʰa')), ['h', 'a'], 'Redundant hʰ must normalize to h');
assert.deepStrictEqual(Array.from(api.frontend.splitPhoneNotation('mʱa')), ['mʱ', 'a'], 'Breathy murmur mʱ must remain intact');
assert.deepStrictEqual(Array.from(api.frontend.splitPhoneNotation('sɑːtʰ')), ['s', 'ɑː', 'tʰ'], 'Aspirated coda stop sɑːtʰ must preserve tʰ intact');
assert.strictEqual(api.frontend.phoneTraits('tʰ').aspirated, true, 'Aspirated coda stop tʰ must carry aspirated trait');

console.log('test_g2p_bundle OK:', JSON.stringify({
  bundleKB: Math.round(bundleCode.length / 1024),
  mandarin: zhIpa,
  cantoneseGwong2: yueSyl,
  cantoneseXiangGang: yueIpa,
  wuShanghai: wuHits.map(x => x[0]).join(' '),
  zhengzhangTian: zhengHits[0][0],
  japaneseAi: jaEntries[0]?.readings?.[0],
  japaneseMoras: jaAccent.moras.length,
  korean: koRes.syllables.join(' '),
  englishHello: cmu.get('hello')?.[0],
  spanishHola: esRes.syllables.join(' '),
  frontendSegments: segs,
  voqsChunks: voqsParsed.chunks.length,
  sentences: sents.length,
}));
