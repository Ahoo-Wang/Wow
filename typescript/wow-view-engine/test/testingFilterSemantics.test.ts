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
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import {
  FilterOperator,
  StringComparison,
  type FilterExpression,
} from '@ahoo-wang/wow-client/dsl';
import type { RecordData } from '../src/index.js';
import { matches } from '../src/testing/index.js';
import { memoryRecords } from './fixtures/wowTck.js';

/**
 * Wow's semantics matrix, case for case: `FilterSemantics.CASES`, which the
 * TCK's `QueryBackendSpec` runs against every backend with one stored record
 * per probe. The expected matches are MongoDB's, the canonical backend, but
 * where `FilterSemantics` says otherwise. A change there is copied here; the
 * last test holds both the case ids and each case's expected probe set.
 */
const FILTER_SEMANTICS = resolve(
  dirname(fileURLToPath(import.meta.url)),
  '../../../query/query-tck/src/main/kotlin/me/ahoo/wow/query/tck/FilterSemantics.kt',
);

/** A probe's stored value; `MISSING` leaves the field out of the record. */
const MISSING = Symbol('missing');

type Shape = 'string' | 'number' | 'array' | 'epochs';

/** The text of `SemanticProbe.METACHARACTERS`. */
const METACHARACTERS_TEXT = '(.*)[+?]{|}^$\\-/#@&~<>%"';

/** The probes of letter case and of regex operators, matched by every negation/presence case. */
const UNICODE = [
  'nonAscii',
  'dottedCapitalI',
  'finalSigma',
  'longS',
  'sigmaPositions',
  'microSign',
  'titlecase',
  'metacharacters',
] as const;

/** `SemanticProbe.ALL`, and the state field each shape is stored in. */
const PROBES: Record<
  Shape,
  { field: string; values: Record<string, unknown> }
> = {
  string: {
    field: 'state.data',
    values: {
      missing: MISSING,
      null: null,
      empty: '',
      value: 'Wow',
      caseVariant: 'wow',
      other: 'Other',
      trailingNewline: 'Wow\n',
      nonAscii: 'Ärger',
      dottedCapitalI: 'İstanbul',
      finalSigma: 'ΟΔΟΣ',
      longS: 'Maſſe',
      sigmaPositions: 'Σίσυφος',
      microSign: '5µm',
      titlecase: 'ǅemil',
      metacharacters: METACHARACTERS_TEXT,
    },
  },
  number: {
    field: 'state.createdAt',
    values: { missing: MISSING, null: null, one: 1, two: 2, three: 3 },
  },
  array: {
    field: 'state.keywords',
    values: {
      missing: MISSING,
      null: null,
      empty: [],
      value: ['Wow'],
      valueAndOther: ['Wow', 'Other'],
      other: ['Other'],
      nullElement: [null, 'Wow'],
    },
  },
  epochs: {
    field: 'state.visitedAt',
    values: {
      missing: MISSING,
      null: null,
      empty: [],
      within: [1767225600000],
      around: [-2208988800000, 4102444800000],
      withinAndAround: [4102444800000, 1767225600000, -2208988800000],
      nullElement: [null, 1767225600000],
      scalar: 1767225600000,
    },
  },
};

type Case = [
  id: string,
  shape: Shape,
  matches: string[],
  filter: (field: string) => FilterExpression,
];

const f = (filter: Record<string, unknown>) => filter as FilterExpression;
const text =
  (op: FilterOperator, value: string, ignoreCase = false) =>
  (field: string) =>
    f({
      op,
      field,
      value,
      ...(ignoreCase
        ? { stringComparison: StringComparison.CASE_INSENSITIVE }
        : {}),
    });
const valued = (op: FilterOperator, value: unknown) => (field: string) =>
  f({ op, field, value });
const listed = (op: FilterOperator, values: unknown[]) => (field: string) =>
  f({ op, field, values });
