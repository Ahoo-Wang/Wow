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

import { drawnAsTableNote } from '../analysis/drawnChart.js';
import type { Issue } from '../model/index.js';
import { drawnResultIssues } from './execute.js';

/**
 * What an open view says of itself above its result: its config's findings,
 * then its result's (`drawnResultIssues`). While an analysis result is on
 * screen, `chart.as-table` is judged over the shape that ran
 * (`drawnAsTableNote`, #8066), not the draft waiting for an answer.
 */
export function drawnIssues(
  state: Parameters<typeof drawnResultIssues>[0],
): readonly Issue[] {
  const own = state?.issues ?? [];
  const asTable = drawnAsTableNote(state);
  return [
    ...(asTable === undefined
      ? own
      : own.filter(found => found.code !== 'chart.as-table')),
    ...(asTable ? [asTable] : []),
    ...drawnResultIssues(state),
  ];
}
