// Unit tests for web/src/avatarcrop.ts (compiled), run with Node's test runner by AvatarJsTest.
// The module path comes in AVATARCROP_JS.
import { test } from "node:test";
import assert from "node:assert/strict";
import { pathToFileURL } from "node:url";

const M = await import(pathToFileURL(process.env.AVATARCROP_JS).href);

test("fit: the whole image fits the area, small images are enlarged", () => {
  assert.equal(M.fitScale(800, 500, 400, 400), 0.5);
  assert.equal(M.fitScale(500, 800, 400, 400), 0.5);
  assert.equal(M.fitScale(100, 50, 400, 400), 4);
  assert.equal(M.fitScale(0, 50, 400, 400), 1);
});

test("initial crop: the largest centred square", () => {
  assert.deepEqual(M.initialCrop(800, 500), { x: 150, y: 0, size: 500 });
  assert.deepEqual(M.initialCrop(500, 800), { x: 0, y: 150, size: 500 });
  assert.deepEqual(M.initialCrop(301, 300), { x: 0, y: 0, size: 300 });
  assert.deepEqual(M.initialCrop(64, 64), { x: 0, y: 0, size: 64 });
});

test("minimum size: 32 source pixels, or the short side of a smaller image", () => {
  assert.equal(M.minSize(800, 500), 32);
  assert.equal(M.minSize(20, 500), 20);
});

test("clamp: whole pixels, inside the image, between the minimum and the short side", () => {
  assert.deepEqual(M.clampCrop({ x: -10, y: 600, size: 1000 }, 800, 500), { x: 0, y: 0, size: 500 });
  assert.deepEqual(M.clampCrop({ x: 790, y: 490, size: 5 }, 800, 500), { x: 768, y: 468, size: 32 });
  assert.deepEqual(M.clampCrop({ x: 10.4, y: 20.6, size: 100.5 }, 800, 500), { x: 10, y: 21, size: 101 });
});

test("move: by the drag, never out of the image, the size kept", () => {
  const start = { x: 150, y: 0, size: 500 };
  assert.deepEqual(M.moveCrop(start, 100, 0, 800, 500), { x: 250, y: 0, size: 500 });
  assert.deepEqual(M.moveCrop(start, 1000, 50, 800, 500), { x: 300, y: 0, size: 500 });
  assert.deepEqual(M.moveCrop(start, -1000, -50, 800, 500), { x: 0, y: 0, size: 500 });
  const small = { x: 100, y: 100, size: 100 };
  assert.deepEqual(M.moveCrop(small, 30, -40, 800, 500), { x: 130, y: 60, size: 100 });
});

test("resize from the bottom-right corner: the top-left stays, the edges stop it", () => {
  const start = { x: 100, y: 100, size: 200 };
  assert.deepEqual(M.resizeCorner(start, "se", 50, 50, 800, 500), { x: 100, y: 100, size: 250 });
  // along the diagonal: (dx + dy) / 2
  assert.deepEqual(M.resizeCorner(start, "se", 100, 0, 800, 500), { x: 100, y: 100, size: 250 });
  // the bottom edge (500 - 100) stops it
  assert.deepEqual(M.resizeCorner(start, "se", 1000, 1000, 800, 500), { x: 100, y: 100, size: 400 });
  // shrinking stops at the minimum
  assert.deepEqual(M.resizeCorner(start, "se", -1000, -1000, 800, 500), { x: 100, y: 100, size: 32 });
});

test("resize from the other corners: the opposite corner stays", () => {
  const start = { x: 100, y: 100, size: 200 };
  // top-left: the bottom-right (300, 300) stays
  assert.deepEqual(M.resizeCorner(start, "nw", -50, -50, 800, 500), { x: 50, y: 50, size: 250 });
  assert.deepEqual(M.resizeCorner(start, "nw", -1000, -1000, 800, 500), { x: 0, y: 0, size: 300 });
  assert.deepEqual(M.resizeCorner(start, "nw", 60, 60, 800, 500), { x: 160, y: 160, size: 140 });
  // top-right: the bottom-left (100, 300) stays
  assert.deepEqual(M.resizeCorner(start, "ne", 40, -40, 800, 500), { x: 100, y: 60, size: 240 });
  assert.deepEqual(M.resizeCorner(start, "ne", 1000, -1000, 800, 500), { x: 100, y: 0, size: 300 });
  // bottom-left: the top-right (300, 100) stays
  assert.deepEqual(M.resizeCorner(start, "sw", -40, 40, 800, 500), { x: 60, y: 100, size: 240 });
  assert.deepEqual(M.resizeCorner(start, "sw", -1000, 1000, 800, 500), { x: 0, y: 100, size: 300 });
});

