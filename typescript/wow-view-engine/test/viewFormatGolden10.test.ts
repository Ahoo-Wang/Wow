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

import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it, vi } from 'vitest';
import {
  builtinFieldKindRegistry,
  DEFAULT_RUNTIME_LIMITS,
  localViewStore,
  MemoryViewStore,
  validateAnalysis,
  validateDashboard,
  validateDefinition,
  validateRecord,
  ViewEngine,
  type AnalysisViewConfig,
  type DashboardDefinition,
  type DashboardRuntime,
  type DashboardViewConfig,
  type DataViewDefinition,
  type Issue,
  type RecordViewConfig,
  type ViewConfig,
  type ViewDefinition,
  type ViewInstance,
  type ViewStore,
} from '../src/index.js';
import {
  narrowDefinition,
  withCanonicalNames,
} from '../src/capabilities/index.js';
import { validateRequires } from '../src/filter/index.js';
import { canonicalBoard } from '../src/runtime/dashboard/canonical.js';
import { ownedRefusals } from '../src/runtime/dashboard/owned.js';
import { readConfig } from '../src/runtime/storedConfig.js';
import { isUsableDefinition } from '../src/runtime/validateDefinition.js';
import { admit, memorySource } from '../src/testing/index.js';
import { definitionInForce } from '../src/spi.js';
import {
  analysisConfig,
  dashboardConfig,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';
import {
  ANALYSIS_BASE,
  BOARD_PATHS,
  type DataPath,
  DATA_PATHS,
  readStoredBoard,
  readStoredData,
  RECORD_BASE,
} from './fixtures/storedShapes.js';
import { ordersDescriptor } from './fixtures/descriptor.js';

describe('persisted view format requires must-understand contract (10.0.0)', () => {
  it('fails closed when RecordViewConfig carries unknown requires tokens', async () => {
    const config = {
      ...recordConfig(),
      requires: ['future-computed-columns-v2', 'future-alpha', 'future-alpha'],
    } as RecordViewConfig;
    const issues = validateRecord(
      ordersDefinition(),
      config,
      builtinFieldKindRegistry,
    );
    expect(issues).toContainEqual(
      expect.objectContaining({
        code: 'config.requires.unsupported',
        severity: 'error',
        path: ['requires'],
        params: { features: 'future-alpha, future-computed-columns-v2' },
      }),
    );

    const paged = vi.fn(testSource().paged!);
    const stored: ViewInstance = {
      id: 'rec-future',
      definitionId: 'orders',
      title: 'Future Record',
      scope: 'personal',
      revision: '1',
      config,
    };
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDefinition(),
          source: { ...testSource(), paged },
        },
      ],
      store: new MemoryViewStore({ instances: [stored] }),
      environment: testEnvironment().environment,
    });
    const runtime = await engine.open('rec-future');
    for (let i = 0; i < 4; i++) await nextTask();
    const state = runtime.getSnapshot();
    expect(state.query.status).toBe('idle');
    expect(state.issues.map(found => found.code)).toContain(
      'config.requires.unsupported',
    );
    expect(paged).not.toHaveBeenCalled();
  });

  it('fails closed when AnalysisViewConfig carries unknown requires tokens even with unknown future shape', () => {
    const config = {
      ...analysisConfig(),
      requires: ['future-pivot-v2'],
      groups: 'future-shape-not-array',
    } as unknown as AnalysisViewConfig;
    const issues = validateAnalysis(
      ordersDefinition(),
      config,
      builtinFieldKindRegistry,
    );
    expect(issues).toContainEqual(
      expect.objectContaining({
        code: 'config.requires.unsupported',
        severity: 'error',
        path: ['requires'],
        params: { features: 'future-pivot-v2' },
      }),
    );
  });

  it('fails closed when DashboardViewConfig carries unknown requires tokens', () => {
    const config = {
      ...dashboardConfig(),
      requires: ['future-grid-v2'],
    } as DashboardViewConfig;
    const issues = validateDashboard(
      config,
      'personal',
      new Map(),
      builtinFieldKindRegistry,
    );
    expect(issues).toContainEqual(
      expect.objectContaining({
        code: 'config.requires.unsupported',
        severity: 'error',
        path: ['requires'],
        params: { features: 'future-grid-v2' },
      }),
    );
  });

  it('fails closed when malformed requires is supplied on a ViewConfig', () => {
    for (const bad of ['v2', 42, null, {}, [123], ['   ']]) {
      const config = {
        ...recordConfig(),
        requires: bad,
      } as unknown as RecordViewConfig;
      const issues = validateRecord(
        ordersDefinition(),
        config,
        builtinFieldKindRegistry,
      );
      expect(
        issues.some(found => found.code === 'config.requires.invalid'),
      ).toBe(true);
      expect(issues.some(found => found.severity === 'error')).toBe(true);
    }
  });

  it('fails closed when DataViewDefinition or DashboardDefinition carries unknown or malformed requires', () => {
    const dataDef = {
      ...ordersDefinition(),
      requires: ['future-definition-v2'],
    } as DataViewDefinition;
    expect(
      validateDefinition(dataDef, builtinFieldKindRegistry),
    ).toContainEqual(
      expect.objectContaining({
        code: 'definition.requires.unsupported',
        severity: 'error',
        path: ['requires'],
        params: { features: 'future-definition-v2' },
      }),
    );

    const dashDef = {
      ...overviewDefinition(),
      requires: ['future-dashboard-def-v2'],
    } as DashboardDefinition;
    expect(
      validateDefinition(dashDef, builtinFieldKindRegistry),
    ).toContainEqual(
      expect.objectContaining({
        code: 'definition.requires.unsupported',
        severity: 'error',
        path: ['requires'],
        params: { features: 'future-dashboard-def-v2' },
      }),
    );

    const badDef = {
      ...ordersDefinition(),
      requires: 'not-an-array',
    } as unknown as DataViewDefinition;
    expect(
      validateDefinition(badDef, builtinFieldKindRegistry).some(
        found =>
          found.code === 'definition.requires.invalid' &&
          found.severity === 'error',
      ),
    ).toBe(true);
  });

  it('accepts omitted or empty requires array cleanly', () => {
    expect(
      validateRecord(
        ordersDefinition(),
        { ...recordConfig(), requires: [] },
        builtinFieldKindRegistry,
      ),
    ).toEqual([]);
    expect(
      validateDefinition(
        { ...ordersDefinition(), requires: [] },
        builtinFieldKindRegistry,
      ),
    ).toEqual([]);
  });
});

