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
import {
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { Extractor, ExtractorConfig } from '@microsoft/api-extractor';
import {
  curatedCoverage,
  itemsOf,
  referenceFolder,
  renderIndex,
} from '../../../.github/scripts/symbol-index.mjs';

const packageRoot = fileURLToPath(new URL('../', import.meta.url));
const update = process.argv.includes('-u');

/** Entry declaration file (from `package.json` exports) → report name. */
const ENTRIES = {
  'dist/index.d.ts': 'root',
  'dist/client.d.ts': 'client',
  'dist/registry.d.ts': 'registry',
  'dist/view.d.ts': 'view',
};

/** Report name → the entry it reports and its symbol index page. */
const PAGES = {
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
};

const REFERENCE = referenceFolder('wow-ai-tools');

function undocumentedDeclarations(report) {
  const lines = report.split('\n');
  const names = [];
  lines.forEach((line, index) => {
    if (!/^\/\/ @\w+.*\(undocumented\)$/.test(line)) return;
    const declaration = lines
      .slice(index + 1)
      .find(next => next !== '' && !next.startsWith('//'));
    const name = declaration?.match(
      /^(?:export )?(?:declare )?(?:abstract )?(?:class|interface|type|enum|function|const|let|var|namespace) (\w+)/,
    )?.[1];
    if (name) names.push(name);
  });
  return [...new Set(names)];
}

const tempFolder = mkdtempSync(join(tmpdir(), 'wow-ai-tools-api-'));
let failed = false;
try {
  for (const [entry, name] of Object.entries(ENTRIES)) {
    const config = ExtractorConfig.prepare({
      configObject: {
        projectFolder: packageRoot,
        newlineKind: 'lf',
        mainEntryPointFilePath: join(packageRoot, entry),
        compiler: {
          overrideTsconfig: {
            compilerOptions: {
              target: 'ES2022',
              lib: ['ES2022', 'DOM', 'DOM.Iterable'],
              module: 'ESNext',
              moduleResolution: 'bundler',
              strict: true,
              skipLibCheck: true,
              types: [],
            },
            files: [join(packageRoot, entry)],
          },
        },
        apiReport: {
          enabled: true,
          reportFileName: name,
          reportFolder: join(packageRoot, 'test/api'),
          reportTempFolder: tempFolder,
          includeForgottenExports: true,
        },
        docModel: {
          enabled: true,
          apiJsonFilePath: join(tempFolder, `${name}.api.json`),
        },
        dtsRollup: { enabled: false },
        tsdocMetadata: { enabled: false },
        messages: {
          compilerMessageReporting: { default: { logLevel: 'warning' } },
          extractorMessageReporting: {
            default: { logLevel: 'warning' },
            'ae-missing-release-tag': { logLevel: 'none' },
            'ae-undocumented': { logLevel: 'none' },
            'ae-unresolved-link': { logLevel: 'none' },
            'ae-forgotten-export': {
              logLevel: 'none',
              addToApiReportFile: false,
            },
          },
          tsdocMessageReporting: { default: { logLevel: 'none' } },
        },
      },
      packageJsonFullPath: join(packageRoot, 'package.json'),
    });
    const result = Extractor.invoke(config, {
      localBuild: update,
      messageCallback: message => {
        message.handled = true;
        if (message.messageId.startsWith('console-')) return;
        if (message.logLevel === 'error' || message.logLevel === 'warning') {
          console.error(`${name}: ${message.formatMessageWithoutLocation()}`);
          failed = true;
        }
      },
    });
    const undocumented = undocumentedDeclarations(
      readFileSync(join(tempFolder, `${name}.api.md`), 'utf8'),
    );
    if (undocumented.length > 0) {
      console.error(
        `${name}: ${undocumented.length} declaration(s) of the entry have no ` +
          `doc comment: ${undocumented.join(', ')}. Add a /** … */ comment ` +
          'above each declaration in src/ that says what it is and when to ' +
          'use it, then rebuild.',
      );
      failed = true;
    }
    if (result.apiReportChanged && !update) {
      console.error(
        `${name}: the declarations differ from test/api/${name}.api.md. ` +
          `The new report is ${join(tempFolder, `${name}.api.md`)}; ` +
          'if the change is intended, run `pnpm test:api -u` and commit it.',
      );
      failed = true;
    } else if (!result.succeeded) failed = true;
  }

  const coverage = curatedCoverage(REFERENCE);
  if (update) mkdirSync(REFERENCE, { recursive: true });
  for (const [report, { entry, page }] of Object.entries(PAGES)) {
    const model = join(tempFolder, `${report}.api.json`);
    if (!existsSync(model)) continue;
    const rendered = renderIndex({
      packageDir: 'wow-ai-tools',
      entry,
      report,
      items: itemsOf(JSON.parse(readFileSync(model, 'utf8'))),
      coverage,
    });
    const committed = join(REFERENCE, page);
    if (update) writeFileSync(committed, rendered);
    else if (
      !existsSync(committed) ||
      readFileSync(committed, 'utf8') !== rendered
    ) {
      writeFileSync(join(tempFolder, page), rendered);
      console.error(
        `${report}: the symbol index ${committed} differs from the build. ` +
          `The new page is ${join(tempFolder, page)}; ` +
          'if the change is intended, run `pnpm test:api -u` and commit it.',
      );
      failed = true;
    }
  }
} finally {
  if (!failed) rmSync(tempFolder, { recursive: true, force: true });
}

if (failed) process.exit(1);
console.log(
  `${Object.keys(ENTRIES).length} API report(s) and symbol index page(s) ${update ? 'written' : 'match the build'}.`,
);
