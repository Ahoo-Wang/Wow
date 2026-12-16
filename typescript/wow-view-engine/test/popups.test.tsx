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
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { createRef, type ReactElement } from 'react';
import type * as React from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { MemoryViewStore, ViewEngine } from '../src/index.js';
import { useFilterEditor } from '../src/react/index.js';
import {
  AlertDialog,
  AlertDialogTitle,
  AlertDialogContent as VendoredAlertDialogContent,
} from '../src/ui/components/alert-dialog.js';
import {
  Combobox as VendoredCombobox,
  ComboboxContent as VendoredComboboxContent,
} from '../src/ui/components/combobox.js';
import {
  Dialog,
  DialogTitle,
  DialogContent as VendoredDialogContent,
} from '../src/ui/components/dialog.js';
import {
  DropdownMenu,
  DropdownMenuItem,
  DropdownMenuContent as VendoredDropdownMenuContent,
} from '../src/ui/components/dropdown-menu.js';
import {
  Popover,
  PopoverContent as VendoredPopoverContent,
} from '../src/ui/components/popover.js';
import {
  Select,
  SelectItem,
  SelectContent as VendoredSelectContent,
} from '../src/ui/components/select.js';
import {
  Tooltip,
  TooltipContent as VendoredTooltipContent,
} from '../src/ui/components/tooltip.js';
import {
  EditorBandToggle,
  EditorFold,
} from '../src/ui/workbench/EditorBand.js';
import {
  AlertDialogContent,
  ComboboxContent,
  DialogContent,
  DropdownMenuContent,
  PopoverContent,
  SelectContent,
  SheetContent,
  TooltipContent,
} from '../src/ui/kit/popups.js';
import { FilterPanel, ViewSurface } from '../src/ui/index.js';
import {
  ordersDefinition,
  recordConfig,
  testSource,
  resourcesOf,
} from './fixtures.js';

afterEach(cleanup);

/**
 * The field picker's popup, once it is up. It is named by its title rather
 * than found by role, because the picker is a popover and the page may hold
 * more than one portalled thing at a time.
 */
async function findFieldPicker(): Promise<Element | null> {
  const title = await screen.findByText('Choose fields');
  return title.closest('[data-slot="popover-content"]');
}

/**
 * The computed style with some properties answered differently. Its methods
 * run on the real declaration: jsdom checks `this` and rejects the proxy.
 */
function overriding(
  style: CSSStyleDeclaration,
  values: Partial<Record<keyof CSSStyleDeclaration, string>>,
): CSSStyleDeclaration {
  return new Proxy(style, {
    get: (target, key) => {
      if (Object.prototype.hasOwnProperty.call(values, key))
        return values[key as keyof typeof values];
      const value: unknown = Reflect.get(target, key, target);
      return typeof value === 'function' ? value.bind(target) : value;
    },
  });
}

