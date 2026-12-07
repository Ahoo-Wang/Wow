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

import { useCallback, useEffect, useRef, useState } from 'react';
import type { ViewPreferences } from '../../model/index.js';
import type { ViewEngine } from '../../runtime/index.js';
import type { ViewListState } from '../useViewList.js';
import { settleFailedPreferenceWrite } from '../writes.js';

/** What a host of the tray's auto-run switch hands it. */
interface AutoRunPreference {
  autoRun: boolean;
  setAutoRun(on: boolean): Promise<void>;
}

/**
 * 「改了就跑」 (D20) as the workbench holds it: the reader's preference for
 * the definition, on when unsaid, and the write that changes it.
 *
 * A write that fails is settled here, since the switch has nowhere to offer
 * a retry (`writeAutoRun`): the switch then shows the value the store was
 * read to hold, or — when that read failed too — the value it showed before
 * the press. That value stands until the list's preferences bring a new
 * answer, a reload that fails included, so a failed reload does not drop the
 * switch to the unsaid default. Either way the press still rejects, for the
 * switch to say so.
 */
export function useAutoRun(
  engine: ViewEngine,
  definitionId: string,
  list: Pick<ViewListState, 'preferences' | 'refresh'>,
): AutoRunPreference {
  const preferences = list.preferences.value;
  const [kept, setKept] = useState<{
    on: boolean;
    against: ViewPreferences | null;
  } | null>(null);
  const autoRun =
    kept && (preferences === null || preferences === kept.against)
      ? kept.on
      : (preferences?.autoRun ?? true);
  const reload = list.refresh;
  const setAutoRun = useCallback(
    async (on: boolean) => {
      setKept(null);
      await writeAutoRun(engine, definitionId, on, {
        stored: value => {
          setKept({ on: value, against: preferences });
          reload();
        },
        unread: () => setKept({ on: autoRun, against: preferences }),
      });
      // Keep the saved value until the list's reload answers anew, so a failed
      // reload does not fall back to the unsaid default (#8106).
      setKept({ on, against: preferences });
      reload();
    },
    [engine, definitionId, reload, autoRun, preferences],
  );
  return { autoRun, setAutoRun };
}

/**
 * 「改了就跑」 as the new-analysis dialog holds it: read once per definition
 * chosen, switched at the press, and settled like the workbench's when the
 * write fails. A settle that comes back after another definition was chosen
 * changes nothing: the value it read is the other definition's.
 */
export function useHeldAutoRun(
  engine: ViewEngine,
  definitionId: string | null,
): AutoRunPreference {
  const [autoRun, setAutoRunState] = useState(true);
  const chosen = useRef(definitionId);
  useEffect(() => {
    chosen.current = definitionId;
    if (!definitionId) return;
    let live = true;
    const reading = new AbortController();
    engine.preferences(definitionId, { signal: reading.signal }).then(
      preferences => {
        if (live) setAutoRunState(preferences.autoRun ?? true);
      },
      () => undefined,
    );
    return () => {
      live = false;
      reading.abort();
    };
  }, [engine, definitionId]);
  const setAutoRun = useCallback(
    async (on: boolean) => {
      const before = autoRun;
      setAutoRunState(on);
      // No switch is drawn before a definition is chosen.
      if (!definitionId) return;
      const show = (value: boolean) => {
        if (chosen.current === definitionId) setAutoRunState(value);
      };
      await writeAutoRun(engine, definitionId, on, {
        stored: show,
        unread: () => show(before),
      });
    },
    [engine, definitionId, autoRun],
  );
  return { autoRun, setAutoRun };
}

/**
 * Writes the auto-run preference; on a failure, settles it
 * (`settleFailedPreferenceWrite`) and tells the host what to show before
 * rejecting: `stored` with what the store holds once it was read again, or
 * `unread` when that read failed too (the rejection is then
 * `PreferencesUnread`). Both hosts of the tray's switch write through this.
 * The switch sends one press at a time (`useAutoRunSwitch`), so no two of
 * these overlap for one host.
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
