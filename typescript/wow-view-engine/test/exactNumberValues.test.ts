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
import { describe, expect, it } from 'vitest';
import {
  compareNumbers,
  doubleHolds,
  finiteNumberOf,
  isExactNumberText,
  measuredNumber,
} from '../src/model/values.js';
import { readNumber } from '../src/filter/values.js';
import { builtinFieldKindRegistry } from '../src/filter/index.js';
import { numberFieldKind } from '../src/filter/kinds/number.js';
import { formatNumber } from '../src/runtime/reading/numbers.js';
import { projectSummaries } from '../src/record/summaries.js';
import { changeOf, deltaOf, summed } from '../src/analysis/metricMath.js';
import { foldOther } from '../src/analysis/splitOther.js';
import { OTHER_SERIES_KEY } from '../src/analysis/chartRows.js';
import {
  AggregationExpressionOperators,
  AggregationExpressionTypes,
  AggregationFunctions,
  AggregationGroupTypes,
  AggregationMetricTypes,
  CHART_COLOR_SLOTS,
  DerivedExpressionTypes,
  FilterOperators,
  type AnalysisViewConfig,
  type FieldDefinition,
} from '../src/model/index.js';
import { analysisConfig, ordersDefinition, recordConfig } from './fixtures.js';
import {
  asciiDigits,
  groupMarkOf,
  integerDigits,
  localeNumberText,
  decimalDigits,
  decimalMarkOf,
  exactValueOf,
  parseNumber,
  withoutGrouping,
} from '../src/ui/filter/inputs/numberText.js';

/**
 * A number's exact text against a double (#9015): which texts a double
 * holds, and the order of two numbers compared as the decimals they are.
 */

/**
 * One table with wow-client's own copy (#9023): the client cannot import
 * the view engine, and both must answer the same.
 */
const HELD = (
  JSON.parse(
    readFileSync(
      join(
        import.meta.dirname,
        '../../wow-client/test/fixtures/double-holds.json',
      ),
      'utf8',
    ),
  ) as { rows: [string, boolean][] }
).rows;

describe('doubleHolds', () => {
  it.each(HELD)('%s → %s', (text, held) => {
    expect(doubleHolds(text as `${number}`)).toBe(held);
  });
});

describe('compareNumbers', () => {
  const sign = (a: number | `${number}`, b: number | `${number}`) =>
    Math.sign(compareNumbers(a, b));

  it('tells apart two numbers a double reads as one', () => {
    expect(sign('9007199254740993', 9007199254740992)).toBe(1);
    expect(sign(9007199254740992, '9007199254740993')).toBe(-1);
    expect(sign('0.10000000000000000001', '0.1')).toBe(1);
  });

  it('orders by sign first, zero between', () => {
    expect(sign(-1, '2')).toBe(-1);
    expect(sign('3', -4)).toBe(1);
    expect(sign('0.00', -0)).toBe(0);
    expect(sign(0, '-5')).toBe(1);
    expect(sign('-5', '-3')).toBe(-1);
    expect(sign('-3', '-5')).toBe(1);
  });

  it('orders by magnitude, then by digits, whatever the writing', () => {
    expect(sign('1.50', 1.5)).toBe(0);
    expect(sign('12', '11.999')).toBe(1);
    expect(sign('0.5', '0.05')).toBe(1);
    expect(sign(1e21, '999999999999999999999')).toBe(1);
    expect(sign(1.5e-7, '0.00000015')).toBe(0);
  });

  it('falls back to doubles for a number no decimal writes', () => {
    expect(sign(Infinity, 1)).toBe(1);
    expect(sign(1, -Infinity)).toBe(1);
  });
});

describe('readNumber', () => {
  const exact = { exactNumbers: 'integer' as const };
  it('keeps a text a double cannot hold only on a field read exactly', () => {
    const digits309 = `2${'0'.repeat(308)}`;
    expect(readNumber('9007199254740993', exact)).toBe('9007199254740993');
    expect(readNumber('9007199254740993', {})).toBe(9007199254740992);
    expect(readNumber(digits309, exact)).toBe(digits309);
    expect(readNumber(digits309, {})).toBeUndefined();
    expect(measuredNumber(digits309, true)).toBeUndefined();
    expect(finiteNumberOf(digits309)).toBeUndefined();
    expect(readNumber('42', exact)).toBe(42);
    expect(readNumber(7, exact)).toBe(7);
    expect(readNumber('x', exact)).toBeUndefined();
    expect(readNumber(Number.NaN, exact)).toBeUndefined();
  });
});

