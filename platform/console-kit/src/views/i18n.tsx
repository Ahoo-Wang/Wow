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
  useContext,
  useEffect,
  useMemo,
  useState,
  type PropsWithChildren,
} from "react";
import { LOCALES, type Locale, type Words } from "./words.js";

/** What fills a sentence's `{name}`s. */
export type WordValues = Readonly<Record<string, string | number>>;

/** The language in force, the way to change it, and the words in it. */
export interface ConsoleI18n<K extends string> {
  locale: Locale;
  setLocale(locale: Locale): void;
  t(key: K, values?: WordValues): string;
}

/**
 * The language kept on this machine (`stored`), else the first of the
 * browser's (`languages`) a console speaks, in the browser's order:
 * `en-US, zh-CN` is English, as its reader put it first.
 */
export function resolveLocale(
  stored: string | null,
  languages: readonly string[],
): Locale {
  if (stored && (LOCALES as readonly string[]).includes(stored))
    return stored as Locale;
  for (const language of languages) {
    const tag = language.toLowerCase();
    if (tag.startsWith("zh")) return "zh-CN";
    if (tag.startsWith("en")) return "en";
  }
  return "en";
}

/**
 * A console's language over its own `words`, which are the same in every
 * language it speaks: its provider, its hook, and the words outside React.
 * The language picked is kept on this machine under `storageKey`.
 */
export function createI18n<K extends string>(
  words: Words<K> & Record<Locale, { readonly documentTitle: string }>,
  storageKey: string,
) {
  const said: Words<K> = words;

  /** `key` in `locale`, with `{name}` replaced by `values`. */
  function translate(locale: Locale, key: K, values: WordValues = {}): string {
    return said[locale][key].replace(/\{(\w+)\}/g, (whole, name: string) =>
      name in values ? String(values[name]) : whole,
    );
  }

  function storedLocale(): string | null {
    try {
      return localStorage.getItem(storageKey);
    } catch {
      return null;
    }
  }

  const I18nContext = createContext<ConsoleI18n<K>>({
    locale: "en",
    setLocale: () => {},
    t: (key, values) => translate("en", key, values),
  });

  function I18nProvider({
    children,
    initial,
  }: PropsWithChildren<{ initial?: Locale }>) {
    const [locale, setState] = useState<Locale>(
      () => initial ?? resolveLocale(storedLocale(), navigator.languages ?? []),
    );
    // The page says which language it is in, for a screen reader's voice and
    // a browser's translation offer, and names itself in it.
    useEffect(() => {
      document.documentElement.lang = locale;
      document.title = words[locale].documentTitle;
    }, [locale]);
    const value = useMemo<ConsoleI18n<K>>(
      () => ({
        locale,
        setLocale: (next) => {
          setState(next);
          try {
            localStorage.setItem(storageKey, next);
          } catch {
            // Kept for this visit only.
          }
        },
        t: (key, values) => translate(locale, key, values),
      }),
      [locale],
    );
    return (
      <I18nContext.Provider value={value}>{children}</I18nContext.Provider>
    );
  }

  function useI18n(): ConsoleI18n<K> {
    return useContext(I18nContext);
  }

  return { I18nProvider, translate, useI18n };
}
