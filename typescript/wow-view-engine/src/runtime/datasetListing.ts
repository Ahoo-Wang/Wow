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

import type {
  DatasetDirectoryEntry,
  DatasetDirectoryList,
  DatasetResource,
} from './datasetResources.js';

/** A dataset's definition id. */
export function datasetIdOf({
  context,
  dataset,
}: DatasetDirectoryEntry): string {
  return `${context}.${dataset}`;
}

/**
 * The datasets that stand for one catalog: those it lists, and those `held` of
 * it from what gave no listing — an upstream it misses or, `listed` none, all
 * of it. One held keeps its id from another upstream's dataset of the same
 * name, which is another dataset: a reader would open that one, untold.
 */
export function standingEntries(
  listed: DatasetDirectoryList | null,
  held: readonly DatasetResource[],
): readonly DatasetDirectoryEntry[] {
  const missing = new Set<string | undefined>(listed?.missing);
  const kept = new Map(
    held
      .filter(({ entry }) => !listed || missing.has(upstreamOf(entry)))
      .map(({ id, entry }) => [id, entry]),
  );
  const entries = (listed?.datasets ?? []).map(entry => {
    const id = datasetIdOf(entry);
    const standing = kept.get(id) ?? entry;
    kept.delete(id);
    return standing;
  });
  return [...entries, ...kept.values()];
}

/** The upstream a dataset BFF lists `entry` of, by its path; `undefined` of any other. */
function upstreamOf({ path }: DatasetDirectoryEntry): string | undefined {
  return /\/([^/]+)\/wow\/dataset\/[^/]+\/[^/]+\/query$/.exec(path ?? '')?.[1];
}
