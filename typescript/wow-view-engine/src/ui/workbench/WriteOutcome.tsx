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

import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import type {
  ViewConfig,
  ViewInstance,
  ViewPreferences,
} from '../../model/index.js';
import type {
  ConflictChoice,
  WriteAction,
  WritePayload,
} from '../../runtime/index.js';
import type { SaveCommands } from '../../react/index.js';
import { ConflictConfirm } from './ConflictConfirm.js';
import { OutcomeActions, RefusalLine } from '../kit/OutcomeActions.js';
import { SaveAsDialog } from './SaveAsDialog.js';

/**
 * What a host is told about the writes of one open view.
 *
 * Declared here, once, because this is the component that calls them: a
 * write's outcome is where a save, a rename or a delete is finally reported
 * from, whether it landed the first time or was recovered afterwards. The
 * title bar passes the group through, and a component that reports only part
 * of it picks that part out of this type rather than restating it — a prop a
 * component never calls is a promise to the host that nothing keeps.
 * @experimental
 */
export interface ViewWriteCallbacks {
  /** Called with the instance a save produced, so a host can open it. */
  onSaved?(instance: ViewInstance): void;
  /**
   * Called only when a save-as actually created a view — not when a save
   * landed in place. The two read alike from `onSaved`, and they end
   * differently: an in-place save leaves the user on the button they
   * pressed, while a copy closes its dialog, opens another view and has
   * nowhere to put focus but `<body>`. This is how a host learns which one
   * happened, and `WorkbenchShell` answers it by sending focus to the new
   * view's title.
   */
  onCreated?(instance: ViewInstance): void;
  /**
   * Called with the instance a recovered rename produced. Renaming is
   * started from the view manager, and what became of it is reported here
   * too, so a host keeps one place to learn what landed.
   */
  onRenamed?(instance: ViewInstance): void;
  /** Called when a recovered delete landed: this view is gone. */
  onDeleted?(): void;
  /** Called when a recovered write (retry, overwrite, reload) landed. */
  onRecovered?(action: WriteAction): void;
}

export interface WriteOutcomeProps extends ViewWriteCallbacks {
  commands: SaveCommands;
  /** The view's title, so a copy out of a conflict can be offered from it. */
  title: string;
}

/**
 * The config a write was carrying, as the user last had it. A rename and a
 * delete carry none — there is nothing of theirs to put beside the server's.
 */
function localConfig(payload: WritePayload): ViewConfig | null {
  switch (payload.action) {
    case 'save':
      return payload.config;
    case 'create':
      return payload.input.config;
    default:
      return null;
  }
}

/** The server's config, when what it sent back was an instance at all. */
function remoteConfig(
  remote: ViewInstance | ViewPreferences,
): ViewConfig | null {
  return 'config' in remote ? remote.config : null;
}

/** The refusals of a header write or conflict overwrite shown under the band (#8104). */
const SETTLE_FIRST: ReadonlySet<string> = new Set([
  'view.write.unknown-pending',
  'view.write.conflict-pending',
  'view.write.rejected-pending',
  'config.requires.unsupported',
  'config.requires.invalid',
]);

/**
 * What became of the last write of the open view, and the way out of it.
 *
 * The line itself is `OutcomeActions`, which the manager's rows draw too;
 * what lives here is the part only an open view has — a conflict it can make
 * a copy out of, and the landing a recovered write has to be reported as.
 */