describe('parseNumber, the list chips and board options', () => {
  it("reads a JSON number's text on a field read exactly, its digits past a double", () => {
    expect(parseNumber(' 42 ', true)).toBe(42);
    expect(parseNumber('-0.5', true)).toBe(-0.5);
    expect(parseNumber('9007199254740993', true)).toBe('9007199254740993');
    expect(parseNumber('0.1000000000000000001', true)).toBe(
      '0.1000000000000000001',
    );
    expect(parseNumber('', true)).toBeNull();
  });

  it("refuses on a field read exactly what is no JSON number's text, in any language", () => {
    for (const text of [
      '09007199254740993',
      '+5',
      '.5',
      '5.',
      '1e3',
      '1,234',
      '12,5',
      '1.2.5',
      '١٢',
      'abc',
    ])
      expect(parseNumber(text, true)).toBeNull();
  });

  it('reads what Number reads on any other field, as on main', () => {
    expect(parseNumber('9007199254740993')).toBe(9007199254740992);
    expect(parseNumber('+5')).toBe(5);
    expect(parseNumber('1e3')).toBe(1000);
    expect(parseNumber('1,234')).toBeNull();
    expect(parseNumber(' ')).toBeNull();
  });
});

describe('the digits box of an integer field', () => {
  it('reads the digits of every script by their Unicode value, with no table of scripts', () => {
    expect(asciiDigits('0٣۷९৫๙０𝟗𝟡')).toBe('037959099');
    expect(asciiDigits('a1.')).toBe('a1.');
  });

  it('takes a leading minus and digits, and nothing else', () => {
    expect(integerDigits('-١٢')).toBe('-12');
    expect(integerDigits('\u221212')).toBe('-12');
    expect(integerDigits('\uFF0D１２')).toBe('-12');
    expect(integerDigits('')).toBe('');
    expect(integerDigits('-')).toBe('-');
    for (const text of [
      '1.5',
      '1,5',
      '1٫5',
      '１．５',
      '1e3',
      '+5',
      '--5',
      '5-',
      '1 000',
      '\u200F-5',
      '十二',
    ])
      expect(integerDigits(text)).toBeUndefined();
  });

  it('leaves out white space and the language group mark of a paste where it groups, and nothing else', () => {
    expect(groupMarkOf('en')).toBe(',');
    expect(groupMarkOf('de-DE')).toBe('.');
    expect(withoutGrouping(' 9 007\u202F199 254 ', ',')).toBe('9007199254');
    expect(withoutGrouping('9.007.199', '.')).toBe('9007199');
    expect(withoutGrouping('-1,234,567', ',')).toBe('-1234567');
    expect(withoutGrouping('12,34,567', ',')).toBe('1234567');
    expect(withoutGrouping('١٬٢٣٤', '٬')).toBe('١٢٣٤');
    expect(withoutGrouping('1.5', ',')).toBe('1.5');
    expect(withoutGrouping('1.5', '')).toBe('1.5');
    // A mark that groups nothing stays, and the paste is refused.
    for (const text of ['1,5', '1,23', ',5', '5,', '1234,567', '1,2345'])
      expect(withoutGrouping(text, ',')).toBe(text);
    expect(withoutGrouping('12.50', '.')).toBe('12.50');
  });

  it('reads the digits as the number a double holds, else their text', () => {
    expect(exactValueOf('0.12345678901234567891')).toBe(
      '0.12345678901234567891',
    );
    expect(exactValueOf('-12.50')).toBe(-12.5);
    expect(exactValueOf('.5')).toBe(0.5);
    for (const draft of ['1.', '.', '-.'])
      expect(exactValueOf(draft)).toBeUndefined();
    expect(exactValueOf('')).toBeNull();
    expect(exactValueOf('-')).toBeUndefined();
    expect(exactValueOf('007')).toBe(7);
    expect(exactValueOf('-0042')).toBe(-42);
    expect(exactValueOf('9007199254740993')).toBe('9007199254740993');
    expect(exactValueOf('9'.repeat(308))).toBe('9'.repeat(308));
    expect(exactValueOf('9'.repeat(309))).toBe('9'.repeat(309));
    expect(exactValueOf('9'.repeat(400))).toBe('9'.repeat(400));
    expect(exactValueOf('9'.repeat(401))).toBeUndefined();
    expect(isExactNumberText(`0.${'0'.repeat(349)}1`)).toBe(true);
    expect(isExactNumberText(`0.${'0'.repeat(399)}1`)).toBe(true);
    expect(isExactNumberText(`0.${'0'.repeat(400)}1`)).toBe(false);
    expect(isExactNumberText(`1${'0'.repeat(307)}`)).toBe(true);
    expect(isExactNumberText(`1${'0'.repeat(308)}`)).toBe(true);
    expect(isExactNumberText(`1${'0'.repeat(399)}`)).toBe(true);
    expect(isExactNumberText(`1${'0'.repeat(400)}`)).toBe(false);
  });
});

