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

// Run after building: pnpm --filter @ahoo-wang/wow-client test:api [-u]
import { fileURLToPath } from 'node:url';
import { Extractor, ExtractorConfig } from '@microsoft/api-extractor';
import { runApiReport } from '../../../.github/scripts/api-report.mjs';

runApiReport({
  packageDir: 'wow-client',
  packageRoot: fileURLToPath(new URL('../', import.meta.url)),
  entries: {
    'dist/index.d.ts': 'root',
    'dist/dsl.d.ts': 'dsl',
    'dist/errors.d.ts': 'errors',
    'dist/testing.d.ts': 'testing',
    'dist/routes.d.ts': 'routes',
    'dist/spi.d.ts': 'spi',
  },
  pages: {
    root: { entry: '@ahoo-wang/wow-client', page: 'symbols.md' },
    dsl: { entry: '@ahoo-wang/wow-client/dsl', page: 'symbols-dsl.md' },
    errors: {
      entry: '@ahoo-wang/wow-client/errors',
      page: 'symbols-errors.md',
    },
    testing: {
      entry: '@ahoo-wang/wow-client/testing',
      page: 'symbols-testing.md',
    },
    routes: {
      entry: '@ahoo-wang/wow-client/routes',
      page: 'symbols-routes.md',
    },
    spi: { entry: '@ahoo-wang/wow-client/spi', page: 'symbols-spi.md' },
  },
  extractor: { Extractor, ExtractorConfig },
});
