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
 * The protocol's values, for every layer of the engine: the one place the
 * rest of the package reads a Wow wire value. No layer writes one as a
 * literal (`test/architecture.test.ts` refuses it); it reads the member
 * here, and when Wow respells its values they change in
 * `@ahoo-wang/wow-client` and nowhere in this package.
 *
 * Each export is a wow-client table under the engine's plural name: the
 * same object, an `as const` table there, so a member reads as its value
 * (`FilterOperators.EQ` is `'eq'`) and a config that keeps the values as
 * plain strings (`{ type: 'terms' }`) is typed by them. Internal: no entry
 * exports this module. Should a second package need the same views, they
 * move to wow-client rather than being copied there.
 */

export {
  AggregationDatePart as AggregationDateParts,
  AggregationDateUnit as AggregationDateUnits,
  AggregationExpressionOperator as AggregationExpressionOperators,
  AggregationExpressionType as AggregationExpressionTypes,
  AggregationFunction as AggregationFunctions,
  AggregationGroupType as AggregationGroupTypes,
  AggregationMetricType as AggregationMetricTypes,
  ComparisonOperator as ComparisonOperators,
  DateDiffUnit as DateDiffUnits,
  DeletionState as DeletionStates,
  DerivedExpressionType as DerivedExpressionTypes,
  FilterOperator as FilterOperators,
  HavingExpressionType as HavingExpressionTypes,
  PagingMode as PagingModes,
  QueryConstraintTypes,
  QueryErrorCodes,
  QueryFieldRoles,
  QuerySemanticTypes,
  QueryValueTypes,
  RunningFunction as RunningFunctions,
  SearchMode as SearchModes,
  SortDirection as SortDirections,
  StringComparison as StringComparisons,
  TimeUnit as TimeUnits,
  WindowFunction as WindowFunctions,
} from '@ahoo-wang/wow-client/dsl';
