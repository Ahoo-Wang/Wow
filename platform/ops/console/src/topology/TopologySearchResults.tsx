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

import { useMemo } from "react";
import {
  buildSearchIndex,
  type SearchHit,
  type TopologyRecord,
} from "./topologyGraph.ts";
import type { TopologyWords } from "./topologyWords.ts";

const SHOWN_HITS = 12;

/** The matches of a search over the estate: the first twelve, and how many more there are. */
export function TopologySearchResults({
  query,
  records,
  ofFirst,
  words,
  onPick,
}: {
  query: string;
  records: readonly TopologyRecord[];
  ofFirst: string | null;
  words: TopologyWords;
  onPick: (hit: SearchHit) => void;
}) {
  const index = useMemo(
    () =>
      buildSearchIndex(records).map((hit) => ({
        hit,
        labelLower: hit.label.toLowerCase(),
        subLower: hit.sub.toLowerCase(),
      })),
    [records],
  );
  const matches = useMemo(() => {
    const q = query.trim().toLowerCase();
    return index.filter(
      (entry) => entry.labelLower.includes(q) || entry.subLower.includes(q),
    );
  }, [index, query]);
  const notShown = matches.length - SHOWN_HITS;

  return (
    <div className="absolute right-0 top-full z-40 mt-1 max-h-80 w-96 max-w-[calc(100vw-2rem)] overflow-y-auto rounded-lg border border-border bg-card p-1 shadow-xl">
      {ofFirst ? (
        <div className="px-2.5 pt-1.5 text-[11px] text-muted-foreground">
          {ofFirst}
        </div>
      ) : null}
      {matches.length === 0 ? (
        <div className="p-2.5 text-xs text-muted-foreground">
          {words.noMatches}
        </div>
      ) : (
        matches.slice(0, SHOWN_HITS).map(({ hit }) => (
          <button
            key={`${hit.kind}:${hit.context}:${hit.focusId ?? hit.label}`}
            type="button"
            onClick={() => onPick(hit)}
            className="flex w-full flex-col gap-0.5 rounded px-2.5 py-1.5 text-left text-xs hover:bg-accent"
          >
            <span className="break-all font-mono font-medium">{hit.label}</span>
            <span className="truncate text-muted-foreground">
              {hit.kind} · {hit.sub}
            </span>
          </button>
        ))
      )}
      {notShown > 0 ? (
        <div
          data-testid="topology-search-more"
          className="px-2.5 py-1.5 text-[11px] text-muted-foreground"
        >
          {words.moreMatches.replace("{count}", String(notShown))}
        </div>
      ) : null}
    </div>
  );
}
