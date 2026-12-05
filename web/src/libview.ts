// The desktop layout's middle lists (docs/ui.md#layout-desktop), the `list` view of the router:
// - All My Songs (/songs): the caller's audio and music videos, newest first, with "+ Add from link"
//   (library only);
// - Movies (/movies) and Videos (/videos): the caller's items of that media type, newest first;
// - Shows (/shows): the shows, each opening its seasons and episodes (/shows?show=<name>);
// - Liked Songs (/liked) and a playlist (/playlists/{id}; another person's playlist selected for
//   autoplay in the room with ?room=): cover, name, song count and total time, "+ Add from link"
//   (own playlists) and "Add All: In Order / Shuffled" into the current room's queue;
// - Uncategorized Items (/uncategorized) and the search results (/search?q=, the whole server,
//   the caller's own library first).
// Rows: #, cover, title and artist, album, date added, time and a ⋯ menu (also on right-click and
// long press). On narrow windows (docs/ui.md#mobile-narrow-windows) only #, cover, title and artist
// show, and **Select** turns on the Select mode: checkboxes on the rows and a bar with Add to Queue
// (the selected songs, in the list's order). Interactions (docs/ui.md#interaction-rules-all-layouts,
// rules in the DOM-free interactions.ts): double-click (double-tap) a row requests the song in the
// room open here, or alone does what the user setting `doubleClickAlone` says (play it now or queue
// it); on the desktop a click selects a row, Ctrl/Cmd-click toggles one and Shift-click selects a
// range, and the selection bar's Add to Queue adds them in list order. The title link opens the item
// page after a moment (a double-click cancels it). Drag and drop (desktop; rules in the DOM-free
// dragdrop.ts): rows drag out (the selected rows together when the dragged one is selected) to a
// playlist, the queue, …; an own playlist's (or Liked Songs') rows take drops at a position: its
// own entries move, songs from elsewhere are added, files are uploaded into it (filedrop.ts) and a
// link opens Add from link (addlink.ts). All My Songs, Movies, Shows, Videos and Uncategorized Items
// take files and links without a position (the whole list highlighted, never reordered): files are
// uploaded into the library with the view's type (filedrop.ts dropFilesInLibrary), a link opens Add
// from link with that type preset. The server enforces every rule.
// Sorting (rules in the DOM-free listsort.ts): every list but a show's episodes has clickable column
// headings (a click sorts by that column, a second click flips the order, an arrow and aria-sort on
// the sorted one); # is the list's own order and the default. The paged lists ask the server to sort
// (sort=, order=); a playlist is sorted here. Only on # ascending can a playlist be reordered by
// dragging; sorted otherwise, drops from elsewhere go to its end. The sort is remembered per list in
// localStorage.
// Edits of an own playlist (and Liked Songs) show at once (rules in the DOM-free playlistedit.ts): an
// add, a move or a remove changes the rows straight away and is sent with the hash the list should
// have afterwards; on a match nothing more happens, otherwise the server's list replaces the rows (in
// place); a refused change reloads the list in place and shows the error. Adds from files or links
// finish later and reload the list in place.
import { prefs } from "./prefsclient.js";
import { openAddLink, openAddLinkTo } from "./addlink.js";
import { api, ApiError } from "./api.js";
import { withClassification } from "./classifyprompt.js";
import { draggable, dropZone } from "./dnd.js";
import { draggedKeys, libraryAccepts, moveIsNoop, playlistDrop, type DragPayload, type LibraryTarget } from "./dragdrop.js";
import { dropFiles, dropFilesInLibrary } from "./filedrop.js";
import { contentScrollTop, formatDuration, h, icon, scrollContentTo } from "./dom.js";
import { rowCoverFile } from "./coverurl.js";
import { coverNoneClass } from "./icons.js";
import { ariaSort, canReorder, COLUMN_LABELS, DEFAULT_SORT, nextSort, parseSort, serializeSort, sortableColumns,
  sortArrow, sortParams, sortRows, sortStorageKey, type SortColumn, type SortState } from "./listsort.js";
import { itemPath, mediaPath, type ItemStatus, type ItemSummary, type LibraryEntry, type Page,
  type PlaylistDetail } from "./media.js";
import type { MediaType } from "./mediatypes.js";
import { knownItem, PlaylistEdits, rememberItem, type EditAnswer, type EditEntry, type EditRequest } from "./playlistedit.js";
import { clickSelect, doubleClickAction, OPEN_CLICK_DELAY_MS, selectionText, songMenuEntries, toggleKey,
  type DoubleClickAction, type SongList } from "./interactions.js";
import { findVideo, itemLinks, queueItem } from "./songmenu.js";
import { pickedText } from "./videosearch.js";
import { MOBILE_QUERY, Selection, selectedText } from "./mobile.js";
import { currentRoom, navigate, refreshLibrary, viewScope, type ShellRoom } from "./nav.js";
import { confirmModal } from "./modal.js";
import { copyText } from "./outputspanel.js";
import { formatTotal, songCount, totalDuration } from "./panels.js";
import type { ItemLink } from "./links.js";
import { routeOf, type ListName } from "./router.js";
import { seasonLabel } from "./shows.js";
import { message, onReady, renderNav, requireUser, type MeUser } from "./session.js";
import { songTitleAttrs } from "./playingmark.js";
import { onLongPress, openMenu, type MenuItem } from "./touch.js";
import { youtubeRows } from "./ytrows.js";
import { canSearchYoutube, NO_YOUTUBE_RESULTS, PAGE_LIMIT, youtubeErrorText, youtubeSearchPath,
  type YoutubeResult } from "./ytsearch.js";

/** A row of the table: the item, and when it was added here (absent for search results). */
interface Row {
  item: ItemSummary;
  addedAt?: number;
  /**
   * The playlist entry's row key (playlists and Liked Songs): its entry id, or a local key while an
   * add isn't answered yet (playlistedit.ts).
   */
  entryId?: string;
  /** The number shown in # (a playlist's entry: its place in the playlist); else the row's place. */
  num?: number;
}

/**
 * This view's start (before any await): which list it shows (`location` may already be the next
 * view's), its signal for listeners, drags and timers, and its elements only, so a stale instance
 * finishing a request can't draw into the list shown after it.
 */
const VIEW = viewScope(import.meta.url);
const element = VIEW.element;

const PAGE_SIZE = 100;

