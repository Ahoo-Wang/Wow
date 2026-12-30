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

import { Query } from 'mingo';
import type { AnyObject } from 'mingo/types';
import {
  ComparisonOperator,
  DeletionState,
  FilterOperator,
  SearchMode,
  StringComparison,
  TimeUnit,
  type ElementFilterExpression,
  type FilterExpression,
  type NowFilter,
} from '@ahoo-wang/wow-client/dsl';
import { hasDeletionScope } from '../model/deletionScope.js';
import type { RecordData } from '../model/record.js';
import { evaluated } from './expression.js';
import {
  compareCodePoints,
  compareHeldNumbers,
  exactHeldNumber,
  flattened,
  valuesAt,
} from './values.js';

type Filter = FilterExpression | ElementFilterExpression;

/**
 * Whether one document matches a filter, as `memorySource` reads it — the
 * question a test asks of a condition of its own, such as the one an old
 * screen used, to compare with what a view matched. Unlike a source, it
 * assumes nothing about deletion: without a `DELETION` condition a deleted
 * document is a candidate too. `now` is the clock `BEFORE_NOW` and
 * `AFTER_NOW` compare against, read once (the current time by default),
 * every time counted in epoch milliseconds.
 * @experimental
 */
export function matches(
  document: RecordData,
  filter: FilterExpression,
  options: { now?: () => Date } = {},
): boolean {
  return new Query(criteria(atNow(filter, options.now))).test(document);
}

/** `value <op> against`, for an `EXPRESSION` filter and a `having`. */
export function compares(
  operator: ComparisonOperator,
  value: number,
  against: number,
): boolean {
  switch (operator) {
    case ComparisonOperator.EQ:
      return value === against;
    case ComparisonOperator.NE:
      return value !== against;
    case ComparisonOperator.GT:
      return value > against;
    case ComparisonOperator.GTE:
      return value >= against;
    case ComparisonOperator.LT:
      return value < against;
    case ComparisonOperator.LTE:
      return value <= against;
    default:
      throw new Error(
        `The memory source does not compare with ${String(operator)}.`,
      );
  }
}

/**
 * A Wow source answers only the records that are not deleted unless the
 * query carries a `DELETION` filter of its own at the root or down its AND
 * chain (`QueryModelProfile.defaultScope`) — that reading is the
 * source's, not the caller's. A document without a `deleted` flag is not
 * deleted (`$ne: true`), where `wow-mongo` asks `deleted == false` of
 * snapshots that always carry the flag.
 */
export function withDeletionDefault(filter: FilterExpression): AnyObject {
  return hasDeletionScope(filter)
    ? criteria(filter)
    : { $and: [criteria(filter), { deleted: { $ne: true } }] };
}

const escape = (text: string) => text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

/**
 * Wow's filter as the MongoDB predicate `wow-mongo` compiles it
 * (`AbstractMongoFilterCompiler`), for `mingo` to evaluate: MongoDB's own
 * treatment of a missing field, an explicit null, array elements and case is
 * then the answer — the semantics matrix Wow holds every backend to
 * (`FilterSemantics`, which is MongoDB's but where it says otherwise). What
 * has no translation is refused, so a query the source cannot answer fails
 * rather than answering something plausible and wrong.
 *
 * An `ELEMENT_MATCH` predicate names the element's own fields, relative to
 * it, as `$elemMatch` does.
 */
