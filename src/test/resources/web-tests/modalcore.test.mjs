// Unit tests for web/src/modalcore.ts (compiled), run with Node's test runner by ModalJsTest.
// The module path comes in MODALCORE_JS.
import { test } from "node:test";
import assert from "node:assert/strict";
import { pathToFileURL } from "node:url";

const M = await import(pathToFileURL(process.env.MODALCORE_JS).href);

test("roles: a prompt is a dialog, confirm and alert interrupt", () => {
  assert.equal(M.modalRole("prompt"), "dialog");
  assert.equal(M.modalRole("confirm"), "alertdialog");
  assert.equal(M.modalRole("alert"), "alertdialog");
});

test("first focus: the prompt's field, OK, Cancel for a destructive confirm", () => {
  assert.equal(M.initialFocus("prompt"), "input");
  assert.equal(M.initialFocus("prompt", true), "input");
  assert.equal(M.initialFocus("confirm"), "ok");
  assert.equal(M.initialFocus("confirm", true), "cancel");
  assert.equal(M.initialFocus("alert"), "ok");
  assert.equal(M.initialFocus("alert", true), "ok");
});

test("keys: Escape cancels, Tab and Shift+Tab move, Enter and the rest are the browser's", () => {
  assert.equal(M.modalKey("Escape", false), "cancel");
  assert.equal(M.modalKey("Esc", false), "cancel");
  assert.equal(M.modalKey("Tab", false), "next");
  assert.equal(M.modalKey("Tab", true), "previous");
  assert.equal(M.modalKey("Enter", false), null);
  assert.equal(M.modalKey("a", false), null);
  assert.equal(M.modalKey(" ", false), null);
  // While an input method composes, Escape is the IME's.
  assert.equal(M.modalKey("Escape", false, true), null);
});

test("focus order wraps at both ends", () => {
  assert.equal(M.wrapFocus(0, 3, false), 1);
  assert.equal(M.wrapFocus(2, 3, false), 0);
  assert.equal(M.wrapFocus(0, 3, true), 2);
  assert.equal(M.wrapFocus(2, 3, true), 1);
  assert.equal(M.wrapFocus(0, 1, false), 0);
  assert.equal(M.wrapFocus(0, 1, true), 0);
  // Focus outside the box: forward starts at the first, backward at the last.
  assert.equal(M.wrapFocus(-1, 3, false), 0);
  assert.equal(M.wrapFocus(-1, 3, true), 2);
  assert.equal(M.wrapFocus(7, 3, false), 0);
  assert.equal(M.wrapFocus(0, 0, false), -1);
});

test("validate: an error keeps the prompt open, nothing or empty accepts", () => {
  assert.equal(M.checkInput("x"), null);
  assert.equal(M.checkInput("x", () => null), null);
  assert.equal(M.checkInput("x", () => undefined), null);
  assert.equal(M.checkInput("x", () => ""), null);
  const positive = (t) => (Number(t) > 0 ? null : "Enter a number greater than 0.");
  assert.equal(M.checkInput("10", positive), null);
  assert.equal(M.checkInput("abc", positive), "Enter a number greater than 0.");
  assert.equal(M.checkInput("", positive), "Enter a number greater than 0.");
});

test("queue: one at a time, in call order, a failure doesn't block the next", async () => {
  const q = new M.ModalQueue();
  const log = [];
  let releaseFirst;
  const first = q.run(() => new Promise((resolve) => {
    log.push("first open");
    releaseFirst = () => { log.push("first closed"); resolve(1); };
  }));
  const second = q.run(async () => { log.push("second open"); throw new Error("boom"); });
  const third = q.run(async () => { log.push("third open"); return 3; });
  assert.equal(q.size, 3);
  await new Promise((r) => setTimeout(r, 10));
  assert.deepEqual(log, ["first open"]);
  releaseFirst();
  assert.equal(await first, 1);
  await assert.rejects(second, /boom/);
  assert.equal(await third, 3);
  assert.deepEqual(log, ["first open", "first closed", "second open", "third open"]);
  await new Promise((r) => setTimeout(r, 0));
  assert.equal(q.size, 0);
});
