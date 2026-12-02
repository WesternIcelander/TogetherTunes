// Log in and Register from the single-page app (docs/ui.md#login-pages). The login pages are
// standalone documents, so the app opens them in a popup window, right from the click (so popup
// blockers let it through); the shell does this for every plain click on a link to /login or
// /register (shell.ts). The page in the popup runs the whole login (password, register, a provider in
// the same window, a temporary password, first-run setup), then reports with the login message
// (providers.ts: same-origin postMessage, and the login BroadcastChannel) and closes; the app then
// re-identifies without a reload (nav.ts identityChanged). A blocked popup loads the login page in
// this window instead (with `?next=` back here), which stops playback.
import type { LoginLinkTarget } from "./loginflow.js";
import { LOGIN_CHANNEL, LOGIN_POPUP_FEATURES, LOGIN_POPUP_NAME, parseLoginMessage } from "./providers.js";

/**
 * Opens the login or register page in the login popup (loginflow.ts loginLinkTarget); call it
 * straight from the click. Returns false when the popup was blocked: then the page is loaded in this
 * window instead, coming back here (`next`) when done.
 */
export function openLoginPopup(target: LoginLinkTarget): boolean {
  let w: Window | null = null;
  try {
    w = window.open(target.popup, LOGIN_POPUP_NAME, LOGIN_POPUP_FEATURES);
  } catch {
    w = null;
  }
  if (w === null) {
    location.assign(target.page);
    return false;
  }
  try {
    w.focus();
  } catch {
    // Not focusable: it is in front anyway.
  }
  return true;
}

/**
 * Calls `onLogin` whenever a login popup (of this or another tab of this site) reports a finished
 * login. Each popup reports twice (postMessage and the channel); `onLogin` runs once per report.
 */
export function listenForLogins(onLogin: () => void): void {
  const seen = new Set<string>();
  const result = (data: unknown, origin: string | undefined): void => {
    const r = parseLoginMessage(data, origin, location.origin);
    if (r === undefined || !r.ok) return;
    const id = r.id ?? "";
    if (id !== "") {
      if (seen.has(id)) return;
      seen.add(id);
    }
    onLogin();
  };
  window.addEventListener("message", (ev) => result(ev.data, ev.origin));
  try {
    if (typeof BroadcastChannel !== "undefined") {
      const channel = new BroadcastChannel(LOGIN_CHANNEL);
      channel.onmessage = (ev) => result(ev.data, undefined);
    }
  } catch {
    // Safari before 15.4: postMessage only.
  }
}
