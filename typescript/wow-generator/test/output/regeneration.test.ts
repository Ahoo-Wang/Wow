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

import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  existsSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  renameSync,
  rmSync,
  symlinkSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { Project } from 'ts-morph';
import { CodeGenerator, GeneratorError } from '../../src';
import { CHECK_SEAM } from '../../src/pipeline/seams';
import { createCodeGenerator } from '../support/generation';
import type { OpenAPI } from '@ahoo-wang/fetcher-openapi';

const directories: string[] = [];
afterEach(() =>
  directories
    .splice(0)
    .forEach(dir => rmSync(dir, { recursive: true, force: true })),
);
const logger = {
  debug() {},
  info() {},
  warn() {},
  error() {},
};

describe('regenerating into an existing output directory', () => {
  it('regenerates included output without accumulating declarations', async () => {
    const dir = mkdtempSync(join(tmpdir(), 'fetcher-regeneration-'));
    directories.push(dir);
    const inputPath = join(dir, 'openapi.json');
    const outputDir = join(dir, 'out');
    writeFileSync(
      inputPath,
      JSON.stringify({
        openapi: '3.0.4',
        info: {},
        paths: {
          '/message': {
            get: {
              tags: ['Messages'],
              operationId: 'message',
              responses: {
                '200': {
                  content: {
                    'application/json': { schema: { type: 'string' } },
                  },
                },
              },
            },
          },
        },
      }),
    );
    const options = { inputPath, outputDir, logger };
    await new CodeGenerator(options).generate();
    const first = readFileSync(join(outputDir, 'messagesApiClient.ts'), 'utf8');
    writeFileSync(join(outputDir, 'custom.ts'), 'export const custom = 1;');
    await new CodeGenerator(options).generate();
    expect(readFileSync(join(outputDir, 'custom.ts'), 'utf8')).toBe(
      'export const custom = 1;',
    );
    expect(readFileSync(join(outputDir, 'messagesApiClient.ts'), 'utf8')).toBe(
      first,
    );
  });
});

function regenerationFixture() {
  const dir = mkdtempSync(join(tmpdir(), 'fetcher-owned-output-'));
  directories.push(dir);
  const inputPath = join(dir, 'openapi.json');
  const outputDir = join(dir, 'out');
  const options = {
    inputPath,
    outputDir,
    logger,
  };
  return {
    options,
    path: (...parts: string[]) => join(outputDir, ...parts),
    write: (spec: object) => writeFileSync(inputPath, JSON.stringify(spec)),
  };
}

function namespaceSpec(namespace: string): OpenAPI {
  return {
    openapi: '3.0.4',
    info: { title: 'Test', version: '1' },
    paths: {
      '/item': {
        get: {
          tags: [`${namespace}.Items`],
          operationId: 'getItem',
          responses: {
            '200': {
              description: 'OK',
              content: {
                'application/json': {
                  schema: { $ref: `#/components/schemas/${namespace}.User` },
                },
              },
            },
          },
        },
      },
    },
    components: {
      schemas: {
        [`${namespace}.User`]: {
          type: 'object',
          properties: { id: { type: 'string' } },
          required: ['id'],
        },
      },
    },
  };
}

it.each(['same', 'new'] as const)(
  'removes renamed schema/tag files across %s generator instances without tsconfig output discovery',
  async instance => {
    const fixture = regenerationFixture();
    fixture.write(namespaceSpec('old'));
    const generator = new CodeGenerator(fixture.options);
    await generator.generate();
    for (const file of ['types.ts', 'itemsApiClient.ts', 'index.ts']) {
      expect(existsSync(fixture.path('old', file))).toBe(true);
    }
    fixture.write(namespaceSpec('next'));
    await (
      instance === 'same' ? generator : new CodeGenerator(fixture.options)
    ).generate();
    for (const file of ['types.ts', 'itemsApiClient.ts', 'index.ts']) {
      expect(existsSync(fixture.path('old', file))).toBe(false);
      expect(existsSync(fixture.path('next', file))).toBe(true);
    }
    const barrel = readFileSync(fixture.path('index.ts'), 'utf8');
    expect(barrel).toContain('./next');
    expect(barrel).not.toContain('./old');
  },
);

