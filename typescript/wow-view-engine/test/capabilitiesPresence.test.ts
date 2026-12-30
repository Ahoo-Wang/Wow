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
 * Which paths may be empty, and which of those take a check for it, as a
 * source says and not as a definition's operators suggest
 * (`DefinitionNarrowing.nonNull`, `presenceDenied`). A path declared
 * non-null that still takes a presence check may read `null`.
 */
import {
  AggregationFunction,
  AggregationGroupType,
  AggregationExpressionType,
  AggregationMetricType,
  FilterOperator,
  type FieldDescriptor,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  compileAnalysis,
  type DataViewDefinition,
  type FieldDefinition,
} from '../src/index.js';
import { companionAliases } from '../src/analysis/currency.js';
import { narrowDefinition } from '../src/capabilities/index.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';
import { analysisContext } from './fixtures/analysis.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

const { EQ, EXISTS, IS_NULL, IS_NOT_NULL } = FilterOperator;
const filter = (...operators: FilterOperator[]) => ({ filter: { operators } });

const narrowing = (
  fields: FieldDefinition[],
  descriptor: Partial<QueryModelDescriptor>,
) => {
  const { nonNull, presenceDenied, renamed } = narrowDefinition(
    ordersDefinition({ fields }),
    ordersDescriptor(descriptor),
    builtinFieldKindRegistry,
  ).definition.narrowing!;
  return { nonNull, presenceDenied, renamed };
};

const text = (
  name: string,
  over: Partial<FieldDefinition> = {},
): FieldDefinition => ({ name, label: name, kind: 'string', ...over });

