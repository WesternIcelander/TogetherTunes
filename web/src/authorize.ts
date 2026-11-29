// The app login's consent view (/authorize, docs/auth.md#app-login, docs/ui.md#app-login-consent).
// A desktop or mobile app opens it in the system browser with an OAuth authorization request
// (authorization code + PKCE). The server checks the request (GET /api/oauth/authorize-check): an
// invalid one shows an error page and never redirects; not signed in → the login view, then back
// here; signed in → "Allow the TogetherTunes app on <device> to use your account?" with the account,
// Allow / Deny and "Not you? Log out". Allow and Deny post the decision (POST /api/oauth/authorize)
// and follow the redirect back to the app that the server answers with.
//
// Part of the app login flow: keeps the iOS 15 / Safari 15.0 syntax baseline (docs/apps.md#when-the-app-ships).
import { api, ApiError } from "./api.js";
import { avatarElement } from "./avatar.js";
import {
  authorizeBody, authorizeCheckPath, authorizeErrorText, consentQuestion, doneText,
} from "./applogin.js";
import { LOGIN_PAGE, message, onReady, PASSWORD_PAGE, renderNav, withNext, type Me, type MeUser } from "./session.js";
import { navigate, viewScope } from "./nav.js";

/** This view's start (before any await): its signal, and its elements only. */
const VIEW = viewScope(import.meta.url);
const element = VIEW.element;

interface Check {
  clientId: string;
  deviceName: string;
  redirectUri: string;
  signedIn: boolean;
  account?: MeUser;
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
  const here = VIEW.path + VIEW.search;
  let check: Check;
  try {
    check = await api<Check>("GET", authorizeCheckPath(VIEW.search));
  } catch (e) {
    if (VIEW.signal.aborted) return;
    showError(e instanceof ApiError ? authorizeErrorText(e.code) : message(e));
    return;
  }
  if (VIEW.signal.aborted) return;
  const account = check.account;
  if (!check.signedIn || account === undefined) {
    // Guests and anonymous visitors log in (or register) first, then come back here.
    navigate(withNext(LOGIN_PAGE, here), true);
    return;
  }
  if (account.mustChangePassword) {
    navigate(withNext(PASSWORD_PAGE, here), true);
    return;
  }
  renderNav(account as Me);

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
    api<{ redirect: string }>("POST", "/api/oauth/authorize", authorizeBody(VIEW.search, decision)).then((r) => {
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
  // "Not you? Log out": logs out and goes to the login view, which comes back here.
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
