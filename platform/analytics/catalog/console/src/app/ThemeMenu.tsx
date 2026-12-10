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

import { Monitor, Moon, Sun } from "lucide-react";
import { useColorMode, type ColorMode } from "@ahoo-wang/wow-view-engine/ui";
import { Button } from "@/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { useI18n, type Message } from "@/i18n.tsx";

export const COLOR_MODE_STORAGE_KEY =
  "wow-analytics-catalog-console.color-mode";

const MODES: readonly {
  value: ColorMode;
  label: Message;
  Icon: typeof Sun;
}[] = [
  { value: "light", label: "themeLight", Icon: Sun },
  { value: "dark", label: "themeDark", Icon: Moon },
  { value: "system", label: "themeSystem", Icon: Monitor },
];

/** Switches the console between light, dark and the system's colour mode. */
export function ThemeMenu() {
  const { mode, setMode } = useColorMode();
  const { t } = useI18n();
  if (mode === "host") return null;
  const ActiveIcon = mode === "light" ? Sun : mode === "dark" ? Moon : Monitor;
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            type="button"
            variant="ghost"
            size="icon"
            aria-label={t("theme")}
            title={t("theme")}
          />
        }
      >
        <ActiveIcon aria-hidden="true" />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end">
        <DropdownMenuRadioGroup
          value={mode}
          onValueChange={(value) => {
            if (value === "light" || value === "dark" || value === "system")
              setMode(value);
          }}
        >
          {MODES.map(({ value, label, Icon }) => (
            <DropdownMenuRadioItem key={value} value={value} closeOnClick>
              <Icon aria-hidden="true" />
              {t(label)}
            </DropdownMenuRadioItem>
          ))}
        </DropdownMenuRadioGroup>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}
