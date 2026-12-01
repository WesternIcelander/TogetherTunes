// The accent colour, heart colours and logo style (user settings → Preferences, docs/ui.md#user-settings,
// docs/api.md#user-settings). Pure logic (no DOM): colour conversions, contrast, how a simple colour gets its
// lightness in each scheme, and the custom properties and attributes a set of preferences gives the page
// (applied by appearanceclient.ts, mirrored for index.html's head script). Tested by colour.test.mjs.
//
// A colour preference is either
// - simple: hue (0–359) and saturation (0–100, HSL). Each scheme gets its own lightness: starting at 50
//   (the most vivid), the lightness moves away from that scheme's background, one step at a time, until text
//   in that colour reaches 4.5:1 against it. So yellows and cyans get darker on light, blues lighter on dark.
// - advanced: hue, saturation and brightness (HSB/HSV, 0–359 / 0–100 / 0–100) for light and for dark, used as
//   given; the settings warn (never block) when one falls below 4.5:1.
// The apps compute the same colours: the constants and steps here are documented in docs/api.md.
//
// Safari 15 baseline: everything is computed here and set as custom properties per scheme (--tt-…-l and
// --tt-…-d); main.css's light and dark blocks pick between them, so switching scheme needs no script.

export type Scheme = "light" | "dark";
export type Rgb = readonly [number, number, number];

export interface Hsb { h: number; s: number; b: number }
export interface Hsl { h: number; s: number; l: number }

export type ColourPref =
  | { mode: "simple"; h: number; s: number }
  | { mode: "advanced"; light: Hsb; dark: Hsb };

export type AccentPref = "default" | ColourPref;
export type HeartOption = "text" | "pink" | "accent";
export type HeartPref = HeartOption | ColourPref;
export type LogoPref = "default" | "flat";

/** The backgrounds text is measured against: white, and the lighter of the browsers' dark canvases (Firefox's). */
export const BACKGROUND: Readonly<Record<Scheme, Rgb>> = { light: [255, 255, 255], dark: [0x1c, 0x1b, 0x22] };
/** The contrast text in a colour must reach (WCAG AA for normal text). */
export const MIN_CONTRAST = 4.5;
/** The default accent: today's link colours. */
export const DEFAULT_ACCENT: Readonly<Record<Scheme, string>> = { light: "#0b57d0", dark: "#8ab4f8" };
/** The pink of the liked heart. */
export const PINK = "#d81b60";

export const HEART_OPTIONS: readonly [HeartOption | "custom", string][] = [
  ["text", "Text colour"],
  ["pink", "Pink"],
  ["accent", "Match accent"],
  ["custom", "Custom"],
];

export const LOGO_OPTIONS: readonly [LogoPref, string][] = [
  ["default", "Colour logo"],
  ["flat", "Flat logo in the accent colour"],
];

/** Preset swatches (simple colours) offered next to the sliders. */
export const SWATCHES: readonly ColourPref[] = [0, 25, 48, 130, 175, 215, 265, 300, 335]
  .map((h) => ({ mode: "simple" as const, h, s: 85 }));

// ------------------------------------------------------------------ parsing (the server's shapes)

function whole(v: unknown, max: number): number | undefined {
  return typeof v === "number" && Number.isInteger(v) && v >= 0 && v <= max ? v : undefined;
}

function keyCount(o: object): number {
  return Object.keys(o).length;
}

function parseHsb(v: unknown): Hsb | undefined {
  if (typeof v !== "object" || v === null || Array.isArray(v) || keyCount(v) !== 3) return undefined;
  const r = v as Record<string, unknown>;
  const h = whole(r["h"], 359);
  const s = whole(r["s"], 100);
  const b = whole(r["b"], 100);
  return h === undefined || s === undefined || b === undefined ? undefined : { h, s, b };
}

/** A colour in its canonical form (fixed key order), or undefined when `v` isn't one. */
export function parseColour(v: unknown): ColourPref | undefined {
  if (typeof v !== "object" || v === null || Array.isArray(v) || keyCount(v) !== 3) return undefined;
  const r = v as Record<string, unknown>;
  if (r["mode"] === "simple") {
    const h = whole(r["h"], 359);
    const s = whole(r["s"], 100);
    return h === undefined || s === undefined ? undefined : { mode: "simple", h, s };
  }
  if (r["mode"] === "advanced") {
    const light = parseHsb(r["light"]);
    const dark = parseHsb(r["dark"]);
    return light === undefined || dark === undefined ? undefined : { mode: "advanced", light, dark };
  }
  return undefined;
}

export function parseAccent(v: unknown): AccentPref {
  return parseColour(v) ?? "default";
}

