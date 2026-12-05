// Which cover file a picture of an item shows (docs/library-and-ingest.md#cover-thumbnails). DOM-free.

/** What a cover needs of an item: its cover's URL and the small thumbnail's (both from the server). */
export interface CoverUrls {
  coverUrl?: string;
  coverThumbUrl?: string;
}

/**
 * The URL a cover of `item` loads: the small thumbnail (`cover-thumb.jpg`, at most 200 px) for
 * covers shown small (list rows, the queue, the player bar), or with `full` the full cover (Now
 * Playing, the item page, cards, system media controls). The full cover when there is no
 * thumbnail URL (an older server); undefined when the item has no cover.
 */
export function coverSrc(item: CoverUrls | undefined, full = false): string | undefined {
  if (item === undefined || item.coverUrl === undefined || item.coverUrl === "") return undefined;
  if (full) return item.coverUrl;
  return item.coverThumbUrl !== undefined && item.coverThumbUrl !== "" ? item.coverThumbUrl : item.coverUrl;
}

/** The file a library or search row shows for an item's cover by its unversioned URL. */
export function rowCoverFile(large: boolean): "cover.jpg" | "cover-thumb.jpg" {
  return large ? "cover.jpg" : "cover-thumb.jpg";
}
