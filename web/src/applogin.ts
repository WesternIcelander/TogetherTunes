// The app login's consent view (/authorize, docs/auth.md#app-login), DOM-free: the requests it
// makes, the texts it shows, and how Settings -> Sessions names an app login. The server validates
// everything (GET /api/oauth/authorize-check, POST /api/oauth/authorize); nothing here decides
// whether a request is allowed.
//
// This module is part of the app login flow, which keeps the iOS 15 / Safari 15.0 syntax baseline
// even after the web UI drops it (docs/apps.md#when-the-app-ships).

/** The `/authorize` parameters the page passes on (the rest of the query is ignored). */
export const AUTHORIZE_PARAMS: readonly string[] = ["response_type", "client_id", "redirect_uri", "code_challenge",
  "code_challenge_method", "state", "device_name"];

/** `GET /api/oauth/authorize-check` for this `/authorize` query (`location.search`, with or without `?`). */
export function authorizeCheckPath(search: string): string {
  const q = search.charAt(0) === "?" ? search.slice(1) : search;
  return "/api/oauth/authorize-check" + (q === "" ? "" : "?" + q);
}

/** The body of `POST /api/oauth/authorize`: the query's parameters (as sent) plus the decision. */
export function authorizeBody(search: string, decision: "allow" | "deny"): Record<string, string> {
  const params = new URLSearchParams(search);
  const body: Record<string, string> = {};
  for (const name of AUTHORIZE_PARAMS) {
    const v = params.get(name);
    if (v !== null) body[name] = v;
  }
  body["decision"] = decision;
  return body;
}

/** The error page's text for the check's error code (a request the server refused). */
export function authorizeErrorText(code: string): string {
  switch (code) {
    case "unsupported_response_type":
    case "invalid_client":
      return "This login request didn't come from a TogetherTunes app.";
    case "invalid_redirect_uri":
      return "This login request asks to return to an address that isn't allowed.";
    case "invalid_code_challenge":
    case "unsupported_challenge_method":
    case "invalid_state":
      return "This login request is incomplete or malformed.";
    case "invalid_device_name":
      return "The device name in this login request isn't valid.";
    case "network_error":
      return "Could not reach the server. Check your connection and reload this page.";
    default:
      return "This login request can't be used.";
  }
}

/** The consent question. */
export function consentQuestion(deviceName: string): string {
  return "Allow the TogetherTunes app on “" + deviceName + "” to use your account?";
}

/** The line shown once the browser was sent back to the app. */
export function doneText(allowed: boolean): string {
  return allowed ? "Done. You can return to the app now." : "Denied. You can return to the app now.";
}

/** A session as `GET /api/me/sessions` lists it (the fields used here). */
export interface SessionLike {
  kind: string;
  app?: boolean;
  label?: string;
}

/** The Device column of Settings -> Sessions: "App: <device name>" for an app login, else `browserName`. */
export function sessionDevice(s: SessionLike, browserName: string): string {
  if (s.app === true) return "App: " + (s.label !== undefined && s.label !== "" ? s.label : "TogetherTunes app");
  return browserName;
}

/** The Kind column of Settings -> Sessions. */
export function sessionKind(s: SessionLike): string {
  if (s.app === true) return "App";
  return s.kind === "bearer" ? "Token" : "Browser";
}

// ------------------------------------------------------------------ the /link view (device code)

/** The user code's characters (docs/auth.md#app-login "Device code"). */
export const USER_CODE_ALPHABET = "BCDFGHJKLMNPQRSTVWXZ";

/**
 * A user code as typed, normalized like the server does: dashes and spaces removed, upper case;
 * `null` unless that leaves 8 characters of the alphabet. Only for the page's own hints: the server
 * decides.
 */
export function normalizeUserCode(entered: string): string | null {
  const s = entered.replace(/[-\s]/g, "").toUpperCase();
  if (s.length !== 8) return null;
  for (let i = 0; i < s.length; i++) {
    if (USER_CODE_ALPHABET.indexOf(s.charAt(i)) < 0) return null;
  }
  return s;
}

/** A user code for display: `BCDFGHJK` (or as typed) → `BCDF-GHJK`; anything else as given. */
export function formatUserCode(entered: string): string {
  const n = normalizeUserCode(entered);
  return n === null ? entered : n.slice(0, 4) + "-" + n.slice(4);
}

/** The code the field starts with: `?code=` of the `/link` query (formatted), or "". */
export function linkCodeFromSearch(search: string): string {
  const code = new URLSearchParams(search).get("code");
  return code === null ? "" : formatUserCode(code.trim()).slice(0, 32);
}

/** The text for an error of `POST /api/oauth/device/lookup` or `…/approve`. */
export function linkErrorText(code: string): string {
  switch (code) {
    case "invalid_user_code":
      return "This code is wrong or has expired. Check it, or start again on your device.";
    case "rate_limited":
      return "Too many wrong codes. Wait a few minutes and try again.";
    case "network_error":
      return "Could not reach the server. Check your connection and try again.";
    default:
      return "Something went wrong. Try again.";
  }
}

/** The line shown once the user allowed or denied a device. */
export function linkDoneText(allowed: boolean, deviceName: string): string {
  return allowed
    ? "Done. The TogetherTunes app on “" + deviceName + "” is signed in. You can close this page."
    : "Denied. The app on “" + deviceName + "” was not signed in.";
}
