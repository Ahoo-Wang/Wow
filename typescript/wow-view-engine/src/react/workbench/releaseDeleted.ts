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
import type { ViewEngine } from '../../runtime/index.js';
import type { OpenViewState } from '../useOpenView.js';

/** The default view a workbench opened, kept apart from `chosen`. */
interface OpenedDefault {
  engine: ViewEngine;
  definitionId: string;
  kindsKey: string;
  id: string;
}

/**
 * Remembers the id that opened while riding on the default (`chosen === null`)
 * so moving the default, reordering views, or a failed preferences reload does
 * not replace the open view and discard its draft. Released when another view
 * is chosen or handed over, the view is deleted, or the definition changes;
 * `chosen` stays `null` for the host.
 */
export function useOpenedDefault(
  engine: ViewEngine,
  definitionId: string,
  kindsKey: string,
  initialId: string | null,
  defaultInstanceId: string | null,
): {
  chosen: string | null;
  openId: string | null;
  select(id: string | null): void;
} {
  const [chosen, setChosen] = useState<string | null>(initialId);
  const [opened, setOpened] = useState<OpenedDefault | null>(null);
  const matches =
    opened !== null &&
    opened.engine === engine &&
    opened.definitionId === definitionId &&
    opened.kindsKey === kindsKey;
  if (chosen === null && !matches && defaultInstanceId !== null) {
    setOpened({ engine, definitionId, kindsKey, id: defaultInstanceId });
  }
  const remembered = chosen === null && matches ? opened.id : null;
  const openId = chosen ?? remembered ?? defaultInstanceId;
  const select = useCallback((id: string | null) => {
    setOpened(null);
    setChosen(id);
  }, []);
  return { chosen, openId, select };
}

/** What `useReleaseDeleted` watches, and how it lets the open view go. */
export interface ReleaseDeletedOptions {
  /** The id actually being opened: the pin, or the remembered default. */
  openId: string | null;
  /** What opening `openId` answered (`useOpenView`). */
  opened: OpenViewState;
  /** Lets the pin and any remembered default go, with `null`. */
  select: (id: string | null) => void;
}

/**
 * Lets the open view go once it is gone — whether pinned or remembered from
 * the default.
 *
 * A delete from the manager disposes the runtime; `useOpenView` asks for the
 * id again and is told there is no such view. That is the cue — and only for
 * a view that was open, never for an id the host asked for and the store
 * never had, which is a mistake to report rather than to navigate away from.
 *
 * Every workbench needs it, and for the same reason: an id left held on a
 * deleted view answers "not found" for as long as the page is open, so the
 * page would never move on to the view that is still there.
 */
export function useReleaseDeleted({
  openId,
  opened,
  select,
}: ReleaseDeletedOptions): void {
  const wasOpen = useRef<string | null>(null);
  const { runtime } = opened;
  const failed = opened.error?.code;
  useEffect(() => {
    if (runtime) wasOpen.current = openId;
  }, [runtime, openId]);
  useEffect(() => {
    if (openId === null || openId !== wasOpen.current) return;
    if (failed !== 'view.open.failed.not-found') return;
    wasOpen.current = null;
    select(null);
  }, [openId, failed, select]);
}
