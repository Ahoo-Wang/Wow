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

import {
  createContext,
  useCallback,
  useContext,
  useId,
  useLayoutEffect,
  useRef,
  useState,
} from 'react';
import type * as React from 'react';
import { Feedback } from '@dnd-kit/dom';
import { useSortable } from '@dnd-kit/react/sortable';
import { GripVerticalIcon } from 'lucide-react';
import type { ArrangeStep } from '../../dashboard/index.js';
import { DragHandle, type HandleMove } from '../kit/DragHandle.js';
import { withoutOptimisticSorting } from '../kit/dragPlugins.js';
import { IconButton, IconTooltip } from '../kit/IconButton.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { shortcut } from './history.js';
import { gateTouchStart, type TouchGate } from './touchGate.js';

/*
 * Placing a panel without a pointer.
 *
 * `react-grid-layout` 2.2 has no keyboard sensor — the drag is
 * `react-draggable`'s, which listens for mouse and touch and nothing else,
 * and the resize handle is `react-resizable`'s, the same. So the keyboard
 * equivalent is not a setting to turn on; it is a set of commands of our
 * own, over the one thing a gesture produces: a new `PanelLayout`.
 *
 * What a command lands on is the kernel's (`arrangePanel`, and `placePanel`
 * for the panels it then covers), the same rules a pointer's drop goes
 * through, so the keyboard and the pointer cannot place differently.
 *
 * One handle on the panel's header does both (V-02): a pointer drags it,
 * and Enter or Space on it starts arranging — the arrows move the panel,
 * Shift and the arrows resize it, Enter or Space ends, Escape puts it back.
 * It used to be two handles side by side, 「移动」 (the grip, arrows moving)
 * and 「摆放」 (a menu of the eight commands), which read as one thing twice.
 * The south-east corner still resizes by pointer, and by its arrows.
 */

/** What each arrow key means while arranging, and on the resize corner. */
const MOVE_KEYS: Readonly<Record<string, ArrangeStep>> = {
  ArrowLeft: 'left',
  ArrowRight: 'right',
  ArrowUp: 'up',
  ArrowDown: 'down',
};

const SIZE_KEYS: Readonly<Record<string, ArrangeStep>> = {
  ArrowLeft: 'narrower',
  ArrowRight: 'wider',
  ArrowUp: 'shorter',
  ArrowDown: 'taller',
};

/** The keys the corner answers, said on the element rather than in its name. */
const ARROW_KEYS = 'ArrowUp ArrowDown ArrowLeft ArrowRight';

/** The keys the handle answers: Enter or Space starts and ends arranging. */
const HANDLE_KEYS = `Enter Space ${ARROW_KEYS} Shift+ArrowUp Shift+ArrowDown Shift+ArrowLeft Shift+ArrowRight Escape`;

export interface PanelHandleProps {
  /** What the panel is called, so the handle says which one it is. */
  title: string;
  /** One step; answers whether the panel moved at all. */
  onStep(step: ArrangeStep): boolean;
  /** Escape: take back the steps this arranging took, however many. */
  onCancel(steps: number): void;
}

/**
 * The panel's one handle: a pointer drags it, and a keyboard arranges with
 * it (V-02).
 *
 * `data-slot="panel-grip"` is what the grid's `dragConfig.handle` selects,
 * so the drag is the library's. Enter or Space — a click with no pointer
 * behind it, `detail === 0`, which is also what a screen reader's "press"
 * is — starts arranging: the handle is pressed (`aria-pressed`), the
 * board's voice says which keys do what, and each step says where the
 * panel landed (`label.panel.placed`). Enter or Space again, or leaving
 * the handle, keeps where it is; Escape takes every step back, one board
 * step each (`edit.undo`), so it lands where it started. A pointer's click
 * without a drag does nothing: it is the start of a drag that did not
 * happen, not a request to arrange.
 *
 * The arrows do nothing until arranging starts, so a reader walking the
 * header with the arrows never moves a panel by accident.
 */
