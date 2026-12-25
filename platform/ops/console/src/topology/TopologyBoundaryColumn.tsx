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

import type { Ref } from "react";
import type { L2BoundaryItem, L2Model } from "./topologyGraph.ts";
import { placeholderWords, type TopologyWords } from "./topologyWords.ts";
import type { TopologySelection } from "./types.ts";

function protocolBadge(item: L2BoundaryItem, words: TopologyWords) {
  if (item.protocol === "call") {
    return (
      <span className="topo-badge-saga shrink-0 rounded px-1.5 py-0.5 text-xs">
        ⚡ {words.syncCall}
      </span>
    );
  }
  if (item.protocol === "event") {
    return (
      <span className="topo-badge-event shrink-0 rounded px-1.5 py-0.5 text-xs">
        ◉ {words.eventStream}
      </span>
    );
  }
  if (item.protocol === "receipt") {
    return (
      <span
        className={`shrink-0 rounded px-1.5 py-0.5 text-xs ${
          item.receiptKind === "committed"
            ? "topo-badge-projection"
            : "topo-badge-error"
        }`}
      >
        ↩{" "}
        {item.receiptKind === "committed"
          ? words.receiptCommitted
          : words.receiptRejected}
      </span>
    );
  }
  if (item.protocol === "schedule") {
    return (
      <span className="topo-badge-saga shrink-0 rounded px-1.5 py-0.5 text-xs">
        ⏱ {words.protoSchedule}
      </span>
    );
  }
  return (
    <span className="topo-badge-command shrink-0 rounded px-1.5 py-0.5 text-xs">
      ➤ {words.asyncDerive}
    </span>
  );
}

/** One side of a context's L2 view: what comes in or goes out, grouped by the context at the other end. */
export function TopologyBoundaryColumn({
  direction,
  model,
  columnRef,
  knownContexts,
  words,
  clsFor,
  onSelect,
  onJumpPeer,
}: {
  direction: "inbound" | "outbound";
  model: L2Model;
  columnRef: Ref<HTMLDivElement>;
  knownContexts: ReadonlySet<string>;
  words: TopologyWords;
  clsFor: (nodeId: string) => string;
  onSelect: (sel: TopologySelection | null) => void;
  onJumpPeer: (contextName: string) => void;
}) {
  const inbound = direction === "inbound";
  const groups = inbound ? model.inboundGroups : model.outboundGroups;
  const hidden = model.hidden[direction];
  return (
    <div
      ref={columnRef}
      className="relative z-20 w-64 shrink-0 space-y-2.5 pt-10"
    >
      <div>
        <div className="text-xs font-semibold text-foreground">
          {inbound ? words.inboundTitle : words.outboundTitle}
        </div>
        <div className="text-xs text-muted-foreground">
          {inbound ? words.inboundSub : words.outboundSub}
        </div>
      </div>
      {groups.length > 0 ? (
        <div className="space-y-2.5">
          {groups.map((grp) => (
            <div
              key={grp.id}
              data-l2-node={grp.id}
              onClick={(e) => {
                e.stopPropagation();
                onSelect({
                  type: inbound ? "inboundGroup" : "outboundGroup",
                  id: grp.id,
                  l2NodeId: grp.id,
                  context: model.ctx.name,
                  data: grp,
                });
              }}
              className={`topo-tint-external cursor-pointer space-y-2 rounded-xl border border-dashed p-2.5 transition-all hover:border-primary ${clsFor(grp.id)}`}
            >
              <div className="flex items-center justify-between gap-2 border-b border-border pb-1.5">
                <span
                  title={grp.peerContext}
                  className="truncate font-mono text-xs font-bold"
                >
                  {grp.peerContext}
                </span>
                {knownContexts.has(grp.peerContext) ? (
                  <button
                    type="button"
                    title={words.jumpPeer}
                    onClick={(e) => {
                      e.stopPropagation();
                      onJumpPeer(grp.peerContext);
                    }}
                    className="shrink-0 rounded bg-secondary px-1.5 py-0.5 text-xs font-medium text-secondary-foreground hover:bg-primary hover:text-primary-foreground"
                  >
                    →
                  </button>
                ) : (
                  <span
                    title={placeholderWords(grp.peerContext, words)}
                    className="text-right text-xs text-muted-foreground"
                  >
                    {placeholderWords(grp.peerContext, words)}
                  </span>
                )}
              </div>
              <div className="space-y-1.5">
                {grp.items.map((item) => (
                  <div
                    key={item.id}
                    data-l2-node={item.id}
                    onClick={(e) => {
                      e.stopPropagation();
                      onSelect({
                        type: direction,
                        id: item.id,
                        l2NodeId: item.id,
                        context: model.ctx.name,
                        data: item,
                      });
                    }}
                    className={`cursor-pointer rounded-md border border-border bg-card/90 px-2.5 py-1.5 transition-all hover:border-primary ${clsFor(item.id)}`}
                  >
                    <div className="flex items-center justify-between gap-1.5">
                      <span
                        title={item.primaryText}
                        className="truncate font-mono text-xs font-semibold"
                      >
                        {item.primaryText}
                      </span>
                      {protocolBadge(item, words)}
                    </div>
                    <div
                      title={item.secondaryText}
                      className="mt-0.5 truncate font-mono text-xs text-muted-foreground"
                    >
                      {item.secondaryText}
                    </div>
                  </div>
                ))}
              </div>
            </div>
          ))}
        </div>
      ) : (
        <div className="rounded-lg border border-dashed border-border p-3 text-xs text-muted-foreground">
          {hidden > 0
            ? words.hiddenByLayers.replace("{count}", String(hidden))
            : inbound
              ? words.noInbound
              : words.noOutbound}
        </div>
      )}
    </div>
  );
}
