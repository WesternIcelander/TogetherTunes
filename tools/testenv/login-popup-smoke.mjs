// Smoke for the standalone login pages and the single-page app's login popup (docs/ui.md#login-pages):
//
// 1. from / logged out, Log in opens the popup (no native dialogs); logging in as A there closes it,
//    and the opener shows A's library without a reload;
// 2. from the room logged out, its "log in" link does the same, and the room view stays (no reload);
// 3. Register likewise for a new user (registration opened for the test);
// 4. a blocked popup (window.open stubbed to return null) loads /login?next=<current path> in the page;
// 5. /login?next=/songs opened directly logs in and lands on /songs;
// 6. /authorize (app login, PKCE) and /link (device code) still complete, through the login page;
// 7. a user with a temporary password reaches /password and then their page, as a full page and in
//    the popup.
//
//   web/node/node tools/testenv/login-popup-smoke.mjs
import crypto from 'node:crypto';
import http from 'node:http';
import { start } from './smoke.mjs';

const t0 = Date.now();
const env = await start({ viewport: { width: 1400, height: 900 } });
let failed = false;
const ok = (what) => console.log('ok', what);
function check(cond, what) {
  if (!cond) throw new Error('check failed: ' + what);
}

/** Fills the login form of a login page (popup or full page) and submits it. */
async function logIn(page, username, password) {
  await page.waitFor('#login-form input[name=username]');
  await page.type('#login-form input[name=username]', username);
  await page.type('#login-form input[name=password]', password);
  await page.click('#login-form button[type=submit]');
}

async function waitClosed(popup, what) {
  for (let i = 0; i < 100; i++) {
    if (await env.popupGone(popup)) return;
    await new Promise((r) => setTimeout(r, 100));
  }
  let state = '';
  try {
    state = await popup.eval('location.href + " | " + document.body.innerText.slice(0, 400)');
  } catch (e) {
    state = e.message;
  }
  throw new Error(what + ': the popup did not close: ' + state);
}

/** A loopback "app" that receives the /authorize redirect. */
function callbackServer() {
  return new Promise((resolve) => {
    const hits = [];
    const server = http.createServer((req, res) => {
      hits.push(req.url);
      res.end('ok');
    });
    server.listen(0, '127.0.0.1', () => resolve({ server, hits, port: server.address().port }));
  });
}

