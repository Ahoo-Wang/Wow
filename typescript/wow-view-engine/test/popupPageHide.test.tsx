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

import { act, cleanup, render, waitFor } from '@testing-library/react';
import type { ReactElement } from 'react';
import { afterEach, describe, expect, it } from 'vitest';
import { Combobox, ComboboxInput } from '../src/ui/components/combobox.js';
import {
  DropdownMenu,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from '../src/ui/components/dropdown-menu.js';
import { Popover, PopoverTrigger } from '../src/ui/components/popover.js';
import {
  Select,
  SelectItem,
  SelectTrigger,
} from '../src/ui/components/select.js';
import { Tooltip, TooltipTrigger } from '../src/ui/components/tooltip.js';
import {
  ComboboxContent,
  DropdownMenuContent,
  PopoverContent,
  SelectContent,
  TooltipContent,
} from '../src/ui/kit/popups.js';
import { ViewSurface } from '../src/ui/index.js';

afterEach(cleanup);

/**
 * Installs a synthetic same-origin parent window on `window.frameElement` so
 * Floating UI's `getOverflowAncestors` traverses into the parent document and
 * registers its `scroll`/`resize` listeners on `parentWindow`, letting the
 * test count live parent listeners directly.
 */
function withSameOriginParent() {
  const active = new Set<string>();
  let nextId = 0;
  const listenerIds = new WeakMap<object, number>();
  const keyOf = (
    type: string,
    listener: EventListenerOrEventListenerObject,
  ) => {
    let id = listenerIds.get(listener);
    if (id === undefined) {
      nextId += 1;
      id = nextId;
      listenerIds.set(listener, id);
    }
    return `${type}:${id}`;
  };

  const parentDoc = document.implementation.createHTMLDocument('parent');
  const iframe = parentDoc.createElement('iframe');
  parentDoc.body.appendChild(iframe);

  const parentWindow = {
    Node: window.Node,
    Element: window.Element,
    HTMLElement: window.HTMLElement,
    ShadowRoot: window.ShadowRoot,
    document: parentDoc,
    parent: null,
    frameElement: null,
    getComputedStyle: (el: Element) => window.getComputedStyle(el),
    addEventListener(
      type: string,
      listener: EventListenerOrEventListenerObject | null,
    ) {
      if (listener) active.add(keyOf(type, listener));
    },
    removeEventListener(
      type: string,
      listener: EventListenerOrEventListenerObject | null,
    ) {
      if (listener) active.delete(keyOf(type, listener));
    },
  };

  Object.defineProperty(parentDoc, 'defaultView', {
    value: parentWindow,
    configurable: true,
  });

  const frameDesc = Object.getOwnPropertyDescriptor(window, 'frameElement');
  Object.defineProperty(window, 'frameElement', {
    value: iframe,
    configurable: true,
  });

  return {
    active,
    restore() {
      if (frameDesc) Object.defineProperty(window, 'frameElement', frameDesc);
      else Reflect.deleteProperty(window, 'frameElement');
    },
  };
}

const FLOATING_LAYERS: readonly {
  name: string;
  slot: string;
  render: () => ReactElement;
}[] = [
  {
    name: 'popover',
    slot: 'popover-content',
    render: () => (
      <Popover open>
        <PopoverTrigger>Open</PopoverTrigger>
        <PopoverContent>Fields</PopoverContent>
      </Popover>
    ),
  },
  {
    name: 'dropdown menu',
    slot: 'dropdown-menu-content',
    render: () => (
      <DropdownMenu open>
        <DropdownMenuTrigger>Actions</DropdownMenuTrigger>
        <DropdownMenuContent>
          <DropdownMenuItem>Duplicate</DropdownMenuItem>
        </DropdownMenuContent>
      </DropdownMenu>
    ),
  },
  {
    name: 'select',
    slot: 'select-content',
    render: () => (
      <Select open>
        <SelectTrigger>Size</SelectTrigger>
        <SelectContent>
          <SelectItem value="20">20</SelectItem>
        </SelectContent>
      </Select>
    ),
  },
  {
    name: 'combobox',
    slot: 'combobox-content',
    render: () => (
      <Combobox open>
        <ComboboxInput />
        <ComboboxContent>Options</ComboboxContent>
      </Combobox>
    ),
  },
  {
    name: 'tooltip',
    slot: 'tooltip-content',
    render: () => (
      <Tooltip open>
        <TooltipTrigger>Info</TooltipTrigger>
        <TooltipContent>Details</TooltipContent>
      </Tooltip>
    ),
  },
];

describe('floating layers release parent-window listeners on pagehide (#8917)', () => {
  it.each(FLOATING_LAYERS)(
    'unmounts $name synchronously on pagehide and restores on pageshow',
    async ({ slot, render: layer }) => {
      const parent = withSameOriginParent();
      try {
        render(<ViewSurface colorMode="light">{layer()}</ViewSurface>);

        await waitFor(() => {
          expect(
            document.querySelector(`[data-slot="${slot}"]`),
          ).not.toBeNull();
          expect(parent.active.size).toBeGreaterThan(0);
        });

        // Simulate the host removing the iframe without unmounting React:
        // pagehide fires synchronously and must detach all parent listeners.
        window.dispatchEvent(new Event('pagehide'));

        expect(document.querySelector(`[data-slot="${slot}"]`)).toBeNull();
        expect(parent.active.size).toBe(0);

        // If the page is restored from bfcache, pageshow brings the layer back.
        act(() => {
          window.dispatchEvent(new Event('pageshow'));
        });
        await waitFor(() =>
          expect(
            document.querySelector(`[data-slot="${slot}"]`),
          ).not.toBeNull(),
        );
      } finally {
        cleanup();
        parent.restore();
      }
    },
  );
});
