// In-page modal dialogs (docs/ui.md#modal-dialogs) in place of the browser's alert(), confirm() and
// prompt(): a box over a full-window backdrop that behaves like a modal <dialog> (showModal()),
// without <dialog> or `inert` (Safari 15.0 baseline). Focus moves into the box and Tab stays in it,
// the page behind is aria-hidden and doesn't scroll, Escape cancels, Enter submits, a click on the
// backdrop does nothing, and the focus goes back where it was. One at a time: a second call waits
// for the first to close. The modal never touches the player. The rules are in modalcore.ts.
//
// `holdModal()` is the same backdrop/focus handling for the hand-made modals (the classify prompt,
// Add from link).
import { h } from "./dom.js";
import { checkInput, initialFocus, modalKey, modalRole, ModalQueue, wrapFocus, type ModalKind } from "./modalcore.js";

/** One open layer (a modal, or a hand-made modal held with `holdModal`), the top one last. */
interface Layer {
  backdrop: HTMLElement;
  box: HTMLElement;
}

const layers: Layer[] = [];
/** The last element that had the focus outside any modal (a clicked button may have lost it by now). */
let lastFocused: HTMLElement | null = null;
let savedOverflow: string | null = null;
let ids = 0;

const FOCUSABLE = "button:not([disabled]), input:not([disabled]):not([type=hidden]), select:not([disabled]),"
  + " textarea:not([disabled]), a[href], [tabindex]:not([tabindex=\"-1\"])";

function focusables(box: HTMLElement): HTMLElement[] {
  return Array.from(box.querySelectorAll<HTMLElement>(FOCUSABLE)).filter((el) => el.getClientRects().length > 0);
}

function focusFirst(box: HTMLElement): void {
  const first = focusables(box)[0];
  if (first !== undefined) first.focus({ preventScroll: true });
}

let watching = false;

/** Starts following the focus (once; on import in a browser, at the latest at the first modal). */
function watchFocus(): void {
  if (watching) return;
  watching = true;
  document.addEventListener("focusin", (ev) => {
    const t = ev.target;
    const top = layers[layers.length - 1];
    if (top === undefined) {
      if (t instanceof HTMLElement && t !== document.body) lastFocused = t;
      return;
    }
    // Like a modal dialog: the focus can't leave the top box.
    if (t instanceof Node && !top.box.contains(t)) focusFirst(top.box);
  }, true);
}

// The unit tests' stand-in document has no listeners.
if (typeof document !== "undefined" && typeof document.addEventListener === "function") watchFocus();

/** Puts the focus back on `el`; a button that is disabled while its action runs gets it once it is enabled again. */
function restoreFocus(el: HTMLElement | null): void {
  if (el === null || !el.isConnected) return;
  const free = (): boolean => {
    const a = document.activeElement;
    return a === null || a === document.body || a === document.documentElement;
  };
  const disabled = (el as HTMLButtonElement).disabled === true;
  if (!disabled) {
    el.focus({ preventScroll: true });
    return;
  }
  const observer = new MutationObserver(() => {
    if ((el as HTMLButtonElement).disabled === true) return;
    observer.disconnect();
    if (el.isConnected && free()) el.focus({ preventScroll: true });
  });
  observer.observe(el, { attributes: true, attributeFilter: ["disabled"] });
  window.setTimeout(() => observer.disconnect(), 30000);
}

/** What `holdModal` needs. */
export interface HoldOptions {
  /** Escape: close as cancelled. */
  onCancel?: () => void;
  /** The element that gets the focus (default: the box's first focusable element). */
  focus?: HTMLElement | null;
}

/**
 * Shows `backdrop` (which holds `box`) as a modal layer: appended to the body, the rest of the page
 * aria-hidden and not scrolling, the focus in `box` with Tab wrapping inside it, Escape calling
 * `onCancel`, clicks on the backdrop ignored. Returns the function that closes it (removes the
 * backdrop, restores the page and puts the focus back where it was).
 */
