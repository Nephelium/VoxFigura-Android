#!/usr/bin/env node
import { createRequire } from 'node:module';
import { mkdirSync } from 'node:fs';
import path from 'node:path';
import process from 'node:process';
import { fileURLToPath } from 'node:url';

const args = process.argv.slice(2);
function getArg(name, fallback) {
  const idx = args.indexOf(name);
  return idx >= 0 && idx + 1 < args.length ? args[idx + 1] : fallback;
}

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const upstreamRoot = path.resolve(getArg('--upstream', path.resolve(repoRoot, '..', '黑客松')));
const outFile = path.resolve(getArg('--out', path.join(repoRoot, 'app', 'src', 'main', 'assets', 'voxfigura', 'js', 'g2p-core.bundle.js')));

const require = createRequire(path.join(upstreamRoot, 'package.json'));
const esbuild = require('esbuild');

mkdirSync(path.dirname(outFile), { recursive: true });

const g2pEntry = path.join(upstreamRoot, 'packages', 'g2p-ts', 'src', 'index.ts').replace(/\\/g, '/');
const coreEntry = path.join(upstreamRoot, 'packages', 'core-ts', 'src', 'index.ts').replace(/\\/g, '/');
const ipaSegmentsEntry = path.join(upstreamRoot, 'src', 'data', 'ipa-segments.ts').replace(/\\/g, '/');
const sentenceCompilerEntry = path.join(upstreamRoot, 'src', 'data', 'sentence-compiler.ts').replace(/\\/g, '/');
const voqsParserEntry = path.join(upstreamRoot, 'src', 'data', 'voqs-parser.ts').replace(/\\/g, '/');
const voqsLibraryEntry = path.join(upstreamRoot, 'src', 'data', 'voqs-library.ts').replace(/\\/g, '/');

const virtualEntry = `
import * as g2p from '${g2pEntry}';
import * as core from '${coreEntry}';
import { splitPhoneNotation, splitDiphthongParts, phoneTraits, normalizedPhone } from '${ipaSegmentsEntry}';
import { splitTextIntoSentences, classifySentenceLanguage } from '${sentenceCompilerEntry}';
import { parseVoqsScopedText, buildPhonationAnchorsFromVoqsSyllables } from '${voqsParserEntry}';
import { VOQS_PROFILES, voqsProfile } from '${voqsLibraryEntry}';

export const frontend = {
  splitPhoneNotation,
  splitDiphthongParts,
  phoneTraits,
  normalizedPhone,
  splitTextIntoSentences,
  classifySentenceLanguage,
  parseVoqsScopedText,
  buildPhonationAnchorsFromVoqsSyllables,
  VOQS_PROFILES,
  voqsProfile,
};

export { g2p, core };
export * from '${g2pEntry}';
`;

const androidQuickJsPlugin = {
  name: 'voxfigura-android-quickjs',
  setup(build) {
    build.onResolve({ filter: /^@vocalcut\/g2p$/ }, () => ({ path: g2pEntry }));
    build.onResolve({ filter: /^@vocalcut\/core$/ }, () => ({ path: coreEntry }));

    // Externalize ipa-data.json (1.59 MB) so QuickJS loads it via host asset bridge.
    build.onResolve({ filter: /ipa-data\.json$/ }, () => ({
      path: 'ipa-data.json',
      namespace: 'vf-external-json',
    }));
    build.onLoad({ filter: /.*/, namespace: 'vf-external-json' }, (args) => ({
      contents: `export default globalThis.__vfLoadJsonSync(${JSON.stringify(args.path)});`,
      loader: 'js',
    }));

    // Stub browser-only helpers pulled in transitively by voqs-library.ts
    build.onResolve({ filter: /ipa-reference-library(\.ts)?$/ }, () => ({
      path: 'ipa-reference-library-stub',
      namespace: 'vf-ui-stub',
    }));
    build.onResolve({ filter: /voice-renderer(\.ts)?$/ }, () => ({
      path: 'voice-renderer-stub',
      namespace: 'vf-ui-stub',
    }));
    build.onLoad({ filter: /.*/, namespace: 'vf-ui-stub' }, () => ({
      contents: `export const ipaReferenceUrl = () => '';
export const synthesisGainMode = {};
export const MIN_NORMALIZE_PEAK = 1e-5;
export default {};`,
      loader: 'js',
    }));

    // Stub Node built-in dynamic imports (unreachable under Android QuickJS fetch/window shim)
    build.onResolve({ filter: /^node:/ }, (args) => ({
      path: args.path,
      namespace: 'vf-node-stub',
    }));
    build.onLoad({ filter: /.*/, namespace: 'vf-node-stub' }, (args) => ({
      contents: `const fail = () => { throw new Error('Node module unavailable on Android: ${args.path}'); };
export const readFile = fail;
export const existsSync = () => false;
export const resolve = (...parts) => parts.join('/');
export const gunzipSync = fail;
export default {};`,
      loader: 'js',
    }));
  },
};

const result = await esbuild.build({
  stdin: {
    contents: virtualEntry,
    resolveDir: upstreamRoot,
    sourcefile: 'voxfigura-android-g2p-entry.ts',
    loader: 'ts',
  },
  bundle: true,
  format: 'iife',
  globalName: 'VoxG2pCore',
  platform: 'neutral',
  mainFields: ['module', 'main'],
  target: ['es2022'],
  define: {
    'import.meta.env': '{"BASE_URL":"/"}',
  },
  outfile: outFile,
  minify: true,
  keepNames: true,
  charset: 'utf8',
  plugins: [androidQuickJsPlugin],
  logLevel: 'info',
});

if (result.errors.length > 0) {
  process.exit(1);
}
console.log(`Bundled g2p-ts + core-ts + frontend -> ${outFile}`);