const bare = (op: FilterOperator) => (field: string) => f({ op, field });
const between = (lowerBound: unknown, upperBound: unknown) => (field: string) =>
  f({ op: FilterOperator.BETWEEN, field, lowerBound, upperBound });
const not = (filter: (field: string) => FilterExpression) => (field: string) =>
  f({ op: FilterOperator.NOR, operands: [filter(field)] });

/** The first days of 2000 and 2050. */
const YEAR_2000 = 946_684_800_000;
const YEAR_2050 = 2_524_608_000_000;

/** `FilterSemantics.CASES`. */
const CASES: Case[] = [
  // Equality is exact and case-sensitive; negations match records without the field.
  ['string.eq', 'string', ['value'], valued(FilterOperator.EQ, 'Wow')],
  [
    'string.eq-null',
    'string',
    ['missing', 'null'],
    valued(FilterOperator.EQ, null),
  ],
  [
    'string.ne',
    'string',
    [
      'missing',
      'null',
      'empty',
      'caseVariant',
      'other',
      'trailingNewline',
      ...UNICODE,
    ],
    valued(FilterOperator.NE, 'Wow'),
  ],
  [
    'string.ne-null',
    'string',
    ['empty', 'value', 'caseVariant', 'other', 'trailingNewline', ...UNICODE],
    valued(FilterOperator.NE, null),
  ],
  [
    'string.in',
    'string',
    ['value', 'other'],
    listed(FilterOperator.IN, ['Wow', 'Other']),
  ],
  [
    'string.not-in',
    'string',
    ['missing', 'null', 'empty', 'caseVariant', 'trailingNewline', ...UNICODE],
    listed(FilterOperator.NOT_IN, ['Wow', 'Other']),
  ],
  // Literal matches: case-sensitive unless asked otherwise; never match a missing or null field.
  [
    'string.contains',
    'string',
    ['value', 'caseVariant', 'trailingNewline'],
    text(FilterOperator.CONTAINS, 'o'),
  ],
  [
    'string.contains-ignore-case',
    'string',
    ['value', 'caseVariant', 'other', 'trailingNewline'],
    text(FilterOperator.CONTAINS, 'o', true),
  ],
  [
    'string.starts-with',
    'string',
    ['value', 'trailingNewline'],
    text(FilterOperator.STARTS_WITH, 'W'),
  ],
  [
    'string.starts-with-ignore-case',
    'string',
    ['value', 'caseVariant', 'trailingNewline'],
    text(FilterOperator.STARTS_WITH, 'W', true),
  ],
  ['string.ends-with', 'string', [], text(FilterOperator.ENDS_WITH, 'OW')],
  [
    'string.ends-with-exact-case',
    'string',
    ['value', 'caseVariant'],
    text(FilterOperator.ENDS_WITH, 'ow'),
  ],
  [
    'string.ends-with-ignore-case',
    'string',
    ['value', 'caseVariant'],
    text(FilterOperator.ENDS_WITH, 'OW', true),
  ],
  // Letter case outside ASCII: ignored by Unicode's simple case folding, letter by letter.
  [
    'string.starts-with-non-ascii',
    'string',
    ['nonAscii'],
    text(FilterOperator.STARTS_WITH, 'Är'),
  ],
  [
    'string.starts-with-non-ascii-exact-case',
    'string',
    [],
    text(FilterOperator.STARTS_WITH, 'är'),
  ],
  [
    'string.contains-ignore-case-non-ascii',
    'string',
    ['nonAscii'],
    text(FilterOperator.CONTAINS, 'äR', true),
  ],
  [
    'string.starts-with-ignore-case-non-ascii',
    'string',
    ['nonAscii'],
    text(FilterOperator.STARTS_WITH, 'äR', true),
  ],
  [
    'string.ends-with-ignore-case-non-ascii',
    'string',
    ['nonAscii'],
    text(FilterOperator.ENDS_WITH, 'äRGER', true),
  ],
  // `İ` folds with no other character: `İstanbul` does not start with `is`, but it does with `İS`.
  [
    'string.starts-with-ignore-case-dotted-i',
    'string',
    [],
    text(FilterOperator.STARTS_WITH, 'is', true),
  ],
  [
    'string.starts-with-ignore-case-dotted-capital-i',
    'string',
    ['dottedCapitalI'],
    text(FilterOperator.STARTS_WITH, 'İS', true),
  ],
  // The dotless `ı` folds with no other letter either, and `İ` meets only itself.
  [
    'string.contains-ignore-case-dotless-i',
    'string',
    [],
    text(FilterOperator.CONTAINS, 'ı', true),
  ],
  [
    'string.contains-ignore-case-dotted-capital-i',
    'string',
    ['dottedCapitalI'],
    text(FilterOperator.CONTAINS, 'İ', true),
  ],
  // `Σ`, `σ` and `ς` fold together wherever they stand in the word.
  [
    'string.ends-with-ignore-case-final-sigma',
    'string',
    ['finalSigma', 'sigmaPositions'],
    text(FilterOperator.ENDS_WITH, 'ος', true),
  ],
  [
    'string.starts-with-ignore-case-final-sigma-form',
    'string',
    ['sigmaPositions'],
    text(FilterOperator.STARTS_WITH, 'ς', true),
  ],
  [
    'string.contains-ignore-case-capital-sigma',
    'string',
    ['finalSigma', 'sigmaPositions'],
    text(FilterOperator.CONTAINS, 'Σ', true),
  ],
  [
    'string.contains-ignore-case-medial-sigma',
    'string',
    ['sigmaPositions'],
    text(FilterOperator.CONTAINS, 'ΣΥ', true),
  ],
  // The letters a lowercase mapping leaves apart and the folding joins: `ſ` and `s`, `µ` and `μ`.
  [
    'string.contains-ignore-case-long-s',
    'string',
    ['longS'],
    text(FilterOperator.CONTAINS, 'SS', true),
  ],
  [
    'string.contains-ignore-case-micro-sign',
    'string',
    ['microSign'],
    text(FilterOperator.CONTAINS, 'μ', true),
  ],
  // A letter of three cases meets each of the others.
  [
    'string.starts-with-ignore-case-titlecase-upper',
    'string',
    ['titlecase'],
    text(FilterOperator.STARTS_WITH, 'Ǆ', true),
  ],
  [
    'string.starts-with-ignore-case-titlecase-lower',
    'string',
    ['titlecase'],
    text(FilterOperator.STARTS_WITH, 'ǆ', true),
  ],
  // An operand's punctuation is literal, never an operator of the store's regular expressions.
  [
    'string.contains-ignore-case-metacharacters',
    'string',
    ['metacharacters'],
    text(FilterOperator.CONTAINS, METACHARACTERS_TEXT, true),
  ],
  [
    'string.contains-ignore-case-dot',
    'string',
    [],
    text(FilterOperator.CONTAINS, 'W.W', true),
  ],
  [
    'string.starts-with-ignore-case-star',
    'string',
    [],
    text(FilterOperator.STARTS_WITH, 'Q*', true),
  ],
  [
    'string.ends-with-ignore-case-dollar',
    'string',
    ['metacharacters'],
    text(FilterOperator.ENDS_WITH, '$\\-/#@&~<>%"', true),
  ],
  // Presence: null and missing are both "null"; only a missing field does not exist.
  [
    'string.is-null',
    'string',
    ['missing', 'null'],
    bare(FilterOperator.IS_NULL),
  ],
  [
    'string.is-not-null',
    'string',
    ['empty', 'value', 'caseVariant', 'other', 'trailingNewline', ...UNICODE],
    bare(FilterOperator.IS_NOT_NULL),
  ],
  [
    'string.exists',
    'string',
    [
      'null',
      'empty',
      'value',
      'caseVariant',
      'other',
      'trailingNewline',
      ...UNICODE,
    ],
    bare(FilterOperator.EXISTS),
  ],
  ['string.not-exists', 'string', ['missing'], bare(FilterOperator.NOT_EXISTS)],
  [
    'string.is-empty-string',
    'string',
    ['empty'],
    bare(FilterOperator.IS_EMPTY_STRING),
  ],
  [
    'string.is-not-empty-string',
    'string',
    ['value', 'caseVariant', 'other', 'trailingNewline', ...UNICODE],
    bare(FilterOperator.IS_NOT_EMPTY_STRING),
  ],
  // Ranges never match a missing or null field.
  ['number.eq', 'number', ['two'], valued(FilterOperator.EQ, 2)],
  [
    'number.ne',
    'number',
    ['missing', 'null', 'one', 'three'],
    valued(FilterOperator.NE, 2),
  ],
  ['number.in', 'number', ['one', 'three'], listed(FilterOperator.IN, [1, 3])],
  ['number.gt', 'number', ['two', 'three'], valued(FilterOperator.GT, 1)],
  ['number.gte', 'number', ['two', 'three'], valued(FilterOperator.GTE, 2)],
  ['number.lt', 'number', ['one'], valued(FilterOperator.LT, 2)],
  ['number.lte', 'number', ['one', 'two'], valued(FilterOperator.LTE, 2)],
  ['number.between', 'number', ['two', 'three'], between(2, 3)],
  // Arrays: a scalar operand matches any element; an array operand of EQ matches the whole array exactly.
  [
    'array.eq',
    'array',
    ['value', 'valueAndOther', 'nullElement'],
    valued(FilterOperator.EQ, 'Wow'),
  ],
  [
    'array.eq-array',
    'array',
    ['valueAndOther'],
    valued(FilterOperator.EQ, ['Wow', 'Other']),
  ],
  [
    'array.ne',
    'array',
    ['missing', 'null', 'empty', 'other'],
    valued(FilterOperator.NE, 'Wow'),
  ],
  [
    'array.in',
    'array',
    ['valueAndOther', 'other'],
    listed(FilterOperator.IN, ['Other']),
  ],
  [
    'array.not-in',
    'array',
    ['missing', 'null', 'empty', 'value', 'nullElement'],
    listed(FilterOperator.NOT_IN, ['Other']),
  ],
  [
    'array.contains-all',
    'array',
    ['valueAndOther'],
    listed(FilterOperator.CONTAINS_ALL, ['Wow', 'Other']),
  ],
  [
    'array.contains-all-single',
    'array',
    ['value', 'valueAndOther', 'nullElement'],
    listed(FilterOperator.CONTAINS_ALL, ['Wow']),
  ],
  // An empty array is present, not null, and the only empty collection. An array holding a null element is
  // present and not null too: presence asks about the field's value, not its elements (#7321, #10518).
  ['array.is-empty', 'array', ['empty'], bare(FilterOperator.IS_EMPTY)],
  ['array.is-null', 'array', ['missing', 'null'], bare(FilterOperator.IS_NULL)],
  [
    'array.is-not-null',
    'array',
    ['empty', 'value', 'valueAndOther', 'other', 'nullElement'],
    bare(FilterOperator.IS_NOT_NULL),
  ],
  [
    'array.exists',
    'array',
    ['null', 'empty', 'value', 'valueAndOther', 'other', 'nullElement'],
    bare(FilterOperator.EXISTS),
  ],
  ['array.not-exists', 'array', ['missing'], bare(FilterOperator.NOT_EXISTS)],
  // A range asks one element for both its bounds: one element below it and one above are none within it.
  [
    'array.between',
    'array',
    ['value', 'valueAndOther', 'nullElement'],
    between('V', 'X'),
  ],
  ['array.between-elements', 'array', [], between('P', 'V')],
  [
    'array.not-between-elements',
    'array',
    [
      'missing',
      'null',
      'empty',
      'value',
      'valueAndOther',
      'other',
      'nullElement',
    ],
    not(between('P', 'V')),
  ],
  [
    'epochs.between',
    'epochs',
    ['within', 'withinAndAround', 'nullElement', 'scalar'],
    between(YEAR_2000, YEAR_2050),
  ],
  [
    'epochs.not-between',
    'epochs',
    ['missing', 'null', 'empty', 'around'],
    not(between(YEAR_2000, YEAR_2050)),
  ],
  // Two comparisons are two conditions, and an element for each meets both.
  [
    'epochs.gte-and-lt',
    'epochs',
    ['within', 'around', 'withinAndAround', 'nullElement', 'scalar'],
    field =>
      f({
        op: FilterOperator.AND,
        operands: [
          valued(FilterOperator.GTE, YEAR_2000)(field),
          valued(FilterOperator.LT, YEAR_2050)(field),
        ],
      }),
  ],
];

