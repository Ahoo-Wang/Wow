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

import { afterAll, beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('@ahoo-wang/wow-view-engine/ui', () => ({
  BUILTIN_PRESETS: ['neutral', 'contrast', 'porcelain'],
}));
vi.mock('../../.storybook/DocsPage.js', () => ({ DocsPage: () => null }));
vi.mock('../../.storybook/ThemedDocsContainer.js', () => ({
  ThemedDocsContainer: () => null,
}));

const attributes = new Map<string, string>();
const fakeDocument = {
  documentElement: {
    getAttribute: (name: string) => attributes.get(name) ?? null,
    setAttribute: (name: string, value: string) => {
      attributes.set(name, value);
    },
    removeAttribute: (name: string) => {
      attributes.delete(name);
    },
  },
};

const originalDocument = Object.getOwnPropertyDescriptor(
  globalThis,
  'document',
);
const originalNavigator = Object.getOwnPropertyDescriptor(
  globalThis,
  'navigator',
);

Object.defineProperty(globalThis, 'document', {
  value: fakeDocument,
  configurable: true,
});
Object.defineProperty(globalThis, 'navigator', {
  value: { userAgent: 'Chrome/130.0.0.0' },
  configurable: true,
});

const { withChangeColors } = await import('../../.storybook/preview.js');
const { applyHooks, defaultDecorateStory, HooksContext } =
  await import('storybook/internal/preview-api');

const decorated = applyHooks(defaultDecorateStory)((() => null) as never, [
  withChangeColors,
]);

let hooks: InstanceType<typeof HooksContext>;

function render(convention: string) {
  decorated({
    id: 'storybook:with-change-colors',
    globals: { fveChangeColors: convention },
    hooks,
  } as never);
  hooks.triggerEffects();
}

const attribute = () => attributes.get('data-fve-change-colors') ?? null;

describe('withChangeColors across toolbar switches (#9114)', () => {
  beforeEach(() => {
    hooks = new HooksContext();
    attributes.clear();
  });

  afterAll(() => {
    if (originalDocument) {
      Object.defineProperty(globalThis, 'document', originalDocument);
    } else {
      delete (globalThis as { document?: unknown }).document;
    }
    if (originalNavigator) {
      Object.defineProperty(globalThis, 'navigator', originalNavigator);
    } else {
      delete (globalThis as { navigator?: unknown }).navigator;
    }
  });

  it('keeps the picked convention across green-up -> red-up -> green-up without a semantic stop', () => {
    render('green-up');
    expect(attribute()).toBe('green-up');

    render('red-up');
    expect(attribute()).toBe('red-up');

    render('green-up');
    expect(attribute()).toBe('green-up');
  });

  it('removes the attribute when returning to semantic and leaves story-pinned attributes alone on semantic', () => {
    render('green-up');
    expect(attribute()).toBe('green-up');

    render('semantic');
    expect(attribute()).toBeNull();

    attributes.set('data-fve-change-colors', 'red-up');
    render('semantic');
    expect(attribute()).toBe('red-up');
  });
});
