// The front page's view (/). Until the first account exists, every visit goes to the setup page;
// a user with a temporary password goes to the change-password page (both standalone login pages); a signed-in user goes on to
// All My Songs (/songs).
import { setupNeeded } from "./api.js";
import { actorLabel } from "./actor.js";
import {
  checkPasswordChange, loadMe, LOGIN_PAGE, message, onReady, REGISTER_PAGE, renderNav, ROOMS_PAGE, SETUP_PAGE,
} from "./session.js";
import { navigate, viewScope } from "./nav.js";
import { describeVersion } from "./version.js";

/** This view's start (before any await): a stale instance must not navigate or draw after it is gone. */
const VIEW = viewScope(import.meta.url);

function link(href: string, text: string): HTMLAnchorElement {
  const a = document.createElement("a");
  a.href = href;
  a.textContent = text;
  return a;
}

async function start(): Promise<void> {
  const status = VIEW.find("status");
  const links = VIEW.find("links");
  try {
    const needed = await setupNeeded();
    if (VIEW.signal.aborted) return;
    if (needed) {
      navigate(SETUP_PAGE, true);
      return;
    }
    const me = await loadMe();
    if (VIEW.signal.aborted) return;
    if (!checkPasswordChange(me)) return;
    // Signed-in users start in their library (the desktop layout's All My Songs).
    if (me.kind === "user") {
      navigate("/songs", true);
      return;
    }
    renderNav(me);
    if (status !== null) {
      status.replaceChildren();
      if (me.kind === "anonymous") {
        status.textContent = "You are not logged in.";
      } else {
        status.append("Hello, ", actorLabel({ kind: me.kind, id: me.id, name: me.name, isGuest: me.isGuest }), ".");
      }
    }
    if (links !== null) {
      const items: (Node | string)[] = [link(ROOMS_PAGE, "Rooms"), " · ", link(LOGIN_PAGE, "Log in"), " · ",
        link(REGISTER_PAGE, "Register")];
      links.replaceChildren(...items);
      links.hidden = false;
    }
  } catch (e) {
    if (status !== null && !VIEW.signal.aborted) status.textContent = describeVersion() + " " + message(e);
  }
}

onReady(start);
