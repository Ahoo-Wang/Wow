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
  MountedSurfaceBase,
  WorkbenchController,
} from '../../react/index.js';

/** What a surface calls the views it switches between, in its answers. */
const NOUNS = { view: 'View', dashboard: 'Dashboard' } as const;

/**
 * The views a mounted workbench offers its host: their list, how that list
 * stands, whether leaving would lose work, and the switch to one of them,
 * which follows the workbench's live leave guard and never discards unsaved
 * work or an unknown write.
 */
export function surfaceViews(
  workbench: WorkbenchController,
  definitionId: string,
  noun: keyof typeof NOUNS,
): Pick<
  MountedSurfaceBase,
  'listViews' | 'viewListState' | 'switchView' | 'unsavedWork'
> {
  return {
    listViews: () => workbench.list.items,
    viewListState: () => workbench.list,
    unsavedWork: () => workbench.leaveReason() !== null,
    switchView: targetInstanceId => {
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
      const blocked = workbench.tryChoose(targetInstanceId);
      if (blocked === 'unknown_write') {
        const onTop =
          workbench.runtime?.getSnapshot().write?.kind === 'unknown';
        return Promise.resolve({
          ok: false,
          blockedBy: 'unknown_write',
          message: onTop
            ? `Current ${noun} has a write with an unknown outcome.`
            : `An underlying ${noun} has a write with an unknown outcome.`,
        });
      }
      if (blocked === 'dirty') {
        return Promise.resolve({
          ok: false,
          blockedBy: 'dirty',
          message: `Current ${noun} has unsaved changes.`,
        });
      }
      return Promise.resolve({
        ok: true,
        instanceId: target.id,
        title: target.title,
      });
    },
  };
}
