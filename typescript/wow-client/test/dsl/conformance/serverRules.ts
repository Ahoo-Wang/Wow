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

import { aggregation, filter, type FilterExpression } from '../../../src/dsl';
import { anyMetrics, type ConformanceRule } from './register';

/** Wow's rules that only the server applies. */
export const serverRules: ConformanceRule[] = [
  {
    wow: 'A $key is lower-kebab like the built-ins: [$value] is not; write [${WireNames.of(value)}].',
    source: 'wow-query QuerySchemaTypes.kt',
    serverOnly:
      'Names identifiers inside an aggregate schema, which this package neither holds nor sends.',
  },
  {
    wow: 'Temporal pattern cannot be blank.',
    source: 'wow-query QuerySemanticType.kt Temporal.Formatted',
    serverOnly:
      'A schema-declared temporal pattern. A filter carries no pattern of its own: the server writes its bounds in the field’s.',
  },
  {
    wow: 'Aggregation metric filters do not support search filters.',
    source: 'wow-query QueryViolation.kt MetricFilterSearch',
    violate: () =>
      aggregation.query({
        metrics: anyMetrics(
          aggregation.count('m', {
            filter: filter.search('x') as FilterExpression,
          }),
        ),
      }),
  },
  {
    wow: 'Aggregation metric filters do not support [ELEMENT_MATCH].',
    source: 'wow-query QueryViolation.kt MetricFilterElementMatch',
    violate: () =>
      aggregation.query({
        metrics: anyMetrics(
          aggregation.count('m', {
            filter: filter.elementMatch(
              'i',
              filter.eq('a', 1),
            ) as FilterExpression,
          }),
        ),
      }),
  },
  {
    wow: 'Aggregation metric filter field [$logical] must be scalar; array fields are not supported in metric filters.',
    source: 'wow-query QueryViolation.kt MetricFilterArrayField',
    serverOnly:
      'Needs the aggregate schema to know which fields are array-valued. `@ahoo-wang/fetcher-view-engine` does it from its own FieldKind registry; this package holds no schema.',
  },
  {
    wow: 'Field [${this.field}] must store a date or an epoch to be aggregated by time.',
    source: 'wow-query QueryViolation.kt TemporalAggregationUnsupported',
    serverOnly:
      'Needs the aggregate schema to know how the field stores its instants (DATE_HISTOGRAM, DATE_PART and DATE_DIFF alike).',
  },
  {
    wow: 'Field [$logical] does not support [$capability].',
    source: 'wow-query QueryViolation.kt UnsupportedCapability',
    serverOnly: 'Needs the aggregate schema.',
  },
  {
    wow: 'Field [$field] cannot be projected.',
    source: 'wow-query QueryViolation.kt NotProjectable',
    serverOnly: 'Needs the schema and the caller’s permissions.',
  },
  {
    wow: 'Aggregation has more than [$limit] groups: name a sort and a limit for a top-N, or raise the limit.',
    source: 'wow-query QueryViolation.kt TooManyGroups',
    serverOnly:
      'Only the server knows how many groups there are. A query that names no limit is sent without one, so that the server can tell.',
  },
  {
    wow: 'Unknown logical field [$logical].',
    source: 'wow-query QueryViolation.kt UnknownField',
    serverOnly: 'Needs the aggregate schema.',
  },
  {
    wow: 'more than one search filter, or a search filter beneath OR or NOR',
    source: 'wow-mongo MongoMatchCompiler.kt validateNativeText',
    serverOnly:
      'A MongoDB rule, not a protocol one: the same query is accepted against Elasticsearch, and the client does not know the backend.',
  },
  {
    wow: 'double quotes in a PHRASE search query',
    source: 'wow-mongo MongoMatchCompiler.kt',
    serverOnly: 'Backend-specific, as above.',
  },
  {
    wow: 'Storage does not support $feature.',
    source: 'wow-query QueryViolation.kt StorageUnsupported',
    serverOnly:
      'Needs the storage schema and capabilities (including dataset key types for system filters such as ID/IDS on decimal or temporal identities).',
  },
  {
    wow: 'Invalid cursor.',
    source: 'wow-query QueryViolation.kt InvalidCursor',
    serverOnly:
      'Cursor tokens are opaque to callers; only the server validates the model fingerprint and each decoded position against its CursorKey.',
  },
];
