// The item page (/items/{id}, a direct link anyone may open; docs/libraries.md#visibility):
// metadata, cover, a player once the item is ready (signed-in users only: guests and anonymous
// visitors get no player and no media request, views.ts itemPlayerShown), the ingest job's status
// (and log, for those who may edit), and for users: add to / remove from the library, add to a playlist, edit
// the metadata, trim, purge (docs/ui.md "Item page"). Processing shows first while the job is queued
// or running, else at the bottom. For those who can trim, the player sits in the Trim section. The
// player follows the listener's volume and mute (volume.ts), and while it plays the room is ducked.
import { withClassification } from "./classifyprompt.js";
import { api, ApiError } from "./api.js";
import { allowedTypes, mediaTypeBody, mediaTypeLabel, stillImageWarning } from "./mediatypes.js";
import { button, formatDuration, formatTime, h, icon } from "./dom.js";
import {
  ingestBadge, itemPath, jobSummary, kindLabel, mediaPath, playlistPicker, removeFromLibrary, watchItem, type ItemPage,
  type JobView, type LibraryEntry, type Page,
} from "./media.js";
import { confirmModal } from "./modal.js";
import { currentRoom, viewScope } from "./nav.js";
import { doubleClickAction, songMenuEntries, type SongMenuEntry } from "./interactions.js";
import { prefs } from "./prefsclient.js";
import { findVideo, queueItem } from "./songmenu.js";
import { openMenu } from "./touch.js";
import { pickedText } from "./videosearch.js";
import { checkPasswordChange, loadMe, message, onReady, renderNav, type Me } from "./session.js";
import {
  audioEstimate, audioRange, audioTrimBody, currentRange, estimate, estimateText, formatTime as formatTrimTime,
  endAtPlayhead, fractionToMs, moveEnd, moveStart, msToFraction, parseTime, playerView, playheadMs,
  PREVIEW_END_MS, previewEndSpan, previewSpan, startAtPlayhead, trimBody, type Range, type TrimEstimate, type TrimView,
} from "./trim.js";
import { DUCK_OFF_EVENTS, DUCK_ON_EVENTS, listenerVolume, previewDuck, previewLevel } from "./volume.js";
import { itemPlayerShown, pinPath, pinText, viewPath, viewReporter } from "./views.js";
import {
  applyBody, ARTWORK_TYPES, artworkProblem, candidateText, coverChecked, NOTHING_FOUND, pickBody, reviewRows, sizeText,
  type LookupResult, type ReviewField,
} from "./lookup.js";
import {
  addProblem, externalText, invalidLinkText, LINK_TYPES, linkNames, linksBody, linkTypeLabel, moveLink, removeLink,
  sameLinks, type ItemLink, type LinkTarget, type LinkType,
} from "./links.js";
import {
  addName, detailRows, detailsBody, detailsInput, fieldOfError, initialArtists, moveName, removeName, type DetailsInput,
  type FieldErrors,
} from "./songdetails.js";

/**
 * This view's start (taken before any await): its signal stops the polling, the trim panels' timers
 * and the player when the shell takes the view away, and its elements are looked up inside the
 * view only, so an instance still finishing a request can't draw into the next item's view.
 */
const VIEW = viewScope(import.meta.url);
const SIGNAL = VIEW.signal;
const element = VIEW.element;

let me: Me;
let itemId = "";
let stopWatching: (() => void) | undefined;
/** The media element is kept across re-renders so playback isn't interrupted. */
let player: HTMLMediaElement | undefined;
let playerFor = "";
/** Reports a view when local playback starts (at most once a minute per item; views.ts). */
const reportView = viewReporter((id) => api("POST", viewPath(id)));
/** Whether the job log is expanded (undefined: the default, open for a failed item). */
let logOpen: boolean | undefined;
/** Whether "Edit details" is open: open by default, a user's close sticks while on the page. */
let editOpen = true;
/** Every player element this view made: each ducks the room while it plays (released when the view goes). */
const players: HTMLMediaElement[] = [];
/** A trim part's Preview or Preview end button. */
interface PreviewButton { el: HTMLButtonElement; reset(): void }

/** The preview button whose preview plays (it reads Stop), if any. */
let activePreview: PreviewButton | undefined;

/** A queued or running job (downloading, encoding). */
function busy(job: JobView | undefined): boolean {
  return job !== undefined && (job.state === "queued" || job.state === "running");
}

/**
 * Whether the Trim section shows (with the player in it): for those who can trim, while no job runs,
 * and never without a player (guests and anonymous visitors have none).
 */
function trimShown(item: ItemPage, job: JobView | undefined): boolean {
  return itemPlayerShown(me.kind, item.status) && item.you.canEdit && item.trim !== undefined && !busy(job);
}

/** The player at the listener's volume and mute (volume.ts). */
function applyLevel(el: HTMLMediaElement): void {
  const level = previewLevel(listenerVolume.get());
  try {
    el.volume = level.volume;
  } catch {
    // iOS: volume is read-only.
  }
  el.muted = level.muted;
}

function showError(e: unknown): void {
  if (SIGNAL.aborted) return;
  element("item-error").textContent = message(e);
}

function showNotice(text: string): void {
  if (SIGNAL.aborted) return;
  const notice = element("item-notice");
  notice.textContent = text;
  notice.hidden = text === "";
}

/** The id from `/items/{id}` (or `?id=` when the page is opened as a plain file). */
function idFromLocation(): string {
  const m = /^\/items\/([^/]+)\/?$/.exec(VIEW.path);
  if (m !== null && m[1] !== undefined) {
    try {
      return decodeURIComponent(m[1]);
    } catch {
      return "";
    }
  }
  return new URLSearchParams(VIEW.search).get("id") ?? "";
}

/** "14:32" today, else the date and time: when a change that can be undone was made. */
function changeTime(ms: number, now: Date = new Date()): string {
  const d = new Date(ms);
  const time = d.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
  return d.toDateString() === now.toDateString()
    ? time
    : d.toLocaleDateString([], { month: "short", day: "numeric" }) + " " + time;
}

/** The given nodes without the nulls. */
function nodes(...list: (Node | null)[]): Node[] {
  return list.filter((n): n is Node => n !== null);
}

function field(label: string, value: Node | string | undefined): HTMLElement | null {
  if (value === undefined || value === "") return null;
  return h("div", { class: "field" }, h("dt", { text: label }), h("dd", {}, value));
}

/**
 * The item's player (kept across re-renders), or undefined until the item is ready, and always for
 * guests and anonymous visitors (no media element, no media requested; views.ts itemPlayerShown).
 */
