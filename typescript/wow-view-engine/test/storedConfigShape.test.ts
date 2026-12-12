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
 * #9068: what a store hands back is data, not a typed config. A config that
 * is not its kind's shape is refused by admission in the engine's own words,
 * never by a TypeError out of reading it first.
 */

import { AggregationDateUnit } from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DataViewDefinition,
  type ViewInstance,
} from '../src/index.js';
import { DashboardViewRuntime } from '../src/runtime/dashboardRuntime.js';
import { storedShapeIssues } from '../src/runtime/storedConfig.js';
import {
  analysisConfig,
  dashboardConfig,
  recordConfig,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';

const { DAY, WEEK, MONTH } = AggregationDateUnit;

const aliased: DataViewDefinition = ordersDefinition({
  narrowing: { version: 'v1', findings: [], renamed: { warehouse: 'ship.to' } },
});

/** An analysis whose stored `groups` is not a list, as a store may hold. */
const broken: ViewInstance = {
  id: 'broken',
  definitionId: 'orders',
  title: 'Broken',
  scope: 'shared',
  revision: '1',
  config: {
    ...analysisConfig(),
    groups: 'oops',
  } as unknown as ViewInstance['config'],
};

async function openBoard(
  definition: DataViewDefinition,
  timeGrouping: boolean,
): Promise<DashboardViewRuntime> {
  const clock = testEnvironment();
  const store = new MemoryViewStore({ instances: [broken] });
  const engine = new ViewEngine({
    resources: resourcesOf([definition, overviewDefinition()], () =>
      testSource(),
    ),
    store,
    environment: clock.environment,
  });
  const config = dashboardConfig({
    ...(timeGrouping
      ? { timeGrouping: { units: [DAY, WEEK, MONTH], default: DAY } }
      : {}),
    panels: [
      {
        id: 'p1',
        kind: 'view',
        instanceId: 'broken',
        bindings: [],
        layout: { x: 0, y: 0, w: 12, h: 4 },
      },
    ],
  });
  const board = await store.create(
    { definitionId: 'overview', title: 'Board', scope: 'personal', config },
    { requestId: 'r' },
  );
  const runtime = await engine.open(board.id);
  if (!(runtime instanceof DashboardViewRuntime))
    throw new Error('expected a board');
  await runtime.ready();
  return runtime;
}

describe('a referenced view whose stored config is not its kind’s shape (#9068)', () => {
  it('leaves a board with a time grouping open, the panel refused by admission', async () => {
    const runtime = await openBoard(ordersDefinition(), true);

    const panel = runtime.getSnapshot().panels[0]!;
    expect(panel.runtime).toBeNull();
    expect(panel.issues.map(found => found.code)).toContain(
      'analysis.config.malformed',
    );
  });

  it('refuses the panel of a view whose fields are renamed in admission’s words, not a TypeError’s', async () => {
    const runtime = await openBoard(aliased, false);

    const panel = runtime.getSnapshot().panels[0]!;
    expect(panel.runtime).toBeNull();
    const codes = panel.issues.map(found => found.code);
    expect(codes).toContain('analysis.config.malformed');
    expect(codes).not.toContain('dashboard.panel.failed');
  });
});

describe('storedShapeIssues', () => {
  it.each([
    ['record', recordConfig(), 'record.table.invalid', 'table'],
    ['analysis', analysisConfig(), 'analysis.config.malformed', 'groups'],
    ['dashboard', dashboardConfig(), 'dashboard.shape.invalid', 'panels'],
  ] as const)(
    'judges a %s config by its kind’s own skeleton',
    (_kind, config, code, member) => {
      expect(storedShapeIssues(config)).toEqual([]);

      const broken = { ...config, [member]: 'oops' } as typeof config;
      expect(storedShapeIssues(broken)).toEqual([
        expect.objectContaining({ code, path: [member] }),
      ]);
    },
  );
});
