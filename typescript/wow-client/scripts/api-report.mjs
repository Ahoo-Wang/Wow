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
//
// Holds the declarations each entry ships to its API report under
// `test/api/`: every exported name with its full signature (parameter and
// return types, generic defaults, optional markers, enum members). The names
// alone are held by `test/surface/`; this holds the shapes 9.x freezes.
//
// Without `-u` a report that differs from the build fails, and the new report
// is written to a temporary folder for review. With `-u` the reports are
// rewritten from the build; commit the change on purpose.
//
// The same run writes each entry's doc model (API Extractor's `.api.json`)
// to that temporary folder and renders it into the documentation site's
// symbol index, one English page per entry (`.github/scripts/symbol-index.mjs`):
// a committed page that differs fails as a report does, and `-u` rewrites
// it. A TSDoc summary changed in the source is therefore accepted here too.
//
// Either way, a top-level declaration of an entry without a doc comment
// fails: every export, and every unexported type a signature names, carries
// at least a summary, which is what an editor shows on hover.
import {
  existsSync,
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
  'dist/dsl.d.ts': 'dsl',
  'dist/errors.d.ts': 'errors',
  'dist/testing.d.ts': 'testing',
  'dist/routes.d.ts': 'routes',
  'dist/tools.d.ts': 'tools',
};

/** Report name → the entry it reports and its symbol index page. */
const PAGES = {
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
  tools: {
    entry: '@ahoo-wang/wow-client/tools',
    page: 'symbols-tools.md',
  },
};

/** The site's reference folder of this package, where the index pages go. */
const REFERENCE = referenceFolder('wow-client');

/**
 * The top-level declarations a report marks `(undocumented)`. API Extractor
 * writes the marker on the comment line above each declaration it finds no
 * doc comment for; members are indented, so a declaration at column 0 is a
 * top-level one. An overload is a declaration of its own.
 */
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

const tempFolder = mkdtempSync(join(tmpdir(), 'wow-client-api-'));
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
              target: 'ES2020',
              lib: ['ES2020', 'DOM', 'DOM.Iterable'],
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
          // A type a signature names but its entry does not export (the
          // Condition request unions, AggregationGroupBase) is frozen with it,
          // so the report spells its shape out too.
          includeForgottenExports: true,
        },
        // Read by the symbol index below, never committed.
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
            // Release tags (@public, @beta) are not used: every export is public.
            'ae-missing-release-tag': { logLevel: 'none' },
            // ae-undocumented also fires for every member, and its message
            // cannot tell a member from a top-level declaration; the check
            // after invoke() reads the report's `(undocumented)` markers
            // instead and fails on the top-level ones only. {@link} targets
            // are not what this report guards.
            'ae-undocumented': { logLevel: 'none' },
            'ae-unresolved-link': { logLevel: 'none' },
            // A type that a signature names but no entry exports is not a
            // failure: `includeForgottenExports` spells its shape out, without
            // the `export` keyword. The warning itself stays out of the report,
            // because it names the declaring file and line, and moving a file
            // is not an API change.
            'ae-forgotten-export': {
              logLevel: 'none',
              addToApiReportFile: false,
            },
          },
          // The JSDoc is written for IDE hovers, not TSDoc.
          tsdocMessageReporting: { default: { logLevel: 'none' } },
        },
      },
      packageJsonFullPath: join(packageRoot, 'package.json'),
    });
    const result = Extractor.invoke(config, {
      localBuild: update,
      messageCallback: message => {
        message.handled = true;
        // console-* messages narrate the report file; apiReportChanged below
        // decides whether a difference fails.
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

  // The symbol index, from the doc models just written.
  const coverage = curatedCoverage(REFERENCE);
  for (const [report, { entry, page }] of Object.entries(PAGES)) {
    const model = join(tempFolder, `${report}.api.json`);
    if (!existsSync(model)) continue;
    const rendered = renderIndex({
      packageDir: 'wow-client',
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
