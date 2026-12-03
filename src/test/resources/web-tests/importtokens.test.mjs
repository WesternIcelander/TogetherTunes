// Unit tests for web/src/importtokens.ts (compiled), run with Node's test runner by SettingsJsTest.
// The module path comes in IMPORT_TOKENS_JS.
import { test } from "node:test";
import assert from "node:assert/strict";
import { pathToFileURL } from "node:url";

const T = await import(pathToFileURL(process.env.IMPORT_TOKENS_JS).href);

test("the create body: a one-line name of 1 to 100 characters, trimmed", () => {
  assert.deepEqual(T.importTokenBody("  My phone "), { body: { name: "My phone" } });
  assert.ok("error" in T.importTokenBody(""));
  assert.ok("error" in T.importTokenBody("   "));
  assert.ok("error" in T.importTokenBody("a\nb"));
  assert.ok("error" in T.importTokenBody("x".repeat(101)));
  assert.equal(T.importTokenBody("x".repeat(100)).body.name.length, 100);
  // characters, not UTF-16 units (as the server counts code points)
  assert.ok("body" in T.importTokenBody("\u{1F3B5}".repeat(100)));
});

test("last use, and the limit", () => {
  const fmt = (ms) => "t" + ms;
  assert.equal(T.lastUsedText({ id: "a", name: "n", createdAt: 1 }, fmt), "Never");
  assert.equal(T.lastUsedText({ id: "a", name: "n", createdAt: 1, lastUsedAt: 5 }, fmt), "t5");
  assert.equal(T.canCreate(19), true);
  assert.equal(T.canCreate(20), false);
});

test("the server's address and the import endpoint", () => {
  assert.equal(T.serverAddress("https://tunes.example/", "http://localhost:8080"), "https://tunes.example");
  assert.equal(T.serverAddress(undefined, "http://localhost:8080"), "http://localhost:8080");
  assert.equal(T.serverAddress("", "http://localhost:8080"), "http://localhost:8080");
  assert.equal(T.importUrl("https://tunes.example"), "https://tunes.example/api/imports/youtube");
  assert.equal(T.importUrl("https://tunes.example/"), "https://tunes.example/api/imports/youtube");
});

test("generic wording only", () => {
  const all = [T.importTokenBody("").error, T.lastUsedText({ id: "a", name: "n", createdAt: 1 }, String)].join(" ");
  assert.doesNotMatch(all, /shortcut|iOS|Apple|iPhone|YouTube/i);
});
