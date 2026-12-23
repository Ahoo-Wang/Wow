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
 * #9068: a stored config is data, not a typed config. These rows feed each
 * member of each kind a value of every wrong JSON type and read the result
 * on every path the engine reads a stored config by, and say what the
 * reader gets: an issue, a refusal, or the view as it opens.
 */

import { AggregationDateUnit } from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewCommandError,
  ViewEngine,
  type DataViewDefinition,
  type Issue,
  type ViewRuntime,
  type ViewConfig,
  type ViewInstance,
} from '../../src/index.js';
import { DashboardViewRuntime } from '../../src/runtime/dashboardRuntime.js';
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
} from '../fixtures.js';

const { DAY, WEEK } = AggregationDateUnit;

/** A value of every JSON type but the one a member holds. */
export const WRONG: Readonly<Record<string, unknown>> = {
  string: 'oops',
  number: 7,
  null: null,
  array: [],
  object: {},
};

export type MemberPath = readonly (string | number)[];

/** `base` with the member at `path` set to `value`. */
export function withMember(
  base: unknown,
  path: MemberPath,
  value: unknown,
): unknown {
  const copy = structuredClone(base) as Record<string | number, unknown>;
  let at = copy;
  for (const key of path.slice(0, -1))
    at = at[key] as Record<string | number, unknown>;
  at[path[path.length - 1]!] = value;
  return copy;
}

const LEAF = { field: 'status', operator: 'eq', value: 'paid' };

/** A record config with every member present, that opens and runs clean. */
export const RECORD_BASE = recordConfig({
  filter: { op: 'and', children: [LEAF] } as never,
  sort: [{ field: 'id', direction: 'asc' }] as never,
  summaries: [{ field: 'amount', function: 'sum' }] as never,
  card: { title: 'id', fields: ['amount'], image: 'id' } as never,
});

/** An analysis config with every member it walks present, that runs clean. */
export const ANALYSIS_BASE = analysisConfig({
  filter: { op: 'and', children: [LEAF] } as never,
  metrics: [
    { alias: 'orders', type: 'count', filter: { op: 'and', children: [LEAF] } },
  ] as never,
  sort: [{ alias: 'orders', direction: 'desc' }] as never,
});

/** A board with each member present, its one panel a clean record view. */
export const BOARD_BASE = dashboardConfig({
  timeGrouping: { units: [DAY, WEEK], default: DAY } as never,
  width: 'wide' as never,
  tabs: [{ id: 't1', title: 'T' }] as never,
  fields: [{ name: 'w', label: 'W', kind: 'string' }] as never,
  panels: [
    {
      id: 'p1',
      kind: 'view',
      instanceId: 'stored',
      tab: 't1',
      bindings: [],
      layout: { x: 0, y: 0, w: 12, h: 4 },
    },
  ] as never,
});

const DATA_MEMBERS: MemberPath[] = [
  ['filter'],
  ['filter', 'op'],
  ['filter', 'children'],
  ['filter', 'children', 0],
  ['filterMode'],
  ['refresh'],
  ['refresh', 'interval'],
  ['sort'],
  ['sort', 0],
];

export const RECORD_MEMBERS: MemberPath[] = [
  ...DATA_MEMBERS,
  ['sort', 0, 'field'],
  ['sort', 0, 'direction'],
  ['pageSize'],
  ['layout'],
  ['table'],
  ['table', 'columns'],
  ['table', 'columns', 0],
  ['table', 'columns', 0, 'field'],
  ['card'],
  ['card', 'title'],
  ['card', 'fields'],
  ['card', 'fields', 0],
  ['card', 'image'],
  ['summaries'],
  ['summaries', 0],
  ['summaries', 0, 'field'],
  ['summaries', 0, 'function'],
  ['kanban'],
];

export const ANALYSIS_MEMBERS: MemberPath[] = [
  ...DATA_MEMBERS,
  ['sort', 0, 'alias'],
  ['sort', 0, 'direction'],
  ['groups'],
  ['groups', 0],
  ['groups', 0, 'alias'],
  ['groups', 0, 'field'],
  ['groups', 0, 'type'],
  ['groups', 0, 'expression'],
  ['metrics'],
  ['metrics', 0],
  ['metrics', 0, 'alias'],
  ['metrics', 0, 'type'],
  ['metrics', 0, 'filter'],
  ['metrics', 0, 'expression'],
  ['limit'],
  ['layout'],
  ['table'],
  ['table', 'columns'],
  ['chart'],
  ['chart', 'type'],
  ['chart', 'cartesian'],
  ['chart', 'cartesian', 'series'],
  ['elements'],
  ['having'],
  ['top'],
];

