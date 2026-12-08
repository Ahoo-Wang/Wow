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

// Run after building: pnpm --filter @ahoo-wang/wow-generator test:package
//
// Holds the built package to the public surface its source promises:
//
// 1. Every file `exports` and `bin` name exists and is not empty, and `dist`
//    ships no CommonJS build (`.cjs` or `.d.cts`).
// 2. The entry resolves, under both `import` and `require` (via Node's
//    `require(esm)`), to the same ES module file it declares.
// 3. The entry exports at run time, under both `import` and `require`,
//    exactly the values `test/surface/root.txt` names — and the same object
//    references (one copy of the package). The list is written from the
//    source by `test/publicSurface.test.ts`; this holds the bundle to it, so
//    a build that drops or adds a binding fails here.
// 4. The declarations reachable from the entry's import neither ts-morph nor
//    `@ahoo-wang/fetcher-openapi`: the public types stay free of both.
// 5. No declaration map ships: the package holds no `src`, so a map would send
//    "go to definition" to files that are not there.
// 6. The built JavaScript loads no `@ahoo-wang/*` package: the generator only
//    names them in the code it writes, so its process never loads fetcher or
//    wow-client (they are peers for the generated code, not for the CLI).
// 7. No file under dist holds `devDependencies`, `catalog:` or `workspace:`:
//    the CLI takes only its version from package.json, injected at build time,
//    so the workspace's own metadata never ships.
// 8. The CLI of the packed tarball, unpacked in a temporary directory, prints
//    package.json's version for `--version`.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import {
  mkdtempSync,
  readdirSync,
  readFileSync,
  rmSync,
  statSync,
  symlinkSync,
} from 'node:fs';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const packageRoot = new URL('../', import.meta.url);
const manifest = JSON.parse(
  readFileSync(new URL('package.json', packageRoot), 'utf8'),
);
const name = manifest.name;
const require = createRequire(new URL('package.json', packageRoot));
const root = manifest.exports['.'];

for (const path of [
  root.types,
  root.import,
  root.default,
  ...new Set(Object.values(manifest.bin)),
])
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
const cjs = require.resolve(name);
assert.equal(
  cjs,
  fileURLToPath(new URL(root.default, packageRoot)),
  `${name} does not resolve under require to its declared ES module target`,
);

const values = readFileSync(
  new URL('test/surface/root.txt', packageRoot),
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
  `${name} (ES module) does not export the values test/surface/root.txt names`,
);
assert.deepEqual(
  Object.keys(cjsMod).sort(),
  values,
  `${name} (CommonJS require) does not export the values test/surface/root.txt names`,
);
for (const key of values)
  assert.ok(
    Object.is(esmMod[key], cjsMod[key]),
    `${name}.${key} resolved to two copies across import and require`,
  );

const allDist = readdirSync(new URL('dist/', packageRoot), {
  recursive: true,
}).map(String);
assert.deepEqual(
  allDist.filter(file => /\.(?:cjs|d\.cts)$/.test(file)),
  [],
  'dist holds CommonJS artifacts; package is ESM-only',
);

const declarationMaps = allDist.filter(file => /\.d\.c?ts\.map$/.test(file));
assert.deepEqual(declarationMaps, [], 'dist holds declaration maps');

// The public declarations are those reachable from the entry's: they must not
// import ts-morph or the internal OpenAPI model, whose versions the package
// would otherwise have to follow in its own public surface, and every relative
// specifier must end in `.js` for node16/nodenext resolution.
const internalModules = new Set(['ts-morph', '@ahoo-wang/fetcher-openapi']);
const reachable = new Set();
const pending = [new URL(root.types, packageRoot)];
while (pending.length > 0) {
  const url = pending.pop();
  if (reachable.has(url.href)) continue;
  reachable.add(url.href);
  const text = readFileSync(url, 'utf8');
  for (const [, specifier] of text.matchAll(
    /(?:from|import)\s*\(?\s*['"]([^'"]+)['"]/g,
  )) {
    assert.ok(
      !internalModules.has(specifier),
      `${url.pathname} is reachable from the entry's declarations and imports ${specifier}`,
    );
    if (specifier.startsWith('.')) {
      assert.ok(
        specifier.endsWith('.js'),
        `${url.pathname} has relative specifier ${specifier} without .js extension`,
      );
      pending.push(new URL(specifier.replace(/\.js$/, '.d.ts'), url));
    }
  }
}

const runtimeFiles = allDist.filter(file => /\.c?js$/.test(file));
for (const file of runtimeFiles) {
  const text = readFileSync(new URL(`dist/${file}`, packageRoot), 'utf8');
  const loaded = [
    ...text.matchAll(
      /(?:\bfrom\s*|\bimport\s*\(\s*|\brequire\s*\(\s*)['"](@ahoo-wang\/[^'"]+)['"]/g,
    ),
  ].map(([, specifier]) => specifier);
  assert.deepEqual(loaded, [], `dist/${file} loads @ahoo-wang packages`);
}

const distFiles = readdirSync(new URL('dist/', packageRoot), {
  recursive: true,
}).filter(file => statSync(new URL(`dist/${file}`, packageRoot)).isFile());
for (const file of distFiles) {
  const text = readFileSync(new URL(`dist/${file}`, packageRoot), 'utf8');
  for (const leak of ['devDependencies', 'catalog:', 'workspace:'])
    assert.ok(
      !text.includes(leak),
      `dist/${file} holds "${leak}": package.json metadata leaked into the build`,
    );
}

// The packed tarball, unpacked where no workspace surrounds it. Its runtime
// dependencies come from this package's node_modules through a symlink, so
// the check needs no registry.
const scratch = mkdtempSync(join(tmpdir(), 'wow-generator-pack-'));
try {
  const packageDir = fileURLToPath(packageRoot);
  execFileSync('pnpm', ['pack', '--pack-destination', scratch], {
    cwd: packageDir,
    stdio: 'ignore',
  });
  const [tarball] = readdirSync(scratch).filter(file => file.endsWith('.tgz'));
  assert.ok(tarball, 'pnpm pack wrote no tarball');
  execFileSync('tar', ['-xzf', tarball], { cwd: scratch });
  const unpacked = join(scratch, 'package');
  symlinkSync(join(packageDir, 'node_modules'), join(unpacked, 'node_modules'));
  const printed = execFileSync(
    process.execPath,
    [join(unpacked, manifest.bin['wow-generator']), '--version'],
    { cwd: scratch, encoding: 'utf8' },
  ).trim();
  assert.equal(
    printed,
    manifest.version,
    'the packed CLI does not print the version package.json names',
  );
} finally {
  rmSync(scratch, { recursive: true, force: true });
}

console.log(
  `${name} resolves to one ES module under import and require, exports at run time exactly the ${values.length} values test/surface/root.txt names, its ${reachable.size} public declaration files import neither ts-morph nor the OpenAPI model, its ${runtimeFiles.length} JavaScript files load no @ahoo-wang package, its ${distFiles.length} dist files hold no package.json metadata, the packed CLI prints ${manifest.version} for --version, and it ships no CommonJS artifact or declaration map.`,
);
