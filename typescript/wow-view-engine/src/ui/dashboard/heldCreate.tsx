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
import { issue } from '../../filter/index.js';
import type { Issue } from '../../model/index.js';
import { usePendingWrites } from '../../react/pendingWrites.js';
import { blocksNewIntent, letGo } from '../../react/writes.js';
import type { ViewEngine, WriteState } from '../../runtime/index.js';
import {
  blockingCreateOf,
  settledOutcomeOf,
} from '../../runtime/ledgerFeed.js';
import { FieldError } from '../components/field.js';
import type { MessageFormatters } from '../kit/MessagesProvider.js';
import { HeldWrite } from '../workbench/HeldWrite.js';

/** What a dialog's save says its failure under (`toIssue`). */
export const SAVE_FAILED = 'view.save.failed';

/** Where a dialog's save stands, which the dialog says. */
export interface Saving {
  pending: boolean;
  error: Issue | null;
}

/**
 * A held create the dialog follows in the ledger: either its own create
 * (`own: true`), or an earlier unowned `unknown` create under the same
 * definition and title that blocked this dialog's submit (`own: false`, #8179).
 */
interface HeldEntry {
  id: string;
  own: boolean;
}

/**
 * A definite answer's sentence, as `toIssue` says the `ViewWriteError` it was
 * thrown as: a refusal in its own words, anything else by its kind.
 */
function sentenceOf(state: WriteState): Issue {
  return state.kind === 'rejected'
    ? state.issue
    : issue(`${SAVE_FAILED}.${state.kind}`, []);
}

/**
 * The one outcome a panel's 另存为视图 or 复制…并替换 dialog sent, which it
 * settles before it closes (#8104), or an earlier unowned `unknown` create
 * that blocked the same title so the dialog can retry or abandon it in place
 * (#8179).
 *
 * Only the create's request id is kept; what the ledger holds under it is
 * read at each render (`usePendingWrites`, which redraws as the ledger
 * moves), whichever entrance answered it last. An own `unknown` holds the
 * dialog open (`holding`) with 重试 and 放弃 in place (`heldLine`); if
 * another entrance's retry lands it, the ledger's settled record tells the
 * dialog to close and announce saved (#8179). A definite answer — the first
 * save's, a retry's, or one another entrance's retry left — is said, and let
 * go in the effect after the commit that drew it, keeping only its sentence
 * for this opening.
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
  const [heldEntry, setHeldEntry] = useState<HeldEntry | null>(null);
  const [blockedTarget, setBlockedTarget] = useState<{
    definitionId: string;
    title: string;
  } | null>(null);
  // Set while rendering, the way React has a prop's change adjust state.
  // Clearing on close too (`open === null`) stops a closed dialog from
  // calling `letGo` in the background if another entrance settles board A's
  // write later (#8178).
  const [asked, setAsked] = useState(open);
  if (asked !== open) {
    setAsked(open);
    setHeldEntry(null);
    setBlockedTarget(null);
  }
  const saidSaved = useRef<() => void>(() => {});
  const landedRef = useRef<string | null>(null);
  const writes = usePendingWrites(engine);

  if (blockedTarget !== null) {
    const found = blockingCreateOf(
      writes,
      blockedTarget.definitionId,
      blockedTarget.title,
    );
    setBlockedTarget(null);
    if (found) setHeldEntry({ id: found.requestId, own: false });
  }

  const held = heldEntry === null ? undefined : writes.get(heldEntry.id);
  const isUnknown = held?.kind === 'unknown';
  // Only the dialog's own `unknown` prevents closing it; an earlier left-over
  // that blocked this submit still lets the user dismiss the dialog (#8179).
  const holding = Boolean(heldEntry?.own && isUnknown);
  const answer = held && !isUnknown ? held : undefined;
  const landedElsewhere = Boolean(
    heldEntry?.own &&
    held === undefined &&
    settledOutcomeOf(writes, heldEntry.id) === 'landed',
  );
  const blockingSettled = Boolean(
    heldEntry && !heldEntry.own && held === undefined,
  );

  const finishLanding = useCallback(
    (requestId: string) => {
      if (landedRef.current === requestId) return;
      landedRef.current = requestId;
      setSaving({ pending: false, error: null });
      setHeldEntry(null);
      onLanded();
      saidSaved.current();
    },
    [onLanded],
  );

  useEffect(() => {
    if (!answer) return;
    // The ledger is the system this follows: what it no longer holds, the
    // dialog keeps the sentence of, for the rest of this opening.
    // eslint-disable-next-line react-hooks/set-state-in-effect -- see above
    setSaving({ pending: false, error: sentenceOf(answer) });
    setHeldEntry(null);
    letGo(engine, answer);
  }, [answer, engine]);

  useEffect(() => {
    if (!landedElsewhere || !heldEntry) return;
    // Another entrance's retry landed this dialog's create: close with saved
    // feedback just as the dialog's own retry does (#8179).
    finishLanding(heldEntry.id);
  }, [landedElsewhere, heldEntry, finishLanding]);

  useEffect(() => {
    if (!blockingSettled) return;
    // The blocking left-over was settled (retried or abandoned, here or
    // elsewhere): clear the refusal so this dialog can save again (#8179).
    // eslint-disable-next-line react-hooks/set-state-in-effect -- following the ledger
    setSaving(current =>
      current.error?.code === 'view.write.unknown-pending'
        ? { pending: false, error: null }
        : current,
    );
    setHeldEntry(null);
  }, [blockingSettled]);

  /** What the dialog's create came to in the engine, with its saved line. */
  const sent = useCallback(
    (saved: () => void) => (state: WriteState) => {
      if (blocksNewIntent(state)) saidSaved.current = saved;
      setHeldEntry({ id: state.requestId, own: true });
    },
    [],
  );

  /** A submit hit an existing unowned `unknown` create under this key (#8179). */
  const blocked = useCallback((definitionId: string, title: string) => {
    setBlockedTarget({ definitionId, title });
  }, []);

  const heldLine =
    isUnknown && held && heldEntry ? (
      <div className="fve:flex fve:flex-col fve:gap-1" data-slot="held-create">
        {!heldEntry.own && saving.error && (
          <FieldError>{messages.issue(saving.error)}</FieldError>
        )}
        <HeldWrite
          engine={engine}
          state={held}
          confirm={messages.label('label.held.create.abandon')}
          onAnswered={answered => {
            if (!heldEntry.own) {
              if (answered === 'landed' || answered === 'abandoned') {
                setSaving({ pending: false, error: null });
                setHeldEntry(null);
              }
              return;
            }
            // Only a landing is the dialog's to act on. A retry the store
            // refused, or an answer another entrance left under the create's
            // id, is drawn from the ledger as it moves, said as a save's
            // refusal is; the `unknown`'s own sentence goes with it (`said`).
            if (answered !== 'landed') return;
            finishLanding(held.requestId);
          }}
        />
        {heldEntry.own && (
          <p className="fve:text-xs" data-slot="held-create-wait">
            {messages.label('label.held.create.wait')}
          </p>
        )}
      </div>
    ) : undefined;
  // The sentence of an `unknown` is said only while the ledger holds that
  // create: settled through another entrance, it is over (#8104). A definite
  // answer the ledger holds is said as it is now.
  const said = answer
    ? { ...saving, error: sentenceOf(answer) }
    : !isUnknown &&
        (saving.error?.code === `${SAVE_FAILED}.unknown` ||
          (heldEntry !== null &&
            saving.error?.code === 'view.write.unknown-pending'))
      ? { ...saving, error: null }
      : saving;
  return { saving: said, setSaving, holding, sent, blocked, heldLine };
}