export const BOARD_MEMBERS: MemberPath[] = [
  ['refresh'],
  ['columns'],
  ['fixed'],
  ['width'],
  ['tabs'],
  ['tabs', 0],
  ['tabs', 0, 'id'],
  ['fields'],
  ['fields', 0],
  ['fields', 0, 'name'],
  ['fields', 0, 'kind'],
  ['timeGrouping'],
  ['timeGrouping', 'units'],
  ['timeGrouping', 'units', 0],
  ['timeGrouping', 'default'],
  ['panels'],
  ['panels', 0],
  ['panels', 0, 'id'],
  ['panels', 0, 'kind'],
  ['panels', 0, 'instanceId'],
  ['panels', 0, 'tab'],
  ['panels', 0, 'bindings'],
  ['panels', 0, 'layout'],
  ['panels', 0, 'owned'],
];

/**
 * Configs past one member's type: an entry walked by its own shape — a
 * group by its expression when it names no field, a metric by its
 * expression, an element by its path.
 */
export const ANALYSIS_ENTRIES: Readonly<Record<string, unknown>> = {
  'group with no field and no expression': withMember(
    ANALYSIS_BASE,
    ['groups', 0],
    { alias: 'warehouse', type: 'terms' },
  ),
  'group whose expression is a string': withMember(
    ANALYSIS_BASE,
    ['groups', 0],
    { alias: 'warehouse', type: 'terms', expression: 'oops' },
  ),
  'metric whose expression is a string': withMember(
    ANALYSIS_BASE,
    ['metrics', 0],
    { alias: 'orders', type: 'numeric', function: 'sum', expression: 'oops' },
  ),
  'metric whose filter child is a number': withMember(
    ANALYSIS_BASE,
    ['metrics', 0, 'filter', 'children', 0],
    7,
  ),
  'element that is a string': withMember(ANALYSIS_BASE, ['elements'], ['oops']),
  'element whose path is a number': withMember(
    ANALYSIS_BASE,
    ['elements'],
    [{ path: 7 }],
  ),
  'filter child group whose children is a string': withMember(
    ANALYSIS_BASE,
    ['filter', 'children', 0],
    { op: 'or', children: 'oops' },
  ),
};

/** Where a stored data config is read. */
export const DATA_PATHS = [
  'open',
  'open, aliased',
  'adoptSaved',
  'adoptSaved, aliased',
  'panel',
  'panel, aliased',
  'panel, time grouping',
  'owned',
  'owned, aliased',
  'owned, time grouping',
  'addToDashboard',
  'changeAudience',
  'copyPanelView',
  'saveOwnedView',
] as const;
export type DataPath = (typeof DATA_PATHS)[number];

/** Where a stored board config is read. */
export const BOARD_PATHS = ['open', 'adoptSaved'] as const;
export type BoardPath = (typeof BOARD_PATHS)[number];

/**
 * A definition whose source renames a field, so a config of it is read
 * under the canonical names (`withCanonicalNames`) before anything else.
 */
function aliased(): DataViewDefinition {
  return ordersDefinition({
    narrowing: {
      version: 'v1',
      findings: [],
      renamed: { warehouse: 'warehouse' },
    },
  });
}

function said(error: unknown): string {
  if (error instanceof ViewCommandError) return `refused ${error.issue.code}`;
  if (error instanceof TypeError) return `TypeError ${error.message}`;
  return `thrown ${String(error)}`;
}

function codes(issues: readonly Issue[]): string {
  const errors = [
    ...new Set(
      issues
        .filter(found => found.severity !== 'warning')
        .map(found =>
          found.code === 'dashboard.panel.failed'
            ? `${found.code}(${String(found.params?.reason)})`
            : found.code,
        ),
    ),
  ];
  return errors.length > 0 ? errors.join(',') : 'none';
}

async function settle(): Promise<void> {
  for (let tick = 0; tick < 6; tick++) await nextTask();
}

/**
 * What the reader gets when `run` reads a stored config: its outcome, with
 * anything that escaped it — a rejection no one awaited, an error logged.
 */
async function observed(run: () => Promise<string>): Promise<string> {
  const escaped: string[] = [];
  const onUnhandled = (reason: unknown) =>
    escaped.push(`unhandled ${said(reason)}`);
  const logged = console.error;
  process.on('unhandledRejection', onUnhandled);
  console.error = (...args: unknown[]) =>
    escaped.push(`logged ${said(args[0])}`);
  let outcome: string;
  try {
    outcome = await run();
  } catch (error) {
    outcome = said(error);
  }
  try {
    await settle();
  } finally {
    process.off('unhandledRejection', onUnhandled);
    console.error = logged;
  }
  return [outcome, ...escaped].join(' | ');
}

function engineOver(
  definition: DataViewDefinition,
  instances: ViewInstance[],
): { engine: ViewEngine; store: MemoryViewStore } {
  const store = new MemoryViewStore({ instances });
  const engine = new ViewEngine({
    resources: resourcesOf([definition, overviewDefinition()], () =>
      testSource(),
    ),
    store,
    environment: testEnvironment().environment,
  });
  return { engine, store };
}

/** A data runtime as a write's outcome reaches it (`ManagedViewRuntime`). */
type Adopting = ViewRuntime & { adoptSaved(instance: ViewInstance): void };

