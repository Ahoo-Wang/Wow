/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { readFileSync } from 'node:fs';
import { fileURLToPath, URL } from 'node:url';
import postcss from 'postcss';
import { defineConfig, type Plugin } from 'vite';
import react, { reactCompilerPreset } from '@vitejs/plugin-react';
import babel from '@rolldown/plugin-babel';
import tailwindcss from '@tailwindcss/vite';
import dts from 'unplugin-dts/vite';
import { scopeUtilities } from './scripts/scope-utilities.mjs';
import { buildThemes, presetSources } from './scripts/themes.mjs';
import { registryData } from './theme-check/registry';
import { themeSource } from './theme-check/resolve';
import { stylesParts, stylesSource } from './scripts/styles.mjs';

/**
 * The optional stylesheets, carried into `dist` beside `styles.css`:
 * `shadcn-bridge.css`, a host's shadcn tokens read into the host variables,
 * as it is written; and the presets, which `scripts/themes.mjs` makes from
 * their sources — `themes.css` with every preset and `themes/<name>.css`
 * with one each, the notes taken out. They are only `--fvp-*` assignments:
 * nothing for Tailwind or the boundary scoping to do, and nothing a library
 * build would emit on its own — an imported stylesheet is merged into
 * `styles.css`, which is exactly what an optional entry must not be.
 * `scripts/verify-package.mjs` checks what lands, by the registry this
 * also writes out as `theme-tokens.json`.
 */
const BRIDGE = fileURLToPath(
  new URL('./src/shadcn-bridge.css', import.meta.url),
);
const SOURCE = fileURLToPath(new URL('./src', import.meta.url));

const MANIFEST = JSON.parse(
  readFileSync(new URL('./package.json', import.meta.url), 'utf8'),
) as {
  dependencies: Record<string, string>;
  peerDependencies: Record<string, string>;
};
/** The packages a host installs beside this one: never bundled. */
const EXTERNAL = new Set([
  ...Object.keys(MANIFEST.dependencies),
  ...Object.keys(MANIFEST.peerDependencies),
]);
/** The package a bare specifier names (`@scope/name/sub` → `@scope/name`). */
function packageOf(id: string): string {
  const parts = id.split('/');
  return id.startsWith('@') ? parts.slice(0, 2).join('/') : parts[0];
}

/**
 * The theme's registry as JSON (`dist/theme-tokens.json`, theme-architecture.md
 * 5.2, D46 Q13): the contract's machine form, shipped beside the stylesheets
 * and outside `exports`. `scripts/verify-package.mjs` checks the built
 * stylesheets by it, and a host's tooling may read it too.
 */
function themeTokens(): string {
  return `${JSON.stringify(registryData(), null, 2)}\n`;
}

/**
 * Strips dashboard-grid-only rules (`react-grid-layout`, `react-resizable`,
 * `react-draggable`, `[data-slot="dashboard-grid"]`) from the already-scoped
 * compiled `styles.css` to produce the standalone `embed.css` paired with
 * `@ahoo-wang/wow-view-engine/ui/embed`.
 */
