// Unit tests for web/src/coverurl.ts (compiled), run with Node's test runner by CoverUrlJsTest.
// The module path comes in COVERURL_JS.
import { test } from "node:test";
import assert from "node:assert/strict";
import { pathToFileURL } from "node:url";

const C = await import(pathToFileURL(process.env.COVERURL_JS).href);

const item = { coverUrl: "/media/a/v/2/cover.jpg", coverThumbUrl: "/media/a/v/2/cover-thumb.jpg" };

test("small covers load the thumbnail, large ones the full cover", () => {
  assert.equal(C.coverSrc(item), "/media/a/v/2/cover-thumb.jpg");
  assert.equal(C.coverSrc(item, false), "/media/a/v/2/cover-thumb.jpg");
  assert.equal(C.coverSrc(item, true), "/media/a/v/2/cover.jpg");
});

test("without a thumbnail URL the full cover; without a cover nothing", () => {
  assert.equal(C.coverSrc({ coverUrl: "/c.jpg" }), "/c.jpg");
  assert.equal(C.coverSrc({ coverUrl: "/c.jpg", coverThumbUrl: "" }), "/c.jpg");
  assert.equal(C.coverSrc({ coverThumbUrl: "/t.jpg" }), undefined, "no cover, no thumbnail");
  assert.equal(C.coverSrc({ coverUrl: "" }), undefined);
  assert.equal(C.coverSrc({}), undefined);
  assert.equal(C.coverSrc(undefined), undefined);
  assert.equal(C.coverSrc(undefined, true), undefined);
});

test("library and search rows", () => {
  assert.equal(C.rowCoverFile(false), "cover-thumb.jpg");
  assert.equal(C.rowCoverFile(true), "cover.jpg");
});
