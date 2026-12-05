// Items, library entries, playlists and ingest jobs as the API returns them (docs/api.md#items-libraries-playlists-sharing),
// plus the pieces several pages share: the item status badge, job polling and the
// "add to playlist" picker.
import { api } from "./api.js";
import { withClassification } from "./classifyprompt.js";
import { h } from "./dom.js";
import { ingestText, jobIngestStatus, type IngestStep } from "./jobtext.js";
import { confirmModal } from "./modal.js";
import { mediaTypeLabel, type MediaType, type ShowInfo } from "./mediatypes.js";
import type { ItemLink } from "./links.js";
import type { SongDetails } from "./songdetails.js";

export type ItemStatus = "pending" | "processing" | "ready" | "failed" | "purged";

/** An item as listed in a library or playlist. */
export interface ItemSummary {
  id: string;
  kind: "audio" | "video";
  title: string;
  artist?: string;
  album?: string;
  durationMs?: number;
  source: "upload" | "youtube";
  youtubeId?: string;
  status: ItemStatus;
  /** Derived from the media type: a video item of type `audio` (plays with its card). */
  presentAsAudio: boolean;
  mediaType: MediaType;
  /** Type `show` only. */
  show?: ShowInfo;
}

/** `GET /api/items/{id}`, with the song details (docs/library-and-ingest.md#song-details). */
export interface ItemPage extends ItemSummary, SongDetails {
  addedAt: number;
  error?: string;
  /** The current version of its files: play `/media/{id}/v/{mediaVersion}/…` (docs/api.md#media-files). */
  mediaVersion: number;
  /** The current version has a `cover.jpg` (not every item has one). */
  hasCover: boolean;
  /**
   * `canRetry`: may retry the failed YouTube fetch now (`POST /api/items/{id}/retry`); `canPin`: may
   * pin and unpin it (`PUT`/`DELETE /api/items/{id}/pin`); `canDeleteRecord`: an admin, who may
   * delete the item's record (`DELETE /api/admin/items/{id}`); `canLookUp`: may look its details up
   * online (`POST /api/items/{id}/lookup`).
   */
  you: { inLibrary: boolean; canEdit: boolean; canPurge: boolean; canRetry?: boolean; canPin?: boolean;
    canDeleteRecord?: boolean; canLookUp?: boolean };
  /** While the item is pinned (its media is never deleted automatically). */
  pinned?: { pinnedAt: number };
  /** Only for those who may edit, while a media change can be undone (`POST /api/items/{id}/undo`). */
  undo?: { changedAt: number };
  /** Detected as a still image at ingest, while its video is kept (deleted at `videoDeletedAt`, epoch ms). */
  stillImage?: { videoDeletedAt: number };
  /** The trims on the original's timeline, for those who may trim it (`POST /api/items/{id}/trim`). */
  trim?: {
    videoStartMs: number; videoEndMs?: number; originalMs: number;
    audioStartMs?: number; audioEndMs?: number; audioOnlyMs?: number; firstGopFrames?: number;
  };
  /** Its linked media (docs/library-and-ingest.md#linked-media), in order. */
  links?: ItemLink[];
}

export interface LibraryEntry {
  item: ItemSummary;
  addedAt: number;
  via: "upload" | "youtube" | "manual" | string;
}

export interface Page<T> { items: T[]; nextCursor?: string }

/** `GET /api/items/{id}/job`. */
export interface JobView {
  id: string;
  kind: "upload" | "youtube" | "reencode" | "refetch" | "quality" | "trim";
  state: "queued" | "running" | "done" | "failed";
  progress: number;
  attempts: number;
  createdAt: number;
  startedAt?: number;
  finishedAt?: number;
  log?: string;
  /** A running job's step now (live), with that step's own progress. */
  step?: IngestStep;
  stepProgress?: number;
}

export interface Playlist {
  id: string;
  name: string;
  description?: string;
  entryCount: number;
  createdAt: number;
  updatedAt: number;
  /** "likes" for Liked Songs (can't be renamed or deleted). */
  builtin?: "likes";
}

