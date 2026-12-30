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

import { readdirSync, readFileSync } from 'node:fs';
import { dirname, join, relative, resolve, sep } from 'node:path';
import ts from 'typescript';
import { describe, expect, it } from 'vitest';

const SRC = join(import.meta.dirname, '..', 'src');

/** The packages `src` loads. Any other is refused, one for AI, chat or MCP too. */
const PACKAGES: readonly string[] = [
  '@ahoo-wang/wow-client',
  '@ahoo-wang/wow-view-engine',
  'mdast-util-from-markdown',
  'react',
];

/** The packages `src` names for their types alone, which the build leaves out. */
const TYPE_PACKAGES: readonly string[] = ['@ahoo-wang/fetcher'];

/** A module a file names, in any form TypeScript has for it. */
interface ModuleReference {
  /** `null` for an `import(…)` whose module is known only as it runs. */
  readonly specifier: string | null;
  /** Whether it is named for its types alone, so that nothing is loaded. */
  readonly typeOnly: boolean;
}

/** Every source file under `subdir` of `src`, at any depth. */
function filesIn(subdir: string): string[] {
  const dir = join(SRC, subdir);
  return readdirSync(dir, { recursive: true, encoding: 'utf8' })
    .filter(name => /\.tsx?$/.test(name))
    .map(name => join(dir, name));
}

/** The file each entry is loaded by, at the root of `src`. */
const ENTRIES = {
  core: 'index.ts',
  client: 'client.ts',
  registry: 'registry.ts',
  view: 'view.ts',
} as const;

/** Every source file of an entry: the one it is loaded by, and its folder's. */
function filesOf(entry: keyof typeof ENTRIES): string[] {
  return [join(SRC, ENTRIES[entry]), ...filesIn(entry)];
}

function textOf(node: ts.Node | undefined): string | null {
  return node && ts.isStringLiteralLike(node) ? node.text : null;
}

function isTypeOnlyImport(clause: ts.ImportClause | undefined): boolean {
  if (!clause) return false;
  if (clause.isTypeOnly) return true;
  const bindings = clause.namedBindings;
  return (
    !clause.name &&
    bindings !== undefined &&
    ts.isNamedImports(bindings) &&
    namesTypesAlone(bindings.elements)
  );
}

function isTypeOnlyExport(node: ts.ExportDeclaration): boolean {
  return (
    node.isTypeOnly ||
    (node.exportClause !== undefined &&
      ts.isNamedExports(node.exportClause) &&
      namesTypesAlone(node.exportClause.elements))
  );
}

/** Whether braces hold types alone; empty ones still load the module. */
function namesTypesAlone(
  elements: readonly (ts.ImportSpecifier | ts.ExportSpecifier)[],
): boolean {
  return elements.length > 0 && elements.every(element => element.isTypeOnly);
}

function referenceOf(node: ts.Node): ModuleReference | null {
  if (ts.isImportDeclaration(node))
    return {
      specifier: textOf(node.moduleSpecifier),
      typeOnly: isTypeOnlyImport(node.importClause),
    };
  if (ts.isExportDeclaration(node) && node.moduleSpecifier)
    return {
      specifier: textOf(node.moduleSpecifier),
      typeOnly: isTypeOnlyExport(node),
    };
  if (
    ts.isImportEqualsDeclaration(node) &&
    ts.isExternalModuleReference(node.moduleReference)
  )
    return {
      specifier: textOf(node.moduleReference.expression),
      typeOnly: node.isTypeOnly,
    };
  if (ts.isImportTypeNode(node))
    return {
      specifier: ts.isLiteralTypeNode(node.argument)
        ? textOf(node.argument.literal)
        : null,
      typeOnly: true,
    };
  if (
    ts.isCallExpression(node) &&
    node.expression.kind === ts.SyntaxKind.ImportKeyword
  )
    return { specifier: textOf(node.arguments[0]), typeOnly: false };
  return null;
}

/** Every module `file` names, wherever in it, in the order it names them. */
function moduleReferencesOf(
  file: string,
  text = readFileSync(file, 'utf8'),
): ModuleReference[] {
  const found: ModuleReference[] = [];
  const visit = (node: ts.Node): void => {
    const reference = referenceOf(node);
    if (reference) found.push(reference);
    ts.forEachChild(node, visit);
  };
  visit(ts.createSourceFile(file, text, ts.ScriptTarget.Latest, true));
  return found;
}