describe('what a source says of the values that may be missing', () => {
  it.each<
    [string, Partial<FieldDescriptor>, 'nonNull' | 'presenceDenied' | '']
  >([
    ['may be, and takes both checks', filter(EQ, IS_NULL, IS_NOT_NULL), ''],
    ['may be, and takes none', filter(EQ), 'presenceDenied'],
    ['may be, and takes one', filter(EQ, IS_NULL), 'presenceDenied'],
    ['may be, and takes the other', filter(IS_NOT_NULL), 'presenceDenied'],
    ['never is', { nullable: false, ...filter(EQ) }, 'nonNull'],
    // A masked column is declared so and reads `null` all the same, as does
    // one of a view: the source grants the checks, so they can be asked.
    ['is said never to be, and takes both', { nullable: false }, ''],
    [
      // What is left of the checks with the expensive operators off.
      'is said never to be, and may exist',
      { nullable: false, ...filter(EQ, EXISTS) },
      'presenceDenied',
    ],
    [
      'is said never to be, and takes one',
      { nullable: false, ...filter(EQ, IS_NULL) },
      'presenceDenied',
    ],
    [
      'is said never to be, and takes nothing at all',
      { nullable: false, ...filter() },
      'presenceDenied',
    ],
    [
      'is said never to be, and is protected',
      { nullable: false, sensitivity: { level: 'pii', comparable: false } },
      'presenceDenied',
    ],
    [
      'is left out of an older description',
      { nullable: undefined, ...filter(EQ) },
      'presenceDenied',
    ],
    [
      // Its raw value may not be compared, so no condition may name it.
      'is protected',
      { sensitivity: { level: 'pii', comparable: false } },
      'presenceDenied',
    ],
  ])('lists a field whose value %s', (_, said, list) => {
    const fields = [describedField('currency', said)];
    expect(narrowing([text('currency')], { fields })).toEqual({
      nonNull: undefined,
      presenceDenied: undefined,
      renamed: undefined,
      ...(list === '' ? {} : { [list]: ['currency'] }),
    });
  });

  it.each([undefined, [], [EQ], [EQ, IS_NULL, IS_NOT_NULL]])(
    'reads it the same whatever operators the host offers: %j',
    operators => {
      const fields = [
        describedField('free'),
        describedField('held', { nullable: false, ...filter(EQ) }),
        describedField('cheap', filter(EQ)),
      ];
      const host = operators ? { operators } : {};
      expect(
        narrowing(
          fields.map(({ path }) => text(path, host)),
          { fields },
        ),
      ).toEqual({ nonNull: ['held'], presenceDenied: ['cheap'] });
    },
  );

  it('names a field by the path the source answers by, not by its alias', () => {
    const fields = [
      describedField('money.currency', {
        nullable: false,
        aliases: ['currency'],
        ...filter(EQ),
      }),
      describedField('money.unit', { aliases: ['unit'], ...filter(EQ) }),
    ];
    expect(narrowing([text('currency'), text('unit')], { fields })).toEqual({
      nonNull: ['money.currency'],
      presenceDenied: ['money.unit'],
      renamed: { currency: 'money.currency', unit: 'money.unit' },
    });
  });

  it('knows a field a pattern alone describes, and one the definition lacks', () => {
    const { types, kind, sort } = describedField('rates.eur');
    const pattern = (nullable: boolean, ...operators: FilterOperator[]) => ({
      pattern: 'rates.{key}',
      types,
      kind,
      sort,
      nullable,
      ...filter(EQ, ...operators),
    });
    const under = (...dynamic: ReturnType<typeof pattern>[]) =>
      narrowing([text('rates.eur')], {
        fields: [
          describedField('currency', { nullable: false, ...filter(EQ) }),
        ],
        dynamic,
      });
    const unasked = { nonNull: ['currency'], presenceDenied: ['rates.eur'] };
    expect(under(pattern(true))).toEqual(unasked);
    // Its values are never null, but a record may lack the key.
    expect(under(pattern(false))).toEqual(unasked);
    expect(under(pattern(false), pattern(true))).toEqual(unasked);
    expect(under(pattern(false, IS_NULL, IS_NOT_NULL))).toEqual({
      nonNull: ['currency'],
    });
  });

  const LINES: FieldDefinition = {
    name: 'lines',
    label: 'Lines',
    kind: 'elementMatch',
    elements: [
      {
        name: 'price',
        label: 'Price',
        kind: 'number',
        numeric: { type: 'money', scale: 2, currencyField: 'currency' },
      },
      // A short filter menu, which says nothing of its values.
      text('currency', { operators: [EQ] }),
    ],
  };
  /** `LINES` a level further down, in the orders of a record. */
  const ORDERS: FieldDefinition = {
    name: 'orders',
    label: 'Orders',
    kind: 'elementMatch',
    elements: [LINES],
  };
  /**
   * Lines of money, each in a currency of its own the source says `said` of,
   * at the root or `nested` in orders.
   */
  const linesOver = (
    said: Partial<FieldDescriptor>,
    nested: boolean,
  ): DataViewDefinition => {
    const base = ordersDefinition();
    const lines = nested ? 'orders.lines' : 'lines';
    const above = nested
      ? [{ path: 'orders', filter: true, aggregate: true }]
      : [];
    return narrowDefinition(
      ordersDefinition({
        fields: [...base.fields, nested ? ORDERS : LINES],
        analysis: {
          ...base.analysis!,
          elements: [
            ...above.map(({ path }) => ({ path, aggregations: [] })),
            {
              path: 'lines',
              aggregations: [
                {
                  field: 'price',
                  groups: [],
                  functions: [AggregationFunction.SUM],
                },
                {
                  field: 'currency',
                  groups: [AggregationGroupType.TERMS],
                  functions: [],
                  any: true,
                  distinctCount: true,
                },
              ],
            },
          ],
        },
      }),
      ordersDescriptor({
        fields: [
          ...base.fields.map(({ name }) => describedField(name)),
          ...above.map(({ path }) => describedField(path)),
          describedField(lines, nested ? { scope: 'orders' } : {}),
          describedField(`${lines}.price`, { scope: lines }),
          describedField(`${lines}.currency`, { scope: lines, ...said }),
        ],
        elements: [...above, { path: lines, filter: true, aggregate: true }],
      }),
      builtinFieldKindRegistry,
    ).definition;
  };

  const { count, code, missing } = companionAliases('paid');
  const SAID: [
    string,
    Partial<FieldDescriptor>,
    string[],
    'nonNull' | 'presenceDenied' | '',
  ][] = [
    ['may be empty', {}, [count, code, missing], ''],
    ['never is', { nullable: false, ...filter(EQ) }, [count, code], 'nonNull'],
    ['may be, and takes no check', filter(EQ), [], 'presenceDenied'],
    [
      'is said never to be, and takes every check',
      { nullable: false },
      [count, code, missing],
      '',
    ],
    [
      'is said never to be, and may exist',
      { nullable: false, ...filter(EQ, EXISTS) },
      [],
      'presenceDenied',
    ],
  ];
  it.each(
    SAID.flatMap(([kind, said, beside, list]) =>
      [false, true].map(nested => ({
        kind,
        said,
        beside,
        list,
        nested,
        lines: nested ? 'orders.lines' : 'lines',
      })),
    ),
  )(
    'asks beside the money of $lines for a currency that $kind',
    ({ said, beside, list, nested, lines }) => {
      const definition = linesOver(said, nested);
      const { nonNull, presenceDenied } = definition.narrowing!;
      expect({ nonNull, presenceDenied }).toEqual(
        list === '' ? {} : { [list]: [`${lines}.currency`] },
      );
      const { metrics } = compileAnalysis(
        definition,
        analysisConfig({
          elements: [
            ...(nested ? [{ path: 'orders' }] : []),
            { path: 'lines' },
          ],
          groups: [],
          metrics: [
            {
              type: AggregationMetricType.NUMERIC,
              alias: 'paid',
              function: AggregationFunction.SUM,
              expression: {
                type: AggregationExpressionType.FIELD,
                field: `${lines}.price`,
              },
            },
          ],
        }),
        { kinds: builtinFieldKindRegistry, context: analysisContext },
      );
      expect(
        metrics
          .map(metric => metric.alias)
          .filter(alias => [count, code, missing].includes(alias)),
      ).toEqual(beside);
    },
  );
});
