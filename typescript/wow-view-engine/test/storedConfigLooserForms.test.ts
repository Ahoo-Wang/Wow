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
 * #9068's other half: the looser forms `main` reads on purpose — a member
 * that is not what the type says, which no rule reads or a rule reads
 * loosely — still open, on every path, exactly as the clean config does.
 * Admission's skeleton is the only gate the readers stop at, and it does
 * not refuse these. Nothing is repaired: the view holds what was stored.
 */

import { describe, expect, it } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type ViewConfig,
  type ViewInstance,
} from '../src/index.js';
import {
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';
import {
  ANALYSIS_BASE,
  DATA_PATHS,
  RECORD_BASE,
  readStoredData,
  withMember,
} from './fixtures/storedShapes.js';

const ANY = ['oops', 7, null, [], {}];

/** Each looser form, as a config of its kind. */
const LOOSER: [string, unknown][] = [
  [
    'a record whose refresh interval is null',
    withMember(RECORD_BASE, ['refresh', 'interval'], null),
  ],
  ...ANY.map((value): [string, unknown] => [
    `an analysis whose layout is ${JSON.stringify(value)}`,
    withMember(ANALYSIS_BASE, ['layout'], value),
  ]),
  ['an analysis whose chart is {}', withMember(ANALYSIS_BASE, ['chart'], {})],
  ['an analysis whose chart is []', withMember(ANALYSIS_BASE, ['chart'], [])],
  ...ANY.flatMap((value): [string, unknown][] => [
    [
      `an analysis whose chart type is ${JSON.stringify(value)}`,
      withMember(ANALYSIS_BASE, ['chart', 'type'], value),
    ],
    [
      `an analysis whose chart's cartesian is ${JSON.stringify(value)}`,
      withMember(ANALYSIS_BASE, ['chart', 'cartesian'], value),
    ],
    [
      `an analysis whose group with a field has an expression ${JSON.stringify(value)}`,
      withMember(ANALYSIS_BASE, ['groups', 0, 'expression'], value),
    ],
    [
      `an analysis whose count metric has an expression ${JSON.stringify(value)}`,
      withMember(ANALYSIS_BASE, ['metrics', 0, 'expression'], value),
    ],
  ]),
  [
    'an analysis whose having is null',
    withMember(ANALYSIS_BASE, ['having'], null),
  ],
  [
    'an analysis whose metric filter is null',
    withMember(ANALYSIS_BASE, ['metrics', 0, 'filter'], null),
  ],
  [
    'an analysis whose group alias is any string',
    withMember(ANALYSIS_BASE, ['groups', 0, 'alias'], 'oops'),
  ],
];

describe('a looser form main reads on purpose (#9068)', () => {
  it(
    'reads on every path as the clean config of its kind does',
    { timeout: 120_000 },
    async () => {
      const clean: Record<'record' | 'analysis', string[]> = {
        record: [],
        analysis: [],
      };
      for (const path of DATA_PATHS) {
        clean.record.push(await readStoredData(path, RECORD_BASE));
        clean.analysis.push(await readStoredData(path, ANALYSIS_BASE));
      }
      for (const [label, config] of LOOSER) {
        const kind = (config as { kind: 'record' | 'analysis' }).kind;
        for (const [index, path] of DATA_PATHS.entries())
          expect(
            `${label} @ ${path}: ${await readStoredData(path, config)}`,
          ).toBe(`${label} @ ${path}: ${clean[kind][index]}`);
      }
    },
  );

  it.each(LOOSER)(
    'opens %s holding what was stored',
    async (_label, config) => {
      const stored: ViewInstance = {
        id: 'stored',
        definitionId: 'orders',
        title: 'Stored',
        scope: 'shared',
        revision: '1',
        config: config as ViewConfig,
      };
      const engine = new ViewEngine({
        resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
          testSource(),
        ),
        store: new MemoryViewStore({ instances: [stored] }),
        environment: testEnvironment().environment,
      });
      const runtime = await engine.open('stored');

      expect(runtime.getSnapshot().draft).toEqual(config);
    },
  );

  it.each(['oops', 7])(
    'opens a count metric whose expression is %j over a definition that declares a field deprecated',
    async expression => {
      const config = withMember(
        ANALYSIS_BASE,
        ['metrics', 0, 'expression'],
        expression,
      ) as ViewConfig;
      const definition = ordersDefinition();
      const stored: ViewInstance = {
        id: 'stored',
        definitionId: 'orders',
        title: 'Stored',
        scope: 'shared',
        revision: '1',
        config,
      };
      const engine = new ViewEngine({
        resources: resourcesOf(
          [
            {
              ...definition,
              fields: definition.fields.map(field =>
                field.name === 'status'
                  ? { ...field, deprecated: { message: 'Read state.' } }
                  : field,
              ),
            },
            overviewDefinition(),
          ],
          () => testSource(),
        ),
        store: new MemoryViewStore({ instances: [stored] }),
        environment: testEnvironment().environment,
      });
      const runtime = await engine.open('stored');

      expect(
        runtime
          .getSnapshot()
          .issues.filter(found => found.severity !== 'warning'),
      ).toEqual([]);
      expect(runtime.getSnapshot().draft).toEqual(config);
    },
  );
});