function runtimeImportsOf(file: string): string[] {
  return moduleReferencesOf(file).flatMap(({ specifier, typeOnly }) =>
    specifier === null || typeOnly ? [] : [specifier],
  );
}

/**
 * Whether `specifier`, named in `file`, is of `entry`: `src/client.ts` or
 * under `src/client/`, for one.
 */
function isModuleOf(
  entry: 'client' | 'registry' | 'view',
  file: string,
  specifier: string | null,
): boolean {
  if (!specifier?.startsWith('.')) return false;
  const [top] = relative(SRC, resolve(dirname(file), specifier)).split(sep);
  return top.replace(/\.[jt]sx?$/, '') === entry;
}

/** Whether `src` may name the module: one of its own, or a package listed above. */
function isAllowed({ specifier, typeOnly }: ModuleReference): boolean {
  if (specifier === null) return false;
  if (/^\.\.?(\/|$)/.test(specifier)) return true;
  const name = specifier
    .split('/')
    .slice(0, specifier.startsWith('@') ? 2 : 1)
    .join('/');
  return PACKAGES.includes(name) || (typeOnly && TYPE_PACKAGES.includes(name));
}

describe('@ahoo-wang/wow-ai-tools entry isolation', () => {
  it('keeps src/core free of all external runtime imports, and of every other entry', () => {
    const violations = filesOf('core').flatMap(file =>
      runtimeImportsOf(file)
        .filter(
          spec =>
            !spec.startsWith('.') ||
            isModuleOf('client', file, spec) ||
            isModuleOf('registry', file, spec) ||
            isModuleOf('view', file, spec),
        )
        .map(spec => `${file} -> ${spec}`),
    );
    expect(violations).toEqual([]);
  });

  it('keeps src/client free of react, wow-view-engine, and mdast-util-from-markdown', () => {
    const violations = filesOf('client').flatMap(file =>
      runtimeImportsOf(file)
        .filter(
          spec =>
            spec === 'react' ||
            spec.startsWith('@ahoo-wang/wow-view-engine') ||
            spec === 'mdast-util-from-markdown' ||
            isModuleOf('registry', file, spec) ||
            isModuleOf('view', file, spec),
        )
        .map(spec => `${file} -> ${spec}`),
    );
    expect(violations).toEqual([]);
  });

  it('keeps src/registry free of wow-client, mdast-util-from-markdown, view tool builders, and all of wow-view-engine but its surface host', () => {
    const violations = filesOf('registry').flatMap(file =>
      runtimeImportsOf(file)
        .filter(
          spec =>
            spec.startsWith('@ahoo-wang/wow-client') ||
            (spec.startsWith('@ahoo-wang/wow-view-engine') &&
              spec !== '@ahoo-wang/wow-view-engine/react/surface-host') ||
            spec === 'mdast-util-from-markdown' ||
            isModuleOf('client', file, spec) ||
            isModuleOf('view', file, spec),
        )
        .map(spec => `${file} -> ${spec}`),
    );
    expect(violations).toEqual([]);
  });

  it('keeps src/view free of react and @ahoo-wang/wow-view-engine/ui', () => {
    const violations = filesOf('view').flatMap(file =>
      runtimeImportsOf(file)
        .filter(
          spec =>
            spec === 'react' ||
            spec.startsWith('@ahoo-wang/wow-view-engine/ui'),
        )
        .map(spec => `${file} -> ${spec}`),
    );
    expect(violations).toEqual([]);
  });

  it.each<[code: string, specifier: string | null, typeOnly: boolean]>([
    ["import 'pkg';", 'pkg', false],
    ["import a, { type B } from 'pkg';", 'pkg', false],
    ["import { type A } from 'pkg';", 'pkg', true],
    ["import type { A } from 'pkg';", 'pkg', true],
    ["import {} from 'pkg';", 'pkg', false],
    ["export {} from 'pkg';", 'pkg', false],
    ["export * from 'pkg';", 'pkg', false],
    ["export { a, type B } from 'pkg';", 'pkg', false],
    ["export type { A } from 'pkg';", 'pkg', true],
    ["import a = require('pkg');", 'pkg', false],
    ["function f(a: import('pkg').A) {}", 'pkg', true],
    ["const f = () => { void import('pkg'); };", 'pkg', false],
    ['const f = () => import(`pkg`);', 'pkg', false],
    ['const f = (name: string) => import(name);', null, false],
    ['const f = (name: string) => import(`pkg/${name}`);', null, false],
  ])('sees the module that `%s` names', (code, specifier, typeOnly) => {
    expect(moduleReferencesOf('probe.ts', code)).toEqual([
      { specifier, typeOnly },
    ]);
  });

  it('loads src/client from src/view in compose.ts alone, for its types too', () => {
    const compose = join(SRC, 'view', 'compose.ts');
    const nested = join(SRC, 'view', 'nested', 'deeper.ts');
    const entry = join(SRC, ENTRIES.view);
    const isClient = (file: string, specifier: string | null) =>
      isModuleOf('client', file, specifier);
    for (const specifier of ['../client', '../client.js', '../client/types.js'])
      expect(isClient(compose, specifier), specifier).toBe(true);
    expect(isClient(nested, '../../client/index.js')).toBe(true);
    for (const specifier of ['./client.js', './client/index.js'])
      expect(isClient(entry, specifier), specifier).toBe(true);
    for (const specifier of ['./client.js', '../core/client.js', '../clients'])
      expect(isClient(compose, specifier), specifier).toBe(false);

    const files = filesOf('view');
    expect(files).toContain(entry);
    const loading = files.filter(file =>
      moduleReferencesOf(file).some(({ specifier }) =>
        isClient(file, specifier),
      ),
    );
    expect(loading).toEqual([compose]);
  });

  it('imports nothing in src/view by a name known only as it runs', () => {
    const violations = filesOf('view').filter(file =>
      moduleReferencesOf(file).some(({ specifier }) => specifier === null),
    );
    expect(violations).toEqual([]);
  });

  it('loads no package but the listed ones anywhere in src, so none for AI, chat or MCP', () => {
    for (const specifier of [
      'ai/react',
      'openai',
      '@modelcontextprotocol/sdk/client',
      '@ahoo-wang/wow-view-engine-chat',
      '@ahoo-wang/fetcher',
      'react-dom',
      'node:fs',
      null,
    ])
      expect(isAllowed({ specifier, typeOnly: false }), `${specifier}`).toBe(
        false,
      );

    const violations = filesIn('').flatMap(file =>
      moduleReferencesOf(file)
        .filter(reference => !isAllowed(reference))
        .map(
          ({ specifier }) =>
            `${relative(SRC, file)} -> ${specifier ?? 'import(…)'}`,
        ),
    );
    expect(violations).toEqual([]);
  });

  it('routes all view tools through canonical withholding predicates instead of direct isSensitiveFieldDefinition calls', () => {
    const allowed = new Set([
      'redact.ts',
      'lookupModes.ts',
      'withheldConditions.ts',
    ]);
    const violations = filesIn('view')
      .filter(file => !allowed.has(file.split('/').pop() ?? ''))
      .filter(file =>
        /\bisSensitiveFieldDefinition\b/.test(readFileSync(file, 'utf8')),
      );
    expect(violations).toEqual([]);
  });

  it('reads a registered definition in force, never as declared, which lacks what only its source marks', () => {
    const violations = filesIn('view').filter(file =>
      /\bdefinitions\s*\.get\(/.test(readFileSync(file, 'utf8')),
    );
    expect(violations).toEqual([]);
  });

  it('routes all confirmed write tools through defineConfirmedTool instead of direct ConfirmationSnapshotStore instantiation', () => {
    const allFiles = ['core', 'client', 'registry', 'view'].flatMap(filesIn);
    const violations = allFiles
      .filter(file => !file.endsWith('/core/confirmedTool.ts'))
      .filter(file =>
        /\bnew\s+ConfirmationSnapshotStore\b/.test(readFileSync(file, 'utf8')),
      );
    expect(violations).toEqual([]);
  });
});
