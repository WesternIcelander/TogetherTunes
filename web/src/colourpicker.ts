// The colour settings in user settings → Preferences (account.ts): the accent and the two hearts. Each is a
// select of its options plus Custom; Custom opens preset swatches, Simple / Advanced, the sliders and, in
// Advanced, a contrast warning per scheme. A preview shows the colour on the light and the dark background
// side by side. Sliders preview while dragging and save when let go (`change`). The colour logic is in
// colour.ts (DOM-free, tested).
import {
  BACKGROUND, colourRgb, contrastWarning, hex, simpleFromHex, SWATCHES, TEXT_COLOUR, toAdvanced, toSimple, type ColourPref, type Hsb,
  type Scheme,
} from "./colour.js";
import { h } from "./dom.js";

/** A value of a colour setting: one of its named options, or a colour. */
export type ColourValue = string | ColourPref;

export interface ColourFieldOptions {
  /** The id prefix of the elements (`pref-accent` → `pref-accent-select`, …). */
  id: string;
  label: string;
  /** The named options with their labels (Custom is added). */
  options: readonly (readonly [string, string])[];
  /** The option Default / reset goes back to. */
  defaultOption: string;
  /** Each scheme's colour for a named option (the preview), undefined: the text colour. */
  optionHex: (option: string, scheme: Scheme) => string | undefined;
  /** Saves a new value (the store applies it at once). */
  save: (value: ColourValue) => void;
  help?: string;
}

const TEXT = TEXT_COLOUR;

/** A colour setting's controls; `show` puts the stored value in them. */
export class ColourField {
  readonly root: HTMLElement;
  readonly #o: ColourFieldOptions;
  readonly #select: HTMLSelectElement;
  readonly #custom: HTMLElement;
  readonly #mode: HTMLSelectElement;
  readonly #simple: HTMLElement;
  readonly #advanced: HTMLElement;
  readonly #sliders = new Map<string, HTMLInputElement>();
  readonly #warnings: Record<Scheme, HTMLElement>;
  readonly #preview: Record<Scheme, HTMLElement>;
  #value: ColourValue;

