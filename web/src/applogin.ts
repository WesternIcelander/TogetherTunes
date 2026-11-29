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
