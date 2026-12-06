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
 * What the published bundle draws of the write ledger (#8104, invariant 1:
 * every entrance draws a write's outcome from the ledger at render time).
 *
 * The bundle is built with the React Compiler (`vite.config.ts`), which
 * memoizes what a component or a hook computes during render on the values
 * it can see. A read of `engine.pendingWrites()` there is cached on the
 * engine and the id, and a later render draws the ledger as it was — the
 * dialogs then stuck on a write long settled. So no compiled render reads
 * the ledger, directly or through a helper: it draws it through
 * `usePendingWrites`, whose snapshot is what the compiler compares. Event
 * handlers and effects, which run after the render, may still ask the
 * ledger as it is then.
 *
 * CI runs the suite without the compiler (`--mode compiled` is a local
 * check), so this suite compiles the sources itself, with the plugin and the
 * preset the build uses, and reads what came out.
 */

import babel from '@rolldown/plugin-babel';
import { reactCompilerPreset } from '@vitejs/plugin-react';
import { readdirSync, readFileSync, statSync } from 'node:fs';
import { dirname, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';
import { beforeAll, describe, expect, it } from 'vitest';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const SRC = join(ROOT, 'src');

/** The two hooks of the build's babel plugin a compile needs, outside a build. */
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
  // Outside Vite the plugin takes its options as a bundle's output starts.
  plugin.outputOptions.call({ meta: {} });
});

/** `code`, as the build's React Compiler hands it to the bundle. */
async function compile(code: string, id: string): Promise<string> {
  const result = await plugin.transform.handler.call(
    {
      environment: undefined,
      error: error => {
        throw error;
      },
    },
    code,
    id,
    { moduleType: id.endsWith('.tsx') ? 'tsx' : 'ts' },
  );
  return result?.code ?? code;
}

function sources(dir: string): string[] {
  const found: string[] = [];
  for (const entry of readdirSync(dir)) {
    const path = join(dir, entry);
    if (statSync(path).isDirectory()) {
      // Vendored from the shadcn registry, and holding no ledger.
      if (entry === 'components' || entry === 'lib') continue;
      found.push(...sources(path));
    } else if (/\.tsx?$/.test(entry)) found.push(path);
  }
  return found;
}

const parse = (code: string, id: string) =>
  ts.createSourceFile(
    id,
    code,
    ts.ScriptTarget.Latest,
    true,
    id.endsWith('.tsx') ? ts.ScriptKind.TSX : ts.ScriptKind.TS,
  );

type FunctionNode = ts.FunctionLikeDeclaration;

/** The names React renders by: a component's, or a hook's. */
const RENDERS = /^(?:use[A-Z0-9]|[A-Z])/;

/** Each call made in `body` itself — not in a function nested inside it. */
function ownCalls(body: ts.Node): ts.CallExpression[] {
  const calls: ts.CallExpression[] = [];
  const visit = (node: ts.Node): void => {
    if (ts.isFunctionLike(node)) return;
    if (ts.isCallExpression(node)) calls.push(node);
    ts.forEachChild(node, visit);
  };
  ts.forEachChild(body, visit);
  return calls;
}

/** The name a call's callee is known by: `f(…)` → `f`, `a.b.f(…)` → `.f`. */
function calleeName(call: ts.CallExpression): string | null {
  const callee = call.expression;
  if (ts.isIdentifier(callee)) return callee.text;
  if (ts.isPropertyAccessExpression(callee)) return `.${callee.name.text}`;
  return null;
}

/** Every function in `file`, with the name it is bound to where it has one. */
function functionsOf(file: ts.SourceFile): [string, FunctionNode][] {
  const found: [string, FunctionNode][] = [];
  const visit = (node: ts.Node): void => {
    if (ts.isFunctionDeclaration(node) && node.name)
      found.push([node.name.text, node]);
    else if (
      ts.isVariableDeclaration(node) &&
      ts.isIdentifier(node.name) &&
      node.initializer &&
      (ts.isArrowFunction(node.initializer) ||
        ts.isFunctionExpression(node.initializer))
    )
      found.push([node.name.text, node.initializer]);
    else if (ts.isFunctionLike(node) && !ts.isFunctionDeclaration(node)) {
      const parent = node.parent;
      if (!ts.isVariableDeclaration(parent))
        found.push(['(anonymous)', node as FunctionNode]);
    }
    ts.forEachChild(node, visit);
  };
  visit(file);
  return found;
}