let cursor: string | undefined;
let loadMore: (() => Promise<void>) | undefined;
let shownRows = 0;
/** The items of the rows shown, by row key (its number). */
const rowItems: Record<string, ItemSummary> = {};
/** The playlist entries' keys (playlistedit.ts) of the rows shown, by row key (playlists and Liked Songs). */
const rowEntries: Record<string, string> = {};
/** The Select mode (touch): on; and what is selected (row keys; on the desktop by click, too). */
let selecting = false;
const selection = new Selection();
/** The desktop multi-select's anchor (the last row clicked without Shift). */
let anchor: string | undefined;
/** Which kind of list is shown (for the song menu), and the playlist's id. */
let songList: SongList = "library";
let listPlaylistId: string | undefined;
/** The own playlist shown, as a drop target, and the view its drop zone was set up for. */
let dropPlaylist: PlaylistDetail | undefined;
let dropZoneSignal: AbortSignal | undefined;
/** The title link waiting to be followed (a double-click on the row cancels it). */
let linkTimer: number | undefined;
/** The signed-in user (the lists are for users only). */
let me: MeUser | undefined;
/** The list's sort, the columns it can be sorted by (none: not sortable) and where it is remembered. */
let listSort: SortState = DEFAULT_SORT;
let sortColumns: readonly SortColumn[] | undefined;
let sortKey: string | undefined;
/** Sorts chosen while this page is open (localStorage may be unavailable). */
const chosenSorts = new Map<string, SortState>();

/** The remembered sort of the list stored under `key`, the default if none (or storage fails). */
function loadSort(key: string, columns: readonly SortColumn[]): SortState {
  const chosen = chosenSorts.get(key);
  if (chosen !== undefined) return chosen;
  try {
    return parseSort(localStorage.getItem(key), columns);
  } catch {
    return DEFAULT_SORT;
  }
}

function saveSort(key: string, s: SortState): void {
  chosenSorts.set(key, s);
  try {
    const text = serializeSort(s);
    if (text === null) localStorage.removeItem(key);
    else localStorage.setItem(key, text);
  } catch {
    // Not remembered beyond this page.
  }
}

/** A click on a column heading: sort by it (or flip it), remember that, and show the list again. */
function chooseSort(column: SortColumn): void {
  listSort = nextSort(listSort, column);
  if (sortKey !== undefined) saveSort(sortKey, listSort);
  if (editing !== undefined) {
    // A playlist is sorted here: drawn again from its rows, no reload.
    drawHead();
    redraw();
    return;
  }
  restart();
}

/** The column headings: buttons for the sortable columns, the arrow and aria-sort on the sorted one. */
function drawHead(): void {
  const head = element("list-table").querySelector("thead");
  if (head === null) return;
  head.querySelectorAll<HTMLTableCellElement>("th[data-col]").forEach((th) => {
    const cols = (th.dataset["col"] ?? "").split(" ") as SortColumn[];
    const usable = sortColumns === undefined ? [] : cols.filter((c) => (sortColumns ?? []).indexOf(c) >= 0);
    if (usable.length === 0) {
      th.removeAttribute("aria-sort");
      th.replaceChildren(COLUMN_LABELS[cols[0] ?? "title"]);
      return;
    }
    const parts: (Node | string)[] = [];
    usable.forEach((c, i) => {
      if (i > 0) parts.push(" · ");
      const arrow = sortArrow(listSort, c);
      const b = h("button", { type: "button", class: "sort-head", "data-sort": c, title: "Sort by " + COLUMN_LABELS[c] },
        COLUMN_LABELS[c], arrow === "" ? null : h("span", { class: "sort-arrow", "aria-hidden": "true", text: " " + arrow }));
      b.addEventListener("click", () => chooseSort(c));
      parts.push(b);
    });
    th.replaceChildren(...parts);
    th.setAttribute("aria-sort", ariaSort(listSort, usable));
  });
}

function mobile(): boolean {
  return typeof window.matchMedia === "function" && window.matchMedia(MOBILE_QUERY).matches;
}

/** The user setting `doubleClickAlone` (`/api/me/settings`, from the page's shared preferences store). */
function aloneSetting(): Promise<string | undefined> {
  return prefs.load().then((p) => p.doubleClickAlone, () => undefined);
}

function showError(e: unknown): void {
  if (VIEW.signal.aborted) return;
  element("list-error").textContent = e === "" ? "" : message(e);
}

function notice(text: string): void {
  if (VIEW.signal.aborted) return;
  const n = element("list-notice");
  n.textContent = text;
  n.hidden = text === "";
}

function dateText(ms: number | undefined): string {
  if (ms === undefined) return "";
  return new Date(ms).toLocaleDateString(undefined, { year: "numeric", month: "short", day: "numeric" });
}

/**
 * An item's cover: its small thumbnail (`cover-thumb.jpg`; the full cover.jpg for a playlist's header,
 * which is shown large), a placeholder while there is none (or it fails to load): the item's
 * media type's picture, or the music one for a playlist's header (`playlist`).
 */
function coverCell(item: ItemSummary, className = "cover row-cover", id?: string, playlist = false): HTMLElement {
  const none = (): HTMLElement => h("div", { class: className + " " + coverNoneClass(playlist ? undefined : item.mediaType),
    "aria-hidden": "true", id });
  if (item.status !== "ready") return none();
  const img = h("img", { class: className, src: mediaPath(item.id, rowCoverFile(playlist)), alt: "",
    loading: "lazy", id });
  img.addEventListener("error", () => img.replaceWith(none()));
  return img;
}

// ------------------------------------------------------------------ queueing, the row menu, Select mode

/** A song to add: its id and title (a row's item, or one of its linked media). */
type Song = Pick<ItemSummary, "id" | "title">;

/** Adds items to the current room's queue, in order; says how it went. */
async function addToQueue(items: readonly Song[]): Promise<boolean> {
  const room = currentRoom();
  if (room === undefined) {
    showError("Open a room first: Add to Queue adds the songs to the room's queue.");
    return false;
  }
  showError("");
  let added = 0;
  let suggested = 0;
  const failed: string[] = [];
  for (const item of items) {
    try {
      const ack = await room.request({ type: "queue.add", itemId: item.id });
      if (ack["state"] === "suggested") suggested++;
      else added++;
    } catch (e) {
      failed.push(item.title + ": " + message(e));
    }
  }
  const parts: string[] = [];
  if (added > 0) parts.push(songCount(added) + " added to " + room.name());
  if (suggested > 0) parts.push(songCount(suggested) + " suggested to " + room.name());
  notice(parts.length > 0 ? parts.join("; ") + "." : "");
  if (failed.length > 0) showError(failed.join("; "));
  return failed.length === 0;
}

