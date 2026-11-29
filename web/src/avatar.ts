// Profile pictures where the person icon was (docs/ui.md#profile-pictures): the header's account
// button, the mobile Account tab and the room's people list. A picture is an <img> cropped to a
// circle; without one (or when it fails to load) the "no picture" placeholder, the one place to swap
// in the placeholder graphics later: `avatar-none` plus `avatar-none-user` or `avatar-none-guest` (guests
// get their own placeholder), both today's 👤 for now.

/** Whose picture: a user or guest, with the picture's URL when they have one. */
export interface AvatarOwner {
  kind: "user" | "guest";
  id: string;
  avatarUrl?: string;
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

/** The "no picture" placeholder: the same look for every place, a class per kind of person. */
export function avatarPlaceholder(kind: "user" | "guest", className: string): HTMLElement {
  const span = document.createElement("span");
  span.className = className + " avatar avatar-none avatar-none-" + kind;
  span.setAttribute("aria-hidden", "true");
  span.textContent = "👤";
  return span;
}

/**
 * `owner`'s picture as an element with `className` (the place's size): a circular <img> (`alt=""`:
 * the name is beside it), or the placeholder without a picture or when it fails to load.
 */
export function avatarElement(owner: AvatarOwner, className: string): HTMLElement {
  const url = avatarUrlOf(owner);
  if (url === undefined) return avatarPlaceholder(owner.kind, className);
  const img = document.createElement("img");
  img.className = className + " avatar avatar-img";
  img.alt = "";
  img.setAttribute("loading", "lazy");
  img.setAttribute("aria-hidden", "true");
  img.addEventListener("error", () => {
    if (img.isConnected) img.replaceWith(avatarPlaceholder(owner.kind, className));
  }, { once: true });
  img.src = url;
  return img;
}