export function holdModal(backdrop: HTMLElement, box: HTMLElement, o: HoldOptions = {}): () => void {
  watchFocus();
  const active = document.activeElement;
  const opener = active instanceof HTMLElement && active !== document.body ? active : lastFocused;
  const hidden: Element[] = [];
  for (const el of Array.from(document.body.children)) {
    if (el === backdrop || el.getAttribute("aria-hidden") !== null) continue;
    el.setAttribute("aria-hidden", "true");
    hidden.push(el);
  }
  if (layers.length === 0) {
    savedOverflow = document.documentElement.style.overflow;
    document.documentElement.style.overflow = "hidden";
  }
  const layer: Layer = { backdrop, box };
  layers.push(layer);
  backdrop.addEventListener("keydown", (ev) => {
    const k = modalKey(ev.key, ev.shiftKey, ev.isComposing);
    if (k === "cancel") {
      ev.preventDefault();
      o.onCancel?.();
    } else if (k !== null) {
      ev.preventDefault();
      const list = focusables(box);
      const at = document.activeElement instanceof HTMLElement ? list.indexOf(document.activeElement) : -1;
      list[wrapFocus(at, list.length, k === "previous")]?.focus();
    }
    // The page's own keys (Escape closing a selection or the Now Playing View) don't see it.
    ev.stopPropagation();
  });
  // A click on the backdrop does nothing (like a dialog) and keeps the focus in the box.
  backdrop.addEventListener("mousedown", (ev) => { if (ev.target === backdrop) ev.preventDefault(); });
  backdrop.addEventListener("click", (ev) => ev.stopPropagation());
  if (!backdrop.isConnected) document.body.append(backdrop);
  const first = o.focus ?? focusables(box)[0];
  first?.focus({ preventScroll: true });
  let open = true;
  return () => {
    if (!open) return;
    open = false;
    const i = layers.indexOf(layer);
    if (i >= 0) layers.splice(i, 1);
    backdrop.remove();
    for (const el of hidden) {
      if (el.getAttribute("aria-hidden") === "true") el.removeAttribute("aria-hidden");
    }
    if (layers.length === 0) {
      document.documentElement.style.overflow = savedOverflow ?? "";
      savedOverflow = null;
    }
    restoreFocus(opener);
  };
}

// ------------------------------------------------------------------ the three dialogs

const queue = new ModalQueue();

interface Built {
  box: HTMLFormElement;
  focus: HTMLElement;
}

/**
 * Shows one modal when the earlier ones are closed. `build` makes its box, given `done` (closes it
 * with a value). Escape and an aborted `signal` close it with `cancelValue`.
 */
function showModal<T>(cancelValue: T, signal: AbortSignal | undefined, build: (done: (v: T) => void) => Built): Promise<T> {
  return queue.run(() => new Promise<T>((resolve) => {
    if (signal?.aborted === true) {
      resolve(cancelValue);
      return;
    }
    let release: (() => void) | undefined;
    let finished = false;
    const done = (v: T): void => {
      if (finished) return;
      finished = true;
      signal?.removeEventListener("abort", onAbort);
      release?.();
      resolve(v);
    };
    const onAbort = (): void => done(cancelValue);
    signal?.addEventListener("abort", onAbort, { once: true });
    const built = build(done);
    const backdrop = h("div", { class: "modal-backdrop" }, built.box);
    release = holdModal(backdrop, built.box, { onCancel: () => done(cancelValue), focus: built.focus });
  }));
}

/** The box: title (optional), message, the extra content, then the buttons on one row at the right. */
function box(kind: ModalKind, message: string, title: string | undefined, content: Node[], buttons: HTMLElement[]): HTMLFormElement {
  const n = ++ids;
  const titleId = "modal-title-" + n;
  const messageId = "modal-message-" + n;
  const form = h("form", {
    class: "form modal-box", role: modalRole(kind), "aria-modal": "true",
    "aria-labelledby": title !== undefined ? titleId : messageId,
    "aria-describedby": title !== undefined ? messageId : undefined,
    "data-modal": kind,
  },
  title !== undefined ? h("h2", { id: titleId, class: "modal-title", text: title }) : null,
  h("p", { id: messageId, class: "modal-message", text: message }),
  ...content,
  h("div", { class: "modal-buttons" }, ...buttons));
  form.noValidate = true;
  return form;
}

/** Options of `confirmModal`. */
export interface ConfirmOptions {
  title?: string;
  /** The OK button's text (default "OK"); name the action for destructive ones ("Delete", "Ban"). */
  okLabel?: string;
  cancelLabel?: string;
  /** A destructive action: the OK button is red and the focus starts on Cancel. */
  danger?: boolean;
  /** Closes it as cancelled when aborted (the view's signal). */
  signal?: AbortSignal;
}

/** Asks `message` with OK and Cancel. Resolves true for OK, false for Cancel, Escape or an aborted signal. */
export function confirmModal(message: string, o: ConfirmOptions = {}): Promise<boolean> {
  return showModal(false, o.signal, (done) => {
    const ok = h("button", { type: "submit", class: o.danger === true ? "danger" : undefined, text: o.okLabel ?? "OK" });
    const cancel = h("button", { type: "button", text: o.cancelLabel ?? "Cancel" });
    cancel.addEventListener("click", () => done(false));
    const form = box("confirm", message, o.title, [], [cancel, ok]);
    form.addEventListener("submit", (ev) => { ev.preventDefault(); done(true); });
    return { box: form, focus: initialFocus("confirm", o.danger === true) === "cancel" ? cancel : ok };
  });
}

