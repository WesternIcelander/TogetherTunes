// Play on several devices (docs/ui.md#alone-and-in-rooms "Play on several devices"): the DOM-free rules
// of the devices list (the player bar's devices button, the mobile Now Playing view's): the rows, their
// names, subtitles and check / dash, and what a click on a row or on the checkbox at the top sends.
// frame.ts draws it from the room socket's `devices` message (docs/api.md#websocket), room.ts keeps it.

/** One device of the person, as the receiving window sees it (the `devices` message's item). */
export interface DeviceItem {
  deviceId: string;
  /** `web`, `ios`, `android` or `desktop`. */
  kind: string;
  /** The name the user gave it, else the app's own; absent: the client's default. */
  name?: string;
  /** One of its windows plays. */
  active: boolean;
  /** It is this window's device (this browser). */
  thisDevice: boolean;
  /** This window is the device's active window. */
  thisWindow: boolean;
  /** The room it is in, when that isn't this window's room. */
  room?: string;
  /** It is in the person's alone room, and this window isn't. */
  alone?: boolean;
}

/** The `devices` message. */
export interface DeviceList {
  multiOutput: boolean;
  items: DeviceItem[];
}

export const WEB_DEVICE_NAME = "Web Browser";
export const THIS_DEVICE_TEXT = "This device";
export const MULTI_OUTPUT_TEXT = "Play on several devices at once";
export const PLAYBACK_TARGET_TEXT = "Play on a speaker or TV…";
export const DEVICES_TITLE = "Play on a device";

/** The default names of the apps' kinds (the app sends the OS's name, so these show rarely). */
const KIND_NAMES: Record<string, string> = { ios: "iPhone or iPad", android: "Android device", desktop: "Desktop app" };

function str(v: unknown): string | undefined {
  return typeof v === "string" && v !== "" ? v : undefined;
}

/** The `devices` message, checked (anything malformed is skipped); undefined when it isn't one. */
export function parseDevices(msg: Record<string, unknown>): DeviceList | undefined {
  const raw = msg["items"];
  if (!Array.isArray(raw)) return undefined;
  const items: DeviceItem[] = [];
  for (const r of raw) {
    if (r === null || typeof r !== "object") continue;
    const o = r as Record<string, unknown>;
    const deviceId = str(o["deviceId"]);
    if (deviceId === undefined) continue;
    const item: DeviceItem = {
      deviceId,
      kind: str(o["kind"]) ?? "web",
      active: o["active"] === true,
      thisDevice: o["thisDevice"] === true,
      thisWindow: o["thisWindow"] === true,
    };
    const name = str(o["name"]);
    if (name !== undefined) item.name = name;
    const room = str(o["room"]);
    if (room !== undefined) item.room = room;
    if (o["alone"] === true) item.alone = true;
    items.push(item);
  }
  return { multiOutput: msg["multiOutput"] === true, items };
}

/** A device's name in the list: the given one, else "Web Browser" (web) or the app kind's. */
export function deviceName(d: Pick<DeviceItem, "kind" | "name">): string {
  return d.name ?? KIND_NAMES[d.kind] ?? WEB_DEVICE_NAME;
}

/** What a row shows on its right. */
export type DeviceMark = "check" | "dash" | "none";

/** One row of the list. */
export interface DeviceRow {
  deviceId: string;
  name: string;
  /** Under the name: "This device" for this browser, the room another device is in (when it differs). */
  subtitle: string;
  mark: DeviceMark;
  /** For a checkbox-like row: true, false or "mixed" (the dash). */
  checked: boolean | "mixed";
  /** Clicking it does nothing (the device already plays and can't be turned off from here). */
  inert: boolean;
  /** The row's whole text for screen readers and its tooltip. */
  label: string;
}

/** Where another device is: its room's name, or "On its own" in the person's alone room. */
function whereText(d: DeviceItem): string {
  if (d.alone === true) return "On its own";
  return d.room ?? "";
}

/** The list's rows, in the server's order (the order the devices appeared). */
export function deviceRows(list: DeviceList): DeviceRow[] {
  return list.items.map((d) => {
    const mark: DeviceMark = !d.active ? "none" : d.thisDevice && !d.thisWindow ? "dash" : "check";
    const where = whereText(d);
    const subtitle = d.thisDevice ? (where !== "" ? THIS_DEVICE_TEXT + " · " + where : THIS_DEVICE_TEXT) : where;
    const action = deviceClick(list, d.deviceId);
    const name = deviceName(d);
    const state = mark === "check" ? "plays" : mark === "dash" ? "plays in another window" : "doesn't play";
    return {
      deviceId: d.deviceId, name, subtitle, mark,
      checked: mark === "check" ? true : mark === "dash" ? "mixed" : false,
      inert: action.kind === "none",
      label: name + (subtitle !== "" ? " (" + subtitle + ")" : "") + ": " + state,
    };
  });
}