describe('popups carry the theme out of the root', () => {
  it('puts the root class and the surface theme on a popup', async () => {
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: new MemoryViewStore(),
    });
    const runtime = engine.create('orders', {
      title: 'T',
      audience: 'personal',
      config: recordConfig(),
    });
    function Probe() {
      return <FilterPanel filter={useFilterEditor(runtime)} />;
    }
    render(
      <ViewSurface colorMode="dark">
        <Probe />
      </ViewSurface>,
    );

    fireEvent.click(screen.getByRole('button', { name: 'Add' }));
    const content = await findFieldPicker();

    expect(content?.classList.contains('fve-root')).toBe(true);
    expect(content?.getAttribute('data-theme')).toBe('dark');
    // Outside the surface, as a portal is; that is the whole point.
    expect(content?.closest('[data-slot="view-surface"]')).toBeNull();
  });

  /**
   * A menu is a different wrapper from a popover, and the editor's modes are
   * the one menu that stays on screen while the editor itself is folded
   * away — so nothing else of the editor is around to carry the theme in.
   */
  it('puts the root class and the surface theme on a menu', async () => {
    const user = userEvent.setup();
    render(
      <ViewSurface colorMode="dark">
        <EditorFold open={false} onOpenChange={() => undefined}>
          <EditorBandToggle
            label="Filter"
            modes={<DropdownMenuItem>Advanced</DropdownMenuItem>}
            pending={0}
          />
        </EditorFold>
      </ViewSurface>,
    );

    await user.click(screen.getByRole('button', { name: 'Editor options' }));
    const item = await screen.findByText('Advanced');
    const content = item.closest('[data-slot="dropdown-menu-content"]');

    expect(content?.classList.contains('fve-root')).toBe(true);
    expect(content?.getAttribute('data-theme')).toBe('dark');
    expect(content?.closest('[data-slot="view-surface"]')).toBeNull();
  });

  /**
   * jsdom applies no stylesheet, so `color-scheme` never resolves there. The
   * surface reads it off the root to learn the mode the cascade gave it, so
   * the stub answers for the root the way the real stylesheet would under an
   * ancestor `.dark`.
   */
  function stubDarkColorScheme() {
    const computedStyle = window.getComputedStyle.bind(window);
    vi.spyOn(window, 'getComputedStyle').mockImplementation(
      (element: Element, pseudo?: string | null) => {
        const style = computedStyle(element, pseudo);
        return element.matches('[data-slot="view-surface"]')
          ? overriding(style, { colorScheme: 'dark' })
          : style;
      },
    );
  }

  async function openAddPopup(theme?: 'light' | 'dark') {
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: new MemoryViewStore(),
    });
    const runtime = engine.create('orders', {
      title: 'T',
      audience: 'personal',
      config: recordConfig(),
    });
    function Probe() {
      return <FilterPanel filter={useFilterEditor(runtime)} />;
    }
    render(
      <div className="dark">
        <ViewSurface colorMode={theme}>
          <Probe />
        </ViewSurface>
      </div>,
    );

    fireEvent.click(screen.getByRole('button', { name: 'Add' }));
    return findFieldPicker();
  }

  it('carries the mode a following surface resolved from the cascade', async () => {
    stubDarkColorScheme();

    expect((await openAddPopup())?.getAttribute('data-theme')).toBe('dark');
  });

  it('lets a pinned theme win over what the cascade resolved', async () => {
    stubDarkColorScheme();

    expect((await openAddPopup('light'))?.getAttribute('data-theme')).toBe(
      'light',
    );
  });
});

/**
 * A dialog portals two elements, not one. The backdrop is the popup's
 * sibling, so it needs the root class in its own right: the built stylesheet
 * is scoped to `:where(.fve-root, .fve-root *)`, and a backdrop outside every
 * root keeps none of its utilities — the dialog would open over an undimmed
 * page.
 */
describe('a dialog themes its backdrop as well as its surface', () => {
  function openDialog(theme: 'light' | 'dark') {
    render(
      <ViewSurface colorMode={theme}>
        <Dialog defaultOpen>
          <DialogContent>
            <DialogTitle>Confirm</DialogTitle>
          </DialogContent>
        </Dialog>
      </ViewSurface>,
    );
  }

  it('puts the root class and the surface theme on the backdrop', async () => {
    openDialog('dark');

    const surface = await screen.findByRole('dialog');
    const backdrop = document.querySelector('[data-slot="dialog-overlay"]');

    expect(backdrop?.classList.contains('fve-root')).toBe(true);
    expect(backdrop?.getAttribute('data-theme')).toBe('dark');
    // The same mode as the surface it dims, and outside the view surface —
    // both are portalled, which is why neither inherits the root.
    expect(surface.getAttribute('data-theme')).toBe('dark');
    expect(surface.classList.contains('fve-root')).toBe(true);
    expect(backdrop?.closest('[data-slot="view-surface"]')).toBeNull();
  });

  it('keeps the vendored popup classes on the surface', async () => {
    openDialog('light');

    const surface = await screen.findByRole('dialog');

    expect(surface.classList.contains('fve:bg-popover')).toBe(true);
    expect(surface.getAttribute('data-slot')).toBe('dialog-content');
  });

  /**
   * A popup's `className` may be a function of its own state, and both
   * wrappers a dialog goes through have to keep it one: resolving it eagerly
   * would hand Base UI a string computed from no state, and dropping to the
   * string branch would lose the root class the portalled popup needs.
   */
  it('keeps a state-dependent class a function, with the root in front', async () => {
    render(
      <ViewSurface colorMode="light">
        <Dialog defaultOpen>
          <DialogContent
            className={state => (state.open ? 'is-open' : 'is-closed')}
          >
            <DialogTitle>Confirm</DialogTitle>
          </DialogContent>
        </Dialog>
      </ViewSurface>,
    );

    const surface = await screen.findByRole('dialog');
    const classes = surface.className;

    // The state reached the caller's function rather than being guessed at.
    expect(surface.classList.contains('is-open')).toBe(true);
    expect(surface.classList.contains('is-closed')).toBe(false);
    // And the root class still leads the caller's own, as it does for a
    // plain string, so the theme is not lost to the function form.
    expect(surface.classList.contains('fve-root')).toBe(true);
    expect(classes.indexOf('fve-root')).toBeLessThan(
      classes.indexOf('is-open'),
    );
    // The vendored popup classes survive both wrappers too.
    expect(surface.classList.contains('fve:bg-popover')).toBe(true);
  });

  it('still closes from the close button', async () => {
    openDialog('light');
    await screen.findByRole('dialog');

    fireEvent.click(screen.getByRole('button', { name: 'Close' }));

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(document.querySelector('[data-slot="dialog-overlay"]')).toBeNull();
  });
});

