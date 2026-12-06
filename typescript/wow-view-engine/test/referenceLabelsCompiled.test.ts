// @vitest-environment node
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

/**
 * Compiled-output guard for reference-label reactivity (#8207).
 *
 * The published bundle is built with `reactCompilerPreset()` (`vite.config.ts`),
 * which infers memo dependencies from values genuinely read in the body and
 * drops dead reads such as `void version;`. Plain CI runs Vitest without
 * `--mode compiled` (until #8205), so this suite compiles the reactive label
 * producers and consumers with the build's own Babel preset and verifies the
 * emitted memo guards actually compare `version` / `display`.
 */

import babel from '@rolldown/plugin-babel';
import { reactCompilerPreset } from '@vitejs/plugin-react';
import { readFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';
import { beforeAll, describe, expect, it } from 'vitest';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const SRC = join(ROOT, 'src');

interface CompilerPlugin {
  outputOptions(this: { meta: object }): void;
  transform: {
    handler(
      this: { environment: undefined; error(error: unknown): never },
      code: string,
      id: string,
      options: { moduleType: string },
    ): Promise<{ code?: string } | undefined>;
  };
}

let plugin: CompilerPlugin;

beforeAll(async () => {
  plugin = (await babel({
    presets: [reactCompilerPreset()],
  })) as unknown as CompilerPlugin;
  plugin.outputOptions.call({ meta: {} });
});

async function compileFile(relPath: string): Promise<ts.SourceFile> {
  const id = join(SRC, relPath);
  const source = readFileSync(id, 'utf8');
  const result = await plugin.transform.handler.call(
    {
      environment: undefined,
      error: error => {
        throw error;
      },
    },
    source,
    id,
    { moduleType: id.endsWith('.tsx') ? 'tsx' : 'ts' },
  );
  const code = result?.code ?? source;
  return ts.createSourceFile(
    id,
    code,
    ts.ScriptTarget.Latest,
    true,
    id.endsWith('.tsx') ? ts.ScriptKind.TSX : ts.ScriptKind.TS,
  );
}

function findFunction(
  file: ts.SourceFile,
  name: string,
): ts.FunctionDeclaration {
  let found: ts.FunctionDeclaration | undefined;
  const visit = (node: ts.Node): void => {
    if (ts.isFunctionDeclaration(node) && node.name?.text === name) {
      found = node;
      return;
    }
    ts.forEachChild(node, visit);
  };
  visit(file);
  if (!found) throw new Error(`function ${name} not found in ${file.fileName}`);
  return found;
}

/** Cache-guard `if ($[i] !== ...)` condition texts inside `fn`. */
function cacheGuards(fn: ts.FunctionDeclaration): string[] {
  const guards: string[] = [];
  const visit = (node: ts.Node): void => {
    if (ts.isIfStatement(node)) {
      const text = node.expression.getText();
      if (/\$\[\d+\]\s*!==/.test(text)) guards.push(text);
    }
    ts.forEachChild(node, visit);
  };
  if (fn.body) visit(fn.body);
  return guards;
}

describe('reference-label reactivity in the compiled bundle (#8207)', () => {
  it('keeps version in Surface display memo guard', async () => {
    const compiled = await compileFile('ui/kit/ViewSurface.tsx');
    const surface = findFunction(compiled, 'Surface');
    const guards = cacheGuards(surface);

    expect(guards.some(guard => /\bversion\b/.test(guard))).toBe(true);
  });

  it('keeps version in useReferenceNamer memo guard', async () => {
    const compiled = await compileFile('react/referenceNames.ts');
    const hook = findFunction(compiled, 'useReferenceNamer');
    const guards = cacheGuards(hook);

    expect(
      guards.some(
        guard => /\breader\b/.test(guard) && /\bversion\b/.test(guard),
      ),
    ).toBe(true);
  });

  it('guards CandidateValue label resolution on whole display, not labels alone', async () => {
    const compiled = await compileFile('ui/filter/inputs/remote.tsx');
    const component = findFunction(compiled, 'CandidateValue');
    const guards = cacheGuards(component);

    expect(guards.some(guard => /\bdisplay\b/.test(guard))).toBe(true);
    expect(
      guards.some(
        guard => /\blabels\b/.test(guard) || /\bdisplay\.labels\b/.test(guard),
      ),
    ).toBe(false);
  });
});
