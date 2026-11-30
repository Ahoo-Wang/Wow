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
  AggregationExpression,
  ComparisonOperator,
} from '../aggregation/types.js';
import type { DeletionState } from '../deletionState.js';
import type {
  FilterOperator,
  SearchMode,
  StringComparison,
} from './operator.js';

/**
 * Dot-separated logical field path. The first segment is a name; later
 * segments are names or decimal array indexes. A name may start with `@`,
 * begins with an ASCII letter or `_`, and continues with ASCII letters,
 * digits, `_` or `-`. Builders throw `TypeError` for any other string.
 */
export type QueryField<FIELDS extends string = string> = FIELDS;
/**
 * JSON scalar accepted as a filter value. Numbers must be finite.
 */
export type FilterLiteral = null | string | number | boolean;
/**
 * Value accepted by `EQ` and `NE`, including `null`.
 */
export type EqualityFilterValue = FilterLiteral;
/**
 * Non-null JSON scalar accepted by comparison, range and collection filters.
 */
export type ComparableFilterLiteral = Exclude<FilterLiteral, null>;

/**
 * Constant filter: `MATCH_ALL` matches everything in the query scope,
 * `MATCH_NONE` matches nothing.
 */
export type MatchFilter = {
  op: typeof FilterOperator.MATCH_ALL | typeof FilterOperator.MATCH_NONE;
};

/**
 * Root-only filter on one system identifier: record ID, aggregate ID,
 * tenant, owner or space.
 */
export type MetadataValueFilter = {
  op:
    | typeof FilterOperator.ID
    | typeof FilterOperator.AGGREGATE_ID
    | typeof FilterOperator.TENANT_ID
    | typeof FilterOperator.OWNER_ID
    | typeof FilterOperator.SPACE_ID;
  value: string;
};

/**
 * Root-only filter on a non-empty set of record IDs or aggregate IDs.
 */
export type MetadataValuesFilter = {
  op: typeof FilterOperator.IDS | typeof FilterOperator.AGGREGATE_IDS;
  values: string[];
};

/**
 * Any root-only system identifier filter.
 */
export type MetadataFilter = MetadataValueFilter | MetadataValuesFilter;

/**
 * `AND`, `OR` or `NOR` over a non-empty list of filter expressions.
 */
export type LogicalFilter<FIELDS extends string = string> = {
  op:
    | typeof FilterOperator.AND
    | typeof FilterOperator.OR
    | typeof FilterOperator.NOR;
  operands: FilterExpression<FIELDS>[];
};

/**
 * `AND`, `OR` or `NOR` whose operands are all valid inside an
 * `ELEMENT_MATCH` predicate.
 */
export type ElementLogicalFilter<FIELDS extends string = string> = {
  op:
    | typeof FilterOperator.AND
    | typeof FilterOperator.OR
    | typeof FilterOperator.NOR;
  operands: ElementFilterExpression<FIELDS>[];
};

/**
 * `EQ` or `NE` on a field. The server rewrites a `null` value to `IS_NULL`
 * or `IS_NOT_NULL`.
 */
export type EqualityFilter<FIELDS extends string = string> = {
  op: typeof FilterOperator.EQ | typeof FilterOperator.NE;
  field: QueryField<FIELDS>;
  value: EqualityFilterValue;
};

/**
 * `GT`, `GTE`, `LT` or `LTE` on a field against a non-null scalar.
 */
export type ComparisonFilter<FIELDS extends string = string> = {
  op:
    | typeof FilterOperator.GT
    | typeof FilterOperator.GTE
    | typeof FilterOperator.LT
    | typeof FilterOperator.LTE;
  field: QueryField<FIELDS>;
  value: ComparableFilterLiteral;
};

/**
 * Literal substring, prefix or suffix match on a string field. No full-text
 * analyzer is applied. `stringComparison` defaults to `CASE_SENSITIVE`.
 */
export type StringFilter<FIELDS extends string = string> = {
  op:
    | typeof FilterOperator.CONTAINS
    | typeof FilterOperator.STARTS_WITH
    | typeof FilterOperator.ENDS_WITH;
  field: QueryField<FIELDS>;
  value: string;
  stringComparison?: StringComparison;
};

/**
 * `IN`, `NOT_IN` or `CONTAINS_ALL` on a field against a non-empty list of
 * non-null scalars.
 */
export type CollectionFilter<FIELDS extends string = string> = {
  op:
    | typeof FilterOperator.IN
    | typeof FilterOperator.NOT_IN
    | typeof FilterOperator.CONTAINS_ALL;
  field: QueryField<FIELDS>;
  values: ComparableFilterLiteral[];
};