/**
 * The destructive dialog portals two elements as well, and its backdrop is a
 * separate one from the plain dialog's — so it needs the root class in its own
 * right, or the confirmation opens over an undimmed page.
 */
describe("a side panel's backdrop leaves with the panel (#3690)", () => {
  const duration = (element: Element | null) =>
    [...(element?.classList ?? [])].filter(name => /^duration-\d+$/.test(name));

  it("takes the panel's length and holds its fade until the panel is gone", async () => {
    render(
      <ViewSurface colorMode="light">
        <Dialog defaultOpen>
          <SheetContent>
            <DialogTitle>Record</DialogTitle>
          </SheetContent>
        </Dialog>
      </ViewSurface>,
    );
    await screen.findByRole('dialog');
    const backdrop = document.querySelector('[data-slot="dialog-overlay"]');
    const panel = document.querySelector('[data-slot="sheet-content"]');
    // Its fade ended 100ms before the panel's slide, and it snapped back.
    expect(duration(backdrop)).toEqual(duration(panel));
    expect(backdrop?.classList).toContain('fve:fill-mode-forwards');
  });
});

describe('an alert dialog themes its backdrop as well as its surface', () => {
  it('puts the root class, the theme and the layer on both', async () => {
    render(
      <ViewSurface colorMode="dark">
        <AlertDialog open>
          <AlertDialogContent>
            <AlertDialogTitle>Delete</AlertDialogTitle>
          </AlertDialogContent>
        </AlertDialog>
      </ViewSurface>,
    );

    const surface = await screen.findByRole('alertdialog');
    const backdrop = document.querySelector<HTMLElement>(
      '[data-slot="alert-dialog-overlay"]',
    );

    expect(backdrop?.classList.contains('fve-root')).toBe(true);
    expect(backdrop?.getAttribute('data-theme')).toBe('dark');
    expect(backdrop?.style.zIndex).toBe('var(--fve-popup-z-index, 50)');
    expect(surface.classList.contains('fve-root')).toBe(true);
    expect(surface.getAttribute('data-theme')).toBe('dark');
    expect(backdrop?.closest('[data-slot="view-surface"]')).toBeNull();
  });

  /**
   * And dims harder than the registry's 10% tint. Two of the three alert
   * dialogs this package opens are raised from *inside* another dialog — a
   * delete from a row of the view manager — where 10% over 10% comes to 19%
   * and the confirmation reads as a second white card in the list rather
   * than as the one question being asked. jsdom paints nothing, so this pins
   * the class; the browser story measures what it comes to.
   */
  it('dims what is behind it harder than a plain dialog', async () => {
    render(
      <ViewSurface colorMode="light">
        <AlertDialog open>
          <AlertDialogContent>
            <AlertDialogTitle>Delete</AlertDialogTitle>
          </AlertDialogContent>
        </AlertDialog>
      </ViewSurface>,
    );

    await screen.findByRole('alertdialog');
    const backdrop = document.querySelector<HTMLElement>(
      '[data-slot="alert-dialog-overlay"]',
    );

    // **Surviving class assertions**, and this file is their home: the
    // question it asks throughout is whether our copy of a popup's markup
    // still carries what the registry's does, which is a question about
    // class strings and about nothing else.
    expect(backdrop?.classList.contains('fve:bg-black/50')).toBe(true);
    expect(backdrop?.classList.contains('fve:bg-black/10')).toBe(false);
    // And its own card is ringed heavily enough to stand on another card,
    // which is the half of this a scrim cannot do: near black there is
    // nothing left to darken, so the dark theme separates the two layers by
    // this edge alone.
    expect(
      screen
        .getByRole('alertdialog')
        .classList.contains('fve:ring-foreground/40'),
    ).toBe(true);
  });

  /**
   * The whole reason these three confirmations moved off `Dialog`: a click on
   * the page behind a destructive question must not answer it.
   */
  it('stays open when the page behind it is clicked', async () => {
    const user = userEvent.setup();
    render(
      <ViewSurface colorMode="light">
        <AlertDialog open>
          <AlertDialogContent>
            <AlertDialogTitle>Delete</AlertDialogTitle>
          </AlertDialogContent>
        </AlertDialog>
      </ViewSurface>,
    );
    const surface = await screen.findByRole('alertdialog');

    await user.click(
      document.querySelector<HTMLElement>(
        '[data-slot="alert-dialog-overlay"]',
      )!,
    );

    expect(screen.getByRole('alertdialog')).toBe(surface);
  });
});

