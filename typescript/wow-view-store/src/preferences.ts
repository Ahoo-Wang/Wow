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

import { filter, singleQuery } from '@ahoo-wang/wow-client/dsl';
import type { WowClientOptions } from '@ahoo-wang/wow-client';
import {
  emptyPreferences,
  ViewStoreError,
  type ReadOptions,
  type ViewPreferences,
  type WriteOptions,
} from '@ahoo-wang/wow-view-engine';
import { preferencesAt, preferencesInput, toPreferences } from './views.js';
import { ViewPreferencesCommandClient } from './generated/view-store/view_preferences/commandClient.js';
import { ViewPreferencesSnapshotQueryClient } from './generated/view-store/view_preferences/queryClient.js';
import { Failure, guard, request } from './errors.js';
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
   * empty preferences, at revision `'0'`.
   */
  getPreferences(
    definitionId: string,
    options: ReadOptions = {},
  ): Promise<ViewPreferences> {
    const { signal } = options;
    return guard(async () => {
      const record = await request(() =>
        this.preferenceSnapshots.single(
          singleQuery({
            filter: filter.eq('state.definitionId', definitionId),
          }),
          { signal },
        ),
      );
      // None written yet: the port's empty preferences.
      if (record === undefined) return emptyPreferences();
      return toPreferences({ ...record.state, version: record.version });
    });
  }

  /**
   * Writes the preferences at the expected `revision` (`'0'` for ones never
   * written, which `If-Match: "0"` says). A retry under the same request id
   * is answered as the first attempt's duplicate, at its version.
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
      try {
        const result = await request(() =>
          this.preferenceCommands.setViewPreferences(
            { definitionId, ...preferencesInput(preferences) },
            {
              requestId,
              expectedVersion,
              ...(signal === undefined ? {} : { signal }),
            },
          ),
        );
        return typeof result.version === 'number'
          ? preferencesAt(preferences, result.version)
          : await this.getPreferences(definitionId, { signal });
      } catch (thrown) {
        if (!(thrown instanceof Failure) || thrown.code !== 'CONFLICT')
          throw thrown;
        throw new ViewStoreError('CONFLICT', thrown.message, {
          ...thrown.held(),
          preferences: await this.getPreferences(definitionId, { signal }),
        });
      }
    });
  }
}