/** A config of `kind` whose every other member has a shape nobody knows yet. */
function futureConfig(
  kind: ViewConfig['kind'],
  requires: unknown = ['future-shape'],
): ViewConfig {
  return {
    kind,
    requires,
    filter: 'future',
    refresh: 'future',
    sort: 7,
    groups: 'future',
    metrics: { first: 'future' },
    chart: null,
    table: 'future',
    card: 'future',
    columns: 'future',
    fixed: 'future',
    tabs: 'future',
    fields: 'future',
    panels: 'future',
  } as unknown as ViewConfig;
}

const UNSUPPORTED = {
  code: 'config.requires.unsupported',
  severity: 'error',
  params: { features: 'future-shape' },
};

const BOARD_LAYOUT = { x: 0, y: 0, w: 12, h: 4 };

async function settled(): Promise<void> {
  for (let tick = 0; tick < 6; tick++) await nextTask();
}

describe('what a config requires is asked before anything else of it', () => {
  const kinds = builtinFieldKindRegistry;
  const admissions: Record<
    ViewConfig['kind'],
    (config: ViewConfig) => Issue[]
  > = {
    record: config =>
      validateRecord(ordersDefinition(), config as RecordViewConfig, kinds),
    analysis: config =>
      validateAnalysis(ordersDefinition(), config as AnalysisViewConfig, kinds),
    dashboard: config =>
      validateDashboard(
        config as DashboardViewConfig,
        'personal',
        new Map(),
        kinds,
      ),
  };
  const KINDS = Object.keys(admissions) as ViewConfig['kind'][];

  it.each(KINDS)(
    'says of a %s config of an unknown shape only what it requires',
    kind => {
      expect(admissions[kind](futureConfig(kind))).toEqual([
        { ...UNSUPPORTED, path: ['requires'] },
      ]);
    },
  );

  it.each(KINDS)('names each unreadable entry of a %s config', kind => {
    expect(
      admissions[kind](futureConfig(kind, ['future-shape', 7, ' ', null])),
    ).toEqual([
      {
        code: 'config.requires.invalid',
        severity: 'error',
        path: ['requires', 1],
      },
      {
        code: 'config.requires.invalid',
        severity: 'error',
        path: ['requires', 2],
      },
      {
        code: 'config.requires.invalid',
        severity: 'error',
        path: ['requires', 3],
      },
      { ...UNSUPPORTED, path: ['requires'] },
    ]);
    expect(admissions[kind](futureConfig(kind, 'future-shape'))).toEqual([
      {
        code: 'config.requires.invalid',
        severity: 'error',
        path: ['requires'],
      },
    ]);
  });

  it('accepts a name its caller supports, and only that one', () => {
    const supported = new Set(['known']);
    expect(validateRequires(['known'], 'config', supported)).toEqual([]);
    expect(validateRequires(undefined, 'definition', supported)).toEqual([]);
    expect(
      validateRequires(['known', 'b', 'B', 'a'], 'definition', supported),
    ).toEqual([
      {
        code: 'definition.requires.unsupported',
        severity: 'error',
        path: ['requires'],
        params: { features: 'B, a, b' },
      },
    ]);
  });

  it.each(['record', 'analysis'] as const)(
    'neither renames nor rereads a %s config it does not understand',
    kind => {
      const base = kind === 'record' ? RECORD_BASE : ANALYSIS_BASE;
      const renamed = { status: 'state.status' };
      const definition = ordersDefinition({
        narrowing: { version: 'v1', findings: [], renamed },
      });
      const stored = { ...base, requires: ['future-shape'] };
      const before = structuredClone(stored);

      expect(withCanonicalNames(stored, renamed)).toBe(stored);
      expect(readConfig(stored, definition, kinds)).toBe(stored);
      expect(stored).toEqual(before);
      // The control: without the mark the same config is read by the new name.
      expect(JSON.stringify(readConfig(base, definition, kinds))).toContain(
        'state.status',
      );
    },
  );
});