export function WriteOutcome({
  commands,
  title,
  onSaved,
  onCreated,
  onRenamed,
  onDeleted,
  onRecovered,
}: WriteOutcomeProps) {
  const [confirming, setConfirming] = useState<ConflictChoice | null>(null);
  const [copying, setCopying] = useState(false);
  // Whether a copy is being made out of the conflict on the band, noted when
  // the dialog opens. Nothing of the conflict is kept: the render that drew
  // it lets it go as the band moves off it (#8104). A ref rather than state:
  // nothing renders from it, and it is read as an effect is cleaned up.
  const copyingOut = useRef(false);
  // Whether the band is still mounted as an effect is cleaned up: a band
  // taken down lets nothing go. Declared before the effect it guards, whose
  // clean-up React runs after this one's on an unmount.
  const mounted = useRef(true);
  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);
  const { write, error, pending } = commands.state;
  const { abandon } = commands;
  // The request id of the conflict the band shows, or null: an id, never the
  // state. Noted in a layout effect, which React runs before the clean-up
  // below on the same commit, so that clean-up reads where the band went.
  const shown = useRef<string | null>(null);
  useLayoutEffect(() => {
    shown.current = write?.kind === 'conflict' ? write.requestId : null;
  }, [write]);
  // A header write refused because of the outcome on the band (#8104): said
  // under it, and gone with it — the commands drop it once the band settles.
  const first =
    write && error && SETTLE_FIRST.has(error.code) ? (
      <RefusalLine issue={error} />
    ) : null;

  // Settled as soon as the runtime stops reporting it. A copy that landed is
  // `onSaved`'s: it lets the conflict go, which is what empties the outcome
  // slot (the engine clears a slot only while it reports the write settled).
  // This covers a copy that came back with an outcome of its own — rejected,
  // unknown or in conflict — which the slot now holds. Either way the
  // original is no longer addressable from the screen, and leaving it would
  // strand a write in `engine.pendingWrites()` for the rest of the session.
  // A copy the engine refused before dispatching changes nothing here — the
  // runtime still reports the original, and it stays the user's to answer.
  // The state let go is the one this render drew, through the commands' own
  // engine, which lets it go only while its ledger still holds that very
  // state: one settled through another entrance meanwhile is over already,
  // and one answered again under its request id is drawn as it is (#8104).
  // A conflict answered again under its own request id is still the one the
  // copy is made out of: the band draws it, and the copy's outcome lets it go.
  useEffect(() => {
    const drawn = write;
    return () => {
      if (!copyingOut.current || !mounted.current) return;
      if (shown.current === drawn?.requestId) return;
      copyingOut.current = false;
      // The dialog goes with the conflict it was opened on: the next
      // conflict is a new question, and opens no dialog by itself.
      setCopying(false);
      if (drawn?.kind === 'conflict') abandon(drawn);
    };
  }, [abandon, write]);

  /**
   * A recovered write lands like the original one would have: a recovered
   * create or save opens what it made, a rename keeps the instance current,
   * a delete lets the view go. Every landing also reports through
   * onRecovered, which is where a host that wires nothing else stays fresh.
   * A reload is not a landing: the server's state was adopted, so nothing is
   * opened or let go of — the list may still have moved.
   */
  const notify = (
    action: WriteAction | undefined,
    instance: ViewInstance | null,
    reloaded = false,
  ) => {
    if (!action) return;
    if (reloaded) {
      onRecovered?.(action);
      return;
    }
    switch (action) {
      case 'delete':
        onDeleted?.();
        onRecovered?.(action);
        return;
      case 'rename':
        if (instance) onRenamed?.(instance);
        onRecovered?.(action);
        return;
      // Neither saves the draft nor opens anything: the baseline moved.
      case 'changeAudience':
        onRecovered?.(action);
        return;
      default:
        if (instance) onSaved?.(instance);
        onRecovered?.(action);
    }
  };

  if (write?.kind === 'conflict') {
    const resolve = (choice: ConflictChoice) => {
      const action = write.payload.action;
      setConfirming(null);
      void commands
        .resolveConflict(choice)
        .then(
          result =>
            result.landed &&
            notify(action, result.instance, choice === 'reload'),
        );
    };
    return (
      <>
        <OutcomeActions
          state={write}
          pending={pending}
          // Each way out is offered only where it can be taken: a copy needs
          // somewhere to create it, an overwrite needs the right to write.
          actions={{
            reload: () => setConfirming('reload'),
            copy: commands.can.saveAs
              ? () => {
                  copyingOut.current = true;
                  setCopying(true);
                }
              : undefined,
            overwrite: commands.can.save
              ? () => setConfirming('overwrite')
              : undefined,
          }}
        />
        {first}

        <ConflictConfirm
          choice={confirming}
          local={localConfig(write.payload)}
          remote={remoteConfig(write.remote)}
          onOpenChange={open => setConfirming(open ? confirming : null)}
          onConfirm={resolve}
        />

        <SaveAsDialog
          open={copying}
          onOpenChange={open => {
            setCopying(open);
            // Closed without an answer: the conflict is still on screen and
            // still the user's to settle, so nothing is given up.
            if (!open) copyingOut.current = false;
          }}
          commands={commands}
          title={title}
          local={commands.can.local === true}
          // The copy is how this conflict ends, so the write it came out of
          // is settled here rather than left pending: the host is about to
          // open the copy, which releases this runtime, and a pending write
          // whose runtime is disposed can never be retried, overwritten or
          // abandoned by anyone again. Done here rather than left to the
          // effect above, which the unmount this callback causes would race.
          onSaved={saved => {
            copyingOut.current = false;
            commands.abandon(write);
            onSaved?.(saved);
            onCreated?.(saved);
          }}
        />
      </>
    );
  }

  if (write?.kind === 'unknown')
    return (
      <>
        <OutcomeActions
          state={write}
          pending={pending}
          actions={{
            retry: () => {
              const action = write.payload.action;
              void commands
                .retry()
                .then(
                  result => result.landed && notify(action, result.instance),
                );
            },
            leave: () => commands.abandon(),
          }}
        />
        {first}
      </>
    );

  if (write?.kind === 'rejected')
    // The store never took it, so there is nothing to retry or overwrite —
    // only the reason, and a way to take it down. Dismissing matters: the
    // refusal stays in the engine's pending writes until it is settled,
    // and the line would sit over the view for the rest of the session
    // while the user fixes what it complained about.
    return (
      <>
        <OutcomeActions
          state={write}
          pending={pending}
          actions={{ dismiss: () => commands.abandon(write) }}
        />
        {first}
      </>
    );

  // A command the engine refused before dispatching holds nothing to settle,
  // so it is the one line with no way out and needs none.
  return error ? <RefusalLine issue={error} /> : null;
}
