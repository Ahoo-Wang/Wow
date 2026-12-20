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

class StorageMock implements Storage {
  private readonly values = new Map<string, string>();

  get length() {
    return this.values.size;
  }

  clear() {
    this.values.clear();
  }

  getItem(key: string) {
    return this.values.get(key) ?? null;
  }

  key(index: number) {
    return [...this.values.keys()][index] ?? null;
  }

  removeItem(key: string) {
    this.values.delete(key);
  }

  setItem(key: string, value: string) {
    this.values.set(key, value);
  }
}

const noop = () => {};

class ResizeObserverMock implements ResizeObserver {
  observe = noop;
  unobserve = noop;
  disconnect = noop;
}

/**
 * Installs jsdom polyfills shared across the platform console test suites:
 * in-memory `localStorage`, `window.matchMedia`, `ResizeObserver`, and
 * `HTMLElement` pointer-capture / scroll helpers.
 */
export function installConsoleTestEnvironment(): void {
  Object.defineProperty(window, "localStorage", {
    configurable: true,
    value: new StorageMock(),
  });

  Object.defineProperty(window, "matchMedia", {
    writable: true,
    value: (query: string) => ({
      matches: false,
      media: query,
      onchange: null,
      addEventListener: noop,
      removeEventListener: noop,
      dispatchEvent: () => false,
    }),
  });

  Object.defineProperty(window, "ResizeObserver", {
    writable: true,
    value: ResizeObserverMock,
  });

  Object.defineProperty(HTMLElement.prototype, "scrollIntoView", {
    writable: true,
    value: noop,
  });

  Object.defineProperty(HTMLElement.prototype, "hasPointerCapture", {
    writable: true,
    value: () => false,
  });

  Object.defineProperty(HTMLElement.prototype, "setPointerCapture", {
    writable: true,
    value: noop,
  });

  Object.defineProperty(HTMLElement.prototype, "releasePointerCapture", {
    writable: true,
    value: noop,
  });
}
