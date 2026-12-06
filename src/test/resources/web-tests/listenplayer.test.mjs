// ListenPlayer (web/src/listen.ts) with fake media elements: the muted fallback while the browser
// blocks sound (docs/rooms.md#listen-mode). Run by ListenJsTest; LISTEN_JS is the compiled module.
import { test } from "node:test";
import assert from "node:assert/strict";
import { pathToFileURL } from "node:url";

/** What the fake browser allows: "all", "muted" (muted autoplay only), "none" (block audio and video). */
let policy = "muted";
/** Server clock (ms) for the player. */
let serverMs = 0;
const timers = [];

class FakeMedia {
  constructor(tag) {
    this.tag = tag;
    this.listeners = {};
    this.attrs = {};
    this.paused = true;
    this.muted = false;
    this.volume = 1;
    this.readyState = 0;
    this.seeking = false;
    this.duration = NaN;
    this.playbackRate = 1;
    this.hidden = false;
    this.preload = "";
    this.className = "";
    this.error = null;
    this.buffered = { length: 0, start: () => 0, end: () => 0 };
    this._time = 0;
    this.seeks = 0;
    this.plays = 0;
    this.refused = 0;
  }
  get currentTime() { return this._time; }
  set currentTime(v) { this._time = v; this.seeks++; }
  set src(url) { this.attrs.src = url; this.readyState = 4; this.duration = 60; this._time = 0; }
  get src() { return this.attrs.src ?? ""; }
  setAttribute(k, v) { this.attrs[k] = v; }
  getAttribute(k) { return k in this.attrs ? this.attrs[k] : null; }
  removeAttribute(k) { delete this.attrs[k]; if (k === "src") { this.readyState = 0; this.duration = NaN; } }
  addEventListener(type, l) { (this.listeners[type] ??= []).push(l); }
  play() {
    this.plays++;
    if (policy === "all" || (policy === "muted" && this.muted)) {
      this.paused = false;
      return Promise.resolve();
    }
    this.refused++;
    const e = new Error("play() not allowed");
    e.name = "NotAllowedError";
    return Promise.reject(e);
  }
  pause() { this.paused = true; }
  load() {}
  remove() {}
  canPlayType() { return "maybe"; }
}
class FakeVideo extends FakeMedia {}

const elements = [];
globalThis.HTMLMediaElement = FakeMedia;
globalThis.HTMLVideoElement = FakeVideo;
globalThis.window = {
  setInterval: () => 0,
  clearInterval: () => undefined,
  setTimeout: (f) => { timers.push(f); return timers.length; },
  clearTimeout: () => undefined,
  addEventListener: () => undefined,
};
globalThis.document = {
  visibilityState: "visible",
  addEventListener: () => undefined,
  createElement: (tag) => {
    const el = tag === "video" ? new FakeVideo(tag) : new FakeMedia(tag);
    elements.push(el);
    return el;
  },
};

const { ListenPlayer } = await import(pathToFileURL(process.env.LISTEN_JS).href);

const flush = () => new Promise((r) => setImmediate(r));

function item(id, kind) {
  return { id, kind, status: "ready", durationMs: 60000, title: id,
    videoUrl: kind === "video" ? "/m/" + id + "/mezz.mp4" : undefined, audioUrl: "/m/" + id + "/audio.m4a" };
}

function stateWith(cur, next, anchorServerMs = 0) {
  return {
    version: 1, room: {}, presence: {}, suggestions: [], history: [],
    timeline: { state: "playing", entryId: cur.entryId, anchorServerMs, anchorPositionMs: 0,
      next: next === undefined ? undefined : { entryId: next.entryId, startsAtServerMs: anchorServerMs + 60000, committed: false } },
    current: { entryId: cur.entryId, status: "ready", item: cur.item, addedAt: 0 },
    queue: next === undefined ? [] : [{ entryId: next.entryId, status: "ready", item: next.item, addedAt: 0,
      votes: 0, pinned: false, yourVote: 0 }],
  };
}

