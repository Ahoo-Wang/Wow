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

import { QueryErrorCodes } from '@ahoo-wang/wow-client/dsl';
import { FrameworkErrorCodes } from '@ahoo-wang/wow-client/errors';
import { formatBoundedList } from '../core/textUtils.js';

const MAX_OPERATOR_LIST = 20;

/** Formats a bounded list of allowed filter operators. */
export function formatAllowedOperators(operators: readonly string[]): string {
  return formatBoundedList(operators, MAX_OPERATOR_LIST);
}

const HINT_MODEL_DESC =
  'Inspect fields/capabilities via catalog_discover(action: "model_descriptor").';
const HINT_RETRY_LATER =
  'Service or storage temporarily unavailable; retry shortly.';
const HINT_BUSY_RETRY =
  'Service is busy or rate-limited; wait (respecting retryAfterMs) and retry.';
const HINT_COMMAND_SCHEMA =
  'Command body failed validation; inspect schema via catalog_discover(action: "command_schema").';
/** What to do of a write whose outcome is unknown: look first, then the same request again. */
export const HINT_OUTCOME_UNKNOWN =
  'It may have been applied: look at the state first, for a command with wow_query(mode: "state"), and do not send it again if it shows. If it does not, make the same call with exactly the same arguments: as long as the host has kept these tools since, it goes out under the same request id, and a command is not applied twice under one (what a route does with it is up to the route). After a reload or a restart it would be a new request: then only the state can tell, so ask the user.';
const HINT_METRIC_FILTER =
  'Metric filters only allow scalar predicates (no "search", "element-match", or array fields); move to top-level filter or elements[].filter.';
const HINT_SORT_LIMITS =
  'Remove duplicate sort[] fields and stay within descriptor maxSortFields.';
const HINT_PROTECTED_FIELD =
  'Field is protected or not projectable; pick accessible fields from model_descriptor.';
const HINT_TEMPORAL_FIELD =
  'Temporal filters/groups require a date/epoch field (e.g. firstEventTime); check model_descriptor.';
const HINT_TOO_MANY_GROUPS =
  'Aggregation has more groups than its limit and does not name both sort and limit; name both for a top N (sort: [{ "field": "<metricAlias>", "direction": "desc" }]), narrow filter, or raise limit.';
const HINT_CURSOR_RESET =
  'Restart cursor pagination from page 1 (omit cursor) with unique cursor-sortable fields, or use mode: "paged".';
const HINT_ROUTE_SCHEMA =
  'Request inputs failed validation; inspect schema via catalog_discover(action: "routes").';
const HINT_AGGREGATE_DELETED =
  'Aggregate is deleted and takes no command until it is restored, which RestoreAggregate does where the host allows it; its record is read with deletion: "deleted"|"all".';
const HINT_SINGLE_VALUE_METRIC =
  '"any"/"first"/"last" metrics require a single-valued field; expand arrays via elements[] or pick a scalar field.';

