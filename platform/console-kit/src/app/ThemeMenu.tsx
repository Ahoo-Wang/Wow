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
import { Button } from "../ui/button.js";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuTrigger,
} from "../ui/dropdown-menu.js";

/** Localized strings displayed by {@link ConsoleThemeMenu}. */
export interface ThemeMenuLabels {
  readonly theme: string;
  readonly light: string;
  readonly dark: string;
  readonly system: string;
}

export interface ConsoleThemeMenuProps {
  readonly labels: ThemeMenuLabels;
}

const MODES: readonly {
  value: ColorMode;
  labelKey: keyof Omit<ThemeMenuLabels, "theme">;
  Icon: typeof Sun;
}[] = [
  { value: "light", labelKey: "light", Icon: Sun },
  { value: "dark", labelKey: "dark", Icon: Moon },
  { value: "system", labelKey: "system", Icon: Monitor },
];

/** Switches the console between light, dark and the system's colour mode. */
export function ConsoleThemeMenu({ labels }: ConsoleThemeMenuProps) {
  const { mode, setMode } = useColorMode();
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
            aria-label={labels.theme}
            title={labels.theme}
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
          {MODES.map(({ value, labelKey, Icon }) => (
            <DropdownMenuRadioItem key={value} value={value} closeOnClick>
              <Icon aria-hidden="true" />
              {labels[labelKey]}
            </DropdownMenuRadioItem>
          ))}
        </DropdownMenuRadioGroup>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}