function setup(p = "muted", hooks = {}) {
  policy = p;
  serverMs = 10000;
  elements.length = 0;
  const overlayListeners = {};
  const button = { textContent: "" };
  const overlay = { hidden: true, addEventListener: (t, l) => { overlayListeners[t] = l; }, querySelector: () => button };
  const container = { hidden: true, append: () => undefined };
  const player = new ListenPlayer(container, overlay, () => serverMs, false, "rate", false, hooks);
  return { player, overlay, container, click: () => overlayListeners.click() };
}

/** Moves time forward: playing elements advance with the server clock, then a tick. */
function advance(player, ms) {
  serverMs += ms;
  for (const el of elements) if (!el.paused) el._time += ms / 1000;
  player.tick();
}

const playingVideo = () => elements.find((e) => e instanceof FakeVideo && !e.paused);

test("a refused video plays muted, in sync, behind the overlay; the click unmutes without a seek", async () => {
  const { player, overlay, click } = setup("muted");
  player.update(stateWith({ entryId: "e1", item: item("v1", "video") }, undefined, 10000));
  await flush();
  await flush();
  const v = playingVideo();
  assert.ok(v, "the video plays");
  assert.equal(v.muted, true);
  assert.equal(v.refused, 1, "one refused unmuted play, then muted");
  assert.equal(overlay.hidden, false, "the overlay shows");
  assert.equal(player.debug().blocked, true);
  for (let i = 0; i < 20; i++) advance(player, 250);
  await flush();
  const drift = player.debug().driftMs;
  assert.ok(Math.abs(drift) < 50, "in sync: " + drift);
  assert.ok(v.currentTime > 4.5, "advances while muted: " + v.currentTime);
  const seeks = v.seeks;
  policy = "all"; // the click is a gesture
  click();
  await flush();
  assert.equal(v.muted, false, "unmuted by the click");
  assert.equal(v.paused, false);
  assert.equal(v.seeks, seeks, "no seek");
  assert.equal(overlay.hidden, true);
  assert.equal(player.debug().blocked, false);
});

test("the listener's own mute is kept across the unlock and never unlocks", async () => {
  const { player, click } = setup("muted");
  player.setMuted(true);
  player.update(stateWith({ entryId: "e1", item: item("v1", "video") }, undefined, 10000));
  await flush();
  await flush();
  const v = playingVideo();
  assert.equal(v.muted, true);
  assert.equal(player.debug().blocked, true, "the listener's mute doesn't count as unlocked");
  policy = "all";
  click();
  await flush();
  assert.equal(v.muted, false, "the blocked mute is lifted");
  assert.equal(player.muted, true, "the listener's mute stays");
  assert.equal(v.volume, 0, "silent through the listener's mute");
  player.setMuted(false);
  assert.equal(v.volume, 1);
});

test("the next video starts muted while sound is blocked; an audio item waits as before", async () => {
  const { player, overlay } = setup("muted");
  const e1 = { entryId: "e1", item: item("v1", "video") };
  const e2 = { entryId: "e2", item: item("v2", "video") };
  const e3 = { entryId: "e3", item: item("a3", "audio") };
  player.update(stateWith(e1, e2, 10000));
  await flush();
  await flush();
  const first = playingVideo();
  assert.equal(first.muted, true);
  // Near the end: the next video is preloaded (paused).
  serverMs = 10000 + 55000;
  first._time = 55;
  player.tick();
  const preload = elements.find((e) => e instanceof FakeVideo && e !== first && e.src.includes("v2"));
  assert.ok(preload, "preloaded");
  assert.equal(preload.paused, true);
  // The next entry starts.
  player.update(stateWith(e2, e3, serverMs));
  await flush();
  await flush();
  assert.equal(preload.paused, false, "the preloaded video plays");
  assert.equal(preload.muted, true);
  assert.equal(preload.refused, 0, "muted before its first play");
  assert.equal(overlay.hidden, false);
  // An audio item: refused and paused, as without the fallback.
  player.update(stateWith(e3, undefined, serverMs));
  await flush();
  await flush();
  const audio = elements.find((e) => !(e instanceof FakeVideo) && e.src.includes("a3"));
  assert.equal(audio.paused, true);
  assert.equal(audio.muted, false);
  assert.ok(audio.refused >= 1);
  assert.equal(overlay.hidden, false);
});

