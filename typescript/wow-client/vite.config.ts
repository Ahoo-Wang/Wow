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

export default defineConfig({
  build: {
    sourcemap: true,
    lib: {
      entry: {
        index: 'src/index.ts',
        dsl: 'src/dsl.ts',
        errors: 'src/errors.ts',
        testing: 'src/testing.ts',
        routes: 'src/routes.ts',
        tools: 'src/tools.ts',
      },
      formats: ['es'],
      name: 'WowClient',
      fileName: (_format, entryName) => `${entryName}.es.js`,
    },
    rollupOptions: {
      external: ['@ahoo-wang/fetcher', '@ahoo-wang/fetcher-eventstream'],
      output: {
        // One output module per source file, so `sideEffects: false` lets an
        // application's bundler drop what it does not import.
        // verify-package.mjs bundles a probe to hold this.
        preserveModules: true,
        preserveModulesRoot: 'src',
        globals: {
          '@ahoo-wang/fetcher': 'Fetcher',
          '@ahoo-wang/fetcher-eventstream': 'FetcherEventStream',
        },
      },
    },
  },
  plugins: [
    dts({
      outDirs: 'dist',
      tsconfigPath: './tsconfig.json',
    }),
  ],
});