let cb;
let admin;
try {
  const A = env.manifest.users.A;
  const B = env.manifest.users.B;
  const songTitle = env.manifest.items.audioCover.title;

  // 1. From the front page.
  {
    const page = env.page;
    await page.goto('/');
    await page.waitFor('#site-nav a[href^="/login"]');
    await page.eval('window.__noReload = 1');
    await page.click('#site-nav a[href^="/login"]');
    const popup = await env.waitForPopup(page, { urlIncludes: '/login?' });
    const url = await popup.eval('location.pathname + location.search');
    check(url.includes('popup=1'), 'popup URL ' + url);
    await logIn(popup, A.username, A.password);
    await waitClosed(popup, 'front page login');
    await page.waitFor((t) => location.pathname === '/songs' && document.body.textContent.includes(t), { args: [songTitle] });
    check(await page.eval('window.__noReload === 1'), 'the opener was not reloaded');
    check(await page.eval('document.getElementById("site-nav").textContent.includes("Alice")'), 'the header shows A');
    ok('1. Log in from / opens the popup; the opener shows A\'s library without a reload');
  }

  // 2. From the room, as an anonymous listener.
  {
    const page = await env.newPage({});
    await page.goto('/rooms/testroom');
    await page.waitFor('#room-identity a[href^="/login"]');
    await page.eval('window.__noReload = 1');
    await page.click('#room-identity a[href^="/login"]');
    const popup = await env.waitForPopup(page, { urlIncludes: '/login?' });
    const url = await popup.eval('location.search');
    check(url.includes('next=%2Frooms%2Ftestroom'), 'next back to the room: ' + url);
    await logIn(popup, A.username, A.password);
    await waitClosed(popup, 'room login');
    await page.waitFor(() => document.getElementById('site-nav').textContent.includes('Alice'));
    check(await page.eval('window.__noReload === 1 && location.pathname === "/rooms/testroom"'), 'still the room, no reload');
    await page.waitFor(() => document.querySelector('#room-identity a[href^="/login"]') === null);
    ok('2. Log in from the room: the room view stays, now as A');
  }

  // 3. Register.
  {
    admin = await env.api('A');
    await admin.call('PATCH', '/api/admin/settings', { 'registration.mode': 'open' });
    const page = await env.newPage({});
    await page.goto('/');
    await page.waitFor('#site-nav a[href^="/register"]');
    await page.eval('window.__noReload = 1');
    await page.click('#site-nav a[href^="/register"]');
    const popup = await env.waitForPopup(page, { urlIncludes: '/register?' });
    await popup.waitFor('#register-form');
    await popup.type('#register-form input[name=username]', 'carol');
    await popup.type('#register-form input[name=displayName]', 'Carol');
    await popup.type('#register-form input[name=password]', 'carol-test-password');
    await popup.type('#register-form input[name=password2]', 'carol-test-password');
    await popup.click('#register-form button[type=submit]');
    await waitClosed(popup, 'register');
    await page.waitFor(() => location.pathname === '/songs' && document.getElementById('site-nav').textContent.includes('Carol'));
    check(await page.eval('window.__noReload === 1'), 'the opener was not reloaded');
    ok('3. Register opens the popup; the new account shows in the opener without a reload');
  }

  // 4. A blocked popup.
  {
    const page = await env.newPage({});
    await page.goto('/rooms/');
    await page.waitFor('#site-nav a[href^="/login"]');
    await page.eval('window.open = () => null');
    await page.click('#site-nav a[href^="/login"]');
    await page.waitFor(() => location.pathname === '/login' && document.getElementById('login-form') !== null);
    const search = await page.eval('location.search');
    check(search === '?next=%2Frooms%2F', 'blocked popup → ' + search);
    ok('4. A blocked popup loads /login?next=/rooms/ in the page');
  }

  // 5. /login?next=/songs opened directly.
  {
    const page = await env.newPage({});
    await page.goto('/login?next=%2Fsongs');
    check(await page.eval('document.querySelector("script[src=\\"/js/app.js\\"]") === null'), 'not the app document');
    await logIn(page, A.username, A.password);
    await page.waitFor((t) => location.pathname === '/songs' && document.body.textContent.includes(t), { args: [songTitle] });
    ok('5. /login?next=/songs as a full page lands on /songs');
  }

  // 6. App login: /authorize (PKCE) and /link (device code).
  {
    cb = await callbackServer();
    const verifier = crypto.randomBytes(32).toString('base64url');
    const challenge = crypto.createHash('sha256').update(verifier).digest('base64url');
    const q = new URLSearchParams({
      response_type: 'code', client_id: 'togethertunes-app', redirect_uri: `http://127.0.0.1:${cb.port}/callback`,
      code_challenge: challenge, code_challenge_method: 'S256', state: 'st1', device_name: 'Smoke Phone',
    });
    const page = await env.newPage({});
    await page.goto('/authorize?' + q);
    await page.waitFor(() => location.pathname === '/login');
    await logIn(page, A.username, A.password);
    await page.waitFor(() => location.pathname === '/authorize' && !document.getElementById('authorize-consent').hidden);
    await page.click('#authorize-allow');
    await page.waitFor(() => location.pathname === '/callback', { timeoutMs: 15000 });
    const hit = cb.hits.find((u) => u.startsWith('/callback?'));
    check(hit && hit.includes('code=') && hit.includes('state=st1'), 'callback ' + hit);
    const code = new URLSearchParams(hit.split('?')[1]).get('code');
    const token = await (await env.api()).raw('POST', '/api/oauth/token', {
      body: new URLSearchParams({ grant_type: 'authorization_code', code, redirect_uri: q.get('redirect_uri'),
        client_id: 'togethertunes-app', code_verifier: verifier }).toString(),
      contentType: 'application/x-www-form-urlencoded',
    });
    check(token.status === 200, 'token exchange ' + token.status);
    ok('6a. /authorize: login page, consent, redirect with a code that exchanges');

    const anon = await env.api();
    const device = await anon.call('POST', '/api/oauth/device', { client_id: 'togethertunes-app', device_name: 'Smoke TV' });
    const linkPage = await env.newPage({});
    await linkPage.goto('/link?code=' + encodeURIComponent(device.user_code));
    await linkPage.waitFor(() => location.pathname === '/login');
    await logIn(linkPage, A.username, A.password);
    await linkPage.waitFor(() => location.pathname === '/link' && !document.getElementById('link-form').hidden);
    check((await linkPage.eval('document.getElementById("link-code").value')) === device.user_code, 'code kept');
    await linkPage.click('#link-form button[type=submit]');
    await linkPage.waitFor('#link-allow');
    await linkPage.click('#link-allow');
    await linkPage.waitFor(() => !document.getElementById('link-done').hidden);
    ok('6b. /link: login page, code, Allow');
  }

  // 7. A temporary password (set by an admin; the fixture's B starts with one), as a full page and in the popup.
  {
    const users = await admin.call('GET', '/api/admin/users');
    const bob = (users.items ?? users).find((u) => u.username === B.username);
    await admin.call('POST', `/api/admin/users/${bob.id}/password`, { password: 'bob-temporary-1' });
    const page = await env.newPage({});
    await page.goto('/login?next=%2Fliked');
    await logIn(page, B.username, 'bob-temporary-1');
    await page.waitFor(() => location.pathname === '/password' && !document.getElementById('password-form').hidden);
    check(await page.eval('!document.getElementById("password-temporary").hidden'), 'says the password is temporary');
    await page.type('#password-form input[name=currentPassword]', 'bob-temporary-1');
    await page.type('#password-form input[name=newPassword]', 'bob-new-password-1');
    await page.type('#password-form input[name=newPassword2]', 'bob-new-password-1');
    await page.click('#password-form button[type=submit]');
    await page.waitFor(() => location.pathname === '/liked');
    ok('7a. temporary password: /login → /password → /liked');

    // Logins and password changes share a per-address limit (10, then one per 6 s): let it refill.
    await new Promise((r) => setTimeout(r, 20000));
    // Another user: carol from step 3.
    const carol = (users.items ?? users).find((u) => u.username === 'carol');
    await admin.call('POST', `/api/admin/users/${carol.id}/password`, { password: 'carol-temporary-1' });
    const opener = await env.newPage({});
    await opener.goto('/');
    await opener.waitFor('#site-nav a[href^="/login"]');
    await opener.eval('window.__noReload = 1');
    await opener.click('#site-nav a[href^="/login"]');
    const popup = await env.waitForPopup(opener, { urlIncludes: '/login?' });
    await logIn(popup, 'carol', 'carol-temporary-1');
    await popup.waitFor(() => location.pathname === '/password' && !document.getElementById('password-form').hidden);
    check((await popup.eval('location.search')).includes('popup=1'), 'the popup mode is kept');
    await popup.type('#password-form input[name=currentPassword]', 'carol-temporary-1');
    await popup.type('#password-form input[name=newPassword]', 'carol-new-password-1');
    await popup.type('#password-form input[name=newPassword2]', 'carol-new-password-1');
    await popup.click('#password-form button[type=submit]');
    await waitClosed(popup, 'temporary password in the popup');
    await opener.waitFor(() => location.pathname === '/songs' && document.getElementById('site-nav').textContent.includes('Carol'));
    check(await opener.eval('window.__noReload === 1'), 'the opener was not reloaded');
    ok('7b. temporary password in the popup: /password there, then the opener shows the user');
  }
} catch (e) {
  failed = true;
  console.error('FAILED:', e.message);
} finally {
  cb?.server.close();
  const report = await env.stop();
  console.log('page errors:', JSON.stringify(report.pageErrors));
  console.log('console errors:', JSON.stringify(report.consoleErrors));
  console.log('dialogs:', JSON.stringify(report.dialogs));
  if (report.dialogs.length > 0) failed = true;
  console.log(`done in ${Date.now() - t0} ms`);
}
process.exit(failed ? 1 : 0);