test("switching to audio only and back while blocked-muted", async () => {
  const { player } = setup("muted");
  const e1 = { entryId: "e1", item: item("v1", "video") };
  player.update(stateWith(e1, undefined, 10000));
  await flush();
  await flush();
  advance(player, 1000);
  player.setAudioOnly(true);
  await flush();
  await flush();
  assert.equal(elements.filter((e) => e instanceof FakeVideo && !e.paused).length, 0, "no video plays");
  const refusedBefore = elements.reduce((n, e) => n + e.refused, 0);
  player.setAudioOnly(false);
  await flush();
  await flush();
  const v = playingVideo();
  assert.ok(v, "the video plays again");
  assert.equal(v.muted, true);
  assert.equal(elements.reduce((n, e) => n + e.refused, 0) - refusedBefore, 0, "muted before its play");
  advance(player, 250);
  assert.ok(Math.abs(player.debug().driftMs) < 50);
});

test("where muted play is refused too, the video waits paused and unmuted for the click", async () => {
  const { player, overlay, click } = setup("none");
  player.update(stateWith({ entryId: "e1", item: item("v1", "video") }, undefined, 10000));
  await flush();
  await flush();
  const v = elements.find((e) => e instanceof FakeVideo && e.src.includes("v1"));
  assert.equal(v.paused, true);
  assert.equal(v.muted, false);
  assert.equal(v.refused, 2, "unmuted, then muted");
  assert.equal(player.debug().mutedRefused, true);
  assert.equal(overlay.hidden, false);
  advance(player, 250);
  await flush();
  assert.equal(v.muted, false, "retried with sound, not muted");
  policy = "all";
  click();
  await flush();
  assert.equal(v.paused, false);
  assert.equal(v.muted, false);
  assert.equal(overlay.hidden, true);
});

test("a preview ducks the room: silent and in sync, separate from the listener's own mute and volume", async () => {
  const { player } = setup("all");
  player.update(stateWith({ entryId: "e1", item: item("v1", "video") }, undefined, 10000));
  await flush();
  await flush();
  const v = playingVideo();
  assert.ok(v, "the video plays");
  player.setVolume(0.5);
  assert.equal(v.volume, 0.5);
  player.setDucked(true);
  assert.equal(player.ducked, true);
  assert.equal(v.volume, 0, "silent while ducked");
  assert.equal(player.muted, false, "the listener's mute isn't touched");
  assert.equal(player.volume, 0.5, "nor the volume");
  assert.equal(player.debug().ducked, true);
  for (let i = 0; i < 8; i++) advance(player, 250);
  assert.equal(v.paused, false, "keeps playing");
  assert.ok(Math.abs(player.debug().driftMs) < 50, "in sync while ducked");
  // the volume moves while ducked: still silent, and heard at the new volume afterwards
  player.setVolume(0.25);
  assert.equal(v.volume, 0);
  player.setDucked(false);
  assert.equal(v.volume, 0.25, "unducked: the listener's volume again");
  // the listener's own mute outlasts the duck, and the duck outlasts an unmute
  player.setMuted(true);
  player.setDucked(true);
  player.setDucked(false);
  assert.equal(v.volume, 0, "still muted by the listener");
  assert.equal(player.muted, true);
  player.setDucked(true);
  player.setMuted(false);
  assert.equal(v.volume, 0, "still ducked");
  assert.equal(player.ducked, true, "unmuting doesn't lift the duck");
  player.setDucked(false);
  assert.equal(v.volume, 0.25);
  assert.equal(v.muted, false, "the element's own muted flag (the blocked mute) isn't used");
});

