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
import { useCallback, useEffect, useState, type ReactNode } from 'react';
import type { Issue, ViewInstance } from '../../model/index.js';
import { toIssue } from '../../runtime/failure/issues.js';
import {
  isViewWriteError,
  type ViewEngine,
  type WriteState,
} from '../../runtime/index.js';
import { OutcomeActions } from '../kit/OutcomeActions.js';
import type { MessageFormatters } from '../kit/MessagesProvider.js';

/** Where a dialog's save stands, which the dialog says. */
export interface Saving {
  pending: boolean;
  error: Issue | null;
}

/** The create a panel dialog sends. */
interface SaveView {
  (): Promise<ViewInstance>;
}

/** One panel's save, as a dialog sends it. */
interface PanelSave {
  /** The panel the view is saved from: the slot an unknown is held in. */
  panelId: string;
  save(): Promise<ViewInstance>;
  /** Told once it landed, by the first attempt or by the retry. */
  saved(): void;
}

/**
 * The saves a board's panel dialogs send (另存为视图, 复制为共享视图并替换…,
 * 复制为系统视图并替换…), and the outcome each one leaves (#8104).
 *
 * The create goes out through no runtime (`panelViews.ts`), so the error
 * it rejects with is the only address its outcome has. An `unknown` is
 * held per panel, and that panel's dialog shows it with 重试 and 放弃 when
 * it opens again too. Its submit waits for it, because another title would
 * be a second create that the first may already have made. A refusal is
 * said in the dialog, and is let go of in the engine after the commit that
 * says it.
 */
export function usePanelSaves(engine: ViewEngine, messages: MessageFormatters) {
  const [saving, setSaving] = useState<Saving>(IDLE);
  const [held, setHeld] = useState<
    ReadonlyMap<string, { state: WriteState; saved(): void }>
  >(new Map());
  // A refusal said in the dialog, to be let go of once it has been: after
  // the commit that rendered it, once (Strict Mode runs this twice).
  const [said, setSaid] = useState<WriteState | null>(null);
  useEffect(() => {
    if (said && engine.pendingWrites().get(said.requestId) === said)
      engine.abandonWrite({ id: said.requestId });
  }, [engine, said]);

  const keep = useCallback(
    (panelId: string, next: { state: WriteState; saved(): void } | null) =>
      setHeld(current => {
        const copy = new Map(current);
        if (next) copy.set(panelId, next);
        else copy.delete(panelId);
        return copy;
      }),
    [],
  );

  const send = useCallback(
    async (
      panelId: string,
      save: SaveView,
      saved: () => void,
    ): Promise<ViewInstance | null> => {
      setSaving({ pending: true, error: null });
      try {
        const result = await save();
        keep(panelId, null);
        setSaving(IDLE);
        saved();
        return result;
      } catch (error) {
        if (isViewWriteError(error)) {
          if (error.state.kind === 'unknown')
            keep(panelId, { state: error.state, saved });
          else {
            keep(panelId, null);
            setSaid(error.state);
          }
        }
        setSaving({
          pending: false,
          error: toIssue(error, 'view.save.failed'),
        });
        return null;
      }
    },
    [keep],
  );

  /** A dialog's save, held to its panel's outcome. */
  const saveWith = useCallback(
    ({ panelId, save, saved }: PanelSave): Promise<ViewInstance | null> =>
      send(panelId, save, saved),
    [send],
  );

  /** Opening a panel's dialog: a fresh question, its held unknown kept. */
  const begin = useCallback(() => setSaving(IDLE), []);

  /**
   * The held unknown of `panelId`, as the line its dialog draws in place
   * of the refusal, with 重试 and 放弃; `null` with none. `close` is the
   * dialog's, for a retry that landed.
   */
  const heldLine = (panelId: string | null, close: () => void): ReactNode => {
    const entry = panelId ? held.get(panelId) : undefined;
    if (!panelId || !entry) return null;
    const { state } = entry;
    const handle = { id: state.requestId };
    return (
      <OutcomeActions
        state={state}
        pending={saving.pending}
        what={
          state.payload.action === 'create'
            ? messages.label('label.write.action.saveAsTitled', {
                title: state.payload.input.title,
              })
            : undefined
        }
        actions={{
          retry: () => {
            void send(
              panelId,
              // A create replays to the instance it made.
              () => engine.retryWrite(handle) as Promise<ViewInstance>,
              entry.saved,
            ).then(landed => landed !== null && close());
          },
          leave: () => {
            try {
              engine.abandonWrite(handle);
            } catch {
              // Already settled, which is what this wanted.
            }
            keep(panelId, null);
            setSaving(IDLE);
          },
        }}
      />
    );
  };

  return { saving, begin, saveWith, heldLine };
}

const IDLE: Saving = { pending: false, error: null };