const GRID_ONLY_SELECTOR =
  /react-grid-layout|react-grid-item|react-resizable|react-draggable|\[data-slot=["']?dashboard-grid["']?\]/;

function buildEmbedStylesheet(compiledStylesCss: string): string {
  const root = postcss.parse(compiledStylesCss);
  root.walkRules(rule => {
    if (GRID_ONLY_SELECTOR.test(rule.selector)) {
      rule.remove();
    }
  });
  return root.toString();
}

function optionalStylesheets(): Plugin {
  return {
    name: 'fve-optional-stylesheets',
    enforce: 'post',
    buildStart() {
      this.addWatchFile(BRIDGE);
      this.addWatchFile(`${SOURCE}/themes.css`);
      this.addWatchFile(`${SOURCE}/styles.css`);
      for (const { path } of stylesParts(SOURCE)) this.addWatchFile(path);
      for (const { path } of presetSources(SOURCE)) this.addWatchFile(path);
    },
    generateBundle(_options, bundle) {
      const stylesAsset = bundle['styles.css'];
      if (
        stylesAsset &&
        stylesAsset.type === 'asset' &&
        typeof stylesAsset.source === 'string'
      ) {
        this.emitFile({
          type: 'asset',
          fileName: 'embed.css',
          source: buildEmbedStylesheet(stylesAsset.source),
        });
      }
      this.emitFile({
        type: 'asset',
        fileName: 'shadcn-bridge.css',
        source: readFileSync(BRIDGE, 'utf8'),
      });
      for (const [fileName, source] of buildThemes(SOURCE))
        this.emitFile({ type: 'asset', fileName, source });
      this.emitFile({
        type: 'asset',
        fileName: 'theme-tokens.json',
        source: themeTokens(),
      });
      // The token rules of `styles.css`, as written, for theme-check to
      // resolve a host's theme by (theme-architecture.md 5.2, S7): the built
      // stylesheet's values are rewritten by the CSS pipeline, so the checker
      // reads the source rules the package's own suites read.
      this.emitFile({
        type: 'asset',
        fileName: 'theme-source.css',
        source: themeSource(stylesSource()),
      });
    },
  };
}

// Rewrite in progress (docs/design/): the root, `/react` and `/ui` entries
// exist, with the theme shipped as a separate `/styles.css` an application
// imports explicitly.
export default defineConfig({
  resolve: { alias: { '@': fileURLToPath(new URL('./src', import.meta.url)) } },
  plugins: [
    tailwindcss(),
    react(),
    babel({ presets: [reactCompilerPreset()] }),
    dts({
      tsconfigPath: './tsconfig.json',
      // The vendored components import each other through the registry's
      // `@/ui/components/<name>` alias, which the declarations get as a
      // relative path with no extension — an error for a host under
      // node16 / nodenext resolution. Every relative specifier ends in
      // `.js`, as the package's own sources write it (verify-package 17).
      beforeWriteFile: (filePath, content) => ({
        filePath,
        content: content.replace(
          /(\bfrom\s+['"])(\.{1,2}\/[^'"]+?)(?<!\.js)(['"])/g,
          '$1$2.js$3',
        ),
      }),
    }),
    optionalStylesheets(),
  ],
  // Tailwind compiles ahead of PostCSS, so this sees the utilities it emitted
  // and keeps every one of them inside `.fve-root`.
  css: { postcss: { plugins: [scopeUtilities()] } },
  build: {
    // Disable JS minification while keeping CSS minification and stripping
    // JSDoc/legal comments from JS (as Vite's default library build did):
    // rolldown@1.4.0's Oxc minifier mangles React Compiler's `bb0:` block
    // labels onto single-letter names that collide with top-level import
    // bindings (`import { c as e } ...` + `e: {`), breaking Vite 7's
    // `ssrTransform` and Vitest `server.deps.inline` (#9475).
    minify: false,
    cssMinify: true,
    cssTarget: 'esnext',
    sourcemap: true,
    lib: {
      entry: {
        index: 'src/index.ts',
        react: 'src/react/index.ts',
        tools: 'src/tools/index.ts',
        'tool-registry': 'src/tool-registry/index.ts',
        ui: 'src/ui/index.ts',
        'ui/embed': 'src/ui/embed.ts',
        'ui/workbench': 'src/ui/workbench.ts',
        'ui/dashboard': 'src/ui/dashboard.ts',
        testing: 'src/testing/index.ts',
        'react-router': 'src/react-router/index.ts',
        styles: 'src/styles.ts',
      },
      formats: ['es'],
      fileName: (_format, entry) => `${entry}.js`,
      cssFileName: 'styles',
    },
    rolldownOptions: {
      // Every package the manifest names, as a dependency or a peer, stays
      // external, so a host installs one copy and dedupes it with its own;
      // nothing the manifest names is ever inlined as well
      // (`scripts/verify-package.mjs` 15).
      external: id => EXTERNAL.has(packageOf(id)),
      output: {
        // Keep pure/side-effect annotations for host bundlers while omitting
        // internal JSDoc and license headers from runtime JS (public docs ship
        // in `.d.ts` and notices in `THIRD_PARTY_NOTICES.md`).
        comments: { annotation: true, jsdoc: false, legal: false },
        // Keep the four `/tool-registry` submodules in independent shared
        // chunks so host shells that only wire `createViewToolRegistry` +
        // `ToolRegistryContext` stay <= 3 KB gzipped even when `/react` and
        // `/tools` are lazy-loaded, while still preserving exact `Object.is`
        // singleton identity across entries.
        codeSplitting: {
          groups: [
            {
              name: 'tool-registry-core',
              test: /\/src\/tool-registry\/registry\.ts$/,
            },
            {
              name: 'tool-registry-context',
              test: /\/src\/tool-registry\/context\.ts$/,
            },
            {
              name: 'tool-registry-security',
              test: /\/src\/tool-registry\/security\.ts$/,
            },
            {
              name: 'tool-registry-detail-bridge',
              test: /\/src\/tool-registry\/detailBridge\.ts$/,
            },
          ],
        },
      },
    },
  },
});