test("every resize stays square and inside the image", () => {
  for (const corner of ["nw", "ne", "sw", "se"]) {
    for (const [dx, dy] of [[-999, -999], [999, 999], [-999, 999], [999, -999], [3, 7], [-13, 2]]) {
      const c = M.resizeCorner({ x: 37, y: 12, size: 77 }, corner, dx, dy, 300, 120);
      assert.ok(c.x >= 0 && c.y >= 0 && c.x + c.size <= 300 && c.y + c.size <= 120, JSON.stringify([corner, dx, dy, c]));
      assert.ok(c.size >= 32, JSON.stringify(c));
      assert.equal(c.size, Math.round(c.size));
    }
  }
});

test("keys: arrows move by about 1% of the short side, Shift+arrows resize around the centre", () => {
  const c = { x: 100, y: 100, size: 200 };
  assert.equal(M.keyStep(800, 500), 5);
  assert.equal(M.keyStep(40, 40), 1);
  assert.deepEqual(M.keyCrop(c, "ArrowRight", false, 800, 500), { x: 105, y: 100, size: 200 });
  assert.deepEqual(M.keyCrop(c, "ArrowLeft", false, 800, 500), { x: 95, y: 100, size: 200 });
  assert.deepEqual(M.keyCrop(c, "ArrowUp", false, 800, 500), { x: 100, y: 95, size: 200 });
  assert.deepEqual(M.keyCrop(c, "ArrowDown", false, 800, 500), { x: 100, y: 105, size: 200 });
  assert.deepEqual(M.keyCrop(c, "ArrowRight", true, 800, 500), { x: 95, y: 95, size: 210 });
  assert.deepEqual(M.keyCrop(c, "ArrowUp", true, 800, 500), { x: 105, y: 105, size: 190 });
  // at the edge: still inside
  assert.deepEqual(M.keyCrop({ x: 0, y: 0, size: 500 }, "ArrowDown", true, 800, 500), { x: 0, y: 0, size: 500 });
  assert.deepEqual(M.keyCrop({ x: 0, y: 0, size: 100 }, "ArrowLeft", false, 800, 500), { x: 0, y: 0, size: 100 });
  assert.equal(M.keyCrop(c, "Enter", false, 800, 500), undefined);
});

test("display and source pixels", () => {
  assert.deepEqual(M.toDisplay({ x: 150, y: 0, size: 500 }, 0.5), { left: 75, top: 0, size: 250 });
  assert.equal(M.toSource(50, 0.5), 100);
  assert.equal(M.toSource(50, 0), 0);
});

test("hit test: corners within the grab distance, inside moves, outside nothing", () => {
  const c = { x: 100, y: 100, size: 200 }; // display at scale 0.5: 50..150
  assert.equal(M.hitTest(c, 0.5, 52, 48, 12), "nw");
  assert.equal(M.hitTest(c, 0.5, 150, 50, 12), "ne");
  assert.equal(M.hitTest(c, 0.5, 45, 155, 12), "sw");
  assert.equal(M.hitTest(c, 0.5, 160, 160, 12), "se");
  assert.equal(M.hitTest(c, 0.5, 100, 100, 12), "move");
  assert.equal(M.hitTest(c, 0.5, 10, 10, 12), undefined);
  assert.equal(M.hitTest(c, 0.5, 170, 100, 12), undefined);
});

test("upload size: the square's size, at most 512", () => {
  assert.equal(M.uploadSize({ x: 0, y: 0, size: 300 }), 300);
  assert.equal(M.uploadSize({ x: 0, y: 0, size: 2000 }), 512);
});

test("the square as text", () => {
  assert.equal(M.cropText({ x: 1, y: 2, size: 30 }, 40, 50), "30 by 30 pixels at 1, 2 of 40 by 50");
});
