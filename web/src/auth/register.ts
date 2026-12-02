// The registration page (/register), a standalone page (docs/ui.md#login-pages). Whether registration
// is open is the server's call (`registration.mode`); when it isn't, the API's error is shown.
// Registering logs the new account in, which then ends like a login (page.ts finishLogin): on to
// `?next=`, or in the single-page app's popup (`?popup=1`) a report to the app and the window closes.
//
// Login-only: keeps the iOS 15 / Safari 15.0 syntax baseline (docs/apps.md#when-the-app-ships).
import { api, ApiError, setupNeeded } from "../api.js";
import { LOGIN_PAGE, pageUrl, SETUP_PAGE } from "../loginflow.js";
import { element, finishLogin, formValue, loadMe, nextPath, onReady, onSubmit, popupMode, showMessage } from "./page.js";

async function start(): Promise<void> {
  const form = element<HTMLFormElement>("register-form");
  const error = element<HTMLParagraphElement>("register-error");
  const status = element<HTMLParagraphElement>("register-status");
  const next = nextPath();
  const popup = popupMode();
  element<HTMLAnchorElement>("login-link").href = pageUrl(LOGIN_PAGE, next, popup);
  // An invite link (/register?invite=<code>) fills the code in.
  const invite = new URLSearchParams(location.search).get("invite");
  if (invite) {
    (form.elements.namedItem("invite") as HTMLInputElement).value = invite;
  }

  // The admin's message above the form, as text, also while registration is closed or by invite
  // (docs/auth.md#login-and-registration-messages); it comes with the login providers.
  api<{ registerMessage?: string }>("GET", "/api/auth/providers").then((r) => {
    showMessage(element("register-message"), r.registerMessage);
  }).catch(() => undefined);

  // Handled from the start (before the checks below), so an early submit never goes to the browser.
  onSubmit(form, error, async () => {
    if (formValue(form, "password") !== formValue(form, "password2")) {
      throw new Error("The passwords don't match.");
    }
    try {
      await api("POST", "/api/auth/register", {
        username: formValue(form, "username"),
        displayName: formValue(form, "displayName"),
        password: formValue(form, "password"),
        invite: formValue(form, "invite").trim() || undefined,
      });
    } catch (e) {
      if (e instanceof ApiError && e.code === "setup_required") {
        location.replace(pageUrl(SETUP_PAGE, next, popup));
        return;
      }
      throw e;
    }
    await finishLogin(false, next, popup);
  });

  try {
    if (await setupNeeded()) {
      location.replace(pageUrl(SETUP_PAGE, next, popup));
      return;
    }
    const me = await loadMe();
    if (me.kind === "user") {
      status.hidden = false;
      status.textContent = `You are logged in as ${me.username}. Registering logs you in as the new account.`;
    }
  } catch {
    // The form still works; a real problem shows when it is submitted.
  }
}

onReady(start);
