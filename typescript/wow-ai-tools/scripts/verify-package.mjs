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

// Run after building: pnpm --filter @ahoo-wang/wow-ai-tools test:package
import assert from 'node:assert/strict';
import { readdirSync, readFileSync, statSync } from 'node:fs';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';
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
  './client': 'test/surface/client.txt',
  './registry': 'test/surface/registry.txt',
  './view': 'test/surface/view.txt',
};

const entries = Object.entries(manifest.exports).filter(
  ([subpath]) => subpath !== './package.json',
);
assert.deepEqual(
  entries.map(([subpath]) => subpath).sort(),
  Object.keys(SURFACE_LISTS).sort(),
  'Every entry in package.json exports needs a surface list, and every list an entry',
);

const loadedEsm = new Map();
let checked = 0;
for (const [subpath, conditions] of entries) {
  const specifier = subpath === '.' ? name : `${name}${subpath.slice(1)}`;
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
  loadedEsm.set(subpath, esmMod);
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

// Cross-entry singleton identity (Object.is) for shared core and registry bindings.
const rootMod = loadedEsm.get('.');
const clientMod = loadedEsm.get('./client');
const registryMod = loadedEsm.get('./registry');
const viewMod = loadedEsm.get('./view');

for (const sharedCore of [
  'asksForApproval',
  'formatWowToolError',
  'inspectWowToolResult',
  'resolveToolRisk',
  'runWowToolWithApproval',
  'toToolJsonValue',
]) {
  assert.ok(
    Object.is(rootMod[sharedCore], clientMod[sharedCore]),
    `./client.${sharedCore} is not the same runtime instance as root.${sharedCore}`,
  );
}
for (const sharedSecurity of [
  'computeStableFingerprint',
  'isSensitiveFieldName',
  'redactSensitiveValues',
]) {
  assert.ok(
    Object.is(rootMod[sharedSecurity], registryMod[sharedSecurity]),
    `./registry.${sharedSecurity} is not the same runtime instance as root.${sharedSecurity}`,
  );
  assert.ok(
    Object.is(rootMod[sharedSecurity], viewMod[sharedSecurity]),
    `./view.${sharedSecurity} is not the same runtime instance as root.${sharedSecurity}`,
  );
}
assert.ok(
  Object.is(registryMod.createViewToolRegistry, viewMod.createViewToolRegistry),
  './view.createViewToolRegistry is not the same runtime instance as ./registry.createViewToolRegistry',
);

// No CommonJS artifacts or declaration maps ship.
const distFiles = readdirSync(new URL('dist', packageRoot), {
  recursive: true,
}).map(file => String(file).replaceAll('\\', '/'));
assert.deepEqual(
  distFiles.filter(file => /\.(?:cjs|d\.cts)$/.test(file)),
  [],
  'dist holds CommonJS artifacts',
);
assert.deepEqual(
  distFiles.filter(file => /\.d\.c?ts\.map$/.test(file)),
  [],
  'dist holds declaration maps',
);

// Entry isolation: collect external packages reached by each entry's static closure.
function externalPackagesOf(subpath) {
  const files = staticClosure(
    fileURLToPath(new URL(manifest.exports[subpath].import, packageRoot)),
  );
  const pkgs = new Set();
  for (const file of files) {
    const code = readFileSync(file, 'utf8');
    for (const { fileName: spec } of ts.preProcessFile(code, true, true)
      .importedFiles) {
      if (spec.startsWith('.') || spec.startsWith('/')) continue;
      pkgs.add(spec);
    }
  }
  return [...pkgs].sort();
}

assert.deepEqual(
  externalPackagesOf('.'),
  [],
  'Root entry must stay zero-dependency (no external runtime imports)',
);
assert.deepEqual(
  externalPackagesOf('./client').filter(
    spec => !spec.startsWith('@ahoo-wang/wow-client'),
  ),
  [],
  './client must import only @ahoo-wang/wow-client externally',
);
assert.deepEqual(
  externalPackagesOf('./registry').filter(
    spec =>
      spec !== 'react' &&
      spec !== '@ahoo-wang/wow-view-engine/react/surface-host',
  ),
  [],
  './registry must import only react and @ahoo-wang/wow-view-engine/react/surface-host externally: any other view-engine entry loads the engine into the host shell (#11538)',
);
assert.deepEqual(
  externalPackagesOf('./view').filter(
    spec =>
      spec === 'react' || spec.startsWith('@ahoo-wang/wow-view-engine/ui'),
  ),
  [],
  './view must stay free of React and @ahoo-wang/wow-view-engine/ui',
);

// Size budgets.
const sizes = checkSizes({
  packageName: name,
  budgetFile: fileURLToPath(new URL('scripts/size-budget.json', packageRoot)),
  measured: Object.fromEntries(
    ['.', './client', './registry', './view'].map(subpath => [
      subpath,
      gzippedSize(
        staticClosure(
          fileURLToPath(new URL(manifest.exports[subpath].import, packageRoot)),
        ),
      ),
    ]),
  ),
});

console.log(
  `${entries.length} ES-only entries resolve to one module under import and require, export ${checked} values matching their surface lists, preserve cross-entry Object.is identity and peer isolation, and weigh ${sizes}.`,
);
