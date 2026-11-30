// Unit tests for web/src/icons.ts (compiled), run with Node's test runner by IconsJsTest.
// The module path comes in ICONS_JS, main.css in MAIN_CSS and the icon files' folder in ICONS_DIR.
import { test } from "node:test";
import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

const M = await import(pathToFileURL(process.env.ICONS_JS).href);
const css = readFileSync(process.env.MAIN_CSS, "utf8");

test("an icon is the shared class plus its modifier", () => {
  assert.equal(M.iconClass("play"), "ic ic-play");
  assert.equal(M.iconClass("heart_full"), "ic ic-heart_full");
  assert.equal(M.heartIcon(true), "heart_full");
  assert.equal(M.heartIcon(false), "heart_empty");
  assert.equal(M.playIcon(true), "pause");
  assert.equal(M.playIcon(false), "play");
  assert.equal(M.speakerIcon(true), "speaker_mute");
  assert.equal(M.speakerIcon(false), "speaker");
  assert.equal(M.autoplayIcon(true), "autoplayon");
  assert.equal(M.autoplayIcon(false), "autoplayoff");
});

test("every icon has its file and a mask rule (with the -webkit- one for Safari 15)", () => {
  for (const name of M.ICON_NAMES) {
    assert.ok(existsSync(join(process.env.ICONS_DIR, name + ".svg")), name + ".svg");
    const rule = css.match(new RegExp("\\.ic-" + name + " \\{([^}]*)\\}"));
    assert.ok(rule !== null, ".ic-" + name);
    assert.ok(rule[1].includes(`-webkit-mask-image: url("/img/icons/${name}.svg")`), name);
    assert.ok(rule[1].includes(`  mask-image: url("/img/icons/${name}.svg")`), name);
  }
  const ic = css.match(/\n\.ic \{([^}]*)\}/);
  assert.ok(ic !== null);
  assert.ok(ic[1].includes("background-color: currentColor"));
});

test("the play button is 2.56 times its neighbours' icons in the player bar and the Now Playing pane", () => {
  assert.match(css, /\.player-bar button\.pb-play \{\s*--ic-size: calc\(2\.56 \* var\(--pb-ic\)\);/);
  assert.match(css, /\.m-np-buttons button\.m-np-play \{\s*--ic-size: calc\(2\.56 \* var\(--np-ic\)\);/);
});

test("a missing cover's picture by media type", () => {
  assert.equal(M.coverKind("audio"), "music");
  assert.equal(M.coverKind("music_video"), "musicvideo");
  assert.equal(M.coverKind("show"), "video");
  assert.equal(M.coverKind("video"), "video");
  assert.equal(M.coverKind("movie"), "video");
  assert.equal(M.coverKind("uncategorized"), "music");
  assert.equal(M.coverKind(undefined), "music");
  assert.equal(M.coverKind("nonsense"), "music");
  assert.equal(M.coverNoneClass("music_video"), "cover-none cover-musicvideo");
  assert.equal(M.coverNoneClass(undefined), "cover-none cover-music");
  for (const kind of ["music", "musicvideo", "video"]) {
    assert.ok(css.includes(`.cover.cover-${kind} {\n  background-image: var(--cover-${kind});`), kind);
    for (const scheme of ["light", "dark"]) {
      assert.ok(existsSync(join(process.env.ICONS_DIR, "..", "cover", `${kind}-${scheme}.png`)), kind + scheme);
      assert.ok(css.includes(`--cover-${kind}: url("/img/cover/${kind}-${scheme}.png")`), kind + scheme);
    }
  }
  // the dark pictures under both the system's dark scheme and the Appearance preference
  assert.match(css, /:root:not\(\[data-theme="light"\]\) \{\s*--cover-music: url\("\/img\/cover\/music-dark\.png"\)/);
  assert.match(css, /:root\[data-theme="dark"\] \{\s*--cover-music: url\("\/img\/cover\/music-dark\.png"\)/);
});
