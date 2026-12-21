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

import type {
  AggregationElement,
  AggregationExpression,
  AggregationMetric,
  AggregationQuery,
} from './dsl/aggregation/index.js';
import {
  pastNumbers,
  pastSafe,
  pastSafeIntegers,
  type TextNumbers,
} from './exactJson.js';
import { numberMarkAt } from './numberPaths.js';
import { recordNumbers } from './recordNumbers.js';
import { filterNumbers } from './filterNumbers.js';
import { havingNumbers } from './havingNumbers.js';

/**
 * The scope of each of an aggregation's elements, the prefix of the fields
 * read under it: the paths of the elements up to it, joined. The server
 * resolves an element's path, and every field read under it, relative to
 * the element before it (`AggregationResolution`).
 */
function elementScopes(
  elements: readonly AggregationElement[] | undefined,
): string[] {
  const scopes: string[] = [];
  let scope = '';
  for (const element of elements ?? []) {
    scope = `${scope}${element.path}.`;
    scopes.push(scope);
  }
  return scopes;
}

/** The scope of an aggregation's innermost element; the record's, `''`, without one. */
function innerScope(scopes: readonly string[]): string {
  return scopes[scopes.length - 1] ?? '';
}

/** The marks of each item of `items` by its index, those that mark something. */
function indexed<T>(
  items: readonly T[] | undefined,
  marks: (item: T, index: number) => TextNumbers | undefined,
): TextNumbers | undefined {
  return recordNumbers(
    Object.fromEntries(
      (items ?? []).map((item, index) => [String(index), marks(item, index)]),
    ),
  );
}

/**
 * The marks of a query's body that write each filter's exact operands as
 * the numbers they spell (internal, #7320, #7499): the root filter's, read
 * against the record; each element's, against that element; each metric's,
 * against the innermost element, as the server reads them; and each operand
 * of an aggregation's `having` given as a number's exact text (#9037).
 * `undefined` when nothing is marked.
 *
 * @param query - The query, as it is sent; any kind
 * @param records - The marks of the records the query reads
 */
export function bodyNumbers(
  query: object,
  records: TextNumbers | undefined,
): TextNumbers | undefined {
  const { filter, elements, metrics, having } =
    query as Partial<AggregationQuery>;
  const scopes = elementScopes(elements);
  const inner = innerScope(scopes);
  return recordNumbers({
    filter: filterNumbers(filter, records),
    elements: indexed(elements, (element, index) =>
      recordNumbers({
        filter: filterNumbers(element.filter, records, scopes[index]),
      }),
    ),
    metrics: indexed(metrics, metric =>
      recordNumbers({
        filter: filterNumbers(
          'filter' in metric ? metric.filter : undefined,
          records,
          inner,
        ),
      }),
    ),
    having: havingNumbers(having),
  });
}

/**
 * The field whose stored value a metric answers, a value of the field and
 * not a computed number: an `ANY`, `FIRST` or `LAST` metric's.
 */
function storedField(metric: AggregationMetric): string | undefined {
  return metric.type === 'any' ||
    metric.type === 'first' ||
    metric.type === 'last'
    ? metric.field
    : undefined;
}

/**
 * The field whose stored values a metric computes in their own decimals, as
 * every backend that stores them so does (`reference/query-language.md`): a
 * `MIN`, `MAX` or `SUM` of a plain field. Over an expression it is a
 * computed value, a double on every backend; an average is a ratio, and a
 * deviation or variance is computed in doubles.
 */
function exactlyComputedField(metric: AggregationMetric): string | undefined {
  if (
    metric.type !== 'numeric' ||
    (metric.function !== 'min' &&
      metric.function !== 'max' &&
      metric.function !== 'sum')
  ) {
    return undefined;
  }
  // A caller without types may leave the expression out: the service answers it.
  const expression: AggregationExpression | undefined = metric.expression;
  return expression?.type === 'field' ? expression.field : undefined;
}

/**
 * The marks of a metric's value read against the innermost element `inner`:
 * a stored value's are its field's; a `MIN`, `MAX` or `SUM` of a field read
 * exactly is read as its digits only past ±(2^53 − 1) (#9021), whatever the
 * field's own marks, so a safe one stays the `number` it always was; any
 * other is a number. A dataset's decimal field, read as its text only where
 * a double does not hold it (`pastDoubles`), computes a number as
 * before (#9023): only its integer reading, or a caller's own mark, makes
 * such a metric's digits exact.
 */
function metricMark(
  metric: AggregationMetric,
  records: TextNumbers | undefined,
  inner: string,
): TextNumbers | undefined {
  const stored = storedField(metric);
  if (stored !== undefined) return numberMarkAt(records, `${inner}${stored}`);
  const computed = exactlyComputedField(metric);
  if (computed === undefined) return undefined;
  const field = numberMarkAt(records, `${inner}${computed}`);
  if (field === true) return pastNumbers(true, true);
  return pastSafe(field) ? pastSafeIntegers() : undefined;
}

/**
 * The marks of an aggregation's rows (internal, #7045, #7499, #9021): the
 * alias of each value that is a value of a field the records' marks name,
 * read as its exact text: a `terms` group's key, its field read against the
 * innermost element or, with a `ROOT` scope, the record; an `ANY`, `FIRST`
 * or `LAST` metric's value, against the innermost element. A `MIN`, `MAX`
 * or `SUM` of such a field, against the innermost element, is read as its
 * digits past ±(2^53 − 1) and as a number within. Its rows are the query's own
 * shape, which no schema declares: only these keep their field's. Any other
 * computed value (a histogram's bucket, a count, an average) is a number.
 *
 * @param query - The aggregation, as it is sent
 * @param records - The marks of the records the query reads
 */
export function rowNumbers(
  query: AggregationQuery,
  records: TextNumbers | undefined,
): TextNumbers | undefined {
  const inner = innerScope(elementScopes(query.elements));
  const aliases = [
    ...(query.groupBy ?? []).flatMap(group =>
      group.type === 'terms' && group.field !== undefined
        ? [
            [
              group.alias,
              numberMarkAt(
                records,
                `${group.scope === 'root' ? '' : inner}${group.field}`,
              ),
            ] as const,
          ]
        : [],
    ),
    // A caller without types may leave `metrics` out: the service answers it.
    ...(query.metrics ?? []).map(
      metric => [metric.alias, metricMark(metric, records, inner)] as const,
    ),
  ];
  // Each alias read as its field is: a key of a field read past 2^53 only
  // as its text is a number below it (#8975).
  const marked = recordNumbers(Object.fromEntries(aliases));
  return marked === undefined ? undefined : { rows: { '*': marked } };
}
