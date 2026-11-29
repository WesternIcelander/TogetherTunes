// Letter avatars (docs/ui.md#profile-pictures), the DOM-free part: a person without a picture shows a
// circle with the first letter of their name, its colour picked from a small palette by a stable hash
// of their id. The palette's light and dark values are CSS custom properties in main.css
// (`--avatar-0` … and `--avatar-letter`, redefined for the dark scheme); they are repeated here so the
// tests can check the contrast and that main.css matches.

/** The palette: the circle colours for the light and the dark scheme, and the letter colour of each. */
export const AVATAR_PALETTE = {
  light: ["#c62828", "#b23c00", "#2e7d32", "#00796b", "#1565c0", "#3949ab", "#7b1fa2", "#ad1457", "#6d4c41"],
  dark: ["#ef9a9a", "#ffb74d", "#a5d6a7", "#80cbc4", "#90caf9", "#9fa8da", "#ce93d8", "#f48fb1", "#bcaaa4"],
  letterLight: "#ffffff",
  letterDark: "#121212",
  /** A deleted user's circle (no letter). */
  deletedLight: "#bdbdbd",
  deletedDark: "#5f5f5f",
} as const;

export const AVATAR_COLOURS = AVATAR_PALETTE.light.length;

/** What `Intl.Segmenter` offers (not in the ES2021 lib; Safari 14.1+, Chrome 87+, Firefox 125+). */
interface Segmenter {
  segment(text: string): Iterable<{ segment: string }>;
}
type SegmenterCtor = new (locale?: string, options?: { granularity: "grapheme" }) => Segmenter;

const LETTER_OR_DIGIT = /^[\p{L}\p{N}]/u;
const MARK = /^\p{M}$/u;
/** Keycap (1️⃣) and emoji-presentation sequences start with a digit but are emoji. */
const EMOJI_PARTS = /[⃣️]/;

function segmenter(): Segmenter | undefined {
  const ctor = (Intl as unknown as { Segmenter?: SegmenterCtor }).Segmenter;
  if (typeof ctor !== "function") return undefined;
  try {
    return new ctor(undefined, { granularity: "grapheme" });
  } catch {
    return undefined;
  }
}

/** The graphemes of `name`: `Intl.Segmenter` where available, else code points with their marks. */
function graphemes(name: string, useSegmenter: boolean): string[] {
  const seg = useSegmenter ? segmenter() : undefined;
  if (seg !== undefined) return Array.from(seg.segment(name), (s) => s.segment);
  const out: string[] = [];
  for (const cp of Array.from(name)) {
    if (out.length > 0 && MARK.test(cp)) out[out.length - 1] += cp;
    else out.push(cp);
  }
  return out;
}

/**
 * The letter shown for `name`: its first grapheme that is a letter or digit (skipping spaces,
 * punctuation and emoji), upper-cased with the locale-independent rules (kept as it is when that
 * would make it longer, e.g. ß), or `?` when there is none.
 */
export function avatarLetter(name: string | undefined, useSegmenter = true): string {
  for (const g of graphemes(name ?? "", useSegmenter)) {
    if (!LETTER_OR_DIGIT.test(g) || EMOJI_PARTS.test(g)) continue;
    const nfc = g.normalize("NFC");
    const upper = nfc.toUpperCase().normalize("NFC");
    return Array.from(upper).length > Array.from(nfc).length ? nfc : upper;
  }
  return "?";
}

/** A stable hash (FNV-1a, 32 bit) of `id`. */
export function idHash(id: string): number {
  let h = 0x811c9dc5;
  for (let i = 0; i < id.length; i++) {
    h ^= id.charCodeAt(i);
    h = Math.imul(h, 0x01000193) >>> 0;
  }
  return h >>> 0;
}

/** The palette index for the person with `id` (the same id always gets the same colour). */
export function avatarColourIndex(id: string): number {
  return idHash(id) % AVATAR_COLOURS;
}

/** The relative luminance of a `#rrggbb` colour (WCAG 2). */
export function luminance(hex: string): number {
  const c = (i: number): number => {
    const v = parseInt(hex.slice(1 + 2 * i, 3 + 2 * i), 16) / 255;
    return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
  };
  return 0.2126 * c(0) + 0.7152 * c(1) + 0.0722 * c(2);
}

/** The WCAG contrast ratio of two `#rrggbb` colours. */
export function contrast(a: string, b: string): number {
  const la = luminance(a);
  const lb = luminance(b);
  return (Math.max(la, lb) + 0.05) / (Math.min(la, lb) + 0.05);
}
