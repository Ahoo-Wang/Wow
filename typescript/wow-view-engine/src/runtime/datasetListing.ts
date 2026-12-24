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

/**
 * One dataset of a service's directory, named as wow-client's `DatasetEntry`
 * names it: the bounded context it lives in, its name there, and its title.
 * A directory lists only what it serves. `version` is the directory's own
 * version of the dataset where it keeps one; a refresh registers the
 * dataset again when it moves. Without one, a changed dataset is told by
 * its descriptor's version, which the engine checks on its own schedule.
 */
export interface DatasetDirectoryEntry {
  context: string;
  dataset: string;
  title?: string;
  description?: string;
  tags?: readonly string[];
  version?: string;
  /**
   * The route it is queried by, where the directory gives one: a dataset BFF's
   * names the upstream it is of (`{prefix}/{upstream}/wow/dataset/...`).
   */
  path?: string;
}

/** What a directory lists, named as wow-client's `DatasetList` names it. */
export interface DatasetDirectoryList {
  datasets: readonly DatasetDirectoryEntry[];
  /**
   * The upstreams of a dataset BFF that gave it no listing: their datasets
   * may exist, and are not in `datasets`. Left out when the listing is whole.
   */
  missing?: readonly string[];
}

/** A dataset served, as registered: its directory entry and its definition id. */
export interface DatasetResource {
  id: string;
  entry: DatasetDirectoryEntry;
  /**
   * Which of the catalogs serves it, by its place in the list
   * `DatasetResources` was given (0 for one catalog).
   */
  catalog: number;
}

/**
 * A dataset a catalog listed under an id an earlier catalog serves:
 * left out, the earlier one's kept.
 */
export interface DatasetDuplicate {
  /** The definition id both name, `{context}.{dataset}`. */
  id: string;
  /** The entry left out, of the catalog at `dropped`. */
  entry: DatasetDirectoryEntry;
  dropped: number;
  /** The catalog whose dataset of that id is served. */
  kept: number;
}

/**
 * Something a refresh of the datasets could not read: an upstream a BFF's
 * listing misses, a catalog that could not be listed, stored wordings that
 * could not be read, or a dataset that could not be described or registered
 * (including one still served as it was read before).
 */
export type DatasetMissing =
  | {
      kind: 'upstream';
      /** The catalog whose listing misses it, by its place in the list. */
      catalog: number;
      /** The upstream's name, as the BFF gives it. */
      upstream: string;
    }
  | {
      kind: 'dataset';
      /** The catalog that lists it, by its place in the list. */
      catalog: number;
      /** The definition id, `{context}.{dataset}`. */
      id: string;
      /** The directory entry that could not be described or registered. */
      entry: DatasetDirectoryEntry;
      /** Why it could not be described or registered. */
      reason: unknown;
    }
  | {
      kind: 'catalog';
      /** The catalog that could not be listed, by its place in the list. */
      catalog: number;
      /** Why it could not be listed. */
      reason: unknown;
    }
  | {
      kind: 'wordings';
      /** The catalog whose stored wordings could not be read, by its place in the list. */
      catalog: number;
      /** Why its stored wordings could not be read. */
      reason: unknown;
    };

/** A dataset's definition id. */
export function datasetIdOf({
  context,
  dataset,
}: DatasetDirectoryEntry): string {
  return `${context}.${dataset}`;
}

/** A dataset that stands for a catalog. */
export interface StandingEntry {
  readonly entry: DatasetDirectoryEntry;
  /**
   * The upstreams missing whenever it was listed: a dataset BFF may put any of
   * them first for its name.
   */
  readonly unheard: ReadonlySet<string>;
}

/**
 * The datasets that stand for one catalog: those it lists, and those `held` of
 * it from what gave no listing — an upstream it misses or, `listed` none, all
 * of it. One held keeps its id from another upstream's dataset of the same
 * name, which is another dataset: a reader would open that one, untold. It
 * gives it up to an upstream in its `unheard`: it may only have stood in for
 * that one's, and which of the two goes first no listing said.
 */
export function standingEntries(
  listed: DatasetDirectoryList | null,
  held: readonly (DatasetResource & StandingEntry)[],
): readonly StandingEntry[] {
  const missing = new Set(listed?.missing);
  const isMissed = ({ entry }: StandingEntry) =>
    !listed || missing.has(upstreamOf(entry));
  const rest = new Map(held.map(found => [found.id, found]));
  const entries = (listed ? listed.datasets : []).map(entry => {
    const id = datasetIdOf(entry);
    const upstream = upstreamOf(entry);
    const last = rest.get(id);
    rest.delete(id);
    if (last && isMissed(last) && !last.unheard.has(upstream)) return last;
    const again = last && upstreamOf(last.entry) === upstream;
    const unheard = again
      ? new Set([...missing].filter(name => last.unheard.has(name)))
      : missing;
    return { entry, unheard };
  });
  return [...entries, ...[...rest.values()].filter(isMissed)];
}

/** The upstream a dataset BFF lists `entry` of, by its path; empty of any other. */
function upstreamOf({ path }: DatasetDirectoryEntry): string {
  return (
    /\/([^/]+)\/wow\/dataset\/[^/]+\/[^/]+\/query$/.exec(path ?? '')?.[1] ?? ''
  );
}