  constructor(o: ColourFieldOptions) {
    this.#o = o;
    this.#value = o.defaultOption;
    this.#select = h("select", { id: o.id + "-select" });
    for (const [v, label] of o.options) this.#select.append(h("option", { value: v, text: label }));
    this.#select.append(h("option", { value: "custom", text: "Custom" }));
    const reset = h("button", { type: "button", class: "small", id: o.id + "-reset", text: "Default" });
    reset.addEventListener("click", () => this.#commit(o.defaultOption));

    this.#preview = { light: this.#previewBox("light"), dark: this.#previewBox("dark") };

    const swatches = h("div", { class: "colour-swatches", role: "group", "aria-label": "Preset colours" });
    for (const sw of SWATCHES) {
      const b = h("button", { type: "button", class: "colour-swatch", title: "Hue " + (sw.mode === "simple" ? sw.h : 0),
        "aria-label": "Preset colour, hue " + (sw.mode === "simple" ? sw.h : 0) });
      b.style.backgroundColor = hex(colourRgb(sw, "light"));
      b.addEventListener("click", () => {
        const current = this.#value;
        // Keep Advanced when it is on: the swatch's derived values per scheme.
        this.#commit(typeof current === "object" && current.mode === "advanced" ? toAdvanced(sw) : sw);
      });
      swatches.append(b);
    }

    this.#mode = h("select", { id: o.id + "-mode", "aria-label": "Colour mode" });
    this.#mode.append(h("option", { value: "simple", text: "Simple: hue and saturation" }),
      h("option", { value: "advanced", text: "Advanced: light and dark mode separately" }));
    this.#mode.addEventListener("change", () => {
      const c = this.#colour();
      this.#commit(this.#mode.value === "advanced" ? toAdvanced(c) : toSimple(c));
    });

    this.#simple = h("div", { class: "colour-sliders" },
      this.#slider("h", "Hue", 359), this.#slider("s", "Saturation", 100));
    this.#warnings = { light: h("p", { class: "colour-warning small", role: "status" }),
      dark: h("p", { class: "colour-warning small", role: "status" }) };
    this.#advanced = h("div", { class: "colour-advanced" },
      h("div", { class: "colour-sliders" }, h("strong", { class: "small", text: "Light mode" }),
        this.#slider("light-h", "Hue", 359), this.#slider("light-s", "Saturation", 100), this.#slider("light-b", "Brightness", 100)),
      h("div", { class: "colour-sliders" }, h("strong", { class: "small", text: "Dark mode" }),
        this.#slider("dark-h", "Hue", 359), this.#slider("dark-s", "Saturation", 100), this.#slider("dark-b", "Brightness", 100)),
      this.#warnings.light, this.#warnings.dark);

    this.#custom = h("div", { class: "colour-custom", id: o.id + "-custom" }, swatches, this.#mode, this.#simple, this.#advanced);

    this.#select.addEventListener("change", () => {
      const v = this.#select.value;
      if (v !== "custom") {
        this.#commit(v);
        return;
      }
      // Custom starts from the colour shown now (its light-mode hue and saturation).
      const from = o.optionHex(typeof this.#value === "string" ? this.#value : o.defaultOption, "light") ?? TEXT.light;
      this.#commit(typeof this.#value === "object" ? this.#value : simpleFromHex(from));
    });

    this.root = h("div", { class: "colour-field", id: o.id },
      h("label", { for: o.id + "-select", text: o.label }),
      h("div", { class: "row colour-row" }, this.#select, reset),
      h("div", { class: "colour-preview" }, this.#preview.light, this.#preview.dark),
      this.#custom,
      o.help !== undefined ? h("small", { text: o.help }) : null);
    this.show(o.defaultOption);
  }

  /** Shows a stored value. */
  show(value: ColourValue): void {
    this.#value = value;
    const custom = typeof value === "object";
    this.#select.value = custom ? "custom" : value;
    this.#custom.hidden = !custom;
    if (custom) {
      this.#mode.value = value.mode;
      this.#simple.hidden = value.mode !== "simple";
      this.#advanced.hidden = value.mode !== "advanced";
      if (value.mode === "simple") {
        this.#set("h", value.h);
        this.#set("s", value.s);
      } else {
        for (const scheme of ["light", "dark"] as const) {
          const x: Hsb = value[scheme];
          this.#set(scheme + "-h", x.h);
          this.#set(scheme + "-s", x.s);
          this.#set(scheme + "-b", x.b);
        }
      }
    }
    this.#draw(value);
  }

  #previewBox(scheme: Scheme): HTMLElement {
    const box = h("div", { class: "colour-sample colour-sample-" + scheme, "aria-hidden": "true" },
      h("span", { class: "colour-sample-mode", text: scheme === "light" ? "Light" : "Dark" }),
      h("span", { class: "colour-sample-swatch" }),
      h("span", { class: "colour-sample-text", text: "Sample text" }));
    const bg = BACKGROUND[scheme];
    box.style.backgroundColor = hex(bg);
    box.style.color = TEXT[scheme];
    return box;
  }

  #slider(key: string, label: string, max: number): HTMLElement {
    const input = h("input", { type: "range", min: "0", max: String(max), step: "1", id: this.#o.id + "-" + key });
    const out = h("span", { class: "small num colour-num" });
    input.addEventListener("input", () => {
      out.textContent = input.value;
      this.#draw(this.#colour());
    });
    input.addEventListener("change", () => this.#commit(this.#colour()));
    this.#sliders.set(key, input);
    return h("label", { class: "colour-slider" }, h("span", { class: "small", text: label }), input, out);
  }

  #set(key: string, v: number): void {
    const input = this.#sliders.get(key);
    if (input === undefined) return;
    input.value = String(v);
    const out = input.nextElementSibling;
    if (out !== null) out.textContent = String(v);
  }

  #num(key: string): number {
    return Number(this.#sliders.get(key)?.value ?? "0") | 0;
  }

  /** The colour the sliders hold now (in the mode shown). */
  #colour(): ColourPref {
    if (this.#mode.value === "advanced" && typeof this.#value === "object" && this.#value.mode === "advanced") {
      const hsb = (scheme: Scheme): Hsb => ({ h: this.#num(scheme + "-h"), s: this.#num(scheme + "-s"), b: this.#num(scheme + "-b") });
      return { mode: "advanced", light: hsb("light"), dark: hsb("dark") };
    }
    if (typeof this.#value === "object" && this.#value.mode === "advanced") return this.#value;
    return { mode: "simple", h: this.#num("h"), s: this.#num("s") };
  }

  #draw(value: ColourValue): void {
    for (const scheme of ["light", "dark"] as const) {
      const c = typeof value === "object" ? hex(colourRgb(value, scheme)) : this.#o.optionHex(value, scheme) ?? TEXT[scheme];
      const box = this.#preview[scheme];
      const sw = box.querySelector<HTMLElement>(".colour-sample-swatch");
      const text = box.querySelector<HTMLElement>(".colour-sample-text");
      if (sw !== null) sw.style.backgroundColor = c;
      if (text !== null) text.style.color = c;
      const warning = typeof value === "object" && value.mode === "advanced" ? contrastWarning(value, scheme) : undefined;
      this.#warnings[scheme].textContent = warning ?? "";
      this.#warnings[scheme].hidden = warning === undefined;
    }
  }

  #commit(value: ColourValue): void {
    this.show(value);
    this.#o.save(value);
  }
}