/** Whether the room open here is the user's alone room. */
function isAlone(room: ShellRoom | undefined): boolean {
  return room?.state()?.room.alone === true;
}

/**
 * Double-click on a song: request it in the room open here; alone, play it now or queue it (the
 * user setting), unless `how` says which.
 */
async function doubleClick(item: Song, how?: DoubleClickAction): Promise<void> {
  const room = currentRoom();
  if (room === undefined) {
    showError("Open a room first: double-click adds the song to the room's queue.");
    return;
  }
  const alone = isAlone(room);
  const action = how ?? doubleClickAction(alone, alone ? await aloneSetting() : undefined);
  if (action !== "playNow") {
    await addToQueue([item]);
    return;
  }
  // Play immediately (alone): add it, move it to the front of the queue and skip to it.
  showError("");
  try {
    await queueItem(room, item.id, "playNow");
    notice("Playing " + item.title + ".");
  } catch (e) {
    showError(item.title + ": " + message(e));
  }
}

async function removeRow(key: string, item: ItemSummary, what: "removeFromPlaylist" | "unlike" | "removeFromLibrary"):
    Promise<void> {
  showError("");
  const entryKey = rowEntries[key];
  if (what !== "removeFromLibrary" && editing !== undefined && entryKey !== undefined) {
    // Shown at once; sent from the queue (an unlike in Liked Songs goes through /api/me/likes).
    if (editing.edits.apply({ kind: "remove", key: entryKey })) {
      redraw();
      void pump();
    }
    return;
  }
  try {
    if (what === "removeFromPlaylist") {
      if (listPlaylistId === undefined || entryKey === undefined) return;
      await api("DELETE", "/api/playlists/" + encodeURIComponent(listPlaylistId) + "/entries/"
        + encodeURIComponent(entryKey));
    } else if (what === "unlike") {
      await api("DELETE", "/api/me/likes/" + encodeURIComponent(item.id));
    } else {
      const holding = await api<{ playlists: { name: string }[] }>("GET",
        "/api/library/" + encodeURIComponent(item.id) + "/playlists");
      const names = holding.playlists.map((p) => p.name);
      if (!(await confirmModal("Remove \"" + item.title + "\" from your library?"
        + (names.length > 0 ? " It is also removed from " + names.join(", ") + "." : ""),
        { okLabel: "Remove", danger: true, signal: VIEW.signal }))) return;
      await api("DELETE", "/api/library/" + encodeURIComponent(item.id));
    }
    refreshLibrary();
    restart();
  } catch (e) {
    showError(e);
  }
}

/**
 * Find a music video… for `item`: the dialog, then (the server linked the pick to the song) the
 * video is added instead of the song, as double-click would add it; without a room only linked.
 */
async function findAndAdd(item: ItemSummary): Promise<void> {
  showError("");
  const found = await findVideo(item);
  if (found === null || VIEW.signal.aborted) return;
  linkCache.delete(item.id);
  notice(pickedText(found, item.title));
  if (currentRoom() === undefined) return;
  await doubleClick({ id: found.itemId, title: found.title });
  const n = VIEW.find("list-notice");
  if (n !== null && !VIEW.signal.aborted) {
    n.textContent = (pickedText(found, item.title) + " " + (n.hidden ? "" : n.textContent ?? "")).trim();
    n.hidden = false;
  }
}

/** Songs' links, fetched for their menus while this view is shown. */
const linkCache = new Map<string, Promise<ItemLink[]>>();

/** The row's ⋯ menu (also on right-click and long press), with the song's linked media. */
async function openRowMenu(key: string, anchorEl: HTMLElement): Promise<void> {
  const item = rowItems[key];
  if (item === undefined) return;
  let links = linkCache.get(item.id);
  if (links === undefined) {
    links = itemLinks(item.id);
    linkCache.set(item.id, links);
  }
  const linked = await links;
  if (VIEW.signal.aborted || rowItems[key] !== item) return;
  const room = currentRoom();
  const signedIn = me !== undefined;
  const items: MenuItem[] = songMenuEntries({ room: room !== undefined, alone: isAlone(room), list: songList,
    signedIn, youtube: signedIn && me !== undefined && me.permissions.indexOf("library.youtube") >= 0, links: linked })
    .filter((e) => e.kind !== "song" || e.action !== "removeFromPlaylist" || rowEntries[key] !== undefined)
    .map((e) => ({ label: e.label, action: () => {
      const target = (id: string): Song => {
        const t = linked.find((l) => l.item?.id === id)?.item;
        return { id, title: t?.title ?? "" };
      };
      switch (e.kind) {
        case "request": void addToQueue([target(e.itemId)]); return;
        case "playNow":
        case "queue": void doubleClick(target(e.itemId), e.kind); return;
        case "open": window.open(e.url, "_blank", "noopener,noreferrer"); return;
        case "findVideo": void findAndAdd(item).catch(showError); return;
        case "song": break;
      }
      const a = e.action;
      switch (a) {
        case "request": void addToQueue([item]); return;
        case "playNow": void doubleClick(item, "playNow"); return;
        case "queue": void doubleClick(item, "queue"); return;
        case "open": navigate(itemPath(item.id)); return;
        case "copyLink": {
          const n = element("list-notice");
          n.hidden = false;
          copyText(location.origin + itemPath(item.id), n);
          return;
        }
        case "removeFromPlaylist":
        case "unlike":
        case "removeFromLibrary":
          void removeRow(key, item, a);
          return;
        case "select":
          if (mobile()) setSelecting(true);
          toggleSelected(key);
          return;
      }
    } }));
  openMenu(anchorEl, items, item.title);
}

function rowKeys(): string[] {
  return Array.from(element("list-rows").querySelectorAll<HTMLTableRowElement>("tr[data-key]"))
    .map((tr) => tr.dataset["key"] ?? "");
}

function drawSelection(): void {
  element("list-select-count").textContent = selecting ? selectedText(selection.size) : selectionText(selection.size);
  element<HTMLButtonElement>("list-select-queue").disabled = selection.size === 0;
  // The desktop's selection (click, Ctrl/Cmd-click, Shift-click) shows the bar too.
  const bar = selecting || selection.size > 0;
  element("list-select-bar").hidden = !bar;
  if (!VIEW.signal.aborted) document.body.classList.toggle("has-select-bar", bar);
  element("list-rows").querySelectorAll<HTMLTableRowElement>("tr[data-key]").forEach((tr) => {
    const on = selection.has(tr.dataset["key"] ?? "");
    tr.classList.toggle("selected", on);
    const box = tr.querySelector<HTMLInputElement>("input.row-check");
    if (box !== null) box.checked = on;
  });
}

