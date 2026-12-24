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

/**
 * The rejections that say the descriptor may be behind (capabilities.md 7):
 * a query the descriptor admitted was refused for a capability, so the
 * service may have changed since it was read. The value rejections
 * (`VALUE_MISMATCH`, `NOT_COLLECTION`, `NOT_SINGLE_STRING`) are about what
 * was typed, and the decoding ones about what the engine sent; neither
 * says anything about the descriptor.
 */
const CAPABILITY_CODES: ReadonlySet<string> = new Set([
  QueryErrorCodes.UNKNOWN_FIELD,
  QueryErrorCodes.UNSUPPORTED_CAPABILITY,
  QueryErrorCodes.MODEL_SEARCH_UNSUPPORTED,
  QueryErrorCodes.CURSOR_NOT_ALLOWED,
  QueryErrorCodes.ELEMENT_SCOPE_REQUIRED,
  QueryErrorCodes.PROTECTED_AGGREGATION,
  QueryErrorCodes.PROTECTED_COMPARISON,
  QueryErrorCodes.MISSING_KEY_REQUIRES_STRING,
  QueryErrorCodes.ANY_REQUIRES_SINGLE_VALUE,
  QueryErrorCodes.METRIC_FILTER_SEARCH,
  QueryErrorCodes.METRIC_FILTER_ELEMENT_MATCH,
  QueryErrorCodes.METRIC_FILTER_ARRAY_FIELD,
  QueryErrorCodes.INCOMPLETE_PROJECTION,
  QueryErrorCodes.NOT_PROJECTABLE,
  QueryErrorCodes.TEMPORAL_AGGREGATION_UNSUPPORTED,
  QueryErrorCodes.IDENTITY_UNDEFINED,
  QueryErrorCodes.STORAGE_UNSUPPORTED,
  // The entry's budget and gates (Wow 9.2 names them): each one the
  // descriptor states, as its limits, its root operators or its analysis.
  QueryErrorCodes.SIZE_OUT_OF_RANGE,
  QueryErrorCodes.FILTER_TOO_LARGE,
  QueryErrorCodes.EXPENSIVE_OPERATOR_DISABLED,
  QueryErrorCodes.COUNT_REQUIRES_FILTER,
  QueryErrorCodes.SORT_TOO_MANY,
]);

/**
 * Whether a rejected query's violation code is a reason to check the source's
 * descriptor again at once, rather than at its next scheduled check
 * (capabilities.md 7, C5): a capability violation or a budget or gate the
 * entry refused. A failure without a violation code (such as HTTP 500) says
 * nothing about the descriptor.
 */
export function checksDescriptorAgain(code: string | undefined): boolean {
  return code !== undefined && CAPABILITY_CODES.has(code);
}
