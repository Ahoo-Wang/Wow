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

import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { dirname, join, relative, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';
import {
  scanWireLiteralsApart,
  type WireLiteral,
} from '../scripts/wire-literals.mjs';
import { describe, expect, it } from 'vitest';
// Type-only, so this suite still runs with nothing built — the whole point
// of reading the Wow sources off disk below.
import type { DatasetClient, SnapshotQueryClient } from '@ahoo-wang/wow-client';
import type { ViewSource } from '../src/index.js';

/**
 * Dependency rules from docs/design/README.md, checked on the TypeScript AST so that
 * multi-line, type-only, re-exported and dynamic imports are all seen. A dynamic
 * import counts only where its specifier is constant — a string literal or a
 * template without substitutions; one built from a variable, `import(target)`,
 * is not recorded and would slip past these rules. Layers absent from `src/`
 * pass trivially, so the rules hold from the empty tree on.
 *
 * Freedom from DOM globals in the headless layers is enforced by the compiler:
 * `tsconfig.headless.json` type-checks them without the `DOM` library (see the
 * `test:type` script). This file only checks module boundaries.
 */
const LAYERS = [
  'model',
  'filter',
  'record',
  'analysis',
  'dashboard',
  'capabilities',
  'runtime',
  'store',
  'react',
  'ui',
  'testing',
  'react-router',
] as const;
type Layer = (typeof LAYERS)[number];
type Location = Layer | 'root';

const ALLOWED: Record<Location, readonly Layer[]> = {
  model: [],
  filter: ['model'],
  record: ['model', 'filter'],
  analysis: ['model', 'filter'],
  dashboard: ['model', 'filter'],
  capabilities: ['model', 'filter'],
  runtime: [
    'model',
    'filter',
    'record',
    'analysis',
    'dashboard',
    'capabilities',
    'store',
  ],
  store: ['model'],
  react: [
    'model',
    'filter',
    'record',
    'analysis',
    'dashboard',
    'runtime',
    'store',
  ],
  // Everything but the router adapter, whose peer `/ui` must never load, and
  // `testing`, which is for a host's tests and would ship in `/ui`.
  ui: LAYERS.filter(layer => layer !== 'react-router' && layer !== 'testing'),
  // The in-memory source a host tests against (`/testing`, D65): it answers
  // the contracts the engine reads, and nothing depends on it.
  testing: ['model', 'runtime'],
  // The router port's adapter (`/react-router`, host-integration.md 4.2):
  // React Router read as the port, and nothing depends on it.
  'react-router': ['runtime'],
  root: [
    'model',
    'filter',
    'record',
    'analysis',
    'dashboard',
    'runtime',
    'store',
  ],
};

/**
 * Dependencies that must be type-only imports of one port module: the runtime
 * depends on the `ViewStore` contract, never on a store implementation.
 */
const PORTS: Partial<Record<Location, Partial<Record<Layer, string>>>> = {
  runtime: { store: 'store/ViewStore' },
  testing: { runtime: 'runtime/source' },
  'react-router': { runtime: 'runtime/routes' },
};

/**
 * The modules a port layer may import by value besides: `/testing`'s
 * `admit` is the engine's own admission, run without an engine
 * (host-integration.md 6), `resolveNavigation` the engine's own
 * routing of a way off (host-integration.md 4), and `actionHarness` the
 * engine's own reading of declared actions (host-integration.md 5, 6), with
 * `actionsOver`, what a record's masked fields refuse, so a
 * host's tests run the runtime's own and never a copy of it.
 */
const VALUE_PORTS: Partial<
  Record<Location, Partial<Record<Layer, readonly string[]>>>
> = {
  testing: {
    runtime: [
      'runtime/admission',
      'runtime/routes',
      'runtime/actions',
      'runtime/actionNeeds',
    ],
  },
};

/** Layers (and the root entry) that must stay free of React. */
const HEADLESS: readonly Location[] = [
  'root',
  'model',
  'filter',
  'record',
  'analysis',
  'dashboard',
  'capabilities',
  'runtime',
  'store',
];

/**
 * The folders under `src/ui` and the other folders each may import, one way
 * only (2026-09-27 quality review). The feature folders pointed at each
 * other in circles, each circle a generic helper that lived in a feature
 * folder: the charts took their menu anchor from `analysis/DrillMenu.tsx`
 * and their empty state from `analysis/EmptyResult.tsx` while the analysis
 * folder drew the charts, and the filter band took its focus helpers from
 * `analysis/` and `dashboard/`. A helper two folders share belongs below
 * both — in `kit`, or in the folder that owns it — never in the one that
 * happens to have written it first.
 *
 * Three tiers (todo.md 「ui 根目录拆成三层」, 2026-09-27): `kit` holds the
 * building blocks every feature folder takes (the buttons, popups, the
 * toolbar, focus, the drag vocabulary, the words and the surface) and
 * depends on no feature; the feature folders sit over it; the ui root keeps
 * the entry and the shells (`UI_ROOT`), which compose the folders and which
 * no folder imports.
 *
 * The direction among the features is the order a screen is built in: the
 * pieces a result is drawn with (`record`, `charts`, `sort`, `manage`) at
 * the bottom; the column settings over the table's pins; the filter band
 * over the record's words for an issue, a record action over both; the
 * analysis result over its charts, its filters, its sort and the record
 * view's states; the workbench's blocks over those; the dashboard over what
 * a panel shows and the workbench blocks a panel reuses; the embeds on top.
 * `components` and `lib` (vendored), `theme` and `messages` sit under every
 * folder and import none; `kit` sits over them and under every feature. A
 * folder added under `src/ui` has to be placed here before it can import
 * another.
 */
const UI_FOLDERS: Record<string, readonly string[]> = {
  components: [],
  lib: [],
  theme: [],
  messages: [],
  kit: [],
  record: [],
  charts: [],
  sort: [],
  manage: [],
  columns: ['record'],
  filter: ['record'],
  actions: ['filter', 'record'],
  analysis: ['charts', 'filter', 'record', 'sort'],
  workbench: [
    'actions',
    'analysis',
    'columns',
    'filter',
    'manage',
    'record',
    'sort',
  ],
  dashboard: ['actions', 'analysis', 'charts', 'filter', 'record', 'workbench'],
  embed: ['analysis', 'dashboard', 'filter', 'record', 'workbench'],
};
/** Under every folder: importing one of these is no direction at all. */
const UI_BELOW_ALL: readonly string[] = [
  'components',
  'lib',
  'theme',
  'messages',
];
/** Over `UI_BELOW_ALL`, under every feature folder. */
const UI_KIT = 'kit';
/**
 * What the ui root keeps: the `/ui` entry, the five shells that compose the
 * feature folders into a page (the standalone dataset view, D93, over the
 * data workbench), and the host's own pieces beside the entry (`ViewHost`,
 * its colour mode, the navigation it lists, the datasets' bindings). Nothing
 * under a folder imports one of them.
 */
const UI_ROOT: readonly string[] = [
  'DashboardWorkbench.tsx',
  'DataWorkbench.tsx',
  'DatasetPlaza.tsx',
  'DatasetWorkbench.tsx',
  'EmbeddedDashboard.tsx',
  'EmbeddedView.tsx',
  'QuickAnalysis.tsx',
  'QuickDataset.tsx',
  'QuickTable.tsx',
  'ViewHost.tsx',
  'colorMode.tsx',
  'dashboard.ts',
  'datasetBindings.ts',
  'embed.ts',
  'index.ts',
  'viewNavigation.ts',
  'workbench.ts',
];

const WOW = '@ahoo-wang/wow-client';
/**
 * The Wow wire literals of the source and of the tests, scanned once over one
 * type-checked program of both, in a process of its own (see
 * `scanWireLiteralsApart`): a wire literal is known by its type.
 */
let wireScan: Record<'src' | 'test', WireLiteral[]> | undefined;
function wireScanned(): Record<'src' | 'test', WireLiteral[]> {
  const here = dirname(fileURLToPath(import.meta.url));
  const testFiles = (directory: string): string[] =>
    readdirSync(directory, { withFileTypes: true }).flatMap(entry => {
      const path = join(directory, entry.name);
      if (entry.isDirectory()) return testFiles(path);
      return /\.tsx?$/.test(entry.name) ? [path] : [];
    });
  wireScan ??= scanWireLiteralsApart({
    tsconfig: resolve(here, '../tsconfig.test.json'),
    scopes: {
      src: {
        files: files
          .map(file => file.path)
          .filter(path => relative(src, path) !== join('model', 'wire.ts')),
      },
      test: { files: testFiles(resolve(here)), honourMarker: true },
    },
  }) as Record<'src' | 'test', WireLiteral[]>;
  return wireScan;
}

/** One scan of the source and the tests, apart from coverage: ~3 s here, ~10 s on a CI runner; 35 s inside coverage. */
const WIRE_SCAN_TIMEOUT = 30_000;

const src = resolve(dirname(fileURLToPath(import.meta.url)), '../src');

/**
 * Dependencies that may be imported outside `ui`. Every other runtime or peer
 * dependency declared in package.json is derived as UI-only (`['ui']`), so a
 * new UI dependency or optional peer cannot reach `react` or a headless layer
 * without being listed here explicitly.
 */
const HEADLESS_DEPENDENCIES: Record<string, readonly Location[]> = {
  [WOW]: [
    'root',
    'model',
    'filter',
    'record',
    'analysis',
    'capabilities',
    'runtime',
    'react',
    'ui',
    'testing',
  ],
  culori: ['analysis', 'ui'],
  dayjs: ['filter', 'record', 'analysis', 'runtime', 'ui', 'testing'],
  dequal: ['runtime'],
  // MongoDB's query semantics, which the in-memory source answers with.
  mingo: ['testing'],
  // The adapter is a hook: React, and the router it adapts, there alone.
  react: ['react', 'ui', 'react-router'],
  'react-dom': ['react', 'ui'],
  'react-router': ['react-router'],
};

const manifest = JSON.parse(
  readFileSync(resolve(src, '../package.json'), 'utf8'),
) as {
  name: string;
  dependencies?: Record<string, string>;
  peerDependencies?: Record<string, string>;
};

const SELF = manifest.name;

/** Third-party packages and the only locations allowed to import them. */
const THIRD_PARTY: Record<string, readonly Location[]> = Object.fromEntries([
  ...Object.keys(manifest.dependencies ?? {}).map(
    name => [name, HEADLESS_DEPENDENCIES[name] ?? ['ui']] as const,
  ),
  // Peers default to UI-only too; React, wow-client, mingo and react-router are listed above.
  ...Object.keys(manifest.peerDependencies ?? {}).map(
    name => [name, HEADLESS_DEPENDENCIES[name] ?? ['ui']] as const,
  ),
]);

interface Import {
  specifier: string;
  typeOnly: boolean;
  /** Named bindings as declared by the exporting module (aliases resolved). */
  names: string[];
  namespace: boolean;
}

interface SourceFile {
  path: string;
  location: Location;
  imports: Import[];
  hasJsx: boolean;
}

function walk(directory: string): string[] {
  if (!existsSync(directory)) return [];
  return readdirSync(directory, { withFileTypes: true }).flatMap(entry => {
    const path = join(directory, entry.name);
    if (entry.isDirectory()) return walk(path);
    return /\.(ts|tsx)$/.test(entry.name) && !/\.(test|d)\./.test(entry.name)
      ? [path]
      : [];
  });
}

const parsedSources = new Map<string, ts.SourceFile>();
function parse(path: string): ts.SourceFile {
  let cached = parsedSources.get(path);
  if (!cached) {
    cached = ts.createSourceFile(
      path,
      readFileSync(path, 'utf8'),
      ts.ScriptTarget.Latest,
      true,
      path.endsWith('.tsx') ? ts.ScriptKind.TSX : ts.ScriptKind.TS,
    );
    parsedSources.set(path, cached);
  }
  return cached;
}

/** The source file a relative module specifier names, `.js` read as `.ts`. */
function sourceOf(from: string, specifier: string): string {
  const base = resolve(dirname(from), specifier.replace(/\.js$/, ''));
  const found = [`${base}.ts`, `${base}.tsx`, join(base, 'index.ts')].find(
    existsSync,
  );
  if (!found) throw new Error(`${from}: cannot resolve ${specifier}`);
  return found;
}

/** The names a file declares with `export`, not the ones it passes on. */
function declaredExports(path: string): Set<string> {
  const names = new Set<string>();
  for (const statement of parse(path).statements) {
    const exported =
      ts.canHaveModifiers(statement) &&
      ts
        .getModifiers(statement)
        ?.some(modifier => modifier.kind === ts.SyntaxKind.ExportKeyword);
    if (!exported) continue;
    if (ts.isVariableStatement(statement)) {
      for (const declaration of statement.declarationList.declarations)
        if (ts.isIdentifier(declaration.name)) names.add(declaration.name.text);
    } else if (
      (ts.isFunctionDeclaration(statement) ||
        ts.isClassDeclaration(statement) ||
        ts.isInterfaceDeclaration(statement) ||
        ts.isTypeAliasDeclaration(statement) ||
        ts.isEnumDeclaration(statement)) &&
      statement.name
    ) {
      names.add(statement.name.text);
    }
  }
  return names;
}

function locationOf(path: string): Location {
  const [first] = relative(src, path).split(sep);
  return (LAYERS as readonly string[]).includes(first)
    ? (first as Layer)
    : 'root';
}

function importsOf(file: ts.SourceFile): Import[] {
  const imports: Import[] = [];
  const visit = (node: ts.Node) => {
    if (
      ts.isImportDeclaration(node) &&
      ts.isStringLiteral(node.moduleSpecifier)
    ) {
      const clause = node.importClause;
      const bindings = clause?.namedBindings;
      const named =
        bindings && ts.isNamedImports(bindings) ? bindings.elements : [];
      imports.push({
        specifier: node.moduleSpecifier.text,
        // A default import is a value binding, so a mixed
        // `import helper, { type T } from ...` is not type-only.
        typeOnly:
          clause?.isTypeOnly === true ||
          (clause?.name === undefined &&
            named.length > 0 &&
            named.every(element => element.isTypeOnly)),
        names: named.map(
          element => (element.propertyName ?? element.name).text,
        ),
        namespace: bindings !== undefined && ts.isNamespaceImport(bindings),
      });
    } else if (
      ts.isExportDeclaration(node) &&
      node.moduleSpecifier &&
      ts.isStringLiteral(node.moduleSpecifier)
    ) {
      const named =
        node.exportClause && ts.isNamedExports(node.exportClause)
          ? node.exportClause.elements
          : [];
      imports.push({
        specifier: node.moduleSpecifier.text,
        typeOnly:
          node.isTypeOnly ||
          (named.length > 0 && named.every(element => element.isTypeOnly)),
        names: named.map(
          element => (element.propertyName ?? element.name).text,
        ),
        namespace: named.length === 0,
      });
    } else if (
      ts.isCallExpression(node) &&
      node.expression.kind === ts.SyntaxKind.ImportKeyword &&
      node.arguments[0] &&
      // A template without substitutions is a constant specifier too.
      (ts.isStringLiteral(node.arguments[0]) ||
        ts.isNoSubstitutionTemplateLiteral(node.arguments[0]))
    ) {
      imports.push({
        specifier: node.arguments[0].text,
        typeOnly: false,
        names: [],
        namespace: true,
      });
    } else if (
      // `type T = import('./x').Y` is an ImportTypeNode, not a call.
      ts.isImportTypeNode(node) &&
      ts.isLiteralTypeNode(node.argument) &&
      ts.isStringLiteral(node.argument.literal)
    ) {
      const qualifier = node.qualifier;
      imports.push({
        specifier: node.argument.literal.text,
        typeOnly: true,
        names: qualifier && ts.isIdentifier(qualifier) ? [qualifier.text] : [],
        namespace: qualifier === undefined,
      });
    }
    ts.forEachChild(node, visit);
  };
  visit(file);
  return imports;
}

/**
 * Package entries map onto layers, so a self-reference such as
 * `@ahoo-wang/wow-view-engine/ui` is resolved like an internal import
 * instead of passing as an unknown external module.
 */
const SELF_ENTRIES: Record<string, string> = {
  '.': 'index.ts',
  './react': 'react',
  './react/surface-host': 'react',
  './spi': 'spi.ts',
  './ui': 'ui',
  './ui/embed': 'ui',
  './ui/workbench': 'ui',
  './ui/dashboard': 'ui',
  './testing': 'testing',
  './react-router': 'react-router',
};

function targetOf(from: SourceFile, specifier: string): string | null {
  if (specifier.startsWith('.'))
    return relative(src, resolve(dirname(from.path), specifier));
  if (specifier.startsWith('@/')) return specifier.slice(2);
  if (specifier === SELF || specifier.startsWith(`${SELF}/`)) {
    const entry = specifier === SELF ? '.' : `.${specifier.slice(SELF.length)}`;
    // An unknown entry resolves to the root, where the strictest rules apply.
    return SELF_ENTRIES[entry] ?? 'index.ts';
  }
  return null;
}

function targetLocation(from: SourceFile, specifier: string): Location | null {
  const target = targetOf(from, specifier);
  return target === null ? null : locationOf(join(src, target));
}

function isPort(from: SourceFile, specifier: string, port: string): boolean {
  const target = targetOf(from, specifier);
  return target !== null && target.replace(/\.(ts|js)$/, '') === port;
}

function containsJsx(node: ts.Node): boolean {
  if (
    ts.isJsxElement(node) ||
    ts.isJsxSelfClosingElement(node) ||
    ts.isJsxFragment(node)
  )
    return true;
  return ts.forEachChild(node, containsJsx) === true;
}

const files: SourceFile[] = walk(src).map(path => {
  const file = parse(path);
  return {
    path,
    location: locationOf(path),
    imports: importsOf(file),
    hasJsx: containsJsx(file),
  };
});
const at = (location: Location) =>
  files.filter(file => file.location === location);
const describePath = (file: SourceFile) => relative(src, file.path);
const LOCATIONS: readonly Location[] = ['root', ...LAYERS];

describe('architecture', () => {
  // Registry popups portal to document.body, out of the surface that holds
  // the theme tokens; ui/kit/popups.tsx carries the theme out with them. A file
  // that reaches a popup module another way renders its contents with no
  // theme, a transparent menu over the table, and nothing else notices. So
  // the rule is read off the import records rather than the source text: a
  // namespace import, `export *`, a re-export, a dynamic import and a `.ts`
  // file all count. Only a type-only import, which renders nothing, is free.
  it('takes every popup content from ui/kit/popups.tsx, not from the registry', () => {
    const modules = [
      'alert-dialog',
      'combobox',
      'dialog',
      'dropdown-menu',
      'popover',
      'select',
      'tooltip',
    ].map(name => join('ui', 'components', name));
    const contents = new Set([
      'AlertDialogContent',
      'ComboboxContent',
      'DialogContent',
      'DropdownMenuContent',
      'PopoverContent',
      'SelectContent',
      'TooltipContent',
    ]);
    const exempt = (file: SourceFile) =>
      /^ui\/(components|lib)\//.test(describePath(file)) ||
      describePath(file) === join('ui', 'kit', 'popups.tsx');
    const violations = files
      .filter(file => !exempt(file))
      .flatMap(file =>
        file.imports
          .filter(entry => {
            const target = targetOf(file, entry.specifier)?.replace(
              /\.(tsx?|js)$/,
              '',
            );
            return (
              !entry.typeOnly &&
              target !== undefined &&
              modules.includes(target) &&
              (entry.namespace || entry.names.some(name => contents.has(name)))
            );
          })
          .map(entry => `${describePath(file)} -> ${entry.specifier}`),
      );
    expect(violations).toEqual([]);
  });

  /**
   * The shell of a workbench is assembled once, in `react/useWorkbench.ts`.
   *
   * Three workbenches each wired list + open + manager + leave guard by hand,
   * and every rule that lives in the order of those calls — the kind it
   * refuses, the pin it releases, the write it settles on the way out — was
   * retold three times and drifted. A workbench that reaches for one of them
   * directly is rebuilding the assembly, so the import is the rule: whatever
   * else it needs, the shell comes from `useWorkbench`.
   */
  it('assembles the workbenches through useWorkbench alone', () => {
    const assembly = [
      'useViewList',
      'useOpenView',
      'useViewManager',
      'useLeaveGuard',
    ];
    const violations = files
      .filter(
        file =>
          file.location === 'ui' && /Workbench\.tsx$/.test(describePath(file)),
      )
      .flatMap(file =>
        file.imports.flatMap(entry =>
          entry.names
            .filter(name => assembly.includes(name))
            .map(name => `${describePath(file)} imports ${name}`),
        ),
      );
    expect(violations).toEqual([]);
  });

  it('has a root entry', () => {
    expect(existsSync(join(src, 'index.ts'))).toBe(true);
  });

  // An entry names every public export (D64). While the entries re-exported
  // whole modules, every `export` a file wrote for its neighbours became a
  // promise to every host — the first review found fifteen names nobody
  // called, documented or tested. So no entry, and no index an entry
  // re-exports through, may carry `export *` or `export * as`: a name reaches
  // the public surface only by a line that writes it. A module an entry takes
  // a name from that it does not declare itself — a barrel — is held to the
  // same rule, since what it passes on is public too; one the entry only
  // takes its own declarations from (`filter/kinds/index.ts` for the built-in
  // registry) is an ordinary file.
  it('names every export of an entry, with no export *', () => {
    const entries = [
      'index.ts',
      'spi.ts',
      join('ui', 'index.ts'),
      join('ui', 'embed.ts'),
      join('ui', 'workbench.ts'),
      join('ui', 'dashboard.ts'),
      join('react', 'index.ts'),
      join('react', 'surface-host.ts'),
      join('react', 'surfaceHost.ts'),
      join('testing', 'index.ts'),
      join('react-router', 'index.ts'),
    ];
    const seen = new Set<string>();
    const violations: string[] = [];
    const read = (path: string) => {
      if (seen.has(path)) return;
      seen.add(path);
      for (const statement of parse(path).statements) {
        if (!ts.isExportDeclaration(statement)) continue;
        const clause = statement.exportClause;
        if (!clause || ts.isNamespaceExport(clause))
          violations.push(`${relative(src, path)}: ${statement.getText()}`);
        const specifier = statement.moduleSpecifier;
        if (!clause || !specifier || !ts.isStringLiteral(specifier)) continue;
        const target = sourceOf(path, specifier.text);
        const own = declaredExports(target);
        if (
          ts.isNamedExports(clause) &&
          clause.elements.some(
            element => !own.has((element.propertyName ?? element.name).text),
          )
        )
          read(target);
      }
    };
    entries.forEach(entry => read(join(src, entry)));
    expect(violations).toEqual([]);
  });

  /**
   * `/react/surface-host` is what a host shell mounts before any view is
   * open (#11538): the contexts and hooks a surface registers through. It
   * names the engine's types and runs none of its code, so that shell pays
   * for React alone; one value import here brings the engine with it.
   */
  it('keeps the surface host entry free of every runtime import but react', () => {
    const facade = files.filter(
      file => describePath(file) === join('react', 'surface-host.ts'),
    );
    expect(facade).toHaveLength(1);
    const facadeRuntime = facade.flatMap(file =>
      file.imports
        .filter(({ typeOnly }) => !typeOnly)
        .map(({ specifier }) => specifier),
    );
    expect(facadeRuntime).toEqual(['./surfaceHost.js']);

    const impl = files.filter(
      file => describePath(file) === join('react', 'surfaceHost.ts'),
    );
    expect(impl).toHaveLength(1);
    const implRuntime = impl.flatMap(file =>
      file.imports
        .filter(({ typeOnly }) => !typeOnly)
        .map(({ specifier }) => specifier),
    );
    expect(implRuntime).toEqual(['react']);
  });

  it('places every source file in a known layer or at the root', () => {
    const misplaced = at('root')
      .map(describePath)
      .filter(path => path.includes(sep));
    expect(misplaced).toEqual([]);
  });

  it.each(LOCATIONS)(
    '%s imports only the layers it is allowed to',
    location => {
      const violations = at(location).flatMap(file =>
        file.imports
          .filter(({ specifier }) => {
            const target = targetLocation(file, specifier);
            return (
              target !== null &&
              target !== location &&
              !(ALLOWED[location] as readonly string[]).includes(target)
            );
          })
          .map(({ specifier }) => `${describePath(file)} -> ${specifier}`),
      );
      expect(violations).toEqual([]);
    },
  );

  /**
   * How one value reads (`runtime/reading`) is shared by `/ui` and by what
   * writes a file with no surface, so it brings neither the runtime nor the
   * kernels along: the model, the filter kernel's reading of a time, and the
   * port a reference's name is read through, as a type.
   */
  it('keeps the readings of a value off the runtime around them', () => {
    const folder = join(src, 'runtime', 'reading');
    const readings = files.filter(file => dirname(file.path) === folder);
    expect(readings).not.toEqual([]);
    const violations = readings.flatMap(file =>
      file.imports
        .filter(({ specifier }) => specifier.startsWith('.'))
        .filter(({ specifier, typeOnly }) => {
          const path = sourceOf(file.path, specifier);
          return !(
            dirname(path) === folder ||
            ['model', 'filter'].includes(locationOf(path)) ||
            (typeOnly && path === join(src, 'runtime', 'referenceLabels.ts'))
          );
        })
        .map(({ specifier }) => `${describePath(file)} -> ${specifier}`),
    );
    expect(violations).toEqual([]);
  });

  /**
   * 文件夹内无值环 (R2-94): the files of one folder import each other by
   * value one way only. A circle of value imports inside a folder works
   * until the evaluation order turns on it — a binding read during module
   * evaluation is still in its temporal dead zone — and it means no file of
   * the circle can be read, tested or moved without the others: each one
   * was a helper living in the file that happened to use it first. A helper
   * two files share goes into a leaf file beside them. A type-only import
   * evaluates nothing and is free; a dynamic `import()` counts like a static
   * one.
   *
   * `ALLOWED_FOLDER_CYCLES` is where a circle that is genuinely needed would
   * be written down, one entry per circle with the reason beside it, as the
   * cycle's files sorted and joined by ` <-> `. It is empty, and should stay
   * so.
   */
  it('has no value-import cycle within a folder', () => {
    const ALLOWED_FOLDER_CYCLES: readonly string[] = [];
    const byPath = new Map(files.map(file => [file.path, file]));
    const resolveSource = (from: SourceFile, specifier: string) => {
      const target = targetOf(from, specifier);
      if (target === null) return null;
      const base = join(src, target.replace(/\.(tsx?|js)$/, ''));
      return (
        [`${base}.ts`, `${base}.tsx`, join(base, 'index.ts')].find(path =>
          byPath.has(path),
        ) ?? null
      );
    };
    const edges = new Map(
      files.map(file => [
        file.path,
        file.imports
          .filter(({ typeOnly }) => !typeOnly)
          .map(({ specifier }) => resolveSource(file, specifier))
          .filter(
            (target): target is string =>
              target !== null && dirname(target) === dirname(file.path),
          ),
      ]),
    );
    // Tarjan's strongly connected components: every component of more than
    // one file, or a file importing itself, is a circle.
    const index = new Map<string, number>();
    const low = new Map<string, number>();
    const stack: string[] = [];
    const cycles: string[] = [];
    const connect = (path: string) => {
      index.set(path, index.size);
      low.set(path, index.get(path)!);
      stack.push(path);
      for (const next of edges.get(path) ?? []) {
        if (!index.has(next)) {
          connect(next);
          low.set(path, Math.min(low.get(path)!, low.get(next)!));
        } else if (stack.includes(next)) {
          low.set(path, Math.min(low.get(path)!, index.get(next)!));
        }
      }
      if (low.get(path) !== index.get(path)) return;
      const component: string[] = [];
      let member: string;
      do {
        member = stack.pop()!;
        component.push(member);
      } while (member !== path);
      if (component.length > 1 || edges.get(path)!.includes(path))
        cycles.push(
          component
            .map(file => relative(src, file))
            .sort()
            .join(' <-> '),
        );
    };
    for (const file of files) if (!index.has(file.path)) connect(file.path);
    expect(
      cycles.filter(cycle => !ALLOWED_FOLDER_CYCLES.includes(cycle)).sort(),
    ).toEqual([]);
  });

  describe('ui folders', () => {
    /** The folder under `src/ui` a path is in; `null` at the ui root or outside `ui`. */
    const folderOf = (path: string): string | null => {
      const [layer, folder, ...rest] = path.split(sep);
      return layer === 'ui' && rest.length > 0 ? folder : null;
    };
    const atUiRoot = (path: string): boolean => {
      const [layer, ...rest] = path.split(sep);
      return layer === 'ui' && rest.length === 1;
    };
    const imports = at('ui').flatMap(file =>
      file.imports.flatMap(({ specifier }) => {
        const from = folderOf(describePath(file));
        const target = targetOf(file, specifier);
        const to = target === null ? null : folderOf(target);
        return from !== null && to !== null && from !== to
          ? [{ from, to, entry: `${describePath(file)} -> ${specifier}` }]
          : [];
      }),
    );

    it('places every folder under src/ui in the table', () => {
      const folders = readdirSync(join(src, 'ui'), { withFileTypes: true })
        .filter(entry => entry.isDirectory())
        .map(entry => entry.name);
      expect(folders.filter(folder => !(folder in UI_FOLDERS))).toEqual([]);
    });

    it('imports another folder only down the table', () => {
      const violations = imports
        .filter(
          ({ from, to }) =>
            !UI_BELOW_ALL.includes(to) &&
            !(to === UI_KIT && !UI_BELOW_ALL.includes(from)) &&
            !UI_FOLDERS[from]?.includes(to),
        )
        .map(({ entry }) => entry);
      expect(violations).toEqual([]);
    });

    it('keeps only the entry and the shells at the ui root', () => {
      const found = readdirSync(join(src, 'ui'), { withFileTypes: true })
        .filter(entry => entry.isFile())
        .map(entry => entry.name)
        .sort();
      expect(found).toEqual([...UI_ROOT].sort());
    });

    // The root composes the folders; a folder that imported it back would
    // be the two-way dependency the three tiers took apart.
    it('lets nobody but the entry and the shells import the ui root', () => {
      const violations = at('ui')
        .filter(file => folderOf(describePath(file)) !== null)
        .flatMap(file =>
          file.imports
            .filter(({ specifier }) => {
              const target = targetOf(file, specifier);
              return target !== null && atUiRoot(target);
            })
            .map(({ specifier }) => `${describePath(file)} -> ${specifier}`),
        );
      expect(violations).toEqual([]);
    });

    it('places every folder under src/ui in the table', () => {
      const folders = readdirSync(join(src, 'ui'), { withFileTypes: true })
        .filter(entry => entry.isDirectory())
        .map(entry => entry.name);
      expect(folders.filter(folder => !(folder in UI_FOLDERS))).toEqual([]);
    });

    it('imports another folder only down the table', () => {
      const violations = imports
        .filter(
          ({ from, to }) =>
            !UI_BELOW_ALL.includes(to) &&
            !(to === UI_KIT && !UI_BELOW_ALL.includes(from)) &&
            !UI_FOLDERS[from]?.includes(to),
        )
        .map(({ entry }) => entry);
      expect(violations).toEqual([]);
    });

    it('keeps only the entry and the shells at the ui root', () => {
      const found = readdirSync(join(src, 'ui'), { withFileTypes: true })
        .filter(entry => entry.isFile())
        .map(entry => entry.name)
        .sort();
      expect(found).toEqual([...UI_ROOT].sort());
    });

    // The root composes the folders; a folder that imported it back would
    // be the two-way dependency the three tiers took apart.
    it('lets nobody but the entry and the shells import the ui root', () => {
      const violations = LAYERS.filter(layer => layer !== 'ui')
        .flatMap(layer => at(layer))
        .concat(at('ui').filter(file => folderOf(describePath(file)) !== null))
        .flatMap(file =>
          file.imports
            .filter(({ specifier }) => {
              const target = targetOf(file, specifier);
              return (
                target !== null &&
                atUiRoot(target) &&
                !target.startsWith(join('ui', 'index'))
              );
            })
            .map(({ specifier }) => `${describePath(file)} -> ${specifier}`),
        );
      expect(violations).toEqual([]);
    });

    // The table is what the two rules above read, so a cycle written into
    // it would pass them both: the table itself is held to one direction.
    it('has no cycle in the table', () => {
      const cycles: string[] = [];
      const visit = (folder: string, path: readonly string[]) => {
        for (const next of UI_FOLDERS[folder] ?? []) {
          if (path.includes(next))
            cycles.push([...path.slice(path.indexOf(next)), next].join(' -> '));
          else visit(next, [...path, next]);
        }
      };
      for (const folder of Object.keys(UI_FOLDERS)) visit(folder, [folder]);
      expect([...new Set(cycles)]).toEqual([]);
    });
  });

  it.each(
    Object.entries(PORTS).flatMap(([from, ports]) =>
      Object.entries(ports ?? {}).map(
        ([target, port]) => [from as Location, target as Layer, port] as const,
      ),
    ),
  )(
    '%s depends on %s only through type-only imports of %s',
    (from, target, port) => {
      const violations = at(from).flatMap(file =>
        file.imports
          .filter(
            ({ specifier, typeOnly }) =>
              targetLocation(file, specifier) === target &&
              !(typeOnly && isPort(file, specifier, port)) &&
              !(VALUE_PORTS[from]?.[target] ?? []).some(value =>
                isPort(file, specifier, value),
              ),
          )
          .map(({ specifier }) => `${describePath(file)} -> ${specifier}`),
      );
      expect(violations).toEqual([]);
    },
  );

  it.each(HEADLESS)('%s is free of React', location => {
    const violations = at(location).flatMap(file =>
      file.imports
        .filter(
          ({ specifier }) =>
            /^react(-dom)?(\/|$)/.test(specifier) ||
            ['react', 'ui'].includes(targetLocation(file, specifier) ?? ''),
        )
        .map(({ specifier }) => `${describePath(file)} -> ${specifier}`),
    );
    expect(violations).toEqual([]);
  });

  it.each(HEADLESS)('%s contains no JSX', location => {
    // `jsx: react-jsx` injects an implicit `react/jsx-runtime` import that no
    // specifier check can see, so JSX itself is a React dependency here.
    const violations = at(location)
      .filter(file => file.path.endsWith('.tsx') || file.hasJsx)
      .map(describePath);
    expect(violations).toEqual([]);
  });

  it('lists only declared dependencies as headless-capable', () => {
    const declared = new Set([
      ...Object.keys(manifest.dependencies ?? {}),
      ...Object.keys(manifest.peerDependencies ?? {}),
    ]);
    expect(
      Object.keys(HEADLESS_DEPENDENCIES).filter(name => !declared.has(name)),
    ).toEqual([]);
  });

  /**
   * The mirror of the rule below it. A dependency nothing imports is still
   * installed by everyone who installs this package, and the ones that
   * accumulate here are the ones a plan named before the code needed them —
   * `@tanstack/react-table` sat in the manifest while the design said, in
   * as many words, that the table does not use it yet.
   */
  it('declares only packages something imports', () => {
    const imported = new Set(
      files.flatMap(file => file.imports.map(({ specifier }) => specifier)),
    );
    const used = (name: string) =>
      [...imported].some(
        specifier => specifier === name || specifier.startsWith(`${name}/`),
      );

    expect(
      Object.keys(manifest.dependencies ?? {}).filter(name => !used(name)),
    ).toEqual([]);
  });

  it('imports only packages this manifest declares', () => {
    // An undeclared bare specifier may still resolve through the workspace
    // root or a transitive dependency, and would then escape every rule below.
    const declared = Object.keys(THIRD_PARTY);
    const violations = files.flatMap(file =>
      file.imports
        .map(({ specifier }) => specifier)
        .filter(
          specifier =>
            !specifier.startsWith('.') &&
            !specifier.startsWith('@/') &&
            !specifier.startsWith('node:') &&
            specifier !== SELF &&
            !specifier.startsWith(`${SELF}/`) &&
            !declared.some(
              name => specifier === name || specifier.startsWith(`${name}/`),
            ),
        )
        .map(specifier => `${describePath(file)} -> ${specifier}`),
    );
    expect(violations).toEqual([]);
  });

  it.each(Object.entries(THIRD_PARTY))(
    '%s is imported only from its designated layers',
    (name, locations) => {
      const violations = files
        .filter(
          file =>
            !(locations as readonly string[]).includes(file.location) &&
            file.imports.some(
              ({ specifier }) =>
                specifier === name || specifier.startsWith(`${name}/`),
            ),
        )
        .map(describePath);
      expect(violations).toEqual([]);
    },
  );

  describe('Wow protocol', () => {
    it('imports Wow only from its DSL entry', () => {
      // The engine speaks the query language alone except for the explicitly
      // named integration modules below (D623/D624):
      // - `runtime/requestId.ts`: `newRequestId` (UUIDv7 alignment).
      // - `runtime/settleAction.ts`: `mayHaveCommitted` from `/errors` (zero HTTP code).
      // - `capabilities/match.ts`: `resolveModelField` from `/spi` (zero HTTP code).
      // - Dataset directory cache, view-store capabilities probe,
      //   `createWowViewApp`, and `QuickAnalysis` / `useQuickDataset`: use the
      //   L0 `DatasetClient` contract from `@ahoo-wang/wow-client`.
      const allowedRootFiles = new Set([
        join('runtime', 'datasetCatalogCache.ts'),
        join('runtime', 'viewStoreCapabilities.ts'),
        join('ui', 'QuickAnalysis.tsx'),
        join('ui', 'embed', 'useQuickDataset.ts'),
        join('ui', 'workbench', 'viewApp.ts'),
      ]);
      const requestIds = (file: SourceFile, entry: Import) =>
        relative(src, file.path) === join('runtime', 'requestId.ts') &&
        entry.specifier === WOW &&
        !entry.namespace &&
        entry.names.length === 1 &&
        entry.names[0] === 'newRequestId';
      const actionOutcome = (file: SourceFile, entry: Import) =>
        relative(src, file.path) === join('runtime', 'settleAction.ts') &&
        entry.specifier === `${WOW}/errors` &&
        !entry.namespace &&
        entry.names.length === 1 &&
        entry.names[0] === 'mayHaveCommitted';
      const fieldLookup = (file: SourceFile, entry: Import) =>
        relative(src, file.path) === join('capabilities', 'match.ts') &&
        entry.specifier === `${WOW}/spi` &&
        !entry.namespace &&
        entry.names.length === 1 &&
        entry.names[0] === 'resolveModelField';
      const datasetIntegration = (file: SourceFile, entry: Import) =>
        allowedRootFiles.has(relative(src, file.path)) &&
        entry.specifier === WOW &&
        !entry.namespace;
      const violations = files.flatMap(file =>
        file.imports
          .filter(
            entry =>
              entry.specifier.startsWith(WOW) &&
              entry.specifier !== `${WOW}/dsl` &&
              !requestIds(file, entry) &&
              !actionOutcome(file, entry) &&
              !fieldLookup(file, entry) &&
              !datasetIntegration(file, entry),
          )
          .map(({ specifier }) => `${describePath(file)} -> ${specifier}`),
      );
      expect(violations).toEqual([]);
    });

    it(
      'reads every Wow wire value from model/wire.ts, never as a literal',
      { timeout: WIRE_SCAN_TIMEOUT },
      () => {
        // D353 ⑥: a value Wow puts on the wire is read off wow-client's tables
        // (through `model/wire.ts`), so when Wow respells its
        // values (D352) they change in wow-client alone. The set is read off
        // the wow-client sources at test time and follows them.
        const literals = wireScanned().src.map(
          ({ path, value, line }) =>
            `${relative(src, path)}:${line} '${value}'`,
        );
        expect(literals).toEqual([]);
      },
    );

    it(
      'spells no Wow wire value in a test, unless the test is about the spelling',
      { timeout: WIRE_SCAN_TIMEOUT },
      () => {
        // A fixture reads the value off wow-client's tables as a host would, so
        // D352 changes it there; a test whose subject is the spelling itself
        // (plain JSON a store or a host writes) says so with the marker.
        const testDir = resolve(src, '../test');
        const literals = wireScanned().test.map(
          ({ path, value, line }) =>
            `${relative(testDir, path)}:${line} '${value}'`,
        );
        expect(literals).toEqual([]);
      },
    );

    it('takes a wow-client query client as a ViewSource, with no adapter', () => {
      // Type-level, checked by `tsc -p tsconfig.test.json`: the port is
      // wow-client's own shapes (D353), so a generated client and a
      // dataset's client are sources as they are. A change to either side
      // that breaks it fails the type check here, not a host's build.
      interface OrderState {
        id: string;
        amount: number;
      }
      // What `wow-generator` writes for an aggregate: the snapshot client
      // over its state type and its `state.*` paths.
      type OrderSnapshotQueryClient = SnapshotQueryClient<
        OrderState,
        'state.id' | 'state.amount'
      >;
      // Each returns its client as the port, as a host hands it over.
      const generated = (client: OrderSnapshotQueryClient): ViewSource =>
        client;
      const fromDirectory = (datasets: DatasetClient): ViewSource =>
        datasets.dataset('analytics', 'order_wide');
      expect([generated, fromDirectory]).toHaveLength(2);
    });

    it('imports Wow by name so every binding can be checked', () => {
      const violations = files
        .filter(file =>
          file.imports.some(
            ({ specifier, namespace }) =>
              specifier.startsWith(WOW) && namespace,
          ),
        )
        .map(describePath);
      expect(violations).toEqual([]);
    });
  });

  describe('React Compiler hygiene', () => {
    it('never relies on a dead void dependency inside useMemo or useCallback', () => {
      // The React Compiler infers memo dependencies from values genuinely read
      // in the body and drops dead `void x;` statements (#8207). A version or
      // generation counter that must invalidate a memo belongs in the returned
      // value or a helper called with it.
      const violations: string[] = [];
      const unwrap = (expr: ts.Expression): ts.Expression => {
        if (
          ts.isParenthesizedExpression(expr) ||
          ts.isAsExpression(expr) ||
          ts.isNonNullExpression(expr) ||
          ts.isSatisfiesExpression(expr)
        )
          return unwrap(expr.expression);
        return expr;
      };
      const rootIdentifier = (expr: ts.Expression): string | null => {
        const inner = unwrap(expr);
        if (ts.isIdentifier(inner)) return inner.text;
        if (
          ts.isPropertyAccessExpression(inner) ||
          ts.isElementAccessExpression(inner)
        )
          return rootIdentifier(inner.expression);
        return null;
      };
      const hookName = (expr: ts.Expression): string => {
        if (ts.isIdentifier(expr)) return expr.text;
        if (ts.isPropertyAccessExpression(expr)) return expr.name.text;
        return '';
      };
      const isMemoHook = (node: ts.Node): node is ts.CallExpression => {
        if (!ts.isCallExpression(node) || node.arguments.length < 2)
          return false;
        const name = hookName(node.expression);
        return name === 'useMemo' || name === 'useCallback';
      };

      for (const file of files) {
        const source = parse(file.path);
        if (
          !source.text.includes('void') ||
          (!source.text.includes('useMemo') &&
            !source.text.includes('useCallback'))
        )
          continue;
        const scanMemoBody = (
          node: ts.Node,
          depRoots: ReadonlySet<string>,
        ): void => {
          if (isMemoHook(node)) return;
          if (ts.isVoidExpression(node)) {
            const operand = unwrap(node.expression);
            const root = rootIdentifier(operand);
            if (
              root !== null &&
              depRoots.has(root) &&
              (ts.isIdentifier(operand) ||
                ts.isPropertyAccessExpression(operand) ||
                ts.isElementAccessExpression(operand))
            ) {
              const { line } = source.getLineAndCharacterOfPosition(
                node.getStart(source),
              );
              violations.push(
                `${describePath(file)}:${line + 1} (${node.getText(source)})`,
              );
            }
          }
          ts.forEachChild(node, child => scanMemoBody(child, depRoots));
        };
        const visit = (node: ts.Node): void => {
          if (
            isMemoHook(node) &&
            ts.isArrayLiteralExpression(node.arguments[1])
          ) {
            const depRoots = new Set<string>();
            for (const element of node.arguments[1].elements) {
              const root = rootIdentifier(element);
              if (root !== null) depRoots.add(root);
            }
            if (depRoots.size > 0) scanMemoBody(node.arguments[0]!, depRoots);
          }
          ts.forEachChild(node, visit);
        };
        visit(source);
      }
      expect(violations).toEqual([]);
    });
  });
});
