// Unit tests for web/src/colour.ts (compiled), run with Node's test runner by SettingsJsTest.
// The module path comes in COLOUR_JS. The expected colours here are the ones docs/api.md documents for the apps.
import { test } from "node:test";
import assert from "node:assert/strict";
import { pathToFileURL } from "node:url";

const C = await import(pathToFileURL(process.env.COLOUR_JS).href);

test("HSB, HSL and sRGB conversions", () => {
  assert.deepEqual(C.hsbToRgb(0, 100, 100), [255, 0, 0]);
  assert.deepEqual(C.hsbToRgb(120, 50, 50), [64, 128, 64]);
  assert.deepEqual(C.hsbToRgb(240, 0, 100), [255, 255, 255]);
  assert.deepEqual(C.hsbToRgb(359, 100, 0), [0, 0, 0]);
  assert.deepEqual(C.hslToRgb(240, 100, 50), [0, 0, 255]);
  assert.deepEqual(C.hslToRgb(60, 100, 25), [128, 128, 0]);
  assert.deepEqual(C.hslToRgb(0, 0, 100), [255, 255, 255]);
  const hsl = C.rgbToHsl([0, 128, 128]);
  assert.equal(Math.round(hsl.h), 180);
  assert.equal(Math.round(hsl.s), 100);
  assert.equal(Math.round(hsl.l), 25);
  assert.deepEqual(C.hslToHsb({ h: 240, s: 100, l: 75 }), { h: 240, s: 50, b: 100 });
  assert.deepEqual(C.hslToHsb({ h: 0, s: 0, l: 0 }), { h: 0, s: 0, b: 0 });
  const back = C.hsbToHsl({ h: 240, s: 50, b: 100 });
  assert.equal(Math.round(back.l), 75);
  assert.equal(Math.round(back.s), 100);
  assert.equal(C.hex([11, 87, 208]), "#0b57d0");
  assert.deepEqual(C.parseHex("#0B57d0"), [11, 87, 208]);
  assert.equal(C.parseHex("blue"), undefined);
  assert.equal(C.rgba([1, 2, 3], 0.12), "rgba(1, 2, 3, 0.12)");
});

test("luminance and contrast (WCAG)", () => {
  assert.equal(C.luminance([0, 0, 0]), 0);
  assert.equal(C.luminance([255, 255, 255]), 1);
  assert.equal(C.contrast([255, 255, 255], [0, 0, 0]), 21);
  assert.equal(C.contrast([0, 0, 0], [255, 255, 255]), 21);
  assert.ok(Math.abs(C.contrast([118, 118, 118], [255, 255, 255]) - 4.54) < 0.01);
  // Today's default links are readable on both backgrounds.
  assert.ok(C.contrast(C.parseHex(C.DEFAULT_ACCENT.light), C.BACKGROUND.light) >= 4.5);
  assert.ok(C.contrast(C.parseHex(C.DEFAULT_ACCENT.dark), C.BACKGROUND.dark) >= 4.5);
  assert.deepEqual(C.BACKGROUND.light, [255, 255, 255]);
  assert.deepEqual(C.BACKGROUND.dark, [0x1c, 0x1b, 0x22]);
  assert.equal(C.MIN_CONTRAST, 4.5);
});

