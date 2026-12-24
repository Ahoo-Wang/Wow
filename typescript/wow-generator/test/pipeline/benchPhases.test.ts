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

import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { describe, expect, it } from 'vitest';
import { CodeGenerator, type Logger } from '../../src/index';

interface BenchExports {
  readonly PHASES: readonly (readonly [string, RegExp])[];
  readonly assertAllPhasesSeen: (
    marks: readonly (readonly [string, number])[],
    phases?: readonly (readonly [string, RegExp])[],
  ) => void;
}

const PACKAGE_ROOT = resolve(__dirname, '../..');
const ORDERING_MANIFEST = resolve(
  PACKAGE_ROOT,
  'test/manifests/eshop-ordering.json',
);

async function loadBench(): Promise<BenchExports> {
  return (await import(
    pathToFileURL(resolve(PACKAGE_ROOT, 'scripts/bench.mjs')).href
  )) as BenchExports;
}

describe('benchmark phase markers (#10513)', () => {
  it('observes every expected phase when generating from the committed Manifest', async () => {
    const { PHASES, assertAllPhasesSeen } = await loadBench();
    const out = mkdtempSync(join(tmpdir(), 'wow-gen-bench-phases-'));
    const marks: [string, number][] = [];
    const record = (message: string) => {
      const phase = PHASES.find(([, start]) => start.test(message));
      if (phase && !marks.some(([name]) => name === phase[0])) {
        marks.push([phase[0], marks.length]);
      }
    };
    const logger: Logger = {
      debug: record,
      info: record,
      warn: record,
      error: record,
    };
    try {
      await new CodeGenerator({
        inputPath: ORDERING_MANIFEST,
        outputDir: out,
        logger,
      }).generate();
      expect(() => assertAllPhasesSeen(marks)).not.toThrow();
      expect(marks.map(([name]) => name)).toEqual(PHASES.map(([name]) => name));
    } finally {
      rmSync(out, { recursive: true, force: true });
    }
  });

  it('fails loudly when an expected phase is never announced', async () => {
    const { PHASES, assertAllPhasesSeen } = await loadBench();
    const partial = PHASES.slice(0, -2).map(
      ([name], index) => [name, index] as const,
    );
    expect(() => assertAllPhasesSeen(partial)).toThrow(
      /Benchmark missed expected phase\(s\): format, imports, verify, save/,
    );
  });
});