function ensurePlayer(item: ItemPage): HTMLMediaElement | undefined {
  if (!itemPlayerShown(me.kind, item.status)) {
    player = undefined;
    playerFor = "";
    return undefined;
  }
  const video = item.kind === "video" && !item.presentAsAudio;
  // The version's URL: a re-encode published while this plays doesn't change the bytes under it.
  const src = mediaPath(item.id, video ? "mezz.mp4" : "audio.m4a", item.mediaVersion);
  // A newer version only replaces a player that isn't playing; one in mid-play finishes on its version.
  const sameKind = player !== undefined && (player instanceof HTMLVideoElement) === video;
  if (player === undefined || (playerFor !== src && !(sameKind && !player.paused))) {
    player = video
      ? h("video", { controls: true, preload: "metadata", playsinline: true, src })
      : h("audio", { controls: true, preload: "none", src });
    const id = item.id;
    // Local playback outside a room is a view (docs/media-types.md#views-auto-delete-and-pins).
    player.addEventListener("play", () => reportView(id));
    const el = player;
    players.push(el);
    applyLevel(el);
    // While it plays, the room is silent (its own "ducked" mute; native controls' play counts too).
    for (const type of DUCK_ON_EVENTS) {
      el.addEventListener(type, () => { if (!SIGNAL.aborted) previewDuck.set(el, true); });
    }
    for (const type of DUCK_OFF_EVENTS) {
      el.addEventListener(type, () => {
        previewDuck.set(el, false);
        // A preview ends with it (at the range end, the native controls' pause, ...): Stop → Preview.
        if (el === player) activePreview?.reset();
      });
    }
    playerFor = src;
  }
  return player;
}

function renderJob(job: JobView | undefined, item: ItemPage): HTMLElement | null {
  if (job === undefined) return null;
  const running = busy(job);
  const box = h("section", { class: "panel" }, h("h2", { text: "Processing" }),
    h("p", {}, jobSummary(job)),
    running ? h("progress", { max: "1", value: String(job.progress) }) : null,
    h("p", { class: "muted small" }, "Queued " + formatTime(job.createdAt)
      + (job.startedAt !== undefined ? " · started " + formatTime(job.startedAt) : "")
      + (job.finishedAt !== undefined ? " · finished " + formatTime(job.finishedAt) : "")));
  if (job.log !== undefined && job.log !== "") {
    const details = h("details", {}, h("summary", { text: "Log" }), h("pre", { class: "job-log", text: job.log }));
    details.open = logOpen ?? item.status === "failed";
    details.addEventListener("toggle", () => { logOpen = details.open; });
    box.append(details);
  }
  // A finished job of a ready item is only of interest to those who may see the log.
  if (!running && item.status === "ready" && job.log === undefined) return null;
  return box;
}

/** A small button that isn't the form's submit. */
function smallButton(text: string, label: string, onClick: () => void, disabled = false): HTMLButtonElement {
  const b = h("button", { type: "button", class: "small", text, "aria-label": label, title: label, disabled });
  b.addEventListener("click", onClick);
  return b;
}

/**
 * The Artists field: one list of names (add, remove, reorder), never separate Artist and Artists
 * fields (docs/library-and-ingest.md#song-details). `names()` is the list as it stands.
 */
function artistsField(item: ItemPage, error: HTMLElement): { el: HTMLElement; names(): string[] } {
  let names = initialArtists(item);
  const list = h("div", { class: "artist-list" });
  const draw = (focus?: number): void => {
    const rows = names.map((name, i) => {
      const input = h("input", { maxlength: "300", value: name, "aria-label": "Artist " + (i + 1) });
      input.addEventListener("input", () => { names[i] = input.value; });
      return h("div", { class: "artist-row" }, input,
        smallButton("↑", "Move up", () => { names = moveName(names, i, -1); draw(i - 1); }, i === 0),
        smallButton("↓", "Move down", () => { names = moveName(names, i, 1); draw(i + 1); }, i === names.length - 1),
        smallButton("✕", "Remove", () => { names = removeName(names, i); draw(); }));
    });
    list.replaceChildren(...rows,
      smallButton("+ Add artist", "Add artist", () => { names = addName(names); draw(names.length - 1); }));
    if (focus !== undefined) rows[focus]?.querySelector("input")?.focus();
  };
  draw();
  const el = h("fieldset", { class: "artists" }, h("legend", { text: "Artists" }), list, error);
  return { el, names: () => names.slice() };
}

/**
 * Look up details (docs/library-and-ingest.md#looking-details-up-online): looks the item up in online
 * music catalogues, then shows the review (each found field with the item's value, a checkbox per
 * field, the found cover beside the current one) or, without an album, the albums to pick from.
 * Apply saves the checked fields with the normal edit, and the cover if checked.
 */
