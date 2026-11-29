// Profile pictures where the person icon was (docs/ui.md#profile-pictures): the header's account
// button, the mobile Account tab and the room's people list. A picture is an <img> cropped to a
// circle; without one (or when it fails to load) the "no picture" placeholder: a circle with the first
// letter of the person's name on a colour picked by their id (avatarletter.ts; the colours are CSS
// custom properties that follow the Appearance preference). It keeps `avatar-none` plus
// `avatar-none-user` or `avatar-none-guest` (both look the same today, apart from the letter), and a
// deleted user gets a grey circle with no letter (`avatar-deleted`).

import { avatarColourIndex, avatarLetter } from "./avatarletter.js";

/** Whose picture: a user or guest, with the picture's URL when they have one. */
export interface AvatarOwner {
  kind: "user" | "guest";
  id: string;
  /** The name shown for the person (display name, else username; a guest's name): its letter shows. */
  name?: string;
  avatarUrl?: string;
  /** A deleted account: a grey circle with no letter. */
  deleted?: boolean;
}

/** The event this page sends when its own user's picture changed (detail: `{ userId, avatarUrl? }`). */
export const AVATAR_CHANGED = "tt-avatar-changed";

/** Pictures changed in this page (its own user's), until the server's data catches up. */
const overrides = new Map<string, string | null>();

/** The picture to show for `owner`: this page's own change first, then what the server sent. */
export function avatarUrlOf(owner: AvatarOwner): string | undefined {
  if (owner.kind !== "user") return undefined;
  const o = overrides.get(owner.id);
  if (o !== undefined) return o === null ? undefined : o;
  return owner.avatarUrl;
}

/** This page set or removed `userId`'s picture: shown at once everywhere in the page. */
export function avatarChanged(userId: string, avatarUrl: string | undefined): void {
  overrides.set(userId, avatarUrl ?? null);
  if (typeof window !== "undefined") {
    window.dispatchEvent(new CustomEvent(AVATAR_CHANGED, { detail: { userId, avatarUrl } }));
  }
}

/**
 * The "no picture" placeholder: a circle with the first letter of `owner.name`, its colour picked by
 * `owner.id`, sized by `className` (the place); a class per kind of person; `aria-hidden` (the name is
 * beside it).
 */
export function avatarPlaceholder(owner: AvatarOwner, className: string): HTMLElement {
  const span = document.createElement("span");
  span.setAttribute("aria-hidden", "true");
  const base = className + " avatar avatar-none avatar-none-" + owner.kind;
  if (owner.deleted === true) {
    span.className = base + " avatar-deleted";
    return span;
  }
  span.className = base + " avatar-letter avatar-c" + avatarColourIndex(owner.id);
  span.textContent = avatarLetter(owner.name);
  return span;
}

/**
 * `owner`'s picture as an element with `className` (the place's size): a circular <img> (`alt=""`:
 * the name is beside it), or the placeholder without a picture or when it fails to load.
 */
export function avatarElement(owner: AvatarOwner, className: string): HTMLElement {
  const url = avatarUrlOf(owner);
  if (url === undefined || owner.deleted === true) return avatarPlaceholder(owner, className);
  const img = document.createElement("img");
  img.className = className + " avatar avatar-img";
  img.alt = "";
  img.setAttribute("loading", "lazy");
  img.setAttribute("aria-hidden", "true");
  img.addEventListener("error", () => {
    if (img.isConnected) img.replaceWith(avatarPlaceholder(owner, className));
  }, { once: true });
  img.src = url;
  return img;
}