export function criteria(filter: Filter): AnyObject {
  switch (filter.op) {
    case FilterOperator.MATCH_ALL:
      return {};
    case FilterOperator.MATCH_NONE:
      return { $nor: [{}] };
    // A computed value compared with a number: a record the expression has
    // no value for never matches, as wow-mongo's `$expr` guards it.
    case FilterOperator.EXPRESSION: {
      const { expression, comparison, value } = filter;
      return {
        $where: function (this: unknown) {
          const computed = evaluated(expression, this);
          return computed !== null && compares(comparison, computed, value);
        },
      };
    }
    // The logical and comparison operators carry MongoDB's names in capitals.
    case FilterOperator.AND:
    case FilterOperator.OR:
    case FilterOperator.NOR:
      return {
        [`$${filter.op.toLowerCase()}`]: filter.operands.map(criteria),
      };
    case FilterOperator.EQ:
    case FilterOperator.NE:
      return {
        [filter.field]: { [`$${filter.op.toLowerCase()}`]: filter.value },
      };
    case FilterOperator.GT:
    case FilterOperator.GTE:
    case FilterOperator.LT:
    case FilterOperator.LTE:
      return comparisonCriteria(filter.field, filter.op, filter.value);
    // One value within both bounds: of an array one element meets both, where
    // MongoDB takes an element for each comparison.
    case FilterOperator.BETWEEN:
      return betweenCriteria(
        filter.field,
        filter.lowerBound,
        filter.upperBound,
      );
    case FilterOperator.IN:
      return { [filter.field]: { $in: filter.values } };
    case FilterOperator.NOT_IN:
      return { [filter.field]: { $nin: filter.values } };
    case FilterOperator.CONTAINS_ALL:
      return { [filter.field]: { $all: filter.values } };
    // The snapshot's own envelope, which the metadata operators name without
    // a field.
    case FilterOperator.AGGREGATE_ID:
      return { aggregateId: { $eq: filter.value } };
    case FilterOperator.AGGREGATE_IDS:
      return { aggregateId: { $in: filter.values } };
    case FilterOperator.OWNER_ID:
      return { ownerId: { $eq: filter.value } };
    // Literal matches through an escaped regular expression.
    case FilterOperator.CONTAINS:
    case FilterOperator.STARTS_WITH:
    case FilterOperator.ENDS_WITH: {
      const text = escape(filter.value);
      const pattern =
        filter.op === FilterOperator.STARTS_WITH
          ? `^${text}`
          : filter.op === FilterOperator.ENDS_WITH
            ? `${text}$`
            : text;
      const flags =
        filter.stringComparison === StringComparison.CASE_INSENSITIVE
          ? 'iu'
          : '';
      return { [filter.field]: new RegExp(pattern, flags) };
    }
    // `$size: 0`: only an actual empty array — a missing field or a null has
    // no size.
    case FilterOperator.IS_EMPTY:
      return { [filter.field]: { $size: 0 } };
    // `= null` matches null and a missing field, never an array holding a null
    // element (#7321, #10518); `!= null` is its negation, so every array matches.
    case FilterOperator.IS_NULL:
      return {
        $and: [
          { [filter.field]: { $eq: null } },
          { [filter.field]: { $not: { $type: 'array' } } },
        ],
      };
    case FilterOperator.IS_NOT_NULL:
      return {
        $or: [
          { [filter.field]: { $ne: null } },
          { [filter.field]: { $type: 'array' } },
        ],
      };
    // Wow lowers both before a store reads them (`FilterOperatorSpec`):
    // `= ""`, and `!= null AND != ""` — a missing or null field is not a
    // non-empty string.
    case FilterOperator.IS_EMPTY_STRING:
      return { [filter.field]: { $eq: '' } };
    case FilterOperator.IS_NOT_EMPTY_STRING:
      return {
        $and: [
          { [filter.field]: { $ne: null } },
          { [filter.field]: { $ne: '' } },
        ],
      };
    // Whether the path is there at all: a field holding null exists.
    case FilterOperator.EXISTS:
      return { [filter.field]: { $exists: true } };
    case FilterOperator.NOT_EXISTS:
      return { [filter.field]: { $exists: false } };
    case FilterOperator.DELETION:
      return filter.state === DeletionState.ALL
        ? {}
        : { deleted: { $eq: filter.state === DeletionState.DELETED } };
    // Full text over the fields the search names, without regard to case: a
    // phrase is the words together, in order; terms are any one of them.
    // MongoDB's text index decides relevance and stemming; this is the
    // literal reading of it.
    case FilterOperator.SEARCH: {
      if (!filter.fields?.length)
        throw new Error('The memory source searches named fields only.');
      const words =
        filter.mode === SearchMode.PHRASE
          ? [filter.query.trim()]
          : filter.query.trim().split(/\s+/);
      return {
        $or: filter.fields.flatMap(field =>
          words.map(word => ({
            [String(field)]: new RegExp(escape(word), 'iu'),
          })),
        ),
      };
    }
    case FilterOperator.ELEMENT_MATCH: {
      const { field } = filter;
      const predicate = new Query(criteria(filter.predicate));
      return {
        $where: function (this: unknown) {
          return valuesAt(this, field).some(
            value =>
              Array.isArray(value) &&
              value.some(
                element =>
                  element !== null &&
                  typeof element === 'object' &&
                  !Array.isArray(element) &&
                  predicate.test(element as AnyObject),
              ),
          );
        },
      };
    }
    default:
      throw new Error(
        `The memory source does not evaluate ${(filter as { op: string }).op}.`,
      );
  }
}