function lookupPanel(item: ItemPage, onSaved: (item: ItemPage) => void): HTMLElement {
  const out = h("div", { class: "lookup-result" });
  const error = h("p", { class: "error", role: "alert" });
  const path = "/api/items/" + encodeURIComponent(item.id);
  const run = async (body: unknown, trigger: HTMLButtonElement): Promise<void> => {
    error.textContent = "";
    trigger.disabled = true;
    out.replaceChildren(h("p", { class: "muted", text: "Looking up the details…" }));
    try {
      const r = await api<LookupResult>("POST", path + "/lookup", body);
      if (SIGNAL.aborted) return;
      show(r);
    } catch (e) {
      out.replaceChildren();
      error.textContent = message(e);
    } finally {
      trigger.disabled = false;
    }
  };
  const notice = (text: string | undefined): HTMLElement | null =>
    text === undefined ? null : h("p", { class: "muted", text });
  const show = (r: LookupResult): void => {
    if (r.result === "none") {
      out.replaceChildren(h("p", { text: NOTHING_FOUND + "." }), ...nodes(notice(r.notice)));
      return;
    }
    if (r.result === "albums") {
      const list = h("ul", { class: "lookup-albums" }, ...r.albums.map((c) => {
        const t = candidateText(c);
        const pick = h("button", { type: "button", class: "lookup-album" }, h("strong", { text: t.name }),
          t.detail !== "" ? h("span", { class: "muted", text: " " + t.detail }) : "");
        pick.addEventListener("click", () => { void run(pickBody(c), pick); });
        return h("li", {}, pick);
      }));
      out.replaceChildren(h("p", { text: r.albums.length === 0 ? NOTHING_FOUND + "."
        : "Which album is it on? Pick one to look its details up." }), list, ...nodes(notice(r.notice)));
      return;
    }
    const rows = reviewRows(item, r.details);
    const boxes = new Map<ReviewField, HTMLInputElement>();
    const table = h("table", { class: "lookup-review" },
      h("thead", {}, h("tr", {}, h("th", { text: "" }), h("th", { text: "Field" }), h("th", { text: "Now" }),
        h("th", { text: "Found" }))),
      h("tbody", {}, ...rows.map((row) => {
        let cell: HTMLElement;
        if (row.same) {
          cell = h("span", { class: "muted", text: "same", title: "The item already has this" });
        } else {
          const box = h("input", { type: "checkbox", checked: row.checked, "aria-label": "Use the found " + row.label });
          boxes.set(row.field, box);
          cell = box;
        }
        return h("tr", {}, h("td", {}, cell), h("th", { scope: "row", text: row.label }),
          h("td", { text: row.current === "" ? "—" : row.current }), h("td", { text: row.found }));
      })));
    let coverBox: HTMLInputElement | undefined;
    let coverRow: HTMLElement | null = null;
    if (r.cover !== undefined && item.status === "ready") {
      coverBox = h("input", { type: "checkbox", checked: coverChecked(item.hasCover) });
      const current = item.hasCover
        ? h("img", { class: "cover", alt: "Current cover", src: mediaPath(item.id, "cover.jpg", item.mediaVersion) })
        : h("span", { class: "muted", text: "No cover now" });
      coverRow = h("div", { class: "lookup-covers" },
        h("figure", {}, current, h("figcaption", { text: "Now" })),
        h("figure", {}, h("img", { class: "cover", alt: "Found cover", src: r.cover.url }),
          h("figcaption", { text: ["Found", sizeText(r.cover.width, r.cover.height)].filter((x) => x !== "").join(" · ") })),
        h("label", {}, coverBox, " Use the found cover"));
    }
    const apply = h("button", { type: "button", text: "Apply" });
    const cancel = h("button", { type: "button", text: "Cancel" });
    cancel.addEventListener("click", () => { out.replaceChildren(); });
    apply.addEventListener("click", () => {
      const checked = rows.filter((row) => boxes.get(row.field)?.checked === true).map((row) => row.field);
      const body = applyBody(r.details, checked, r.lookupToken);
      const useCover = coverBox?.checked === true;
      if (body === null && !useCover) {
        error.textContent = "Nothing is checked.";
        return;
      }
      error.textContent = "";
      apply.disabled = true;
      void (async () => {
        try {
          let updated: ItemPage | undefined;
          if (body !== null) updated = await api<ItemPage>("PATCH", path, body);
          if (useCover) updated = await api<ItemPage>("PUT", path + "/cover", { lookupToken: r.lookupToken });
          showNotice(useCover ? "Applied. The new cover shows once the card is made again." : "Applied.");
          if (updated !== undefined) onSaved(updated);
        } catch (e) {
          error.textContent = message(e);
        } finally {
          apply.disabled = false;
        }
      })();
    });
    out.replaceChildren(
      r.namesOnly === true ? h("p", { class: "muted", text: "Matched by names only: check that it's the right album." }) : "",
      ...nodes(notice(r.notice)),
      rows.length > 0 ? table : h("p", { text: "Nothing more than the item has." }),
      ...nodes(coverRow),
      h("div", { class: "row" }, apply, cancel));
  };
  const look = h("button", { type: "button", text: "Look up details",
    title: "Look up this song's details in online music catalogues" });
  look.addEventListener("click", () => { void run({}, look); });
  return h("div", { class: "lookup" }, look, error, out);
}

/**
 * Replace artwork (docs/library-and-ingest.md#cards): picks a JPEG, PNG or WebP image and sends it as
 * the item's new cover; the server scales it and makes the card again (card-only re-encode).
 */
function artworkPanel(item: ItemPage, onSaved: (item: ItemPage) => void): HTMLElement {
  const error = h("p", { class: "error", role: "alert" });
  const input = h("input", { type: "file", accept: ARTWORK_TYPES.join(","), hidden: true,
    "aria-label": "Artwork image" });
  const pick = h("button", { type: "button", text: "Replace artwork",
    title: "Use an image of your own as this item's cover" });
  pick.addEventListener("click", () => { input.click(); });
  input.addEventListener("change", () => {
    const file = input.files?.[0];
    input.value = "";
    if (file === undefined) return;
    const problem = artworkProblem(file);
    error.textContent = problem ?? "";
    if (problem !== undefined) return;
    pick.disabled = true;
    api<ItemPage>("PUT", "/api/items/" + encodeURIComponent(item.id) + "/cover", file)
      .then((updated) => {
        showNotice("Artwork replaced. The new cover shows once the card is made again.");
        onSaved(updated);
      })
      .catch((e: unknown) => { error.textContent = message(e); })
      .finally(() => { pick.disabled = false; });
  });
  return h("div", { class: "row artwork" }, pick, input, error);
}

/**
 * The Linked media section of the item page (docs/library-and-ingest.md#linked-media): music and
 * lyric videos with title and artist, linking to their item pages; external links with their label
 * or host, opening in a new tab.
 */
function linksSection(item: ItemPage): HTMLElement | null {
  const links = item.links ?? [];
  if (links.length === 0) return null;
  const names = linkNames(links);
  return h("section", { class: "panel linked-media" }, h("h2", { text: "Linked media" }),
    h("ul", { class: "link-list" }, ...links.map((l, i) => h("li", {},
      h("span", { class: "muted", text: (names[i] ?? linkTypeLabel(l.type)) + ": " }),
      ...linkNodes(l)))));
}

/** A link's title (an item page link, or the external link in a new tab) and artist. */
function linkNodes(l: ItemLink): Node[] {
  if (l.type === "external") {
    return [h("a", { href: l.url ?? "", target: "_blank", rel: "noopener noreferrer", text: externalText(l) })];
  }
  const t = l.item;
  if (t === undefined) return [];
  return nodes(h("a", { href: itemPath(t.id), text: t.title }),
    t.artist !== undefined && t.artist !== "" ? h("span", { class: "muted", text: " · " + t.artist }) : null,
    t.status === "purged" ? h("span", { class: "muted", text: " (media expired)" }) : null);
}

/** A library entry's item as a link target. */
function targetOf(e: { id: string; title: string; artist?: string; status: string; mediaType: string }): LinkTarget {
  const t: LinkTarget = { id: e.id, title: e.title, status: e.status, mediaType: e.mediaType };
  if (e.artist !== undefined) t.artist = e.artist;
  return t;
}

/**
 * Edit details → Linked media: the list (reorder, remove) and Add: the type; for a video type,
 * choose an item from your library (a search over it) or paste a link (imported like Add from link,
 * into your library); for External, a URL and an optional label. `links()` is the list as it stands;
 * it is saved with the details (`PUT /api/items/{id}/links`).
 */