/**
 * Every popup kind, as this file composes it and as the registry ships it.
 *
 * `open` skips the trigger: what is under test is the markup a popup mounts,
 * not how it is opened, and a dialog, a menu and a tooltip are each opened by
 * something different.
 */
interface PopupKind {
  name: string;
  slot: string;
  /**
   * Classes the themed copy carries and the registry's own does not, each
   * one an answer to something this package hit — the reason is written at
   * the constant in `popups.tsx`. Named here so a deliberate difference
   * reads as one and everything else still reads as drift.
   */
  adds?: readonly string[];
  /**
   * Registry classes deliberately replaced by a different class in the themed
   * copy (mapped as `[ours, registry]`), checked in both directions so drift
   * on either side still fails.
   */
  replaces?: readonly (readonly [ours: string, registry: string])[];
  vendored: ReactElement;
  composed: ReactElement;
}

const KINDS: PopupKind[] = [
  {
    name: 'alert dialog',
    slot: 'alert-dialog-content',
    // A dialog never runs past the viewport: a taller one scrolls inside
    // (a view manager with 30-odd views ran off both edges); nor past its
    // width: a key with no break in it breaks anywhere (an ops entry's id
    // pushed the answer out of the dialog).
    adds: [
      'fve:max-h-[calc(100dvh-2rem)]',
      'fve:overflow-y-auto',
      'fve:[overflow-wrap:anywhere]',
    ],
    vendored: (
      <AlertDialog open>
        <VendoredAlertDialogContent>
          <AlertDialogTitle>Delete</AlertDialogTitle>
        </VendoredAlertDialogContent>
      </AlertDialog>
    ),
    composed: (
      <AlertDialog open>
        <AlertDialogContent>
          <AlertDialogTitle>Delete</AlertDialogTitle>
        </AlertDialogContent>
      </AlertDialog>
    ),
  },
  {
    name: 'combobox',
    slot: 'combobox-content',
    vendored: (
      <VendoredCombobox open>
        <VendoredComboboxContent>list</VendoredComboboxContent>
      </VendoredCombobox>
    ),
    composed: (
      <VendoredCombobox open>
        <ComboboxContent>list</ComboboxContent>
      </VendoredCombobox>
    ),
  },
  {
    name: 'dialog',
    slot: 'dialog-content',
    // A dialog never runs past the viewport: a taller one scrolls inside
    // (a view manager with 30-odd views ran off both edges); nor past its
    // width: a key with no break in it breaks anywhere (an ops entry's id
    // pushed the answer out of the dialog).
    adds: [
      'fve:max-h-[calc(100dvh-2rem)]',
      'fve:overflow-y-auto',
      'fve:[overflow-wrap:anywhere]',
    ],
    vendored: (
      <Dialog open>
        <VendoredDialogContent>
          <DialogTitle>Confirm</DialogTitle>
        </VendoredDialogContent>
      </Dialog>
    ),
    composed: (
      <Dialog open>
        <DialogContent>
          <DialogTitle>Confirm</DialogTitle>
        </DialogContent>
      </Dialog>
    ),
  },
  {
    name: 'dropdown menu',
    slot: 'dropdown-menu-content',
    // The scroll port is its words' containing block, and the menu sizes to
    // its items rather than clamping to an icon trigger's width (#9636).
    adds: ['fve:relative', 'fve:max-w-(--available-width)'],
    replaces: [['fve:w-auto', 'fve:w-(--anchor-width)']],
    vendored: (
      <DropdownMenu open>
        <VendoredDropdownMenuContent>
          <DropdownMenuItem>Advanced</DropdownMenuItem>
        </VendoredDropdownMenuContent>
      </DropdownMenu>
    ),
    composed: (
      <DropdownMenu open>
        <DropdownMenuContent>
          <DropdownMenuItem>Advanced</DropdownMenuItem>
        </DropdownMenuContent>
      </DropdownMenu>
    ),
  },
  {
    name: 'popover',
    slot: 'popover-content',
    // A popover this package opens can be a list as long as the definition
    // has fields, so it gets the scroll port the select, the menu and the
    // combobox already have.
    // And it is its words' containing block (`MENU_POPUP_CLASS`).
    adds: [
      'fve:max-h-(--available-height)',
      'fve:overflow-y-auto',
      'fve:relative',
    ],
    vendored: (
      <Popover open>
        <VendoredPopoverContent>Fields</VendoredPopoverContent>
      </Popover>
    ),
    composed: (
      <Popover open>
        <PopoverContent>Fields</PopoverContent>
      </Popover>
    ),
  },
  {
    name: 'select',
    slot: 'select-content',
    vendored: (
      <Select open>
        <VendoredSelectContent>
          <SelectItem value="20">20</SelectItem>
        </VendoredSelectContent>
      </Select>
    ),
    composed: (
      <Select open>
        <SelectContent>
          <SelectItem value="20">20</SelectItem>
        </SelectContent>
      </Select>
    ),
  },
  {
    name: 'tooltip',
    slot: 'tooltip-content',
    vendored: (
      <Tooltip open>
        <VendoredTooltipContent>Rename</VendoredTooltipContent>
      </Tooltip>
    ),
    composed: (
      <Tooltip open>
        <TooltipContent>Rename</TooltipContent>
      </Tooltip>
    ),
  },
] as const;