function setSelecting(on: boolean): void {
  selecting = on;
  if (!on) selection.clear();
  anchor = undefined;
  element("list-table").classList.toggle("selecting", on);
  const b = VIEW.find("list-select");
  if (b !== null) b.setAttribute("aria-pressed", on ? "true" : "false");
  drawSelection();
}

function toggleSelected(key: string): void {
  selection.toggle(key);
  drawSelection();
}

function selectButton(): HTMLButtonElement {
  const b = h("button", { type: "button", id: "list-select", class: "pill m-only", text: "Select",
    "aria-pressed": "false", title: "Select several songs" });
  b.addEventListener("click", () => setSelecting(!selecting));
  return b;
}

function rowElement(r: Row, n: number): HTMLTableRowElement {
  const item = r.item;
  const key = String(n);
  rowItems[key] = item;
  rememberItem(item as unknown as { id: string });
  if (r.entryId !== undefined) rowEntries[key] = r.entryId;
  const status = item.status === "ready" ? null
    : h("span", { class: "muted small", text: " · " + (item.status === "failed" ? "Failed" : item.status) });
  const check = h("input", { type: "checkbox", class: "row-check", "aria-label": "Select " + item.title, tabindex: "-1" });
  const more = h("button", { type: "button", class: "icon row-more", title: "More",
    "aria-label": "More for " + item.title, "aria-haspopup": "true" }, icon("more"));
  more.addEventListener("click", () => { void openRowMenu(key, more); });
  const tr = h("tr", { "data-item": item.id, "data-key": key, "data-entry": r.entryId },
    h("td", { class: "num muted" }, h("span", { class: "row-num", text: String(r.num ?? n) }), check),
    h("td", {}, coverCell(item)),
    h("td", {},
      h("a", { ...songTitleAttrs(item.id), href: itemPath(item.id), class: "row-title song-title", text: item.title }),
      h("div", { class: "muted small" }, item.artist ?? "", status)),
    h("td", { class: "small col-album", text: item.album ?? "" }),
    h("td", { class: "small muted col-added", text: dateText(r.addedAt) }),
    h("td", { class: "num small col-time", text: formatDuration(item.durationMs) }),
    h("td", { class: "col-more" }, more));
  tr.addEventListener("click", (ev) => {
    const t = ev.target as Element;
    if (t.closest(".row-more") !== null) return;
    // Select mode (touch): a tap anywhere on the row toggles it (and doesn't follow the title link).
    if (selecting) {
      ev.preventDefault();
      toggleSelected(key);
      return;
    }
    // Shift / Ctrl / Cmd-click: multi-select (also on the title link).
    if (ev.shiftKey || toggleKey(ev)) {
      ev.preventDefault();
      anchor = clickSelect(selection, rowKeys(), key, ev, anchor);
      drawSelection();
      return;
    }
    const link = t.closest("a");
    if (link instanceof HTMLAnchorElement && ev.button === 0) {
      // The title opens the item page after a moment, unless this is the start of a double-click.
      ev.preventDefault();
      window.clearTimeout(linkTimer);
      if (ev.detail > 1) return;
      const href = link.getAttribute("href") ?? "";
      linkTimer = window.setTimeout(() => navigate(href), OPEN_CLICK_DELAY_MS);
      return;
    }
    // A plain click on the desktop selects just this row.
    if (!mobile()) {
      anchor = clickSelect(selection, rowKeys(), key, ev, anchor);
      drawSelection();
    }
  });
  tr.addEventListener("dblclick", (ev) => {
    if (selecting || (ev.target as Element).closest("button, input") !== null) return;
    ev.preventDefault();
    window.clearTimeout(linkTimer);
    window.getSelection()?.removeAllRanges();
    void doubleClick(item);
  });
  onLongPress(tr, () => {
    if (!selecting) void openRowMenu(key, more);
  }, VIEW.signal);
  if (!mobile()) draggable(tr, () => rowDrag(key), () => rowDragLinks(key), VIEW.signal);
  return tr;
}

/** The rows a drag from `key` carries: the selection when `key` is in it, else that row. */
function dragRows(key: string): string[] {
  return draggedKeys((k) => selection.has(k), rowKeys(), key);
}

/** What dragging the row `key` (with the rows selected along with it) carries. */
function rowDrag(key: string): DragPayload | undefined {
  if (selecting) return undefined;
  const keys = dragRows(key);
  const itemIds = keys.map((k) => rowItems[k]?.id).filter((id): id is string => id !== undefined);
  if (itemIds.length !== keys.length || itemIds.length === 0) return undefined;
  const entryIds = keys.map((k) => rowEntries[k]).filter((id): id is string => id !== undefined);
  const own = listPlaylistId !== undefined && entryIds.length === keys.length;
  return { kind: "items", source: songList, itemIds, ...(own ? { playlistId: listPlaylistId, entryIds } : {}) };
}

function rowDragLinks(key: string): string[] {
  return dragRows(key).map((k) => rowItems[k]).filter((i): i is ItemSummary => i !== undefined)
    .map((i) => location.origin + itemPath(i.id));
}

/** The open playlist's entry keys, in order. */
function entryOrder(): string[] {
  return Array.from(element("list-rows").querySelectorAll<HTMLTableRowElement>("tr[data-entry]"))
    .map((tr) => tr.dataset["entry"] ?? "");
}

/** Adds songs to the open playlist before `before` (null: the end), in order; asks for types where needed. */
async function addToPlaylist(playlistId: string, itemIds: readonly string[], before: string | null): Promise<void> {
  const path = "/api/playlists/" + encodeURIComponent(playlistId) + "/entries";
  let added = 0;
  const failed: string[] = [];
  for (const itemId of itemIds) {
    const body: Record<string, unknown> = { itemId };
    if (before !== null) body["beforeEntryId"] = before;
    try {
      const r = await withClassification((c) => api("POST", path, c === undefined ? body : { ...body, ...c }),
        undefined, true);
      if (r !== null) added++;
    } catch (e) {
      failed.push(message(e));
    }
  }
  notice(added > 0 ? songCount(added) + " added." : "");
  showError(failed.join("; "));
}

/**
 * An own playlist's view takes drops at a position (docs/ui.md#library-rules): its own entries
 * move there, songs from elsewhere are added there, files are uploaded into it, a link opens Add
 * from link for it.
 */