function linksEditor(item: ItemPage): { el: HTMLElement; links(): ItemLink[] } {
  let links: ItemLink[] = (item.links ?? []).slice();
  const list = h("ul", { class: "link-list link-editor" });
  const error = h("p", { class: "error", role: "alert" });
  const draw = (): void => {
    const names = linkNames(links);
    list.replaceChildren(...links.map((l, i) => h("li", { class: "artist-row" },
      h("span", { class: "grow" }, h("span", { class: "muted", text: (names[i] ?? "") + ": " }), ...linkNodes(l)),
      smallButton("↑", "Move up", () => { links = moveLink(links, i, -1); draw(); }, i === 0),
      smallButton("↓", "Move down", () => { links = moveLink(links, i, 1); draw(); }, i === links.length - 1),
      smallButton("✕", "Remove", () => { links = removeLink(links, i); draw(); }))));
    if (links.length === 0) list.append(h("li", { class: "muted", text: "None yet." }));
  };
  const add = (l: ItemLink): boolean => {
    const problem = addProblem(item.id, links, l);
    error.textContent = problem ?? "";
    if (problem !== undefined) return false;
    links = links.concat([l]);
    draw();
    return true;
  };

  const type = h("select", { "aria-label": "Type" },
    ...LINK_TYPES.map((t) => h("option", { value: t, text: linkTypeLabel(t) })));
  // video types: choose from the library, or paste a link
  const search = h("input", { type: "search", placeholder: "Search your library", "aria-label": "Search your library",
    class: "grow" });
  const results = h("ul", { class: "link-results" });
  let searchSeq = 0;
  const runSearch = (): void => {
    const q = search.value.trim();
    const seq = ++searchSeq;
    if (q === "") {
      results.replaceChildren();
      return;
    }
    api<Page<LibraryEntry>>("GET", "/api/library?q=" + encodeURIComponent(q) + "&limit=10")
      .then((page) => {
        if (seq !== searchSeq || SIGNAL.aborted) return;
        const entries = page.items.filter((e) => e.item.id !== item.id);
        results.replaceChildren(...(entries.length === 0 ? [h("li", { class: "muted", text: "Nothing found." })]
          : entries.map((e) => {
            const pick = h("button", { type: "button", class: "link-pick" }, h("strong", { text: e.item.title }),
              e.item.artist !== undefined ? h("span", { class: "muted", text: " · " + e.item.artist }) : "");
            pick.addEventListener("click", () => {
              if (add({ type: type.value as LinkType, item: targetOf(e.item) })) {
                search.value = "";
                results.replaceChildren();
              }
            });
            return h("li", {}, pick);
          })));
      })
      .catch((e: unknown) => { if (seq === searchSeq) error.textContent = message(e); });
  };
  let searchTimer = 0;
  search.addEventListener("input", () => {
    window.clearTimeout(searchTimer);
    searchTimer = window.setTimeout(runSearch, 250);
  });
  search.addEventListener("keydown", (ev) => { if (ev.key === "Enter") { ev.preventDefault(); runSearch(); } });
  // text inputs (not type=url): a half-typed link here must not block the form's Save
  const paste = h("input", { type: "text", inputmode: "url", placeholder: "https://…", "aria-label": "Link to a video",
    class: "grow" });
  const status = h("p", { class: "muted small", role: "status" });
  const importLink = button("Add link", async () => {
    const url = paste.value.trim();
    if (url === "") return;
    error.textContent = "";
    status.textContent = "Looking up the link…";
    try {
      const r = await withClassification((c) => api<{ itemId: string; status: string }>("POST", "/api/imports/youtube",
        c === undefined ? { url, addToLibrary: true } : { url, addToLibrary: true, ...c }), url, true);
      if (r === null) return;
      const target = await api<ItemPage>("GET", "/api/items/" + encodeURIComponent(r.itemId));
      if (SIGNAL.aborted) return;
      if (add({ type: type.value as LinkType, item: targetOf(target) })) paste.value = "";
    } finally {
      status.textContent = "";
    }
  }, (e) => { status.textContent = ""; error.textContent = message(e); });
  const canImport = me.kind === "user" && me.permissions.indexOf("library.youtube") >= 0;
  const videoPart = h("div", { class: "link-add-video" },
    h("div", { class: "row" }, search), results,
    canImport ? h("div", { class: "row" }, paste, importLink) : null, status);
  // external: URL and label
  const url = h("input", { type: "text", inputmode: "url", placeholder: "https://…", "aria-label": "Link", class: "grow" });
  const label = h("input", { maxlength: "100", placeholder: "Label (optional)", "aria-label": "Label" });
  const addExternal = smallButton("Add", "Add the link", () => {
    if (add({ type: "external", url: url.value.trim(), label: label.value })) {
      url.value = "";
      label.value = "";
    }
  });
  const externalPart = h("div", { class: "row link-add-external" }, url, label, addExternal);
  // Enter in an Add field adds (instead of saving the whole form)
  for (const [input, go] of [[paste, importLink], [url, addExternal], [label, addExternal]] as const) {
    input.addEventListener("keydown", (ev) => { if (ev.key === "Enter") { ev.preventDefault(); go.click(); } });
  }
  const showPart = (): void => {
    const external = type.value === "external";
    videoPart.hidden = external;
    externalPart.hidden = !external;
    error.textContent = "";
  };
  type.addEventListener("change", showPart);
  showPart();
  draw();
  const el = h("fieldset", { class: "linked-media-editor" }, h("legend", { text: "Linked media" }), list,
    h("div", { class: "link-add" }, h("label", {}, "Add ", type), videoPart, externalPart), error);
  return { el, links: () => links.slice() };
}

