// Playlist edits shown at once, checked against the order hash (docs/ui.md#library-rules,
// docs/api.md#playlist-order-hash). A playlist view (and Liked Songs) applies an add, a move or a
// remove to its rows straight away, then sends it with the hash its list should have afterwards
// (`expectHash`); the server answers whether its order matches (`match`), or sends its whole list.
// Changes go out one after another: each is checked against the list the server is known to have
// (`confirmed`) plus that change, so a later change can name an entry an earlier add made (its id
// comes back in the add's answer). Rows are keyed by `key`: the entry id once known, a local key
// for an add not yet answered. No DOM here, so Node tests can import it.

/**
 * A playlist's order hash: SHA-256, lower-case hex, over its entries' item ids in playlist order
 * joined with "\n" (UTF-8). The server's `Playlists.orderHash` computes the same.
 */
export async function orderHash(itemIds: readonly string[]): Promise<string> {
  const data = new TextEncoder().encode(itemIds.join("\n"));
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", data));
  let out = "";
  for (let i = 0; i < digest.length; i++) out += (digest[i] as number).toString(16).padStart(2, "0");
  return out;
}

/** One row of the list: its key, its entry id (once the server has it) and its item. */
export interface EditEntry {
  key: string;
  entryId?: string;
  itemId: string;
}

/** A change to the list, by row keys. */
export type EditOp<E extends EditEntry> =
  | { kind: "add"; entries: E[]; before: string | null }
  | { kind: "move"; keys: string[]; before: string | null }
  | { kind: "remove"; key: string };

/** What the page sends for the change at the head of the queue: the op with entry ids, and the hash. */
export type EditRequest<E extends EditEntry> =
  | { kind: "add"; itemIds: string[]; beforeEntryId: string | null; expectHash: string; op: EditOp<E> }
  | { kind: "move"; entryIds: string[]; beforeEntryId: string | null; expectHash: string; op: EditOp<E> }
  | { kind: "remove"; entryId: string; itemId: string; expectHash: string; op: EditOp<E> };

/** The server's answer to a change sent with `expectHash`. */
export interface EditAnswer<P> {
  hash: string;
  match: boolean;
  entryIds?: string[];
  /** The whole playlist, when `match` is false. */
  playlist?: P;
}

/**
 * Moves `moved` before `before` (null: to the end), as the server does: before one of the moved
 * ones means before the first one after it that isn't moved.
 */
export function reorder(order: readonly string[], moved: readonly string[], before: string | null): string[] {
  const movedSet = new Set(moved);
  let anchor: string | undefined;
  if (before !== null) {
    let seen = false;
    for (const k of order) {
      if (k === before) seen = true;
      if (seen && !movedSet.has(k)) {
        anchor = k;
        break;
      }
    }
  }
  const out: string[] = [];
  for (const k of order) {
    if (k === anchor) out.push(...moved);
    if (!movedSet.has(k)) out.push(k);
  }
  if (anchor === undefined) out.push(...moved);
  return out;
}

/**
 * `list` after `op`, or undefined when the op no longer applies (a row it names is gone, or, in a
 * list that holds each item once, an added item is already there).
 */
export function applyOp<E extends EditEntry>(list: readonly E[], op: EditOp<E>, unique = false): E[] | undefined {
  const keys = list.map((e) => e.key);
  const has = (k: string): boolean => keys.indexOf(k) >= 0;
  switch (op.kind) {
    case "add": {
      if (op.before !== null && !has(op.before)) return undefined;
      if (unique && op.entries.some((n) => list.some((e) => e.itemId === n.itemId))) return undefined;
      const at = op.before === null ? list.length : keys.indexOf(op.before);
      return [...list.slice(0, at), ...op.entries, ...list.slice(at)];
    }
    case "move": {
      if (op.keys.length === 0 || !op.keys.every(has) || (op.before !== null && !has(op.before))) return undefined;
      const byKey = new Map(list.map((e) => [e.key, e] as [string, E]));
      return reorder(keys, op.keys, op.before).map((k) => byKey.get(k) as E);
    }
    case "remove":
      return has(op.key) ? list.filter((e) => e.key !== op.key) : undefined;
  }
}

/** The item ids of `list`, in order (what the hash is over). */
export function itemOrder(list: readonly EditEntry[]): string[] {
  return list.map((e) => e.itemId);
}

/**
 * A playlist being edited: what the server is known to have (`confirmed`), the changes not yet
 * answered (`pending`, the head one possibly sent), and what the page shows (`shown`: confirmed
 * plus pending).
 */
export class PlaylistEdits<E extends EditEntry> {
  #confirmed: E[];
  #shown: E[];
  readonly #pending: EditOp<E>[] = [];
  readonly #unique: boolean;
  #nextLocal = 0;

  /** `unique`: the list holds each item at most once (Liked Songs). */
  constructor(entries: readonly E[], unique = false) {
    this.#confirmed = entries.slice();
    this.#shown = entries.slice();
    this.#unique = unique;
  }

  get shown(): readonly E[] {
    return this.#shown;
  }

  get confirmed(): readonly E[] {
    return this.#confirmed;
  }