function playlistDropZone(shown: PlaylistDetail): void {
  dropPlaylist = shown;
  // Once per view: a restart (after a change) shows the list again in the same view.
  const signal = VIEW.signal;
  if (dropZoneSignal === signal) return;
  dropZoneSignal = signal;
  signal.addEventListener("abort", () => { dropPlaylist = undefined; });
  const app = document.getElementById("app");
  if (app === null) return;
  dropZone(app, {
    accepts: (content, payload) => dropPlaylist !== undefined && (content === "files" || content === "link"
      || (content === "internal" && playlistDrop({ playlistId: dropPlaylist.id, inView: true,
        ordered: canReorder(listSort) }, payload).kind !== "none")),
    rows: { selector: "#list-rows tr[data-entry]", key: "data-entry" },
    // Sorted by another column than # (ascending): drops go to the end, with no position line.
    positioned: () => canReorder(listSort),
    onDrop: (d) => {
      const p = dropPlaylist;
      if (p === undefined) return;
      const name = p.builtin === "likes" ? "Liked Songs" : p.name;
      showError("");
      if (d.content === "files") {
        dropFiles(d.files, { playlistId: p.id, playlistName: name, beforeEntryId: d.before },
          (text, error) => (error === true ? showError(text) : notice(text)), () => restart());
        return;
      }
      if (d.content === "link") {
        openAddLink({ playlistId: p.id, beforeEntryId: d.before ?? undefined, url: d.link,
          onAdded: (text) => { notice(text); restart(); } });
        return;
      }
      const what = playlistDrop({ playlistId: p.id, inView: true, ordered: canReorder(listSort) }, d.payload);
      const ed = editing;
      if (what.kind === "move") {
        if (moveIsNoop(entryOrder(), what.entryIds, d.before) || ed === undefined) return;
        if (ed.edits.apply({ kind: "move", keys: what.entryIds, before: d.before })) {
          redraw();
          void pump();
        }
      } else if (what.kind === "add") {
        if (ed === undefined) {
          void addToPlaylist(p.id, what.itemIds, d.before).then(() => { restart(); refreshLibrary(); });
          return;
        }
        addShown(ed, what.itemIds, d.before);
      }
    },
  }, signal);
}

/**
 * A library view (All My Songs, Movies, Shows, Videos, Uncategorized Items) takes files and links
 * dragged in from outside, without a position: the whole list is highlighted, the dropped items show
 * once added. `showName`: the show open in Shows (prefills the episodes dialog).
 */
function libraryDropZone(target: LibraryTarget, showName?: string): void {
  const signal = VIEW.signal;
  if (dropZoneSignal === signal || mobile()) return;
  dropZoneSignal = signal;
  const app = document.getElementById("app");
  if (app === null || signal.aborted) return;
  dropZone(app, {
    accepts: (content) => libraryAccepts(content),
    onDrop: (d) => {
      showError("");
      if (d.content === "files") {
        dropFilesInLibrary(d.files, showName !== undefined ? { target, showName } : { target },
          (text, error) => (error === true ? showError(text) : notice(text)), () => restart());
      } else if (d.content === "link") {
        openAddLinkTo(target, d.link, (text) => { notice(text); restart(); });
      }
    },
  }, signal);
}

function appendRows(rows: Row[]): void {
  const tbody = element("list-rows");
  for (const r of rows) tbody.append(rowElement(r, ++shownRows));
  element("list-table").hidden = shownRows === 0;
  if (shownRows > 0 && VIEW.find("list-select") === null) element("list-actions").append(selectButton());
  drawSelection();
}

function setHead(title: string, summary: string): void {
  element("list-title").textContent = title;
  element("list-summary").textContent = summary;
  if (!VIEW.signal.aborted) document.title = title + " · TogetherTunes";
}

function setEmpty(text: string): void {
  const empty = element("list-empty");
  empty.textContent = text;
  empty.hidden = shownRows > 0 || text === "";
}

function setMore(next: string | undefined, load: (() => Promise<void>) | undefined): void {
  cursor = next;
  loadMore = load;
  element("list-more").hidden = next === undefined;
}

// ------------------------------------------------------------------ "+ Add from link"

/** "+ Add from link": adds to the library and, with `playlistId`, to that playlist (addlink.ts). */
function addFromLinkButton(playlistId: string | undefined, onAdded: () => void): HTMLButtonElement {
  const b = h("button", { type: "button", class: "pill", text: "+ Add from link" });
  b.addEventListener("click", () => openAddLink({ playlistId, onAdded: (text) => { notice(text); onAdded(); } }));
  return b;
}

// ------------------------------------------------------------------ "Add All: In Order / Shuffled"

function addAllButtons(playlistId: string): HTMLElement {
  const box = h("span", { class: "row add-all" }, h("span", { class: "muted small", text: "Add All:" }));
  for (const [label, shuffle] of [["In Order", false], ["Shuffled", true]] as [string, boolean][]) {
    const b = h("button", { type: "button", text: label,
      title: "Add every song of this playlist to the room's queue" + (shuffle ? ", shuffled" : "") });
    b.addEventListener("click", () => {
      const room = currentRoom();
      if (room === undefined) {
        showError("Open a room first: Add All adds the songs to the room's queue.");
        return;
      }
      showError("");
      b.disabled = true;
      room.request({ type: "queue.addPlaylist", playlistId, shuffle })
        .then((ack) => {
          const added = Array.isArray(ack["entryIds"]) ? (ack["entryIds"] as unknown[]).length : 0;
          const left = Number(ack["overLimit"] ?? 0) + Number(ack["recentlyPlayed"] ?? 0) + Number(ack["skipped"] ?? 0);
          notice(songCount(added) + (ack["state"] === "suggested" ? " suggested to " : " added to ") + room.name()
            + (left > 0 ? " (" + left + " left out by the room's rules)" : "") + ".");
        })
        .catch(showError)
        .finally(() => { b.disabled = false; });
    });
    box.append(b);
  }
  return box;
}

// ------------------------------------------------------------------ the lists

async function loadEntries(path: string, query: Record<string, string>): Promise<Page<LibraryEntry>> {
  const params = new URLSearchParams({ ...query, ...sortParams(listSort), limit: String(PAGE_SIZE) });
  if (cursor !== undefined) params.set("cursor", cursor);
  return api<Page<LibraryEntry>>("GET", path + "?" + params.toString());
}

/** A library list (All My Songs, Movies, Videos, Uncategorized Items), paged. */
async function showLibrary(path: string, query: Record<string, string>, empty: string): Promise<void> {
  const page = await loadEntries(path, query);
  appendRows(page.items.map((e) => ({ item: e.item, addedAt: e.addedAt })));
  setEmpty(empty);
  setMore(page.nextCursor, () => showLibrary(path, query, empty));
}

