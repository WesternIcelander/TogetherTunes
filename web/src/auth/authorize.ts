// The app login's consent page (/authorize, a standalone page: docs/ui.md#login-pages; docs/auth.md#app-login, docs/ui.md#app-login-consent).
// A desktop or mobile app opens it in the system browser with an OAuth authorization request
// (authorization code + PKCE). The server checks the request (GET /api/oauth/authorize-check): an
// invalid one shows an error page and never redirects; not signed in → the login page, then back
// here; signed in → "Allow the TogetherTunes app on <device> to use your account?" with the account,
// Allow / Deny and "Not you? Log out". Allow and Deny post the decision (POST /api/oauth/authorize)
// and follow the redirect back to the app that the server answers with.
//
// Part of the app login flow: keeps the iOS 15 / Safari 15.0 syntax baseline (docs/apps.md#when-the-app-ships).
import { api, ApiError } from "../api.js";
import { avatarElement } from "../avatar.js";
import {
  authorizeBody, authorizeCheckPath, authorizeErrorText, consentQuestion, doneText,
} from "../applogin.js";
import { LOGIN_PAGE, PASSWORD_PAGE, withNext } from "../loginflow.js";
import { element, message, onReady } from "./page.js";

interface Check {
  clientId: string;
  deviceName: string;
  redirectUri: string;
  signedIn: boolean;
  account?: { id: string; username: string; name: string; mustChangePassword: boolean; avatarUrl?: string };
}

function showError(text: string): void {
  element("authorize-status").hidden = true;
  element("authorize-consent").hidden = true;
  const box = element("authorize-error");
  element("authorize-error-text").textContent = text;
  box.hidden = false;
}

async function start(): Promise<void> {
  const status = element<HTMLParagraphElement>("authorize-status");
  const search = location.search;
  const here = location.pathname + search;
  let check: Check;
  try {
    check = await api<Check>("GET", authorizeCheckPath(search));
  } catch (e) {
    showError(e instanceof ApiError ? authorizeErrorText(e.code) : message(e));
    return;
  }
  const account = check.account;
  if (!check.signedIn || account === undefined) {
    // Guests and anonymous visitors log in (or register) first, then come back here.
    location.replace(withNext(LOGIN_PAGE, here));
    return;
  }
  if (account.mustChangePassword) {
    location.replace(withNext(PASSWORD_PAGE, here));
    return;
  }

  element("authorize-question").textContent = consentQuestion(check.deviceName);
  element("authorize-avatar").replaceChildren(avatarElement({
    kind: "user", id: account.id, name: account.name, avatarUrl: account.avatarUrl,
  }, "authorize-avatar-img"));
  element("authorize-name").textContent = account.name;
  element("authorize-username").textContent = account.username;
  status.hidden = true;
  element("authorize-consent").hidden = false;

  const allow = element<HTMLButtonElement>("authorize-allow");
  const deny = element<HTMLButtonElement>("authorize-deny");
  const logoutButton = element<HTMLButtonElement>("authorize-logout");
  const error = element<HTMLParagraphElement>("authorize-decision-error");
  const decide = (decision: "allow" | "deny"): void => {
    allow.disabled = true;
    deny.disabled = true;
    error.textContent = "";
    api<{ redirect: string }>("POST", "/api/oauth/authorize", authorizeBody(search, decision)).then((r) => {
      element("authorize-consent").hidden = true;
      const done = element("authorize-done");
      done.textContent = doneText(decision === "allow");
      done.hidden = false;
      location.assign(r.redirect);
    }).catch((e: unknown) => {
      allow.disabled = false;
      deny.disabled = false;
      if (e instanceof ApiError && e.status === 400) {
        showError(authorizeErrorText(e.code));
        return;
      }
      error.textContent = message(e);
    });
  };
  allow.addEventListener("click", () => decide("allow"));
  deny.addEventListener("click", () => decide("deny"));
  // "Not you? Log out": logs out and goes to the login page, which comes back here.
  logoutButton.addEventListener("click", () => {
    logoutButton.disabled = true;
    api("POST", "/api/auth/logout").then(() => {
      location.assign(withNext(LOGIN_PAGE, here));
    }).catch((e: unknown) => {
      logoutButton.disabled = false;
      error.textContent = message(e);
    });
  });
}

onReady(start);
