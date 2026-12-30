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

import type { PropsWithChildren } from "react";
import { resolveLocale } from "@ahoo-wang/wow-console-kit";
import {
  ConsoleErrorBoundary,
  ConsoleRouteError,
  type ErrorBoundaryLabels,
} from "@ahoo-wang/wow-console-kit/app";
import { translate, useI18n } from "@/i18n.tsx";
import { OVERVIEW_PATH } from "@/views/bindings.ts";

function resolveLabels(languages: readonly string[]): ErrorBoundaryLabels {
  const locale = resolveLocale(null, languages);
  return {
    title: translate(locale, "errorTitle"),
    description: translate(locale, "errorDescription"),
    retry: translate(locale, "errorRetry"),
    home: translate(locale, "errorHome"),
  };
}

/** Top-level error boundary catching uncaught render-phase errors across the console. */
export function ErrorBoundary({ children }: PropsWithChildren) {
  return (
    <ConsoleErrorBoundary
      homePath={OVERVIEW_PATH}
      resolveLabels={resolveLabels}
    >
      {children}
    </ConsoleErrorBoundary>
  );
}

/** Root React Router `errorElement` providing localized recovery actions on route errors. */
export function RouteError() {
  const { t } = useI18n();
  return (
    <ConsoleRouteError
      homePath={OVERVIEW_PATH}
      labels={{
        title: t("errorTitle"),
        description: t("errorDescription"),
        retry: t("errorRetry"),
        home: t("errorHome"),
      }}
    />
  );
}
