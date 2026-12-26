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

import { periodRollover } from '../analysis/index.js';
import { shapedOr } from './storedConfig.js';
import type { ViewRuntimeState } from './viewRuntimeTypes.js';
import type { DataViewConfig } from '../model/index.js';

/**
 * When the answer in `state` stops being true of its own accord, in the zone
 * its periods are cut in; see `DataViewRuntime.rolloverAt`.
 */
export function resultRollover(
  state: ViewRuntimeState<DataViewConfig>,
  timeZone: string,
): number | null {
  const { result } = state;
  if (!result || result.data.kind !== 'analysis') return null;
  // A draft adopted whole may be no config of its kind (#9068): not read.
  const draft = shapedOr(state.draft, result.config);
  if (draft.kind !== 'analysis' || result.config.kind !== 'analysis')
    return null;
  const askedAt = result.receivedAt - result.elapsedMs;
  const { rows, hidesGroups } = result.data.view;
  const left = periodRollover({ ...result.config, chart: draft.chart }, rows, {
    timeZone,
    now: new Date(askedAt),
    hidesGroups,
  });
  return left === undefined ? null : askedAt + left;
}