export function parseHeart(v: unknown, fallback: HeartOption): HeartPref {
  if (v === "text" || v === "pink" || v === "accent") return v;
  return parseColour(v) ?? fallback;
}

export function parseLogo(v: unknown): LogoPref {
  return v === "flat" ? "flat" : "default";
}

/** Whether two preference values are the same (colours compared by value). */
export function samePref(a: unknown, b: unknown): boolean {
  return a === b || (typeof a === "object" && typeof b === "object" && JSON.stringify(a) === JSON.stringify(b));
}

// ------------------------------------------------------------------ conversions

const clamp = (x: number, lo: number, hi: number): number => Math.min(hi, Math.max(lo, x));
const channel = (x: number): number => clamp(Math.round(x * 255), 0, 255);

/** HSB (HSV; h 0–360, s and b 0–100) → sRGB, channels rounded to 0–255. */
export function hsbToRgb(h: number, s: number, b: number): Rgb {
  const sv = s / 100;
  const v = b / 100;
  const f = (n: number): number => {
    const k = (n + h / 60) % 6;
    return v - v * sv * Math.max(0, Math.min(k, 4 - k, 1));
  };
  return [channel(f(5)), channel(f(3)), channel(f(1))];
}

/** HSL (h 0–360, s and l 0–100) → sRGB, channels rounded to 0–255. */
export function hslToRgb(h: number, s: number, l: number): Rgb {
  const sl = s / 100;
  const ll = l / 100;
  const a = sl * Math.min(ll, 1 - ll);
  const f = (n: number): number => {
    const k = (n + h / 30) % 12;
    return ll - a * Math.max(-1, Math.min(k - 3, 9 - k, 1));
  };
  return [channel(f(0)), channel(f(8)), channel(f(4))];
}

/** sRGB → HSL (unrounded; h 0–360, s and l 0–100). */
export function rgbToHsl(rgb: Rgb): Hsl {
  const r = rgb[0] / 255;
  const g = rgb[1] / 255;
  const b = rgb[2] / 255;
  const max = Math.max(r, g, b);
  const min = Math.min(r, g, b);
  const l = (max + min) / 2;
  const d = max - min;
  let h = 0;
  if (d > 0) {
    if (max === r) h = ((g - b) / d) % 6;
    else if (max === g) h = (b - r) / d + 2;
    else h = (r - g) / d + 4;
    h *= 60;
    if (h < 0) h += 360;
  }
  const s = d === 0 ? 0 : d / (1 - Math.abs(2 * l - 1));
  return { h, s: s * 100, l: l * 100 };
}

/** HSL → HSB, rounded to whole numbers (hue 0–359), the form the advanced picker holds. */
export function hslToHsb(c: Hsl): Hsb {
  const s = c.s / 100;
  const l = c.l / 100;
  const b = l + s * Math.min(l, 1 - l);
  const sb = b === 0 ? 0 : 2 * (1 - l / b);
  return { h: Math.round(c.h) % 360, s: Math.round(sb * 100), b: Math.round(b * 100) };
}

/** HSB → HSL (unrounded). */
export function hsbToHsl(c: Hsb): Hsl {
  const s = c.s / 100;
  const b = c.b / 100;
  const l = b * (1 - s / 2);
  const sl = l === 0 || l === 1 ? 0 : (b - l) / Math.min(l, 1 - l);
  return { h: c.h, s: sl * 100, l: l * 100 };
}

export function hex(rgb: Rgb): string {
  return "#" + rgb.map((c) => c.toString(16).padStart(2, "0")).join("");
}

/** "#rrggbb" → sRGB (undefined when it isn't one). */
export function parseHex(s: string): Rgb | undefined {
  const m = /^#([0-9a-fA-F]{2})([0-9a-fA-F]{2})([0-9a-fA-F]{2})$/.exec(s);
  return m === null ? undefined : [parseInt(m[1] ?? "0", 16), parseInt(m[2] ?? "0", 16), parseInt(m[3] ?? "0", 16)];
}

/** A simple colour with the hue and saturation of `hexLight` (where the custom picker starts). */
export function simpleFromHex(hexLight: string): ColourPref {
  const hsl = rgbToHsl(parseHex(hexLight) ?? [0, 0, 0]);
  return { mode: "simple", h: Math.round(hsl.h) % 360, s: Math.round(hsl.s) };
}

export function rgba(rgb: Rgb, alpha: number): string {
  return "rgba(" + rgb[0] + ", " + rgb[1] + ", " + rgb[2] + ", " + alpha + ")";
}

/** WCAG relative luminance of an sRGB colour. */
export function luminance(rgb: Rgb): number {
  const lin = (c: number): number => {
    const v = c / 255;
    return v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
  };
  return 0.2126 * lin(rgb[0]) + 0.7152 * lin(rgb[1]) + 0.0722 * lin(rgb[2]);
}

