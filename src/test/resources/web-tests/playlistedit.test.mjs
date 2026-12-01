// Unit tests for web/src/playlistedit.ts (compiled), run with Node's test runner by
// PlaylistEditJsTest. The module path comes in PLAYLISTEDIT_JS.
import { test } from "node:test";
import assert from "node:assert/strict";
import { pathToFileURL } from "node:url";

const P = await import(pathToFileURL(process.env.PLAYLISTEDIT_JS).href);

// The same vector as the server's PlaylistsApiTest.orderHashTestVector.
test("the order hash matches the server's (fixed test vector)", async () => {
  assert.equal(await P.orderHash(["item-1", "item-2", "item-1"]),
    "13a46c2adb3aefaa82db13c20adaf1a6b74dbf2400a22cc49b67aefd47dd177a");
  assert.equal(await P.orderHash([]), "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
  assert.notEqual(await P.orderHash(["a", "b"]), await P.orderHash(["b", "a"]), "order counts");
});

const row = (key, itemId, entryId = key) => ({ key, entryId, itemId });
const keys = (list) => list.map((e) => e.key);

test("reorder moves as the server does (before a moved one: before the next one not moved)", () => {
  assert.deepEqual(P.reorder(["a", "b", "c", "d"], ["d", "c"], "a"), ["d", "c", "a", "b"]);
  assert.deepEqual(P.reorder(["a", "b", "c", "d"], ["a"], null), ["b", "c", "d", "a"]);
  assert.deepEqual(P.reorder(["a", "b", "c", "d"], ["b"], "b"), ["a", "b", "c", "d"]);
  assert.deepEqual(P.reorder(["a", "b", "c"], ["a", "b"], "b"), ["a", "b", "c"]);
});

test("applyOp: add, move, remove; undefined when a row is gone or a liked item is already there", () => {
  const list = [row("a", "x"), row("b", "y")];
  assert.deepEqual(keys(P.applyOp(list, { kind: "add", entries: [row("n", "z", undefined)], before: "b" })), ["a", "n", "b"]);
  assert.deepEqual(keys(P.applyOp(list, { kind: "add", entries: [row("n", "z", undefined)], before: null })), ["a", "b", "n"]);
  assert.equal(P.applyOp(list, { kind: "add", entries: [row("n", "z")], before: "gone" }), undefined);
  assert.equal(P.applyOp(list, { kind: "add", entries: [row("n", "x")], before: null }, true), undefined);
  assert.deepEqual(keys(P.applyOp(list, { kind: "add", entries: [row("n", "x")], before: null }, false)), ["a", "b", "n"]);
  assert.deepEqual(keys(P.applyOp(list, { kind: "move", keys: ["b"], before: "a" })), ["b", "a"]);
  assert.equal(P.applyOp(list, { kind: "move", keys: ["gone"], before: null }), undefined);
  assert.deepEqual(keys(P.applyOp(list, { kind: "remove", key: "a" })), ["b"]);
  assert.equal(P.applyOp(list, { kind: "remove", key: "gone" }), undefined);
});

test("a change is shown at once and sent with the hash of the list afterwards; a match confirms it", async () => {
  const e = new P.PlaylistEdits([row("e1", "x"), row("e2", "y")]);
  assert.equal(e.apply({ kind: "remove", key: "e1" }), true);
  assert.deepEqual(keys(e.shown), ["e2"]);
  assert.deepEqual(keys(e.confirmed), ["e1", "e2"]);
  const r = await e.next();
  assert.equal(r.kind, "remove");
  assert.equal(r.entryId, "e1");
  assert.equal(r.itemId, "x");
  assert.equal(r.expectHash, await P.orderHash(["y"]));
  e.matched();
  assert.deepEqual(keys(e.confirmed), ["e2"]);
  assert.equal(e.pending, 0);
  assert.equal(await e.next(), undefined);
});

test("a move to where the rows already are changes nothing", () => {
  const e = new P.PlaylistEdits([row("e1", "x"), row("e2", "y")]);
  assert.equal(e.apply({ kind: "move", keys: ["e1"], before: "e2" }), false);
  assert.equal(e.pending, 0);
});

test("changes are queued: a move of a row not yet added waits for the add's entry id", async () => {
  const e = new P.PlaylistEdits([row("e1", "x"), row("e2", "y")]);
  const k1 = e.localKey();
  const k2 = e.localKey();
  assert.notEqual(k1, k2);
  assert.equal(e.apply({ kind: "add", entries: [{ key: k1, itemId: "z" }, { key: k2, itemId: "x" }], before: "e2" }), true);
  assert.equal(e.apply({ kind: "move", keys: [k2], before: "e1" }), true);
  assert.equal(e.apply({ kind: "remove", key: k1 }), true);
  assert.deepEqual(keys(e.shown), [k2, "e1", "e2"]);
  const add = await e.next();
  assert.equal(add.kind, "add");
  assert.deepEqual(add.itemIds, ["z", "x"]);
  assert.equal(add.beforeEntryId, "e2");
  assert.equal(add.expectHash, await P.orderHash(["x", "z", "x", "y"]));
  e.matched(["n1", "n2"]);
  const move = await e.next();
  assert.equal(move.kind, "move");
  assert.deepEqual(move.entryIds, ["n2"]);
  assert.equal(move.beforeEntryId, "e1");
  assert.equal(move.expectHash, await P.orderHash(["x", "x", "z", "y"]));
  e.matched();
  const remove = await e.next();
  assert.equal(remove.entryId, "n1");
  assert.equal(remove.expectHash, await P.orderHash(["x", "x", "y"]));
  e.matched();
  assert.deepEqual(keys(e.confirmed), keys(e.shown));
  assert.deepEqual(e.confirmed.map((r) => r.entryId), ["n2", "e1", "e2"]);
});

test("no match: the server's list is shown, with the changes still queued on top where they apply", async () => {
  const e = new P.PlaylistEdits([row("e1", "x"), row("e2", "y"), row("e3", "z")]);
  e.apply({ kind: "remove", key: "e1" });
  e.apply({ kind: "move", keys: ["e3"], before: "e2" });
  e.apply({ kind: "remove", key: "e2" });
  await e.next();
  // Meanwhile another session removed e2 and added w at the end.
  e.replaced([row("e3", "z"), row("e4", "w")]);
  assert.deepEqual(keys(e.confirmed), ["e3", "e4"]);
  // The move (before e2) and the remove of e2 no longer apply: dropped.
  assert.deepEqual(keys(e.shown), ["e3", "e4"]);
  assert.equal(e.pending, 0);
});

test("the server's list keeps the local keys of rows already answered", async () => {
  const e = new P.PlaylistEdits([row("e1", "x")]);
  const k = e.localKey();
  e.apply({ kind: "add", entries: [{ key: k, itemId: "z" }], before: null });
  e.apply({ kind: "remove", key: "e1" });
  e.apply({ kind: "move", keys: [k], before: null });
  await e.next();
  e.matched(["n1"]);
  await e.next();
  e.replaced([row("e0", "q"), row("n1", "z")]);
  assert.deepEqual(keys(e.confirmed), ["e0", k]);
  assert.deepEqual(keys(e.shown), ["e0", k]);
});

test("a refused change drops everything queued and shows what the server was known to have", () => {
  const e = new P.PlaylistEdits([row("e1", "x")]);
  e.apply({ kind: "remove", key: "e1" });
  e.failed();
  assert.equal(e.pending, 0);
  assert.deepEqual(keys(e.shown), ["e1"]);
});

test("Liked Songs holds each item once", () => {
  const e = new P.PlaylistEdits([row("e1", "x")], true);
  assert.equal(e.apply({ kind: "add", entries: [{ key: e.localKey(), itemId: "x" }], before: null }), false);
  assert.equal(e.apply({ kind: "add", entries: [{ key: e.localKey(), itemId: "y" }], before: "e1" }), true);
  assert.deepEqual(e.shown.map((r) => r.itemId), ["y", "x"]);
});

test("items seen on the page are remembered for drops", () => {
  assert.equal(P.knownItem("i1"), undefined);
  P.rememberItem({ id: "i1", title: "One" });
  assert.equal(P.knownItem("i1").title, "One");
});
