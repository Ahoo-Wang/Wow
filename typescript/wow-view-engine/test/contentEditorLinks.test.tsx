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

import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  ContentEditor,
  type ContentTarget,
} from '../src/ui/dashboard/ContentEditor.js';

afterEach(cleanup);

function target(): ContentTarget {
  return {
    mode: 'edit',
    panelId: 'links-1',
    panel: {
      id: 'links-1',
      kind: 'links',
      layout: { x: 0, y: 0, w: 6, h: 2 },
      title: 'Reading',
      items: [
        { label: 'First', href: 'https://first.example/a' },
        { label: 'Second', href: 'https://second.example/b' },
        { label: 'Third', href: 'https://third.example/c' },
      ],
    },
  };
}

describe('ContentEditor links row identity (#9104)', () => {
  it('keeps the focused row under the caret when a row above is removed', () => {
    const onSubmit = vi.fn();
    const { baseElement } = render(
      <ContentEditor
        target={target()}
        open
        onClose={() => {}}
        finalFocus={() => true}
        onSubmit={onSubmit}
      />,
    );

    const rows = [
      ...baseElement.querySelectorAll('[data-slot="content-link"]'),
    ];
    expect(rows.length).toBe(3);

    const label = rows[1].querySelector('input') as HTMLInputElement;
    expect(label.value).toBe('Second');
    label.focus();
    expect(document.activeElement).toBe(label);

    const remove = rows[0].querySelector('button') as HTMLButtonElement;
    fireEvent.click(remove);

    expect(document.activeElement).toBe(label);
    expect(label.value).toBe('Second');

    // Editing the still-focused input and adding a fresh row keeps every row distinct.
    fireEvent.change(label, { target: { value: 'Second edited' } });
    fireEvent.click(screen.getByRole('button', { name: 'Add a link' }));
    const nextRows = [
      ...baseElement.querySelectorAll('[data-slot="content-link"]'),
    ];
    expect(nextRows.length).toBe(3);
    const addedInputs = nextRows[2].querySelectorAll('input');
    fireEvent.change(addedInputs[0], { target: { value: 'Fourth' } });
    fireEvent.change(addedInputs[1], {
      target: { value: 'https://fourth.example/d' },
    });

    fireEvent.click(
      baseElement.querySelector(
        '[data-slot="content-submit"]',
      ) as HTMLButtonElement,
    );
    expect(onSubmit).toHaveBeenCalledWith({
      kind: 'links',
      title: 'Reading',
      items: [
        {
          label: 'Second edited',
          href: 'https://second.example/b',
          description: undefined,
        },
        {
          label: 'Third',
          href: 'https://third.example/c',
          description: undefined,
        },
        {
          label: 'Fourth',
          href: 'https://fourth.example/d',
          description: undefined,
        },
      ],
    });
  });
});