/** Options of `promptModal`. */
export interface PromptOptions {
  title?: string;
  /** The field's starting text (selected). */
  value?: string;
  placeholder?: string;
  okLabel?: string;
  cancelLabel?: string;
  /** Checks the text on OK: an error keeps the modal open and shows under the field. */
  validate?: (text: string) => string | null | undefined;
  /** A password field (the text is hidden, the browser may fill in the current password). */
  password?: boolean;
  /** A destructive action: the OK button is red. */
  danger?: boolean;
  /**
   * Runs on OK once `validate` passed, with the buttons disabled: a returned message (or a thrown
   * error's) keeps the modal open and shows under the field, nothing closes it with the text.
   */
  action?: (text: string) => Promise<string | null | undefined>;
  signal?: AbortSignal;
}

/** Asks for a line of text. Resolves with the text, or null when cancelled (Cancel, Escape, an aborted signal). */
export function promptModal(message: string, o: PromptOptions = {}): Promise<string | null> {
  return showModal<string | null>(null, o.signal, (done) => {
    const input = h("input", { type: o.password === true ? "password" : "text", class: "modal-input",
      value: o.value ?? "", placeholder: o.placeholder, autocomplete: o.password === true ? "current-password" : "off" });
    const error = h("p", { class: "error modal-error", role: "alert" });
    const ok = h("button", { type: "submit", class: o.danger === true ? "danger" : undefined, text: o.okLabel ?? "OK" });
    const cancel = h("button", { type: "button", text: o.cancelLabel ?? "Cancel" });
    cancel.addEventListener("click", () => done(null));
    const form = box("prompt", message, o.title, [input, error], [cancel, ok]);
    input.setAttribute("aria-labelledby", form.getAttribute("aria-labelledby") ?? "");
    input.addEventListener("input", () => { error.textContent = ""; });
    form.addEventListener("submit", (ev) => {
      ev.preventDefault();
      const problem = checkInput(input.value, o.validate);
      const fail = (text: string): void => {
        error.textContent = text;
        input.setAttribute("aria-invalid", "true");
        input.focus();
      };
      if (problem !== null) {
        fail(problem);
        return;
      }
      const action = o.action;
      if (action === undefined) {
        done(input.value);
        return;
      }
      if (ok.disabled) return;
      ok.disabled = true;
      cancel.disabled = true;
      error.textContent = "";
      const text = input.value;
      action(text).then((result) => {
        ok.disabled = false;
        cancel.disabled = false;
        if (result === undefined || result === null || result === "") done(text);
        else fail(result);
      }, (e: unknown) => {
        ok.disabled = false;
        cancel.disabled = false;
        fail(e instanceof Error ? e.message : String(e));
      });
    });
    input.addEventListener("focus", () => input.select(), { once: true });
    return { box: form, focus: input };
  });
}

/** Options of `alertModal`. */
export interface AlertOptions {
  title?: string;
  okLabel?: string;
  signal?: AbortSignal;
}

/** Tells `message` with an OK button. Resolves when it is closed (OK, Escape, an aborted signal). */
export function alertModal(message: string, o: AlertOptions = {}): Promise<void> {
  return showModal<void>(undefined, o.signal, (done) => {
    const ok = h("button", { type: "submit", text: o.okLabel ?? "OK" });
    const form = box("alert", message, o.title, [], [ok]);
    form.addEventListener("submit", (ev) => { ev.preventDefault(); done(); });
    return { box: form, focus: ok };
  });
}

/**
 * Where the clipboard can't be written: shows `text` in a read-only field, selected, with Copy
 * (select and copy the old way) and Close. Resolves when it is closed.
 */
export function copyModal(message: string, text: string, o: AlertOptions = {}): Promise<void> {
  return showModal<void>(undefined, o.signal, (done) => {
    const input = h("input", { type: "text", class: "modal-input", readonly: true, value: text });
    const status = h("p", { class: "muted small modal-status", role: "status" });
    const copy = h("button", { type: "button", text: "Copy" });
    const close = h("button", { type: "submit", text: o.okLabel ?? "Close" });
    const form = box("alert", message, o.title, [input, status], [copy, close]);
    input.setAttribute("aria-labelledby", form.getAttribute("aria-labelledby") ?? "");
    input.addEventListener("focus", () => input.select());
    copy.addEventListener("click", () => {
      const fallback = (): void => {
        input.focus();
        input.select();
        let ok = false;
        try {
          ok = document.execCommand("copy");
        } catch {
          ok = false;
        }
        status.textContent = ok ? "Copied." : "Selected: copy it with Ctrl+C (or long-press).";
      };
      const clip = navigator.clipboard;
      if (clip !== undefined && typeof clip.writeText === "function") {
        clip.writeText(text).then(() => { status.textContent = "Copied."; }, fallback);
      } else {
        fallback();
      }
    });
    form.addEventListener("submit", (ev) => { ev.preventDefault(); done(); });
    return { box: form, focus: input };
  });
}