/** The popup with that slot, wherever in the document its portal put it. */
function popupOf(slot: string): HTMLElement {
  const found = document.body.querySelector<HTMLElement>(
    `[data-slot="${slot}"]`,
  );
  if (!found) throw new Error(`no ${slot} on the page`);
  return found;
}

/**
 * The stacking level a popup paints on, and the element that carries it.
 *
 * A popup is portalled to the body inside a *positioner* the layout engine
 * gives a `transform`, which makes the positioner a stacking context — so the
 * level has to sit on the positioner, and a `z-index` on the content inside
 * it cannot escape. The positioner is no `.fve-root`, and the build pins
 * every rule of the stylesheet to `:where(.fve-root, .fve-root *)`, so the
 * registry's `isolate z-50` on it matches nothing: left alone it computes to
 * `z-index: auto` and the popup paints at level 0, in front of the page only
 * because its portal is last in the body. That is what buries a popup under
 * anything a host raises. `PopupsOverRaisedHostLayer` in
 * `stories/view-engine/RecordWorkbenchTheme.test.stories.tsx` is the same claim
 * measured in a browser, where the layers actually exist.
 */
/**
 * A popup that keeps a moved focus (`useKeptFocus`) reads its own element
 * through a ref; a caller's ref on it is given that element too, not
 * dropped for the popup's own.
 */
describe("a popup hands a caller's ref its element", () => {
  const popups: [string, (ref: React.Ref<HTMLDivElement>) => ReactElement][] = [
    [
      'alert-dialog-content',
      ref => (
        <AlertDialog open>
          <AlertDialogContent ref={ref} finalFocus={() => true}>
            <AlertDialogTitle>Delete</AlertDialogTitle>
          </AlertDialogContent>
        </AlertDialog>
      ),
    ],
    [
      'dialog-content',
      ref => (
        <Dialog open>
          <DialogContent ref={ref} finalFocus={() => true}>
            <DialogTitle>Confirm</DialogTitle>
          </DialogContent>
        </Dialog>
      ),
    ],
    [
      'sheet-content',
      ref => (
        <Dialog open>
          <SheetContent ref={ref}>
            <DialogTitle>Record</DialogTitle>
          </SheetContent>
        </Dialog>
      ),
    ],
    [
      'popover-content',
      ref => (
        <Popover open>
          <PopoverContent ref={ref} finalFocus={() => true}>
            Fields
          </PopoverContent>
        </Popover>
      ),
    ],
    [
      'dropdown-menu-content',
      ref => (
        <DropdownMenu open>
          <DropdownMenuContent ref={ref} finalFocus={() => true}>
            <DropdownMenuItem>Advanced</DropdownMenuItem>
          </DropdownMenuContent>
        </DropdownMenu>
      ),
    ],
  ];

  it.each(popups)('on a %s', async (slot, popup) => {
    const ref = createRef<HTMLDivElement>();
    const called = vi.fn();
    render(<ViewSurface colorMode="light">{popup(ref)}</ViewSurface>);
    await waitFor(() => expect(ref.current).not.toBeNull());
    expect(ref.current?.getAttribute('data-slot')).toBe(slot);
    cleanup();

    render(<ViewSurface colorMode="light">{popup(called)}</ViewSurface>);
    await waitFor(() =>
      expect(called).toHaveBeenCalledWith(
        document.querySelector(`[data-slot="${slot}"]`),
      ),
    );
  });
});

