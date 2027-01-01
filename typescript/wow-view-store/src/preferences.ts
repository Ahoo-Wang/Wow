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

import { filter, listQuery } from '@ahoo-wang/wow-client/dsl';
import type { CommandResult, WowClientOptions } from '@ahoo-wang/wow-client';
import {
  emptyPreferences,
  ViewStoreError,
  type ReadFreshness,
  type SourceOptions,
  type ViewPreferences,
  type WriteOptions,
} from '@ahoo-wang/wow-view-engine';
import { preferencesAt, preferencesInput, toPreferences } from './views.js';
import { ViewPreferencesCommandClient } from './generated/view-store/view_preferences/commandClient.js';
import { ViewPreferencesSnapshotQueryClient } from './generated/view-store/view_preferences/queryClient.js';
import { Failure, guard, request } from './errors.js';
import { requireCompleteFreshness, worseFreshness } from './freshness.js';
import { versionOf } from './viewWrites.js';

/**
 * The caller's preferences of each definition, on the service's
 * `view_preferences` aggregate: read by its snapshot, written by
 * `set-view-preferences`. `WowViewStore`'s preference methods are these.
 */
export class Preferences {
  private readonly preferenceCommands: ViewPreferencesCommandClient;
  private readonly preferenceSnapshots: ViewPreferencesSnapshotQueryClient;

  constructor(client: WowClientOptions) {
    this.preferenceCommands = new ViewPreferencesCommandClient(client);
    this.preferenceSnapshots = new ViewPreferencesSnapshotQueryClient(client);
  }

  /**
   * The caller's preferences of the definition, in the request's
   * application: the service derives their id from the owner, the
   * application and the definition. None written yet reads as the port's
   * empty preferences, at revision `'0'`; none found while the snapshots are
   * rebuilding or behind is `UNAVAILABLE`, as they may be written all the
   * same. How fresh the answer is goes to `options.onFreshness`.
   */
  getPreferences(
    definitionId: string,
    options: SourceOptions = {},
  ): Promise<ViewPreferences> {
    const { signal } = options;
    return guard(async () => {
      let observed: ReadFreshness | undefined;
      const { list } = await request(() =>
        this.preferenceSnapshots.list(
          listQuery({
            filter: filter.eq('state.definitionId', definitionId),
            limit: 1,
          }),
          {
            signal,
            onFreshness: reported => {
              observed = worseFreshness(observed, reported);
            },
          },
        ),
      );
      signal?.throwIfAborted();
      const freshness = observed ?? 'unknown';
      if (list.length === 0)
        requireCompleteFreshness(freshness, 'View preferences');
      options.onFreshness?.(freshness);
      // None written yet: the port's empty preferences.
      if (list.length === 0) return emptyPreferences();
      const record = list[0];
      return toPreferences({ ...record.state, version: record.version });
    });
  }

  /**
   * Writes the preferences at the expected `revision` (`'0'` for ones never
   * written, which `If-Match: "0"` says). A retry under the same request id
   * is answered as the first attempt's duplicate, at its version.
   *
   * The answer is what the write did, whatever the read after it does: a
   * conflict whose preferences cannot be read again is still `CONFLICT`,
   * without them (the engine reads them itself), and a write that landed
   * without saying its version, read back in vain, is answered at the
   * version it expected moved on, as an instance write's is.
   */
  setPreferences(
    definitionId: string,
    preferences: ViewPreferences,
    options: WriteOptions,
  ): Promise<ViewPreferences> {
    return guard(async () => {
      const { requestId, signal } = options;
      // A revision this store never issues is refused before anything is
      // sent, as INVALID, as an instance write's is (#6918, #7022).
      const expectedVersion = versionOf(preferences.revision);
      let result: CommandResult;
      try {
        result = await request(() =>
          this.preferenceCommands.setViewPreferences(
            { definitionId, ...preferencesInput(preferences) },
            {
              requestId,
              expectedVersion,
              ...(signal === undefined ? {} : { signal }),
            },
          ),
        );
      } catch (thrown) {
        if (!(thrown instanceof Failure) || thrown.code !== 'CONFLICT')
          throw thrown;
        const held = await this.readAgain(definitionId, signal);
        throw new ViewStoreError('CONFLICT', thrown.message, {
          ...thrown.held(),
          ...(held === undefined ? {} : { preferences: held }),
        });
      }
      if (typeof result.version === 'number')
        return preferencesAt(preferences, result.version);
      return (
        (await this.readAgain(definitionId, signal)) ??
        preferencesAt(preferences, expectedVersion + 1)
      );
    });
  }

  /** The preferences as they are now, or `undefined` when they cannot be read. */
  private async readAgain(
    definitionId: string,
    signal: AbortSignal | undefined,
  ): Promise<ViewPreferences | undefined> {
    try {
      return await this.getPreferences(definitionId, { signal });
    } catch {
      return undefined;
    }
  }
}
