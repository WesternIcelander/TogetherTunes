// The DOM-free rules of the in-page modal dialogs (modal.ts, docs/ui.md#modal-dialogs): which
// element gets the focus, what a key does, how Tab wraps, what the prompt's check says, and the
// queue that shows one modal at a time. Tested with node:test (modalcore.test.mjs).

/** The three kinds, like the browser's `confirm()`, `prompt()` and `alert()`. */
export type ModalKind = "confirm" | "prompt" | "alert";

/** The ARIA role of a kind's box: a prompt is a plain dialog, the others interrupt (alertdialog). */
export function modalRole(kind: ModalKind): "dialog" | "alertdialog" {
  return kind === "prompt" ? "dialog" : "alertdialog";
}

/** Where the focus goes when a modal opens: the prompt's field, else OK, but Cancel for a destructive confirm. */
export function initialFocus(kind: ModalKind, danger = false): "input" | "ok" | "cancel" {
  if (kind === "prompt") return "input";
  return kind === "confirm" && danger ? "cancel" : "ok";
}

/** What a key pressed inside a modal does (Enter is left to the browser: the form's submit, the focused button). */
export type ModalKey = "cancel" | "next" | "previous" | null;

/** Escape cancels, Tab / Shift+Tab move the focus (wrapping inside the box); anything else is the browser's. */
export function modalKey(key: string, shiftKey: boolean, isComposing = false): ModalKey {
  if (isComposing) return null;
  if (key === "Escape" || key === "Esc") return "cancel";
  if (key === "Tab") return shiftKey ? "previous" : "next";
  return null;
}

/**
 * The index of the element Tab (or Shift+Tab) moves to among `count` focusable elements, from
 * `current` (-1: the focus isn't on one of them). Wraps around both ends; -1 when there is none.
 */
export function wrapFocus(current: number, count: number, backwards: boolean): number {
  if (count <= 0) return -1;
  if (current < 0 || current >= count) return backwards ? count - 1 : 0;
  return backwards ? (current - 1 + count) % count : (current + 1) % count;
}

/** The prompt's check: the error to show under the field, or null to accept `text`. */
export function checkInput(text: string, validate?: (text: string) => string | null | undefined): string | null {
  if (validate === undefined) return null;
  const error = validate(text);
  return error === undefined || error === null || error === "" ? null : error;
}

/** Runs tasks one after another: a modal asked for while one is open waits until it closes. */
export class ModalQueue {
  #tail: Promise<unknown> = Promise.resolve();
  #waiting = 0;

  /** Starts `task` once every earlier task has settled; resolves (or rejects) with its result. */
  run<T>(task: () => Promise<T>): Promise<T> {
    this.#waiting++;
    const settle = (): void => { this.#waiting--; };
    const result = this.#tail.then(task);
    this.#tail = result.then(settle, settle);
    return result;
  }

  /** How many tasks are running or waiting. */
  get size(): number {
    return this.#waiting;
  }
}
