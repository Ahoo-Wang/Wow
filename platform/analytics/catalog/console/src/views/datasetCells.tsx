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

import type { HostCellRenderers } from "@ahoo-wang/wow-view-engine/ui";
import { requestReasonsText } from "@/detail/datasetRecord.ts";
import type { Locale } from "@/i18n.tsx";

/**
 * Custom cell renderers for the catalog's dataset list views:
 * `state.requestReasons` holds structured `DatasetApproval` objects, which the
 * engine's generic array renderer would otherwise summarize as an item count
 * (`"1 items"`).
 */
export function datasetCellRenderers(locale: Locale): HostCellRenderers {
  return {
    "state.requestReasons": {
      render: (cell) => {
        const text = requestReasonsText(cell.value, locale);
        if (text === "") return null;
        const surfaceClass =
          cell.surface === "card"
            ? "line-clamp-3 whitespace-pre-wrap"
            : "block max-w-[var(--fve-record-text-max-w,24rem)] truncate";
        return (
          <span data-slot="cell-text" className={surfaceClass} title={text}>
            {text}
          </span>
        );
      },
      text: (value) => requestReasonsText(value, locale),
    },
  };
}