describe('every popup opens on the popup layer', () => {
  const LAYER = 'var(--fve-popup-z-index, 50)';

  it.each(KINDS)('carries the layer on a $name', async ({ slot, composed }) => {
    render(<ViewSurface colorMode="light">{composed}</ViewSurface>);

    const popup = await waitFor(() => popupOf(slot));
    // A dialog has no positioner: it is fixed to the viewport itself, so the
    // level belongs on the popup, and on the backdrop beside it. The alert
    // dialog is the same shape.
    const layered = slot.endsWith('dialog-content')
      ? popup
      : (popup.parentElement as HTMLElement);

    expect(layered.style.zIndex).toBe(LAYER);
  });

  /**
   * A dialog is the one popup a caller's own `style` reaches, and the two
   * elements it portals are ranked against each other: a popup that lost the
   * layer to an unrelated property would end up behind the backdrop that
   * still has it — dimmed by its own dimming, and not clickable.
   */
  it.each([
    ['an object', { maxWidth: 600 }],
    ['a function of the popup state', () => ({ maxWidth: 600 })],
  ] as const)(
    "keeps the layer under a caller's style, given %s",
    async (_form, style) => {
      render(
        <ViewSurface colorMode="light">
          <Dialog open>
            <DialogContent style={style}>
              <DialogTitle>Confirm</DialogTitle>
            </DialogContent>
          </Dialog>
        </ViewSurface>,
      );

      const surface = await screen.findByRole('dialog');

      expect(surface.style.zIndex).toBe(LAYER);
      // And the caller's own property is still there, which is the half a
      // plain override would have kept.
      expect(surface.style.maxWidth).toBe('600px');
    },
  );

  it('carries the layer on a dialog backdrop too', async () => {
    render(
      <ViewSurface colorMode="light">
        <Dialog open>
          <DialogContent>
            <DialogTitle>Confirm</DialogTitle>
          </DialogContent>
        </Dialog>
      </ViewSurface>,
    );

    await screen.findByRole('dialog');
    const backdrop = document.querySelector<HTMLElement>(
      '[data-slot="dialog-overlay"]',
    );

    expect(backdrop?.style.zIndex).toBe(LAYER);
  });
});
/**
 * The type a popup is set in, and where it comes from.
 *
 * A popup's parent is `<body>`, whose type need not be the host's: a host
 * that sets it on an application frame leaves the body at the browser's
 * serif. The surface reads its own computed family and each popup carries it
 * as `--_fve-surface-font`, which the stylesheet sets a root in. jsdom computes no
 * type, so the surface's reading is stubbed here, the way the mode is above;
 * `PopupsTakeTheSurfaceFont*` in
 * `stories/view-engine/ThemeTokens.test.stories.tsx` measures the family in
 * a browser, under a preset with no stack and one with its own.
 */
