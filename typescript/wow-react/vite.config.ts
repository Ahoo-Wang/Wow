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

import { defineConfig } from 'vite';
import dts from 'unplugin-dts/vite';
import react, { reactCompilerPreset } from '@vitejs/plugin-react';
import babel from '@rolldown/plugin-babel';

export default defineConfig({
  build: {
    // Disable JS minification (same as wow-view-engine, #9475): this package
    // compiles with `reactCompilerPreset()`, whose `bb0:` block labels Oxc
    // minifier can mangle onto top-level import bindings, breaking Vite 7's
    // `ssrTransform` and Vitest `server.deps.inline`.
    minify: false,
    sourcemap: true,
    lib: {
      entry: 'src/index.ts',
      formats: ['es'],
      fileName: () => 'index.es.js',
    },
    rolldownOptions: {
      // Peers and dependencies stay external: React and its compiler runtime
      // (`react/compiler-runtime`), the Fetcher and Wow packages, and dequal.
      external: [/^react(?:-dom)?(?:\/|$)/, /^@ahoo-wang\//, /^dequal(?:\/|$)/],
      output: {
        keepNames: true,
        // Keep pure/side-effect annotations while omitting JSDoc and license
        // headers from runtime JS (public docs ship in `.d.ts`).
        comments: { annotation: true, jsdoc: false, legal: false },
      },
    },
  },
  plugins: [
    dts({
      outDirs: 'dist',
      tsconfigPath: './tsconfig.json',
    }),
    react(),
    babel({
      presets: [reactCompilerPreset()],
    }),
  ],
});