describe('the digits box of a decimal field (#9959)', () => {
  it("names the surface language's decimal mark", () => {
    expect(decimalMarkOf('en')).toBe('.');
    expect(decimalMarkOf('de-DE')).toBe(',');
    expect(decimalMarkOf('ar-EG')).toBe('٫');
  });

  it('takes a leading minus, digits and one decimal mark of the language, written as a point', () => {
    expect(decimalDigits('-١٢٫٥', '٫')).toBe('-12.5');
    expect(decimalDigits('\u22121,5', ',')).toBe('-1.5');
    expect(decimalDigits('12.', '.')).toBe('12.');
    expect(decimalDigits('', '.')).toBe('');
    expect(decimalDigits('-', '.')).toBe('-');
    for (const [text, mark] of [
      ['1.5', ','],
      ['1,5', '.'],
      ['1.2.3', '.'],
      ['1,2,3', ','],
      ['1e3', '.'],
      ['+5', '.'],
      ['12%', '.'],
      ['1 000', '.'],
      ['１．５', '.'],
    ] as const)
      expect(decimalDigits(text, mark)).toBeUndefined();
  });

  it('leaves out the grouping of a pasted decimal before its fraction', () => {
    expect(withoutGrouping('9,007,199.25', ',', '.')).toBe('9007199.25');
    expect(withoutGrouping('1.234,5', '.', ',')).toBe('1234,5');
    expect(withoutGrouping('1,234.5', ',')).toBe('1,234.5');
    for (const text of ['1,5', '1,23.5', '1,234.5,6'])
      expect(withoutGrouping(text, ',', '.')).toBe(text);
  });
});

describe("a number field's text in the surface language (#9960)", () => {
  it('reads digits, the grouping withoutGrouping takes and one decimal mark, as a JSON number', () => {
    expect(localeNumberText('1,234.5', ',', '.')).toBe('1234.5');
    expect(localeNumberText(' -1.234,5 ', '.', ',')).toBe('-1234.5');
    expect(localeNumberText('12,34,567', ',', '.')).toBe('1234567');
    expect(localeNumberText('1234567', ',', '.')).toBe('1234567');
    expect(localeNumberText('\u22121.', ',', '.')).toBe('-1');
    expect(localeNumberText('.5', ',', '.')).toBe('0.5');
    expect(localeNumberText('١٬٢٣٤٫٥', '٬', '٫')).toBe('1234.5');
    expect(localeNumberText('1 234,5', '\u202F', ',')).toBe('1234.5');
    expect(localeNumberText('007', ',', '.')).toBe('7');
    // A plus sign is no mistake: the number field took it on main.
    expect(localeNumberText('+5', ',', '.')).toBe('5');
    expect(localeNumberText('+-5', ',', '.')).toBeUndefined();
  });

  it('refuses a misplaced group or decimal mark, and anything else', () => {
    for (const [text, group, decimal] of [
      ['1,5', ',', '.'],
      ['1.2.3', ',', '.'],
      ['12%', ',', '.'],
      ['1.5', '.', ','],
      ['1,234,5', ',', '.'],
      ['1e3', ',', '.'],
      ['-', ',', '.'],
      ['.', ',', '.'],
      ['', ',', '.'],
    ] as const)
      expect(localeNumberText(text, group, decimal)).toBeUndefined();
  });
});