export function PanelHandle({ title, onStep, onCancel }: PanelHandleProps) {
  const messages = useViewMessages();
  const say = useContext(PanelItemContext)?.say;
  const hint = useId();
  const button = useRef<HTMLButtonElement>(null);
  const [arranging, setArranging] = useState(false);
  // Read by the blur's check a frame later, which a render may not have
  // reached: the steps and the mode as they are, not as they were drawn.
  const live = useRef({ arranging: false, steps: 0 });
  const end = (keep: boolean) => {
    if (!live.current.arranging) return;
    const { steps } = live.current;
    live.current = { arranging: false, steps: 0 };
    setArranging(false);
    if (!keep && steps > 0) onCancel(steps);
    say?.(
      messages.label(
        keep ? 'label.panel.arranged' : 'label.panel.arrange-cancelled',
        { title },
      ),
    );
  };
  // A step can move the panel's element among its siblings, and a moved
  // element can drop the keyboard: it is put back while arranging.
  useLayoutEffect(() => {
    if (!arranging || document.activeElement === button.current) return;
    const active = document.activeElement;
    if (active === null || active === document.body) button.current?.focus();
  });
  return (
    <>
      <IconButton
        ref={button}
        type="button"
        data-slot="panel-grip"
        label={messages.label('label.panel.handle', { title })}
        aria-pressed={arranging}
        aria-describedby={hint}
        aria-keyshortcuts={HANDLE_KEYS}
        variant={arranging ? 'secondary' : 'ghost'}
        size="icon-sm"
        className="fve:shrink-0 fve:cursor-move"
        onClick={(event: React.MouseEvent) => {
          if (event.detail !== 0) return;
          if (live.current.arranging) {
            end(true);
            return;
          }
          live.current = { arranging: true, steps: 0 };
          setArranging(true);
          say?.(messages.label('label.panel.arranging', { title }));
        }}
        onKeyDown={(event: React.KeyboardEvent) => {
          if (!live.current.arranging) return;
          if (event.key === 'Escape') {
            // Before a fill or a dialog behind it reads the same key.
            event.preventDefault();
            event.stopPropagation();
            end(false);
            return;
          }
          if (shortcut(event)) {
            // The board's undo and redo would change the history under the
            // steps this arranging counted, and Escape would then take back
            // an edit that was never part of it (#9941): while arranging,
            // the history keys are the handle's and do nothing.
            event.preventDefault();
            return;
          }
          const step = (event.shiftKey ? SIZE_KEYS : MOVE_KEYS)[event.key];
          if (!step) return;
          // The arrows are the handle's while arranging, whether or not the
          // grid has room — otherwise a press against an edge scrolls.
          event.preventDefault();
          if (onStep(step)) live.current.steps += 1;
          else say?.(messages.label('label.panel.arrange-stuck', { title }));
        }}
        onBlur={() => {
          // A frame later: a step that moved the element took the keyboard
          // with it for a moment, and the effect above has put it back.
          requestAnimationFrame(() => {
            if (document.activeElement !== button.current) end(true);
          });
        }}
      >
        <GripVerticalIcon />
      </IconButton>
      <span id={hint} hidden>
        {messages.label('label.panel.handle-hint')}
      </span>
    </>
  );
}

/**
 * Which panel a grid item holds, for the corner the library appends to it,
 * and the board's voice, for the handle arranging it.
 */
interface PanelItemIdentity {
  id: string;
  /** What the panel is called on screen — never its id. */
  name: string;
  say?(message: string): void;
}

const PanelItemContext = createContext<PanelItemIdentity | null>(null);

/** The board's voice, as the grid item a panel sits in hands it down. */
export function usePanelVoice(): ((message: string) => void) | undefined {
  return useContext(PanelItemContext)?.say;
}

export interface PanelGridItemProps extends React.ComponentProps<'div'> {
  panelId: string;
  /** What the panel is called on screen, which its corner is named after. */
  name: string;
  /** The board's voice, which the panel's handle says its steps in. */
  say?(message: string): void;
  /**
   * Whether the panel may be moved, and so whether the drag's `touchstart`
   * listener is on the item at all (`gateTouchStart`): not on a board that
   * is only read.
   */
  touch: boolean;
}

/**
 * One grid item, and the panel it holds said to what the grid appends to it.
 *
 * The library builds one resize-handle factory for the whole grid and hands
 * it only the axis — but what that factory returns is appended to *this*
 * element's children (`react-resizable` clones the item with its handles
 * after whatever it already held). So the corner renders inside this
 * component, and a context provided here reaches it: that is how one corner
 * knows it is 「北区订单」's and not the next panel's. Whatever the grid puts
 * on the item — its class, its position, its ref, the mouse handlers —
 * passes through to the `div` untouched; the drag's `touchstart` listener
 * waits until the board is built (`touch`).
 */
export function PanelGridItem({
  panelId,
  name,
  say,
  touch,
  children,
  ref,
  ...item
}: PanelGridItemProps) {
  const gate = useRef<TouchGate | null>(null);
  const open = useRef(touch);
  // Gated as the element is attached, before the library's `DraggableCore`
  // mounts over it and adds its listener; the library's ref after.
  const attach = useCallback(
    (node: HTMLDivElement | null) => {
      if (node) {
        gate.current = gateTouchStart(node);
        gate.current.set(open.current);
      }
      assignRef(ref, node);
      return () => {
        gate.current?.release();
        gate.current = null;
        assignRef(ref, null);
      };
    },
    [ref],
  );
  useLayoutEffect(() => {
    open.current = touch;
    gate.current?.set(touch);
  }, [touch]);
  return (
    <div data-panel-id={panelId} ref={attach} {...item}>
      <PanelItemContext.Provider value={{ id: panelId, name, say }}>
        {children}
      </PanelItemContext.Provider>
    </div>
  );
}