export interface PlaylistEntry { id: string; item: ItemSummary; addedAt: number }

export interface PlaylistDetail extends Playlist { entries: PlaylistEntry[] }

export function itemPath(id: string): string {
  return "/items/" + encodeURIComponent(id);
}

/**
 * A media file's URL. With `version` (the item's `mediaVersion`), the URL of that version's file,
 * which stays the same file after a re-encode publishes a newer version, so a play that started on
 * it can finish on it; without, the current version's file (revalidated on every use).
 */
export function mediaPath(id: string, file: "audio.m4a" | "mezz.mp4" | "original" | "cover.jpg" | "cover-thumb.jpg",
  version?: number): string {
  return "/media/" + encodeURIComponent(id) + "/" + (version !== undefined && file !== "original" ? "v/" + String(version) + "/" : "") + file;
}

const STATUS_TEXT: Record<ItemStatus, string> = {
  pending: "Waiting",
  processing: "Processing",
  ready: "Ready",
  failed: "Failed",
  purged: "Media expired",
};

/** Whether ingest may still change the item's status. */
export function inProgress(status: ItemStatus): boolean {
  return status === "pending" || status === "processing";
}

/** A badge for an item's status; nothing for a ready item. */
export function statusBadge(status: ItemStatus, progress?: number): HTMLElement | null {
  if (status === "ready") return null;
  let text = STATUS_TEXT[status] ?? status;
  if (status === "processing" && progress !== undefined && progress > 0) {
    text += " " + Math.floor(progress * 100) + "%";
  }
  return h("span", { class: "badge badge-status badge-" + status, text });
}

/**
 * The status badge with what ingest is doing, in the room page's words ("Downloading 45 %",
 * "Encoding 30 %", "Finishing…"; jobtext.ts `ingestText`) once the item's job is known; the plain
 * status badge otherwise. Nothing for a ready item.
 */
export function ingestBadge(status: ItemStatus, job: JobView | undefined): HTMLElement | null {
  if (inProgress(status) && job !== undefined) {
    const s = jobIngestStatus(job);
    if (s !== undefined) return h("span", { class: "badge badge-status badge-" + status, text: ingestText(s) });
  }
  return statusBadge(status);
}

export function kindLabel(item: ItemSummary): string {
  if (item.kind === "video" && item.mediaType === "audio") return "Audio (from video)";
  if (item.kind === "audio") return "Audio";
  let label = mediaTypeLabel(item.mediaType);
  if (item.show !== undefined) {
    label += ": " + item.show.name + (item.show.season !== undefined ? " S" + item.show.season : "")
      + " E" + item.show.episode;
  }
  return label;
}

// ------------------------------------------------------------------ job polling

const POLL_MS = 2000;

export interface Watched { item: ItemPage; job?: JobView }

/**
 * Polls an item and its latest job every 2 s while ingest is in progress, calling `onUpdate`
 * after each poll (also the first). Stops by itself once the item is ready, failed or purged
 * (after reporting that), when the returned function is called, or when `signal` aborts (the
 * view's: nothing is fetched or reported after that). Network errors are retried.
 */
export function watchItem(itemId: string, onUpdate: (w: Watched) => void,
                          onError?: (e: unknown) => void, signal?: AbortSignal): () => void {
  let stopped = false;
  let timer: number | undefined;
  const stop = (): void => {
    stopped = true;
    if (timer !== undefined) window.clearTimeout(timer);
    timer = undefined;
    signal?.removeEventListener("abort", stop);
  };
  if (signal !== undefined) {
    if (signal.aborted) return stop;
    signal.addEventListener("abort", stop);
  }
  const poll = async (): Promise<void> => {
    timer = undefined;
    if (stopped) return;
    let again = true;
    try {
      const item = await api<ItemPage>("GET", "/api/items/" + encodeURIComponent(itemId));
      if (stopped) return;
      let job: JobView | undefined;
      try {
        job = await api<JobView>("GET", "/api/items/" + encodeURIComponent(itemId) + "/job");
      } catch {
        job = undefined; // job_not_found: nothing to show
      }
      if (stopped) return;
      onUpdate({ item, job });
      again = inProgress(item.status) || (job !== undefined && (job.state === "queued" || job.state === "running"));
    } catch (e) {
      if (stopped) return;
      if (onError !== undefined) onError(e);
    }
    if (again && !stopped) timer = window.setTimeout(() => void poll(), POLL_MS);
    else stop();
  };
  void poll();
  return stop;
}