it('renames a file whose name changes only in case, on a file system that ignores case too', async () => {
  const fixture = regenerationFixture();
  fixture.write(namespaceSpec('old'));
  await new CodeGenerator(fixture.options).generate();
  // An earlier generator named API client files in PascalCase.
  renameSync(
    fixture.path('old', 'itemsApiClient.ts'),
    fixture.path('old', 'ItemsApiClient.ts'),
  );
  const manifestPath = fixture.path('.wow-generator.json');
  writeFileSync(
    manifestPath,
    readFileSync(manifestPath, 'utf8').replace(
      'old/itemsApiClient.ts',
      'old/ItemsApiClient.ts',
    ),
  );
  await new CodeGenerator(fixture.options).generate();
  expect(readdirSync(fixture.path('old')).sort()).toEqual([
    'index.ts',
    'itemsApiClient.ts',
    'types.ts',
  ]);
  expect(
    readFileSync(fixture.path('old', 'itemsApiClient.ts'), 'utf8'),
  ).toContain('export class ItemsApiClient');
});

it('cleans empty output barrels while preserving handwritten and edited generated bytes', async () => {
  const fixture = regenerationFixture();
  const initial = namespaceSpec('old');
  initial.components!.schemas!['gone.Item'] = { type: 'string' };
  fixture.write(initial);
  await new CodeGenerator(fixture.options).generate();
  const custom =
    '// Handwritten file. Keep spacing.\nexport const custom   = 1;';
  writeFileSync(fixture.path('old', 'custom.ts'), custom);
  const edited =
    '// Handwritten addition.\n' +
    readFileSync(fixture.path('old', 'types.ts'), 'utf8');
  writeFileSync(fixture.path('old', 'types.ts'), edited);
  fixture.write({
    openapi: '3.0.4',
    info: {},
    paths: {},
    components: { schemas: {} },
  });
  await new CodeGenerator(fixture.options).generate();
  expect(readFileSync(fixture.path('old', 'custom.ts'), 'utf8')).toBe(custom);
  expect(readFileSync(fixture.path('old', 'types.ts'), 'utf8')).toBe(edited);
  expect(existsSync(fixture.path('old', 'itemsApiClient.ts'))).toBe(false);
  expect(existsSync(fixture.path('gone', 'types.ts'))).toBe(false);
  for (const path of [
    fixture.path('index.ts'),
    fixture.path('old', 'index.ts'),
    fixture.path('gone', 'index.ts'),
  ]) {
    expect(existsSync(path)).toBe(false);
  }
});

it('keeps disk output and manifest on partial failure and discards drafts before same-instance retry', async () => {
  const fixture = regenerationFixture();
  fixture.write(namespaceSpec('old'));
  const generator = new CodeGenerator(fixture.options);
  await generator.generate();
  const files = [
    'index.ts',
    'old/types.ts',
    'old/itemsApiClient.ts',
    'old/index.ts',
  ];
  const before = files.map(path => readFileSync(fixture.path(path), 'utf8'));
  const manifestPath = fixture.path('.wow-generator.json');
  const manifestBefore = existsSync(manifestPath)
    ? readFileSync(manifestPath, 'utf8')
    : undefined;
  fixture.write({
    openapi: '3.0.4',
    info: {},
    paths: {},
    components: {
      schemas: {
        'draft.Temporary': { type: 'string' },
        'bad.Cycle': { $ref: '#/components/schemas/bad.Cycle' },
      },
    },
  });
  await expect(generator.generate()).rejects.toThrow(/cyclic/i);
  expect(files.map(path => readFileSync(fixture.path(path), 'utf8'))).toEqual(
    before,
  );
  expect(
    existsSync(manifestPath) ? readFileSync(manifestPath, 'utf8') : undefined,
  ).toBe(manifestBefore);
  expect(existsSync(fixture.path('draft', 'types.ts'))).toBe(false);
  expect(existsSync(fixture.path('bad', 'types.ts'))).toBe(false);
  fixture.write(namespaceSpec('next'));
  await generator.generate();
  expect(existsSync(fixture.path('next', 'types.ts'))).toBe(true);
  expect(existsSync(fixture.path('draft', 'types.ts'))).toBe(false);
  expect(existsSync(fixture.path('bad', 'types.ts'))).toBe(false);
  const barrel = readFileSync(fixture.path('index.ts'), 'utf8');
  expect(barrel).not.toContain('./draft');
  expect(barrel).not.toContain('./bad');
});