describe('a view that requires what this release does not understand', () => {
  function engineOver(instances: ViewInstance[]) {
    const source = testSource();
    const store = new MemoryViewStore({ instances });
    const engine = new ViewEngine({
      resources: resourcesOf(
        [ordersDefinition(), overviewDefinition()],
        () => source,
      ),
      store,
      environment: testEnvironment().environment,
    });
    return { engine, source, store };
  }

  const stored = (config: ViewConfig): ViewInstance => ({
    id: 'stored',
    definitionId: config.kind === 'dashboard' ? 'overview' : 'orders',
    title: 'Stored',
    scope: 'personal',
    revision: '1',
    config,
  });

  it.each(['record', 'analysis', 'dashboard'] as const)(
    'opens a %s view as an error, asks no query and cannot save it',
    async kind => {
      const config = futureConfig(kind);
      const { engine, source, store } = engineOver([stored(config)]);
      const runtime = await engine.open('stored');
      await settled();
      const state = runtime.getSnapshot();

      expect(state.issues).toEqual([{ ...UNSUPPORTED, path: ['requires'] }]);
      expect(state.query.status).toBe('idle');
      expect(state.result).toBeNull();
      expect(state.dirty).toBe(false);
      expect(state.draft).toEqual(config);
      expect(source.paged).not.toHaveBeenCalled();
      expect(source.aggregate).not.toHaveBeenCalled();
      await expect(engine.save(runtime)).rejects.toThrow();
      expect((await store.get('stored')).config).toEqual(config);
      engine.close(runtime);
    },
  );

  it('puts out only the panels of a board that require it, owned and referenced', async () => {
    const board: ViewInstance = {
      ...stored(
        dashboardConfig({
          panels: [
            {
              id: 'owned',
              kind: 'view',
              owned: {
                definitionId: 'orders',
                config: futureConfig('analysis') as AnalysisViewConfig,
              },
              bindings: [],
              layout: BOARD_LAYOUT,
            },
            {
              id: 'referenced',
              kind: 'view',
              instanceId: 'stored',
              bindings: [],
              layout: { ...BOARD_LAYOUT, x: 12 },
            },
            {
              id: 'fine',
              kind: 'view',
              instanceId: 'system:orders:all',
              bindings: [],
              layout: { ...BOARD_LAYOUT, y: 4 },
            },
          ],
        }),
      ),
      id: 'board',
    };
    const { engine, source, store } = engineOver([
      stored(futureConfig('record')),
      board,
    ]);
    const runtime = await engine.open('board');
    await settled();
    const [owned, referenced, fine] = (
      runtime as DashboardRuntime
    ).getSnapshot().panels;

    expect(owned.runtime).toBeNull();
    expect(owned.issues).toEqual([
      { ...UNSUPPORTED, path: ['panels', 0, 'owned', 'config', 'requires'] },
    ]);
    expect(referenced.runtime).toBeNull();
    expect(referenced.issues).toEqual([
      { ...UNSUPPORTED, path: ['panels', 1, 'instanceId'] },
    ]);
    expect(fine.issues).toEqual([]);
    expect(fine.runtime?.getSnapshot().query.status).toBe('success');
    expect(source.paged).toHaveBeenCalledTimes(1);
    expect(source.aggregate).not.toHaveBeenCalled();
    expect((await store.get('board')).config).toEqual(board.config);
  });

  it('says so of an owned panel with no definition to judge it by', () => {
    const config = dashboardConfig({
      panels: [
        {
          id: 'owned',
          kind: 'view',
          owned: {
            definitionId: 'orders',
            // Not a kind a panel may own today, either.
            config: futureConfig('record') as unknown as AnalysisViewConfig,
          },
          bindings: [],
          layout: BOARD_LAYOUT,
        },
      ],
    });
    expect(
      validateDashboard(
        config,
        'personal',
        new Map(),
        builtinFieldKindRegistry,
      ),
    ).toEqual([
      { ...UNSUPPORTED, path: ['panels', 0, 'owned', 'config', 'requires'] },
    ]);
  });

  const PANEL_OUT =
    'board config.requires.unsupported; panel config.requires.unsupported; no child';
  /** What a reader gets, by the path that reads the stored config. */
  const READ: Record<DataPath, string> = {
    open: 'query idle; issues config.requires.unsupported',
    'open, aliased': 'query idle; issues config.requires.unsupported',
    // What is on screen is the result of the config the view opened with.
    adoptSaved: 'query success; issues config.requires.unsupported',
    'adoptSaved, aliased': 'query success; issues config.requires.unsupported',
    panel: PANEL_OUT,
    'panel, aliased': PANEL_OUT,
    'panel, time grouping': PANEL_OUT,
    owned: PANEL_OUT,
    'owned, aliased': PANEL_OUT,
    'owned, time grouping': PANEL_OUT,
    // These two carry no config: the view moves as it is stored.
    addToDashboard: 'saved with 1 panel',
    changeAudience: 'saved shared',
    copyPanelView: 'refused dashboard.panel.not-referenced',
    saveOwnedView: 'refused view.config.invalid',
  };

  it.each(DATA_PATHS)('is refused where a view is read: %s', async path => {
    for (const kind of ['record', 'analysis'] as const)
      expect(await readStoredData(path, futureConfig(kind)), kind).toBe(
        READ[path],
      );
  });

  it.each(BOARD_PATHS)('is refused where a board is read: %s', async path => {
    expect(await readStoredBoard(path, futureConfig('dashboard'))).toBe(
      'board config.requires.unsupported; panels []',
    );
  });

  it('does not walk owned panels when the board itself requires an unknown feature', () => {
    const boardWithBrokenOwned = {
      ...dashboardConfig(),
      requires: ['future-board'],
      panels: [
        {
          id: 'p-owned',
          layout: BOARD_LAYOUT,
          bindings: [],
          owned: {
            definitionId: 'orders',
            config: {
              ...analysisConfig(),
              metrics: [],
            },
          },
        },
      ],
    } as unknown as DashboardViewConfig;

    expect(
      ownedRefusals(
        boardWithBrokenOwned,
        () => ordersDefinition(),
        builtinFieldKindRegistry,
        DEFAULT_RUNTIME_LIMITS,
      ),
    ).toEqual([]);
  });

  it('does not rewrite aliases inside an owned panel carrying unknown requires', () => {
    const ownedConfig = {
      ...analysisConfig(),
      requires: ['future-owned'],
      filter: {
        kind: 'group',
        logic: 'and',
        children: [{ kind: 'leaf', field: 'old_status', op: 'EQ', value: 'A' }],
      },
    } as unknown as AnalysisViewConfig;
    const boardWithAliasedOwned = {
      ...dashboardConfig(),
      panels: [
        {
          id: 'p-owned',
          layout: BOARD_LAYOUT,
          bindings: [],
          owned: {
            definitionId: 'orders',
            config: ownedConfig,
          },
        },
      ],
    } as unknown as DashboardViewConfig;

    const read = canonicalBoard(() => ({
      definition: {
        ...ordersDefinition(),
        narrowing: {
          version: '1',
          findings: [],
          renamed: { old_status: 'status' },
        },
      },
      instance: null,
      title: 'Owned',
      scope: 'personal',
      config: ownedConfig,
    }));
    const result = read(boardWithAliasedOwned);
    const panel = result.panels[0];
    expect('owned' in panel && panel.owned?.config).toBe(ownedConfig);
  });
});