/** Maps server RFC 9457 `ProblemDetails.violations[].code` to concise LLM recovery hints. */
export const VIOLATION_HINTS: Readonly<Record<string, string>> = {
  [QueryErrorCodes.UNKNOWN_TYPE]:
    'Use lowercase kebab-case V10 discriminators for filter "op", groupBy[].type, metrics[].type, and expression.type.',
  [QueryErrorCodes.UNKNOWN_VALUE]:
    'Use lowercase kebab-case wire enums (asc|desc, day, active|deleted|all).',
  [QueryErrorCodes.INVALID_VALUE]: `Check missing or mistyped JSON fields at the violation path. ${HINT_MODEL_DESC}`,
  [QueryErrorCodes.COUNT_REQUIRES_FILTER]:
    'Unfiltered counts are forbidden; add a filter or set pagination.totalMode: "none".',
  [QueryErrorCodes.TOO_MANY_GROUPS]: HINT_TOO_MANY_GROUPS,
  [QueryErrorCodes.RESIDUAL_GROUPS_EXCEEDED]:
    'Post-grouping having/sort exceeded group budget; narrow the top-level filter.',
  [QueryErrorCodes.SIZE_OUT_OF_RANGE]:
    'Keep pagination.size/limit within descriptor limits and pagination.index >= 1.',
  [QueryErrorCodes.FILTER_TOO_LARGE]:
    'Simplify the filter/having tree or split large "in" lists within descriptor limits.',
  [QueryErrorCodes.EXPENSIVE_OPERATOR_DISABLED]:
    'Expensive features (expressions, dense, elements, first/last) are disabled; simplify per model_descriptor.',
  [QueryErrorCodes.INVALID_CURSOR]: HINT_CURSOR_RESET,
  [QueryErrorCodes.CURSOR_NOT_ALLOWED]: HINT_CURSOR_RESET,
  [QueryErrorCodes.CURSOR_SORT_DUPLICATE]: HINT_SORT_LIMITS,
  [QueryErrorCodes.CURSOR_SORT_TOO_MANY]: HINT_SORT_LIMITS,
  [QueryErrorCodes.PROTECTED_AGGREGATION]: HINT_PROTECTED_FIELD,
  [QueryErrorCodes.PROTECTED_COMPARISON]: HINT_PROTECTED_FIELD,
  [QueryErrorCodes.NOT_PROJECTABLE]:
    'Field cannot be used in projection; omit "projection" or select projectable parent/sibling fields from model_descriptor.',
  [QueryErrorCodes.INCOMPLETE_PROJECTION]:
    'Pass projection.include with projectable fields from model_descriptor.',
  [QueryErrorCodes.TEMPORAL_REPRESENTATION_REQUIRED]: HINT_TEMPORAL_FIELD,
  [QueryErrorCodes.TEMPORAL_AGGREGATION_UNSUPPORTED]: HINT_TEMPORAL_FIELD,
  [QueryErrorCodes.METRIC_FILTER_SEARCH]: HINT_METRIC_FILTER,
  [QueryErrorCodes.METRIC_FILTER_ELEMENT_MATCH]: HINT_METRIC_FILTER,
  [QueryErrorCodes.METRIC_FILTER_ARRAY_FIELD]: HINT_METRIC_FILTER,
  [QueryErrorCodes.NOT_COLLECTION]: `Collection operators require an array field. ${HINT_MODEL_DESC}`,
  [QueryErrorCodes.NOT_SINGLE_STRING]: `String operators require a single string field. ${HINT_MODEL_DESC}`,
  [QueryErrorCodes.ARRAY_EQUALITY]:
    'Use "in" or "contains-all" (with "values" array) instead of "eq"/"ne" with an array.',
  [QueryErrorCodes.PARALLEL_ARRAY_SORT]:
    'Cannot sort by two independent arrays; sort by root fields or one array.',
  [QueryErrorCodes.ANY_REQUIRES_SINGLE_VALUE]: HINT_SINGLE_VALUE_METRIC,
  [QueryErrorCodes.MISSING_KEY_REQUIRES_STRING]:
    'Remove "missingKey" from this terms group: "missingKey" is only supported on single-valued string fields.',
  [QueryErrorCodes.FIRST_LAST_REQUIRES_SINGLE_VALUE]: HINT_SINGLE_VALUE_METRIC,
  [QueryErrorCodes.FIRST_LAST_REQUIRES_ORDER_BY]:
    'Specify a sortable "orderBy" field on "first"/"last" metrics.',
  [QueryErrorCodes.SORT_TOO_MANY]: HINT_SORT_LIMITS,
  [QueryErrorCodes.SORT_FIELD_DUPLICATE]: HINT_SORT_LIMITS,
  [QueryErrorCodes.MODEL_SEARCH_UNSUPPORTED]:
    'Full-text "search" is unsupported; use "contains", "starts-with", or "eq".',
  [QueryErrorCodes.REPLAY_TOO_LONG]:
    'State read exceeds replay limit; narrow trace versions or read current state.',
  [QueryErrorCodes.PREVIOUS_UNSHIFTABLE]:
    '"previous" window needs any filter on its date-histogram field as a top-level AND instant range; for an expanded element date, drop the date filter or remove the previous comparison.',
  [QueryErrorCodes.IDENTITY_UNDEFINED]:
    'Model has no record identity; avoid "id"/"ids" filters and cursor mode.',
  [QueryErrorCodes.STORAGE_UNSUPPORTED]: `Feature unsupported by storage backend. ${HINT_MODEL_DESC}`,
};

