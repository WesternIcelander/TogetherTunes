// Unit tests for web/src/playingmark.ts (compiled), run with Node's test runner by PlayingMarkJsTest.
// The module path comes in PLAYINGMARK_JS.
import { test } from "node:test";
import assert from "node:assert/strict";
import { pathToFileURL } from "node:url";

const P = await import(pathToFileURL(process.env.PLAYINGMARK_JS).href);

const cur = { entryId: "e1", item: { id: "i1" } };

test("the playing song: the current entry, none when nothing plays or the room stopped here", () => {
  assert.deepEqual(P.playingSong(cur, false), { itemId: "i1", entryId: "e1" });
  assert.equal(P.playingSong(undefined, false), undefined);
  assert.equal(P.playingSong(cur, true), undefined);
});

test("title attributes: the item, and the entry only in the queue panels", () => {
  assert.deepEqual(P.songTitleAttrs("i1"), { class: "song-title", "data-song": "i1" });
  assert.deepEqual(P.songTitleAttrs("i1", "e2"), { class: "song-title", "data-song": "i1", "data-song-entry": "e2" });
});

test("css strings are quoted and escaped", () => {
  assert.equal(P.cssString("abc"), "\"abc\"");
  assert.equal(P.cssString("a\"b\\c"), "\"a\\\"b\\\\c\"");
  assert.equal(P.cssString("a\nb"), "\"a\\a b\"");
});

test("nothing plays: no rule", () => {
  assert.equal(P.playingCss(undefined), "");
});

test("the rule: rows without an entry by item, queue rows only by the current entry", () => {
  const css = P.playingCss({ itemId: "i1", entryId: "e1" });
  assert.match(css, /a\.song-title\[data-song="i1"\]:not\(\[data-song-entry\]\)/);
  assert.match(css, /a\.song-title\[data-song\]\[data-song-entry="e1"\]/);
  assert.match(css, /color: var\(--accent\);/);
  // never a bare item match for queue rows (a later request of the same item stays in the text colour)
  assert.doesNotMatch(css, /data-song-entry="i1"/);
});

// A tiny matcher for the two selector shapes, to check which rows the rule colours.
function marked(css, row) {
  return css.split(",\n").some((sel) => {
    const item = /\[data-song="([^"]*)"\]/.exec(sel)?.[1];
    const entry = /\[data-song-entry="([^"]*)"\]/.exec(sel)?.[1];
    if (sel.includes(":not([data-song-entry])")) return row.entry === undefined && row.item === item;
    return row.entry !== undefined && row.entry === entry;
  });
}

test("which rows are marked", () => {
  const css = P.playingCss({ itemId: "i1", entryId: "e1" });
  assert.equal(marked(css, { item: "i1" }), true, "a library / Recents / Earlier row of the item");
  assert.equal(marked(css, { item: "i2" }), false);
  assert.equal(marked(css, { item: "i1", entry: "e1" }), true, "the queue's Now Playing row");
  assert.equal(marked(css, { item: "i1", entry: "e5" }), false, "a later request of the same item");
  assert.equal(marked(css, { item: "i2", entry: "e2" }), false);
});
