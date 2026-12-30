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

import type { TopologyFilters } from "./topologyGraph.ts";
import type { TopologyWords } from "./topologyWords.ts";

/** The layers the maps show, a checkbox each: by processor, by protocol, and what is hidden by default. */
export function TopologyFilterBar({
  filters,
  words,
  onToggle,
}: {
  filters: TopologyFilters;
  words: TopologyWords;
  onToggle: (layer: keyof TopologyFilters) => void;
}) {
  const groups: readonly {
    label: string;
    layers: readonly (readonly [keyof TopologyFilters, string])[];
  }[] = [
    {
      label: words.processorsLabel,
      layers: [
        ["saga", "SAGA"],
        ["projection", "Projection"],
        ["reactor", "Reactor"],
      ],
    },
    {
      label: words.protocolsLabel,
      layers: [
        ["event", words.protoEvent],
        ["derive", words.protoDerive],
        ["call", words.protoCall],
        ["receipt", words.protoReceipt],
        ["schedule", words.protoSchedule],
      ],
    },
    {
      label: words.detailLabel,
      layers: [["systemCmds", words.showSystemCmds]],
    },
  ];
  return (
    <div className="relative z-30 flex shrink-0 flex-wrap items-center gap-x-5 gap-y-2 border-b border-border bg-background px-4 py-2 text-xs">
      {groups.map(({ label, layers }) => (
        <div key={label} className="flex flex-wrap items-center gap-2">
          <span className="font-medium text-muted-foreground">{label}</span>
          {layers.map(([layer, name]) => (
            <label
              key={layer}
              className="inline-flex cursor-pointer items-center gap-1.5"
            >
              <input
                type="checkbox"
                checked={filters[layer]}
                onChange={() => onToggle(layer)}
                className="accent-primary"
              />
              <span>{name}</span>
            </label>
          ))}
        </div>
      ))}
    </div>
  );
}