async function showSongs(): Promise<void> {
  setHead("All My Songs", "");
  element("list-actions").replaceChildren(addFromLinkButton(undefined, () => restart()));
  libraryDropZone("songs");
  await showLibrary("/api/library", { type: "audio,music_video" },
    "No songs or music videos in your library yet. Add songs from a link, or drop audio and video files here.");
}

async function showMovies(): Promise<void> {
  setHead("Movies", "");
  libraryDropZone("movies");
  await showLibrary("/api/library", { type: "movie" }, "No movies in your library yet. Drop video files here to add them.");
}

async function showVideos(): Promise<void> {
  setHead("Videos", "");
  libraryDropZone("videos");
  await showLibrary("/api/library", { type: "video" },
    "No videos in your library yet. Videos are clips and other videos that aren't music videos, movies or shows:"
    + " drop video files here to add them.");
}

async function showUncategorized(): Promise<void> {
  setHead("Uncategorized Items", "Items in your library that have no type yet: open one to give it one.");
  libraryDropZone("uncategorized");
  await showLibrary("/api/library/uncategorized", {},
    "No uncategorized items in your library. Files dropped here are added without a type.");
}

async function showSearch(): Promise<void> {
  songList = "search";
  const q = (new URLSearchParams(VIEW.search).get("q") ?? "").trim();
  const box = VIEW.signal.aborted ? null : document.querySelector<HTMLInputElement>("#app-search input[name=q]");
  if (box !== null && box.value !== q) box.value = q;
  setHead(q === "" ? "Search" : "Search: " + q, "The whole server; your own library first.");
  if (!VIEW.signal.aborted) document.title = "Search · TogetherTunes";
  if (q === "") {
    setEmpty("Type in the search box at the top.");
    return;
  }
  if (canSearchYoutube(me)) void showYoutube(q);
  const more = async (): Promise<void> => {
    const params = new URLSearchParams({ q, ...sortParams(listSort), limit: String(PAGE_SIZE) });
    if (cursor !== undefined) params.set("cursor", cursor);
    const page = await api<Page<{ item: ItemSummary; inYourLibrary: boolean }>>("GET", "/api/search?" + params.toString());
    appendRows(page.items.map((r) => ({ item: r.item })));
    setEmpty("Nothing found.");
    setMore(page.nextCursor, more);
  };
  await more();
}

/** The search page's YouTube section: searched once per page (not again when the list is sorted). */
let youtubeFor: string | undefined;

async function showYoutube(q: string): Promise<void> {
  if (youtubeFor === q) return;
  youtubeFor = q;
  const status = element("list-youtube-status");
  const rows = element("list-youtube-rows");
  element("list-youtube").hidden = false;
  status.className = "muted";
  status.textContent = "Searching YouTube…";
  rows.replaceChildren();
  try {
    const r = await api<{ items: YoutubeResult[] }>("GET", youtubeSearchPath(q, PAGE_LIMIT));
    if (VIEW.signal.aborted) return;
    status.textContent = r.items.length === 0 ? NO_YOUTUBE_RESULTS : "";
    rows.replaceChildren(...youtubeRows(r.items, {
      notice: (text, error) => {
        showError(error === true ? text : "");
        if (error !== true) notice(text);
      },
      draggable: !mobile(),
    }));
  } catch (e) {
    if (VIEW.signal.aborted) return;
    status.className = "error";
    status.textContent = e instanceof ApiError ? youtubeErrorText(e.code, e.message) : message(e);
  }
}

interface ShowsResponse {
  shows: { name: string; seasons: { season?: number; episodes: LibraryEntry[] }[] }[];
}

/** Shows: the shows (each opens its seasons and episodes: `/shows?show=<name>`). */
async function showShows(): Promise<void> {
  const name = new URLSearchParams(VIEW.search).get("show");
  if (name !== null && name.trim() !== "") {
    libraryDropZone("shows", name.trim());
    await showOneShow(name);
    return;
  }
  setHead("Shows", "");
  libraryDropZone("shows");
  const shows = await api<ShowsResponse>("GET", "/api/library/shows");
  const groups = element("list-groups");
  const parts: HTMLElement[] = [];
  if (shows.shows.length > 0) {
    parts.push(h("ul", { class: "show-list" }, ...shows.shows.map((show) => {
      const episodes = show.seasons.reduce((n, season) => n + season.episodes.length, 0);
      const seasons = show.seasons.filter((season) => season.season !== undefined).length;
      return h("li", {},
        h("a", { href: "/shows?show=" + encodeURIComponent(show.name), text: show.name }),
        h("span", { class: "muted small", text: " " + (seasons > 0 ? seasons + (seasons === 1 ? " season · " : " seasons · ") : "")
          + episodes + (episodes === 1 ? " episode" : " episodes") }));
    })));
  }
  groups.replaceChildren(...parts);
  groups.hidden = parts.length === 0;
  element("list-summary").textContent = shows.shows.length + (shows.shows.length === 1 ? " show" : " shows");
  setEmpty(shows.shows.length === 0 ? "No shows in your library yet. Episodes of a show are grouped here by show and"
    + " season: drop video files here to add them." : "");
}

/** One show: its seasons in order, each with its episodes as list rows (play, queue, ⋯ like songs). */
async function showOneShow(name: string): Promise<void> {
  const r = await api<ShowsResponse>("GET", "/api/library/shows?name=" + encodeURIComponent(name));
  const show = r.shows[0];
  element("list-actions").replaceChildren(h("a", { class: "small", href: "/shows", text: "← Shows" }));
  if (show === undefined) {
    setHead(name, "");
    setEmpty("No episodes of this show in your library.");
    return;
  }
  const episodes = show.seasons.reduce<LibraryEntry[]>((all, season) => all.concat(season.episodes), []);
  setHead(show.name, episodes.length + (episodes.length === 1 ? " episode" : " episodes") + " · "
    + formatTotal(totalDuration(episodes.map((e) => e.item))));
  const tbody = element("list-rows");
  for (const season of show.seasons) {
    if (show.seasons.length > 1 || season.season !== undefined) {
      tbody.append(h("tr", { class: "season-row" }, h("th", { colspan: "7", text: seasonLabel(season.season) })));
    }
    appendRows(season.episodes.map((e) => ({ item: e.item, addedAt: e.addedAt })));
  }
  setEmpty("No episodes of this show in your library.");
}