function editForm(item: ItemPage, onSaved: (item: ItemPage) => void): HTMLElement {
  const start = detailsInput(item);
  /** The inline problem beside each song details field. */
  const fieldErrors = new Map<string, HTMLElement>();
  const fieldError = (name: string): HTMLElement => {
    const el = h("small", { class: "error field-error", role: "alert" });
    fieldErrors.set(name, el);
    return el;
  };
  const text = (label: string, name: keyof DetailsInput, extra: Record<string, string> = {}): HTMLElement =>
    h("label", {}, label, h("input", { name, maxlength: "300", value: start[name], ...extra }), fieldError(name));
  const pair = (label: string, name: keyof DetailsInput, total: keyof DetailsInput): HTMLElement =>
    h("div", { class: "of-pair" },
      h("label", {}, label, h("input", { name, inputmode: "numeric", value: start[name], size: "4" }), fieldError(name)),
      h("label", {}, "of", h("input", { name: total, inputmode: "numeric", value: start[total], size: "4" }),
        fieldError(total)));
  const artists = artistsField(item, fieldError("artists"));
  const linked = linksEditor(item);
  const form = h("form", { class: "form" },
    h("label", {}, "Title", h("input", { name: "title", required: true, maxlength: "300", value: item.title })),
    artists.el,
    h("label", {}, "Album", h("input", { name: "album", maxlength: "300", value: item.album ?? "" })),
    text("Album artist", "albumArtist"),
    pair("Track", "track", "trackTotal"),
    pair("Disc", "disc", "discTotal"),
    text("Release date", "date", { placeholder: "YYYY-MM-DD" }),
    text("Genre", "genre"),
    text("Label", "label"),
    text("Copyright", "copyright"),
    text("ISRC", "isrc", { placeholder: "CC-XXX-YY-NNNNN" }),
    text("Barcode (UPC/EAN)", "barcode", { inputmode: "numeric" }),
    item.kind === "video" || item.stillImage !== undefined
      ? h("label", {}, "Media type", h("select", { name: "mediaType" },
        ...allowedTypes(item.kind, item.stillImage !== undefined).map((t) => h("option", { value: t, text: mediaTypeLabel(t), selected: t === item.mediaType }))))
      : null,
    item.kind === "video" || item.stillImage !== undefined
      ? h("fieldset", {}, h("legend", { text: "Show episode (media type Show episode only)" },),
        h("label", {}, "Show name", h("input", { name: "showName", maxlength: "300", value: item.show?.name ?? "" })),
        h("label", {}, "Season", h("input", { name: "season", inputmode: "numeric", value: item.show?.season !== undefined ? String(item.show.season) : "" })),
        h("label", {}, "Episode", h("input", { name: "episode", inputmode: "numeric", value: item.show !== undefined ? String(item.show.episode) : "" })))
      : null,
    linked.el,
    h("button", { type: "submit", text: "Save" }));
  const error = h("p", { class: "error", role: "alert" });
  const showFieldErrors = (errors: FieldErrors): void => {
    for (const [name, el] of fieldErrors) el.textContent = errors[name as keyof FieldErrors] ?? "";
  };
  form.addEventListener("submit", (ev) => {
    ev.preventDefault();
    error.textContent = "";
    showFieldErrors({});
    const data = new FormData(form);
    const value = (name: string): string => String(data.get(name) ?? "");
    const details = detailsBody(item, artists.names(), {
      albumArtist: value("albumArtist"), track: value("track"), trackTotal: value("trackTotal"), disc: value("disc"),
      discTotal: value("discTotal"), isrc: value("isrc"), date: value("date"), genre: value("genre"),
      copyright: value("copyright"), label: value("label"), barcode: value("barcode"),
    });
    if ("errors" in details) {
      showFieldErrors(details.errors);
      error.textContent = "Check the fields marked above.";
      return;
    }
    const body: Record<string, unknown> = { title: value("title"), album: value("album"), ...details.body };
    if (item.kind === "video" || item.stillImage !== undefined) {
      const typed = mediaTypeBody(value("mediaType"), value("showName"), value("season"), value("episode"));
      if ("error" in typed) {
        error.textContent = typed.error;
        return;
      }
      Object.assign(body, typed.body);
    }
    const submit = form.querySelector<HTMLButtonElement>("button[type=submit]");
    if (submit !== null) submit.disabled = true;
    // the details, then the linked media when they changed (the whole list)
    const links = linked.links();
    const path = "/api/items/" + encodeURIComponent(item.id);
    api<ItemPage>("PATCH", path, body)
      .then(async (updated) => {
        if (!sameLinks(links, item.links ?? [])) {
          // a refused list keeps the form as it is (the details are saved), with the reason below
          showNotice("Details saved.");
          updated = await api<ItemPage>("PUT", path + "/links", linksBody(links));
        }
        showNotice("Saved.");
        onSaved(updated);
      })
      .catch((e: unknown) => {
        const field = e instanceof ApiError ? fieldOfError(e.code) : undefined;
        if (field !== undefined) showFieldErrors({ [field]: message(e) });
        error.textContent = e instanceof ApiError && e.code === "invalid_link"
          ? invalidLinkText(typeof e.details?.["reason"] === "string" ? e.details["reason"] as string : undefined)
          : message(e);
      })
      .finally(() => { if (submit !== null) submit.disabled = false; });
  });
  const details = h("details", { class: "panel" }, h("summary", { text: "Edit details" }),
    ...nodes(item.you.canLookUp === true ? lookupPanel(item, onSaved) : null,
      item.status === "ready" ? artworkPanel(item, onSaved) : null), form, error);
  details.open = editOpen;
  details.addEventListener("toggle", () => { editOpen = details.open; });
  return details;
}

/** Stops the trim panels' playhead and preview timers when the panels are replaced. */
let stopTrimPanels: (() => void)[] = [];

/** What one trim timeline edits (the video trim, or an audio trim). */
interface TimelineSpec {
  title: string;
  note: string;
  /** The timeline's length. */
  view: TrimView;
  current: Range;
  /** The player's span on the original's timeline (`playerView`). */
  player: TrimView;
  estimate: (range: Range) => TrimEstimate;
  body: (range: Range) => unknown;
  /** Extra controls (e.g. "Follow the video trim"). */
  extra?: HTMLElement | null;
}

/**
 * A trim timeline (docs/library-and-ingest.md#trim): a timeline of the original with start and end
 * handles (they move freely, frame-accurate), the playhead, typed timestamps, what Save will do,
 * Preview (plays the selection from the current version, no encode) and Save (queues the trim job).
 */