/** The cases of the matrix that are not copied yet, by the reason. */
const NOT_COPIED: Record<string, string[]> = {
  'The source refuses a calendar filter, which the engine never sends.': [
    'epochs.recent-days',
    'epochs.not-recent-days',
  ],
};

/** Parses every case id and its expected probe set from `FilterSemantics.kt`. */
function parseKotlinCases(source: string): Map<string, string[]> {
  const constants = new Map<string, string>();
  for (const [, name, value] of source.matchAll(
    /const val ([A-Z0-9_]+) = "([^"]+)"/g,
  )) {
    constants.set(name, value);
  }
  const unicodeMatch = /private val UNICODE = arrayOf\(([\s\S]*?)\)/m.exec(
    source,
  );
  const unicodeNames = (unicodeMatch?.[1] ?? '')
    .split(',')
    .map(token => token.trim())
    .filter(Boolean)
    .map(token => constants.get(token) ?? token);

  const cases = new Map<string, string[]>();
  const start = source.indexOf('val CASES: List<SemanticCase> = listOf(');
  const body = source.slice(start);
  for (const [, shape, id, rawArgs] of body.matchAll(
    /^ +(string|number|array|epochs)\("([\w-]+)"([^)]*)\)\s*\{/gm,
  )) {
    const probes = rawArgs
      .split(',')
      .map(token => token.trim())
      .filter(Boolean)
      .flatMap(token =>
        token === '*UNICODE' ? unicodeNames : [constants.get(token) ?? token],
      );
    cases.set(`${shape}.${id}`, probes.sort());
  }
  return cases;
}

