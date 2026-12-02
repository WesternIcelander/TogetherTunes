// The page a provider login started in the single-page app's login popup ends at (/auth/popup-done,
// served by the server's OidcLogin; docs/ui.md#login-pages). The provider login ran in the popup
// window itself (the login page's provider links, `popup=1`). Logged in: it finishes like any login
// in the popup (page.ts finishLogin: a temporary password first, the guest merge, then it tells the
// app and closes). Failed (`?error=<code>`): back to the login page in the popup, which says why.
//
// Login-only: keeps the iOS 15 / Safari 15.0 syntax baseline (docs/apps.md#when-the-app-ships).
import { LOGIN_PAGE } from "../loginflow.js";
import { popupResult } from "../providers.js";
import { finishLogin, loadMe, onReady } from "./page.js";

async function finish(): Promise<void> {
  const result = popupResult(location.search);
  if (!result.ok) {
    location.replace(LOGIN_PAGE + "?popup=1&error=" + encodeURIComponent(result.error ?? ""));
    return;
  }
  let mustChange = false;
  try {
    const me = await loadMe();
    mustChange = me.kind === "user" && me.mustChangePassword;
  } catch {
    // The next page finds out.
  }
  await finishLogin(mustChange, "/", true);
}

onReady(finish);
