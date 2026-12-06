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
import { blocksNewIntent, letGo } from '../../react/writes.js';
import {
  isViewWriteError,
  type ViewEngine,
  type WriteState,
} from '../../runtime/index.js';
import { toIssue } from '../../runtime/failure/issues.js';
import type { MessageFormatters } from '../kit/MessagesProvider.js';
import type { Saving } from './building.js';
import { HeldWrite } from '../workbench/HeldWrite.js';

/** What a dialog's save says its failure under (`toIssue`). */
export const SAVE_FAILED = 'view.save.failed';

/**
 * The one outcome a panel's 另存为视图 or 复制…并替换 dialog sent, which it
 * settles before it closes (#8104).
 *
 * Only request ids are kept; the state is read from the ledger at each
 * render, and in the effect that lets a definite answer go. An `unknown` holds the dialog open (`holding`) with 重试 and 放弃 in
 * place (`heldLine`); a definite answer — the first save's, or a retry's —
 * is let go in the effect after the commit that drew the dialog's refusal
 * line.
 */
export function useHeldCreate(
  engine: ViewEngine,
  messages: MessageFormatters,
  /** The dialog asked for: a new one is a new question, holding nothing. */
  open: object | null,
  /** A retry landed: the view is made, and the dialog is done. */
  onLanded: () => void,
) {
  const [saving, setSaving] = useState<Saving>({
    pending: false,
    error: null,
  });
  const [heldId, setHeldId] = useState<string | null>(null);
  // Set while rendering, the way React has a prop's change adjust state.
  const [asked, setAsked] = useState(open);
  if (asked !== open) {
    setAsked(open);
    if (open !== null) setHeldId(null);
  }
  // The request id of a definite answer the dialog is about to draw: its
  // state is read from the ledger in the effect after that commit (#8104).
  const answered = useRef<string | null>(null);
  const saidSaved = useRef<() => void>(() => {});
  const held = heldId === null ? undefined : engine.pendingWrites().get(heldId);
  const holding = held?.kind === 'unknown';
  useEffect(() => {
    const id = answered.current;
    if (id === null) return;
    answered.current = null;
    const state = engine.pendingWrites().get(id);
    if (state) letGo(engine, state);
  });

  /** What the dialog's create came to in the engine, with its saved line. */
  const sent = useCallback(
    (saved: () => void) => (state: WriteState) => {
      if (!blocksNewIntent(state)) {
        answered.current = state.requestId;
        return;
      }
      saidSaved.current = saved;
      setHeldId(state.requestId);
    },
    [],
  );
  const heldLine =
    holding && held ? (
      <div className="fve:flex fve:flex-col fve:gap-1" data-slot="held-create">
        <HeldWrite
          engine={engine}
          state={held}
          confirm={messages.label('label.held.create.abandon')}
          onAnswered={(answer, failure) => {
            // Answered either way: the dialog's own refusal line is over,
            // unless a retry the store refused says its own, as a save does.
            const refused =
              isViewWriteError(failure) && !blocksNewIntent(failure.state);
            if (refused) sent(saidSaved.current)(failure.state);
            setSaving({
              pending: false,
              error: refused ? toIssue(failure, SAVE_FAILED) : null,
            });
            if (answer !== 'landed') return;
            setHeldId(null);
            onLanded();
            saidSaved.current();
          }}
        />
        <p className="fve:text-xs" data-slot="held-create-wait">
          {messages.label('label.held.create.wait')}
        </p>
      </div>
    ) : undefined;
  // The sentence of an `unknown` is said only while the ledger holds that
  // create: settled through another entrance, it is over (#8104).
  const said =
    !holding && saving.error?.code === `${SAVE_FAILED}.unknown`
      ? { ...saving, error: null }
      : saving;
  return { saving: said, setSaving, holding, sent, heldLine };
}