/** WCAG contrast ratio (1–21). */
export function contrast(a: Rgb, b: Rgb): number {
  const la = luminance(a);
  const lb = luminance(b);
  return (Math.max(la, lb) + 0.05) / (Math.min(la, lb) + 0.05);
}

// ------------------------------------------------------------------ the colour of a preference in a scheme

/**
 * The whole lightness, starting at `start` and moving one step at a time away from the scheme's background
 * (darker on light, lighter on dark), at which hsl(h, s, l) reaches MIN_CONTRAST against it; `start` itself
 * when it already does. Always ends: black on white and white on the dark background pass.
 */
export function readableLightness(h: number, s: number, start: number, scheme: Scheme): number {
  const bg = BACKGROUND[scheme];
  const step = scheme === "light" ? -1 : 1;
  let l = clamp(Math.round(start), 0, 100);
  while (l > 0 && l < 100 && contrast(hslToRgb(h, s, l), bg) < MIN_CONTRAST) l += step;
  return l;
}

/** A simple colour in a scheme, as HSL (lightness from readableLightness, starting at 50). */
export function simpleHsl(h: number, s: number, scheme: Scheme): Hsl {
  return { h, s, l: readableLightness(h, s, 50, scheme) };
}

/** The sRGB a colour preference gives in a scheme. */
export function colourRgb(c: ColourPref, scheme: Scheme): Rgb {
  if (c.mode === "simple") {
    const x = simpleHsl(c.h, c.s, scheme);
    return hslToRgb(x.h, x.s, x.l);
  }
  const x = c[scheme];
  return hsbToRgb(x.h, x.s, x.b);
}

/** The contrast of a colour against a scheme's background. */
export function colourContrast(c: ColourPref, scheme: Scheme): number {
  return contrast(colourRgb(c, scheme), BACKGROUND[scheme]);
}

/** The same colour as an advanced one (simple → the derived values of each scheme). */
export function toAdvanced(c: ColourPref): ColourPref {
  if (c.mode === "advanced") return c;
  return { mode: "advanced", light: hslToHsb(simpleHsl(c.h, c.s, "light")), dark: hslToHsb(simpleHsl(c.h, c.s, "dark")) };
}

/** An advanced colour as a simple one: the light scheme's hue and (HSL) saturation. */
export function toSimple(c: ColourPref): ColourPref {
  if (c.mode === "simple") return c;
  const hsl = hsbToHsl(c.light);
  return { mode: "simple", h: c.light.h, s: Math.round(hsl.s) };
}

// ------------------------------------------------------------------ what the page sets

/** The appearance preferences (a subset of prefs.ts's Prefs). */
export interface AppearancePrefs {
  accent: AccentPref;
  heartLiked: HeartPref;
  heartUnliked: HeartPref;
  logo: LogoPref;
}

/**
 * What a set of preferences gives the page: custom properties on <html> (each `--tt-…-l` for light and
 * `--tt-…-d` for dark) and attributes on <html>. Anything left out is main.css's default (today's look).
 */
export interface Appearance {
  vars: Record<string, string>;
  attrs: Record<string, string>;
}

/** Every custom property and attribute `appearance` may set (so a change can clear the old ones). */
export const APPEARANCE_VARS: readonly string[] = ["accent", "link-hover", "link-visited", "accent-a12", "accent-a45",
  "heart-on", "heart-off"].reduce<string[]>((all, n) => all.concat(["--tt-" + n + "-l", "--tt-" + n + "-d"]), []);
export const APPEARANCE_ATTRS: readonly string[] = ["data-accent", "data-heart-on", "data-heart-off", "data-logo"];

const SCHEMES: readonly Scheme[] = ["light", "dark"];
const suffix = (scheme: Scheme): string => (scheme === "light" ? "-l" : "-d");

/** The accent's colour in a scheme (the default accent's when it is "default"). */
export function accentHex(accent: AccentPref, scheme: Scheme): string {
  return accent === "default" ? DEFAULT_ACCENT[scheme] : hex(colourRgb(accent, scheme));
}

/** A heart's colour in a scheme; undefined for "text" (the text colour). */
export function heartHex(heart: HeartPref, accent: AccentPref, scheme: Scheme): string | undefined {
  if (heart === "text") return undefined;
  if (heart === "pink") return PINK;
  if (heart === "accent") return accentHex(accent, scheme);
  return hex(colourRgb(heart, scheme));
}

