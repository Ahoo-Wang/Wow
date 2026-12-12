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

import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { Fetcher } from "@ahoo-wang/fetcher";
import { MemoryViewStore } from "@ahoo-wang/wow-view-engine";
import { memorySource } from "@ahoo-wang/wow-view-engine/testing";
import { act, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { createMemoryRouter, RouterProvider } from "react-router";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { I18nProvider, type Locale } from "@/i18n.tsx";
import { ROUTES } from "@/router.tsx";
import { CallerStore } from "@/services/caller.ts";
import type { OpsServices } from "@/services/ops.ts";
import { createOpsEngine } from "@/views/engine.ts";
import { ServicesProvider } from "./services.tsx";
import { COLOR_MODE_STORAGE_KEY, ThemeMenu } from "./ThemeMenu.tsx";

const PREPAINT_SCRIPT = readFileSync(
  resolve(process.cwd(), "public/color-mode.js"),
  "utf8",
);

function installMatchMedia(initialDark: boolean) {
  let dark = initialDark;
  const listeners = new Set<(event: MediaQueryListEvent) => void>();
  const original = window.matchMedia;
  const stub = vi.fn().mockImplementation((query: string) => ({
    get matches() {
      return query === "(prefers-color-scheme: dark)" && dark;
    },
    media: query,
    onchange: null,
    addEventListener: (
      type: string,
      listener: (event: MediaQueryListEvent) => void,
    ) => {
      if (type === "change") listeners.add(listener);
    },
    removeEventListener: (
      type: string,
      listener: (event: MediaQueryListEvent) => void,
    ) => {
      if (type === "change") listeners.delete(listener);
    },
    dispatchEvent: vi.fn(),
  }));
  Object.defineProperty(window, "matchMedia", {
    configurable: true,
    writable: true,
    value: stub,
  });
  return {
    setDark(next: boolean) {
      dark = next;
      const event = {
        matches: next,
        media: "(prefers-color-scheme: dark)",
      } as MediaQueryListEvent;
      for (const listener of listeners) listener(event);
    },
    restore() {
      Object.defineProperty(window, "matchMedia", {
        configurable: true,
        writable: true,
        value: original,
      });
    },
  };
}

function renderApp(locale: Locale = "en") {
  const callers = new CallerStore(null, null);
  callers.set({
    user: "alice",
    tenant: "(platform)",
    roles: ["ops.operator"],
  });
  const services: OpsServices = {
    callers,
    fetcher: new Fetcher({ baseURL: "" }),
    commands: {
      retry: vi.fn(async () => ({})),
      skip: vi.fn(async () => ({})),
      markRecoverable: vi.fn(async () => ({})),
      applyRetrySpec: vi.fn(async () => ({})),
    },
    engine: createOpsEngine({
      source: memorySource([]),
      store: new MemoryViewStore(),
    }),
    history: vi.fn(async () => ({ streams: [], cut: false })),
    topology: {
      list: vi.fn(async () => ({ records: [], cut: false })),
      remove: vi.fn(async () => ({})),
    },
  };
  const router = createMemoryRouter(ROUTES, { initialEntries: ["/parked"] });
  return render(
    <I18nProvider initial={locale}>
      <ServicesProvider services={services}>
        <RouterProvider router={router} />
      </ServicesProvider>
    </I18nProvider>,
  );
}

describe("theme switching", () => {
  const root = document.documentElement;
  let media: ReturnType<typeof installMatchMedia>;

  beforeEach(() => {
    localStorage.clear();
    root.className = "";
    root.style.colorScheme = "";
    media = installMatchMedia(false);
  });

  afterEach(() => {
    media.restore();
    localStorage.clear();
    root.className = "";
    root.style.colorScheme = "";
    vi.restoreAllMocks();
  });

  it("defaults to system mode and follows live prefers-color-scheme changes", async () => {
    const user = userEvent.setup();
    media.setDark(true);
    renderApp();

    expect(root.classList.contains("dark")).toBe(true);
    expect(root.style.colorScheme).toBe("dark");

    act(() => media.setDark(false));
    expect(root.classList.contains("dark")).toBe(false);
    expect(root.style.colorScheme).toBe("light");

    act(() => media.setDark(true));
    expect(root.classList.contains("dark")).toBe(true);
    expect(root.style.colorScheme).toBe("dark");

    const trigger = screen.getByRole("button", { name: "Theme" });
    await user.click(trigger);
    expect(
      await screen.findByRole("menuitemradio", { name: "System" }),
    ).toHaveAttribute("aria-checked", "true");
  });

  it("switches between dark, light and system, persisting to localStorage", async () => {
    const user = userEvent.setup();
    renderApp();
    expect(root.classList.contains("dark")).toBe(false);
    expect(localStorage.getItem(COLOR_MODE_STORAGE_KEY)).toBeNull();

    await user.click(screen.getByRole("button", { name: "Theme" }));
    await user.click(
      await screen.findByRole("menuitemradio", { name: "Dark" }),
    );
    expect(root.classList.contains("dark")).toBe(true);
    expect(root.style.colorScheme).toBe("dark");
    expect(localStorage.getItem(COLOR_MODE_STORAGE_KEY)).toBe("dark");

    // Pinned dark ignores system changes.
    act(() => media.setDark(false));
    expect(root.classList.contains("dark")).toBe(true);

    await user.click(screen.getByRole("button", { name: "Theme" }));
    expect(
      await screen.findByRole("menuitemradio", { name: "Dark" }),
    ).toHaveAttribute("aria-checked", "true");
    await user.click(screen.getByRole("menuitemradio", { name: "Light" }));
    expect(root.classList.contains("dark")).toBe(false);
    expect(root.style.colorScheme).toBe("light");
    expect(localStorage.getItem(COLOR_MODE_STORAGE_KEY)).toBe("light");

    // Pinned light ignores system turning dark.
    act(() => media.setDark(true));
    expect(root.classList.contains("dark")).toBe(false);

    // Returning to system clears the stored override and follows the system again.
    await user.click(screen.getByRole("button", { name: "Theme" }));
    await user.click(
      await screen.findByRole("menuitemradio", { name: "System" }),
    );
    expect(localStorage.getItem(COLOR_MODE_STORAGE_KEY)).toBeNull();
    expect(root.classList.contains("dark")).toBe(true);
    expect(root.style.colorScheme).toBe("dark");
  });

  it("restores a persisted theme on load and ignores invalid localStorage values", async () => {
    const user = userEvent.setup();
    localStorage.setItem(COLOR_MODE_STORAGE_KEY, "dark");
    const first = renderApp();
    expect(root.classList.contains("dark")).toBe(true);
    expect(root.style.colorScheme).toBe("dark");
    first.unmount();

    localStorage.setItem(COLOR_MODE_STORAGE_KEY, "invalid-theme");
    media.setDark(true);
    renderApp();
    expect(root.classList.contains("dark")).toBe(true);
    await user.click(screen.getByRole("button", { name: "Theme" }));
    expect(
      await screen.findByRole("menuitemradio", { name: "System" }),
    ).toHaveAttribute("aria-checked", "true");
  });

  it("falls back to system when localStorage throws", () => {
    vi.spyOn(window.localStorage, "getItem").mockImplementation(() => {
      throw new DOMException("blocked", "SecurityError");
    });
    media.setDark(true);
    renderApp();
    expect(root.classList.contains("dark")).toBe(true);
    expect(root.style.colorScheme).toBe("dark");
  });

  it("labels the theme menu in Chinese", async () => {
    const user = userEvent.setup();
    renderApp("zh-CN");
    const trigger = screen.getByRole("button", { name: "主题" });
    await user.click(trigger);
    expect(
      await screen.findByRole("menuitemradio", { name: "浅色" }),
    ).toBeVisible();
    expect(screen.getByRole("menuitemradio", { name: "深色" })).toBeVisible();
    expect(
      screen.getByRole("menuitemradio", { name: "跟随系统" }),
    ).toHaveAttribute("aria-checked", "true");
  });

  it("renders nothing when the host paints its own colour mode", () => {
    const { container } = render(
      <I18nProvider initial="en">
        <ThemeMenu />
      </I18nProvider>,
    );
    expect(container).toBeEmptyDOMElement();
  });

  it("applies the stored or system theme in the pre-paint script without FOUC", () => {
    const runPrepaint = () => {
      new Function(PREPAINT_SCRIPT)();
    };

    localStorage.setItem(COLOR_MODE_STORAGE_KEY, "dark");
    runPrepaint();
    expect(root.classList.contains("dark")).toBe(true);
    expect(root.style.colorScheme).toBe("dark");

    media.setDark(true);
    localStorage.setItem(COLOR_MODE_STORAGE_KEY, "light");
    runPrepaint();
    expect(root.classList.contains("dark")).toBe(false);
    expect(root.style.colorScheme).toBe("light");

    localStorage.setItem(COLOR_MODE_STORAGE_KEY, "bogus");
    runPrepaint();
    expect(root.classList.contains("dark")).toBe(true);
    expect(root.style.colorScheme).toBe("dark");

    vi.spyOn(window.localStorage, "getItem").mockImplementation(() => {
      throw new DOMException("blocked", "SecurityError");
    });
    media.setDark(false);
    runPrepaint();
    expect(root.classList.contains("dark")).toBe(false);
    expect(root.style.colorScheme).toBe("light");
  });
});
