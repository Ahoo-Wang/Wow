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

// Run after building: pnpm --filter @ahoo-wang/wow-view-engine test:api [-u]
import { fileURLToPath } from 'node:url';
import { Extractor, ExtractorConfig } from '@microsoft/api-extractor';
import { runApiReport } from '../../../.github/scripts/api-report.mjs';
import { INDEX_PAGES } from './symbol-index.mjs';

const UI_FORGOTTEN = [
  // `TokenName` and `FveToken` are read off the theme's registry, whose
  // machine form is `dist/theme-tokens.json`; the names are in the report.
  'TOKENS',
  'RoleArea',
  // What a chart hands the image export through `ChartImageSlot`: the
  // engine's own wiring between two of its components, in the engine's
  // own types over the chart library, never a value a host builds.
  'ChartCapture',
  'CaptureChart',
  'ChartOption',
  'ChartPicture',
  'ChartPictureLibrary',
  'ChartTheme',
  'LegendEntry',
  // The English catalogue `MessageKey` is read off: its keys are in the
  // report, each wording a `string`, so a rewording changes no line of it
  // (#7022 row 29).
  'enCatalogue',
];

/**
 * The unexported symbols a signature may name, by entry, with why: data a
 * type is read off, not a type a host writes a value of.
 */
const FORGOTTEN = {
  ui: UI_FORGOTTEN,
  'ui-embed': UI_FORGOTTEN,
  'ui-workbench': UI_FORGOTTEN,
  'ui-dashboard': UI_FORGOTTEN,
};

runApiReport({
  packageDir: 'wow-view-engine',
  packageRoot: fileURLToPath(new URL('../', import.meta.url)),
  target: 'ES2023',
  entries: {
    'dist/index.d.ts': 'root',
    'dist/react/index.d.ts': 'react',
    'dist/react/surfaceHost.d.ts': 'react-surface-host',
    'dist/spi.d.ts': 'spi',
    'dist/ui/index.d.ts': 'ui',
    'dist/ui/embed.d.ts': 'ui-embed',
    'dist/ui/workbench.d.ts': 'ui-workbench',
    'dist/ui/dashboard.d.ts': 'ui-dashboard',
    'dist/testing/index.d.ts': 'testing',
    'dist/react-router/index.d.ts': 'react-router',
  },
  pages: INDEX_PAGES,
  checkUndocumented: false,
  forgottenExports: FORGOTTEN,
  extractor: { Extractor, ExtractorConfig },
});
