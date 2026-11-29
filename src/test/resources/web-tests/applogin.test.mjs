// Unit tests for web/src/applogin.ts (compiled), run with Node's test runner by AppLoginJsTest.
// The module path comes in APPLOGIN_JS.
import { test } from "node:test";
import assert from "node:assert/strict";
import { pathToFileURL } from "node:url";

const A = await import(pathToFileURL(process.env.APPLOGIN_JS).href);

const SEARCH = "?response_type=code&client_id=togethertunes-app&redirect_uri=http%3A%2F%2F127.0.0.1%3A5000%2Fcallback"
  + "&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&code_challenge_method=S256&state=a%20b&device_name=Mac&extra=1";

test("the check passes the query on as is", () => {
  assert.equal(A.authorizeCheckPath(SEARCH), "/api/oauth/authorize-check" + SEARCH);
  assert.equal(A.authorizeCheckPath(SEARCH.slice(1)), "/api/oauth/authorize-check" + SEARCH);
  assert.equal(A.authorizeCheckPath(""), "/api/oauth/authorize-check");
});

test("the decision's body carries the request's parameters, decoded, and nothing else", () => {
  assert.deepEqual(A.authorizeBody(SEARCH, "allow"), {
    response_type: "code", client_id: "togethertunes-app", redirect_uri: "http://127.0.0.1:5000/callback",
    code_challenge: "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", code_challenge_method: "S256", state: "a b",
    device_name: "Mac", decision: "allow",
  });
  assert.deepEqual(A.authorizeBody("?client_id=x", "deny"), { client_id: "x", decision: "deny" });
});

test("error texts never name the details of a bad request, and every code has one", () => {
  for (const code of ["unsupported_response_type", "invalid_client", "invalid_redirect_uri", "invalid_code_challenge",
    "unsupported_challenge_method", "invalid_state", "invalid_device_name", "network_error", "something_new"]) {
    const text = A.authorizeErrorText(code);
    assert.ok(text.length > 10, code);
    assert.ok(!text.includes(code), code);
  }
  assert.match(A.authorizeErrorText("invalid_redirect_uri"), /address that isn't allowed/);
});

test("consent and done texts", () => {
  assert.equal(A.consentQuestion("Siggi's iPhone"), "Allow the TogetherTunes app on “Siggi's iPhone” to use your account?");
  assert.match(A.doneText(true), /return to the app/);
  assert.match(A.doneText(false), /^Denied/);
});

test("Settings -> Sessions names app logins", () => {
  assert.equal(A.sessionDevice({ kind: "bearer", app: true, label: "Phone" }, "Safari on iOS"), "App: Phone");
  assert.equal(A.sessionDevice({ kind: "bearer", app: true }, "x"), "App: TogetherTunes app");
  assert.equal(A.sessionDevice({ kind: "cookie" }, "Firefox on Linux"), "Firefox on Linux");
  assert.equal(A.sessionKind({ kind: "bearer", app: true }), "App");
  assert.equal(A.sessionKind({ kind: "bearer" }), "Token");
  assert.equal(A.sessionKind({ kind: "cookie" }), "Browser");
});

test("user codes are normalized like the server does: case, dashes and spaces don't matter", () => {
  assert.equal(A.normalizeUserCode("BCDF-GHJK"), "BCDFGHJK");
  assert.equal(A.normalizeUserCode("bcdf ghjk"), "BCDFGHJK");
  assert.equal(A.normalizeUserCode(" b-c-d-f-g-h-j-k "), "BCDFGHJK");
  assert.equal(A.normalizeUserCode("BCDF-GHJ"), null, "too short");
  assert.equal(A.normalizeUserCode("BCDF-GHJKL"), null, "too long");
  assert.equal(A.normalizeUserCode("ABCD-EFGH"), null, "vowels aren't in the alphabet");
  assert.equal(A.normalizeUserCode(""), null);
  assert.equal(A.USER_CODE_ALPHABET, "BCDFGHJKLMNPQRSTVWXZ");
  assert.equal(A.formatUserCode("bcdfghjk"), "BCDF-GHJK");
  assert.equal(A.formatUserCode("nonsense"), "nonsense");
});

test("the /link field starts with ?code=, formatted", () => {
  assert.equal(A.linkCodeFromSearch("?code=BCDF-GHJK"), "BCDF-GHJK");
  assert.equal(A.linkCodeFromSearch("?code=bcdfghjk&x=1"), "BCDF-GHJK");
  assert.equal(A.linkCodeFromSearch("?code=%20LMNP-QRST%20"), "LMNP-QRST");
  assert.equal(A.linkCodeFromSearch(""), "");
  assert.equal(A.linkCodeFromSearch("?code=" + "x".repeat(100)).length, 32);
});

test("the /link page's texts", () => {
  for (const code of ["invalid_user_code", "rate_limited", "network_error", "something_new"]) {
    assert.ok(A.linkErrorText(code).length > 0, code);
  }
  assert.match(A.linkErrorText("invalid_user_code"), /wrong or has expired/);
  assert.match(A.linkErrorText("rate_limited"), /Too many/);
  assert.match(A.linkDoneText(true, "TV"), /^Done\..*“TV”/);
  assert.match(A.linkDoneText(false, "TV"), /^Denied\./);
});
