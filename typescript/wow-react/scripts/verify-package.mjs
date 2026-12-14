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

// Run after building: pnpm --filter @ahoo-wang/wow-react test:package
//
// Holds the built package to the public surface its source promises:
//
// 1. Every file `exports` names exists and is not empty, and the entry
//    resolves under `import` to the file it declares.
// 2. The entry exports at run time exactly the values `test/surface/root.txt`
//    names. The list is written from the source by
//    `test/publicSurface.test.ts`; this holds the bundle to it, so a build that
//    drops or adds a binding fails here.
// 3. The bundle imports React's compiler runtime from `react/compiler-runtime`
//    (React 19), not the `react-compiler-runtime` polyfill, which is no
//    dependency of this package.
// 4. No declaration map ships: the package holds no `src`, so a map would send
//    "go to definition" to files that are not there.
// 5. Neither the bundle nor a declaration mentions `@ahoo-wang/fetcher-react`:
//    the types and the state machine are the package's own, so a change in
//    fetcher-react cannot change them.
// 6. The entry's gzipped size stays under its regression ceiling.
// 7. No built JavaScript module has a statement/break/continue label whose
//    name collides with a top-level import binding (Vite 7 ssrTransform /
//    Vitest inline, #9475).
import assert from 'node:assert/strict';
import { readdirSync, readFileSync, statSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';
import {
  distLabelImportCollisions,
  formatLabelImportCollisions,
} from '../../../.github/scripts/label-import-collisions.mjs';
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
const root = manifest.exports['.'];

for (const path of [root.types, root.import, root.default])
  assert.ok(
    statSync(new URL(path, packageRoot)).size > 0,
    `${path} is missing or empty; run the build first`,
  );

const esm = import.meta.resolve(name);
assert.equal(
  esm,
  new URL(root.import, packageRoot).href,
  `${name} does not resolve to its declared import target`,
);

const values = readFileSync(
  new URL('test/surface/root.txt', packageRoot),
  'utf8',
)
  .split('\n')
  .filter(line => line.startsWith('value '))
  .map(line => line.slice('value '.length).trim())
  .sort();
assert.deepEqual(
  Object.keys(await import(esm)).sort(),
  values,
  `${name} does not export the values test/surface/root.txt names`,
);

const bundle = readFileSync(new URL(root.import, packageRoot), 'utf8');
assert.match(
  bundle,
  /from\s*["']react\/compiler-runtime["']/,
  'the bundle is not compiled by the React Compiler against react/compiler-runtime',
);
assert.doesNotMatch(
  bundle,
  /["']react-compiler-runtime["']/,
  'the bundle imports the react-compiler-runtime polyfill',
);
assert.doesNotMatch(
  bundle,
  /@ahoo-wang\/fetcher-react/,
  'the bundle imports @ahoo-wang/fetcher-react',
);

const declarationMaps = readdirSync(new URL('dist/', packageRoot), {
  recursive: true,
}).filter(file => /\.d\.ts\.map$/.test(String(file)));
assert.deepEqual(declarationMaps, [], 'dist holds declaration maps');

const declarations = readdirSync(new URL('dist/', packageRoot), {
  recursive: true,
}).filter(file => /\.d\.ts$/.test(String(file)));
assert.ok(declarations.length > 0, 'dist holds no declarations');
assert.deepEqual(
  declarations.filter(file =>
    readFileSync(new URL(`dist/${file}`, packageRoot), 'utf8').includes(
      '@ahoo-wang/fetcher-react',
    ),
  ),
  [],
  'declarations import @ahoo-wang/fetcher-react',
);

// 6. The entry does not grow by accident: what importing it loads — its
//    module and every module of this package it imports statically —
//    gzipped, under a regression ceiling in `scripts/size-budget.json` (not
//    a size target; see `.github/scripts/size-budget.mjs`).
const sizes = checkSizes({
  packageName: name,
  budgetFile: fileURLToPath(new URL('scripts/size-budget.json', packageRoot)),
  measured: {
    '.': gzippedSize(
      staticClosure(
        fileURLToPath(new URL(manifest.exports['.'].import, packageRoot)),
      ),
    ),
  },
});

// 7. No statement/break/continue label collides with a top-level import
//    binding (#9475).
const labelCheck = distLabelImportCollisions(
  fileURLToPath(new URL('dist/', packageRoot)),
  ts,
);
assert.ok(
  labelCheck.scannedFiles > 0,
  'expected built JavaScript modules under dist/ to check for label-import collisions',
);
assert.deepEqual(
  formatLabelImportCollisions(labelCheck.collisions),
  [],
  'built JavaScript has statement/break/continue labels colliding with top-level import bindings (#9475)',
);

console.log(
  `${name} resolves to its declared entry, exports at run time exactly the ${values.length} values test/surface/root.txt names, runs on react/compiler-runtime, ships no declaration map, neither runs on nor declares its types with fetcher-react, and weighs, gzipped against its ceiling, ${sizes}.`,
);
