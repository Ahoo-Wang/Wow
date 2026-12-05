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

import { useState } from 'react';
import type { WorkbenchController } from '../../react/index.js';
import { PreferencesUnread } from '../../react/writes.js';
import { useViewMessages } from '../kit/MessagesProvider.js';

/**
 * The tray's auto-run switch over its host's preference (the workbench, or
 * the new-analysis dialog). A press whose write fails is said under the
 * switch: not saved, the switch showing what is stored; or not saved and not
 * read again, the switch showing what it showed before. The host has let the
 * write's outcome go by then (`writeAutoRun`), so nothing else is left to
 * settle. The line goes at the next press — a press that fails again says it
 * again — and with the tray.
 */
export function useAutoRunSwitch(
  host: Pick<WorkbenchController, 'autoRun' | 'setAutoRun'>,
): { on: boolean; set(on: boolean): void; failed: string | null } {
  const messages = useViewMessages();
  const [failed, setFailed] = useState<string | null>(null);
  return {
    on: host.autoRun,
    failed,
    set: on => {
      setFailed(null);
      host
        .setAutoRun(on)
        .catch((error: unknown) =>
          setFailed(
            messages.label(
              error instanceof PreferencesUnread
                ? 'label.analysis.auto-run-unread'
                : 'label.analysis.auto-run-unsaved',
            ),
          ),
        );
    },
  };
}