describe('a definition that requires what this release does not understand', () => {
  const kinds = builtinFieldKindRegistry;
  const unsupported = {
    code: 'definition.requires.unsupported',
    severity: 'error',
    path: ['requires'],
    params: { features: 'future-shape' },
  };
  /** Definitions whose every other member has a shape nobody knows yet. */
  const FUTURE = {
    data: {
      id: 'orders',
      title: 'Orders',
      kind: 'data',
      requires: ['future-shape'],
      source: 'orders',
      fields: 'future',
      record: 'future',
      analysis: 7,
      views: { first: 'future' },
    } as unknown as DataViewDefinition,
    dashboard: {
      id: 'overview',
      title: 'Overview',
      kind: 'dashboard',
      requires: ['future-shape'],
      views: 'future',
    } as unknown as DashboardDefinition,
  };

  it.each(['data', 'dashboard'] as const)(
    'says of a %s definition only what it requires, and does not use it',
    kind => {
      const found = validateDefinition(FUTURE[kind], kinds);
      expect(found).toEqual([unsupported]);
      expect(isUsableDefinition(found)).toBe(false);
      for (const requires of ['future-shape', 7, null, {}])
        expect(
          validateDefinition(
            { ...FUTURE[kind], requires } as unknown as ViewDefinition,
            kinds,
          ),
        ).toEqual([
          {
            code: 'definition.requires.invalid',
            severity: 'error',
            path: ['requires'],
          },
        ]);
      expect(
        validateDefinition(
          { ...FUTURE[kind], requires: ['', 7] } as unknown as ViewDefinition,
          kinds,
        ).map(({ code, path }) => ({ code, path })),
      ).toEqual([
        { code: 'definition.requires.invalid', path: ['requires', 0] },
        { code: 'definition.requires.invalid', path: ['requires', 1] },
      ]);
    },
  );

  it('is refused by the engine where it is used, and holds up no other', async () => {
    const source = testSource();
    const engine = new ViewEngine({
      resources: resourcesOf(
        [
          { ...FUTURE.data, id: 'future' },
          { ...FUTURE.dashboard, id: 'future-boards' },
          ordersDefinition(),
        ],
        () => source,
      ),
      store: new MemoryViewStore(),
      environment: testEnvironment().environment,
      // The words are looked up before a definition is judged.
      text: () => undefined,
    });
    for (const id of ['future', 'future-boards']) {
      expect(engine.definitionIssues(id)).toEqual([unsupported]);
      await expect(engine.list(id)).rejects.toMatchObject({
        issue: { code: 'view.definition.invalid', params: { id, issues: 1 } },
      });
    }
    await expect(engine.open('system:future:all')).rejects.toMatchObject({
      issue: { code: 'view.definition.invalid' },
    });
    expect(source.paged).not.toHaveBeenCalled();

    const fine = await engine.open('system:orders:all');
    await settled();
    expect(fine.getSnapshot().query.status).toBe('success');
  });

  it('refuses a definition for a view it declares that requires more', () => {
    const base = ordersDefinition();
    const found = validateDefinition(
      {
        ...base,
        views: [{ id: 'all', title: 'All', config: futureConfig('record') }],
      },
      kinds,
    );
    expect(found).toEqual([
      { ...UNSUPPORTED, path: ['views', 0, 'config', 'requires'] },
    ]);
    expect(isUsableDefinition(found)).toBe(false);
  });

  it('keeps a declared board usable around the panel that requires more', () => {
    const found = validateDefinition(
      overviewDefinition({
        views: [
          {
            id: 'start',
            title: 'Start',
            config: dashboardConfig({
              panels: [
                {
                  id: 'owned',
                  kind: 'view',
                  owned: {
                    definitionId: 'elsewhere',
                    config: futureConfig('analysis') as AnalysisViewConfig,
                  },
                  bindings: [],
                  layout: BOARD_LAYOUT,
                },
              ],
            }),
          },
        ],
      }),
      kinds,
    );
    expect(found).toEqual([
      {
        ...UNSUPPORTED,
        path: [
          'views',
          0,
          'config',
          'panels',
          0,
          'owned',
          'config',
          'requires',
        ],
      },
    ]);
    expect(isUsableDefinition(found)).toBe(true);
  });

  it('refuses a future definition in admit() and leaves it untouched in narrowDefinition() and definitionInForce()', async () => {
    const descriptor = ordersDescriptor();
    expect(admit([FUTURE.data], { orders: descriptor })).toEqual([
      { ...unsupported, definitionId: 'orders' },
    ]);
    expect(narrowDefinition(FUTURE.data, descriptor, kinds)).toEqual({
      definition: FUTURE.data,
      findings: [],
    });

    const source = {
      ...testSource(),
      describe: async () => ({ notModified: false as const, descriptor }),
    };
    const engine = new ViewEngine({
      resources: [
        { definition: FUTURE.data, source },
        { definition: ordersDefinition({ id: 'orders-ok' }), source },
      ],
      store: new MemoryViewStore(),
      environment: testEnvironment().environment,
    });
    // Populate the descriptor cache via the valid sibling definition on the same source.
    await engine.open('system:orders-ok:all');
    await settled();
    expect(definitionInForce(engine, 'orders')).toBe(FUTURE.data);
  });
});

