// The app login's device code page (/link, a standalone page: docs/ui.md#login-pages; docs/auth.md#app-login "Device code", docs/ui.md#app-login-consent).
// An app that can't use the system browser shows a user code and this address; the user opens it on
// any device. Not signed in → the login page, then back (keeping ?code=); signed in → a field for the
// code (prefilled from ?code=), Continue checks it (POST /api/oauth/device/lookup), then the same
// consent page as /authorize with Allow / Deny (POST /api/oauth/device/approve). The server checks the
// code, counts wrong ones and decides; the page only shows the result.
//
// Part of the app login flow: keeps the iOS 15 / Safari 15.0 syntax baseline (docs/apps.md#when-the-app-ships).
import { api, ApiError } from "../api.js";
import { avatarElement } from "../avatar.js";
import { consentQuestion, linkCodeFromSearch, linkDoneText, linkErrorText } from "../applogin.js";
import { LOGIN_PAGE, PASSWORD_PAGE, withNext } from "../loginflow.js";
import { element, here as herePath, loadMe, message, onReady } from "./page.js";

interface Pending {
  userCode: string;
  deviceName: string;
}

function errorText(e: unknown): string {
  return e instanceof ApiError ? linkErrorText(e.code) : message(e);
}

async function start(): Promise<void> {
  const here = herePath();
  const me = await loadMe();
  // Log in (or replace a temporary password) first, then come back here (keeping ?code=).
  if (me.kind !== "user") {
    location.replace(withNext(LOGIN_PAGE, here));
    return;
  }
  if (me.mustChangePassword) {
    location.replace(withNext(PASSWORD_PAGE, here));
    return;
  }

  const form = element<HTMLFormElement>("link-form");
  const input = element<HTMLInputElement>("link-code");
  const formError = element<HTMLParagraphElement>("link-error");
  const consent = element("link-consent");
  const allow = element<HTMLButtonElement>("link-allow");
  const deny = element<HTMLButtonElement>("link-deny");
  const decisionError = element<HTMLParagraphElement>("link-decision-error");
  const logoutButton = element<HTMLButtonElement>("link-logout");
  input.value = linkCodeFromSearch(location.search);
  element("link-status").hidden = true;
  form.hidden = false;
  if (input.value === "") input.focus();

  let pending: Pending | null = null;
  form.addEventListener("submit", (ev) => {
    ev.preventDefault();
    const submit = form.querySelector<HTMLButtonElement>("button[type=submit]");
    if (submit !== null) submit.disabled = true;
    formError.textContent = "";
    api<Pending>("POST", "/api/oauth/device/lookup", { user_code: input.value }).then((p) => {
      pending = p;
      element("link-question").textContent = consentQuestion(p.deviceName);
      element("link-shown-code").textContent = p.userCode;
      element("link-avatar").replaceChildren(avatarElement({
        kind: "user", id: me.id, name: me.name, avatarUrl: me.avatarUrl,
      }, "authorize-avatar-img"));
      element("link-name").textContent = me.name;
      element("link-username").textContent = me.username;
      form.hidden = true;
      consent.hidden = false;
      allow.focus();
    }).catch((e: unknown) => {
      formError.textContent = errorText(e);
    }).finally(() => {
      if (submit !== null) submit.disabled = false;
    });
  });

  const decide = (decision: "allow" | "deny"): void => {
    if (pending === null) return;
    const p = pending;
    allow.disabled = true;
    deny.disabled = true;
    decisionError.textContent = "";
    api<Pending>("POST", "/api/oauth/device/approve", { user_code: p.userCode, decision }).then((r) => {
      consent.hidden = true;
      const done = element("link-done");
      done.textContent = linkDoneText(decision === "allow", r.deviceName);
      done.hidden = false;
    }).catch((e: unknown) => {
      allow.disabled = false;
      deny.disabled = false;
      if (e instanceof ApiError && (e.code === "invalid_user_code" || e.code === "rate_limited")) {
        // Expired (or decided elsewhere) meanwhile: back to the field.
        consent.hidden = true;
        form.hidden = false;
        pending = null;
        formError.textContent = errorText(e);
        return;
      }
      decisionError.textContent = errorText(e);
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
      decisionError.textContent = message(e);
    });
  });
}

onReady(start);