function assignRef<T>(ref: React.Ref<T> | undefined, value: T | null): void {
  if (typeof ref === 'function') ref(value);
  else if (ref) ref.current = value;
}

export interface PanelResizeHandleProps extends Pick<
  React.DOMAttributes<HTMLElement>,
  'onMouseDown' | 'onMouseUp' | 'onTouchEnd'
> {
  /** Which corner or edge the library asked for; `se` unless told otherwise. */
  axis: string;
  ref: React.Ref<HTMLElement>;
  /** Told which panel and which step; the grid holds the geometry. */
  onStep(panelId: string, step: ArrangeStep): void;
}

/**
 * The corner the pointer drags to resize, named and focusable.
 *
 * Named after its panel (「调整『北区订单』的大小」): a board of six panels
 * used to offer six corners under one name, and a reader walking the page
 * could not tell which one they were on. The panel comes from
 * `PanelGridItem`, which the library appends this to. Outside one there is
 * no panel to name or to resize, so the corner says so generically and
 * answers no key rather than guessing at the first panel.
 */
export function PanelResizeHandle({
  axis,
  ref,
  onStep,
  onMouseDown,
  onMouseUp,
  onTouchEnd,
}: PanelResizeHandleProps) {
  const messages = useViewMessages();
  const panel = useContext(PanelItemContext);
  return (
    <IconTooltip
      label={
        panel
          ? messages.label('label.panel.resize', { title: panel.name })
          : messages.label('label.panel.resize-any')
      }
      render={
        <button
          // A plain element rather than the vendored `Button`: the class is
          // the library's own hook for placing and drawing the corner, and
          // `Button` would bring a background, a height and a radius that
          // all have to be unset again. The theme owns the colour, and the
          // focus ring — a 20px square upstream only paints while a pointer
          // is over the panel — is one rule in `styles.css`.
          type="button"
          data-slot="panel-resize"
          aria-keyshortcuts={ARROW_KEYS}
          className={`react-resizable-handle react-resizable-handle-${axis}`}
          ref={ref as React.Ref<HTMLButtonElement>}
          // The library's `DraggableCore` drives the pointer drag through
          // these; dropping them left the corner answering keys only.
          onMouseDown={onMouseDown}
          onMouseUp={onMouseUp}
          onTouchEnd={onTouchEnd}
          onKeyDown={(event: React.KeyboardEvent<HTMLElement>) => {
            const step = SIZE_KEYS[event.key];
            if (!step || !panel) return;
            event.preventDefault();
            onStep(panel.id, step);
          }}
        />
      }
    />
  );
}

export interface PanelOrderProps {
  /** Which panel it carries: the id the library holds it by. */
  panelId: string;
  /** What the panel is called, so the handle says which one it moves. */
  title: string;
  /** Where the panel stands in the column, from 0, and how many there are. */
  index: number;
  total: number;
  /** Moves the panel, from the arrow keys on the handle or from its menu. */
  onMove(move: HandleMove): void;
}

/**
 * The handle a panel is carried along the one-column reading by,
 * where the grip and the corner are not: the handle every ordered list here
 * is (`DragHandle`, 「可排序的列表一律拖拽排序」) — dragged by a pointer onto
 * another panel's place, moved a place by ↑／↓, picked up by Space, or
 * clicked for the menu of the four places it can go. The runtime writes the
 * place back onto the grid as the layout that reads that way
 * (`reorderPanel`). It is what the grid's `DragDropProvider` sorts, the card
 * being what the library carries; the handle is on the header, where the
 * wide grid's grip is.
 */
export function PanelOrder({
  panelId,
  title,
  index,
  total,
  onMove,
}: PanelOrderProps) {
  const messages = useViewMessages();
  const { ref, handleRef, isDragging } = useSortable({
    id: panelId,
    index,
    // No flight home after the drop: the grid places the panel itself, by
    // a transform of its own, and the library's animation towards the old
    // place never settled there — the card was left unpressable.
    plugins: defaults => [
      ...withoutOptimisticSorting(defaults),
      Feedback.configure({ dropAnimation: null }),
    ],
  });
  // The card the handle is on is what the library lifts: the grid item
  // around it is placed by the grid's own transform, which a drag must not
  // fight over.
  const hold = useCallback(
    (element: HTMLElement | null) => {
      handleRef(element);
      ref(
        element?.closest<HTMLElement>('[data-slot="dashboard-panel"]') ?? null,
      );
    },
    [handleRef, ref],
  );
  return (
    <DragHandle
      ref={hold}
      label={messages.label('label.panel.reorder', { title })}
      index={index}
      total={total}
      dragging={isDragging}
      // `icon-sm`, as the header's other buttons are.
      size="icon-sm"
      onMove={onMove}
    />
  );
}
