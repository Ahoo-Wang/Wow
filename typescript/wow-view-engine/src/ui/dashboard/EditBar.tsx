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

import { useId, useRef, useState, type ReactNode, type RefObject } from 'react';
import { CheckIcon, PencilRulerIcon, Redo2Icon, Undo2Icon } from 'lucide-react';
import type { ViewInstance } from '../../model/index.js';
import type { SaveCommands } from '../../react/index.js';
import { unsettled } from '../../react/writes.js';
import { Button } from '../components/button.js';
import { ButtonGroup } from '../components/button-group.js';
import { IconButton } from '../kit/IconButton.js';
import { Spinner } from '../components/spinner.js';
import { TEXT_UI } from '../kit/layout.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { SaveAsDialog } from '../workbench/SaveAsDialog.js';
import { SharedSaveConfirm } from '../workbench/SaveActions.js';
import { ModeBar } from '../kit/frames.js';
import { RevertDialog } from '../workbench/ViewHeader.js';
import { AddMenu, type AddCommands } from './AddMenu.js';
import { REDO_KEYS, UNDO_KEYS, type BoardHistory } from './history.js';
import { cn } from 'cn';

interface EditBarProps extends AddCommands {
  commands: SaveCommands;
  /** The board's title, which the shared-save question names. */
  title: string;
  /** The one-column reading: building there is renaming, removing and reordering (D22 J). */
  narrow: boolean;
  /** Leaves the building state; the board is then read as saved. */
  onLeave(): void;
  /** Told of the instance a 保存 wrote, as a save from the title bar tells. */
  onSaved?(instance: ViewInstance): void;
  /** Whether the board on screen is not what is stored, read as a save lands. */
  edited(): boolean;
  /** The bar's own name, where the keyboard lands when nothing else on the bar can take it. */
  landingRef: RefObject<HTMLParagraphElement | null>;
  /** 「＋ 添加」, where the keyboard returns after an add from a dialog. */
  addRef: RefObject<HTMLButtonElement | null>;
  /** 「添加筛选」 beside 「＋ 添加」 (D22 G); a placement it is not, so narrow too. */
  addFilter?: ReactNode;
  /** 固定宽度／全宽 (D31) after them; one column has no width to see, so not narrow. */
  width?: ReactNode;
  /** 撤销 and 重做 (`useBoardHistory`), narrow too: every edit there is one. */
  history: BoardHistory;
  undoRef: RefObject<HTMLButtonElement | null>;
  redoRef: RefObject<HTMLButtonElement | null>;
}

/**
 * The bar a board is built under: 「正在编辑」 and what that means,
 * 撤销／重做 (one step of building each), 「＋ 添加 ▾」, and the two ways out — 取消 puts back the saved board, 保存
 * saves it the way the title bar's Save does and leaves.
 *
 * 保存 is that save, not a second one: a shared board asks first, as Save
 * does (the question names the board, #1836); a board never saved asks for
 * its name and audience; and a write that did not land keeps the bar up,
 * with what became of it said under the title as ever (`WriteOutcome`).
 * Nothing to save is nothing to ask — 保存 just leaves.
 *
 * 取消 asks before it throws edits away, in the words ↺ uses for the same
 * loss; a board never saved has nothing to go back to, so it has no 取消 —
 * 保存 or leaving the view are the ways out.
 *
 * It stays in view while the board is built (R3b), as Metabase's does: an
 * added panel is scrolled to, and the ways out must not scroll away with the
 * top of the board. So it sticks to the top of whatever scrolls the board —
 * the page, or a host's scrolling box — over the panels sliding beneath it,
 * which is why its fill is the muted wash made opaque (`bg-row-hover`, the
 * same shade the band has at rest) rather than the wash itself, and why it
 * carries a rem of the board's ground (the canvas) above it: the workbench
 * scrolls a padded box, and a sticky edge stops at the padding, not at the
 * box's edge.
 */