function timelinePanel(item: ItemPage, spec: TimelineSpec): HTMLElement {
  const view = spec.view;
  let range: Range = spec.current;
  const selection = h("div", { class: "trim-selection" });
  const startHandle = h("div", { class: "trim-handle", role: "slider", tabindex: "0", "aria-label": "Start" });
  const endHandle = h("div", { class: "trim-handle", role: "slider", tabindex: "0", "aria-label": "End" });
  const playhead = h("div", { class: "trim-playhead" });
  const bar = h("div", { class: "trim-bar" }, selection, playhead, startHandle, endHandle);
  const startInput = h("input", { name: "start", inputmode: "decimal", size: "10", "aria-label": "Start (m:ss.mmm)" });
  const endInput = h("input", { name: "end", inputmode: "decimal", size: "10", "aria-label": "End (m:ss.mmm)" });
  const hint = h("p", { class: "muted small" });
  const error = h("p", { class: "error", role: "alert" });
  const save = h("button", { type: "button", text: "Save" });

  const draw = (): void => {
    const a = msToFraction(range.startMs, view) * 100;
    const b = msToFraction(range.endMs, view) * 100;
    startHandle.style.left = a + "%";
    endHandle.style.left = b + "%";
    selection.style.left = a + "%";
    selection.style.width = Math.max(0, b - a) + "%";
    startInput.value = formatTrimTime(range.startMs);
    endInput.value = formatTrimTime(range.endMs);
    const e = spec.estimate(range);
    hint.textContent = estimateText(e);
    save.disabled = e.kind === "none";
  };
  const fractionAt = (clientX: number): number => {
    const box = bar.getBoundingClientRect();
    return box.width <= 0 ? 0 : (clientX - box.left) / box.width;
  };
  const drag = (handle: HTMLElement, move: (ms: number) => void): void => {
    handle.addEventListener("pointerdown", (ev) => {
      ev.preventDefault();
      handle.setPointerCapture(ev.pointerId);
      const onMove = (e: PointerEvent): void => { move(fractionToMs(fractionAt(e.clientX), view)); draw(); };
      const onUp = (): void => {
        handle.removeEventListener("pointermove", onMove);
        handle.removeEventListener("pointerup", onUp);
        handle.removeEventListener("pointercancel", onUp);
      };
      handle.addEventListener("pointermove", onMove);
      handle.addEventListener("pointerup", onUp);
      handle.addEventListener("pointercancel", onUp);
    });
  };
  drag(startHandle, (ms) => { range = moveStart(range, ms); });
  drag(endHandle, (ms) => { range = moveEnd(range, ms, view); });
  // arrow keys: one frame (1/30 s)
  const step = (handle: "start" | "end", dir: number): void => {
    if (handle === "start") range = moveStart(range, range.startMs + dir * (1000 / 30));
    else range = moveEnd(range, range.endMs + dir * (1000 / 30), view);
    draw();
  };
  for (const [el, which] of [[startHandle, "start"], [endHandle, "end"]] as const) {
    el.addEventListener("keydown", (ev) => {
      if (ev.key === "ArrowLeft" || ev.key === "ArrowRight") {
        ev.preventDefault();
        step(which, ev.key === "ArrowLeft" ? -1 : 1);
      }
    });
  }
  const typed = (input: HTMLInputElement, apply: (ms: number) => void): void => {
    input.addEventListener("change", () => {
      const ms = parseTime(input.value);
      error.textContent = ms === undefined ? "Type a time as m:ss.mmm, e.g. 1:05.250." : "";
      if (ms !== undefined) apply(ms);
      draw();
    });
  };
  typed(startInput, (ms) => { range = moveStart(range, ms); });
  typed(endInput, (ms) => { range = moveEnd(range, ms, view); });

  // the playhead follows the player (its time is on the current version)
  let previewEnd: number | undefined;
  /**
   * A preview button (Preview: the whole selection; Preview end: its last 8 s). While its preview
   * plays it reads Stop; only one button (of all parts) is the active preview at a time.
   */
  const previewButton = (label: string, spanOf: (range: Range) => { fromS: number; toS: number } | undefined): PreviewButton => {
    const btn = h("button", { type: "button", text: label });
    const ctl: PreviewButton = {
      el: btn,
      /** This preview stopped (or another one started): Stop turns back into the label. */
      reset(): void {
        btn.textContent = label;
        if (activePreview !== ctl) return;
        previewEnd = undefined;
        activePreview = undefined;
      },
    };
    btn.addEventListener("click", () => {
      const p = player;
      if (activePreview === ctl) {
        // Stop: pauses at once (the pause event resets the button too).
        p?.pause();
        ctl.reset();
        return;
      }
      const span = spanOf(range);
      if (span === undefined || p === undefined) {
        error.textContent = "The current version has none of the selection to preview; Save makes it.";
        return;
      }
      error.textContent = "";
      activePreview?.reset();
      activePreview = ctl;
      btn.textContent = "Stop";
      p.currentTime = span.fromS;
      previewEnd = span.toS;
      p.play().catch((e: unknown) => {
        ctl.reset();
        error.textContent = message(e);
      });
    });
    return ctl;
  };
  const preview = previewButton("Preview", (r) => previewSpan(spec.player, r));
  const previewEndButton = previewButton("Preview end", (r) => previewEndSpan(spec.player, r, PREVIEW_END_MS));
  const timer = window.setInterval(() => {
    const p = player;
    if (p === undefined) return;
    playhead.style.left = msToFraction(playheadMs(spec.player, p.currentTime), view) * 100 + "%";
    if (previewEnd !== undefined && p.currentTime >= previewEnd) {
      p.pause();
      activePreview?.reset();
    }
  }, 100);
  stopTrimPanels.push(() => { window.clearInterval(timer); preview.reset(); previewEndButton.reset(); });

  // Set start / Set end: the player's position (on the original's timeline, as the playhead shows it).
  const atPlayhead = (set: (p: HTMLMediaElement) => void): void => {
    const p = player;
    if (p === undefined) {
      error.textContent = "There is no player to take the position from.";
      return;
    }
    error.textContent = "";
    set(p);
    draw();
  };
  const setStart = h("button", { type: "button", text: "Set start", title: "Start at the player's position" });
  setStart.addEventListener("click", () => atPlayhead((p) => { range = startAtPlayhead(range, spec.player, p.currentTime); }));
  const setEnd = h("button", { type: "button", text: "Set end", title: "End at the player's position" });
  setEnd.addEventListener("click", () => atPlayhead((p) => { range = endAtPlayhead(range, spec.player, p.currentTime, view); }));
  save.addEventListener("click", () => {
    error.textContent = "";
    save.disabled = true;
    postTrim(item, spec.body(range)).catch((e: unknown) => { error.textContent = message(e); save.disabled = false; });
  });

  draw();
  return h("div", { class: "trim-part" }, h("h3", { text: spec.title }),
    h("p", { class: "muted small", text: (spec.note === "" ? "" : spec.note + " ") + "Times are on the original file (" + formatTrimTime(view.originalMs) + " long)." }),
    bar,
    h("div", { class: "row" },
      h("label", {}, "Start ", startInput), setStart, h("label", {}, "End ", endInput), setEnd),
    hint,
    h("div", { class: "row" }, preview.el, previewEndButton.el, save, spec.extra ?? null),
    error);
}

async function postTrim(item: ItemPage, body: unknown): Promise<void> {
  await api<ItemPage>("POST", "/api/items/" + encodeURIComponent(item.id) + "/trim", body);
  showNotice("Trim saved: the item is being encoded. It keeps playing the current version until then.");
  await refresh();
}

/**
 * The trim panels: for a video, "Trim video" and the audio-only rooms' range (docs/library-and-ingest.md#audio-trim);
 * for an audio item, "Trim audio".
 */
function trimPanels(item: ItemPage, view: TrimView): HTMLElement[] {
  const video = item.kind === "video";
  const audioPanel = timelinePanel(item, {
    title: video ? "Trim audio for audio-only rooms" : "Trim audio",
    note: video
      ? "Audio-only rooms play this range of the video's audio (" + (view.audioStartMs === undefined
        ? "now the same as the video" : "now " + formatTrimTime(view.audioOnlyMs ?? 0) + " long")
        + "); other rooms play the video's own audio."
      : "The audio is encoded again from the original for this range; the original is kept.",
    view: { ...view, videoStartMs: 0 },
    current: audioRange(view, video),
    player: playerView(view, video),
    estimate: (range) => audioEstimate(view, video, range),
    body: (range) => audioTrimBody(view, range),
    extra: view.audioStartMs !== undefined
      ? button(video ? "Follow the video trim" : "Remove the trim",
        async () => { await postTrim(item, audioTrimBody(view, undefined)); }, (e) => { showNotice(message(e)); })
      : null,
  });
  if (!video) return [audioPanel];
  return [timelinePanel(item, {
    title: "Trim video",
    note: "",
    view,
    current: currentRange(view),
    player: view,
    estimate: (range) => estimate(view, range),
    body: (range) => trimBody(view, range),
  }), audioPanel];
}

