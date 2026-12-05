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

import { useCallback, useState } from 'react';
import type { ViewPreferences } from '../../model/index.js';
import type { ViewEngine } from '../../runtime/index.js';
import type { ViewListState } from '../useViewList.js';
import { settleFailedPreferenceWrite } from '../writes.js';

/**
 * 「改了就跑」 (D20) as the workbench holds it: the reader's preference for
 * the definition, on when unsaid, and the write that changes it.
 *
 * A write that fails is settled here, since the switch has nowhere to offer
 * a retry (`settleFailedPreferenceWrite`): its outcome is let go and the
 * preferences read again, then the list reloads, so the switch reads what
 * the store holds. Only when that read fails too does the switch keep the
 * value it had before the press, until the list's preferences answer anew.
 * Either way the press still rejects, for the switch to say so.
 */
export function useAutoRun(
  engine: ViewEngine,
  definitionId: string,
  list: Pick<ViewListState, 'preferences' | 'refresh'>,
): { autoRun: boolean; setAutoRun(on: boolean): Promise<void> } {
  const preferences = list.preferences.value;
  // The value kept after a read that failed, against the preferences then
  // on hand: a new answer of the list's is a new object, and takes over.
  const [kept, setKept] = useState<{
    on: boolean;
    against: ViewPreferences | null;
  } | null>(null);
  const autoRun =
    kept && kept.against === preferences
      ? kept.on
      : (preferences?.autoRun ?? true);
  const reload = list.refresh;
  const setAutoRun = useCallback(
    async (on: boolean) => {
      setKept(null);
      await writeAutoRun(engine, definitionId, on, {
        stored: () => reload(),
        unread: () => setKept({ on: autoRun, against: preferences }),
      });
      reload();
    },
    [engine, definitionId, reload, autoRun, preferences],
  );
  return { autoRun, setAutoRun };
}

/**
 * Writes the auto-run preference; on a failure, settles it
 * (`settleFailedPreferenceWrite`) and tells the host what to show before
 * rejecting: `stored` with what the store holds once it was read again, or
 * `unread` when that read failed too (the rejection is then
 * `PreferencesUnread`). Both hosts of the tray's switch write through this:
 * the workbench (`useAutoRun`) and the new-analysis dialog.
 */
export async function writeAutoRun(
  engine: Pick<ViewEngine, 'setAutoRun' | 'abandonWrite' | 'preferences'>,
  definitionId: string,
  on: boolean,
  show: { stored(autoRun: boolean): void; unread(): void },
): Promise<void> {
  try {
    await engine.setAutoRun(definitionId, on);
  } catch (error) {
    let stored: ViewPreferences;
    try {
      stored = await settleFailedPreferenceWrite(engine, definitionId, error);
    } catch (unread) {
      show.unread();
      throw unread;
    }
    show.stored(stored.autoRun ?? true);
    throw error;
  }
}