test("simple colours: the lightness per scheme reaches 4.5:1, moving away from the background from 50", () => {
  const cases = [
    // h, s, light L, light hex, dark L, dark hex
    [60, 100, 24, "#7a7a00", 50, "#ffff00"], // yellow: darker on light
    [180, 100, 25, "#008080", 50, "#00ffff"], // cyan: darker on light
    [240, 100, 50, "#0000ff", 73, "#7575ff"], // blue: lighter on dark
    [217, 90, 50, "#0d65f2", 59, "#3880f5"],
    [0, 0, 46, "#757575", 52, "#858585"], // grey
    [120, 80, 30, "#0f8a0f", 50, "#19e619"],
  ];
  for (const [h, s, ll, lhex, dl, dhex] of cases) {
    const c = { mode: "simple", h, s };
    assert.equal(C.simpleHsl(h, s, "light").l, ll, "light L of " + h + "/" + s);
    assert.equal(C.simpleHsl(h, s, "dark").l, dl, "dark L of " + h + "/" + s);
    assert.equal(C.hex(C.colourRgb(c, "light")), lhex);
    assert.equal(C.hex(C.colourRgb(c, "dark")), dhex);
    assert.ok(C.colourContrast(c, "light") >= 4.5);
    assert.ok(C.colourContrast(c, "dark") >= 4.5);
    // One step closer to the background (when that is still on the vivid side) would fail.
    if (ll < 50) assert.ok(C.contrast(C.hslToRgb(h, s, ll + 1), C.BACKGROUND.light) < 4.5);
    if (dl > 50) assert.ok(C.contrast(C.hslToRgb(h, s, dl - 1), C.BACKGROUND.dark) < 4.5);
  }
  // Every hue and saturation step ends readable (the search always ends).
  for (let h = 0; h < 360; h += 7) {
    for (let s = 0; s <= 100; s += 10) {
      const c = { mode: "simple", h, s };
      assert.ok(C.colourContrast(c, "light") >= 4.5, h + "/" + s);
      assert.ok(C.colourContrast(c, "dark") >= 4.5, h + "/" + s);
    }
  }
  assert.equal(C.readableLightness(240, 100, 80, "light"), 69, "starts at the given lightness, not at 50");
  assert.equal(C.readableLightness(240, 100, 30, "light"), 30, "already readable: unchanged");
});

test("advanced colours are used as given; warnings below 4.5:1, never otherwise", () => {
  const c = { mode: "advanced", light: { h: 60, s: 100, b: 100 }, dark: { h: 240, s: 100, b: 40 } };
  assert.equal(C.hex(C.colourRgb(c, "light")), "#ffff00");
  assert.equal(C.hex(C.colourRgb(c, "dark")), "#000066");
  assert.match(C.contrastWarning(c, "light"), /^Light mode: contrast 1\.0:1, below 4\.5:1/);
  assert.match(C.contrastWarning(c, "dark"), /^Dark mode: contrast /);
  const ok = { mode: "advanced", light: { h: 0, s: 0, b: 0 }, dark: { h: 0, s: 0, b: 100 } };
  assert.equal(C.contrastWarning(ok, "light"), undefined);
  assert.equal(C.contrastWarning(ok, "dark"), undefined);
  assert.equal(C.formatContrast(4.49), "4.4:1", "never rounds up to the limit");
});

test("simple → advanced starts from the derived values; advanced → simple keeps the light hue", () => {
  assert.deepEqual(C.toAdvanced({ mode: "simple", h: 240, s: 100 }),
    { mode: "advanced", light: { h: 240, s: 100, b: 100 }, dark: { h: 240, s: 54, b: 100 } });
  for (const [h, s] of [[217, 90], [60, 100], [335, 85]]) {
    const simple = { mode: "simple", h, s };
    const adv = C.toAdvanced(simple);
    for (const scheme of ["light", "dark"]) {
      const a = C.colourRgb(simple, scheme);
      const b = C.colourRgb(adv, scheme);
      for (let i = 0; i < 3; i++) assert.ok(Math.abs(a[i] - b[i]) <= 3, scheme + " " + h + ": " + a + " vs " + b);
    }
  }
  const adv = { mode: "advanced", light: { h: 200, s: 50, b: 100 }, dark: { h: 10, s: 10, b: 10 } };
  assert.deepEqual(C.toSimple(adv), { mode: "simple", h: 200, s: 100 });
  assert.equal(C.toAdvanced(adv), adv);
  const simple = { mode: "simple", h: 1, s: 2 };
  assert.equal(C.toSimple(simple), simple);
  assert.deepEqual(C.simpleFromHex("#d81b60"), { mode: "simple", h: 338, s: 78 });
});

