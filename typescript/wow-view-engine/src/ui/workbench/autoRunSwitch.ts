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

import { useEffect, useRef, useState } from 'react';
import type { WorkbenchController } from '../../react/index.js';
import { PreferencesUnread } from '../../react/writes.js';
import type { OwnAnnouncer } from '../kit/Announcer.js';
import { useViewMessages } from '../kit/MessagesProvider.js';

/** The tray's auto-run switch, as the tray draws it. */
export interface AutoRunSwitch {
  on: boolean;
  /**
   * A press is out: the switch takes no further press until it has settled
   * (the tray draws it read-only, still in the tab order).
   */
  busy: boolean;
  set(on: boolean): void;
  /** The last press's failure, said under the switch; null when none. */
  failed: string | null;
}

/**
 * The tray's auto-run switch over its host's preference (the workbench, or
 * the new-analysis dialog). One press at a time: while one is out — its
 * write, and when it fails the read after it — the switch takes no other,
 * so no second write is refused as in flight and no late answer of an
 * earlier press speaks over a later one.
 *
 * A press whose write fails is said under the switch: not saved, the switch
 * showing what is stored; or not saved and not read again, the switch
 * showing what it showed before. The host has let the write's outcome go by
 * then (`writeAutoRun`), so nothing else is left to settle. The line belongs
 * to the view it was said over (`view`): it goes at the next press and when
 * another view is open, and it is said once through the parts' voice
 * (`say`), so a tray folded and opened again shows it without saying it
 * again.
 */
export function useAutoRunSwitch(
  host: Pick<WorkbenchController, 'autoRun' | 'setAutoRun'>,
  view: unknown,
  voice: Pick<OwnAnnouncer, 'say' | 'clear'>,
): AutoRunSwitch {
  const messages = useViewMessages();
  const { say, clear } = voice;
  const [busy, setBusy] = useState(false);
  const [failed, setFailed] = useState<{ view: unknown; line: string } | null>(
    null,
  );
  const shown = failed && failed.view === view ? failed.line : null;
  const previous = useRef<string | null>(null);
  useEffect(() => {
    const before = previous.current;
    previous.current = shown;
    // Empty the live region if it still holds a failure line that has left
    // the screen (#8106), without disturbing a newer query announcement.
    if (before !== null && shown === null) clear(before);
  }, [shown, clear]);
  return {
    on: host.autoRun,
    busy,
    failed: shown,
    set: on => {
      setFailed(null);
      setBusy(true);
      host
        .setAutoRun(on)
        .catch((error: unknown) => {
          const line = messages.label(
            error instanceof PreferencesUnread
              ? 'label.analysis.auto-run-unread'
              : 'label.analysis.auto-run-unsaved',
          );
          setFailed({ view, line });
          say(line);
        })
        .finally(() => setBusy(false));
    },
  };
}