/**
 * The names of the functions that read the ledger when called: one whose own
 * body calls `.pendingWrites()`, or calls one that does — by name, across
 * every file given. `topLevel` keeps to the functions a module declares, the
 * names another file can import; otherwise a file's closures count too. A
 * component or a hook is no helper: what it reads as it renders is said of
 * it, not of each render that calls it.
 */
function ledgerReaders(
  files: readonly ts.SourceFile[],
  topLevel: boolean,
  known: ReadonlySet<string> = new Set(),
): Set<string> {
  const bodies = files.flatMap(file =>
    functionsOf(file).filter(
      ([name, fn]) =>
        name !== '(anonymous)' &&
        !RENDERS.test(name) &&
        fn.body &&
        (!topLevel || declaredAtTop(fn)),
    ),
  );
  const readers = new Set<string>(known);
  for (let grew = true; grew;) {
    grew = false;
    for (const [name, fn] of bodies) {
      if (readers.has(name)) continue;
      const reads = ownCalls(fn.body!).some(call => {
        const callee = calleeName(call);
        return callee === '.pendingWrites' || readers.has(callee ?? '');
      });
      if (reads) {
        readers.add(name);
        grew = true;
      }
    }
  }
  return readers;
}

/** Whether `fn` is a module's own: a declaration or a `const` at its top. */
function declaredAtTop(fn: FunctionNode): boolean {
  const statement = ts.isFunctionDeclaration(fn) ? fn : fn.parent.parent.parent; // initializer → declaration → list → statement
  return ts.isSourceFile(statement.parent);
}

/** The local name `react/compiler-runtime`'s cache is imported as, if any. */
function cacheName(file: ts.SourceFile): string | null {
  for (const statement of file.statements) {
    if (
      !ts.isImportDeclaration(statement) ||
      !ts.isStringLiteral(statement.moduleSpecifier) ||
      statement.moduleSpecifier.text !== 'react/compiler-runtime'
    )
      continue;
    const bindings = statement.importClause?.namedBindings;
    if (bindings && ts.isNamedImports(bindings))
      for (const element of bindings.elements)
        if ((element.propertyName ?? element.name).text === 'c')
          return element.name.text;
  }
  return null;
}

/** A ledger read a compiled function makes as it renders. */
interface RenderRead {
  file: string;
  fn: string;
  call: string;
  /** Inside a block the compiler skips while its inputs are unchanged. */
  cached: boolean;
}

/**
 * The ledger reads the components and hooks of a source file make as they
 * render, whether or not the compiler compiles them: one it bails out of
 * still renders, and is held to the same rule.
 */
function sourceRenderReads(
  code: string,
  id: string,
  readers: ReadonlySet<string>,
): RenderRead[] {
  const file = parse(code, id);
  const local = ledgerReaders([file], false, readers);
  return functionsOf(file)
    .filter(([name, fn]) => RENDERS.test(name) && fn.body)
    .flatMap(([name, fn]) =>
      ownCalls(fn.body!)
        .filter(call => {
          const callee = calleeName(call);
          return callee === '.pendingWrites' || local.has(callee ?? '');
        })
        .map(call => ({
          file: relative(ROOT, id),
          fn: name,
          call: call.getText().replace(/\s+/g, ' '),
          cached: false,
        })),
    );
}

/** Whether `node` sits under an `if` that tests the memo cache `cache`. */
function underCacheGuard(node: ts.Node, root: ts.Node, cache: string): boolean {
  for (let at = node.parent; at && at !== root; at = at.parent)
    if (
      ts.isIfStatement(at) &&
      new RegExp(`\\$\\[\\d+\\]|${cache}`).test(at.expression.getText())
    )
      return true;
  return false;
}