it('rejects manifest paths outside output before deleting existing files', async () => {
  const fixture = regenerationFixture();
  fixture.write(namespaceSpec('old'));
  await new CodeGenerator(fixture.options).generate();
  const manifestPath = fixture.path('.wow-generator.json');
  const manifest = JSON.parse(readFileSync(manifestPath, 'utf8'));
  const original = readFileSync(fixture.path('old', 'types.ts'), 'utf8');
  writeFileSync(fixture.path('..', 'outside.ts'), original);
  manifest.files['../outside.ts'] = manifest.files['old/types.ts'];
  writeFileSync(manifestPath, JSON.stringify(manifest));
  fixture.write({ openapi: '3.0.4', info: {}, paths: {} });
  await expect(new CodeGenerator(fixture.options).generate()).rejects.toThrow(
    expect.objectContaining({
      kind: 'output',
      message: expect.stringMatching(/outside the output directory/),
    }),
  );
  expect(readFileSync(fixture.path('..', 'outside.ts'), 'utf8')).toBe(original);
  expect(readFileSync(fixture.path('old', 'types.ts'), 'utf8')).toBe(original);
});

it('does not delete an owned path redirected outside output by a directory symlink', async () => {
  const fixture = regenerationFixture();
  fixture.write(namespaceSpec('old'));
  await new CodeGenerator(fixture.options).generate();
  const original = readFileSync(fixture.path('old', 'types.ts'), 'utf8');
  const moved = fixture.path('..', 'moved');
  renameSync(fixture.path('old'), moved);
  symlinkSync(moved, fixture.path('old'), 'junction');
  fixture.write({ openapi: '3.0.4', info: {}, paths: {} });
  await expect(new CodeGenerator(fixture.options).generate()).rejects.toThrow(
    expect.objectContaining({
      kind: 'output',
      message: expect.stringMatching(/outside the output directory/),
    }),
  );
  expect(readFileSync(join(moved, 'types.ts'), 'utf8')).toBe(original);
});

it('tracks saved BOM bytes using the project filesystem and its relative output directory', async () => {
  const fixture = regenerationFixture();
  fixture.write(namespaceSpec('old'));
  const project = new Project({ useInMemoryFileSystem: true });
  const generator = createCodeGenerator(
    { ...fixture.options, outputDir: 'out' },
    project,
  );
  project.createSourceFile('/out/old/types.ts', '\uFEFFexport const old = 1;');
  await project.save();
  await generator.generate();
  const fs = project.getFileSystem();
  expect(fs.readFileSync('/out/old/types.ts').charCodeAt(0)).toBe(0xfeff);
  fixture.write({ openapi: '3.0.4', info: {}, paths: {} });
  await generator.generate();
  expect(fs.fileExistsSync('/out/old/types.ts')).toBe(false);
  expect(fs.fileExistsSync('/out/index.ts')).toBe(false);
  expect(fs.fileExistsSync('/out/.wow-generator.json')).toBe(true);
});

