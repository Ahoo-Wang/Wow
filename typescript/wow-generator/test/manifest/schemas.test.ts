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

import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { CodeGenerator, ConsoleLogger } from '../../src/index';
import { runGenerate } from '../../src/cli/runGenerate';

const ORDERING_MANIFEST = resolve(
  __dirname,
  '../manifests/eshop-ordering.json',
);

describe('emitSchemas option for Manifest generation', () => {
  it('does not emit schemas.ts by default', async () => {
    const out = mkdtempSync(join(tmpdir(), 'wow-gen-schemas-off-'));
    try {
      const result = await new CodeGenerator({
        inputPath: ORDERING_MANIFEST,
        outputDir: out,
        logger: new ConsoleLogger({ level: 'quiet' }),
      }).generate();

      expect(result.files.some(file => file.endsWith('/schemas.ts'))).toBe(
        false,
      );
    } finally {
      rmSync(out, { recursive: true, force: true });
    }
  });

  it('emits deterministic machine-readable schemas.ts with reachable $defs and aggregate schemas when enabled', async () => {
    const outA = mkdtempSync(join(tmpdir(), 'wow-gen-schemas-a-'));
    const outB = mkdtempSync(join(tmpdir(), 'wow-gen-schemas-b-'));
    try {
      const first = await new CodeGenerator({
        inputPath: ORDERING_MANIFEST,
        outputDir: outA,
        emitSchemas: true,
        logger: new ConsoleLogger({ level: 'quiet' }),
      }).generate();
      const second = await new CodeGenerator({
        inputPath: ORDERING_MANIFEST,
        outputDir: outB,
        emitSchemas: true,
        logger: new ConsoleLogger({ level: 'quiet' }),
      }).generate();

      const schemasFileA = first.files.find(file =>
        file.endsWith('/eshop-ordering/schemas.ts'),
      );
      const schemasFileB = second.files.find(file =>
        file.endsWith('/eshop-ordering/schemas.ts'),
      );
      expect(schemasFileA).toBeDefined();
      expect(schemasFileB).toBeDefined();

      const contentA = readFileSync(schemasFileA!, 'utf8');
      const contentB = readFileSync(schemasFileB!, 'utf8');
      expect(contentA).toBe(contentB);
      expect(contentA).toContain('export const EshopOrderingSchemas =');
      expect(contentA).toContain('"context": "eshop-ordering"');
      expect(contentA).toContain('"$defs":');
      expect(contentA).toContain('"eshop-ordering.order"');
      expect(contentA).toContain('"SubmitOrder"');
      expect(contentA).toContain('as const;');
    } finally {
      rmSync(outA, { recursive: true, force: true });
      rmSync(outB, { recursive: true, force: true });
    }
  });

  it('supports --emit-schemas and --check via runGenerate CLI', async () => {
    const out = mkdtempSync(join(tmpdir(), 'wow-gen-schemas-cli-'));
    try {
      const code = await runGenerate(
        {
          input: ORDERING_MANIFEST,
          output: out,
          emitSchemas: true,
          quiet: true,
        },
        new ConsoleLogger({ level: 'quiet' }),
      );
      expect(code).toBe(0);

      const checkCode = await runGenerate(
        {
          input: ORDERING_MANIFEST,
          output: out,
          emitSchemas: true,
          check: true,
          quiet: true,
        },
        new ConsoleLogger({ level: 'quiet' }),
      );
      expect(checkCode).toBe(0);
    } finally {
      rmSync(out, { recursive: true, force: true });
    }
  });
});
