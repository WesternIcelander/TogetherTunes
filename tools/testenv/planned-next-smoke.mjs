// Planned next smoke (docs/rooms.md#planned-next): two short items back to back (gap 0); the web
// player starts the second one itself at `timeline.next.startsAtServerMs`, although every socket
// message reaches the page 1.5 s late, so the server's "now playing the second one" can't be what
// started it.
//
//   web/node/node tools/testenv/planned-next-smoke.mjs
import { start } from './smoke.mjs';

const DELAY_MS = 1500;
const t0 = Date.now();
const env = await start({ viewport: { width: 1400, height: 900 }, autoplay: true });
let failed = false;
const check = (ok, what) => {
  console.log((ok ? 'ok   ' : 'FAIL ') + what);
  if (!ok) failed = true;
};
// Before any page script: socket messages are logged on arrival and handed on after __tt.delayMs;
// media `playing` events are logged.
const HOOK = `(() => {
  const tt = window.__tt = { delayMs: 0, msgs: [], plays: [] };
  const d = Object.getOwnPropertyDescriptor(WebSocket.prototype, 'onmessage');
  Object.defineProperty(WebSocket.prototype, 'onmessage', {
    configurable: true,
    get() { return d.get.call(this); },
    set(fn) {
      d.set.call(this, typeof fn !== 'function' ? fn : (ev) => {
        const delay = tt.delayMs;
        tt.msgs.push({ at: Date.now(), deliveredAt: Date.now() + delay, data: String(ev.data) });
        if (delay > 0) setTimeout(() => fn.call(this, ev), delay); else fn.call(this, ev);
      });
    },
  });
  document.addEventListener('playing', (e) => tt.plays.push({ at: Date.now(), src: e.target.currentSrc || '' }), true);
})();`;
try {
  const page = env.page;
  await page.send('Page.addScriptToEvaluateOnNewDocument', { source: HOOK });
  await env.login(page, 'A');
  await page.goto('/rooms/' + env.manifest.room.slug);
  await page.waitFor(() => window.togetherTunesPlayer !== undefined && window.__tt !== undefined);
  const first = env.manifest.items.audioCover;
  const second = env.manifest.items.audioNoCover;
  // queue both over a socket of its own (its acks aren't delayed yet)
  await page.eval((slug, ids) => new Promise((resolve, reject) => {
    const ws = new WebSocket(location.origin.replace(/^http/, 'ws') + '/ws');
    const timer = setTimeout(() => reject(new Error('no ack')), 8000);
    let rid = 1;
    ws.onopen = () => ws.send(JSON.stringify({ type: 'join', room: slug, mode: 'remote', rid: rid }));
    ws.onmessage = (m) => {
      const msg = JSON.parse(m.data);
      if (msg.type === 'error') { clearTimeout(timer); ws.close(); reject(new Error(msg.code + ': ' + msg.message)); }
      if (msg.type !== 'ack' || msg.rid !== rid) return;
      if (rid > ids.length) { clearTimeout(timer); ws.close(); resolve(true); return; }
      rid++;
      ws.send(JSON.stringify({ type: 'queue.add', rid, itemId: ids[rid - 2] }));
    };
  }), env.manifest.room.slug, [first.id, second.id]);
  await page.waitFor((id) => window.__tt.plays.some((p) => p.src.includes(id)), { args: [first.id], timeoutMs: 10000 });
  await page.eval((ms) => { window.__tt.delayMs = ms; return true; }, DELAY_MS);
  await page.waitFor((id) => window.__tt.plays.some((p) => p.src.includes(id)), { args: [second.id], timeoutMs: 15000 });
  await new Promise((r) => setTimeout(r, DELAY_MS + 500));
  const tt = await page.eval(() => window.__tt);
  const msgs = tt.msgs.map((m) => ({ ...m, msg: JSON.parse(m.data) }));
  // the last planned start for the second entry the page knew about, and when the server said it is current
  let planned;
  let entryId;
  let confirmed;
  for (const m of msgs) {
    const next = m.msg.timeline?.next;
    if (next !== undefined && (m.msg.queue ?? []).concat(m.msg.upsert ?? []).some((e) => e.item?.id === second.id
        && e.entryId === next.entryId) || (next !== undefined && next.entryId === entryId)) {
      planned = next;
      entryId = next.entryId;
    }
    if (entryId !== undefined && confirmed === undefined && m.msg.timeline?.entryId === entryId) confirmed = m;
  }
  check(planned !== undefined, 'the state carried timeline.next for the second entry: ' + JSON.stringify(planned));
  check(planned?.committed === true, 'committed before the end');
  const play = tt.plays.find((p) => p.src.includes(second.id));
  const late = play.at - planned.startsAtServerMs;
  check(Math.abs(late) <= 50, `started within 50 ms of its planned start: ${late} ms`);
  check(confirmed !== undefined, 'the server confirmed it');
  if (confirmed !== undefined) {
    check(confirmed.msg.timeline.anchorServerMs === planned.startsAtServerMs && confirmed.msg.timeline.anchorPositionMs === 0,
      'anchored at the planned start: ' + JSON.stringify(confirmed.msg.timeline));
    check(play.at < confirmed.deliveredAt, `started ${confirmed.deliveredAt - play.at} ms before the server's message reached the page`);
  }
  const dbg = await page.eval(() => window.togetherTunesPlayer.debug());
  console.log('player drift', dbg.driftMs);
  check(JSON.stringify(dbg).includes(second.id), 'still playing the second entry');
} catch (e) {
  failed = true;
  console.error('FAILED:', e.message);
} finally {
  const report = await env.stop();
  console.log('page errors:', JSON.stringify(report.pageErrors));
  console.log('dialogs:', JSON.stringify(report.dialogs));
  console.log(`done in ${Date.now() - t0} ms`);
}
process.exit(failed ? 1 : 0);