it('waits for every file write before rejecting a failed save', async () => {
  const fixture = regenerationFixture();
  fixture.write(namespaceSpec('old'));
  const generator = new CodeGenerator(fixture.options);
  await generator.generate();
  const oldPaths = ['old/types.ts', 'old/itemsApiClient.ts', 'old/index.ts'];
  const oldBytes = oldPaths.map(path =>
    readFileSync(fixture.path(path), 'utf8'),
  );
  const manifest = readFileSync(fixture.path('.wow-generator.json'), 'utf8');
  const fileSystem = generator['project'].getFileSystem();
  const writeFile = fileSystem.writeFile.bind(fileSystem);
  const failure = new Error('injected write failure');
  let releaseDelayed!: () => void;
  const delayed = new Promise<void>(resolve => {
    releaseDelayed = resolve;
  });
  let reportStarted!: () => void;
  const started = new Promise<void>(resolve => {
    reportStarted = resolve;
  });
  let reportFailed!: () => void;
  const failed = new Promise<void>(resolve => {
    reportFailed = resolve;
  });
  let reportFinished!: () => void;
  const finished = new Promise<void>(resolve => {
    reportFinished = resolve;
  });
  let delayedFinished = false;
  let rejectionObserved = false;
  const write = vi
    .spyOn(fileSystem, 'writeFile')
    .mockImplementation(async (path, text) => {
      if (path.endsWith('/next/types.ts')) {
        reportFailed();
        throw failure;
      }
      if (path.endsWith('/next/itemsApiClient.ts')) {
        reportStarted();
        try {
          await delayed;
          await writeFile(path, text);
          delayedFinished = true;
        } finally {
          reportFinished();
        }
        return;
      }
      await writeFile(path, text);
    });
  fixture.write(namespaceSpec('next'));
  const generation = generator.generate().then(
    () => {
      throw new Error('Expected the injected write failure');
    },
    error => {
      rejectionObserved = true;
      return error;
    },
  );
  try {
    await Promise.all([started, failed]);
    // Let the failing write's rejection propagate without releasing the other write.
    await new Promise<void>(resolve => setImmediate(resolve));
    expect(rejectionObserved).toBe(false);
    expect(delayedFinished).toBe(false);
    releaseDelayed();
    const error = await generation;
    expect(error).toBeInstanceOf(GeneratorError);
    expect(error).toMatchObject({ kind: 'output', cause: failure });
    expect(error.message).toMatch(
      /^Cannot write .*next\/types\.ts: injected write failure$/,
    );
    expect(delayedFinished).toBe(true);
    expect(
      oldPaths.map(path => readFileSync(fixture.path(path), 'utf8')),
    ).toEqual(oldBytes);
    // The last run's files stay recorded; the stopped run's are pending.
    const record = JSON.parse(
      readFileSync(fixture.path('.wow-generator.json'), 'utf8'),
    );
    expect(record.files).toEqual(JSON.parse(manifest).files);
    expect(Object.keys(record.pending)).toEqual([
      'index.ts',
      'next/index.ts',
      'next/itemsApiClient.ts',
      'next/types.ts',
    ]);
  } finally {
    releaseDelayed();
    await Promise.allSettled([generation, finished]);
    write.mockRestore();
  }
});

it('removes what a failed run wrote when a later run generates another document, and --check reports it until then', async () => {
  const fixture = regenerationFixture();
  fixture.write(namespaceSpec('old'));
  await new CodeGenerator(fixture.options).generate();
  // The run of a document that gained `next` fails on one of its files,
  // after it wrote the others.
  fixture.write(namespaceSpec('next'));
  const failing = new CodeGenerator(fixture.options);
  const fileSystem = failing['project'].getFileSystem();
  const writeFile = fileSystem.writeFile.bind(fileSystem);
  const write = vi
    .spyOn(fileSystem, 'writeFile')
    .mockImplementation(async (path, text) => {
      if (path.endsWith('/next/types.ts')) throw new Error('disk full');
      await writeFile(path, text);
    });
  try {
    await expect(failing.generate()).rejects.toMatchObject({ kind: 'output' });
  } finally {
    write.mockRestore();
  }
  expect(existsSync(fixture.path('next', 'itemsApiClient.ts'))).toBe(true);
  // Back to the earlier document.
  fixture.write(namespaceSpec('old'));
  const check = async () => {
    const differences: string[] = [];
    await new CodeGenerator({
      ...fixture.options,
      [CHECK_SEAM]: differences,
    } as typeof fixture.options).generate();
    return differences;
  };

  expect(await check()).toEqual([
    '.wow-generator.json',
    'index.ts',
    'next/index.ts',
    'next/itemsApiClient.ts',
  ]);
  await new CodeGenerator(fixture.options).generate();

  expect(existsSync(fixture.path('next'))).toBe(false);
  expect(readFileSync(fixture.path('index.ts'), 'utf8')).not.toContain(
    './next',
  );
  const record = JSON.parse(
    readFileSync(fixture.path('.wow-generator.json'), 'utf8'),
  );
  expect(Object.keys(record.files)).toEqual([
    'index.ts',
    'old/index.ts',
    'old/itemsApiClient.ts',
    'old/types.ts',
  ]);
  expect(record.pending).toBeUndefined();
  expect(await check()).toEqual([]);
});
