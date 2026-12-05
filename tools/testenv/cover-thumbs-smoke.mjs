// Cover thumbnails smoke (docs/library-and-ingest.md#cover-thumbnails): list rows and the player
// bar load cover-thumb.jpg, the Now Playing View's card the full cover.jpg (the page's resource log).
//
//   web/node/node tools/testenv/cover-thumbs-smoke.mjs
import { start } from './smoke.mjs';

const t0 = Date.now();
const env = await start({ viewport: { width: 1400, height: 900 } });
let failed = false;
const check = (ok, what) => {
  console.log((ok ? 'ok   ' : 'FAIL ') + what);
  if (!ok) failed = true;
};
/** The /media/ URLs the page loaded since the last clear. */
const loaded = (page) => page.eval(() => performance.getEntriesByType('resource').map((e) => new URL(e.name).pathname)
  .filter((p) => p.startsWith('/media/')));
const clear = (page) => page.eval(() => { performance.clearResourceTimings(); return true; });
try {
  const page = env.page;
  const item = env.manifest.items.audioCover;
  await env.login(page, 'A');

  // the library: the row's cover is the thumbnail
  await page.goto('/songs');
  await page.waitFor((id) => [...document.querySelectorAll('img.row-cover')].some((i) => i.src.includes(id) && i.complete
    && i.naturalWidth > 0), { args: [item.id] });
  let urls = await loaded(page);
  check(urls.includes(`/media/${item.id}/cover-thumb.jpg`), 'library row loads cover-thumb.jpg');
  check(!urls.some((u) => u.endsWith('/cover.jpg')), 'library rows load no full cover: ' + JSON.stringify(urls));
  const size = await page.eval((id) => {
    const i = [...document.querySelectorAll('img.row-cover')].find((x) => x.src.includes(id));
    return [i.naturalWidth, i.naturalHeight];
  }, item.id);
  check(Math.max(...size) <= 200, 'the thumbnail is at most 200 px: ' + size);

  // the room: play the item, then the player bar (thumbnail) and Now Playing's card (full cover)
  await page.goto('/rooms/' + env.manifest.room.slug);
  await page.waitFor('#pb-cover');
  const ack = await page.eval((slug, id) => new Promise((resolve, reject) => {
    const ws = new WebSocket(location.origin.replace(/^http/, 'ws') + '/ws');
    const timer = setTimeout(() => reject(new Error('no ack')), 8000);
    ws.onopen = () => ws.send(JSON.stringify({ type: 'join', room: slug, mode: 'remote', rid: 1 }));
    ws.onmessage = (m) => {
      const msg = JSON.parse(m.data);
      if (msg.type === 'ack' && msg.rid === 1) ws.send(JSON.stringify({ type: 'queue.add', rid: 2, itemId: id }));
      if (msg.type === 'ack' && msg.rid === 2) { clearTimeout(timer); ws.close(); resolve(msg); }
      if (msg.type === 'error') { clearTimeout(timer); ws.close(); reject(new Error(msg.code + ': ' + msg.message)); }
    };
  }), env.manifest.room.slug, item.id);
  console.log('queued', JSON.stringify(ack));
  await page.waitFor((id) => {
    const c = document.getElementById('pb-cover');
    return c instanceof HTMLImageElement && c.src.includes(id) && c.complete && c.naturalWidth > 0;
  }, { args: [item.id], timeoutMs: 20000 });
  const pb = await page.eval(() => new URL(document.getElementById('pb-cover').src).pathname);
  check(/\/v\/\d+\/cover-thumb\.jpg$/.test(pb), 'player bar shows the versioned thumbnail: ' + pb);
  const queueImgs = await page.eval(() => [...document.querySelectorAll('img.entry-cover')].map((i) => new URL(i.src).pathname));
  check(queueImgs.every((u) => u.endsWith('/cover-thumb.jpg')), 'queue/history covers are thumbnails: ' + JSON.stringify(queueImgs));

  await clear(page);
  await page.goto('/rooms/' + env.manifest.room.slug + '/now-playing');
  await page.waitFor(() => {
    const c = document.querySelector('img.card-cover');
    return c instanceof HTMLImageElement && c.complete && c.naturalWidth > 0;
  }, { timeoutMs: 20000 });
  const card = await page.eval(() => {
    const c = document.querySelector('img.card-cover');
    return [new URL(c.src).pathname, c.naturalWidth, c.naturalHeight];
  });
  check(/\/v\/\d+\/cover\.jpg$/.test(card[0]), 'Now Playing card shows the full cover: ' + card[0]);
  check(Math.max(card[1], card[2]) > 200, 'the full cover is larger than a thumbnail: ' + card.slice(1));
  urls = await loaded(page);
  check(urls.some((u) => /\/v\/\d+\/cover\.jpg$/.test(u)), 'Now Playing loads the full cover: ' + JSON.stringify(urls));
} catch (e) {
  failed = true;
  console.error('FAILED:', e.message);
} finally {
  const report = await env.stop();
  console.log('page errors:', JSON.stringify(report.pageErrors));
  console.log('console errors:', JSON.stringify(report.consoleErrors));
  console.log('dialogs:', JSON.stringify(report.dialogs));
  if (report.pageErrors.length > 0 || report.dialogs.length > 0) failed = true;
  console.log(`done in ${Date.now() - t0} ms`);
}
process.exit(failed ? 1 : 0);
