// The login page (/login), a standalone page (docs/ui.md#login-pages), not a view of the single-page
// app. Opened directly (a bookmark, `?next=` from a page that needs an account, the app login's
// /authorize) it goes on to `?next=` (default `/`) once logged in; in the app's login popup
// (`?popup=1`) it reports to the app and closes (page.ts finishLogin). A user whose password is a
// temporary one (set by an admin) goes to the change-password page first.
//
// Login providers (OpenID Connect / OAuth) are plain links in the same window: as a full page the
// provider returns to `next`; in the popup the login starts with `popup=1` and ends at
// /auth/popup-done (popupdone.ts), which finishes it the same way. A failed provider login comes
// back here with `?error=<code>`.
//
// Login-only: keeps the iOS 15 / Safari 15.0 syntax baseline (docs/apps.md#when-the-app-ships).
import { api, setupNeeded } from "../api.js";
import { pageUrl, REGISTER_PAGE, SETUP_PAGE } from "../loginflow.js";
import { providerErrorMessage, providerPopupUrl, providerStartUrl, type ProviderButton } from "../providers.js";
import { element, finishLogin, formValue, loadMe, nextPath, onReady, onSubmit, popupMode, showMessage } from "./page.js";

interface LoginResponse {
  user: { id: string; username: string; displayName: string; roles: string[]; mustChangePassword: boolean };
}

async function showProviders(next: string, popup: boolean): Promise<void> {
  const result = await api<{ items: ProviderButton[]; loginMessage?: string }>("GET", "/api/auth/providers");
  // The admin's message above the form, as text (docs/auth.md#login-and-registration-messages).
  showMessage(element("login-message"), result.loginMessage);
  const list = element<HTMLUListElement>("login-provider-list");
  for (const p of result.items) {
    const li = document.createElement("li");
    const a = document.createElement("a");
    // In the popup, the provider login runs in this window and ends at /auth/popup-done.
    a.href = popup ? providerPopupUrl(p.startUrl) : providerStartUrl(p.startUrl, next);
    a.textContent = p.displayName;
    li.appendChild(a);
    list.appendChild(li);
  }
  element<HTMLDivElement>("login-providers").hidden = result.items.length === 0;
}

async function start(): Promise<void> {
  const form = element<HTMLFormElement>("login-form");
  const error = element<HTMLParagraphElement>("login-error");
  const status = element<HTMLParagraphElement>("login-status");
  const providerErrorEl = element<HTMLParagraphElement>("provider-error");
  const next = nextPath();
  const popup = popupMode();
  element<HTMLAnchorElement>("register-link").href = pageUrl(REGISTER_PAGE, next, popup);

  // Handled from the start (before the checks below), so an early submit never goes to the browser.
  onSubmit(form, error, async () => {
    const result = await api<LoginResponse>("POST", "/api/auth/login", {
      username: formValue(form, "username"),
      password: formValue(form, "password"),
    });
    await finishLogin(result.user.mustChangePassword, next, popup);
  });

  showProviders(next, popup).catch(() => undefined);
  // A provider login that failed comes back here with ?error=.
  const providerError = new URLSearchParams(location.search).get("error");
  if (providerError !== null) {
    providerErrorEl.textContent = providerErrorMessage(providerError);
    providerErrorEl.hidden = false;
  }

  try {
    if (await setupNeeded()) {
      location.replace(pageUrl(SETUP_PAGE, next, popup));
      return;
    }
    const me = await loadMe();
    if (me.kind === "user") {
      status.hidden = false;
      status.textContent = `You are logged in as ${me.username}. Logging in again switches account.`;
    }
  } catch {
    // The form still works; a real problem shows when it is submitted.
  }
}

onReady(start);