describe('a number’s text in a language that groups nothing', () => {
  it('reads the digits whole, and no digit at all as no number', () => {
    expect(localeNumberText('1234.5', '', '.')).toBe('1234.5');
    expect(localeNumberText('1,234', '', '.')).toBeUndefined();
    expect(localeNumberText('.', ',', '.')).toBeUndefined();
    expect(localeNumberText('-', ',', '.')).toBeUndefined();
  });
});

describe('309-digit exact text never leaks Infinity, NaN, wrong 0, or undefined', () => {
  const big309 = '9'.repeat(309) as `${number}`;
  const big310a = `1${'0'.repeat(309)}` as `${number}`;
  const big310b = `2${'0'.repeat(309)}` as `${number}`;

  it('formatNumber returns the raw exact digits instead of ∞ across plain, percent, and unit styles', () => {
    expect(formatNumber(big309, undefined, 'en-US')).toBe(big309);
    expect(formatNumber(big309, { style: 'percent' }, 'en-US')).toBe(big309);
    expect(
      formatNumber(big309, { style: 'unit', unit: 'second' }, 'en-US'),
    ).toBe(big309);
  });

  it('projectSummaries returns null instead of Infinity for page AVG over 309-digit exact text', () => {
    const def = ordersDefinition();
    const summary = projectSummaries(
      def,
      recordConfig({
        summaries: [{ field: 'amount', function: AggregationFunctions.AVG }],
      }),
      {
        scope: 'page',
        rows: [
          { id: '1', amount: big309 },
          { id: '2', amount: big309 },
        ],
      },
    );
    expect(summary.cells[0]?.value).toBeNull();
  });

  it('metricMath (changeOf, deltaOf, derived expressions) never emits Infinity, NaN, or wrong 0', () => {
    expect(changeOf(big310a, big309)).toEqual({ delta: 1, ratio: null });
    expect(changeOf(5, 0)).toEqual({ delta: 5, ratio: null });
    expect(changeOf(1e308, -1e308)).toBeNull();
    expect(changeOf(1e308, 1e-308)).toEqual({ delta: 1e308, ratio: null });
    expect(
      changeOf(`1${'0'.repeat(308)}` as `${number}`, '1e-308' as `${number}`),
    ).toBeNull();
    expect(deltaOf(10, 5, 'delta')).toBe(5);
    expect(deltaOf(10, 5, 'percent')).toBe(1);
    expect(deltaOf(10, 0, 'percent')).toBeNull();
    expect(deltaOf(big310b, big309, 'percent')).toBeNull();
    expect(deltaOf(big310a, big309, 'percent')).toBeNull();
    expect(deltaOf(1e308, -1e308, 'delta')).toBeNull();
    expect(deltaOf(1e308, 1e-308, 'percent')).toBeNull();
    expect(deltaOf(big309, '1', 'percent')).toBeNull();
    expect(
      deltaOf(
        `1${'0'.repeat(308)}` as `${number}`,
        `0.${'0'.repeat(307)}1` as `${number}`,
        'percent',
      ),
    ).toBeNull();

    const config: AnalysisViewConfig = analysisConfig({
      groups: [],
      metrics: [
        {
          alias: 'big',
          type: AggregationMetricTypes.NUMERIC,
          function: AggregationFunctions.SUM,
          expression: {
            type: AggregationExpressionTypes.FIELD,
            field: 'amount',
          },
        },
        { alias: 'cnt', type: AggregationMetricTypes.COUNT },
        {
          alias: 'nonExactAdd',
          type: AggregationMetricTypes.DERIVED,
          expression: {
            type: DerivedExpressionTypes.BINARY,
            operator: AggregationExpressionOperators.ADD,
            left: { type: DerivedExpressionTypes.CONSTANT, value: 1e308 },
            right: { type: DerivedExpressionTypes.CONSTANT, value: 1e308 },
          },
        },
        {
          alias: 'nonExactAddOk',
          type: AggregationMetricTypes.DERIVED,
          expression: {
            type: DerivedExpressionTypes.BINARY,
            operator: AggregationExpressionOperators.ADD,
            left: { type: DerivedExpressionTypes.CONSTANT, value: 3 },
            right: { type: DerivedExpressionTypes.CONSTANT, value: 4 },
          },
        },
        {
          alias: 'nonExactSub',
          type: AggregationMetricTypes.DERIVED,
          expression: {
            type: DerivedExpressionTypes.BINARY,
            operator: AggregationExpressionOperators.SUBTRACT,
            left: { type: DerivedExpressionTypes.CONSTANT, value: 1e308 },
            right: { type: DerivedExpressionTypes.CONSTANT, value: -1e308 },
          },
        },
        {
          alias: 'nonExactSubOk',
          type: AggregationMetricTypes.DERIVED,
          expression: {
            type: DerivedExpressionTypes.BINARY,
            operator: AggregationExpressionOperators.SUBTRACT,
            left: { type: DerivedExpressionTypes.CONSTANT, value: 9 },
            right: { type: DerivedExpressionTypes.CONSTANT, value: 4 },
          },
        },
        {
          alias: 'div',
          type: AggregationMetricTypes.DERIVED,
          expression: {
            type: DerivedExpressionTypes.BINARY,
            operator: AggregationExpressionOperators.DIVIDE,
            left: { type: DerivedExpressionTypes.METRIC_REF, metric: 'cnt' },
            right: { type: DerivedExpressionTypes.METRIC_REF, metric: 'big' },
          },
        },
        {
          alias: 'divZero',
          type: AggregationMetricTypes.DERIVED,
          expression: {
            type: DerivedExpressionTypes.BINARY,
            operator: AggregationExpressionOperators.DIVIDE,
            left: { type: DerivedExpressionTypes.METRIC_REF, metric: 'cnt' },
            right: { type: DerivedExpressionTypes.CONSTANT, value: 0 },
          },
        },
        {
          alias: 'divOverflow',
          type: AggregationMetricTypes.DERIVED,
          expression: {
            type: DerivedExpressionTypes.BINARY,
            operator: AggregationExpressionOperators.DIVIDE,
            left: { type: DerivedExpressionTypes.CONSTANT, value: 1e308 },
            right: { type: DerivedExpressionTypes.CONSTANT, value: 1e-308 },
          },
        },
        {
          alias: 'mul',
          type: AggregationMetricTypes.DERIVED,
          expression: {
            type: DerivedExpressionTypes.BINARY,
            operator: AggregationExpressionOperators.MULTIPLY,
            left: { type: DerivedExpressionTypes.METRIC_REF, metric: 'big' },
            right: { type: DerivedExpressionTypes.CONSTANT, value: 2 },
          },
        },
        {
          alias: 'mulRight',
          type: AggregationMetricTypes.DERIVED,
          expression: {
            type: DerivedExpressionTypes.BINARY,
            operator: AggregationExpressionOperators.MULTIPLY,
            left: { type: DerivedExpressionTypes.CONSTANT, value: 2 },
            right: { type: DerivedExpressionTypes.METRIC_REF, metric: 'big' },
          },
        },
        {
          alias: 'mulOverflow',
          type: AggregationMetricTypes.DERIVED,
          expression: {
            type: DerivedExpressionTypes.BINARY,
            operator: AggregationExpressionOperators.MULTIPLY,
            left: { type: DerivedExpressionTypes.CONSTANT, value: 1e308 },
            right: { type: DerivedExpressionTypes.CONSTANT, value: 2 },
          },
        },
        {
          alias: 'ratio',
          type: AggregationMetricTypes.DERIVED,
          expression: {
            type: DerivedExpressionTypes.BINARY,
            operator: AggregationExpressionOperators.DIVIDE,
            left: { type: DerivedExpressionTypes.METRIC_REF, metric: 'big' },
            right: { type: DerivedExpressionTypes.METRIC_REF, metric: 'big' },
          },
        },
      ],
    });
    const big308 = '9'.repeat(308) as `${number}`;
    const projected = summed(
      config,
      [
        { big: big308, cnt: 5 },
        { big: big308, cnt: 5 },
      ],
      () => [],
      ['big'],
    );
    expect(projected.big).toBe(`1${'9'.repeat(307)}8`);
    expect(projected.nonExactAdd).toBeNull();
    expect(projected.nonExactAddOk).toBe(7);
    expect(projected.nonExactSub).toBeNull();
    expect(projected.nonExactSubOk).toBe(5);
    expect(projected.div).toBeNull();
    expect(projected.divZero).toBeNull();
    expect(projected.divOverflow).toBeNull();
    expect(projected.mul).toBeNull();
    expect(projected.mulRight).toBeNull();
    expect(projected.mulOverflow).toBeNull();
    expect(projected.ratio).toBeNull();
  });

  it('foldOther returns null instead of Infinity or NaN when totals or parts exceed double range', () => {
    const config: AnalysisViewConfig = analysisConfig({
      groups: [
        { alias: 'day', field: 'day', type: AggregationGroupTypes.TERMS },
        { alias: 'region', field: 'region', type: AggregationGroupTypes.TERMS },
      ],
      metrics: [
        {
          alias: 'sum',
          type: AggregationMetricTypes.NUMERIC,
          function: AggregationFunctions.SUM,
          expression: {
            type: AggregationExpressionTypes.FIELD,
            field: 'amount',
          },
        },
      ],
      chart: {
        type: 'bar',
        cartesian: { x: 'day', splitBy: 'region', series: [{ metric: 'sum' }] },
      },
    });
    const count = CHART_COLOR_SLOTS + 2;
    const series = Array.from({ length: count }, (_, i) => ({
      key: `s${i}`,
      label: `S${i}`,
      metric: 'sum',
    }));
    const values = Object.fromEntries(series.map((s, i) => [s.key, count - i]));
    const readOff = new Map([
      ['s0', new Map([['2026-01-01', { day: '2026-01-01', sum: big309 }]])],
    ]);
    const result = foldOther(
      {
        type: 'cartesian',
        chart: 'bar',
        series,
        points: [{ x: '2026-01-01', values }],
      },
      config,
      [{ day: '2026-01-01', sum: 1000 }],
      ['sum'],
      readOff,
    );
    expect(result.points[0]?.values[OTHER_SERIES_KEY]).toBeNull();

    // Cancelling 309-digit parts leave a finite rest without clamping against an infinite scale.
    const cancellingReadOff = new Map([
      ['s0', new Map([['2026-01-01', { day: '2026-01-01', sum: big309 }]])],
      [
        's1',
        new Map([
          [
            '2026-01-01',
            { day: '2026-01-01', sum: `-${big309}` as `${number}` },
          ],
        ]),
      ],
    ]);
    const cancelled = foldOther(
      {
        type: 'cartesian',
        chart: 'bar',
        series,
        points: [{ x: '2026-01-01', values }],
      },
      config,
      [{ day: '2026-01-01', sum: 1000 }],
      ['sum'],
      cancellingReadOff,
    );
    expect(cancelled.points[0]?.values[OTHER_SERIES_KEY]).toBe(
      1000 -
        (count - 2 + (count - 3) + (count - 4) + (count - 5) + (count - 6)),
    );
  });

  it('numberFieldKind.describe returns blank when a BETWEEN bound is unreadable on a non-exact field', () => {
    const field: FieldDefinition = {
      name: 'qty',
      label: 'Qty',
      kind: 'number',
    };
    const described = numberFieldKind.describe({
      leaf: {
        field: 'qty',
        operator: FilterOperators.BETWEEN,
        value: [5, big309],
      },
      field,
      kinds: builtinFieldKindRegistry,
    });
    expect(described).toEqual({ text: 'Qty', value: { kind: 'blank' } });
  });
});
