// The change-password page (/password), a standalone page (docs/ui.md#login-pages), `POST
// /api/me/password`. Users with a temporary password (`mustChangePassword`, set by an admin) are sent
// here before any other page, also from a login in the single-page app's popup (`?popup=1`), which
// then ends here: the popup reports to the app and closes (page.ts finishLogin).
//
// Login-only: keeps the iOS 15 / Safari 15.0 syntax baseline (docs/apps.md#when-the-app-ships).
import { api } from "../api.js";
import { LOGIN_PAGE, pageUrl } from "../loginflow.js";
import { element, finishLogin, formValue, here, loadMe, message, nextPath, onReady, onSubmit, popupMode } from "./page.js";

async function start(): Promise<void> {
  const status = element<HTMLParagraphElement>("password-status");
  const form = element<HTMLFormElement>("password-form");
  const error = element<HTMLParagraphElement>("password-error");
  const next = nextPath();
  const popup = popupMode();

  let me;
  try {
    me = await loadMe();
  } catch (e) {
    status.textContent = message(e);
    return;
  }
  if (me.kind !== "user") {
    location.replace(pageUrl(LOGIN_PAGE, here(), popup));
    return;
  }
  const wasTemporary = me.mustChangePassword;
  element("password-temporary").hidden = !wasTemporary;
  (form.elements.namedItem("username") as HTMLInputElement).value = me.username;
  status.hidden = true;
  form.hidden = false;

  onSubmit(form, error, async () => {
    if (formValue(form, "newPassword") !== formValue(form, "newPassword2")) {
      throw new Error("The new passwords don't match.");
    }
    await api("POST", "/api/me/password", {
      currentPassword: formValue(form, "currentPassword"),
      newPassword: formValue(form, "newPassword"),
    });
    if (popup || wasTemporary) {
      // The end of a login (a temporary password replaced): offer the guest merge, then report or go on.
      await finishLogin(false, next, popup);
      return;
    }
    location.assign(next);
  });
}

onReady(start);
