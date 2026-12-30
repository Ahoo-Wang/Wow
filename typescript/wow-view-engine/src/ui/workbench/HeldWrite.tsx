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
import type { ViewEngine, WriteState } from '../../runtime/index.js';
import { Button } from '../components/button.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { OutcomeActions } from '../kit/OutcomeActions.js';

/** What became of a retry or an abandon pressed on a held write. */
export type HeldAnswer = 'landed' | 'abandoned' | 'again';

/**
 * An `unknown` a dialog sent, read from the engine's ledger, with the two ways
 * out of it in place (#8104): 重试 replays the same request, 放弃 asks first —
 * the write may have landed — and then stops holding it.
 *
 * Nothing is kept here but whether the confirm is showing: the state is the
 * ledger's, read by the dialog at each render. 放弃 acts only on the very
 * state drawn, 重试 only while the ledger still holds the request without an
 * answer: on a write the ledger has settled or answered meanwhile, from
 * another entrance, either sends nothing and answers `again`, and the dialog
 * draws what the ledger holds now.
 */
export function HeldWrite({
  engine,
  state,
  confirm,
  onAnswered,
}: {
  engine: ViewEngine;
  state: WriteState;
  /** The question 放弃 asks first, saying what may already have landed. */
  confirm: string;
  /** What a press came to; the dialog draws the rest from the ledger. */
  onAnswered(answer: HeldAnswer): void;
}) {
  const messages = useViewMessages();
  const [confirming, setConfirming] = useState(false);
  const [busy, setBusy] = useState(false);
  const id = state.requestId;

  // Whether the ledger still holds the very state drawn (#8104).
  const drawn = () => engine.pendingWrites().get(id) === state;

  const retry = () => {
    // A write retried into another answer since is not replayed: the store
    // may have refused it, and only the dialog drawing it says so. One that
    // got no answer again is still what the line says, and is replayed.
    if (engine.pendingWrites().get(id)?.kind !== 'unknown')
      return onAnswered('again');
    setBusy(true);
    engine.retryWrite({ id }).then(
      made => {
        setBusy(false);
        // A create answers nothing once its view was deleted: none is saved.
        const gone = state.payload.action === 'create' && !made;
        onAnswered(gone ? 'abandoned' : 'landed');
      },
      () => {
        setBusy(false);
        onAnswered('again');
      },
    );
  };
  const abandon = () => {
    setConfirming(false);
    // Only the very state drawn: one retried into another answer through
    // another entrance since is drawn again from the ledger instead.
    // The engine refuses nothing it holds, so the very state drawn goes.
    if (!drawn()) return onAnswered('again');
    engine.abandonWrite({ id });
    onAnswered('abandoned');
  };

  if (confirming)
    return (
      <div
        role="group"
        className="fve:flex fve:flex-wrap fve:items-center fve:gap-2 fve:text-xs"
        data-slot="held-write-confirm"
      >
        <span>{confirm}</span>
        <Button size="xs" variant="destructive" onClick={abandon}>
          {messages.label('label.unknown.leave')}
        </Button>
        <Button
          size="xs"
          variant="outline"
          onClick={() => setConfirming(false)}
        >
          {messages.label('label.held.keep')}
        </Button>
      </div>
    );
  return (
    <OutcomeActions
      state={state}
      surface="row"
      pending={busy}
      actions={{ retry, leave: () => setConfirming(true) }}
    />
  );
}