/** Liked Songs or a playlist: header with cover, count and time; Add from link; Add All. */
async function showPlaylist(p: PlaylistDetail & { owner?: { name: string } }, own: boolean): Promise<void> {
  songList = !own ? "othersPlaylist" : p.builtin === "likes" ? "liked" : "playlist";
  listPlaylistId = own ? p.id : undefined;
  const rows = playlistRows(p);
  editing = own ? { p, edits: new PlaylistEdits(rows, p.builtin === "likes") } : undefined;
  drawPlaylist(p, own, rows);
}

/** A playlist's entries as rows of the edit model (keyed by entry id). */
function playlistRows(p: PlaylistDetail): PlaylistRow[] {
  return p.entries.map((e) => ({ key: e.id, entryId: e.id, itemId: e.item.id, item: e.item, addedAt: e.addedAt }));
}

/** Draws a playlist's header, actions and `rows` (in the list's sort) into the (empty) list. */
function drawPlaylist(p: PlaylistDetail & { owner?: { name: string } }, own: boolean, rows: readonly PlaylistRow[]): void {
  const items = rows.map((r) => r.item);
  const sorted = sortRows(rows.map((r, i): Row => ({ item: r.item, addedAt: r.addedAt, entryId: r.key, num: i + 1 })),
    listSort, (r) => ({ ...r.item, addedAt: r.addedAt }));
  setHead(p.name, songCount(rows.length) + " · " + formatTotal(totalDuration(items))
    + (p.owner !== undefined ? " · " + p.owner.name + "'s playlist" : ""));
  const first = rows[0];
  element("list-cover").replaceWith(first !== undefined
    ? coverCell(first.item, "cover list-cover", "list-cover", true)
    : h("div", { class: "cover list-cover " + coverNoneClass(undefined), "aria-hidden": "true", id: "list-cover" }));
  const actions: HTMLElement[] = [];
  if (own) actions.push(addFromLinkButton(p.id, () => restart()));
  if (own && rows.length > 0) actions.push(addAllButtons(p.id));
  element("list-actions").replaceChildren(...actions);
  if (own && !mobile()) playlistDropZone(p);
  appendRows(sorted);
  setEmpty(own ? "This playlist is empty. Add songs from a link." : "This playlist is empty.");
}

// ------------------------------------------------------------------ edits shown at once (playlistedit.ts)

/** A row of the playlist being edited. */
interface PlaylistRow extends EditEntry {
  item: ItemSummary;
  addedAt: number;
}

/** The own playlist (or Liked Songs) shown, and its edits. */
let editing: { p: PlaylistDetail; edits: PlaylistEdits<PlaylistRow> } | undefined;
/** The queue of edits is being sent. */
let pumping = false;
/** A reload asked for while edits were being sent: done once they are. */
let restartWaiting = false;
/** Rows were added for items this page knew nothing about: the list is reloaded once the edits are sent. */
let unknownAdded = false;

/** Draws the playlist being edited again from its rows shown, in place (scroll position kept). */
function redraw(): void {
  const ed = editing;
  if (ed === undefined || VIEW.signal.aborted) return;
  const scrollY = contentScrollTop();
  shownRows = 0;
  for (const k of Object.keys(rowItems)) delete rowItems[k];
  for (const k of Object.keys(rowEntries)) delete rowEntries[k];
  selection.clear();
  anchor = undefined;
  element("list-rows").replaceChildren();
  drawPlaylist(ed.p, true, ed.edits.shown);
  scrollContentTo(scrollY);
}

/** An item to show for a dropped id: a row's here, one seen elsewhere on the page, or a stand-in. */
function itemFor(ed: { edits: PlaylistEdits<PlaylistRow> }, id: string): ItemSummary {
  const here = ed.edits.shown.find((r) => r.itemId === id);
  if (here !== undefined) return here.item;
  const k = knownItem(id);
  if (k === undefined) unknownAdded = true;
  const str = (v: unknown): string | undefined => (typeof v === "string" ? v : undefined);
  return {
    id,
    kind: k?.["kind"] === "video" ? "video" : "audio",
    title: str(k?.title) ?? "…",
    artist: str(k?.["artist"]),
    album: str(k?.["album"]),
    durationMs: typeof k?.["durationMs"] === "number" ? k["durationMs"] as number : undefined,
    source: k?.["source"] === "youtube" ? "youtube" : "upload",
    status: (str(k?.["status"]) ?? "ready") as ItemStatus,
    presentAsAudio: k?.["presentAsAudio"] === true,
    mediaType: (str(k?.["mediaType"]) ?? "audio") as MediaType,
  };
}

/** Songs dropped on the playlist: shown at once before `before` (null: at the end), then sent as one add. */
function addShown(ed: NonNullable<typeof editing>, itemIds: readonly string[], before: string | null): void {
  let ids = itemIds.slice();
  if (ed.p.builtin === "likes") {
    // Liked Songs holds each song once: the ones already liked stay where they are.
    ids = ids.filter((id, i) => ids.indexOf(id) === i && !ed.edits.shown.some((r) => r.itemId === id));
    if (ids.length === 0) {
      notice("Already in Liked Songs.");
      return;
    }
  }
  const now = Date.now();
  const entries = ids.map((id): PlaylistRow => ({ key: ed.edits.localKey(), itemId: id, item: itemFor(ed, id), addedAt: now }));
  if (ed.edits.apply({ kind: "add", entries, before })) {
    notice(songCount(entries.length) + " added.");
    redraw();
    void pump();
  }
}

/** Sends one edit with its expected hash; the server's answer. */
function sendEdit(p: PlaylistDetail, r: EditRequest<PlaylistRow>): Promise<EditAnswer<PlaylistDetail>> {
  const base = "/api/playlists/" + encodeURIComponent(p.id) + "/entries";
  const q = "?expectHash=" + encodeURIComponent(r.expectHash);
  switch (r.kind) {
    case "add":
      return api("POST", base, { itemIds: r.itemIds, ...(r.beforeEntryId !== null ? { beforeEntryId: r.beforeEntryId } : {}),
        expectHash: r.expectHash });
    case "move":
      return api("POST", "/api/playlists/" + encodeURIComponent(p.id) + "/entries/move", { entryIds: r.entryIds, beforeEntryId: r.beforeEntryId, expectHash: r.expectHash });
    case "remove":
      return p.builtin === "likes"
        ? api("DELETE", "/api/me/likes/" + encodeURIComponent(r.itemId) + q)
        : api("DELETE", base + "/" + encodeURIComponent(r.entryId) + q);
  }
}

