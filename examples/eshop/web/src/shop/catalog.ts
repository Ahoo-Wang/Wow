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

import { filter } from "@ahoo-wang/wow-client/dsl";
import { IDS_PER_READ } from "./lists";
import { useSession } from "./session";
import { useLoad, type Loaded } from "./useLoad";

/** A product's stock in the inventory: what is free to reserve, and what is on hand. */
export interface Stock {
  readonly available: number;
  readonly onHand: number;
}

/** The ids, each once, as a load's key. */
function keyOf(ids: readonly string[]): string {
  return [...new Set(ids)].sort().join(",");
}

/**
 * The records of `ids` (each once), read by `read` in queries of at most
 * {@link IDS_PER_READ} ids each, side by side: a page of the whole catalog
 * holds more ids than one query may ask for (the service's list and filter
 * bounds, 1000 each).
 */
async function readByIds<R>(
  ids: readonly string[],
  read: (ids: string[]) => Promise<readonly R[]>,
): Promise<R[]> {
  const parts: string[][] = [];
  for (let start = 0; start < ids.length; start += IDS_PER_READ)
    parts.push(ids.slice(start, start + IDS_PER_READ));
  return (await Promise.all(parts.map(read))).flat();
}

/** The catalog's names of some products: the names read, the read itself, and its retry. */
export interface ProductNames {
  /** By id; a product the catalog does not have, or one whose name is not read, has none, and is shown by its id. */
  readonly names: ReadonlyMap<string, string>;
  /** The read, so that a page names the catalog when it did not answer. */
  readonly read: Loaded<ReadonlyMap<string, string>>;
  readonly retry: () => void;
}

/** The catalog's names of the products `ids` names, by id, in a query per 200 ids. */
export function useProductNames(ids: readonly string[]): ProductNames {
  const { clients } = useSession();
  const unique = [...new Set(ids)];
  const [names, retry] = useLoad(
    async (signal) =>
      new Map(
        (
          await readByIds(unique, async (part) =>
            (
              await clients.catalog.product.snapshots.list(
                { filter: filter.ids(part), limit: part.length },
                { signal },
              )
            ).list,
          )
        ).map((record) => [record.aggregateId, record.state.name]),
      ),
    `names:${keyOf(unique)}`,
  );
  return {
    names: names.status === "loaded" ? names.value : new Map(),
    read: names,
    retry,
  };
}

/**
 * The inventory's stock of the products `ids` names, by id, in a query per
 * 200 ids rather than a state read per product: a product never stocked is
 * not in it. A new `revision`, or the retry, reads it again.
 */
export function useStocks(
  ids: readonly string[],
  revision = 0,
): [Loaded<ReadonlyMap<string, Stock>>, () => void] {
  const { clients } = useSession();
  const unique = [...new Set(ids)];
  const [stocks, retry] = useLoad(
    async (signal) =>
      new Map(
        (
          await readByIds(unique, async (part) =>
            (
              await clients.inventory.stock.snapshots.list(
                { filter: filter.ids(part), limit: part.length },
                { signal },
              )
            ).list,
          )
        ).map((record): [string, Stock] => [
          record.aggregateId,
          { available: record.state.available, onHand: record.state.onHand },
        ]),
      ),
    `stocks:${keyOf(unique)}:${revision}`,
  );
  return [stocks, retry];
}

/** A product's name, or its id when the catalog has none for it. */
export function nameOf(names: ReadonlyMap<string, string>, id: string): string {
  return names.get(id) ?? id;
}
