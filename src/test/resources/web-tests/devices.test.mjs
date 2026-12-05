// devices.ts: play on several devices, the devices list's rules (docs/ui.md). Run by ListenJsTest;
// DEVICES_JS is the compiled module.
import { test } from "node:test";
import assert from "node:assert/strict";
import { pathToFileURL } from "node:url";

const m = await import(pathToFileURL(process.env.DEVICES_JS).href);

const dev = (id, more = {}) => ({ deviceId: id, kind: "web", active: false, thisDevice: false, thisWindow: false, ...more });

test("the message is checked: malformed items are skipped, missing flags are false", () => {
  assert.equal(m.parseDevices({ type: "devices" }), undefined);
  const list = m.parseDevices({ type: "devices", multiOutput: true, items: [
    { deviceId: "aaaaaaaa", kind: "ios", name: "Siggi's iPhone", active: true, room: "Lounge", extra: 1 },
    { kind: "web" }, null, "x",
    { deviceId: "bbbbbbbb", active: "yes", thisDevice: true, thisWindow: true, alone: true, name: "" },
  ] });
  assert.deepEqual(list, { multiOutput: true, items: [
    { deviceId: "aaaaaaaa", kind: "ios", name: "Siggi's iPhone", active: true, thisDevice: false, thisWindow: false, room: "Lounge" },
    { deviceId: "bbbbbbbb", kind: "web", active: false, thisDevice: true, thisWindow: true, alone: true },
  ] });
  assert.equal(m.parseDevices({ items: [] }).multiOutput, false);
});

test("names: the given one, else Web Browser for the web, else the app kind's", () => {
  assert.equal(m.deviceName({ kind: "web" }), "Web Browser");
  assert.equal(m.deviceName({ kind: "web", name: "Desk" }), "Desk");
  assert.equal(m.deviceName({ kind: "android" }), "Android device");
  assert.equal(m.deviceName({ kind: "something" }), "Web Browser");
});

test("rows: This device, the other device's room, check and dash", () => {
  const list = { multiOutput: false, items: [
    dev("here0000", { thisDevice: true, active: true, thisWindow: false }),
    dev("phone000", { kind: "ios", name: "Phone", room: "Lounge" }),
    dev("tablet00", { kind: "android", alone: true }),
  ] };
  const rows = m.deviceRows(list);
  assert.deepEqual(rows.map((r) => [r.name, r.subtitle, r.mark, r.checked, r.inert]), [
    ["Web Browser", "This device", "dash", "mixed", false],
    ["Phone", "Lounge", "none", false, false],
    ["Android device", "On its own", "none", false, false],
  ]);
  assert.equal(rows[0].label, "Web Browser (This device): plays in another window");
  assert.equal(rows[1].label, "Phone (Lounge): doesn't play");
  // this window plays: a check, and with the option off a click does nothing
  const mine = m.deviceRows({ multiOutput: false, items: [dev("here0000", { thisDevice: true, active: true, thisWindow: true })] });
  assert.deepEqual([mine[0].mark, mine[0].checked, mine[0].inert], ["check", true, true]);
  assert.equal(mine[0].label, "Web Browser (This device): plays");
  // this device in another room
  assert.equal(m.deviceRows({ multiOutput: false, items: [dev("x0000000", { thisDevice: true, room: "Lounge" })] })[0].subtitle,
    "This device · Lounge");
});

test("a click with the option off: another device plays instead, a playing one stays", () => {
  const list = { multiOutput: false, items: [
    dev("here0000", { thisDevice: true, thisWindow: true, active: true }),
    dev("phone000"),
  ] };
  assert.deepEqual(m.deviceClick(list, "phone000"), { kind: "activate", deviceId: "phone000" });
  assert.deepEqual(m.deviceMessage(m.deviceClick(list, "phone000")), { type: "sound.activate", deviceId: "phone000" });
  assert.deepEqual(m.deviceClick(list, "here0000"), { kind: "none" });
  assert.equal(m.deviceMessage({ kind: "none" }), undefined);
  assert.deepEqual(m.deviceClick(list, "nope0000"), { kind: "none" });
});

