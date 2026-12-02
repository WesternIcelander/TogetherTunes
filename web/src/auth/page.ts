// What every login page shares (docs/ui.md#login-pages): who is here, form handling, the admin's
// message, the guest merge prompt, and how a finished login ends: as a full page it goes on to
// `?next=` (default `/`); in the single-page app's popup (`?popup=1`) it tells the app (same-origin
// postMessage to the opener and the login BroadcastChannel, providers.ts) and closes the window.
//
// Login-only: never imports a module of the single-page app (shell, frame, router, nav, session,
// room or player code). Keeps the iOS 15 / Safari 15.0 syntax baseline (docs/apps.md#when-the-app-ships).
import { api } from "../api.js";
import { mergeableGuest, mergedText, mergeGuest, mergeQuestion } from "../guestmerge.js";
import { linkParts, LINK_ATTRIBUTES } from "../linkify.js";
import { afterLogin, isPopup, nextFrom } from "../loginflow.js";
import { LOGIN_CHANNEL, loginMessage } from "../providers.js";

/** `GET /api/me`, as far as the login pages need it. */
export type Me =
  | { kind: "user"; id: string; username: string; name: string; mustChangePassword: boolean; avatarUrl?: string }
  | { kind: "guest"; id: string; name: string }
  | { kind: "anonymous" };

export function loadMe(): Promise<Me> {
  return api<Me>("GET", "/api/me");
}

/** This page's `?next=` (a path on this site, default `/`). */
export function nextPath(): string {
  return nextFrom(location.search);
}

/** Whether this page runs in the single-page app's login popup. */
export function popupMode(): boolean {
  return isPopup(location.search);
}

/** This page's own path and query (where to come back to after logging in). */
export function here(): string {
  return location.pathname + location.search;
}

/** `document.getElementById`, failing when the page lacks it. */
export function element<T extends HTMLElement = HTMLElement>(id: string): T {
  const el = document.getElementById(id);
  if (el === null) throw new Error("Missing #" + id);
  return el as T;
}

/** The text of an error, for showing on the page. */
export function message(e: unknown): string {
  return e instanceof Error ? e.message : String(e);
}

/** A form field's value as a string. */
export function formValue(form: HTMLFormElement, name: string): string {
  return String(new FormData(form).get(name) ?? "");
}

/**
 * Handles a form's submit: disables its buttons meanwhile, clears `errorEl` first and shows a
 * thrown error's message in it.
 */
export function onSubmit(form: HTMLFormElement, errorEl: HTMLElement, action: () => Promise<void>): void {
  form.addEventListener("submit", (event) => {
    event.preventDefault();
    errorEl.textContent = "";
    const buttons = Array.from(form.querySelectorAll("button"));
    buttons.forEach((b) => { b.disabled = true; });
    action().catch((e: unknown) => {
      errorEl.textContent = message(e);
    }).finally(() => {
      buttons.forEach((b) => { b.disabled = false; });
    });
  });
}

/** Runs `start` once the DOM is ready. */
export function onReady(start: () => void | Promise<void>): void {
  const run = (): void => {
    void Promise.resolve().then(start);
  };
  if (document.readyState === "loading") document.addEventListener("DOMContentLoaded", run);
  else run();
}

/** The admin's login / register message, as text with only http(s) links (docs/auth.md#login-and-registration-messages). */
export function showMessage(el: HTMLElement, text: string | undefined): void {
  const msg = (text ?? "").trim();
  el.replaceChildren(...linkParts(msg).map((part) => {
    if (part.href === undefined) return document.createTextNode(part.text);
    const a = document.createElement("a");
    for (const [k, v] of Object.entries(LINK_ATTRIBUTES)) a.setAttribute(k, v);
    a.href = part.href;
    a.textContent = part.text;
    return a;
  }));
  el.hidden = msg === "";
}

/** A link element. */
export function link(href: string, text: string): HTMLAnchorElement {
  const a = document.createElement("a");
  a.href = href;
  a.textContent = text;
  return a;
}

function button(text: string): HTMLButtonElement {
  const b = document.createElement("button");
  b.type = "button";
  b.textContent = text;
  return b;
}

/**
 * After logging in or registering: if this browser was a guest, asks (a small dialog over the page)
 * whether to move that guest's songs and votes to the account, and does it. Never throws: the
 * account page offers it again.
 */
export async function offerGuestMerge(): Promise<void> {
  try {
    const guest = await mergeableGuest();
    if (guest === undefined) return;
    await new Promise<void>((resolve) => {
      const text = document.createElement("p");
      text.textContent = mergeQuestion(guest);
      const error = document.createElement("p");
      error.className = "error";
      error.setAttribute("role", "alert");
      const yes = button("Move them");
      const no = button("Not now");
      const row = document.createElement("div");
      row.className = "row";
      row.append(yes, no);
      const box = document.createElement("div");
      box.className = "form";
      box.setAttribute("role", "dialog");
      box.setAttribute("aria-modal", "true");
      box.setAttribute("aria-label", "Your guest's songs and votes");
      box.append(text, row, error);
      const overlay = document.createElement("div");
      overlay.className = "classify-prompt merge-prompt";
      overlay.append(box);
      const close = (): void => {
        overlay.remove();
        resolve();
      };
      no.addEventListener("click", close);
      overlay.addEventListener("keydown", (ev) => { if (ev.key === "Escape") close(); });
      yes.addEventListener("click", () => {
        yes.disabled = true;
        no.disabled = true;
        error.textContent = "";
        mergeGuest().then((result) => {
          text.textContent = mergedText(result);
          const ok = button("OK");
          ok.addEventListener("click", close);
          row.replaceChildren(ok);
          ok.focus();
        }, (e: unknown) => {
          error.textContent = message(e) + " You can do it later from your account page.";
          yes.disabled = false;
          no.disabled = false;
        });
      });
      document.body.append(overlay);
      yes.focus();
    });
  } catch {
    // offered again on the account page
  }
}

/**
 * Tells the single-page app that opened this popup that the login finished (same-origin postMessage
 * to the opener, and the login BroadcastChannel for when the provider's pages cut the opener link).
 * Nothing secret is sent. Returns whether anyone could be told.
 */
export function reportLogin(): boolean {
  const msg = loginMessage({ ok: true }, Math.random().toString(36).slice(2) + Date.now().toString(36));
  let told = false;
  try {
    const opener = window.opener as Window | null;
    if (opener !== null && opener !== window) {
      opener.postMessage(msg, location.origin);
      told = true;
    }
  } catch {
    // No opener (or another site's): the channel below.
  }
  try {
    if (typeof BroadcastChannel !== "undefined") {
      const channel = new BroadcastChannel(LOGIN_CHANNEL);
      channel.postMessage(msg);
      channel.close();
      told = true;
    }
  } catch {
    // Not available (Safari before 15.4): the opener above.
  }
  return told;
}

/**
 * Logged in (any way): a temporary password goes to the change-password page first (keeping
 * `next` and the popup mode); otherwise the guest merge is offered, and then the popup reports and
 * closes, or the full page goes on to `next`.
 */
export async function finishLogin(mustChangePassword: boolean, next: string, popup: boolean): Promise<void> {
  const password = afterLogin(mustChangePassword, next, popup);
  if (password !== undefined) {
    location.assign(password);
    return;
  }
  await offerGuestMerge();
  if (popup && reportLogin()) {
    // Closing only works for a window a script opened; a tab that stays goes on to `next`.
    window.setTimeout(() => window.close(), 100);
    window.setTimeout(() => location.replace(next), 1000);
    return;
  }
  location.assign(next);
}