export function appearance(p: AppearancePrefs): Appearance {
  const vars: Record<string, string> = {};
  const attrs: Record<string, string> = {};
  const accent = p.accent;
  if (accent !== "default") {
    attrs["data-accent"] = "custom";
    for (const scheme of SCHEMES) {
      const x = suffix(scheme);
      const rgb = colourRgb(accent, scheme);
      const hsl = rgbToHsl(rgb);
      const readable = contrast(rgb, BACKGROUND[scheme]) >= MIN_CONTRAST;
      // Hover: a little further from the background; visited: the hue turned 50° (blue → purple, as the
      // default), kept readable when the accent is.
      const hover = clamp(Math.round(hsl.l) + (scheme === "light" ? -12 : 12), 0, 100);
      const vh = (Math.round(hsl.h) + 50) % 360;
      const vl = readable ? readableLightness(vh, hsl.s, hsl.l, scheme) : Math.round(hsl.l);
      vars["--tt-accent" + x] = hex(rgb);
      vars["--tt-link-hover" + x] = hex(hslToRgb(hsl.h, hsl.s, hover));
      vars["--tt-link-visited" + x] = hex(hslToRgb(vh, hsl.s, vl));
      vars["--tt-accent-a12" + x] = rgba(rgb, 0.12);
      vars["--tt-accent-a45" + x] = rgba(rgb, 0.45);
    }
  }
  if (p.heartLiked === "text") attrs["data-heart-on"] = "text";
  else if (p.heartLiked !== "pink") {
    for (const scheme of SCHEMES) vars["--tt-heart-on" + suffix(scheme)] = heartHex(p.heartLiked, accent, scheme) ?? PINK;
  }
  if (p.heartUnliked !== "text") {
    attrs["data-heart-off"] = "custom";
    for (const scheme of SCHEMES) vars["--tt-heart-off" + suffix(scheme)] = heartHex(p.heartUnliked, accent, scheme) ?? PINK;
  }
  if (p.logo === "flat") attrs["data-logo"] = "flat";
  return { vars, attrs };
}

/** The localStorage key of the mirror (index.html's head script reads the same key). */
export const APPEARANCE_STORAGE_KEY = "tt.appearance";

/** A mirrored appearance read back: only known names and plain values; undefined when there is none. */
export function parseAppearanceMirror(raw: string | null): Appearance | undefined {
  if (raw === null) return undefined;
  let v: unknown;
  try {
    v = JSON.parse(raw);
  } catch {
    return undefined;
  }
  if (typeof v !== "object" || v === null) return undefined;
  const r = v as Record<string, unknown>;
  const out: Appearance = { vars: {}, attrs: {} };
  const pick = (src: unknown, names: readonly string[], dst: Record<string, string>): void => {
    if (typeof src !== "object" || src === null) return;
    for (const [k, val] of Object.entries(src as Record<string, unknown>)) {
      if (names.indexOf(k) >= 0 && typeof val === "string" && /^[#a-zA-Z0-9(), .]*$/.test(val)) dst[k] = val;
    }
  };
  pick(r["vars"], APPEARANCE_VARS, out.vars);
  pick(r["attrs"], APPEARANCE_ATTRS, out.attrs);
  return out;
}

/** What an element needs for `applyAppearanceTo`. */
export interface AppearanceRoot {
  style: { setProperty(name: string, value: string): void; removeProperty(name: string): unknown };
  setAttribute(name: string, value: string): void;
  removeAttribute(name: string): void;
}

/** Sets `a` on `root`, clearing whatever an earlier appearance set that `a` doesn't. */
export function applyAppearanceTo(root: AppearanceRoot, a: Appearance): void {
  for (const name of APPEARANCE_VARS) {
    const v = a.vars[name];
    if (v === undefined) root.style.removeProperty(name);
    else root.style.setProperty(name, v);
  }
  for (const name of APPEARANCE_ATTRS) {
    const v = a.attrs[name];
    if (v === undefined) root.removeAttribute(name);
    else root.setAttribute(name, v);
  }
}

/** The text colour of each scheme (the preview of the "text" heart option). */
export const TEXT_COLOUR: Readonly<Record<Scheme, string>> = { light: "#1f1f1f", dark: "#e8e8e8" };

/** "4.2:1" */
export function formatContrast(ratio: number): string {
  return (Math.floor(ratio * 10) / 10).toFixed(1) + ":1";
}

/** The warning the advanced picker shows for a scheme, or undefined when the colour is readable there. */
export function contrastWarning(c: ColourPref, scheme: Scheme): string | undefined {
  const ratio = colourContrast(c, scheme);
  if (ratio >= MIN_CONTRAST) return undefined;
  return (scheme === "light" ? "Light" : "Dark") + " mode: contrast " + formatContrast(ratio)
    + ", below 4.5:1. Text in this colour may be hard to read.";
}

/** The appearance of the defaults (nothing set). */
export const DEFAULT_APPEARANCE: Readonly<AppearancePrefs> = {
  accent: "default", heartLiked: "pink", heartUnliked: "text", logo: "default",
};