/** Maps Wow RFC 9457 `problemCode` / `errorCode` values to concise LLM recovery hints. */
export const PROBLEM_CODE_HINTS: Readonly<Record<string, string>> = {
  [FrameworkErrorCodes.AGGREGATE_DELETED]: HINT_AGGREGATE_DELETED,
  [FrameworkErrorCodes.AGGREGATE_EXISTS]:
    'Aggregate ID already exists; omit aggregateId or supply a new ID.',
  [FrameworkErrorCodes.AGGREGATE_VERSION_MISMATCH]:
    'Version mismatch; re-read state with wow_query(mode: "state") before retrying.',
  [FrameworkErrorCodes.COMMAND_INVALID]: HINT_COMMAND_SCHEMA,
  [FrameworkErrorCodes.COMMAND_MALFORMED]: HINT_COMMAND_SCHEMA,
  [FrameworkErrorCodes.COMMAND_UNHANDLED]:
    'Aggregate does not handle this command; verify name/targetAggregate via catalog_discover(action: "list", scope: "commands").',
  [FrameworkErrorCodes.WAIT_INVALID]:
    'Set wait to "default", "accepted", "committed", or "snapshot".',
  [FrameworkErrorCodes.COMMAND_REQUEST_ID_REUSED]:
    'A command was committed under this request id already: look at the state first, for a command with wow_query(mode: "state"). The same call from now on is a new write.',
  [FrameworkErrorCodes.COMMAND_REQUEST_VOIDED]:
    'Nothing was applied under this request id, and nothing will be: the same call from now on is a new write.',
  [FrameworkErrorCodes.COMMAND_CONTENDED]: HINT_BUSY_RETRY,
  [FrameworkErrorCodes.COMMAND_BUSY]: HINT_BUSY_RETRY,
  [FrameworkErrorCodes.REQUEST_RATE_LIMITED]: HINT_BUSY_RETRY,
  [FrameworkErrorCodes.QUERY_BUSY]: HINT_BUSY_RETRY,
  [FrameworkErrorCodes.COMMAND_UNKNOWN]: HINT_OUTCOME_UNKNOWN,
  [FrameworkErrorCodes.WAIT_TIMEOUT]: HINT_OUTCOME_UNKNOWN,
  [FrameworkErrorCodes.COMMAND_DECIDE_TIMEOUT]:
    'The decision did not finish in time and committed nothing; make the same call again shortly.',
  [FrameworkErrorCodes.QUERY_TIMEOUT]:
    'Query timed out; narrow filter, reduce size/limit, or simplify groupBy.',
  [FrameworkErrorCodes.QUERY_TOO_MANY_GROUPS]: HINT_TOO_MANY_GROUPS,
  [FrameworkErrorCodes.QUERY_OUT_OF_RANGE]:
    'Expression overflowed numeric range; narrow operands or filter extreme values.',
  [FrameworkErrorCodes.QUERY_DATASET_NOT_FOUND]:
    'Dataset not found; call catalog_discover(action: "list", scope: "datasets") for canonical { context, name }.',
  [FrameworkErrorCodes.QUERY_DATASET_UNAVAILABLE]: HINT_RETRY_LATER,
  [FrameworkErrorCodes.QUERY_INDEXES_UNSETTLED]: HINT_RETRY_LATER,
  [FrameworkErrorCodes.QUERY_MIN_VERSION_NOT_REACHED]:
    'Aggregate has not reached minVersion yet; retry shortly or lower minVersion.',
  [FrameworkErrorCodes.ROUTE_MALFORMED]: HINT_ROUTE_SCHEMA,
  [FrameworkErrorCodes.REQUEST_INVALID]: HINT_ROUTE_SCHEMA,
  [FrameworkErrorCodes.REQUEST_MALFORMED]: HINT_ROUTE_SCHEMA,
  [FrameworkErrorCodes.STORAGE_UNAVAILABLE]: HINT_RETRY_LATER,
  [FrameworkErrorCodes.PEER_UNAVAILABLE]: HINT_RETRY_LATER,
  [FrameworkErrorCodes.AUTH_UNAVAILABLE]: HINT_RETRY_LATER,
  [FrameworkErrorCodes.NODE_CLOSING]: HINT_RETRY_LATER,
  [FrameworkErrorCodes.NODE_STANDBY]: HINT_RETRY_LATER,
  [FrameworkErrorCodes.NODE_STARTING]: HINT_RETRY_LATER,
};