/** One record per probe of a shape, as the TCK seeds them. */
function records(shape: Shape): RecordData[] {
  const [, key] = PROBES[shape].field.split('.');
  return Object.entries(PROBES[shape].values).map(([name, value]) => ({
    aggregateId: `semantic-${shape}-${name}`,
    probe: name,
    state: value === MISSING ? {} : { [key]: value },
  }));
}

describe('the semantics matrix (FilterSemantics)', () => {
  it.each(CASES)('%s', async (_, shape, expected, filter) => {
    const stored = records(shape);
    const condition = filter(PROBES[shape].field);
    const { list } = await memoryRecords(stored).paged({
      filter: condition,
      pagination: { index: 1, size: 100 },
    });
    expect(new Set(list.map(({ probe }) => probe))).toEqual(new Set(expected));
    // `matches` answers each record the same way.
    expect(
      new Set(
        stored
          .filter(record => matches(record, condition))
          .map(({ probe }) => probe),
      ),
    ).toEqual(new Set(expected));
  });

  it('copies every case of the matrix once with matching expectations, or says why not', () => {
    const stated = parseKotlinCases(readFileSync(FILTER_SEMANTICS, 'utf8'));
    expect(stated.size).toBeGreaterThanOrEqual(68);
    expect(
      [...CASES.map(([id]) => id), ...Object.values(NOT_COPIED).flat()].sort(),
    ).toEqual([...stated.keys()].sort());
    for (const [id, , expected] of CASES) {
      expect([...expected].sort(), `expectation for ${id}`).toEqual(
        stated.get(id),
      );
    }
  });
});