/** Stops the trim parts' timers (and their previews' Stop state). */
function stopTrim(): void {
  for (const stop of stopTrimPanels) stop();
  stopTrimPanels = [];
}

/**
 * The Trim section: the player and the trim parts. A video's player is on the left half and the parts
 * on the right (main.css stacks them, video on top, on narrow windows and mobile); an audio player
 * stays above the parts. The player is moved in (not recreated), so it keeps playing.
 */
function trimSection(item: ItemPage, view: TrimView): HTMLElement {
  const slot = h("div", { class: "player", id: "item-trim-player" });
  if (player !== undefined) slot.append(player);
  const video = item.kind === "video" && !item.presentAsAudio;
  return h("section", { class: "panel trim-section" }, h("h2", { text: "Trim" }),
    h("div", { class: video ? "trim-cols trim-video" : "trim-cols" }, slot,
      h("div", { class: "trim-parts" }, ...trimPanels(item, view))));
}

/** Adds `itemId` to the room open here (a request; alone Play now or Add to Queue) and says so. */
async function addHere(itemId: string, title: string, how: "request" | "queue" | "playNow", before = ""):
    Promise<void> {
  const room = currentRoom();
  if (room === undefined) {
    showNotice(before + "Open a room first to add it to the queue.");
    return;
  }
  const outcome = await queueItem(room, itemId, how);
  showNotice(before + (outcome === "playing" ? "Playing " + title + "."
    : title + (outcome === "suggested" ? " suggested to " : " added to ") + room.name() + "."));
}

/**
 * The item page's ⋯ menu (docs/library-and-ingest.md#linked-media): with a room open, Add to Queue
 * (alone Play now and Add to Queue) for the item and each linked music or lyric video, its external
 * links, and Find a music video… when it has no linked video (signed-in users with YouTube imports).
 */
function openItemMenu(item: ItemPage, anchor: HTMLElement): void {
  const room = currentRoom();
  const alone = room?.state()?.room.alone === true;
  const signedIn = me.kind === "user";
  const entries = songMenuEntries({ room: room !== undefined, alone, list: "item", signedIn,
    youtube: me.kind === "user" && me.permissions.indexOf("library.youtube") >= 0, links: item.links ?? [] });
  if (entries.length === 0) {
    showNotice("Open a room first to add it to the queue.");
    return;
  }
  openMenu(anchor, entries.map((e) => ({ label: e.label, action: () => {
    runMenuEntry(item, e, alone).catch(showError);
  } })), item.title);
}

async function runMenuEntry(item: ItemPage, e: SongMenuEntry, alone: boolean): Promise<void> {
  showError("");
  switch (e.kind) {
    case "song":
      if (e.action === "request" || e.action === "queue" || e.action === "playNow") {
        await addHere(item.id, item.title, e.action);
      }
      return;
    case "request":
    case "queue":
    case "playNow": {
      const target = (item.links ?? []).find((l) => l.item?.id === e.itemId)?.item;
      await addHere(e.itemId, target?.title ?? "", e.kind);
      return;
    }
    case "open":
      window.open(e.url, "_blank", "noopener,noreferrer");
      return;
    case "findVideo": {
      const found = await findVideo(item);
      if (found === null || SIGNAL.aborted) return;
      await refresh();
      showNotice(pickedText(found, item.title));
      if (currentRoom() === undefined) return;
      const how = doubleClickAction(alone, alone ? await prefs.load().then((p) => p.doubleClickAlone, () => undefined)
        : undefined);
      await addHere(found.itemId, found.title, how, pickedText(found, item.title) + " ");
      return;
    }
  }
}

