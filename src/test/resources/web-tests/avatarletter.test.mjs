// Unit tests for web/src/avatarletter.ts (compiled), run with Node's test runner by AvatarJsTest.
// The module path comes in AVATARLETTER_JS; main.css's path in MAIN_CSS.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { pathToFileURL } from "node:url";

const M = await import(pathToFileURL(process.env.AVATARLETTER_JS).href);

for (const seg of [true, false]) {
  const L = (name) => M.avatarLetter(name, seg);
  const how = seg ? "(Intl.Segmenter)" : "(code points)";

  test("plain names give their first letter, upper-cased " + how, () => {
    assert.equal(L("alice"), "A");
    assert.equal(L("Bob"), "B");
    assert.equal(L("42 guests"), "4");
  });

  test("leading spaces, punctuation and emoji are skipped " + how, () => {
    assert.equal(L("   carol"), "C");
    assert.equal(L("\"(dave)\""), "D");
    assert.equal(L("🎵🎶 eve"), "E");
    assert.equal(L("👨‍👩‍👧 family"), "F");
    assert.equal(L("1️⃣ one"), "O");
    assert.equal(L("__-- ~zed"), "Z");
  });

  test("accents stay on the letter " + how, () => {
    assert.equal(L("éloïse"), "É");
    assert.equal(L("émile"), "É");
    assert.equal(L("øystein"), "Ø");
    assert.equal(L("ñ"), "Ñ");
    assert.equal(L("ångström"), "Å");
  });

  test("locale-independent upper-casing " + how, () => {
    assert.equal(L("istanbul"), "I");
    assert.equal(L("ßtraße"), "ß");
  });

  test("CJK and other scripts " + how, () => {
    assert.equal(L("山田"), "山");
    assert.equal(L("김민준"), "김");
    assert.equal(L("алиса"), "А");
    assert.equal(L("ωmega"), "Ω");
  });

  test("no letter gives ? " + how, () => {
    assert.equal(L(""), "?");
    assert.equal(L(undefined), "?");
    assert.equal(L("   "), "?");
    assert.equal(L("🎵🎶!!"), "?");
  });
}

test("the same id always gets the same colour, in range", () => {
  const id = "0192f7a2-1c3b-7e4f-9a8b-123456789abc";
  assert.equal(M.avatarColourIndex(id), M.avatarColourIndex(id));
  assert.equal(M.idHash(""), 0x811c9dc5);
  const seen = new Set();
  for (let i = 0; i < 200; i++) {
    const c = M.avatarColourIndex("0192f7a2-1c3b-7e4f-9a8b-" + String(i).padStart(12, "0"));
    assert.ok(Number.isInteger(c) && c >= 0 && c < M.AVATAR_COLOURS);
    seen.add(c);
  }
  // spread over the whole palette, so two people with the same initial usually differ
  assert.equal(seen.size, M.AVATAR_COLOURS);
});

test("the palette has 6 to 10 colours, a light and a dark version of each", () => {
  const p = M.AVATAR_PALETTE;
  assert.ok(p.light.length >= 6 && p.light.length <= 10);
  assert.equal(p.dark.length, p.light.length);
  assert.equal(new Set(p.light).size, p.light.length);
  assert.equal(new Set(p.dark).size, p.dark.length);
});

test("every letter meets WCAG AA (4.5:1) on its circle in both schemes", () => {
  const p = M.AVATAR_PALETTE;
  for (const c of p.light) assert.ok(M.contrast(p.letterLight, c) >= 4.5, "light " + c + " " + M.contrast(p.letterLight, c));
  for (const c of p.dark) assert.ok(M.contrast(p.letterDark, c) >= 4.5, "dark " + c + " " + M.contrast(p.letterDark, c));
  assert.ok(Math.abs(M.contrast("#ffffff", "#000000") - 21) < 1e-9);
});

test("main.css declares the same colours, light on :root and dark for both dark rules", () => {
  const css = readFileSync(process.env.MAIN_CSS, "utf8");
  const p = M.AVATAR_PALETTE;
  const decls = (cols, letter, deleted) =>
    [...cols.map((c, i) => `--avatar-${i}: ${c};`), `--avatar-letter: ${letter};`, `--avatar-deleted: ${deleted};`];
  const block = (selector) => {
    const start = css.indexOf(selector + " {\n  --avatar-0") >= 0 ? css.indexOf(selector + " {\n  --avatar-0")
      : css.indexOf(selector + " {\n    --avatar-0");
    assert.ok(start >= 0, selector);
    return css.slice(start, css.indexOf("}", start));
  };
  for (const d of decls(p.light, p.letterLight, p.deletedLight)) assert.ok(block(":root").includes(d), ":root " + d);
  for (const sel of [':root:not([data-theme="light"])', ':root[data-theme="dark"]']) {
    for (const d of decls(p.dark, p.letterDark, p.deletedDark)) assert.ok(block(sel).includes(d), sel + " " + d);
  }
  assert.ok(css.includes('@media (prefers-color-scheme: dark) {\n  :root:not([data-theme="light"]) {\n    --avatar-0'));
  for (let i = 0; i < p.light.length; i++) assert.ok(css.includes(`.avatar-c${i} { background: var(--avatar-${i}); }`));
});