/**
 * Inclusive range on a field: `lowerBound <= field <= upperBound`.
 */
export type BetweenFilter<FIELDS extends string = string> = {
  op: typeof FilterOperator.BETWEEN;
  field: QueryField<FIELDS>;
  lowerBound: ComparableFilterLiteral;
  upperBound: ComparableFilterLiteral;
};

/**
 * Operand-free check of a field's null, existence, empty-collection or
 * empty-string state.
 */
export type FieldPresenceFilter<FIELDS extends string = string> = {
  op:
    | typeof FilterOperator.IS_EMPTY
    | typeof FilterOperator.IS_EMPTY_STRING
    | typeof FilterOperator.IS_NOT_EMPTY_STRING
    | typeof FilterOperator.IS_NULL
    | typeof FilterOperator.IS_NOT_NULL
    | typeof FilterOperator.EXISTS
    | typeof FilterOperator.NOT_EXISTS;
  field: QueryField<FIELDS>;
};

/**
 * Root-only filter on the deletion state of snapshots.
 */
export type DeletionFilter = {
  op: typeof FilterOperator.DELETION;
  state: DeletionState;
};

/**
 * Matches when a single element of the array `field` satisfies `predicate`.
 * Predicate fields are relative to the element.
 */
export type ElementMatchFilter<
  FIELDS extends string = string,
  ELEMENT_FIELDS extends string = string,
> = {
  op: typeof FilterOperator.ELEMENT_MATCH;
  field: QueryField<FIELDS>;
  predicate: ElementFilterExpression<ELEMENT_FIELDS>;
};

/**
 * Full-text search. Matching depends on the backend's index and analyzer.
 * Empty `fields` means the backend's default search fields, a model-wide
 * search, which only a record can answer; inside an `ELEMENT_MATCH` a
 * search must name its fields: see {@link ElementSearchFilter}.
 */
export type SearchFilter<FIELDS extends string = string> = {
  op: typeof FilterOperator.SEARCH;
  query: string;
  fields?: QueryField<FIELDS>[];
  /**
   * Matching mode. Defaults to `SearchMode.TERMS`.
   */
  mode?: SearchMode;
};

/**
 * A `SEARCH` that names at least one field: the only search an
 * `ELEMENT_MATCH` predicate takes, with fields relative to the element.
 * `filter.search(query, { fields: ['name'] })` builds one. Wow 9.2 and
 * later, on a storage that lists `elements[].search` in the descriptor.
 */
export type ElementSearchFilter<FIELDS extends string = string> =
  SearchFilter<FIELDS> & {
    fields: [QueryField<FIELDS>, ...QueryField<FIELDS>[]];
  };

/**
 * Options for {@link filter.search}.
 */
export interface SearchFilterOptions<FIELDS extends string = string> {
  /**
   * Fields to search. Defaults to `[]`, the backend's default search fields.
   */
  fields?: readonly QueryField<FIELDS>[];
  /**
   * Matching mode. Defaults to `SearchMode.TERMS`.
   */
  mode?: SearchMode;
}

/**
 * Options shared by relative time filters. Unset options are omitted from
 * the payload. How the window's bounds are written is the field's: the
 * server writes them as the query schema says the field keeps time.
 */
export interface RelativeTimeFilterOptions {
  /**
   * Time zone that defines calendar days, e.g. `Asia/Shanghai` or `+08:00`.
   * Sent only when set; without it the server reads the days in UTC, never
   * in its own zone (review R4-Q, Q-10). Must not be blank. A value
   * that starts with an optional `UTC`, `GMT` or `UT` prefix followed by `+`
   * or `-` must be a valid offset within +/-18:00; region IDs are checked by
   * the server only.
   */
  timeZone?: string;
}

/**
 * Matches times in a calendar window relative to now: `[start, end)` in the
 * configured time zone. Weeks start on Monday.
 */
export type CalendarFilter<FIELDS extends string = string> =
  RelativeTimeFilterOptions & {
    op:
      | typeof FilterOperator.TODAY
      | typeof FilterOperator.TOMORROW
      | typeof FilterOperator.THIS_WEEK
      | typeof FilterOperator.NEXT_WEEK
      | typeof FilterOperator.LAST_WEEK
      | typeof FilterOperator.THIS_MONTH
      | typeof FilterOperator.LAST_MONTH
      | typeof FilterOperator.YESTERDAY
      | typeof FilterOperator.NEXT_MONTH
      | typeof FilterOperator.LAST_YEAR
      | typeof FilterOperator.THIS_YEAR
      | typeof FilterOperator.NEXT_YEAR;
    field: QueryField<FIELDS>;
  };

