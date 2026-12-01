// The page side of the accent colour, heart colours and logo style (colour.ts): sets the custom properties
// and attributes on <html> and mirrors them for the next page load (index.html's head script applies the
// mirror before the first paint; the server's value wins once the user's settings load).
import { APPEARANCE_STORAGE_KEY, appearance, applyAppearanceTo, type AppearancePrefs } from "./colour.js";

/** The keys of the preferences this applies. */
export const APPEARANCE_KEYS: readonly string[] = ["accent", "heartLiked", "heartUnliked", "logo"];

/**
 * Shows `p` now. `mirror`: also remember it for the next page load (the signed-in user's own value); false
 * for the defaults while nobody is signed in, which keeps the browser's mirror.
 */
export function applyAppearance(p: AppearancePrefs, mirror: boolean): void {
  const a = appearance(p);
  applyAppearanceTo(document.documentElement, a);
  if (!mirror) return;
  try {
    window.localStorage.setItem(APPEARANCE_STORAGE_KEY, JSON.stringify(a));
  } catch {
    // Storage blocked (private window, site data off): the page still works, it may flash on load.
  }
}
