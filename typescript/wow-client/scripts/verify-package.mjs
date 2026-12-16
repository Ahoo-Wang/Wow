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

// Run after building: pnpm --filter @ahoo-wang/wow-client test:package
//
// Holds the built package to the public surface its source promises:
//
// 1. Every file `exports` names exists and is not empty, and `dist` ships no
//    CommonJS build (`.cjs` or `.d.cts`).
// 2. Every entry resolves, under both `import` and `require` (via Node's
//    `require(esm)`), to the same ES module file it declares.
// 3. Every entry exports at run time, under both `import` and `require`,
//    exactly the values its list under `test/surface/` names — and the same
//    object references (one copy of the package). The lists are written from
//    the source by `test/publicSurface.test.ts`; this holds the bundle to
//    them, so a build that drops or adds a binding fails here.
//
// It also checks the DSL entry, the declaration maps, tree-shaking and each
// ES entry's gzipped size (sections 4 to 7 below).
import assert from 'node:assert/strict';
import {
  mkdtempSync,
  readdirSync,
  readFileSync,
  rmSync,
  statSync,
  writeFileSync,
} from 'node:fs';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  checkSizes,
  gzippedSize,
  staticClosure,
} from '../../../.github/scripts/size-budget.mjs';

const packageRoot = new URL('../', import.meta.url);
const manifest = JSON.parse(
  readFileSync(new URL('package.json', packageRoot), 'utf8'),
);
const name = manifest.name;
const require = createRequire(new URL('package.json', packageRoot));

const SURFACE_LISTS = {
  '.': 'test/surface/root.txt',
  './dsl': 'test/surface/dsl.txt',
  './errors': 'test/surface/errors.txt',
  './testing': 'test/surface/testing.txt',
  './routes': 'test/surface/routes.txt',
  './tools': 'test/surface/tools.txt',
};

/** The code entries: every `exports` key but `./package.json`. */
const entries = Object.entries(manifest.exports).filter(
  ([subpath]) => subpath !== './package.json',
);
assert.deepEqual(
  entries.map(([subpath]) => subpath).sort(),
  Object.keys(SURFACE_LISTS).sort(),
  'Every entry in package.json exports needs a surface list, and every list an entry',
);

let checked = 0;
for (const [subpath, conditions] of entries) {
  const specifier = name + subpath.slice(1);
  for (const path of [conditions.types, conditions.import, conditions.default])
    assert.ok(
      statSync(new URL(path, packageRoot)).size > 0,
      `${path} is missing or empty; run the build first`,
    );

  const esm = import.meta.resolve(specifier);
  assert.equal(
    esm,
    new URL(conditions.import, packageRoot).href,
    `${specifier} does not resolve to its declared import target`,
  );
  const cjs = require.resolve(specifier);
  assert.equal(
    cjs,
    fileURLToPath(new URL(conditions.default, packageRoot)),
    `${specifier} does not resolve under require to its declared ES module target`,
  );

  const values = readFileSync(
    new URL(SURFACE_LISTS[subpath], packageRoot),
    'utf8',
  )
    .split('\n')
    .filter(line => line.startsWith('value '))
    .map(line => line.slice('value '.length).trim())
    .sort();
  const esmMod = await import(esm);
  const cjsMod = require(cjs);
  assert.deepEqual(
    Object.keys(esmMod).sort(),
    values,
    `${specifier} (ES module) does not export the values ${SURFACE_LISTS[subpath]} names`,
  );
  assert.deepEqual(
    Object.keys(cjsMod).sort(),
    values,
    `${specifier} (CommonJS require) does not export the values ${SURFACE_LISTS[subpath]} names`,
  );
  for (const key of values)
    assert.ok(
      Object.is(esmMod[key], cjsMod[key]),
      `${specifier}.${key} resolved to two copies across import and require`,
    );
  checked += values.length;
}

const distFiles = readdirSync(new URL('dist/', packageRoot), {
  recursive: true,
}).map(String);
assert.deepEqual(
  distFiles.filter(file => /\.(?:cjs|d\.cts)$/.test(file)),
  [],
  'dist holds CommonJS artifacts; package is ESM-only',
);

// 4. The DSL and errors entries load no HTTP code: none of their modules,
//    followed through the chunks they import, imports a fetcher package or
//    reflect-metadata (and /errors reaches no client module).
const HTTP_PACKAGES =
  /from\s*["'](@ahoo-wang\/fetcher[^"']*|reflect-metadata)["']|require\(["'](@ahoo-wang\/fetcher[^"']*|reflect-metadata)["']\)/;
const CLIENT_MODULES =
  /\/(?:commands|datasets|http|manifest|queries|routes|state|streams)\.js$/;