function dataState(runtime: unknown): string {
  const state = (runtime as ViewRuntime).getSnapshot();
  return `query ${state.query.status}; issues ${codes(state.issues)}`;
}

/** What the reader gets on `path` from a stored data `config`. */
export function readStoredData(
  path: DataPath,
  config: unknown,
): Promise<string> {
  return observed(async () => {
    const stored: ViewInstance = {
      id: 'stored',
      definitionId: 'orders',
      title: 'Stored',
      scope: path === 'changeAudience' ? 'personal' : 'shared',
      revision: '1',
      config: config as ViewConfig,
    };
    const definition = path.endsWith('aliased')
      ? aliased()
      : ordersDefinition();
    if (path.startsWith('adoptSaved')) {
      const kind = (config as { kind?: unknown }).kind;
      const clean = {
        ...stored,
        config: kind === 'record' ? recordConfig() : analysisConfig(),
      };
      const { engine } = engineOver(definition, [clean]);
      const runtime = (await engine.open('stored')) as Adopting;
      await settle();
      runtime.adoptSaved({ ...stored, revision: '2' });
      await settle();
      return dataState(runtime);
    }
    const { engine, store } = engineOver(definition, [stored]);
    if (path === 'open' || path === 'open, aliased') {
      const runtime = await engine.open('stored');
      await settle();
      return dataState(runtime);
    }
    if (path === 'changeAudience') {
      const saved = await engine.changeAudience('stored', 'shared');
      return `saved ${saved.scope}`;
    }
    if (path === 'addToDashboard') {
      const board = await store.create(
        {
          definitionId: 'overview',
          title: 'Board',
          scope: 'personal',
          config: dashboardConfig(),
        },
        { requestId: 'board' },
      );
      const saved = await engine.addToDashboard(board.id, 'stored');
      const panels = (saved.config as { panels: unknown[] }).panels;
      return `saved with ${panels.length} panel`;
    }
    const owned = path.startsWith('owned') || path === 'saveOwnedView';
    const panel = {
      id: 'p1',
      kind: 'view',
      ...(owned
        ? { owned: { definitionId: 'orders', config } }
        : { instanceId: 'stored' }),
      bindings: [],
      layout: { x: 0, y: 0, w: 12, h: 4 },
    };
    const board = await store.create(
      {
        definitionId: 'overview',
        title: 'Board',
        scope: 'personal',
        config: dashboardConfig({
          ...(path.endsWith('time grouping')
            ? { timeGrouping: { units: [DAY, WEEK], default: DAY } }
            : {}),
          panels: [panel as never],
        }),
      },
      { requestId: 'board' },
    );
    const runtime = await engine.open(board.id);
    if (!(runtime instanceof DashboardViewRuntime)) return 'not a board';
    await runtime.ready();
    await settle();
    if (path === 'copyPanelView' || path === 'saveOwnedView') {
      const input = { title: 'Copy', scope: 'personal' as const };
      const saved =
        path === 'copyPanelView'
          ? await engine.copyPanelView(runtime, 'p1', input)
          : await engine.saveOwnedView(runtime, 'p1', input);
      return `saved ${saved.config.kind}`;
    }
    const state = runtime.getSnapshot();
    const child = state.panels[0]?.runtime;
    return [
      `board ${codes(state.issues)}`,
      `panel ${codes(state.panels[0]?.issues ?? [])}`,
      child ? dataState(child) : 'no child',
    ].join('; ');
  });
}

/** What the reader gets on `path` from a stored board `config`. */
export function readStoredBoard(
  path: BoardPath,
  config: unknown,
): Promise<string> {
  return observed(async () => {
    const view: ViewInstance = {
      id: 'stored',
      definitionId: 'orders',
      title: 'Stored',
      scope: 'shared',
      revision: '1',
      config: recordConfig(),
    };
    const board: ViewInstance = {
      id: 'board',
      definitionId: 'overview',
      title: 'Board',
      scope: 'personal',
      revision: '1',
      config: (path === 'adoptSaved' ? BOARD_BASE : config) as ViewConfig,
    };
    const { engine } = engineOver(ordersDefinition(), [view, board]);
    const runtime = await engine.open('board');
    if (!(runtime instanceof DashboardViewRuntime)) return 'not a board';
    await runtime.ready();
    await settle();
    if (path === 'adoptSaved') {
      runtime.adoptSaved({
        ...board,
        revision: '2',
        config: config as ViewConfig,
      });
      await runtime.ready();
      await settle();
    }
    const state = runtime.getSnapshot();
    const panels = state.panels.map(panel =>
      panel.runtime ? dataState(panel.runtime) : codes(panel.issues),
    );
    return `board ${codes(state.issues)}; panels [${panels.join(' / ')}]`;
  });
}

/** Each row's label and its outcome, one line each, for a golden file. */
export function lines(rows: readonly (readonly [string, string])[]): string {
  return (
    rows.map(([label, outcome]) => `${label}: ${outcome}`).join('\n') + '\n'
  );
}