/**
 * What 10.0.0 stores, as files: every later 10.x reads them as this one
 * does. They are never edited to make a change pass; a change they stop is
 * one that breaks the views people have saved.
 */
describe('the format of 10.0.0', () => {
  const kinds = builtinFieldKindRegistry;
  const FILES = [
    'record-view.json',
    'analysis-view.json',
    'dashboard-view.json',
    'view-bundle.json',
    'data-view-definition.json',
    'dashboard-definition.json',
  ] as const;
  type File = (typeof FILES)[number];

  const text = (file: File) =>
    readFileSync(
      join(import.meta.dirname, 'fixtures/frozen/10.0.0', file),
      'utf8',
    );
  const golden = <T>(file: File) => JSON.parse(text(file)) as T;
  /** The file without the white space between its tokens. */
  const compact = (json: string) =>
    json.replace(
      /("(?:\\.|[^"\\])*")|\s+/g,
      (_, quoted?: string) => quoted ?? '',
    );

  const orders = () => golden<DataViewDefinition>('data-view-definition.json');
  const overview = () =>
    golden<DashboardDefinition>('dashboard-definition.json');
  const record = () => golden<ViewInstance>('record-view.json');
  const analysis = () => golden<ViewInstance>('analysis-view.json');
  const board = () => golden<ViewInstance>('dashboard-view.json');
  const bundle = () =>
    golden<{ instances: ViewInstance[]; preferences: object }>(
      'view-bundle.json',
    );

  const DOCUMENTS = [
    { id: 'o-1', warehouse: 'CN', status: 'PENDING', amount: 10, createdAt: 1 },
    { id: 'o-2', warehouse: 'US', status: 'PENDING', amount: 4, createdAt: 2 },
    { id: 'o-3', warehouse: 'CN', status: 'SHIPPED', amount: 30, createdAt: 3 },
    { id: 'o-4', warehouse: 'US', status: 'SHIPPED', amount: 20, createdAt: 4 },
  ];

  function engineOver(store: ViewStore): ViewEngine {
    return new ViewEngine({
      resources: resourcesOf([orders(), overview()], () =>
        memorySource(DOCUMENTS),
      ),
      store,
      environment: testEnvironment().environment,
    });
  }

  it.each(FILES)('writes %s back byte for byte', file => {
    expect(JSON.stringify(golden(file))).toBe(compact(text(file)));
  });

  it('admits every definition and every view without a finding', () => {
    const definition = orders();
    const found = {
      definition,
      fields: definition.fields,
    };
    const lookup = (id: string) => (id === 'orders' ? found : null);

    expect(validateDefinition(definition, kinds)).toEqual([]);
    expect(
      validateDefinition(overview(), kinds, {
        definitions: id => (id === 'orders' ? definition : undefined),
      }),
    ).toEqual([]);
    for (const { config } of [record(), analysis(), ...bundle().instances])
      expect(
        config.kind === 'record'
          ? validateRecord(definition, config, kinds)
          : validateAnalysis(definition, config as AnalysisViewConfig, kinds),
      ).toEqual([]);
    expect(
      validateDashboard(
        board().config as DashboardViewConfig,
        'shared',
        new Map([['orders-record', { ...found, instance: record() }]]),
        kinds,
        { lookup },
      ),
    ).toEqual([]);
  });

  it('opens and answers a record view, and leaves what is stored alone', async () => {
    const store = new MemoryViewStore({ instances: [record()] });
    const runtime = await engineOver(store).open('orders-record');
    await settled();
    const state = runtime.getSnapshot();

    expect(state.issues).toEqual([]);
    expect(state.dirty).toBe(false);
    expect(state.query.status).toBe('success');
    expect(state.result?.data).toMatchObject({
      kind: 'record',
      view: { rows: [{ key: 'o-1' }] },
    });
    expect(JSON.stringify(state.saved)).toBe(JSON.stringify(record()));
    expect(JSON.stringify(await store.get('orders-record'))).toBe(
      JSON.stringify(record()),
    );
  });

  it('opens and answers an analysis view', async () => {
    const store = new MemoryViewStore({ instances: [analysis()] });
    const runtime = await engineOver(store).open('orders-analysis');
    await settled();
    const state = runtime.getSnapshot();

    expect(state.issues).toEqual([]);
    expect(state.dirty).toBe(false);
    expect(state.query.status).toBe('success');
    expect(state.result?.data).toMatchObject({
      kind: 'analysis',
      view: {
        rows: [
          { warehouse: 'CN', orders: 2, revenue: 30 },
          { warehouse: 'US', orders: 2, revenue: 20 },
        ],
      },
    });
    expect(JSON.stringify(state.saved)).toBe(JSON.stringify(analysis()));
  });

  it('opens a board and runs its referenced and its owned panel', async () => {
    const store = new MemoryViewStore({ instances: [record(), board()] });
    const runtime = (await engineOver(store).open(
      'orders-board',
    )) as DashboardRuntime;
    await settled();
    const state = runtime.getSnapshot();

    expect(state.issues).toEqual([]);
    expect(state.dirty).toBe(false);
    expect(state.panels.flatMap(panel => panel.issues)).toEqual([]);
    const ran = state.panels.flatMap(({ id, runtime: child }) =>
      child ? [[id, child.getSnapshot().query.status]] : [],
    );
    expect(ran).toEqual([
      ['pending', 'success'],
      ['by-status', 'success'],
    ]);
    // The board's filter reaches both at its default, `CN`.
    expect(state.panels[2].runtime?.getSnapshot().result?.data).toMatchObject({
      view: {
        rows: [
          { status: 'PENDING', orders: 1 },
          { status: 'SHIPPED', orders: 1 },
        ],
      },
    });
    expect(JSON.stringify(state.saved)).toBe(JSON.stringify(board()));
  });

  it('opens the views its definitions declare', async () => {
    const engine = engineOver(new MemoryViewStore());
    const all = await engine.open('system:orders:all');
    const start = (await engine.open(
      'system:overview:start',
    )) as DashboardRuntime;
    await settled();

    expect(all.getSnapshot().query.status).toBe('success');
    expect(start.getSnapshot().issues).toEqual([]);
    expect(
      start.getSnapshot().panels[0].runtime?.getSnapshot().query.status,
    ).toBe('success');
  });

  it('takes a bundle in and gives the same one out', async () => {
    const storage = new Map<string, string>();
    const store = localViewStore('shop', {
      storage: () => ({
        getItem: key => storage.get(key) ?? null,
        setItem: (key, value) => void storage.set(key, value),
      }),
      events: null,
    });
    expect(
      store.importBundle(text('view-bundle.json'), { mode: 'replace' }),
    ).toEqual({ imported: 2, skipped: 0, replaced: true });

    const { exportedAt, ...exported } = JSON.parse(store.exportBundle()) as {
      exportedAt: string;
    };
    const { exportedAt: written, ...imported } = golden<{
      exportedAt: string;
    }>('view-bundle.json');
    expect(JSON.stringify(exported)).toBe(JSON.stringify(imported));
    expect(typeof exportedAt).toBe(typeof written);

    const engine = engineOver(store);
    for (const { id } of bundle().instances) {
      const runtime = await engine.open(id);
      await settled();
      expect(runtime.getSnapshot().issues, id).toEqual([]);
      expect(runtime.getSnapshot().query.status, id).toBe('success');
    }
    store.dispose();
  });
});