describe('every popup takes the type of its surface', () => {
  const FONT = '"Probe Sans", sans-serif';

  function stubSurfaceFont(font = FONT) {
    const computedStyle = window.getComputedStyle.bind(window);
    vi.spyOn(window, 'getComputedStyle').mockImplementation(
      (element: Element, pseudo?: string | null) => {
        const style = computedStyle(element, pseudo);
        return element.matches('[data-slot="view-surface"]')
          ? overriding(style, { fontFamily: font })
          : style;
      },
    );
  }

  it.each(KINDS)('writes it on a $name', async ({ slot, composed }) => {
    stubSurfaceFont();
    render(<ViewSurface colorMode="light">{composed}</ViewSurface>);

    const popup = await waitFor(() => popupOf(slot));

    await waitFor(() =>
      expect(popup.style.getPropertyValue('--_fve-surface-font')).toBe(FONT),
    );
  });

  it("keeps it and the layer under a dialog caller's style", async () => {
    stubSurfaceFont();
    render(
      <ViewSurface colorMode="light">
        <Dialog open>
          <DialogContent style={() => ({ maxWidth: 600 })}>
            <DialogTitle>Confirm</DialogTitle>
          </DialogContent>
        </Dialog>
      </ViewSurface>,
    );

    const surface = await screen.findByRole('dialog');

    await waitFor(() =>
      expect(surface.style.getPropertyValue('--_fve-surface-font')).toBe(FONT),
    );
    expect(surface.style.zIndex).toBe('var(--fve-popup-z-index, 50)');
    expect(surface.style.maxWidth).toBe('600px');
  });

  it('writes nothing while the surface has no type to hand on', async () => {
    stubSurfaceFont('');
    render(
      <ViewSurface colorMode="light">
        <Dialog open>
          <DialogContent>
            <DialogTitle>Confirm</DialogTitle>
          </DialogContent>
        </Dialog>
      </ViewSurface>,
    );

    const surface = await screen.findByRole('dialog');

    expect(surface.style.getPropertyValue('--_fve-surface-font')).toBe('');
  });
});

/**
 * The cost of composing instead of wrapping: the markup here is a copy, and a
 * copy drifts. `components/*.tsx` are vendored from the shadcn registry and
 * updated with `shadcn add --diff`, so this renders both and compares what
 * the browser is handed — every class, the slot, and the parts inside.
 * Everything this file adds deliberately (the root class, the surface mode,
 * the stacking level, and the alert dialog's heavier ring) is named below;
 * anything else that differs is drift.
 */
describe('the composed popups keep step with the registry', () => {
  /**
   * Classes, with the two deliberate departures normalised away: the root
   * class this file puts in front of every copy, and the one weight it
   * raises — the alert dialog's ring, which has to hold a card standing on
   * another card (`ALERT_DIALOG_RAISED`). Normalised rather than dropped, so
   * the registry moving that ring to another token is still drift and still
   * fails here.
   */
  const classesOf = (element: Element) =>
    [...element.classList]
      .filter(name => name !== 'fve-root')
      .map(name =>
        name === 'fve:ring-foreground/40' ? 'fve:ring-foreground/10' : name,
      )
      .sort();

  /** The parts inside, with Base UI's per-render ids made comparable. */
  const partsOf = (element: Element) =>
    element.innerHTML.replace(/base-ui-[\w-]+/g, 'base-ui-id');

  it.each(KINDS)(
    'renders a $name the way the registry does',
    async ({ slot, vendored, composed, adds = [], replaces = [] }) => {
      render(vendored);
      const registry = await waitFor(() => popupOf(slot));
      const expected = {
        classes: classesOf(registry),
        html: partsOf(registry),
        positioner: registry.parentElement?.className,
      };
      cleanup();

      render(<ViewSurface colorMode="light">{composed}</ViewSurface>);
      const ours = await waitFor(() => popupOf(slot));

      const replaceMap = new Map(replaces);
      expect({
        // The declared additions and replacements come off before the
        // comparison, so the rest of the copy is still held to the registry
        // word for word.
        classes: classesOf(ours)
          .filter(name => !adds.includes(name))
          .map(name => replaceMap.get(name) ?? name)
          .sort(),
        html: partsOf(ours),
        positioner: ours.parentElement?.className,
      }).toEqual(expected);
      // And the additions are all there, on the elements that need them.
      expect(ours.classList.contains('fve-root')).toBe(true);
      expect(ours.getAttribute('data-theme')).toBe('light');
      for (const name of adds) {
        // Each declared addition is present *and* is an addition: a class
        // the registry already ships would sit here saying nothing.
        expect(ours.classList.contains(name)).toBe(true);
        expect(expected.classes).not.toContain(name);
      }
      for (const [added, replaced] of replaces) {
        expect(ours.classList.contains(added)).toBe(true);
        expect(ours.classList.contains(replaced)).toBe(false);
        expect(expected.classes).toContain(replaced);
      }
    },
  );
});
