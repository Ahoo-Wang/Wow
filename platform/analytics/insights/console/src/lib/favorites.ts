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

import type { ConsoleCaller } from "@ahoo-wang/wow-console-kit";
import { useCallback, useEffect, useState } from "react";

const FAVORITES_KEY = "wow-insights-favorites";

const NO_FAVORITES: ReadonlySet<string> = new Set();

/** Where a caller's favorites are kept: by tenant and user, so a role change keeps them. */
function favoritesKey(
  caller: Pick<ConsoleCaller, "tenant" | "user">,
): string {
  return `${FAVORITES_KEY}:${JSON.stringify([caller.tenant, caller.user])}`;
}

function readFavorites(key: string | null): ReadonlySet<string> {
  if (key === null) return NO_FAVORITES;
  try {
    const raw = window.localStorage.getItem(key);
    if (!raw) return NO_FAVORITES;
    const parsed: unknown = JSON.parse(raw);
    if (!Array.isArray(parsed)) return NO_FAVORITES;
    return new Set(parsed.filter((item): item is string => typeof item === "string"));
  } catch {
    return NO_FAVORITES;
  }
}

function writeFavorites(key: string, ids: ReadonlySet<string>): void {
  try {
    window.localStorage.setItem(key, JSON.stringify([...ids]));
  } catch {
    // Ignore storage write errors.
  }
}

/** Removes the list every caller of this browser once shared: whose it was is unknown. */
function removeSharedFavorites(): void {
  try {
    window.localStorage.removeItem(FAVORITES_KEY);
  } catch {
    // Ignore storage write errors.
  }
}

/**
 * Browser-persisted favorite dataset ids of `caller` for Data Plaza quick
 * access. Nobody signed in has none, and marks none.
 */
export function useFavoriteDatasets(
  caller: Pick<ConsoleCaller, "tenant" | "user"> | null,
): {
  readonly favorites: ReadonlySet<string>;
  toggleFavorite(id: string): void;
} {
  const key = caller && favoritesKey(caller);
  const [held, setHeld] = useState(() => ({
    key,
    favorites: readFavorites(key),
  }));
  // Read while rendering, not in an effect: no frame shows another caller's.
  let current = held;
  if (held.key !== key) {
    current = { key, favorites: readFavorites(key) };
    setHeld(current);
  }

  useEffect(removeSharedFavorites, []);

  const toggleFavorite = useCallback(
    (id: string) => {
      if (key === null) return;
      setHeld((latest) => {
        // A press on what was drawn for an earlier caller marks nothing.
        if (latest.key !== key) return latest;
        const next = new Set(latest.favorites);
        if (next.has(id)) {
          next.delete(id);
        } else {
          next.add(id);
        }
        writeFavorites(key, next);
        return { key, favorites: next };
      });
    },
    [key],
  );

  return { favorites: current.favorites, toggleFavorite };
}