test("parsing the server's shapes", () => {
  assert.deepEqual(C.parseColour({ s: 5, h: 4, mode: "simple" }), { mode: "simple", h: 4, s: 5 });
  assert.equal(JSON.stringify(C.parseColour({ s: 5, h: 4, mode: "simple" })), '{"mode":"simple","h":4,"s":5}');
  const adv = { mode: "advanced", light: { h: 1, s: 2, b: 3 }, dark: { h: 4, s: 5, b: 6 } };
  assert.deepEqual(C.parseColour(adv), adv);
  for (const bad of [null, "x", [], { mode: "simple", h: 360, s: 1 }, { mode: "simple", h: 1.5, s: 1 },
    { mode: "simple", h: 1, s: 101 }, { mode: "simple", h: 1 }, { mode: "simple", h: 1, s: 1, b: 1 },
    { mode: "advanced", light: { h: 1, s: 2, b: 3 } }, { mode: "advanced", light: { h: 1, s: 2, b: 3 }, dark: { h: 1, s: 2 } },
    { mode: "hsl", h: 1, s: 1 }]) {
    assert.equal(C.parseColour(bad), undefined, JSON.stringify(bad));
  }
  assert.equal(C.parseAccent("default"), "default");
  assert.equal(C.parseAccent("pink"), "default");
  assert.deepEqual(C.parseAccent({ mode: "simple", h: 4, s: 5 }), { mode: "simple", h: 4, s: 5 });
  assert.equal(C.parseHeart("accent", "pink"), "accent");
  assert.equal(C.parseHeart("text", "pink"), "text");
  assert.equal(C.parseHeart("blue", "pink"), "pink");
  assert.equal(C.parseHeart(undefined, "text"), "text");
  assert.equal(C.parseLogo("flat"), "flat");
  assert.equal(C.parseLogo("x"), "default");
  assert.ok(C.samePref({ mode: "simple", h: 1, s: 2 }, { mode: "simple", h: 1, s: 2 }));
  assert.ok(!C.samePref({ mode: "simple", h: 1, s: 2 }, { mode: "simple", h: 1, s: 3 }));
  assert.ok(!C.samePref("pink", { mode: "simple", h: 1, s: 2 }));
  assert.ok(C.samePref("pink", "pink"));
  assert.deepEqual(C.HEART_OPTIONS.map(([, l]) => l), ["Text colour", "Pink", "Match accent", "Custom"]);
});

test("the defaults set nothing (today's look)", () => {
  assert.deepEqual(C.appearance(C.DEFAULT_APPEARANCE), { vars: {}, attrs: {} });
});

test("a custom accent: the colour, hover and the translucent highlights per scheme", () => {
  const a = C.appearance({ accent: { mode: "simple", h: 120, s: 80 }, heartLiked: "pink", heartUnliked: "text", logo: "default" });
  assert.deepEqual(a.attrs, { "data-accent": "custom" });
  assert.equal(a.vars["--tt-accent-l"], "#0f8a0f");
  assert.equal(a.vars["--tt-accent-d"], "#19e619");
  assert.equal(a.vars["--tt-accent-a12-l"], "rgba(15, 138, 15, 0.12)");
  assert.equal(a.vars["--tt-accent-a45-d"], "rgba(25, 230, 25, 0.45)");
  assert.equal(a.vars["--tt-accent-a30-l"], "rgba(15, 138, 15, 0.3)");
  assert.equal(a.vars["--tt-accent-a30-d"], "rgba(25, 230, 25, 0.3)");
  const lum = (h) => C.luminance(C.parseHex(h));
  assert.ok(lum(a.vars["--tt-link-hover-l"]) < lum(a.vars["--tt-accent-l"]), "hover is darker on light");
  assert.ok(lum(a.vars["--tt-link-hover-d"]) > lum(a.vars["--tt-accent-d"]), "hover is lighter on dark");
  assert.equal(a.vars["--tt-link-visited-l"], undefined, "visited links keep the link colour");
  for (const k of Object.keys(a.vars)) assert.ok(C.APPEARANCE_VARS.includes(k), k);
});

test("the sidebar's accent tint keeps the text readable in both schemes, default and custom accents", () => {
  const over = (c, a, bg) => c.map((v, i) => Math.round(v * a + bg[i] * (1 - a)));
  for (const scheme of ["light", "dark"]) {
    const text = C.parseHex(C.TEXT_COLOUR[scheme]);
    const bg = C.BACKGROUND[scheme];
    const accents = [C.parseHex(C.DEFAULT_ACCENT[scheme])];
    for (let h = 0; h < 360; h += 15) for (const s of [30, 60, 85, 100]) accents.push(C.colourRgb({ mode: "simple", h, s }, scheme));
    for (const rgb of accents) {
      const tint = over(rgb, C.SIDEBAR_TINT_ALPHA, bg);
      assert.ok(C.contrast(text, tint) >= C.MIN_CONTRAST, scheme + " " + C.hex(rgb) + ": " + C.contrast(text, tint));
      assert.ok(C.contrast(tint, bg) > 1.2, scheme + " " + C.hex(rgb) + " tint visible");
    }
  }
  const a = C.appearance({ accent: { mode: "simple", h: 60, s: 100 }, heartLiked: "pink", heartUnliked: "text", logo: "default" });
  assert.ok(a.vars["--tt-accent-a30-d"].endsWith(", " + C.SIDEBAR_TINT_ALPHA + ")"));
});

