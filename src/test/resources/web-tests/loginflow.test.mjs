// Unit tests for web/src/loginflow.ts (compiled), run with Node's test runner by LoginPopupJsTest:
// `?next=` and `?popup=1` between the login pages, and which links the app opens in the login popup.
// The module path comes in LOGINFLOW_JS (the login project's copy, /js/login/loginflow.js).
import { test } from "node:test";
import assert from "node:assert/strict";
import { pathToFileURL } from "node:url";

const L = await import(pathToFileURL(process.env.LOGINFLOW_JS).href);

test("next: only paths on this site, else the fallback", () => {
  assert.equal(L.nextFrom("?next=%2Fsongs"), "/songs");
  assert.equal(L.nextFrom("?next=%2Frooms%2Fx%3Fmode%3Dremote%23q"), "/rooms/x?mode=remote#q");
  assert.equal(L.nextFrom(""), "/");
  assert.equal(L.nextFrom("?next=", "/x"), "/x");
  for (const bad of ["https://evil.example/", "//evil.example/", "/\\evil.example", "songs", "javascript:alert(1)"]) {
    assert.equal(L.nextFrom("?next=" + encodeURIComponent(bad)), "/", bad);
  }
});

test("popup mode is ?popup=1 only", () => {
  assert.equal(L.isPopup("?popup=1"), true);
  assert.equal(L.isPopup("?next=%2F&popup=1"), true);
  assert.equal(L.isPopup("?popup=0"), false);
  assert.equal(L.isPopup(""), false);
});

test("page URLs keep next and the popup mode", () => {
  assert.equal(L.withNext("/login", "/"), "/login");
  assert.equal(L.withNext("/login", "/songs"), "/login?next=%2Fsongs");
  assert.equal(L.pageUrl("/register", "/", false), "/register");
  assert.equal(L.pageUrl("/register", "/", true), "/register?popup=1");
  assert.equal(L.pageUrl("/password", "/rooms/a b", true), "/password?popup=1&next=%2Frooms%2Fa%20b");
  assert.equal(L.pageUrl("/setup", "/songs", false), "/setup?next=%2Fsongs");
  // The URL round-trips: the next page reads the same next and mode back.
  const u = new URL(L.pageUrl("/password", "/rooms/x?mode=remote", true), "https://tt.example");
  assert.equal(L.nextFrom(u.search), "/rooms/x?mode=remote");
  assert.equal(L.isPopup(u.search), true);
});

test("a temporary password goes to the change-password page first", () => {
  assert.equal(L.afterLogin(true, "/songs", false), "/password?next=%2Fsongs");
  assert.equal(L.afterLogin(true, "/", true), "/password?popup=1");
  assert.equal(L.afterLogin(false, "/songs", true), undefined);
});

test("login links the app opens in the popup", () => {
  const o = "https://tt.example";
  assert.deepEqual(L.loginLinkTarget(o + "/login?next=%2Fsongs", o, "/rooms/x"),
    { popup: "/login?next=%2Fsongs&popup=1", page: "/login?next=%2Fsongs" });
  // no next on the link: back to the page the click came from
  assert.deepEqual(L.loginLinkTarget("/register", o, "/rooms/x?mode=remote"),
    { popup: "/register?next=%2Frooms%2Fx%3Fmode%3Dremote&popup=1", page: "/register?next=%2Frooms%2Fx%3Fmode%3Dremote" });
  assert.equal(L.loginLinkTarget(o + "/login.html", o, "/").popup, "/login?next=%2F&popup=1");
  // other parameters (an invite code) are kept; a foreign next isn't
  assert.deepEqual(L.loginLinkTarget(o + "/register.html?invite=abc&next=%2F%2Fevil.example", o, "/songs"),
    { popup: "/register?invite=abc&next=%2Fsongs&popup=1", page: "/register?invite=abc&next=%2Fsongs" });
  // what the page in the popup reads back
  const u = new URL(L.loginLinkTarget("/login", o, "/liked").popup, o);
  assert.equal(L.isPopup(u.search), true);
  assert.equal(L.nextFrom(u.search), "/liked");
  for (const other of ["/password", "/setup", "/authorize", "/link", "/songs", "/login/x", "/rooms/login",
    "https://elsewhere.example/login", "http://tt.example/login"]) {
    assert.equal(L.loginLinkTarget(other, o, "/"), undefined, other);
  }
  assert.deepEqual([...L.LOGIN_PAGE_PATHS].sort(), ["/authorize", "/link", "/login", "/login.html", "/password",
    "/password.html", "/register", "/register.html", "/setup", "/setup.html"]);
});