for (const path of [
  manifest.exports['./dsl'].import,
  manifest.exports['./errors'].import,
]) {
  const seen = new Set();
  const pending = [new URL(path, packageRoot)];
  while (pending.length > 0) {
    const url = pending.pop();
    if (seen.has(url.href)) continue;
    seen.add(url.href);
    const code = readFileSync(url, 'utf8');
    const http = HTTP_PACKAGES.exec(code);
    assert.equal(
      http,
      null,
      `${path} reaches ${http?.[1] ?? http?.[2]} through ${url.pathname}`,
    );
    if (path === manifest.exports['./errors'].import) {
      assert.equal(
        CLIENT_MODULES.test(url.pathname),
        false,
        `${path} reaches client module ${url.pathname}`,
      );
    }
    for (const [, relative] of code.matchAll(
      /(?:from\s*|require\()["'](\.\.?\/[^"']+)["']/g,
    ))
      pending.push(new URL(relative, url));
  }
}

// 4b. The testing and tools entries load no test runner (and tools loads no
//     React), so any runner, Node host, MCP server, or browser imports them.
const RUNNERS =
  /from\s*["'](vitest|@vitest\/[^"']*|jest|@jest\/[^"']*|mocha)["']|require\(["'](vitest|@vitest\/[^"']*|jest|@jest\/[^"']*|mocha)["']\)/;
const REACT_PACKAGES =
  /from\s*["'](react(?:\/[^"']*)?)["']|require\(["'](react(?:\/[^"']*)?)["']\)/;
for (const path of [
  manifest.exports['./testing'].import,
  manifest.exports['./tools'].import,
]) {
  const seen = new Set();
  const pending = [new URL(path, packageRoot)];
  while (pending.length > 0) {
    const url = pending.pop();
    if (seen.has(url.href)) continue;
    seen.add(url.href);
    const code = readFileSync(url, 'utf8');
    const runner = RUNNERS.exec(code);
    assert.equal(
      runner,
      null,
      `${path} reaches ${runner?.[1] ?? runner?.[2]} through ${url.pathname}`,
    );
    if (path === manifest.exports['./tools'].import) {
      const react = REACT_PACKAGES.exec(code);
      assert.equal(
        react,
        null,
        `${path} reaches ${react?.[1] ?? react?.[2]} through ${url.pathname}`,
      );
    }
    for (const [, relative] of code.matchAll(
      /(?:from\s*|require\()["'](\.\.?\/[^"']+)["']/g,
    ))
      pending.push(new URL(relative, url));
  }
}

// 5. No declaration map ships: the package holds no `src`, so a map would
//    send "go to definition" to files that are not there.
const declarationMaps = distFiles.filter(file => /\.d\.c?ts\.map$/.test(file));
assert.deepEqual(declarationMaps, [], 'dist holds declaration maps');

// 6. The root entry tree-shakes: an application that imports only the
//    problem model and the wait hops carries no client and no fetcher
//    package. The build keeps one module per source file
//    (`preserveModules`), and `sideEffects: false` lets a bundler drop every
//    module the import does not reach. Vite's own bundler bundles each probe
//    for real, the way an application's build would; the fetcher packages
//    stay external, so a module that survived would show as an import of one.
const shaken = await shake(['readProblem', 'Hop']);
assert.deepEqual(
  shaken.packages,
  [],
  `importing readProblem and Hop still loads ${shaken.packages.join(', ')}`,
);
for (const kept of ['readProblem', 'Hop'])
  assert.match(shaken.code, new RegExp(kept), `the probe lost ${kept}`);
// The control: a probe that does use a client must keep the fetcher, or the
// assertion above would pass whatever the build did.
const control = await shake(['CommandClient']);
assert.ok(
  control.packages.includes('@ahoo-wang/fetcher'),
  'a probe importing CommandClient does not load the fetcher; the tree-shaking check proves nothing',
);

// 7. No entry grows by accident: what importing each one loads — its module
//    and every module of this package it imports statically — gzipped,
//    under a regression ceiling in `scripts/size-budget.json` (not a size
//    target; see `.github/scripts/size-budget.mjs`).
const sizes = checkSizes({
  packageName: name,
  budgetFile: fileURLToPath(new URL('scripts/size-budget.json', packageRoot)),
  measured: Object.fromEntries(
    ['.', './dsl', './errors', './testing', './routes', './tools'].map(
      subpath => [
        subpath,
        gzippedSize(
          staticClosure(
            fileURLToPath(
              new URL(manifest.exports[subpath].import, packageRoot),
            ),
          ),
        ),
      ],
    ),
  ),
});

console.log(
  `${entries.length} ES-only entries resolve to one module under import and require and export at run time exactly the ${checked} values their surface lists name, the DSL and errors entries load no HTTP code, the testing entry no test runner, importing only readProblem and Hop loads no fetcher package, no CommonJS artifact or declaration map ships, and the ES entries weigh, gzipped against their ceilings, ${sizes}.`,
);

/**
 * Bundles a module that imports `names` from the built ES module root entry
 * and re-exports them, and answers the fetcher packages the bundle still
 * imports and its code.
 */
async function shake(names) {
  const { build } = await import('vite');
  const dir = mkdtempSync(join(tmpdir(), 'wow-client-shake-'));
  try {
    const entry = join(dir, 'probe.js');
    const root = fileURLToPath(
      new URL(manifest.exports['.'].import, packageRoot),
    );
    writeFileSync(
      entry,
      `export { ${names.join(', ')} } from ${JSON.stringify(root)};\n`,
    );
    const [output] = await build({
      configFile: false,
      logLevel: 'silent',
      root: dir,
      build: {
        write: false,
        minify: false,
        lib: { entry, formats: ['es'], fileName: 'probe' },
        rollupOptions: { external: id => /^@ahoo-wang\/fetcher/.test(id) },
      },
    });
    const chunks = output.output.filter(file => file.type === 'chunk');
    const code = chunks.map(chunk => chunk.code).join('\n');
    const packages = [
      ...new Set(chunks.flatMap(chunk => chunk.imports)),
    ].filter(id => /^@ahoo-wang\/fetcher|^reflect-metadata/.test(id));
    return { packages: packages.sort(), code };
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}
