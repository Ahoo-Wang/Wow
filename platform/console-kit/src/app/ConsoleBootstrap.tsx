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
  useEffect,
  useEffectEvent,
  useState,
  type ReactNode,
} from "react";
import {
  ConsoleConfigError,
  loadConsoleConfig,
  type ConsoleConfig,
} from "../services/config.js";
import { REQUEST_TIMEOUT } from "../services/requestTimeout.js";
import { Button } from "../ui/button.js";
import {
  Card,
  CardContent,
  CardDescription,
  CardFooter,
  CardHeader,
  CardTitle,
} from "../ui/card.js";
import type { Locale, Words } from "../views/words.js";

const WORDS = {
  en: {
    title: "The console could not start",
    description:
      "It reads its configuration from its server first, and does not open without it: your team's shared views could be missing.",
    status: "The server answered {status}.",
    timeout: "The server did not answer within {seconds} seconds.",
    unreachable: "The server could not be reached.",
    unreadable: "The server's answer is not a console configuration.",
    retry: "Try again",
  },
  "zh-CN": {
    title: "控制台未能启动",
    description:
      "控制台启动前要先从服务端读取配置；读不到就不打开，否则团队共享的视图可能缺失。",
    status: "服务端返回了 {status}。",
    timeout: "服务端在 {seconds} 秒内没有应答。",
    unreachable: "无法连接服务端。",
    unreadable: "服务端返回的内容不是控制台配置。",
    retry: "重试",
  },
} satisfies Words;

function reasonOf(error: unknown, locale: Locale): string {
  if (error instanceof ConsoleConfigError)
    return WORDS[locale][error.failure]
      .replace("{status}", String(error.status))
      .replace("{seconds}", String(REQUEST_TIMEOUT / 1000));
  return error instanceof Error ? error.message : String(error);
}

type Progress =
  | { readonly at: "reading" }
  | { readonly at: "failed"; readonly error: unknown; readonly again: boolean }
  | { readonly at: "started"; readonly app: ReactNode };

export interface ConsoleBootstrapProps {
  /** The language in force. */
  readonly locale: Locale;
  /** Builds the console on its configuration; called once, when it is read. */
  readonly start: (config: ConsoleConfig) => ReactNode;
}

/**
 * Starts a console: reads its configuration, then shows what `start` builds
 * on it. While the configuration cannot be read, says why in place of the
 * console, with a button that reads it again.
 */
export function ConsoleBootstrap({ locale, start }: ConsoleBootstrapProps) {
  const [attempt, setAttempt] = useState(0);
  const [progress, setProgress] = useState<Progress>({ at: "reading" });
  const onRead = useEffectEvent(start);

  useEffect(() => {
    // Strict mode reads twice in development: only the live read may start
    // the console, whose services must be built once.
    let live = true;
    loadConsoleConfig()
      .then((config) => {
        if (live) setProgress({ at: "started", app: onRead(config) });
      })
      .catch((error: unknown) => {
        if (live) setProgress({ at: "failed", error, again: false });
      });
    return () => {
      live = false;
    };
  }, [attempt]);

  if (progress.at === "started") return progress.app;
  // Nothing for the first read, a moment on the console's own origin.
  if (progress.at === "reading") return null;

  const words = WORDS[locale];
  return (
    <div className="fve-tokens min-h-svh bg-background text-foreground">
      <div className="mx-auto flex min-h-svh max-w-lg items-center justify-center p-6">
        <Card role="alert" className="w-full">
          <CardHeader>
            <CardTitle>{words.title}</CardTitle>
            <CardDescription>{words.description}</CardDescription>
          </CardHeader>
          <CardContent>
            <p className="wrap-break-word">{reasonOf(progress.error, locale)}</p>
          </CardContent>
          <CardFooter>
            <Button
              type="button"
              disabled={progress.again}
              onClick={() => {
                setProgress((current) =>
                  current.at === "failed"
                    ? { ...current, again: true }
                    : current,
                );
                setAttempt((count) => count + 1);
              }}
            >
              {words.retry}
            </Button>
          </CardFooter>
        </Card>
      </div>
    </div>
  );
}
