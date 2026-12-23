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
  MountedRecordSurface,
  WorkbenchController,
} from '../../react/index.js';

/** What a surface calls the views it switches between, in its answers. */
const NOUNS = { view: 'View', dashboard: 'Dashboard' } as const;

/**
 * The views a mounted workbench offers its host: their list, how that list
 * stands, and the switch to one of them, which leaves unsaved changes only
 * when it is told to throw them away.
 */
export function surfaceViews(
  workbench: WorkbenchController,
  runtime: { getSnapshot(): { readonly dirty: boolean }; revert(): void },
  definitionId: string,
  noun: keyof typeof NOUNS,
): Pick<MountedRecordSurface, 'listViews' | 'viewListState' | 'switchView'> {
  return {
    listViews: () => workbench.list.items,
    viewListState: () => workbench.list,
    switchView: (targetInstanceId, options) => {
      const target = workbench.list.items.find(
        item => item.id === targetInstanceId,
      );
      if (!target) {
        return Promise.resolve({
          ok: false,
          blockedBy: 'not_found',
          message: `${NOUNS[noun]} "${targetInstanceId}" was not found in "${definitionId}".`,
        });
      }
      const { dirty } = runtime.getSnapshot();
      if (dirty && options?.forceDiscardDirty !== true) {
        return Promise.resolve({
          ok: false,
          blockedBy: 'dirty',
          message: `Current ${noun} has unsaved changes.`,
        });
      }
      if (dirty) runtime.revert();
      workbench.choose(targetInstanceId);
      return Promise.resolve({
        ok: true,
        instanceId: target.id,
        title: target.title,
      });
    },
  };
}
