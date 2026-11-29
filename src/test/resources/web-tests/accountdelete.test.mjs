// Unit tests for web/src/accountdelete.ts (compiled), run with Node's test runner by AccountDeleteJsTest.
// The module path comes in ACCOUNTDELETE_JS.
import { test } from "node:test";
import assert from "node:assert/strict";
import { pathToFileURL } from "node:url";

const M = await import(pathToFileURL(process.env.ACCOUNTDELETE_JS).href);

test("the self-delete text asks for the password or the username", () => {
  const pw = M.deleteOwnText(true);
  assert.match(pw, /^Delete your account\?/);
  assert.match(pw, /rooms you own are deleted/);
  assert.match(pw, /Media you added stays/);
  assert.match(pw, /"Deleted user"/);
  assert.match(pw, /Enter your password to confirm\.$/);
  assert.match(M.deleteOwnText(false), /Type your username to confirm\.$/);
});

test("the admin text names the account", () => {
  const t = M.deleteUserText("bob");
  assert.match(t, /^Delete the account "bob"\?/);
  assert.match(t, /rooms it owns are deleted/);
  assert.match(t, /Type the username to confirm\.$/);
});

test("usernames match ignoring case and surrounding whitespace", () => {
  assert.equal(M.usernameMatches(" Bob ", "bob"), true);
  assert.equal(M.usernameMatches("bo", "bob"), false);
  assert.equal(M.checkUser("BOB", "bob"), null);
  assert.equal(M.checkUser("bobby", "bob"), "Type the username exactly.");
});

test("the self-delete check and body", () => {
  assert.equal(M.checkOwn(true, "", "c"), "Enter your password.");
  assert.equal(M.checkOwn(true, "x", "c"), null);
  assert.equal(M.checkOwn(false, "carl", "Carl"), null);
  assert.equal(M.checkOwn(false, "car", "Carl"), "Type your username exactly.");
  assert.deepEqual(M.ownBody(true, " secret "), { password: " secret " });
  assert.deepEqual(M.ownBody(false, " carl "), { username: "carl" });
});

test("refusals get a short text", () => {
  assert.equal(M.deleteError("wrong_password", "x"), "The password is wrong.");
  assert.equal(M.deleteError("last_admin", "x"), "The last administrator can't be deleted.");
  assert.equal(M.deleteError("other", "Server said"), "Server said");
  assert.equal(M.deleteError(undefined, "Network"), "Network");
});

test("purging: the confirm text, the delete-and-purge text and the deleted row", () => {
  assert.equal(M.PURGE_TEXT,
    "Remove every trace of this user, including their audit log entries? This can't be undone.");
  const t = M.deleteAndPurgeText("bob");
  assert.match(t, /^Delete the account "bob" and purge it\?/);
  assert.match(t, /rooms it owns are deleted/);
  assert.match(t, /including its audit log entries/);
  assert.match(t, /Type the username to confirm\.$/);
  assert.match(M.deletedRowText(0, "en-US"), /^Deleted \S/);
  assert.equal(M.deleteError("not_deleted", "x"), "Only a deleted account can be purged.");
  assert.equal(M.deleteError("user_not_found", "x"), "This user no longer exists.");
});
