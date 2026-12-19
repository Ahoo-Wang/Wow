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
 * preset the build uses, and reads what came out. It is a spelling guard: it
 * knows the shapes a read has taken here — `pendingWrites` read off anything,
 * `ledgerOf` named or imported under any name, a helper that reads called
 * bare or under an import alias, a `useCallback` or a `useMemo` the render
 * calls, a runner's check (`drawnIsHeld`) called by the render it was handed
 * to — and lists the handlers outside the runtime that reach the ledger. A
 * shape it does not know (a reader handed through a context, a namespace
 * import) passes it. What holds the rule is the whole suite run under the
 * compiler, `--mode compiled` (see #8205).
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
/** `usePendingWrites`, the one way a render reads the ledger. */
const THE_HOOK = join(SRC, 'react/pendingWrites.ts');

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

/** Hooks that call a function handed to them as the render runs. */
const RUN_AS_RENDERED = new Set(['useMemo', 'useState', 'useReducer']);

/** Whether `node` is a function a hook calls as the render runs. */
function runsAsRendered(node: ts.Node): boolean {
  const call = node.parent;
  return (
    ts.isCallExpression(call) &&
    call.arguments.some(argument => argument === node) &&
    RUN_AS_RENDERED.has(calleeName(call)?.replace(/^\./, '') ?? '')
  );
}

/**
 * Each call made in `body` itself — not in a function nested inside it,
 * bar one a hook calls as the render runs (`useMemo`'s), which is the
 * render's own.
 */
function ownCalls(body: ts.Node): ts.CallExpression[] {
  const calls: ts.CallExpression[] = [];
  const visit = (node: ts.Node): void => {
    if (ts.isFunctionLike(node) && !runsAsRendered(node)) return;
    if (ts.isCallExpression(node)) calls.push(node);
    ts.forEachChild(node, visit);
  };
  ts.forEachChild(body, visit);
  return calls;
}

/**
 * The name a call's callee is known by: `f(…)` → `f`, `a.b.f(…)` → `.f`. A
 * name imported under another is known by the one it was imported as:
 * `import { letGo as drop }` makes `drop(…)` → `letGo`.
 */
function calleeName(call: ts.CallExpression): string | null {
  const callee = call.expression;
  if (ts.isIdentifier(callee))
    return importedAs(callee.getSourceFile()).get(callee.text) ?? callee.text;
  if (ts.isPropertyAccessExpression(callee)) return `.${callee.name.text}`;
  return null;
}

const IMPORT_ALIASES = new WeakMap<ts.SourceFile, Map<string, string>>();

/** Each name `file` imports under another, by the name it uses: `drop` → `letGo`. */
function importedAs(file: ts.SourceFile): Map<string, string> {
  const cached = IMPORT_ALIASES.get(file);
  if (cached) return cached;
  const aliases = new Map<string, string>();
  for (const statement of file.statements) {
    const bindings = ts.isImportDeclaration(statement)
      ? statement.importClause?.namedBindings
      : undefined;
    if (bindings && ts.isNamedImports(bindings))
      for (const { name, propertyName } of bindings.elements)
        if (propertyName) aliases.set(name.text, propertyName.text);
  }
  IMPORT_ALIASES.set(file, aliases);
  return aliases;
}

/**
 * The name a function is called by: its declaration's, its method's or
 * property's, the `const` it initializes, or the `const` a `useCallback`
 * hands it to — which is the function itself, called by that name.
 */
function boundName(fn: ts.Node): string | null {
  if (ts.isFunctionDeclaration(fn)) return fn.name?.text ?? null;
  if (ts.isMethodDeclaration(fn) && ts.isIdentifier(fn.name))
    return fn.name.text;
  let at = fn.parent;
  if (
    ts.isCallExpression(at) &&
    at.arguments[0] === fn &&
    calleeName(at)?.replace(/^\./, '') === 'useCallback'
  )
    at = at.parent;
  if (
    (ts.isVariableDeclaration(at) || ts.isPropertyAssignment(at)) &&
    ts.isIdentifier(at.name)
  )
    return at.name.text;
  return null;
}

/** Every function in `file`, with the name it is bound to where it has one. */
function functionsOf(file: ts.SourceFile): [string, FunctionNode][] {
  const found: [string, FunctionNode][] = [];
  const visit = (node: ts.Node): void => {
    if (ts.isFunctionLike(node))
      found.push([boundName(node) ?? '(anonymous)', node as FunctionNode]);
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
function functionCallees(
  files: readonly ts.SourceFile[],
  topLevel: boolean,
): { name: string; callees: Set<string> }[] {
  return files.flatMap(file =>
    functionsOf(file)
      .filter(
        ([name, fn]) =>
          name !== '(anonymous)' &&
          !RENDERS.test(name) &&
          fn.body &&
          (!topLevel || declaredAtTop(fn)),
      )
      .map(([name, fn]) => ({
        name,
        callees: new Set(
          ownCalls(fn.body!)
            .map(calleeName)
            .filter((callee): callee is string => callee !== null),
        ),
      })),
  );
}

function ledgerReaders(
  files: readonly ts.SourceFile[],
  topLevel: boolean,
  known: ReadonlySet<string> = new Set(),
): Set<string> {
  const bodies = functionCallees(files, topLevel);
  const readers = new Set<string>(known);
  for (let grew = true; grew;) {
    grew = false;
    for (const { name, callees } of bodies) {
      if (readers.has(name)) continue;
      let reads = false;
      for (const callee of callees) {
        if (callee === '.pendingWrites' || readers.has(callee)) {
          reads = true;
          break;
        }
      }
      if (reads) {
        readers.add(name);
        grew = true;
      }
    }
  }
  return readers;
}

/**
 * Computes the same top-level `ledgerReaders` fixpoint over raw source texts,
 * parsing only files whose text mentions `pendingWrites` or a reader name
 * already in the frontier (#8236). Any file that calls or imports-as a reader
 * must contain its identifier in source text, so the fixpoint is exact while
 * avoiding parsing hundreds of unrelated source files under coverage.
 */
function ledgerReadersFromSources(
  files: readonly { path: string; code: string }[],
  known: ReadonlySet<string>,
): { readers: Set<string>; parsed: Map<string, ts.SourceFile> } {
  const readers = new Set<string>(known);
  const parsed = new Map<string, ts.SourceFile>();
  const bodies: { name: string; callees: Set<string> }[] = [];
  let frontier = new Set<string>([
    'pendingWrites',
    ...[...known].map(name => name.replace(/^\./, '')),
  ]);

  while (frontier.size > 0) {
    const terms = [...frontier].map(name =>
      name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'),
    );
    const pattern = new RegExp(`\\b(?:${terms.join('|')})\\b`);
    frontier = new Set();

    const newlyParsed: ts.SourceFile[] = [];
    for (const { path, code } of files) {
      if (parsed.has(path)) continue;
      if (!pattern.test(code)) continue;
      const source = parse(code, path);
      parsed.set(path, source);
      newlyParsed.push(source);
    }
    if (newlyParsed.length > 0) {
      bodies.push(...functionCallees(newlyParsed, true));
    }

    for (let grew = true; grew;) {
      grew = false;
      for (const { name, callees } of bodies) {
        if (readers.has(name)) continue;
        let reads = false;
        for (const callee of callees) {
          if (callee === '.pendingWrites' || readers.has(callee)) {
            reads = true;
            break;
          }
        }
        if (reads) {
          readers.add(name);
          frontier.add(name.replace(/^\./, ''));
          grew = true;
        }
      }
    }
  }

  return { readers, parsed };
}

/** Whether `fn` is a module's own: a declaration or a `const` at its top. */
function declaredAtTop(fn: FunctionNode): boolean {
  if (ts.isFunctionDeclaration(fn)) return ts.isSourceFile(fn.parent);
  const declaration = fn.parent; // initializer → declaration → list → statement
  return (
    ts.isVariableDeclaration(declaration) &&
    ts.isSourceFile(declaration.parent.parent.parent)
  );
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
  parsed?: ts.SourceFile,
): RenderRead[] {
  const file = parsed ?? parse(code, id);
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
    // The compiler opens every function it compiled with `const $ = c(n)`,
    // under the local name it imported `c` as.
    const opens = (call: ts.CallExpression) =>
      ts.isIdentifier(call.expression) && call.expression.text === cache;
    if (!calls.some(opens)) continue;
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

/**
 * Where `node` sits, by the functions around it that have a name, outermost
 * first: `useCommandRunner > held` for a read in the runner's `held`.
 */
function siteOf(node: ts.Node): string {
  const names: string[] = [];
  for (let at = node.parent; at; at = at.parent) {
    const name = ts.isFunctionLike(at) ? boundName(at) : null;
    if (name) names.unshift(name);
  }
  return names.join(' > ') || '(module)';
}

/**
 * Every place in `file` that reaches the ledger: a `pendingWrites` read off
 * anything, however it is spelt, `ledgerOf` named, or `ledgerOf` imported,
 * under its own name or another.
 */
function ledgerSites(file: ts.SourceFile): string[] {
  const found: string[] = [];
  const at = relative(SRC, file.fileName);
  const visit = (node: ts.Node): void => {
    if (
      ts.isImportSpecifier(node) &&
      (node.propertyName ?? node.name).text === 'ledgerOf'
    )
      found.push(`${at}: import ledgerOf`);
    const reaches =
      (ts.isPropertyAccessExpression(node) &&
        node.name.text === 'pendingWrites') ||
      (ts.isElementAccessExpression(node) &&
        ts.isStringLiteralLike(node.argumentExpression) &&
        node.argumentExpression.text === 'pendingWrites') ||
      (ts.isBindingElement(node) &&
        (node.propertyName ?? node.name).getText() === 'pendingWrites') ||
      (ts.isIdentifier(node) &&
        node.text === 'ledgerOf' &&
        !ts.isImportSpecifier(node.parent));
    if (reaches) found.push(`${at}: ${siteOf(node)}`);
    ts.forEachChild(node, visit);
  };
  visit(file);
  return found;
}

/** Every source file under `dir`, the vendored ones included. */
function allSources(dir: string): string[] {
  return readdirSync(dir).flatMap(entry => {
    const path = join(dir, entry);
    if (statSync(path).isDirectory()) return allSources(path);
    return /\.tsx?$/.test(entry) ? [path] : [];
  });
}

/**
 * The places outside the runtime that reach the ledger in a shape this guard
 * knows (#8104). Each is an event handler, an effect's or a command's — run
 * after the render it was drawn in, so it asks the ledger as it is then —
 * bar `usePendingWrites` and its `unreached` (with the import of `ledgerOf`
 * they share), the one way a render reads it. A read anywhere else, a
 * `useCallback` or a `useMemo` a render calls included, is a render the
 * compiler may draw from a ledger long moved: it goes through the hook
 * instead.
 */
/**
 * The checks a hook hands out that answer from the ledger as it is now, for
 * a handler: a render that calls one, bare or off what the hook returned, is
 * a read like any other.
 */
const HANDED_OUT = ['drawnIsHeld', '.drawnIsHeld'];

const LEDGER_SITES = [
  'react/commandProgress.ts: shownFirst',
  'react/manager/useCommandRunner.ts: useCommandRunner > execute',
  'react/manager/useCommandRunner.ts: useCommandRunner > held',
  'react/pendingWrites.ts: import ledgerOf',
  'react/pendingWrites.ts: unreached',
  'react/pendingWrites.ts: usePendingWrites',
  'react/useSaveCommands.ts: useOwnSaveCommands > abandon',
  'react/workbench/ownOutcomes.ts: useLettingGo > request',
  'react/writes.ts: letGo',
  'tools/manageViewConfirm.ts: targetedWrite',
  'tools/manageViewExec.ts: executeManageAction',
  'ui/workbench/HeldWrite.tsx: HeldWrite > drawn',
  'ui/workbench/HeldWrite.tsx: HeldWrite > retry',
];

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
    const { readers, parsed } = ledgerReadersFromSources(
      files,
      new Set(HANDED_OUT),
    );
    expect(readers).toContain('drawnIsHeld');
    // The UI's files that read the ledger or call what does.
    const named = [...readers].map(name => name.replace(/^\./, ''));
    const mention = new RegExp(
      `\\b(?:${['pendingWrites', ...named].join('|')})\\b`,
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
      // The hook is the one render that reaches the ledger: to subscribe,
      // and to read the snapshot the compiler compares.
      if (path === THE_HOOK) continue;
      reads.push(
        ...found.reads,
        ...sourceRenderReads(code, path, readers, parsed.get(path)),
      );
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

  it('is reached outside the runtime, in the shapes the guard knows, only by the named handlers and the hook', () => {
    const sites = allSources(SRC)
      .filter(path => !path.startsWith(join(SRC, 'runtime')))
      .flatMap(path => {
        const code = readFileSync(path, 'utf8');
        if (
          !code.includes('pendingWrites') &&
          !code.includes('ledgerOf') &&
          !code.includes('\\u')
        ) {
          return [];
        }
        return ledgerSites(parse(code, path));
      });

    expect([...new Set(sites)].sort()).toEqual(LEDGER_SITES);
  });

  it('names an import of ledgerOf, and a reader called under another name', () => {
    // Reader 10's shapes (R10-1): `ledgerOf` and a helper that reads,
    // imported under other names, and a runner's check called by a render.
    const id = join(SRC, 'ui/fixture-alias-read.tsx');
    const code = `
      import { ledgerOf as lo } from '../runtime/ledgerFeed.js';
      import { letGo as drop } from '../react/writes.js';
      export function useHeld(engine, id, runner, state) {
        const { drawnIsHeld } = runner;
        return [lo(engine), drop(engine, id), drawnIsHeld(id, state),
          runner.drawnIsHeld(id, state)];
      }
    `;

    expect(ledgerSites(parse(code, id))).toEqual([
      'ui/fixture-alias-read.tsx: import ledgerOf',
    ]);
    expect(
      sourceRenderReads(
        code,
        id,
        new Set(['ledgerOf', 'letGo', ...HANDED_OUT]),
      ).map(({ call }) => call),
    ).toEqual([
      'lo(engine)',
      'drop(engine, id)',
      'drawnIsHeld(id, state)',
      'runner.drawnIsHeld(id, state)',
    ]);
  });

  it('names a read a render makes through a useCallback or a useMemo by where it is', () => {
    // Reader 9's shapes (R9-1): neither is a handler of the list above, and
    // both run as the hook renders.
    const id = join(SRC, 'ui/fixture-hook-read.tsx');
    const code = `
      import { useCallback, useMemo } from 'react';
      export function useHeld(engine, id) {
        const read = useCallback(at => engine.pendingWrites().get(at), [engine]);
        const all = useMemo(() => new Map(engine.pendingWrites()), [engine]);
        const onPress = () => engine['pendingWrites']().get(id);
        return [read(id), all.get(id), onPress];
      }
    `;

    expect(ledgerSites(parse(code, id))).toEqual([
      'ui/fixture-hook-read.tsx: useHeld > read',
      'ui/fixture-hook-read.tsx: useHeld',
      'ui/fixture-hook-read.tsx: useHeld > onPress',
    ]);
    expect(
      sourceRenderReads(code, id, new Set()).map(({ fn, call }) => [fn, call]),
    ).toEqual([
      ['useHeld', 'engine.pendingWrites()'],
      ['useHeld', 'read(id)'],
    ]);
  });
});
