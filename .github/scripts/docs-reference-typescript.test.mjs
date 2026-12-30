/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import {
  existsSync,
  mkdirSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import {
  BEGIN,
  END,
  FROZEN_API_PATH,
  MIRRORED_MODULES,
  TYPESCRIPT_PACKAGES,
  experimentalOf,
  parseSurfaceNames,
  typescriptDeclarations,
  typescriptPackageDeclarations,
  unclassifiedExports,
  unmarkedCounterparts,
  unmarkedExperimentalDependencies,
  unmarkedReportDependencies,
  withExperimental,
} from './docs-reference-typescript.mjs';

const ROOT = fileURLToPath(new URL('../..', import.meta.url));

test('a TypeScript declaration is experimental when its TSDoc carries @experimental, a member by its owner', () => {
  const source = [
    '/** Stable. */',
    'export interface Stable {',
    '  /** A member. */',
    '  value: number;',
    '}',
    '',
    '/**',
    ' * The query.',
    ' *',
    ' * @experimental',
    ' */',
    'export interface AggregationQuery<',
    '  FIELDS extends string = string,',
    '> {',
    '  /** @experimental */',
    '  limit?: number;',
    '}',
    '',
    '/** An operator. */',
    'export enum FilterOperator {',
    '  /** Equal. */',
    "  EQ = 'eq',",
    '  /**',
    '   * An expression.',
    '   *',
    '   * @experimental',
    '   */',
    "  EXPRESSION = 'expression',",
    '}',
    '',
    '/** The client. */',
    'export class Client {',
    '  /** @experimental */',
    '  async aggregate<ROW>(query: unknown): Promise<ROW[]> {',
    '    /** Not a member: a body. */',
    '    const rows = 1;',
    '  }',
    '}',
    '',
    '/** Builders. */',
    'export const expressionFilters = {',
    '  /** @experimental */',
    '  expression<FIELDS extends string>(value: number) {',
    '    return value;',
    '  },',
    '};',
    '',
    '/** @experimental An overload. */',
    'export function use(options: string): void;',
    '/** The other overload. */',
    'export function use(options: number): void;',
    'export function use(options: unknown): void {}',
    '',
    '/** @experimental Async export. */',
    'export async function fetchDraft(): Promise<void> {}',
    '',
    '// @experimental in a line comment marks nothing.',
    'export type Plain = string;',
  ].join('\n');
  assert.deepEqual(
    typescriptDeclarations(source).filter(({ marked }) => marked),
    [
      { name: 'AggregationQuery', kind: 'interface', marked: true },
      { name: 'AggregationQuery.limit', kind: 'property', marked: true },
      { name: 'FilterOperator.EXPRESSION', kind: 'enum member', marked: true },
      { name: 'Client.aggregate', kind: 'method', marked: true },
      { name: 'filter.expression', kind: 'method', marked: true },
      { name: 'use', kind: 'function', marked: true },
      { name: 'fetchDraft', kind: 'function', marked: true },
    ],
  );
  const names = typescriptDeclarations(source).map(({ name }) => name);
  assert.ok(names.includes('Stable.value'));
  assert.ok(names.includes('FilterOperator.EQ'));
  assert.ok(names.includes('Plain'));
  assert.ok(!names.some(name => name.endsWith('.rows')));
});

test('a TypeScript counterpart of an experimental Kotlin declaration of the query API or schema must be marked', () => {
  assert.ok(MIRRORED_MODULES.includes('wow-query'));
  const kotlin = [
    {
      name: 'me.ahoo.wow.api.query.AggregationQuery',
      artifact: 'wow-query-api',
    },
    {
      name: 'me.ahoo.wow.api.query.FilterOperator.EXPRESSION',
      artifact: 'wow-query-api',
    },
    { name: 'me.ahoo.wow.api.query.fields', artifact: 'wow-query-api' },
    {
      name: 'me.ahoo.wow.query.schema.QuerySemanticType',
      artifact: 'wow-query',
    },
    {
      name: 'me.ahoo.wow.query.schema.QueryValueType',
      artifact: 'wow-query',
    },
    // Not a module the TypeScript packages mirror.
    { name: 'me.ahoo.wow.cosec.CoSecIdentity', artifact: 'wow-cosec' },
  ];
  const declarations = [
    { name: 'AggregationQuery', marked: true, entry: 'dsl' },
    { name: 'FilterOperator.EXPRESSION', marked: false, entry: 'dsl' },
    { name: 'FilterOperator.EQ', marked: false, entry: 'dsl' },
    { name: 'QuerySemanticType', marked: false, entry: 'dsl' },
    { name: 'QueryValueType', marked: true, entry: 'dsl' },
    { name: 'CoSecIdentity', marked: false, entry: 'root' },
  ];
  assert.deepEqual(
    unmarkedCounterparts(kotlin, declarations).map(({ name }) => name),
    ['FilterOperator.EXPRESSION', 'QuerySemanticType'],
  );
});

test('every published TypeScript package with a surface list is covered by TYPESCRIPT_PACKAGES', () => {
  const dirsWithSurfaces = readdirSync(join(ROOT, 'typescript'), {
    withFileTypes: true,
  })
    .filter(
      entry =>
        entry.isDirectory() &&
        existsSync(join(ROOT, 'typescript', entry.name, 'test/surface')) &&
        readdirSync(join(ROOT, 'typescript', entry.name, 'test/surface')).some(
          file => file.endsWith('.txt'),
        ),
    )
    .map(entry => `typescript/${entry.name}`)
    .sort();
  assert.deepEqual(
    TYPESCRIPT_PACKAGES.map(({ dir }) => dir).sort(),
    dirsWithSurfaces,
  );
});

test('a public name neither marked @experimental nor listed frozen fails classification', () => {
  const read = path => {
    if (path.endsWith('test/surface/root.txt')) {
      return [
        '# @ahoo-wang/wow-generator — from src/index.ts.',
        'value CodeGenerator',
        'value UnmarkedHelper',
        'type  FrozenConfig',
      ].join('\n');
    }
    return '';
  };
  assert.deepEqual(
    [...parseSurfaceNames(read('test/surface/root.txt'))].sort(),
    ['CodeGenerator', 'FrozenConfig', 'UnmarkedHelper'],
  );
  const packages = [
    { name: '@ahoo-wang/wow-generator', dir: 'typescript/wow-generator' },
  ];
  const declarations = [
    {
      name: 'CodeGenerator',
      kind: 'class',
      marked: true,
      entry: '@ahoo-wang/wow-generator',
      entries: ['@ahoo-wang/wow-generator'],
    },
    {
      name: 'FrozenConfig',
      kind: 'interface',
      marked: true,
      entry: '@ahoo-wang/wow-generator',
      entries: ['@ahoo-wang/wow-generator'],
    },
    {
      name: 'UnmarkedHelper',
      kind: 'function',
      marked: false,
      entry: '@ahoo-wang/wow-generator',
      entries: ['@ahoo-wang/wow-generator'],
    },
  ];
  const frozen = {
    packages: [],
    entries: {
      '@ahoo-wang/wow-generator': ['FrozenConfig', 'RemovedExport'],
    },
  };
  assert.deepEqual(
    unclassifiedExports(ROOT, read, declarations, frozen, packages),
    [
      {
        entry: '@ahoo-wang/wow-generator',
        name: 'FrozenConfig',
        reason: 'marked-but-frozen',
      },
      {
        entry: '@ahoo-wang/wow-generator',
        name: 'RemovedExport',
        reason: 'unknown-frozen',
      },
      {
        entry: '@ahoo-wang/wow-generator',
        name: 'UnmarkedHelper',
        reason: 'unclassified',
      },
    ],
  );
});

test('an experimental entry of a frozen package must be marked whole, and its other entries not at all', t => {
  const PKG = '@ahoo-wang/wow-client';
  const root = mkdtempSync(join(tmpdir(), 'wow-surface-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  mkdirSync(join(root, 'client/test/surface'), { recursive: true });
  const surface = (stem, ...lines) =>
    writeFileSync(
      join(root, `client/test/surface/${stem}.txt`),
      lines.join('\n'),
    );
  surface(
    'root',
    `# ${PKG} — from src/index.ts.`,
    'value CommandClient',
    'value Leaked',
  );
  surface(
    'spi',
    `# ${PKG}/spi — from src/spi.ts.`,
    'type  FieldLookup',
    'value fieldLookupOf',
  );
  const read = path => readFileSync(join(root, path), 'utf8');
  const packages = [{ name: PKG, dir: 'client' }];
  const declared = (name, marked, entries) => ({
    name,
    kind: 'function',
    marked,
    entry: entries[0],
    entries,
  });
  const frozen = {
    packages: [PKG],
    experimentalEntries: [`${PKG}/spi`, `${PKG}/gone`],
    // Listing a name frozen does not excuse it in an experimental entry.
    entries: { [`${PKG}/spi`]: ['FieldLookup'] },
  };
  const declarations = [
    declared('CommandClient', false, [PKG]),
    declared('Leaked', true, [PKG]),
    declared('FieldLookup', false, [`${PKG}/spi`]),
    declared('fieldLookupOf', true, [`${PKG}/spi`]),
  ];
  assert.deepEqual(
    unclassifiedExports(root, read, declarations, frozen, packages),
    [
      { entry: PKG, name: 'Leaked', reason: 'marked-but-frozen' },
      {
        entry: `${PKG}/gone`,
        name: '*',
        reason: 'unknown-experimental-entry',
      },
      { entry: `${PKG}/spi`, name: 'FieldLookup', reason: 'unclassified' },
    ],
  );
  // Without the entry named, the package is frozen whole and says nothing of
  // an unmarked helper.
  assert.deepEqual(
    unclassifiedExports(
      root,
      read,
      [declared('FieldLookup', false, [`${PKG}/spi`])],
      { packages: [PKG] },
      packages,
    ),
    [],
  );
});

test('a frozen declaration cannot reference an @experimental type of its own entry', () => {
  const markedByEntry = new Map([
    [
      '@ahoo-wang/wow-view-engine',
      new Set([
        'DraftOptions',
        'Text',
        'FrozenWithMarkedMember.draft',
        'MarkedConsumer',
      ]),
    ],
  ]);
  const report = [
    '```ts',
    '// @public',
    'export interface DraftOptions {',
    '    limit: number;',
    '}',
    '',
    '// @public',
    'interface Text_2 {',
    '    key: string;',
    '}',
    'export { Text_2 as Text }',
    '',
    'type HiddenWrapper = DraftOptions;',
    '',
    '// @public',
    'export function frozenFn(options: DraftOptions): void;',
    '',
    '// @public',
    'export function frozenViaHelper(options: HiddenWrapper): void;',
    '',
    '// @public',
    'export function frozenViaAlias(label: Text_2): void;',
    '',
    '// @public',
    'export interface FrozenWithMarkedMember {',
    '    stable: string;',
    '    draft?: DraftOptions;',
    '}',
    '',
    '// @public',
    'export function MarkedConsumer(options: DraftOptions): void;',
    '```',
  ].join('\n');
  assert.deepEqual(
    unmarkedReportDependencies(
      report,
      '@ahoo-wang/wow-view-engine',
      markedByEntry,
    ),
    [
      {
        name: 'frozenFn',
        entry: '@ahoo-wang/wow-view-engine',
        references: ['@ahoo-wang/wow-view-engine DraftOptions'],
      },
      {
        name: 'frozenViaAlias',
        entry: '@ahoo-wang/wow-view-engine',
        references: ['@ahoo-wang/wow-view-engine Text'],
      },
      {
        name: 'frozenViaHelper',
        entry: '@ahoo-wang/wow-view-engine',
        references: ['@ahoo-wang/wow-view-engine DraftOptions'],
      },
    ],
  );

  // Sibling-entry types inlined by API Extractor as non-exported declarations are caught too.
  const uiReport = [
    '```ts',
    'interface ViewSurfaceHost {',
    '    id: string;',
    '}',
    '// @public',
    'export interface HostProps {',
    '    surfaceHost?: ViewSurfaceHost;',
    '}',
    '```',
  ].join('\n');
  assert.deepEqual(
    unmarkedReportDependencies(
      uiReport,
      '@ahoo-wang/wow-view-engine/ui',
      new Map(),
      new Map([['ViewSurfaceHost', '@ahoo-wang/wow-view-engine/react']]),
    ),
    [
      {
        name: 'HostProps.surfaceHost',
        entry: '@ahoo-wang/wow-view-engine/ui',
        references: ['@ahoo-wang/wow-view-engine/react ViewSurfaceHost'],
      },
    ],
  );
});

test('a member its sibling entry marks @experimental does not taint the frozen types around its inlined owner', () => {
  const ENGINE = '@ahoo-wang/wow-view-engine';
  const report = [
    '```ts',
    'interface AnalysisProjection {',
    '    chart?: ChartData;',
    '    columns: string[];',
    '    legend?: {',
    '        data: ChartData;',
    '    };',
    '    rows: RecordData[];',
    '}',
    '',
    'interface CartesianData {',
    '    points: number[];',
    '}',
    '',
    'type ChartData = CartesianData;',
    '',
    'interface ProjectedAnalysis {',
    '    // (undocumented)',
    '    data: AnalysisProjection;',
    '}',
    '',
    'type RecordData = Readonly<Record<string, unknown>>;',
    '',
    '// @public',
    'export interface ViewHostProps {',
    '    result?: ProjectedAnalysis;',
    '}',
    '',
    '// @public',
    'export function drawChart(data: ChartData): void;',
    '```',
  ].join('\n');
  const marked = (...members) =>
    new Map(
      ['CartesianData', 'ChartData', ...members].map(name => [name, ENGINE]),
    );
  const dependenciesWith = siblingMarked =>
    unmarkedReportDependencies(
      report,
      `${ENGINE}/ui`,
      new Map(),
      siblingMarked,
    ).map(({ name }) => name);
  assert.deepEqual(
    dependenciesWith(
      marked('AnalysisProjection.chart', 'AnalysisProjection.legend'),
    ),
    ['drawChart'],
  );
  // The control: one unmarked member that names an experimental type, the
  // one written over several lines here, still reaches the frozen export.
  assert.deepEqual(dependenciesWith(marked('AnalysisProjection.chart')), [
    'drawChart',
    'ViewHostProps.result',
  ]);
  assert.deepEqual(dependenciesWith(marked()), [
    'drawChart',
    'ViewHostProps.result',
  ]);

  // Controls: an unmarked index signature, quoted property, or call signature
  // directly following a marked member must terminate that member and still taint.
  for (const [label, memberLine] of [
    ['index signature', '    [key: string]: ChartData;'],
    ['quoted member', '    "a-b"?: ChartData;'],
    ['call signature', '    (x: ChartData): void;'],
  ]) {
    const memberReport = [
      '```ts',
      'type ChartData = { kind: string };',
      '',
      'interface Projection {',
      '    chart?: ChartData;',
      memberLine,
      '}',
      '',
      'export interface Frozen {',
      '    p: Projection;',
      '}',
      '```',
    ].join('\n');
    assert.deepEqual(
      unmarkedReportDependencies(
        memberReport,
        `${ENGINE}/ui`,
        new Map(),
        marked('Projection.chart'),
      ).map(({ name }) => name),
      ['Frozen.p'],
      label,
    );
  }

  // Exported interface controls: index/quoted/call signatures (first or after
  // another member) and multi-line union/generic continuations must still report.
  for (const [label, bodyLines, expected] of [
    [
      'exported index signature after member',
      ['    a: string;', '    [key: string]: ChartData;'],
      ['Frozen'],
    ],
    [
      'exported index signature first',
      ['    [key: string]: ChartData;', '    a: string;'],
      ['Frozen'],
    ],
    [
      'exported quoted member after member',
      ['    a: string;', '    "b-c"?: ChartData;'],
      ['Frozen'],
    ],
    [
      'exported call signature after member',
      ['    a: string;', '    (x: ChartData): void;'],
      ['Frozen'],
    ],
    [
      'exported multi-line union',
      ['    a:', '    | string', '    | ChartData;'],
      ['Frozen.a'],
    ],
    [
      'exported multi-line generic closing >',
      ['    f<', '        T', '    >(x: ChartData): void;'],
      ['Frozen.f'],
    ],
  ]) {
    const exportedReport = [
      '```ts',
      'type ChartData = { kind: string };',
      '',
      'export interface Frozen {',
      ...bodyLines,
      '}',
      '```',
    ].join('\n');
    assert.deepEqual(
      unmarkedReportDependencies(
        exportedReport,
        `${ENGINE}/ui`,
        new Map(),
        marked(),
      ).map(({ name }) => name),
      expected,
      label,
    );
  }
});

test('a stable exported declaration or member cannot depend on an imported @experimental symbol', () => {
  const markedByEntry = new Map([
    [
      '@ahoo-wang/wow-client/dsl',
      new Set([
        'AggregationQuery',
        'AggregationFunction',
        'HavingExpression',
        'aggregation',
      ]),
    ],
    [
      '@ahoo-wang/wow-view-engine',
      new Set(['MarkedAlias', 'MarkedInterface', 'PartialSource.aggregate']),
    ],
  ]);
  const cases = [
    {
      label: 'no fenced ts block',
      report: '# Empty report\n',
      expected: [],
    },
    {
      label: 'no experimental imports',
      report: [
        '```ts',
        "import { PagedQuery } from '@ahoo-wang/wow-client/dsl';",
        'export function paged(query: PagedQuery): void;',
        '```',
      ].join('\n'),
      expected: [],
    },
    {
      label:
        'unmarked alias, function overload, interface member, class header and constructor',
      report: [
        '```ts',
        'import {',
        '  AggregationFunction,',
        '  AggregationQuery as AggQuery,',
        '  type HavingExpression,',
        '  aggregation,',
        '  PagedQuery,',
        "} from '@ahoo-wang/wow-client/dsl';",
        '',
        '// @public',
        'export type AggregationFunctionName = AggregationFunction;',
        '',
        '// @public',
        'export type MarkedAlias = AggregationFunction;',
        '',
        '// @public',
        'export function compile(query: AggQuery): void;',
        '// @public',
        'export function compile(query: AggQuery, having: HavingExpression): void;',
        '',
        '// @public',
        'export interface ViewSource {',
        '    aggregate(query: AggQuery): Promise<object[]>;',
        '    paged(query: PagedQuery): Promise<object[]>;',
        '}',
        '',
        '// @public',
        'export interface PartialSource {',
        '    aggregate(query: AggQuery): Promise<object[]>;',
        '    paged(query: PagedQuery): Promise<object[]>;',
        '}',
        '',
        '// @public',
        'export interface MarkedInterface {',
        '    aggregate(query: AggQuery): Promise<object[]>;',
        '}',
        '',
        '// @public',
        'export interface SubQuery extends AggQuery {',
        '    label: string;',
        '}',
        '',
        '// @public',
        'export class Runner {',
        '    constructor(query: AggQuery);',
        '    run(): void;',
        '}',
        '',
        '// Property and parameter names, comments and string literals matching an experimental name do not false-positive.',
        '// @public',
        'export interface Limits {',
        '    // Mentions aggregation in a comment',
        "    aggregation: 'aggregation';",
        '    check(aggregation: string, other?: { readonly aggregation?: number }): void;',
        '}',
        '',
        '// Conditional type true branch must still be caught.',
        '// @public',
        'export type Cond<T> = T extends true ? AggQuery : string;',
        '',
        '// Multi-line conditional type true branch must still be caught.',
        '// @public',
        'export type MultiCond<T> = T extends true ?',
        '    AggQuery :',
        '    string;',
        '',
        'type InternalHelper = AggQuery;',
        '```',
      ].join('\n'),
      expected: [
        {
          name: 'AggregationFunctionName',
          entry: '@ahoo-wang/wow-view-engine',
          references: ['@ahoo-wang/wow-client/dsl AggregationFunction'],
        },
        {
          name: 'compile',
          entry: '@ahoo-wang/wow-view-engine',
          references: [
            '@ahoo-wang/wow-client/dsl AggregationQuery',
            '@ahoo-wang/wow-client/dsl HavingExpression',
          ],
        },
        {
          name: 'Cond',
          entry: '@ahoo-wang/wow-view-engine',
          references: ['@ahoo-wang/wow-client/dsl AggregationQuery'],
        },
        {
          name: 'MultiCond',
          entry: '@ahoo-wang/wow-view-engine',
          references: ['@ahoo-wang/wow-client/dsl AggregationQuery'],
        },
        {
          name: 'Runner',
          entry: '@ahoo-wang/wow-view-engine',
          references: ['@ahoo-wang/wow-client/dsl AggregationQuery'],
        },
        {
          name: 'SubQuery',
          entry: '@ahoo-wang/wow-view-engine',
          references: ['@ahoo-wang/wow-client/dsl AggregationQuery'],
        },
        {
          name: 'ViewSource.aggregate',
          entry: '@ahoo-wang/wow-view-engine',
          references: ['@ahoo-wang/wow-client/dsl AggregationQuery'],
        },
      ],
    },
  ];
  for (const { label, report, expected } of cases) {
    assert.deepEqual(
      unmarkedReportDependencies(
        report,
        '@ahoo-wang/wow-view-engine',
        markedByEntry,
      ),
      expected,
      label,
    );
  }
});

test('the compatibility page lists the packages’ experimental declarations by the entry that exports them', () => {
  const read = path => readFileSync(join(ROOT, path), 'utf8');
  const declarations = typescriptPackageDeclarations(ROOT, read);
  const frozen = JSON.parse(read(FROZEN_API_PATH));
  assert.deepEqual(unclassifiedExports(ROOT, read, declarations, frozen), []);
  // The surface host entry is experimental whole: an export of it that loses
  // its mark is reported, though `/react` exports it too.
  const surfaceHost = '@ahoo-wang/wow-view-engine/react/surface-host';
  assert.ok(frozen.experimentalEntries.includes(surfaceHost), surfaceHost);
  assert.deepEqual(
    unclassifiedExports(
      ROOT,
      read,
      declarations.filter(({ name }) => name !== 'SurfaceScope'),
      frozen,
    ).filter(({ entry }) => entry === surfaceHost),
    [{ entry: surfaceHost, name: 'SurfaceScope', reason: 'unclassified' }],
  );
  assert.deepEqual(
    unmarkedExperimentalDependencies(ROOT, read, declarations),
    [],
  );
  const experimental = experimentalOf(declarations);
  const experimentalNamed = new Set(
    experimental.map(({ name, entry }) => `${entry} ${name}`),
  );
  // Frozen packages and entries stay unmarked (D658 ⑤).
  const allNamed = new Set(
    declarations.map(({ name, entry }) => `${entry} ${name}`),
  );
  for (const stable of [
    '@ahoo-wang/wow-client DatasetClient',
    '@ahoo-wang/wow-client/dsl QuerySemanticType',
    '@ahoo-wang/wow-client/dsl QuerySemanticTypes',
    '@ahoo-wang/wow-client/dsl QueryValueType',
    '@ahoo-wang/wow-client/dsl QueryValueTypes',
    '@ahoo-wang/wow-client/dsl SemanticMetricDescriptor',
    '@ahoo-wang/wow-view-engine AnalysisProjection',
    '@ahoo-wang/wow-view-engine AnalysisViewRuntime',
    '@ahoo-wang/wow-view-engine Issue',
    '@ahoo-wang/wow-view-engine MetricFunction',
    '@ahoo-wang/wow-view-engine NewFilter',
    '@ahoo-wang/wow-view-engine RecordData',
    '@ahoo-wang/wow-view-engine Text',
    '@ahoo-wang/wow-view-engine ViewEngine',
    '@ahoo-wang/wow-view-engine/react useDatasets',
    '@ahoo-wang/wow-view-engine/react-router useReactRouter',
    '@ahoo-wang/wow-view-engine/testing memorySource',
    '@ahoo-wang/wow-view-engine/ui DataWorkbench',
    '@ahoo-wang/wow-view-engine/ui ViewHost',
    '@ahoo-wang/wow-view-store datasetCatalogOf',
  ]) {
    assert.ok(allNamed.has(stable), stable);
    assert.ok(!experimentalNamed.has(stable), stable);
  }
  assert.ok(!frozen.pendingEntries, 'no pendingEntries remain after PR 2');
  for (const expectedExperimental of [
    '@ahoo-wang/wow-ai-tools/client createWowCatalogProvider',
    '@ahoo-wang/wow-ai-tools/client createWowClientTools',
    '@ahoo-wang/wow-ai-tools runWowToolWithApproval',
    '@ahoo-wang/wow-client/spi fieldLookupOf',
    '@ahoo-wang/wow-client/spi schemaPartsOf',
    '@ahoo-wang/wow-generator CodeGenerator',
    '@ahoo-wang/wow-react useDatasets',
    '@ahoo-wang/wow-view-engine AnalysisProjection.chart',
    '@ahoo-wang/wow-view-engine ChartData',
    '@ahoo-wang/wow-view-engine Issue.code',
    '@ahoo-wang/wow-view-engine compileAnalysis',
    '@ahoo-wang/wow-view-engine/react useWorkbench',
    '@ahoo-wang/wow-view-engine/spi settleAction',
    '@ahoo-wang/wow-view-engine/testing admit',
    '@ahoo-wang/wow-view-engine/ui ViewHostProps.surfaceHost',
    '@ahoo-wang/wow-view-engine/ui ViewManager',
  ])
    assert.ok(
      experimentalNamed.has(expectedExperimental),
      expectedExperimental,
    );
  const emptyPage = withExperimental(
    `# Page\n\n${BEGIN}\nstale\n${END}\n\nAfter.\n`,
    'en',
    [],
    'page.md',
  );
  assert.match(emptyPage, /No declaration is experimental\./);
  assert.doesNotMatch(emptyPage, /stale/);
  assert.match(emptyPage, /After\.\n$/);
  const emptyZhPage = withExperimental(
    `# 页面\n\n${BEGIN}\nstale\n${END}\n\n后文。\n`,
    'zh',
    [],
    'page.md',
  );
  assert.match(emptyZhPage, /没有实验性的声明。/);
  const samplePage = withExperimental(
    `# Page\n\n${BEGIN}\nstale\n${END}\n\nAfter.\n`,
    'en',
    experimental,
    'page.md',
  );
  assert.match(
    samplePage,
    /\| `createWowClientTools` \| function \| `@ahoo-wang\/wow-ai-tools\/client` \|/,
  );
  assert.doesNotMatch(samplePage, /stale/);
  assert.match(samplePage, /After\.\n$/);
  assert.throws(
    () => withExperimental('# Page\n', 'en', [], 'page.md'),
    /page\.md must hold <!-- experimental:begin -->/,
  );
});

test('experimental declaration ordering is independent of the host locale (#9214)', () => {
  const moduleUrl = new URL('./docs-reference-typescript.mjs', import.meta.url)
    .href;
  const result = execFileSync(
    process.execPath,
    [
      '--input-type=module',
      '-e',
      `import { experimentalOf } from ${JSON.stringify(moduleUrl)};` +
        `console.log(JSON.stringify(experimentalOf([` +
        `{ entry: 'a', name: 'Service', marked: true },` +
        `{ entry: 'a', name: 'Schedule', marked: true },` +
        `]).map(d => d.name)));`,
    ],
    {
      env: { ...process.env, LC_ALL: 'cs_CZ.UTF-8', LANG: 'cs_CZ.UTF-8' },
      encoding: 'utf8',
    },
  );
  assert.deepEqual(JSON.parse(result), ['Schedule', 'Service']);
});
