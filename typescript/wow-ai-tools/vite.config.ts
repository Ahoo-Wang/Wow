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

const EXTERNAL_PACKAGES = new Set([
  '@ahoo-wang/wow-client',
  '@ahoo-wang/wow-view-engine',
  'mdast-util-from-markdown',
  'react',
]);

function packageOf(id: string): string {
  if (id.startsWith('@')) {
    const [scope, pkg] = id.split('/');
    return `${scope}/${pkg}`;
  }
  return id.split('/')[0];
}

export default defineConfig({
  build: {
    sourcemap: true,
    lib: {
      entry: {
        index: 'src/index.ts',
        client: 'src/client.ts',
        registry: 'src/registry.ts',
        view: 'src/view.ts',
      },
      formats: ['es'],
      name: 'WowAiTools',
      fileName: (_format, entryName) => `${entryName}.es.js`,
    },
    rollupOptions: {
      external: id =>
        !id.startsWith('.') &&
        !id.startsWith('/') &&
        EXTERNAL_PACKAGES.has(packageOf(id)),
      output: {
        // One output module per source file, so `sideEffects: false` keeps
        // `./`, `./client`, `./registry`, and `./view` cleanly isolated and
        // preserves exact `Object.is` identity across entries.
        preserveModules: true,
        preserveModulesRoot: 'src',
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