/**
 * Sends the queued edits one after another. A match needs nothing more; a mismatch shows the
 * server's list (with the edits still queued on top); a refusal reloads the list in place and shows
 * the error (an add that needs a media type is added again one song at a time, asking for it).
 */
async function pump(): Promise<void> {
  const ed = editing;
  if (ed === undefined || pumping) return;
  pumping = true;
  let changedLibrary = false;
  try {
    for (;;) {
      if (editing !== ed || VIEW.signal.aborted) return;
      const req = await ed.edits.next();
      if (req === undefined) break;
      let answer: EditAnswer<PlaylistDetail>;
      try {
        answer = await sendEdit(ed.p, req);
      } catch (e) {
        if (editing !== ed) return;
        ed.edits.failed();
        restartWaiting = true;
        if (req.kind === "add" && e instanceof ApiError && e.code === "needs_classification") {
          await addToPlaylist(ed.p.id, req.itemIds, req.beforeEntryId);
          changedLibrary = true;
        } else {
          showError(e);
        }
        break;
      }
      if (editing !== ed) return;
      if (req.kind !== "move") changedLibrary = true;
      if (answer.match) {
        ed.edits.matched(answer.entryIds);
      } else if (answer.playlist !== undefined) {
        ed.p = answer.playlist;
        ed.edits.replaced(playlistRows(answer.playlist));
        redraw();
      } else {
        ed.edits.failed();
        restartWaiting = true;
        break;
      }
    }
  } finally {
    pumping = false;
    if (changedLibrary) refreshLibrary();
  }
  if (editing !== ed || VIEW.signal.aborted) return;
  // Changes made meanwhile (say, while an add asked for a media type) are sent before any reload.
  if (ed.edits.pending > 0) {
    void pump();
    return;
  }
  if (unknownAdded) {
    unknownAdded = false;
    restartWaiting = true;
  }
  if (restartWaiting) {
    restartWaiting = false;
    restart();
  }
}

async function showLiked(): Promise<void> {
  setHead("Liked Songs", "");
  await showPlaylist(await api<PlaylistDetail>("GET", "/api/me/likes"), true);
}

async function showOnePlaylist(id: string): Promise<void> {
  const room = new URLSearchParams(VIEW.search).get("room");
  if (room !== null && room !== "") {
    // Another person's playlist, readable while it is selected for autoplay in the room.
    const r = await api<{ owner: { name: string }; playlist: PlaylistDetail }>("GET",
      "/api/rooms/" + encodeURIComponent(room) + "/autoplay/playlists/" + encodeURIComponent(id));
    await showPlaylist({ ...r.playlist, owner: r.owner }, false);
    return;
  }
  await showPlaylist(await api<PlaylistDetail>("GET", "/api/playlists/" + encodeURIComponent(id)), true);
}

function listName(): { list: ListName; id?: string } {
  const route = routeOf(VIEW.path);
  const list = (route.kind === "view" ? route.params["list"] : undefined) as ListName | undefined;
  const id = route.kind === "view" ? route.params["id"] : undefined;
  return { list: list ?? "songs", id };
}

async function show(): Promise<void> {
  const { list, id } = listName();
  // Every list but Shows (its episodes keep their season and episode order) can be sorted.
  if (list === "shows") {
    sortColumns = undefined;
    sortKey = undefined;
    listSort = DEFAULT_SORT;
  } else {
    sortColumns = sortableColumns(list);
    sortKey = sortStorageKey(list, list === "playlist" ? id : undefined);
    listSort = loadSort(sortKey, sortColumns);
  }
  drawHead();
  switch (list) {
    case "songs": return showSongs();
    case "movies": return showMovies();
    case "shows": return showShows();
    case "videos": return showVideos();
    case "liked": return showLiked();
    case "uncategorized": return showUncategorized();
    case "search": return showSearch();
    case "playlist": return id !== undefined ? showOnePlaylist(id) : showSongs();
  }
}

/**
 * Shows the list again (after an add, a remove, a move or a new sort). The old rows stay on screen
 * until the new ones are there, then swap in one step at the same scroll position, so the list
 * neither flashes empty nor jumps to the top.
 */
function restart(retrying = false): void {
  // Edits being sent finish first (pump() reloads once they are).
  if (editing !== undefined && (pumping || editing.edits.pending > 0)) {
    restartWaiting = true;
    return;
  }
  editing = undefined;
  shownRows = 0;
  for (const k of Object.keys(rowEntries)) delete rowEntries[k];
  setSelecting(false);
  cursor = undefined;
  const scrollY = contentScrollTop();
  const old = element("list-rows");
  old.removeAttribute("id");
  old.style.pointerEvents = "none";
  const rows = h("tbody", { id: "list-rows", hidden: true });
  old.after(rows);
  show().catch(retrying ? loadFailed : showError).finally(() => {
    old.remove();
    rows.hidden = false;
    if (!VIEW.signal.aborted) scrollContentTo(scrollY);
    element("list-status").hidden = true;
  });
}

async function start(): Promise<void> {
  const user = await requireUser(VIEW);
  if (user === null || VIEW.signal.aborted) return;
  me = user;
  renderNav(user);
  element("list-select-cancel").addEventListener("click", () => setSelecting(false));
  document.addEventListener("keydown", (ev) => {
    if (ev.key === "Escape" && selection.size > 0 && document.querySelector(".popup-menu") === null) setSelecting(false);
  }, { signal: VIEW.signal });
  VIEW.signal.addEventListener("abort", () => window.clearTimeout(linkTimer));
  element("list-select-queue").addEventListener("click", () => {
    const items = selection.inOrder(rowKeys()).map((k) => rowItems[k]).filter((i): i is ItemSummary => i !== undefined);
    if (items.length === 0) return;
    void addToQueue(items).then((ok) => { if (ok) setSelecting(false); });
  });
  VIEW.signal.addEventListener("abort", () => document.body.classList.remove("has-select-bar"));
  element("list-more").addEventListener("click", () => {
    const more = loadMore;
    if (more !== undefined) more().catch(showError);
  });
  try {
    await show();
  } catch (e) {
    loadFailed(e);
  } finally {
    element("list-status").hidden = true;
  }
}

/** The list couldn't be loaded: the error with "Try again". */
function loadFailed(e: unknown): void {
  const retry = h("button", { type: "button", class: "link", text: "Try again" });
  retry.addEventListener("click", () => {
    element("list-error").textContent = "";
    element("list-status").hidden = false;
    restart(true);
  });
  element("list-error").replaceChildren("Couldn't load this list: " + message(e) + " ", retry);
}

onReady(start);
