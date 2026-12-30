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

import { resolveLocale } from "@ahoo-wang/wow-console-kit";
import { act, render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { I18nProvider, translate, useI18n } from "./i18n.tsx";
import { engineMessages } from "./views/messages.ts";

function Probe() {
  const { locale, setLocale, t } = useI18n();
  return (
    <button
      type="button"
      onClick={() => setLocale(locale === "en" ? "zh-CN" : "en")}
    >
      {t("product")}
    </button>
  );
}

describe("the console's language", () => {
  it("is the one kept on this machine, else the browser's", () => {
    expect(resolveLocale("zh-CN", ["en-US"])).toBe("zh-CN");
    expect(resolveLocale("fr", ["zh-TW"])).toBe("zh-CN");
    expect(resolveLocale(null, ["en-GB"])).toBe("en");
    // The browser's order decides: a second language is not the first.
    expect(resolveLocale(null, ["en-US", "en-CN", "zh-Hans-CN"])).toBe("en");
    expect(resolveLocale(null, ["fr-FR", "zh-CN", "en-US"])).toBe("zh-CN");
    expect(resolveLocale(null, ["fr-FR"])).toBe("en");
  });

  it("is the page's language and names the page", () => {
    render(
      <I18nProvider initial="zh-CN">
        <Probe />
      </I18nProvider>,
    );
    expect(document.documentElement.lang).toBe("zh-CN");
    expect(document.title).toBe("Wow 运维控制台");
    act(() => screen.getByRole("button").click());
    expect(document.documentElement.lang).toBe("en");
    expect(document.title).toBe("Wow Ops Console");
  });

  it("fills a sentence's values, and leaves an unknown one", () => {
    expect(translate("en", "retriesOf", { retries: 2, max: 3 })).toBe("2 of 3");
    expect(translate("en", "retriesOf", { retries: 2 })).toBe("2 of {max}");
  });

  it("changes, and is kept", () => {
    localStorage.removeItem("wow-ops-console.locale");
    render(
      <I18nProvider>
        <Probe />
      </I18nProvider>,
    );
    const button = screen.getByRole("button");
    const before = button.textContent;
    act(() => button.click());
    expect(button.textContent).not.toBe(before);
    expect(localStorage.getItem("wow-ops-console.locale")).not.toBeNull();
  });

  it("is the engine's too, with the definitions' words", () => {
    expect(engineMessages("en")["parked.title"]).toBe("Parked entries");
    expect(engineMessages("zh-CN")["parked.title"]).toBe("停放条目");
    expect(engineMessages("zh-CN")["parkedActions.retry"]).toBe("重试");
  });
});
