// Import tokens (docs/auth.md#import-tokens; `GET`/`POST /api/me/import-tokens`,
// `DELETE /api/me/import-tokens/{id}`), without the DOM: the create body and its checks (the server
// checks them again), how a token is described, and what an automation on another device needs (the
// server's address and the import endpoint). The user settings' Account tab (account.ts) draws them.
// Generic wording only: no product names (CLAUDE.md).

/** An import token as the API lists it (never its secret). */
export interface ImportToken {
  id: string;
  name: string;
  createdAt: number;
  /** Its last use; absent if never used. */
  lastUsedAt?: number;
}

/** `POST /api/me/import-tokens` → the token with its secret (shown only then). */
export interface CreatedImportToken extends ImportToken {
  token: string;
}

/** Longest name (characters), as the server allows. */
export const MAX_NAME = 100;
/** Most tokens a user may have, as the server allows. */
export const MAX_TOKENS = 20;
/** The route an import token may call (`POST`, JSON body `{url}`). */
export const IMPORT_PATH = "/api/imports/youtube";

/** The body of `POST /api/me/import-tokens`, or the problem with the input. */
export function importTokenBody(name: string): { body: { name: string } } | { error: string } {
  const n = name.trim();
  if (n === "") return { error: "Give the token a name, e.g. the device it is for." };
  if (/[\u0000-\u001f\u007f]/.test(n)) return { error: "The name must be one line." };
  if (Array.from(n).length > MAX_NAME) return { error: "The name is too long (at most " + MAX_NAME + " characters)." };
  return { body: { name: n } };
}

/** When the token was last used ("Never" if not yet), with `format` turning epoch ms into text. */
export function lastUsedText(t: ImportToken, format: (ms: number) => string): string {
  return t.lastUsedAt === undefined ? "Never" : format(t.lastUsedAt);
}

/** Whether another token can be made with `count` already (the server says 409 too_many_tokens otherwise). */
export function canCreate(count: number): boolean {
  return count < MAX_TOKENS;
}

/**
 * The server's address for the automation: the configured public base URL when the server tells it
 * (`/api/server-info`), else this page's origin; without a trailing slash.
 */
export function serverAddress(publicBaseUrl: string | undefined, origin: string): string {
  const base = publicBaseUrl !== undefined && /^https?:\/\//i.test(publicBaseUrl) ? publicBaseUrl : origin;
  return base.replace(/\/+$/, "");
}

/** The full address the automation sends links to. */
export function importUrl(server: string): string {
  return server.replace(/\/+$/, "") + IMPORT_PATH;
}