  /** Changes not answered yet. */
  get pending(): number {
    return this.#pending.length;
  }

  /** A key for a row added here (no entry id yet). */
  localKey(): string {
    return "local:" + ++this.#nextLocal;
  }

  /**
   * Shows `op` and queues it. False (nothing changes) when it doesn't apply to the list shown, or
   * changes nothing (a move to where the rows already are).
   */
  apply(op: EditOp<E>): boolean {
    const next = applyOp(this.#shown, op, this.#unique);
    if (next === undefined) return false;
    if (op.kind === "move" && next.every((e, i) => e === this.#shown[i])) return false;
    this.#shown = next;
    this.#pending.push(op);
    return true;
  }

  /**
   * The request for the change at the head of the queue (undefined: none), against what the server
   * is known to have. A head change that no longer applies there is dropped (the next one is tried).
   */
  async next(): Promise<EditRequest<E> | undefined> {
    for (;;) {
      const op = this.#pending[0];
      if (op === undefined) return undefined;
      const after = applyOp(this.#confirmed, op, this.#unique);
      const id = (k: string): string | undefined => this.#confirmed.find((e) => e.key === k)?.entryId;
      const before = op.kind === "remove" || op.before === null ? null : id(op.before);
      if (after === undefined || before === undefined) {
        this.#pending.shift();
        this.#replay();
        continue;
      }
      const expectHash = await orderHash(itemOrder(after));
      if (op.kind === "add") {
        return { kind: "add", itemIds: op.entries.map((e) => e.itemId), beforeEntryId: before, expectHash, op };
      }
      if (op.kind === "move") {
        const entryIds = op.keys.map(id);
        if (entryIds.some((e) => e === undefined)) {
          this.#pending.shift();
          this.#replay();
          continue;
        }
        return { kind: "move", entryIds: entryIds as string[], beforeEntryId: before, expectHash, op };
      }
      const entry = this.#confirmed.find((e) => e.key === op.key);
      if (entry?.entryId === undefined) {
        this.#pending.shift();
        this.#replay();
        continue;
      }
      return { kind: "remove", entryId: entry.entryId, itemId: entry.itemId, expectHash, op };
    }
  }

  /**
   * The server matched the head change: it is part of `confirmed` now (an add's rows get their
   * entry ids, `entryIds` in the order of its items).
   */
  matched(entryIds?: readonly string[]): void {
    const op = this.#pending.shift();
    if (op === undefined) return;
    if (op.kind === "add" && entryIds !== undefined) {
      op.entries.forEach((e, i) => {
        const id = entryIds[i];
        if (id !== undefined) e.entryId = id;
      });
    }
    this.#confirmed = applyOp(this.#confirmed, op, this.#unique) ?? this.#confirmed;
  }

  /**
   * The server's list differs (`match: false`, its whole list in `entries`): it becomes `confirmed`,
   * and the changes still queued are shown on top of it where they still apply (the others are
   * dropped). The head change was applied by the server and is gone from the queue.
   */
  replaced(entries: readonly E[]): void {
    this.#pending.shift();
    // Rows the page already knows keep their keys (a later change may name one by its local key).
    const keys = new Map<string, string>();
    for (const e of this.#confirmed.concat(this.#shown)) if (e.entryId !== undefined) keys.set(e.entryId, e.key);
    for (const e of entries) {
      const k = e.entryId === undefined ? undefined : keys.get(e.entryId);
      if (k !== undefined) e.key = k;
    }
    this.#confirmed = entries.slice();
    this.#replay();
  }

  /** The change was refused: everything queued is dropped (the page reloads the list). */
  failed(): void {
    this.#pending.length = 0;
    this.#shown = this.#confirmed.slice();
  }

  /** `shown` again from `confirmed` and the queue, dropping queued changes that no longer apply. */
  #replay(): void {
    let list = this.#confirmed.slice();
    for (let i = 0; i < this.#pending.length;) {
      const next = applyOp(list, this.#pending[i] as EditOp<E>, this.#unique);
      if (next === undefined) {
        this.#pending.splice(i, 1);
      } else {
        list = next;
        i++;
      }
    }
    this.#shown = list;
  }
}

// ------------------------------------------------------------------ items seen on this page

/** What a dragged song's row shows (a queue or Recents row's item, a list row's item). */
export interface KnownItem {
  id: string;
  title?: string;
  [field: string]: unknown;
}

const known = new Map<string, KnownItem>();

/**
 * Remembers an item shown on this page, so a playlist view can show it at once when it is dropped
 * there (the drag carries only its id).
 */
export function rememberItem(item: KnownItem): void {
  known.delete(item.id);
  known.set(item.id, item);
  // The most recent ones are enough (a long-open page keeps drawing rows).
  if (known.size > KNOWN_MAX) {
    const oldest = known.keys().next();
    if (oldest.done !== true) known.delete(oldest.value);
  }
}

const KNOWN_MAX = 5000;

/** An item remembered by `rememberItem`, if any. */
export function knownItem(id: string): KnownItem | undefined {
  return known.get(id);
}
