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

import { useInsights } from "@/app/insightsStore.ts";
import { useI18n } from "@/i18nContext.ts";

/** Whose datasets may be missing, on a page whose engine component does not say it. */
export function MissingDatasets() {
  const { messages } = useI18n();
  const { missing } = useInsights().datasetsState;
  if (missing.length === 0) return null;
  return (
    <p
      role="alert"
      className="rounded-lg border border-border bg-card px-3 py-2 text-sm text-muted-foreground"
    >
      {messages.missingDatasets.replace(
        "{services}",
        missing.map(({ upstream }) => upstream).join(", "),
      )}
    </p>
  );
}
