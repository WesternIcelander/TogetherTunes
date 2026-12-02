// The first-run setup page (/setup), a standalone page (docs/ui.md#login-pages): creates the first
// account, which becomes admin and is logged in. In the single-page app's login popup (`?popup=1`)
// it then reports to the app and closes (page.ts finishLogin); as a full page it offers Continue.
//
// Login-only: keeps the iOS 15 / Safari 15.0 syntax baseline (docs/apps.md#when-the-app-ships).
import { api, ApiError, setupNeeded } from "../api.js";
import { element, finishLogin, link, message, nextPath, onReady, popupMode } from "./page.js";

interface SetupResponse {
  user: { id: string; username: string; displayName: string; roles: string[] };
}

async function start(): Promise<void> {
  const status = element<HTMLParagraphElement>("setup-status");
  const form = element<HTMLFormElement>("setup-form");
  const error = element<HTMLParagraphElement>("setup-error");
  const next = nextPath();
  const popup = popupMode();

  let needed: boolean;
  try {
    needed = await setupNeeded();
  } catch (e) {
    status.textContent = message(e);
    return;
  }
  if (!needed) {
    status.replaceChildren("Setup is already complete. ", link(next, "Go to TogetherTunes"));
    return;
  }
  status.hidden = true;
  form.hidden = false;

  form.addEventListener("submit", (event) => {
    event.preventDefault();
    error.textContent = "";
    const data = new FormData(form);
    const value = (name: string): string => String(data.get(name) ?? "");
    if (value("password") !== value("password2")) {
      error.textContent = "The passwords don't match.";
      return;
    }
    const button = form.querySelector("button");
    if (button !== null) button.disabled = true;
    api<SetupResponse>("POST", "/api/setup", {
      username: value("username"),
      displayName: value("displayName"),
      password: value("password"),
    }).then((result) => {
      form.hidden = true;
      status.hidden = false;
      status.replaceChildren(`Created the administrator account "${result.user.username}". `, link(next, "Continue"));
      // Setup logs the new administrator in: the popup tells the app and closes.
      if (popup) return finishLogin(false, next, true);
      return undefined;
    }).catch((e: unknown) => {
      if (e instanceof ApiError && e.code === "setup_complete") {
        form.hidden = true;
        status.hidden = false;
        status.replaceChildren("Someone else completed setup first. ", link(next, "Go to TogetherTunes"));
        return;
      }
      error.textContent = message(e);
    }).finally(() => {
      if (button !== null) button.disabled = false;
    });
  });
}

onReady(start);
