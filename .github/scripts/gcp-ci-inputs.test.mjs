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
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';

const IMAGE = '.github/gcp-ci/golden-image/build-image.sh';
const BENCH = '.github/gcp-ci/bench-cluster/main.tf';

const read = file => readFileSync(join(ROOT, file), 'utf8');

/** The lines of [text] that pipe or splice a download into an interpreter or an archive tool, or read a moving build. */
const unchecked = text =>
  text
    .split('\n')
    .filter(
      line =>
        /\|\s*(?:sudo(?:\s+-\S+)*\s+)?(?:bash|sh|zsh|python3?|perl|tar)\b/.test(
          line,
        ) ||
        /(?:<\(|\$\()\s*(?:curl|wget)\b/.test(line) ||
        /\/latest(?:\/|\b)/.test(line),
    );

/**
 * Each file [text] downloads (`curl -o`/`-O`, `wget`) and whether it is checked before its first use: a
 * `sha256sum --check` naming it, or its key imported into a throwaway keyring from which only a pinned key is taken.
 */
const downloads = text => {
  const lines = text.split('\n');
  return lines.flatMap((line, index) => {
    const saved =
      /\bcurl\b[^\n]*?\s-\w*o\s+"?([^"\s]+)"?/.exec(line) ??
      /\bwget\b[^\n]*?\s-O\s+"?([^"\s]+)"?/.exec(line);
    if (!saved)
      return /\bcurl\b[^\n]*\s-\w*O\b/.test(line)
        ? [{ file: '(remote name)', checked: false }]
        : [];
    const file = saved[1];
    const after = lines.slice(index + 1);
    const use = after.findIndex(
      next => next.includes(file) && !/sha256sum --check|--import/.test(next),
    );
    const before = use < 0 ? after : after.slice(0, use);
    const checked = before.some(
      next =>
        next.includes(file) &&
        (/sha256sum --check --strict/.test(next) ||
          /gpg --homedir "\$keys" --batch --quiet --import/.test(next)),
    );
    return [{ file, checked }];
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
  // Of NodeSource's key file, only the key with the pinned fingerprint goes into the keyring apt reads it with.
  const image = read(IMAGE);
  assert.match(image, /^NODESOURCE_KEY_FINGERPRINT="[0-9A-F]{40}"$/m);
  assert.match(
    image,
    /gpg --homedir "\$keys" --batch --export "\$\{NODESOURCE_KEY_FINGERPRINT\}" > \/usr\/share\/keyrings\/nodesource\.gpg/,
  );
  assert.match(
    image,
    /if \[ "\$primaries" != "\$\{NODESOURCE_KEY_FINGERPRINT\}" \]; then/,
  );
  assert.doesNotMatch(image, /--dearmor/);
  assert.match(
    image,
    /deb \[arch=amd64 signed-by=\/usr\/share\/keyrings\/nodesource\.gpg\] https:\/\/deb\.nodesource\.com\/node_24\.x/,
  );
});

test('each Terraform root commits a lock with the checksums of every provider it takes (#9984)', () => {
  const tracked = execFileSync('git', ['ls-files', '*.tf', '*.lock.hcl'], {
    cwd: ROOT,
    encoding: 'utf8',
  }).split('\n');
  const taken = tracked
    .filter(file => file.endsWith('.tf'))
    .flatMap(file =>
      [
        ...read(file).matchAll(
          /source\s*=\s*"([\w-]+\/[\w-]+)"\s+version\s*=\s*"([^"]+)"/g,
        ),
      ].map(([, source, constraint]) => ({
        lock: join(dirname(file), '.terraform.lock.hcl'),
        source,
        constraint,
      })),
    );
  assert.ok(taken.length >= 3, 'the scan finds the roots and their providers');
  for (const { lock, source, constraint } of taken) {
    assert.ok(tracked.includes(lock), `${lock} is not committed`);
    const block = read(lock)
      .split(/^provider /m)
      .find(part => part.startsWith(`"registry.terraform.io/${source}"`));
    assert.ok(block, `${lock} does not lock ${source}`);
    assert.ok(block.includes(`= "${constraint}"`), `${lock}: ${source}`);
    assert.match(block, /"zh:[0-9a-f]{64}"/, `${lock}: ${source}`);
  }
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