export function EditBar({
  commands,
  title,
  narrow,
  onLeave,
  onSaved,
  edited,
  landingRef,
  addRef,
  add,
  canCreate,
  addFilter,
  width,
  history,
  undoRef,
  redoRef,
}: EditBarProps) {
  const messages = useViewMessages();
  const labelId = useId();
  const { state } = commands;
  const [confirming, setConfirming] = useState(false);
  const [naming, setNaming] = useState(false);
  const [reverting, setReverting] = useState(false);
  const busy = state.pending || unsettled(state.write);
  // The bar goes with the answer, and the keyboard goes back to 「编辑」,
  // which the workbench puts it on as the bar leaves (`onLeave`).
  const leftTo = useRef<HTMLHeadingElement | null>(null);

  const save = () =>
    void commands.save().then(made => {
      if (!made) return;
      onSaved?.(made);
      // An edit made while the write was out is not in it: building goes on
      // (#9942), and the bar offers 保存 again.
      if (!edited()) onLeave();
    });
  const done = () => {
    if (state.isNew) setNaming(true);
    else if (!state.dirty) onLeave();
    else if (state.audience === 'shared') setConfirming(true);
    else save();
  };
  const cancel = () => {
    if (state.dirty) setReverting(true);
    else onLeave();
  };

  return (
    <ModeBar
      data-slot="dashboard-edit-bar"
      data-sticky
      role="region"
      aria-labelledby={labelId}
      className={cn(
        'fve:bg-row-hover fve:sticky fve:top-0 fve:z-10 fve:mt-1 fve:flex fve:flex-wrap fve:items-center fve:gap-2',
        // The rem above it is the board's ground too: stuck under a
        // scroller's padding, the panels sliding up would show through
        // there; at rest it is the gap over the bar, which is that ground
        // already. The ground is the canvas a board stands on
        // (`.fve-root[data-kind='dashboard']`), not `background`: a theme
        // that greys the canvas would otherwise draw a white strip here.
        'fve:before:bg-canvas fve:before:absolute fve:before:-inset-x-px fve:before:bottom-full fve:before:h-4',
      )}
    >
      <p
        ref={landingRef}
        id={labelId}
        // Focus is sent here when 撤销 and 重做 cannot take it, never by Tab.
        tabIndex={-1}
        className="fve:flex fve:items-center fve:gap-1.5 fve:text-sm fve:font-medium"
      >
        <PencilRulerIcon aria-hidden className="fve:size-4" />
        {messages.label('label.dashboard.editing')}
      </p>
      <p
        className={cn(
          'fve:text-muted-foreground fve:min-w-0 fve:grow',
          TEXT_UI,
        )}
      >
        {messages.label('label.dashboard.editing-hint')}
      </p>
      <div className="fve:ml-auto fve:flex fve:flex-wrap fve:items-center fve:gap-2">
        {/* One step at a time, each named after what it takes back; the
            same keys as anywhere else while the focus is on the board. */}
        <ButtonGroup data-slot="dashboard-history">
          <IconButton
            ref={undoRef}
            data-slot="dashboard-undo"
            label={history.undoLabel}
            aria-keyshortcuts={UNDO_KEYS}
            variant="outline"
            size="icon-sm"
            disabled={busy || !history.canUndo}
            onClick={history.undo}
          >
            <Undo2Icon />
          </IconButton>
          <IconButton
            ref={redoRef}
            data-slot="dashboard-redo"
            label={history.redoLabel}
            aria-keyshortcuts={REDO_KEYS}
            variant="outline"
            size="icon-sm"
            disabled={busy || !history.canRedo}
            onClick={history.redo}
          >
            <Redo2Icon />
          </IconButton>
        </ButtonGroup>
        {!narrow && (
          <AddMenu add={add} canCreate={canCreate} triggerRef={addRef} />
        )}
        {addFilter}
        {!narrow && width}
        {!state.isNew && (
          <Button
            data-slot="dashboard-cancel"
            variant="ghost"
            size="sm"
            disabled={busy}
            onClick={cancel}
          >
            {messages.label('label.dialog.cancel')}
          </Button>
        )}
        <Button
          data-slot="dashboard-save"
          // The board's one primary while it is built, last on the bar as
          // 「编辑」 is last on the header while it is read (D32).
          data-emphasis="primary"
          size="sm"
          // A board whose draft cannot be saved says why in the status line
          // above; 保存 waits for it, and 取消 is still there.
          disabled={busy || (state.dirty && state.hasErrors && !state.isNew)}
          onClick={done}
        >
          {state.pending ? (
            <Spinner
              data-icon="inline-start"
              aria-label={messages.label('label.status.loading')}
            />
          ) : (
            <CheckIcon data-icon="inline-start" />
          )}
          {messages.label('label.dashboard.save')}
        </Button>
      </div>

      <SharedSaveConfirm
        open={confirming}
        title={title}
        onOpenChange={setConfirming}
        onConfirm={save}
      />
      <SaveAsDialog
        open={naming}
        onOpenChange={setNaming}
        commands={commands}
        title={title}
        intent="first"
        onSaved={made => {
          onSaved?.(made);
          // A first save hands the screen to the new board: nothing of
          // this one is left to keep building.
          onLeave();
        }}
      />
      <RevertDialog
        open={reverting}
        onOpenChange={setReverting}
        onConfirm={() => {
          commands.revert();
          onLeave();
        }}
        landing={leftTo}
      />
    </ModeBar>
  );
}