test("another window has the sound: no media loaded; Move player here loads, seeks and plays in the gesture", async () => {
  let claims = 0;
  const { player, overlay, container, click } = setup("all", { claimSound: () => { claims++; } });
  const e1 = { entryId: "e1", item: item("v1", "video") };
  const e2 = { entryId: "e2", item: item("v2", "video") };
  player.update(stateWith(e1, e2, 10000));
  await flush();
  await flush();
  const v = playingVideo();
  assert.ok(v, "the video plays");
  player.setVolume(0.5);
  assert.equal(overlay.hidden, true);
  // released: every source dropped, nothing plays, the card with Move player here
  player.setSoundHolder("elsewhere");
  assert.equal(player.soundHolder, "elsewhere");
  assert.equal(elements.filter((e) => e.getAttribute("src") !== null).length, 0, "no element has a source");
  assert.equal(v.paused, true);
  assert.equal(container.hidden, true, "no video shows");
  assert.equal(overlay.hidden, false, "the overlay shows");
  assert.equal(overlay.querySelector("button").textContent, "Move player here");
  assert.equal(player.heard, false, "the system media controls belong to the other window");
  assert.equal(player.muted, false, "the listener's own mute isn't touched");
  assert.equal(player.volume, 0.5, "nor the volume");
  // the room goes on: still nothing loaded, also near the end (no preload)
  for (let i = 0; i < 8; i++) advance(player, 250);
  serverMs = 10000 + 55000;
  player.tick();
  assert.equal(elements.filter((e) => e.getAttribute("src") !== null).length, 0, "no preload either");
  // paused: the button stays (something to move); nothing current: gone
  const paused = stateWith(e1, e2, 10000);
  paused.timeline.state = "paused";
  player.update(paused);
  assert.equal(overlay.hidden, false, "Move player here also while paused");
  const empty = stateWith(e1, undefined, 10000);
  delete empty.current;
  empty.timeline.entryId = undefined;
  player.update(empty);
  assert.equal(overlay.hidden, true, "nothing to play");
  // the click claims the sound, loads the current entry, seeks to the room's position and plays
  serverMs = 10000 + 20000;
  player.update(stateWith(e1, e2, 10000));
  click();
  await flush();
  assert.equal(claims, 1, "sound.claim sent once");
  assert.equal(player.soundHolder, "here");
  const now = playingVideo();
  assert.ok(now, "plays again after the click");
  assert.ok(now.src.includes("v1"));
  assert.ok(Math.abs(now.currentTime - 20) < 0.5, "at the room's position: " + now.currentTime);
  assert.equal(now.volume, 0.5, "heard at the listener's volume");
  assert.equal(overlay.hidden, true);
  assert.equal(container.hidden, false);
  assert.equal(player.heard, true);
  // released again, then the socket says this window has it (a reload of the holder): plays without a click
  player.setSoundHolder("elsewhere");
  assert.equal(elements.filter((e) => e.getAttribute("src") !== null).length, 0);
  player.setSoundHolder("here");
  await flush();
  assert.ok(playingVideo(), "plays");
  assert.equal(overlay.hidden, true);
  assert.equal(claims, 1, "no claim without a click");
});

test("audio only: Move player here loads the audio, never the video", async () => {
  const { player, click } = setup("all", { claimSound: () => undefined });
  player.setAudioOnly(true);
  player.setSoundHolder("elsewhere");
  player.update(stateWith({ entryId: "e1", item: item("v1", "video") }, undefined, 10000));
  assert.equal(elements.filter((e) => e.getAttribute("src") !== null).length, 0);
  click();
  await flush();
  const loaded = elements.filter((e) => e.getAttribute("src") !== null);
  assert.equal(loaded.length, 1);
  assert.ok(loaded[0].src.endsWith("audio.m4a"), loaded[0].src);
  assert.equal(loaded[0].paused, false);
});

test("before the room socket says who has the sound, nothing loads and no button shows", async () => {
  const { player, overlay } = setup("all");
  player.setSoundHolder("unknown");
  player.update(stateWith({ entryId: "e1", item: item("v1", "video") }, undefined, 10000));
  await flush();
  assert.equal(elements.filter((e) => e.getAttribute("src") !== null).length, 0);
  assert.equal(overlay.hidden, true);
  player.setSoundHolder("here");
  await flush();
  await flush();
  assert.ok(playingVideo(), "the first window plays without a click");
});

