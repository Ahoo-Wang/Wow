/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 */

// Shared API Extractor runner for the published TypeScript packages. Each
// package's `scripts/api-report.mjs` supplies its entries, optional symbol
// index pages, TypeScript target, and its own `@microsoft/api-extractor`
// bindings (so this script imports only Node built-ins and its neighbours).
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
import {
  curatedCoverage,
  itemsOf,
  referenceFolder,
  renderIndex,
} from './symbol-index.mjs';

/**
 * The top-level declarations a report marks `(undocumented)`. API Extractor
 * writes the marker on the comment line above each declaration it finds no
 * doc comment for; members are indented, so a declaration at column 0 is a
 * top-level one. An overload is a declaration of its own.
 *
 * Reading the `.api.md` output catches unexported types referenced in public
 * signatures (`includeForgottenExports: true`), which `.api.json` omits by
 * default.
 */
export function undocumentedDeclarations(report) {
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

/** Reads every public symbol name declared across a package's `test/surface/*.txt` snapshots. */
function publicSurfaceNames(packageRoot, entries) {
  return new Set(
    Object.values(entries).flatMap(name =>
      readFileSync(join(packageRoot, `test/surface/${name}.txt`), 'utf8')
        .split('\n')
        .filter(line => line !== '' && !line.startsWith('#'))
        .map(line => line.split(/\s+/)[1]),
    ),
  );
}

/**
 * Runs API Extractor for every entry of a TypeScript package, checks top-level
 * doc comments and optional forgotten-export rules, and optionally renders its
 * VitePress symbol index pages. Exits with code 1 on any failure.
 */
export function runApiReport({
  packageDir,
  packageRoot,
  entries,
  pages,
  target = 'ES2020',
  checkUndocumented = true,
  forgottenExports,
  extractor: { Extractor, ExtractorConfig },
  update = process.argv.includes('-u'),
}) {
  const hasPages = Boolean(pages && Object.keys(pages).length > 0);
  const checkForgotten = forgottenExports !== undefined;
  const publicSymbols = checkForgotten
    ? publicSurfaceNames(packageRoot, entries)
    : null;

  mkdirSync(join(packageRoot, 'test/api'), { recursive: true });
  const tempFolder = mkdtempSync(join(tmpdir(), `${packageDir}-api-`));
  let failed = false;
  try {
    for (const [entry, name] of Object.entries(entries)) {
      const config = ExtractorConfig.prepare({
        configObject: {
          projectFolder: packageRoot,
          newlineKind: 'lf',
          mainEntryPointFilePath: join(packageRoot, entry),
          compiler: {
            overrideTsconfig: {
              compilerOptions: {
                target,
                lib: [target, 'DOM', 'DOM.Iterable'],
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
            // A type a signature names but the entry does not export is frozen
            // with it, so the report spells its shape out too.
            includeForgottenExports: true,
          },
          // Read by the symbol index below, never committed.
          docModel: hasPages
            ? {
                enabled: true,
                apiJsonFilePath: join(tempFolder, `${name}.api.json`),
              }
            : { enabled: false },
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
              // The warning stays out of the report because it names the
              // declaring file and line, and moving a file is not an API change.
              'ae-forgotten-export': {
                logLevel: checkForgotten ? 'warning' : 'none',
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
          if (checkForgotten && message.messageId === 'ae-forgotten-export') {
            // API Extractor suffixes a name two entries' symbols share
            // (`DashboardPanel_2`, the model's type beside /ui's component).
            const symbol = /symbol "([^"]+)"/
              .exec(message.text)?.[1]
              ?.replace(/_\d+$/, '');
            if (
              symbol &&
              !publicSymbols.has(symbol) &&
              !forgottenExports[name]?.includes(symbol)
            ) {
              console.error(
                `${name}: ${symbol} is named by a public signature but no entry exports it: ` +
                  'export it, or write the signature in public types.',
              );
              failed = true;
            }
            return;
          }
          if (message.logLevel === 'error' || message.logLevel === 'warning') {
            console.error(`${name}: ${message.formatMessageWithoutLocation()}`);
            failed = true;
          }
        },
      });
      if (checkUndocumented) {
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
      }
      if (result.apiReportChanged && !update) {
        console.error(
          `${name}: the declarations differ from test/api/${name}.api.md. ` +
            `The new report is ${join(tempFolder, `${name}.api.md`)}; ` +
            'if the change is intended, run `pnpm test:api -u` and commit it.',
        );
        failed = true;
      } else if (checkForgotten ? result.errorCount > 0 : !result.succeeded) {
        failed = true;
      }
    }

    if (hasPages) {
      const reference = referenceFolder(packageDir);
      if (update) mkdirSync(reference, { recursive: true });
      const coverage = curatedCoverage(reference);
      for (const [report, { entry, page }] of Object.entries(pages)) {
        const model = join(tempFolder, `${report}.api.json`);
        if (!existsSync(model)) continue;
        const rendered = renderIndex({
          packageDir,
          entry,
          report,
          items: itemsOf(JSON.parse(readFileSync(model, 'utf8'))),
          coverage,
        });
        const committed = join(reference, page);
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
    }
  } finally {
    if (!failed) rmSync(tempFolder, { recursive: true, force: true });
  }

  if (failed) process.exit(1);
  console.log(
    `${Object.keys(entries).length} API report(s)${hasPages ? ' and symbol index page(s)' : ''} ${update ? 'written' : 'match the build'}.`,
  );
}