/**
 * Matches times earlier than today at the local time `time`.
 */
export type BeforeTodayFilter<FIELDS extends string = string> =
  RelativeTimeFilterOptions & {
    op: typeof FilterOperator.BEFORE_TODAY;
    field: QueryField<FIELDS>;
    time: string;
  };

/**
 * `RECENT_DAYS` matches today and the `days - 1` previous calendar days;
 * `EARLIER_DAYS` matches times before that window.
 */
export type DaysFilter<FIELDS extends string = string> =
  RelativeTimeFilterOptions & {
    op: typeof FilterOperator.RECENT_DAYS | typeof FilterOperator.EARLIER_DAYS;
    field: QueryField<FIELDS>;
    days: number;
  };

/**
 * `BEFORE_NOW` matches times strictly before the server's `now + offset`;
 * `AFTER_NOW` matches times strictly after it. The server reads its clock
 * once per query, so every condition of one query compares against the same
 * moment and a saved query never depends on the client's clock. `offset` is
 * an ISO-8601 duration (`PT0S`, `-PT30M`, `P1DT2H`); a negative offset looks
 * back.
 *
 * Needs a Wow server of 9.2.0 or later; an earlier one refuses the operator.
 */
export type NowFilter<FIELDS extends string = string> =
  RelativeTimeFilterOptions & {
    op: typeof FilterOperator.BEFORE_NOW | typeof FilterOperator.AFTER_NOW;
    field: QueryField<FIELDS>;
    offset: string;
  };

/**
 * Filter expression allowed inside an `ELEMENT_MATCH` predicate. Excludes
 * root-only filters: system identifiers, `DELETION` and a model-wide
 * `SEARCH`; a `SEARCH` that names its fields is an element predicate. An
 * aggregation element's filter takes no `SEARCH` at all, which
 * {@link aggregation.element} checks when it runs.
 */
export type ElementFilterExpression<FIELDS extends string = string> =
  | MatchFilter
  | ElementLogicalFilter<FIELDS>
  | EqualityFilter<FIELDS>
  | ComparisonFilter<FIELDS>
  | StringFilter<FIELDS>
  | CollectionFilter<FIELDS>
  | BetweenFilter<FIELDS>
  | FieldPresenceFilter<FIELDS>
  | ElementMatchFilter<FIELDS>
  | CalendarFilter<FIELDS>
  | BeforeTodayFilter<FIELDS>
  | DaysFilter<FIELDS>
  | NowFilter<FIELDS>
  | ElementSearchFilter<FIELDS>;

/**
 * A computed expression compared with a number; {@link filter.expression}.
 * The expression is an {@link AggregationExpression}, such as a `DATE_DIFF`
 * between two time fields, evaluated per record. A record whose expression
 * has no value (an operand is absent or holds several values, or a division
 * by zero) does not match, whatever the comparison, `NE` included.
 *
 * Allowed at the root, in a metric's filter and in an aggregation element's
 * filter, but not inside `ELEMENT_MATCH`. It is an expensive operator: the
 * descriptor lists `EXPRESSION` in `record.rootOperators` only where the
 * server allows expensive operators. Wow 9.2 and later.
 *
 * @experimental
 */
export type ExpressionFilter<FIELDS extends string = string> = {
  op: typeof FilterOperator.EXPRESSION;
  /** The per-record value compared; it reads at least one field. */
  expression: AggregationExpression<FIELDS>;
  /** How the value compares with `value`. */
  comparison: ComparisonOperator;
  /** A finite number. */
  value: number;
};

/**
 * Filter expression sent to the query API. Build values with
 * {@link filter}.
 */
export type FilterExpression<FIELDS extends string = string> =
  | MatchFilter
  | MetadataFilter
  | LogicalFilter<FIELDS>
  | EqualityFilter<FIELDS>
  | ComparisonFilter<FIELDS>
  | StringFilter<FIELDS>
  | CollectionFilter<FIELDS>
  | BetweenFilter<FIELDS>
  | FieldPresenceFilter<FIELDS>
  | DeletionFilter
  | ElementMatchFilter<FIELDS>
  | SearchFilter<FIELDS>
  | CalendarFilter<FIELDS>
  | BeforeTodayFilter<FIELDS>
  | DaysFilter<FIELDS>
  | NowFilter<FIELDS>
  | ExpressionFilter<FIELDS>;

/**
 * Query that carries a filter expression.
 */
export interface FilterCapable<FIELDS extends string = string> {
  filter: FilterExpression<FIELDS>;
}
