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

// What the self-hosted CI's machines install: the runner image (golden-image/build-image.sh) and the benchmark
// nodes (bench-cluster/main.tf) run no downloaded script and take no download they do not check.

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';

const IMAGE = '.github/gcp-ci/golden-image/build-image.sh';
const BENCH = '.github/gcp-ci/bench-cluster/main.tf';

const read = file => readFileSync(join(ROOT, file), 'utf8');

/** The lines of [text] that pipe a download into a shell or an archive tool, or read a moving `latest` build. */
const unchecked = text =>
  text
    .split('\n')
    .filter(
      line =>
        /\|\s*(?:sudo\s+)?(?:bash|sh|tar)\b/.test(line) ||
        /api\.adoptium\.net\/v3\/binary\/latest/.test(line),
    );

/** Each `curl -o <file>` download of [text] and whether a `sha256sum --check` of that file follows it. */
const downloads = text => {
  const lines = text.split('\n');
  return lines.flatMap((line, index) => {
    const saved = /curl\s+-fsSLo\s+"?([^"\s]+)"?/.exec(line);
    if (!saved) return [];
    const rest = lines.slice(index, index + 6).join('\n');
    const checked =
      /sha256sum --check --strict/.test(rest) ||
      /gpg --show-keys --with-colons/.test(rest);
    return [{ file: saved[1], checked }];
  });
};

test('the runner image and the benchmark nodes pipe no download into a shell or an archive tool', () => {
  for (const file of [IMAGE, BENCH]) {
    assert.deepEqual(unchecked(read(file)), [], file);
  }
});

test('every file the runner image and the benchmark nodes download is checked before it is used', () => {
  for (const file of [IMAGE, BENCH]) {
    const found = downloads(read(file));
    assert.ok(found.length > 0, `${file} downloads nothing the rule reads`);
    assert.deepEqual(
      found
        .filter(download => !download.checked)
        .map(download => download.file),
      [],
      file,
    );
  }
  // NodeSource's key is taken only with its pinned fingerprint, and apt reads the repository with it alone.
  const image = read(IMAGE);
  assert.match(image, /^NODESOURCE_KEY_FINGERPRINT="[0-9A-F]{40}"$/m);
  assert.match(
    image,
    /if \[ "\$fingerprint" != "\$\{NODESOURCE_KEY_FINGERPRINT\}" \]; then/,
  );
  assert.match(
    image,
    /deb \[signed-by=\/usr\/share\/keyrings\/nodesource\.gpg\] https:\/\/deb\.nodesource\.com\/node_24\.x/,
  );
});

test("the benchmark nodes run the runner image's JDK 25", () => {
  const image = read(IMAGE);
  const bench = read(BENCH);
  const pinned = name =>
    new RegExp(`^${name}="([^"]+)"$`, 'm').exec(image)?.[1];
  const local = name =>
    new RegExp(`^\\s*${name}\\s*=\\s*"([^"]+)"$`, 'm').exec(bench)?.[1];
  assert.ok(pinned('TEMURIN25_VERSION'));
  assert.equal(local('temurin25_version'), pinned('TEMURIN25_VERSION'));
  assert.equal(local('temurin25_sha256'), pinned('TEMURIN25_SHA256'));
});

test('the rules catch a piped script, a moving build and a download left unchecked', () => {
  assert.equal(
    unchecked('curl -fsSL https://example.test/setup | bash -').length,
    1,
  );
  assert.equal(
    unchecked('curl -fsSL "https://api.adoptium.net/v3/binary/latest/25/ga"')
      .length,
    1,
  );
  assert.deepEqual(
    downloads(
      'curl -fsSLo /tmp/a.tgz https://example.test/a.tgz\ntar -xzf /tmp/a.tgz',
    ),
    [{ file: '/tmp/a.tgz', checked: false }],
  );
});
