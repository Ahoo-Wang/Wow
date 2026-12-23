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
 * What a list of saved views may lack. The engine answers a store that fails,
 * and one that holds more than it lists, with the views it has: told as the
 * whole list, a saved view becomes one that does not exist (#10460).
 */

import type { ToolJsonObject } from '../core/contract.js';
import type { SurfaceRegistrationEntry } from './types.js';
import { formatBoundedList, toToolJsonObject } from './text.js';

/** The definitions whose views are not all in an answer, and why. */
export interface ViewListingGaps {
  /** Not asked: the answer covers so many definitions and no more. */
  readonly notAsked?: readonly string[];
  /** Not read yet. */
  readonly loading?: readonly string[];
  /** The store could not be read, or the definition is refused: by its code. */
  readonly failed?: readonly {
    readonly definitionId: string;
    readonly code: string;
  }[];
  /** Cut at so many views: there may be more. */
  readonly cut?: readonly {
    readonly definitionId: string;
    readonly at: number;
  }[];
}

/** `gaps` as members of an answer: none where nothing is missing. */
export function viewListingFields(gaps: ViewListingGaps): {
  readonly viewListing?: ToolJsonObject;
} {
  const held = Object.entries(gaps).filter(
    ([, list]) => (list as readonly unknown[] | undefined)?.length,
  );
  return held.length === 0
    ? {}
    : { viewListing: toToolJsonObject(Object.fromEntries(held)) };
}

/** What `gaps` means for whoever reads the list, a sentence each. */
export function viewListingWarnings({
  notAsked = [],
  loading = [],
  failed = [],
  cut = [],
}: ViewListingGaps): string[] {
  return [
    ...(notAsked.length > 0
      ? [
          `The saved views of ${formatBoundedList(notAsked)} were not asked for: pass definitionId to list those of one definition.`,
        ]
      : []),
    ...(loading.length > 0
      ? [
          `The saved views of ${formatBoundedList(loading)} are not all read yet, and the list may lack some.`,
        ]
      : []),
    ...failed.map(
      ({ definitionId, code }) =>
        `The saved views of ${definitionId} could not be read (${code}), and the list may lack some: do not take one it lacks for a view that does not exist.`,
    ),
    ...cut.map(
      ({ definitionId, at }) =>
        `The list of the saved views of ${definitionId} was cut at ${at}: there may be more.`,
    ),
  ];
}

/** What the list of an open surface lacks, as far as the surface says it. */
export function surfaceListingGaps(
  binding: SurfaceRegistrationEntry['binding'],
): ViewListingGaps {
  const state = binding.viewListState?.();
  if (!state) return {};
  const definitionId = binding.runtime.definition.id;
  return {
    ...(state.status === 'loading' || state.status === 'idle'
      ? { loading: [definitionId] }
      : {}),
    ...(state.error
      ? { failed: [{ definitionId, code: state.error.code }] }
      : {}),
    ...(state.cut === undefined
      ? {}
      : { cut: [{ definitionId, at: state.cut }] }),
  };
}