/**
 * Compares one candidate value against one range operand (`GT`/`GTE`/`LT`/`LTE`
 * or a bound of `BETWEEN`): numerically via {@link compareHeldNumbers} when
 * both sides are finite numbers or exact-held number texts, by Unicode code
 * point when both sides are strings, or `null` when incomparable.
 */
function compareRangeOperand(
  candidate: unknown,
  operand: unknown,
): number | null {
  const opNum = exactHeldNumber(operand);
  if (opNum !== null) {
    const candNum = exactHeldNumber(candidate);
    if (candNum !== null) return compareHeldNumbers(candNum, opNum);
  }
  if (typeof candidate === 'string' && typeof operand === 'string')
    return compareCodePoints(candidate, operand);
  return null;
}

function comparisonCriteria(
  field: string,
  operator: ComparisonOperator,
  value: unknown,
): AnyObject {
  if (exactHeldNumber(value) !== null || typeof value === 'string') {
    return {
      $where: function (this: unknown) {
        return flattened(valuesAt(this, field)).some(candidate => {
          const order = compareRangeOperand(candidate, value);
          return order !== null && compares(operator, order, 0);
        });
      },
    };
  }
  return { [field]: { [`$${String(operator).toLowerCase()}`]: value } };
}

function betweenCriteria(
  field: string,
  lowerBound: unknown,
  upperBound: unknown,
): AnyObject {
  const lowerComparable =
    exactHeldNumber(lowerBound) !== null || typeof lowerBound === 'string';
  const upperComparable =
    exactHeldNumber(upperBound) !== null || typeof upperBound === 'string';
  if (lowerComparable && upperComparable) {
    return {
      $where: function (this: unknown) {
        return flattened(valuesAt(this, field)).some(candidate => {
          const aboveLower = compareRangeOperand(candidate, lowerBound);
          if (aboveLower === null || aboveLower < 0) return false;
          const belowUpper = compareRangeOperand(candidate, upperBound);
          return belowUpper !== null && belowUpper <= 0;
        });
      },
    };
  }
  const within = { $gte: lowerBound, $lte: upperBound };
  return {
    $or: [
      { [field]: { $elemMatch: within } },
      { [field]: { $not: { $type: 'array' }, ...within } },
    ],
  };
}

/**
 * A query with every `BEFORE_NOW` / `AFTER_NOW` in it — at the root, in a
 * logical or element match, in a metric's or an element's filter — lowered
 * the way Wow's `FilterNormalizer` lowers them: to `LT` / `GT` against
 * `now + offset`, encoded as the field keeps its time: in the unit
 * `timeUnits` names for it, milliseconds otherwise. The clock is read once,
 * and only when the query holds one.
 */
export function atNow<Q>(
  query: Q,
  clock: () => Date = () => new Date(),
  timeUnits: FieldTimeUnits = {},
): Q {
  let now: number | undefined;
  const lower = (node: unknown): unknown => {
    if (Array.isArray(node)) return node.map(lower);
    if (node === null || typeof node !== 'object' || node instanceof RegExp)
      return node;
    const op = (node as { op?: unknown }).op;
    if (op === FilterOperator.BEFORE_NOW || op === FilterOperator.AFTER_NOW) {
      now ??= clock().getTime();
      return nowComparison(node as NowFilter, now, timeUnits);
    }
    return Object.fromEntries(
      Object.entries(node).map(([key, value]) => [key, lower(value)]),
    );
  };
  return lower(query) as Q;
}