/**
 * The ledger reads made during render by the functions the compiler
 * compiled in `code`: the calls in their own bodies to `.pendingWrites()` or
 * to a function that reads it, `readers` and the file's own alike.
 */
function renderReads(
  code: string,
  id: string,
  readers: ReadonlySet<string>,
): { compiled: string[]; reads: RenderRead[] } {
  const file = parse(code, id);
  const cache = cacheName(file);
  if (!cache) return { compiled: [], reads: [] };
  const local = ledgerReaders([file], false, readers);
  const reads: RenderRead[] = [];
  const compiled: string[] = [];
  for (const [name, fn] of functionsOf(file)) {
    if (!fn.body) continue;
    const calls = ownCalls(fn.body);
    // The compiler opens every function it compiled with `const $ = c(n)`.
    if (!calls.some(call => calleeName(call) === cache)) continue;
    compiled.push(name);
    for (const call of calls) {
      const callee = calleeName(call);
      if (callee !== '.pendingWrites' && !local.has(callee ?? '')) continue;
      reads.push({
        file: relative(ROOT, id),
        fn: name,
        call: call.getText().replace(/\s+/g, ' '),
        cached: underCacheGuard(call, fn.body, cache),
      });
    }
  }
  return { compiled, reads };
}

describe('the ledger as the published bundle draws it (#8104)', () => {
  it('is cached by the compiler when a render reads it directly or through a helper', async () => {
    // The shapes reader 8 found in the bundle (R8-1): `useHeldCreate`'s
    // read, and the add dialog's through `heldAdds`.
    const id = join(SRC, 'ui/fixture-render-read.tsx');
    const code = `
      import { useState } from 'react';
      export function useHeld(engine, id) {
        const [asked] = useState(id);
        const held = engine.pendingWrites().get(asked);
        return { holding: held?.kind === 'unknown' };
      }
      function heldOf(engine, id) {
        for (const state of engine.pendingWrites().values())
          if (state.requestId === id) return state;
      }
      export function Row({ engine, id }) {
        const held = heldOf(engine, id);
        return <p onClick={() => engine.pendingWrites().get(id)}>{held?.kind}</p>;
      }
    `;
    const { compiled, reads } = renderReads(
      await compile(code, id),
      id,
      new Set(),
    );

    expect(compiled).toEqual(['useHeld', 'Row']);
    // The handler's read is no render's, and is not listed.
    expect(reads.map(({ fn, call, cached }) => [fn, call, cached])).toEqual([
      ['useHeld', 'engine.pendingWrites()', true],
      ['Row', 'heldOf(engine, id)', true],
    ]);
  });

  it('is drawn by no compiled render but through usePendingWrites', async () => {
    const files = [...sources(SRC)].map(path => ({
      path,
      code: readFileSync(path, 'utf8'),
    }));
    const readers = ledgerReaders(
      files.map(({ path, code }) => parse(code, path)),
      true,
    );
    // The UI's files that read the ledger or call what does.
    const mention = new RegExp(
      `\\b(?:${['pendingWrites', ...readers].join('|')})\\b`,
    );
    const ui = files.filter(
      ({ path, code }) =>
        /\/src\/(?:react|ui)\//.test(path) && mention.test(code),
    );
    const compiled: string[] = [];
    const reads: RenderRead[] = [];
    for (const { path, code } of ui) {
      const found = renderReads(await compile(code, path), path, readers);
      compiled.push(...found.compiled);
      reads.push(...found.reads, ...sourceRenderReads(code, path, readers));
    }

    expect(reads).toEqual([]);
    // The dialogs and the header that draw a held outcome are compiled, so
    // the check above has something to hold. (`useOwnSaveCommands` and
    // `useCommandRunner` are not: the compiler bails out of them, and the
    // source check holds them.)
    expect(compiled).toEqual(
      expect.arrayContaining([
        'useHeldCreate',
        'useHeldAdds',
        'HeldWrite',
        'ViewHeader',
        'usePendingWrites',
      ]),
    );
  });
});
