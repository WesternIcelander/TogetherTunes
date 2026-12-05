// Siggi's icons and missing-cover placeholders (web/static/img/icons/*.svg, img/cover/*.png), without
// the DOM. An icon is a span drawn in the text colour through a CSS mask (main.css `.ic` plus one
// `.ic-<name>` modifier per SVG), so it follows the theme, hover, disabled and accent colours; never an
// <img>. A missing cover is the grey square `.cover-none` plus `.cover-<kind>`, whose picture (a light
// and a dark version) main.css picks by the effective theme.

/** Every icon there is a file (and a `.ic-<name>` rule in main.css) for. */
export const ICON_NAMES = [
  "play", "pause", "stop", "prev", "next", "heart_empty", "heart_full", "speaker", "speaker_mute", "upvote",
  "delete", "skip", "more", "edit", "autoplayon", "autoplayoff", "library", "nowplaying", "room", "search",
  "device-selector",
] as const;

export type IconName = typeof ICON_NAMES[number];

/** The classes of an icon span: the shared class and its modifier. */
export function iconClass(name: IconName): string {
  return "ic ic-" + name;
}

/** The heart for a liked (or not liked) song. */
export function heartIcon(liked: boolean): IconName {
  return liked ? "heart_full" : "heart_empty";
}

/** The play button's icon: pause while playing, else play. */
export function playIcon(playing: boolean): IconName {
  return playing ? "pause" : "play";
}

/** The mute button's icon: the crossed-out speaker while muted. */
export function speakerIcon(muted: boolean): IconName {
  return muted ? "speaker_mute" : "speaker";
}

/** The autoplay dot: filled when the playlist is used for autoplay, a ring when it can be. */
export function autoplayIcon(on: boolean): IconName {
  return on ? "autoplayon" : "autoplayoff";
}

/** The missing-cover pictures there are (`img/cover/<kind>-<light|dark>.png`). */
export type CoverKind = "music" | "musicvideo" | "video";

/**
 * The missing-cover picture for a media type: songs (`audio`) → music, music videos → musicvideo,
 * shows, videos and movies → video; anything else (uncategorized), or no media type (playlists and the
 * like) → music.
 */
export function coverKind(mediaType: string | undefined): CoverKind {
  switch (mediaType) {
    case "music_video": return "musicvideo";
    case "show":
    case "movie":
    case "video": return "video";
    default: return "music";
  }
}

/** The classes a missing cover adds to its place's classes. */
export function coverNoneClass(mediaType: string | undefined): string {
  return "cover-none cover-" + coverKind(mediaType);
}