test('the rules catch a piped or spliced script, a moving build and a download left unchecked', () => {
  for (const line of [
    'curl -fsSL https://example.test/setup | bash -',
    'curl -fsSL https://example.test/setup | sudo -E bash -',
    'bash <(curl -fsSL https://example.test/setup)',
    'sh -c "$(curl -fsSL https://example.test/setup)"',
    'curl -fsSL "https://api.adoptium.net/v3/binary/latest/25/ga"',
    'curl -fsSLO https://github.com/o/r/releases/latest/download/a.tgz',
  ]) {
    assert.equal(unchecked(line).length, 1, line);
  }
  assert.deepEqual(
    downloads(
      'curl -fsSLo /tmp/a.tgz https://example.test/a.tgz\ntar -xzf /tmp/a.tgz',
    ),
    [{ file: '/tmp/a.tgz', checked: false }],
  );
  assert.deepEqual(
    downloads(
      'wget -O /tmp/a.tgz https://example.test/a.tgz\ntar -xzf /tmp/a.tgz',
    ),
    [{ file: '/tmp/a.tgz', checked: false }],
  );
  // A check after the first use, or of another file, does not count.
  assert.deepEqual(
    downloads(
      'curl -fsSL -o /tmp/a.tgz https://example.test/a.tgz\ntar -xzf /tmp/a.tgz\necho "x  /tmp/a.tgz" | sha256sum --check --strict',
    ),
    [{ file: '/tmp/a.tgz', checked: false }],
  );
  assert.deepEqual(
    downloads(
      'curl -fsSLo /tmp/a.tgz https://example.test/a.tgz\necho "x  /tmp/b.tgz" | sha256sum --check --strict\ntar -xzf /tmp/a.tgz',
    ),
    [{ file: '/tmp/a.tgz', checked: false }],
  );
  assert.deepEqual(
    downloads(
      'curl -fsSLo /tmp/a.tgz https://example.test/a.tgz\necho "x  /tmp/a.tgz" | sha256sum --check --strict\ntar -xzf /tmp/a.tgz',
    ),
    [{ file: '/tmp/a.tgz', checked: true }],
  );
});

/** renovate.json's `/regex/` file pattern as a RegExp. */
const filePattern = entry => {
  const match = /^\/(.*)\/$/.exec(entry);
  assert.ok(match, `renovate.json: ${entry} is not a /regex/ file pattern`);
  return new RegExp(match[1]);
};

test('Renovate tracks each JDK pin once, with a versioning its release tags parse under', () => {
  const renovate = JSON.parse(read('renovate.json'));
  const managers = (renovate.customManagers ?? []).map(manager => ({
    manager,
    files: (manager.managerFilePatterns ?? []).map(filePattern),
    regexes: (manager.matchStrings ?? []).map(
      source => new RegExp(source, 'g'),
    ),
  }));
  const pins = [];
  for (const file of [IMAGE, BENCH]) {
    const text = read(file);
    for (const { manager, files, regexes } of managers) {
      if (!files.some(pattern => pattern.test(file))) continue;
      for (const regex of regexes) {
        for (const match of text.matchAll(regex)) {
          if (!match.groups?.depName?.startsWith('adoptium/')) continue;
          pins.push({ file, manager, ...match.groups });
        }
      }
    }
  }
  // build-image.sh's 21 and 25, and the benchmark nodes' 25: each matched by one manager, once.
  assert.deepEqual(pins.map(pin => `${pin.file}: ${pin.depName}`).sort(), [
    `${BENCH}: adoptium/temurin25-binaries`,
    `${IMAGE}: adoptium/temurin21-binaries`,
    `${IMAGE}: adoptium/temurin25-binaries`,
  ]);
  for (const pin of pins) {
    assert.equal(pin.manager.datasourceTemplate, 'github-release-attachments');
    assert.match(pin.currentDigest, /^[a-f0-9]{64}$/);
    // Each major keeps its own release repository, so a 21 pin never moves to 25.
    const major = /temurin(\d+)-binaries$/.exec(pin.depName)[1];
    assert.ok(pin.currentValue.startsWith(`jdk-${major}.`), pin.currentValue);
    // The manager takes the annotation's versioning, which must parse the current tag: semver does not.
    assert.match(pin.manager.versioningTemplate, /\{\{\{versioning\}\}\}/);
    const versioning = /^regex:(.+)$/.exec(pin.versioning ?? '');
    assert.ok(
      versioning,
      `${pin.file}: ${pin.depName} names no regex versioning`,
    );
    const parsed = new RegExp(versioning[1]).exec(pin.currentValue);
    assert.ok(
      parsed?.groups?.major === major,
      `${pin.currentValue} does not parse`,
    );
  }
});
