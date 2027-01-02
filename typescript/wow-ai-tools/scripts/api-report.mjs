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

// Run after building: pnpm --filter @ahoo-wang/wow-ai-tools test:api [-u]
import { fileURLToPath } from 'node:url';
import { Extractor, ExtractorConfig } from '@microsoft/api-extractor';
import { runApiReport } from '../../../.github/scripts/api-report.mjs';

runApiReport({
  packageDir: 'wow-ai-tools',
  packageRoot: fileURLToPath(new URL('../', import.meta.url)),
  target: 'ES2022',
  entries: {
    'dist/index.d.ts': 'root',
    'dist/client.d.ts': 'client',
    'dist/registry.d.ts': 'registry',
    'dist/view.d.ts': 'view',
  },
  pages: {
    root: { entry: '@ahoo-wang/wow-ai-tools', page: 'symbols.md' },
    client: {
      entry: '@ahoo-wang/wow-ai-tools/client',
      page: 'symbols-client.md',
    },
    registry: {
      entry: '@ahoo-wang/wow-ai-tools/registry',
      page: 'symbols-registry.md',
    },
    view: {
      entry: '@ahoo-wang/wow-ai-tools/view',
      page: 'symbols-view.md',
    },
  },
  extractor: { Extractor, ExtractorConfig },
});