test("another window's sound and the listener's own mute are independent", async () => {
  let claims = 0;
  const { player, overlay, click } = setup("all", { claimSound: () => { claims++; } });
  player.setMuted(true);
  player.setSoundHolder("elsewhere");
  player.update(stateWith({ entryId: "e1", item: item("v1", "video") }, undefined, 10000));
  click();
  await flush();
  const v = playingVideo();
  assert.equal(claims, 1);
  assert.equal(player.muted, true, "the click doesn't lift the listener's mute");
  assert.equal(v.volume, 0, "still muted by the listener");
  assert.equal(overlay.hidden, true);
  player.setSoundHolder("elsewhere");
  player.setMuted(false);
  assert.equal(player.soundHolder, "elsewhere", "unmuting doesn't take the player from the other window");
  assert.equal(elements.filter((e) => e.getAttribute("src") !== null).length, 0);
});

test("blocked by the browser and another window has the sound: Move player here does both", async () => {
  let claims = 0;
  const { player, overlay, click } = setup("muted", { claimSound: () => { claims++; } });
  player.update(stateWith({ entryId: "e1", item: item("v1", "video") }, undefined, 10000));
  await flush();
  await flush();
  assert.equal(playingVideo().muted, true, "blocked mute");
  assert.equal(overlay.querySelector("button").textContent, "Click to enable sound");
  player.setSoundHolder("elsewhere");
  assert.equal(overlay.hidden, false);
  assert.equal(overlay.querySelector("button").textContent, "Move player here", "Move player here wins");
  policy = "all";
  click();
  await flush();
  const v = playingVideo();
  assert.equal(claims, 1);
  assert.equal(v.muted, false, "unlocked in the same gesture");
  assert.equal(v.volume, 1);
  assert.equal(overlay.hidden, true);
  assert.equal(player.debug().blocked, false);
});

test("the planned next entry starts at its time without a message from the server (docs/rooms.md#planned-next)", async () => {
  const { player } = setup("all");
  const cur = { entryId: "e1", item: item("a1", "audio") };
  const next = { entryId: "e2", item: item("a2", "audio") };
  const s = stateWith(cur, next, 10000);
  s.timeline.next = { entryId: "e2", startsAtServerMs: 70000, committed: false };
  player.update(s);
  await flush();
  const first = elements.find((e) => !e.paused);
  assert.equal(first.src, "/m/a1/audio.m4a");
  for (let i = 0; i < 4 * 55; i++) advance(player, 250); // 55 s in: the next entry is preloaded
  await flush();
  const preloaded = elements.find((e) => e.src === "/m/a2/audio.m4a");
  assert.ok(preloaded, "preloaded: " + JSON.stringify(player.debug().preloaded));
  assert.equal(preloaded.paused, true);
  s.timeline.next = { ...s.timeline.next, committed: true };
  player.update(s);
  for (let i = 0; i < 4 * 5 - 1; i++) advance(player, 250); // 69.75 s: still the first one
  assert.equal(preloaded.paused, true);
  advance(player, 250); // 70 s: its planned start, and no new state from the server
  await flush();
  assert.equal(preloaded.paused, false, "started by itself");
  assert.equal(first.src, "", "the ended one is emptied");
  advance(player, 250);
  assert.ok(Math.abs(player.debug().driftMs) < 50, "in sync with the planned start: " + player.debug().driftMs);
  // the server's state confirms it: same entry and anchor, nothing reloads or seeks
  const seeks = preloaded.seeks;
  const confirmed = stateWith(next, undefined, 70000);
  confirmed.version = 2;
  player.update(confirmed);
  advance(player, 250);
  await flush();
  assert.equal(preloaded.paused, false);
  assert.equal(preloaded.src, "/m/a2/audio.m4a");
  assert.equal(preloaded.seeks, seeks, "no seek");
});
