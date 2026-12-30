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

import type { L2Model } from "./topologyGraph.ts";
import type { TopologySelection } from "./types.ts";

/**
 * The node `focusId` names (`SearchHit.focusId`) as a selection of its
 * context's L2 view; null when the view does not show it.
 */
export function selectionOfFocus(
  model: L2Model,
  focusId: string,
): TopologySelection | null {
  const at = { id: focusId, l2NodeId: focusId, context: model.ctx.name };
  // An id starts with its node's kind, so at most one of these finds it.
  const command = model.commands.find((c) => c.id === focusId);
  if (command) return { type: "command", ...at, data: command };
  const aggregate = model.aggregates.find((a) => a.id === focusId);
  if (aggregate) return { type: "aggregate", ...at, data: aggregate };
  const event = model.events.find((e) => e.id === focusId);
  if (event) return { type: "event", ...at, data: event };
  const processor = model.procs.find((p) => `proc:${p.name}` === focusId);
  if (processor) return { type: "processor", ...at, data: processor };
  return null;
}