test("this browser's row moves the sound here whenever this window doesn't play (the dash's click)", () => {
  const dash = { multiOutput: false, items: [dev("here0000", { thisDevice: true, active: true }), dev("phone000")] };
  assert.deepEqual(m.deviceClick(dash, "here0000"), { kind: "move-here" });
  assert.equal(m.deviceMessage({ kind: "move-here" }), undefined);
  const elsewhere = { multiOutput: false, items: [dev("here0000", { thisDevice: true }), dev("phone000", { active: true })] };
  assert.deepEqual(m.deviceClick(elsewhere, "here0000"), { kind: "move-here" });
  // option on, the dash, another device playing too: still moves here (never turns the browser off)
  const multi = { multiOutput: true, items: [dev("here0000", { thisDevice: true, active: true }), dev("phone000", { active: true })] };
  assert.deepEqual(m.deviceClick(multi, "here0000"), { kind: "move-here" });
});

test("a click with the option on toggles; the last one playing can't be turned off", () => {
  const two = { multiOutput: true, items: [
    dev("here0000", { thisDevice: true, thisWindow: true, active: true }),
    dev("phone000", { active: true }),
    dev("tv000000"),
  ] };
  assert.deepEqual(m.deviceClick(two, "phone000"), { kind: "deactivate", deviceId: "phone000" });
  assert.deepEqual(m.deviceMessage(m.deviceClick(two, "phone000")), { type: "sound.deactivate", deviceId: "phone000" });
  assert.deepEqual(m.deviceClick(two, "here0000"), { kind: "deactivate", deviceId: "here0000" });
  assert.deepEqual(m.deviceClick(two, "tv000000"), { kind: "activate", deviceId: "tv000000" });
  const one = { multiOutput: true, items: [dev("here0000", { thisDevice: true }), dev("phone000", { active: true })] };
  assert.deepEqual(m.deviceClick(one, "phone000"), { kind: "none" });
  assert.equal(m.deviceRows(one)[1].inert, true);
});

test("the checkbox, this window playing, the name field", () => {
  assert.deepEqual(m.multiMessage(true), { type: "sound.multi", enabled: true });
  assert.deepEqual(m.multiMessage(false), { type: "sound.multi", enabled: false });
  assert.equal(m.thisWindowPlays(undefined), false);
  assert.equal(m.thisWindowPlays({ multiOutput: false, items: [dev("a0000000", { thisDevice: true, active: true })] }), false);
  assert.equal(m.thisWindowPlays({ multiOutput: false, items: [dev("a0000000", { thisDevice: true, thisWindow: true, active: true })] }), true);
  assert.equal(m.thisDeviceName(undefined), "");
  assert.equal(m.thisDeviceName({ multiOutput: false, items: [dev("a0000000"), dev("b0000000", { thisDevice: true, name: "Desk" })] }), "Desk");
  assert.equal(m.thisDeviceName({ multiOutput: false, items: [dev("b0000000", { thisDevice: true })] }), "");
  assert.deepEqual(m.deviceNameBody("  Living   room "), { name: "Living room" });
  assert.deepEqual(m.deviceNameBody("   "), { name: null });
});

test("Play on a speaker or TV: Safari's picker, else Remote Playback; only while this window plays without Web Audio", () => {
  const webkit = { webkitShowPlaybackTargetPicker() {} };
  const remote = { remote: { prompt() {} } };
  assert.equal(m.playbackTarget(webkit, true, false), "webkit");
  assert.equal(m.playbackTarget({ ...remote, ...webkit }, true, false), "webkit");
  assert.equal(m.playbackTarget(remote, true, false), "remote");
  assert.equal(m.playbackTarget(remote, false, false), undefined);
  assert.equal(m.playbackTarget(remote, true, true), undefined);
  assert.equal(m.playbackTarget(undefined, true, false), undefined);
  assert.equal(m.playbackTarget({ remote: null }, true, false), undefined);
  assert.equal(m.playbackTarget({}, true, false), undefined);
  assert.equal(m.PLAYBACK_TARGET_TEXT, "Play on a speaker or TV…");
  assert.equal(m.MULTI_OUTPUT_TEXT, "Play on several devices at once");
});
