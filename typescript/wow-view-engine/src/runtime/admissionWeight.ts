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

import { compileAnalysis } from '../analysis/index.js';
import {
  issue,
  type FieldKindRegistry,
  type FilterCompileContext,
} from '../filter/index.js';
import {
  aggregationWeight,
  queryWeight,
  type QueryWeight,
} from '../filter/queryWeight.js';
import type {
  DataViewConfig,
  DataViewDefinition,
  Issue,
  RecordViewConfig,
  RuntimeLimits,
} from '../model/index.js';
import {
  FIRST_PAGE,
  OTHER_LANE_ID,
  compileRecord,
  kanbanLanes,
  laneConfig,
} from '../record/index.js';

const WEIGHED_AT = new Date(0);

/**
 * The compiled query weighed as the source's guard weighs it (capabilities.md
 * 4.5, C3): over `maxQueryFilterNodes` nodes, or a node over
 * `maxFilterValues` values, and the source refuses it, so it is refused
 * here first and never sent. Relative times compile to the same shape
 * whenever they are resolved, so any moment will do.
 */
export function weightIssues(
  context: {
    definition: DataViewDefinition;
    kinds: FieldKindRegistry;
    limits: RuntimeLimits;
  },
  config: DataViewConfig,
): Issue[] {
  const { definition, kinds, limits } = context;
  const at: FilterCompileContext = { now: WEIGHED_AT, timeZone: 'UTC' };
  let weight: QueryWeight;
  try {
    weight =
      config.kind === 'record'
        ? recordWeight(definition, config, kinds, at)
        : aggregationWeight(
            compileAnalysis(definition, config, { kinds, context: at, limits }),
          );
  } catch {
    // A compiler that throws on an admitted config is a defect the query
    // itself will report; the weight has nothing to add to it.
    return [];
  }
  const issues: Issue[] = [];
  if (weight.nodes > limits.maxQueryFilterNodes)
    issues.push(
      issue('runtime.query.too-many-nodes', ['filter'], {
        count: weight.nodes,
        max: limits.maxQueryFilterNodes,
      }),
    );
  if (weight.values > limits.maxFilterValues)
    issues.push(
      issue('runtime.query.too-many-values', ['filter'], {
        count: weight.values,
        max: limits.maxFilterValues,
      }),
    );
  return issues;
}

function recordWeight(
  definition: DataViewDefinition,
  config: RecordViewConfig,
  kinds: FieldKindRegistry,
  at: FilterCompileContext,
): QueryWeight {
  const paging = definition.record?.paging;
  const page = paging ? FIRST_PAGE[paging] : undefined;
  if (!page) return { nodes: 0, values: 0 };
  // A kanban's heaviest question is its「其他」lane, whose `NOT_IN` carries
  // every option (D83); its counts ask the same tree with the shown ones.
  const other = kanbanLanes(definition, config).find(
    lane => lane.id === OTHER_LANE_ID,
  );
  const asked = other ? laneConfig(definition, config, other) : config;
  const query = compileRecord(definition, asked, { kinds, context: at, page });
  return queryWeight([query.filter]);
}
