// The login flow's rules, DOM-free (docs/ui.md#login-pages): which page comes next, how `?next=` and
// `?popup=1` travel between the login pages, and what the single-page app opens. The login pages
// (/login, /register, /password, /setup, /authorize, /link) are standalone documents, not views of
// the single-page app; the app opens /login or /register in a popup window (`?popup=1`), and a page
// in the popup reports the finished login to the app (providers.ts loginMessage) and closes.
//
// Shared by the login pages (web/src/auth/, their own TypeScript project) and the single-page app
// (shell.ts). Part of the login flow: keeps the iOS 15 / Safari 15.0 syntax baseline (docs/apps.md#when-the-app-ships).

export const LOGIN_PAGE = "/login";
export const REGISTER_PAGE = "/register";
export const PASSWORD_PAGE = "/password";
export const SETUP_PAGE = "/setup";

/** The login pages' paths (with their old `.html` aliases), which the single-page app never shows. */
export const LOGIN_PAGE_PATHS: readonly string[] = ["/login", "/login.html", "/register", "/register.html",
  "/password", "/password.html", "/setup", "/setup.html", "/authorize", "/link"];

/**
 * The `next` query parameter of `search`, if it is a path on this site (`/…`, not `//…` or `/\…`,
 * which browsers treat as another host), otherwise `fallback`.
 */
export function nextFrom(search: string, fallback = "/"): string {
  const next = new URLSearchParams(search).get("next");
  if (next === null || !next.startsWith("/") || next.startsWith("//") || next.startsWith("/\\")) {
    return fallback;
  }
  return next;
}

/** Whether the page runs in the single-page app's login popup (`?popup=1`). */
export function isPopup(search: string): boolean {
  return new URLSearchParams(search).get("popup") === "1";
}

/** `page?next=<path>` (no `next` for `/`). */
export function withNext(page: string, next: string): string {
  return next === "/" ? page : page + "?next=" + encodeURIComponent(next);
}

/** A login page's URL, keeping `next` and the popup mode. */
export function pageUrl(page: string, next: string, popup: boolean): string {
  const params: string[] = [];
  if (popup) params.push("popup=1");
  if (next !== "/") params.push("next=" + encodeURIComponent(next));
  return params.length === 0 ? page : page + "?" + params.join("&");
}

/** Where a finished login goes: the change-password page first while the password is temporary. */
export function afterLogin(mustChangePassword: boolean, next: string, popup: boolean): string | undefined {
  return mustChangePassword ? pageUrl(PASSWORD_PAGE, next, popup) : undefined;
}

/** What the single-page app does with a click on a Log in or Register link (loginLinkTarget). */
export interface LoginLinkTarget {
  /** The page's URL for the popup window: the link's own query plus `popup=1`, and `next` (default: `current`). */
  popup: string;
  /** The page's URL in this window, when the popup is blocked: the link's query, `next` the same. */
  page: string;
}

/**
 * Whether a link (`href`, absolute or relative to `origin`) is a link to this site's login or
 * register page (`/login`, `/register` or their old `.html` names): then the single-page app opens it
 * in the login popup. Returns its popup and fallback URLs (other parameters, e.g. an invite code,
 * kept; `next` is the link's, else `current`), or undefined for any other link.
 */
export function loginLinkTarget(href: string, origin: string, current: string): LoginLinkTarget | undefined {
  let url: URL;
  try {
    url = new URL(href, origin);
  } catch {
    return undefined;
  }
  if (url.origin !== origin) return undefined;
  let page: string;
  switch (url.pathname) {
    case "/login":
    case "/login.html":
      page = LOGIN_PAGE;
      break;
    case "/register":
    case "/register.html":
      page = REGISTER_PAGE;
      break;
    default:
      return undefined;
  }
  const params = new URLSearchParams(url.search);
  params.set("next", nextFrom(url.search, current));
  params.delete("popup");
  const plain = params.toString();
  params.set("popup", "1");
  return { popup: page + "?" + params.toString(), page: page + "?" + plain };
}