const NANOS_PER_SECOND = 1_000_000_000n;

/**
 * The instant `nanos` nanoseconds after the epoch as a count of `unit`, as
 * `FilterNormalizer.epoch` counts it: a unit of a second or finer floors, as
 * an instant counts its nanoseconds up from a floored second (1.5 ms before
 * the epoch is millisecond −2), and a coarser one truncates those seconds
 * toward zero (30 s before the epoch is minute 0). Counted in integers, since
 * seven hours times one 3,600,000th is six in doubles, and answered as a
 * `number`: exact for realistic timestamps but in `NANOSECONDS`, whose counts
 * pass `Number.MAX_SAFE_INTEGER` some hundred days from the epoch and are
 * rounded. A moment whose count is out of a `Long`'s range, which the service
 * refuses, is not refused here.
 */
function epochIn(unit: TimeUnit, nanos: bigint): number {
  const rest = nanos % NANOS_PER_SECOND;
  const nano = rest < 0n ? rest + NANOS_PER_SECOND : rest;
  const second = (nanos - nano) / NANOS_PER_SECOND;
  switch (unit) {
    case TimeUnit.NANOSECONDS:
      return Number(nanos);
    case TimeUnit.MICROSECONDS:
      return Number(second * 1_000_000n + nano / 1_000n);
    case TimeUnit.MILLISECONDS:
      return Number(second * 1_000n + nano / 1_000_000n);
    case TimeUnit.SECONDS:
      return Number(second);
    case TimeUnit.MINUTES:
      return Number(second / 60n);
    case TimeUnit.HOURS:
      return Number(second / 3_600n);
    case TimeUnit.DAYS:
      return Number(second / 86_400n);
  }
}

/**
 * The unit each time field a document holds as an epoch number counts in, by
 * its path, for a field not kept in milliseconds: what the service's query
 * schema declares (`@QueryTemporal`), which a filter does not carry.
 */
type FieldTimeUnits = Readonly<Record<string, TimeUnit>>;

/**
 * `field < now + offset` or `field > now + offset`, strictly, the moment
 * counted in the field's unit (`epochIn`). A record without the field matches
 * neither.
 */
function nowComparison(
  filter: NowFilter,
  now: number,
  timeUnits: FieldTimeUnits,
): FilterExpression {
  const moment =
    BigInt(now) * 1_000_000n + durationNanos(filter.offset ?? 'PT0S');
  const unit = timeUnits[filter.field] ?? TimeUnit.MILLISECONDS;
  return {
    op:
      filter.op === FilterOperator.BEFORE_NOW
        ? FilterOperator.LT
        : FilterOperator.GT,
    field: filter.field,
    value: epochIn(unit, moment),
  };
}

/** `java.time.Duration.parse`'s grammar: days, hours, minutes, seconds. */
const DURATION =
  /^([-+]?)P(?:([-+]?\d+)D)?(?:T(?=[-+]?\d)(?:([-+]?\d+)H)?(?:([-+]?\d+)M)?(?:([-+]?\d+)(?:[.,](\d{0,9}))?S)?)?$/i;

/**
 * An ISO-8601 duration as `java.time.Duration.parse` reads it — each part
 * optionally signed, the whole optionally negated — in nanoseconds, exactly.
 */
function durationNanos(text: string): bigint {
  const match = DURATION.exec(text);
  if (!match || match.slice(2, 6).every(part => part === undefined))
    throw new Error(`The memory source does not read the duration ${text}.`);
  const [, sign, days, hours, minutes, seconds, fraction] = match;
  const fractionNanos =
    BigInt((fraction ?? '').padEnd(9, '0')) *
    (seconds?.startsWith('-') ? -1n : 1n);
  const wholeSeconds =
    BigInt(days ?? 0) * 86_400n +
    BigInt(hours ?? 0) * 3_600n +
    BigInt(minutes ?? 0) * 60n +
    BigInt(seconds ?? 0);
  const nanos = wholeSeconds * NANOS_PER_SECOND + fractionNanos;
  return sign === '-' ? -nanos : nanos;
}