/** A short line about a job: "Processing 42%", "Queued", "Failed after 2 attempts"… */
export function jobSummary(job: JobView): string {
  const kind = { upload: "Upload", youtube: "YouTube download", reencode: "Re-encode", refetch: "Refetch",
    quality: "Quality re-encode", trim: "Trim" }[job.kind]
    ?? job.kind;
  switch (job.state) {
    case "queued": return kind + ": queued";
    case "running": return kind + ": running, " + Math.floor(job.progress * 100) + "%";
    case "done": return kind + ": done";
    case "failed": return kind + ": failed" + (job.attempts > 1 ? " after " + job.attempts + " attempts" : "");
    default: return kind + ": " + String(job.state);
  }
}

// ------------------------------------------------------------------ playlists

let playlistCache: Promise<Playlist[]> | undefined;

/** The caller's playlists (first 200: Liked Songs, then the caller's order), fetched once per page load. */
export function myPlaylists(refresh = false): Promise<Playlist[]> {
  if (playlistCache === undefined || refresh) {
    playlistCache = api<Page<Playlist>>("GET", "/api/playlists?limit=200").then((p) => p.items);
    playlistCache.catch(() => { playlistCache = undefined; });
  }
  return playlistCache;
}

/**
 * A "Add to playlist…" select for one item. Picking a playlist adds the item at its end;
 * `onDone` gets a message for the user (or the error).
 */
export function playlistPicker(itemId: string, onDone: (message: string, error?: unknown) => void): HTMLSelectElement {
  const select = h("select", { "aria-label": "Add to playlist", class: "playlist-picker" },
    h("option", { value: "", text: "Add to playlist…" }));
  // Loaded right away (one cached request per page), so the native picker is complete when it opens.
  myPlaylists().then((lists) => {
    for (const p of lists) select.append(h("option", { value: p.id, text: p.name }));
    if (lists.length === 0) select.append(h("option", { value: "", disabled: true, text: "(no playlists yet)" }));
  }).catch((e: unknown) => onDone("", e));
  select.addEventListener("change", () => {
    const id = select.value;
    if (id === "") return;
    const name = select.selectedOptions[0]?.textContent ?? "";
    select.disabled = true;
    // Adding to a playlist adds to the library too, so an uncategorized video asks for its type.
    withClassification((c) => api("POST", "/api/playlists/" + encodeURIComponent(id) + "/entries", { itemId, ...c }))
      .then((added) => {
        if (added === null) return;
        onDone("Added to " + name + " (and your library).");
        myPlaylists(true).catch(() => undefined);
      })
      .catch((e: unknown) => onDone("", e))
      .finally(() => { select.disabled = false; select.value = ""; });
  });
  return select;
}

/**
 * Removes an item from the caller's library after asking, when it is in any of their playlists
 * (removing it from the library removes it from those too). Resolves with whether it was removed.
 */
export async function removeFromLibrary(itemId: string, signal?: AbortSignal): Promise<boolean> {
  const path = "/api/library/" + encodeURIComponent(itemId);
  const { playlists } = await api<{ playlists: Playlist[] }>("GET", path + "/playlists");
  if (playlists.length > 0 && !(await confirmModal("This also removes it from " + playlists.map((p) => "\"" + p.name + "\"")
    .join(", ") + ". Remove it from your library?", { okLabel: "Remove", danger: true, signal }))) return false;
  await api("DELETE", path);
  return true;
}
