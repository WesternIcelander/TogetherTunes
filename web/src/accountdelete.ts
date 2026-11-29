// Deleting an account (docs/auth.md#deleting-an-account, docs/ui.md "Delete account"): what the
// confirm modals say and send, without the DOM. The user deletes their own in Settings → Account
// (`DELETE /api/me` with the password, or for an account without one the username typed out); an
// admin deletes one in Admin → Users (`DELETE /api/admin/users/{id}`, the username typed out). The
// server checks everything again.

/** What deleting an account does: `own` for the user's own ("you"), else an admin's ("it"). */
export function consequences(own: boolean): string {
  const [owns, its, added] = own ? ["you own", "your", "you added"] : ["it owns", "its", "it added"];
  return "The rooms " + owns + " are deleted, and so are " + its + " library, playlists (with Liked Songs),"
    + " history, settings and profile picture. Media " + added + " stays for everyone who has it. Wherever "
    + (own ? "you are" : "it is") + " credited, \"Deleted user\" is shown instead. This can't be undone.";
}

/** The self-delete modal's message. */
export function deleteOwnText(hasPassword: boolean): string {
  return "Delete your account? " + consequences(true)
    + (hasPassword ? " Enter your password to confirm." : " Type your username to confirm.");
}

/** The admin's modal message for `username`. */
export function deleteUserText(username: string): string {
  return "Delete the account \"" + username + "\"? " + consequences(false) + " Type the username to confirm.";
}

/**
 * Purging a deleted account (docs/auth.md#purging-a-deleted-user): Admin → Users' Purge… confirm
 * (`POST /api/admin/users/{id}/purge`).
 */
export const PURGE_TEXT = "Remove every trace of this user, including their audit log entries? This can't be undone.";

/** The admin's "Delete and purge" modal message for `username`: the delete, then the purge. */
export function deleteAndPurgeText(username: string): string {
  return "Delete the account \"" + username + "\" and purge it? " + consequences(false)
    + " Then every trace of it is removed, including its audit log entries. Type the username to confirm.";
}

/** A deleted account's row in "Show deleted users": no personal data, only the id and when it went. */
export function deletedRowText(deletedAt: number, locale?: string): string {
  return "Deleted " + new Date(deletedAt).toLocaleString(locale);
}

/** Whether `typed` names `username` (ignoring case and surrounding whitespace, as the server does). */
export function usernameMatches(typed: string, username: string): boolean {
  return typed.trim().toLowerCase() === username.toLowerCase();
}

/** The self-delete modal's check before sending: a username that doesn't match, an empty password. */
export function checkOwn(hasPassword: boolean, typed: string, username: string): string | null {
  if (hasPassword) return typed === "" ? "Enter your password." : null;
  return usernameMatches(typed, username) ? null : "Type your username exactly.";
}

/** The admin's modal check. */
export function checkUser(typed: string, username: string): string | null {
  return usernameMatches(typed, username) ? null : "Type the username exactly.";
}

/** `DELETE /api/me`'s body. */
export function ownBody(hasPassword: boolean, typed: string): { password: string } | { username: string } {
  return hasPassword ? { password: typed } : { username: typed.trim() };
}

/** What the modal says for a refused delete (`code` of the API error), or the server's message. */
export function deleteError(code: string | undefined, fallback: string): string {
  switch (code) {
    case "wrong_password": return "The password is wrong.";
    case "confirmation_mismatch": return "Type your username exactly.";
    case "last_admin": return "The last administrator can't be deleted.";
    case "not_deleted": return "Only a deleted account can be purged.";
    case "user_not_found": return "This user no longer exists.";
    case "rate_limited": return "Too many wrong passwords; try again later.";
    default: return fallback;
  }
}
