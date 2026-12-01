// The playing song's title in the accent colour (docs/ui.md, Accent colour): every list that shows songs
// (library views and playlists, search results, the queue panels, Recents, Earlier, the mobile panes)
// draws song titles in the text colour, and the title of the song playing for this user in the accent.
//
// DOM-free: list code tags each title link with songTitleAttrs() (the item, and in the queue panels the
// entry), and the frame puts playingCss() of the current entry into one <style> element whenever the
// room state changes. So the rows don't have to be drawn again when the song changes, and lists drawn
// later (a library view opened afterwards) are marked too.

/** What plays for this user: the current entry of the room this window plays (or the alone play). */
export interface PlayingSong {
  itemId: string;
  entryId: string;
}

/** The class every song title link in a list carries (main.css: the text colour). */
export const SONG_TITLE_CLASS = "song-title";

/**
 * The playing song from the room's current entry; none when nothing plays, the window is in no room,
 * or the room stopped playing here (kicked).
 */
export function playingSong(current: { entryId: string; item: { id: string } } | undefined,
                            stopped: boolean): PlayingSong | undefined {
  if (current === undefined || stopped) return undefined;
  return { itemId: current.item.id, entryId: current.entryId };
}

/**
 * A song title's attributes: its class, the item, and in the queue panels (`entryId` given) the queue
 * entry, so only the current entry's row is marked there, not a later request of the same item.
 * Elsewhere (no entry) every row of the playing item is marked.
 */
export function songTitleAttrs(itemId: string, entryId?: string): Record<string, string> {
  const attrs: Record<string, string> = { class: SONG_TITLE_CLASS, "data-song": itemId };
  if (entryId !== undefined) attrs["data-song-entry"] = entryId;
  return attrs;
}

/** `s` as a quoted CSS string (attribute selector value). */
export function cssString(s: string): string {
  let out = "\"";
  for (const ch of s) {
    const code = ch.codePointAt(0) ?? 0;
    if (ch === "\"" || ch === "\\") out += "\\" + ch;
    else if (code < 0x20 || code === 0x7f) out += "\\" + code.toString(16) + " ";
    else out += ch;
  }
  return out + "\"";
}

/**
 * The style sheet text that colours the playing song's titles in the accent (empty when nothing plays).
 * Both selectors are as specific as main.css's song title rules plus one, so they win over them and over
 * the :link / :visited / :hover colours.
 */
export function playingCss(p: PlayingSong | undefined): string {
  if (p === undefined) return "";
  const cls = "a." + SONG_TITLE_CLASS;
  return cls + "[data-song=" + cssString(p.itemId) + "]:not([data-song-entry]),\n"
    + cls + "[data-song][data-song-entry=" + cssString(p.entryId) + "] {\n  color: var(--accent);\n}\n";
}