test("hearts: each option in each scheme", () => {
  const accent = { mode: "advanced", light: { h: 0, s: 100, b: 50 }, dark: { h: 0, s: 50, b: 100 } };
  const base = { accent: "default", heartLiked: "pink", heartUnliked: "text", logo: "default" };
  // Liked: pink is the default (nothing set); text drops the colour; accent and custom set it per scheme.
  assert.deepEqual(C.appearance({ ...base, heartLiked: "text" }), { vars: {}, attrs: { "data-heart-on": "text" } });
  let a = C.appearance({ ...base, heartLiked: "accent" });
  assert.deepEqual(a.vars, { "--tt-heart-on-l": "#0b57d0", "--tt-heart-on-d": "#8ab4f8" });
  a = C.appearance({ ...base, accent, heartLiked: "accent" });
  assert.equal(a.vars["--tt-heart-on-l"], "#800000");
  assert.equal(a.vars["--tt-heart-on-d"], "#ff8080");
  a = C.appearance({ ...base, heartLiked: { mode: "simple", h: 60, s: 100 } });
  assert.equal(a.vars["--tt-heart-on-l"], "#7a7a00");
  assert.equal(a.vars["--tt-heart-on-d"], "#ffff00");
  // Empty: text is the default; any other option sets data-heart-off and the colour.
  a = C.appearance({ ...base, heartUnliked: "pink" });
  assert.deepEqual(a, { vars: { "--tt-heart-off-l": "#d81b60", "--tt-heart-off-d": "#d81b60" }, attrs: { "data-heart-off": "custom" } });
  a = C.appearance({ ...base, heartUnliked: "accent" });
  assert.equal(a.vars["--tt-heart-off-d"], "#8ab4f8");
  a = C.appearance({ ...base, heartUnliked: accent });
  assert.equal(a.vars["--tt-heart-off-l"], "#800000");
  assert.equal(C.heartHex("text", "default", "light"), undefined);
  assert.equal(C.heartHex("pink", accent, "dark"), "#d81b60");
});

test("the flat logo is an attribute", () => {
  assert.deepEqual(C.appearance({ accent: "default", heartLiked: "pink", heartUnliked: "text", logo: "flat" }),
    { vars: {}, attrs: { "data-logo": "flat" } });
});

test("applying clears what an earlier appearance set; the mirror reads back only known names", () => {
  const props = new Map();
  const attrs = new Map();
  const root = {
    style: { setProperty: (k, v) => props.set(k, v), removeProperty: (k) => props.delete(k) },
    setAttribute: (k, v) => attrs.set(k, v), removeAttribute: (k) => attrs.delete(k),
  };
  const custom = C.appearance({ accent: { mode: "simple", h: 10, s: 50 }, heartLiked: "text", heartUnliked: "accent", logo: "flat" });
  C.applyAppearanceTo(root, custom);
  assert.equal(props.size, Object.keys(custom.vars).length);
  assert.equal(attrs.get("data-logo"), "flat");
  attrs.set("data-theme", "dark");
  C.applyAppearanceTo(root, C.appearance(C.DEFAULT_APPEARANCE));
  assert.equal(props.size, 0);
  assert.deepEqual([...attrs.keys()], ["data-theme"], "other attributes are left alone");

  assert.equal(C.APPEARANCE_STORAGE_KEY, "tt.appearance");
  assert.deepEqual(C.parseAppearanceMirror(JSON.stringify(custom)), custom);
  assert.equal(C.parseAppearanceMirror(null), undefined);
  assert.equal(C.parseAppearanceMirror("{"), undefined);
  assert.deepEqual(C.parseAppearanceMirror(JSON.stringify({ vars: { "--tt-accent-l": "#123456", "--evil": "x",
    "--tt-accent-d": "url(javascript:1)" }, attrs: { onclick: "x", "data-logo": "flat" } })),
  { vars: { "--tt-accent-l": "#123456" }, attrs: { "data-logo": "flat" } });
});