function render(item: ItemPage, job: JobView | undefined): void {
  if (SIGNAL.aborted) return;
  document.title = item.title + " · TogetherTunes";
  const body = element("item-body");
  // Only ask for a cover the item has (not every item has one).
  const cover = h("img", { class: "cover", alt: "" });
  cover.hidden = !item.hasCover;
  if (item.hasCover) cover.setAttribute("src", mediaPath(item.id, "cover.jpg", item.mediaVersion));
  cover.addEventListener("error", () => { cover.hidden = true; });
  const badge = ingestBadge(item.status, job);
  const source = item.source === "youtube" && item.youtubeId !== undefined
    ? h("a", { href: "https://www.youtube.com/watch?v=" + encodeURIComponent(item.youtubeId), rel: "noopener noreferrer",
      target: "_blank", text: "YouTube" })
    : "Upload";

  const actions = h("div", { class: "row item-actions" });
  if (me.kind === "user") {
    if (item.you.inLibrary) {
      actions.append(button("Remove from my library", async () => {
        if (!await removeFromLibrary(item.id, VIEW.signal)) return;
        showNotice("Removed from your library.");
        await refresh();
      }, showError));
    } else if (item.status !== "failed" || item.source === "youtube") {
      actions.append(button(item.status === "purged" && item.source === "youtube" ? "Fetch again and add to my library"
        : "Add to my library", async () => {
        if (await withClassification((c) => api("PUT", "/api/library/" + encodeURIComponent(item.id), c),
          item.title) === null) return;
        showNotice("Added to your library.");
        await refresh();
      }, showError));
    }
    actions.append(playlistPicker(item.id, (text, e) => {
      if (e !== undefined) showError(e);
      else showNotice(text);
    }));
  }
  // the song menu (⋯): add it or one of its linked media to the room, Find a music video…
  const more = h("button", { type: "button", class: "icon item-more", title: "More",
    "aria-label": "More for " + item.title, "aria-haspopup": "true" }, icon("more"));
  more.addEventListener("click", () => openItemMenu(item, more));
  actions.append(more);
  actions.append(button("Copy link", async () => {
    const url = location.origin + "/items/" + encodeURIComponent(item.id);
    try {
      await navigator.clipboard.writeText(url);
      showNotice("Link copied.");
    } catch {
      showNotice(url);
    }
  }, showError));
  if (item.you.canRetry === true) {
    // A YouTube fetch that failed is often temporary (network, throttling, an outdated yt-dlp).
    actions.append(button("Retry", async () => {
      await api("POST", "/api/items/" + encodeURIComponent(item.id) + "/retry");
      showNotice("Fetching it again.");
      await refresh();
    }, showError));
  }
  if (item.undo !== undefined) {
    // Goes back to the previous version of the media (kept for a while after a change); the change
    // undone is kept in turn, so the undo can itself be undone.
    actions.append(button("Undo the change from " + changeTime(item.undo.changedAt), async () => {
      await api("POST", "/api/items/" + encodeURIComponent(item.id) + "/undo");
      showNotice("Undone.");
      await refresh();
    }, showError));
  }
  if (item.you.canPin === true) {
    actions.append(button(item.pinned !== undefined ? "Unpin" : "Pin", async () => {
      await api(item.pinned !== undefined ? "DELETE" : "PUT", pinPath(item.id));
      showNotice(item.pinned !== undefined ? "Unpinned." : "Pinned: its media is never deleted automatically.");
      await refresh();
    }, showError));
  }
  if (item.you.canPurge && item.status !== "purged") {
    actions.append(button("Purge media", async () => {
      if (!(await confirmModal("Delete this item's media files from the server now? Its entry stays, as \"media expired\".",
        { okLabel: "Delete", danger: true, signal: VIEW.signal }))) return;
      await api("DELETE", "/api/items/" + encodeURIComponent(item.id));
      showNotice("Purged.");
      await refresh();
    }, showError, "danger"));
  }
  if (item.you.canDeleteRecord === true) {
    actions.append(button("Delete record", async () => {
      if (!(await confirmModal("Delete this item entirely, as if it had never existed? Its media, its entries in every library,"
        + " playlist and room history, and its jobs go. This can't be undone.",
        { okLabel: "Delete", danger: true, signal: VIEW.signal }))) return;
      await api("DELETE", "/api/admin/items/" + encodeURIComponent(item.id));
      player?.pause();
      body.replaceChildren(h("p", { text: "The item's record was deleted." }));
      element("item-forms").replaceChildren();
      element("item-job").replaceChildren();
      showNotice("Deleted.");
    }, showError, "danger"));
  }

  // The player: in the Trim section when it shows (moved there without restarting), else here.
  const p = ensurePlayer(item);
  let playerBox: HTMLElement | null = null;
  if (p !== undefined) {
    if (trimShown(item, job)) {
      const slot = VIEW.find("item-trim-player");
      if (slot !== null && p.parentElement !== slot) slot.replaceChildren(p);
    } else {
      playerBox = h("div", { class: "player" }, p);
    }
  }
  // Processing: first while the job is queued or running, else at the bottom (after the forms).
  const jobBox = renderJob(job, item);
  const jobFirst = busy(job);
  element("item-job").replaceChildren(...nodes(jobFirst ? null : jobBox));

  body.replaceChildren(...nodes(
    h("div", { class: "item-head" }, cover,
      h("div", {},
        h("h1", {}, item.title, badge !== null ? " " : "", badge),
        item.artist !== undefined ? h("p", { class: "item-artist", text: item.artist }) : null,
        h("dl", { class: "fields" },
          field("Album", item.album),
          ...detailRows(item).map(([label, value]) => field(label, value)),
          field("Length", formatDuration(item.durationMs)),
          field("Kind", kindLabel(item)),
          field("Source", source),
          field("Added", formatTime(item.addedAt)),
          field("Pinned", pinText(item.pinned, formatTime))))),
    item.status === "failed" && item.error !== undefined ? h("p", { class: "error", text: "Ingest failed: " + item.error }) : null,
    item.stillImage !== undefined
      ? h("p", { class: "error", text: stillImageWarning(item.source, formatTime(item.stillImage.videoDeletedAt)) })
      : null,
    item.status === "failed" && item.source !== "youtube"
      ? h("p", { class: "muted", text: "A failed upload's file isn't kept, so it can't be retried: upload the file again." })
      : null,
    item.status === "purged"
      ? h("p", { class: "muted", text: item.source === "youtube"
          ? "Media expired. Adding it to your library fetches it from YouTube again."
          : "Media expired. Upload the file again to restore it." })
      : null,
    jobFirst ? jobBox : null,
    playerBox,
    actions,
    linksSection(item)));
}

/**
 * The edit and trim forms, in their own container so the status polling (which re-renders the
 * rest) doesn't throw away what the user is typing.
 */
function renderForms(item: ItemPage, job: JobView | undefined): void {
  if (SIGNAL.aborted) return;
  stopTrim();
  element("item-forms").replaceChildren(
    ...nodes(item.you.canEdit ? editForm(item, (updated) => { render(updated, job); renderForms(updated, job); }) : null,
      trimShown(item, job) && item.trim !== undefined ? trimSection(item, item.trim) : null));
}

function formsKeyOf(item: ItemPage, job: JobView | undefined): string {
  return JSON.stringify([item.mediaVersion, item.status, item.trim ?? null, busy(job)]);
}

async function refresh(): Promise<void> {
  stopWatching?.();
  if (SIGNAL.aborted) return;
  await new Promise<void>((resolve) => {
    // Taken away before the first answer: nothing more to wait for.
    SIGNAL.addEventListener("abort", () => resolve(), { once: true });
    let first = true;
    let formsKey = "";
    stopWatching = watchItem(itemId, ({ item, job }) => {
      render(item, job);
      // The forms are kept while polling (so typing isn't lost), but follow a finished trim job
      // or a new version: the trim panel shows again with the new settings.
      const key = formsKeyOf(item, job);
      if (first) {
        first = false;
        formsKey = key;
        renderForms(item, job);
        resolve();
      } else if (key !== formsKey) {
        formsKey = key;
        renderForms(item, job);
      }
    }, (e) => {
      if (first) {
        first = false;
        stopWatching?.();
        if (e instanceof ApiError && e.status === 404) {
          element("item-forms").replaceChildren();
          element("item-job").replaceChildren();
          element("item-body").replaceChildren(h("h1", { text: "Not found" }),
            h("p", { text: "There is no item at this link." }));
        } else {
          showError(e);
        }
        resolve();
      }
    }, SIGNAL);
  });
}

async function start(): Promise<void> {
  try {
    me = await loadMe();
  } catch (e) {
    if (!SIGNAL.aborted) element("item-status").textContent = message(e);
    return;
  }
  if (SIGNAL.aborted) return;
  if (!checkPasswordChange(me)) return;
  renderNav(me);
  itemId = idFromLocation();
  element("item-status").hidden = true;
  if (itemId === "") {
    element("item-body").replaceChildren(h("h1", { text: "Not found" }));
    return;
  }
  await refresh();
}

// The player follows the listener's volume and mute, live while the player bar's slider moves.
listenerVolume.subscribe(() => { if (player !== undefined) applyLevel(player); }, SIGNAL);

// Taken away: the polling stops (watchItem has the signal), and so do the trim panels' timers and the
// player, and the room is no longer ducked.
SIGNAL.addEventListener("abort", () => {
  stopTrim();
  player?.pause();
  for (const el of players) previewDuck.set(el, false);
}, { once: true });

onReady(start);