/** What clicking a device's row does. */
export type DeviceAction =
  /** This browser's row while this window doesn't play: take the sound here, as "Move player here" does
   *  (`sound.claim` and the unlock in the same click). */
  | { kind: "move-here" }
  | { kind: "activate"; deviceId: string }
  | { kind: "deactivate"; deviceId: string }
  /** Nothing: it already plays (option off), or it is the last one playing. */
  | { kind: "none" };

/**
 * A click on a device's row. Option off: a device that doesn't play plays instead (`sound.activate`); one
 * that plays stays. Option on: toggles it (`sound.activate` / `sound.deactivate`); the last one playing
 * can't be turned off. This browser's row moves the sound to this window whenever this window doesn't
 * play (the dash, or the device not playing), so the browser's autoplay unlock happens in the click.
 */
export function deviceClick(list: DeviceList, deviceId: string): DeviceAction {
  const d = list.items.find((i) => i.deviceId === deviceId);
  if (d === undefined) return { kind: "none" };
  const playing = list.items.filter((i) => i.active).length;
  if (d.active && list.multiOutput && playing > 1 && !(d.thisDevice && !d.thisWindow)) {
    return { kind: "deactivate", deviceId };
  }
  if (d.thisDevice && !d.thisWindow) return { kind: "move-here" };
  if (d.active) return { kind: "none" };
  return { kind: "activate", deviceId };
}

/** The room socket message for a row's action (undefined for "move-here" and "none"). */
export function deviceMessage(a: DeviceAction): Record<string, unknown> | undefined {
  if (a.kind === "activate") return { type: "sound.activate", deviceId: a.deviceId };
  if (a.kind === "deactivate") return { type: "sound.deactivate", deviceId: a.deviceId };
  return undefined;
}

/** The checkbox at the top ("Play on several devices at once"). */
export function multiMessage(enabled: boolean): Record<string, unknown> {
  return { type: "sound.multi", enabled };
}

/** This window plays (its device is active through this window). */
export function thisWindowPlays(list: DeviceList | undefined): boolean {
  return list !== undefined && list.items.some((d) => d.thisDevice && d.thisWindow && d.active);
}

/** The browser's own picker for a speaker or TV, on the media element that plays. */
export type PlaybackTarget = "webkit" | "remote";

/** What a media element offers (typed loosely: neither API is in every browser or in TypeScript's DOM). */
export interface PlaybackTargetElement {
  webkitShowPlaybackTargetPicker?: unknown;
  remote?: { prompt?: unknown } | null;
}

/**
 * Which picker "Play on a speaker or TV…" can open: Safari's `webkitShowPlaybackTargetPicker()`, else
 * the Remote Playback API's `remote.prompt()`; none while this window doesn't play, without an element,
 * or while the player plays through Web Audio (the picker would take the element, whose sound then
 * doesn't go through the page's Web Audio graph: hidden rather than half working).
 */
export function playbackTarget(el: PlaybackTargetElement | undefined, plays: boolean, webAudio: boolean):
  PlaybackTarget | undefined {
  if (!plays || webAudio || el === undefined) return undefined;
  if (typeof el.webkitShowPlaybackTargetPicker === "function") return "webkit";
  if (el.remote !== undefined && el.remote !== null && typeof el.remote.prompt === "function") return "remote";
  return undefined;
}

/** This browser's name as the list shows it (Settings → This device fills its field with it; "" = default). */
export function thisDeviceName(list: DeviceList | undefined): string {
  const d = list?.items.find((i) => i.thisDevice);
  return d?.name ?? "";
}

/**
 * The body of `PUT /api/me/devices/{deviceId}` for the name typed in Settings → This device: trimmed,
 * whitespace collapsed; empty resets it (`null`, the list then says "Web Browser" again). The server
 * checks the rest (length, characters).
 */
export function deviceNameBody(typed: string): { name: string | null } {
  const name = typed.replace(/\s+/g, " ").trim();
  return { name: name === "" ? null : name };
}
