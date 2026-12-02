import { test } from 'node:test';
import assert from 'node:assert/strict';
import { cameraUrl, cacheKeys, isCompleteImage, repairJpeg } from '../src/index.js';

test('accepts known camera hosts and drops the app cache-buster', () => {
  const u = cameraUrl('https://kamere.dars.si/kamere/x/Cam_0001.jpg?t=123');
  assert.equal(u.toString(), 'https://kamere.dars.si/kamere/x/Cam_0001.jpg');
  // http/https and drsc.si/www.drsc.si are the same camera.
  assert.equal(
    cameraUrl('http://drsc.si/kamere/Neblo/Neb1_0001.jpg').toString(),
    cameraUrl('https://www.drsc.si/kamere/Neblo/Neb1_0001.jpg?t=5').toString(),
  );
});

test('rejects other hosts and schemes (no open proxy)', () => {
  assert.equal(cameraUrl('https://example.com/a.jpg'), null);
  assert.equal(cameraUrl('https://kamere.dars.si.evil.com/a.jpg'), null);
  assert.equal(cameraUrl('file:///etc/passwd'), null);
  assert.equal(cameraUrl('not a url'), null);
  assert.equal(cameraUrl(null), null);
});

test('cache key ignores the buster so all clients share a frame', () => {
  const a = cacheKeys(cameraUrl('https://kamere.dars.si/a.jpg?t=1'));
  const b = cacheKeys(cameraUrl('https://kamere.dars.si/a.jpg?t=2'));
  assert.equal(a.fresh.url, b.fresh.url);
  assert.notEqual(a.fresh.url, a.stale.url);
});

import { hourStamp, stampToDate, sliceOf, camerasFromFeeds, SLICES } from '../src/snapshots.js';

test('hour stamps round-trip in UTC', () => {
  const d = new Date(Date.UTC(2026, 10, 26, 21, 37));
  assert.equal(hourStamp(d), '2026112621');
  assert.equal(stampToDate('2026112621').toISOString(), '2026-11-26T21:00:00.000Z');
  assert.equal(stampToDate('nope'), null);
});

test('every camera falls in one stable slice', () => {
  const s = sliceOf('a1b2c3d4e5f6a1b2c3d4e5f6');
  assert.ok(s >= 0 && s < SLICES);
  assert.equal(s, sliceOf('a1b2c3d4e5f6a1b2c3d4e5f6'));
});

test('feeds yield allowed, de-duplicated camera URLs', () => {
  const dars = '{"features":[{"properties":{"Image":"https://kamere.dars.si/a.jpg"}},{"properties":{"Image":"https://kamere.dars.si/a.jpg?t=1"}}]}';
  const ceste = '[{"cameraLink":"https:\\/\\/kamere.dars.si\\/b.jpg"},{"cameraLink":"https://evil.example/x.jpg"}]';
  assert.deepEqual(camerasFromFeeds([dars, ceste]).sort(), [
    'https://kamere.dars.si/a.jpg',
    'https://kamere.dars.si/b.jpg',
  ]);
});

import { storeHourly, latestSnapshot } from '../src/snapshots.js';

function fakeR2() {
  const objects = new Map();
  let puts = 0;
  return {
    objects,
    get puts() { return puts; },
    async head(k) { return objects.has(k) ? { key: k } : null; },
    async get(k) { return objects.get(k) ?? null; },
    async put(k, body, opts) { puts++; objects.set(k, { body, ...opts }); },
  };
}

test('only one snapshot per camera per hour, however often it is offered', async () => {
  const SNAPS = fakeR2();
  const env = { SNAPS };
  const cam = 'https://kamere.dars.si/a.jpg';
  const t = (h, m) => new Date(Date.UTC(2026, 10, 26, h, m));
  assert.equal(await storeHourly(env, cam, 'one', 'image/jpeg', t(21, 1)), true);
  assert.equal(await storeHourly(env, cam, 'two', 'image/jpeg', t(21, 30)), false);
  assert.equal(await storeHourly(env, cam, 'three', 'image/jpeg', t(21, 59)), false);
  assert.equal(await storeHourly(env, cam, 'next', 'image/jpeg', t(22, 0)), true);
  assert.equal(SNAPS.puts, 2);
  assert.equal(SNAPS.objects.size, 2);
  // The 21:00 frame is the first one offered that hour.
  assert.equal((await latestSnapshot(env, cam, t(21, 45))).body, 'one');
  // At 22:10 the newest is 22:00; at 23:30 it falls back to 22:00 too.
  assert.equal((await latestSnapshot(env, cam, t(22, 10))).body, 'next');
  assert.equal((await latestSnapshot(env, cam, t(23, 30))).body, 'next');
  assert.equal(await latestSnapshot(env, cam, new Date(t(23, 30).getTime() + 3600e3)), null);
});

import { weatherPoints, mergeWeatherHour, stationSeries } from '../src/snapshots.js';

test('weather history keeps one entry per hour and the newest 25', () => {
  const feed = [
    { stationId: 2, weather: { outdoorTemperatureC: 1.5, humidityPercentage: 90, windSpeedKmh: 3, windGustKmh: null, dailyRainMm: 6, windDirection: 'ESE       ' } },
    { stationId: 3, weather: null },
  ];
  const pts = weatherPoints(feed);
  assert.deepEqual(pts, { 2: [1.5, 90, 3, null, 6, 'ESE'] });
  let doc = { hours: [] };
  for (let h = 0; h < 30; h++) {
    doc = mergeWeatherHour(doc, h < 24 ? `20261126${String(h).padStart(2, '0')}` : `20261127${String(h - 24).padStart(2, '0')}`, pts);
  }
  assert.equal(doc.hours.length, 25);
  doc = mergeWeatherHour(doc, '2026112705', { 2: [9, 1, 1, 1, 1] });
  assert.equal(doc.hours.length, 25);
  const series = stationSeries(doc, '2');
  assert.equal(series.at(-1).t, 9);
  assert.equal(series.at(-1).d, null); // older hours have no direction
  assert.equal(series[0].d, 'ESE');
  assert.equal(series.at(-1).at, '2026-11-27T05:00:00Z');
  assert.deepEqual(stationSeries(doc, '999'), []);
});

test('isCompleteImage rejects half-written JPEGs', async () => {
  const { isCompleteImage } = await import('../src/index.js');
  const whole = new Uint8Array([0xff, 0xd8, 1, 2, 3, 0xff, 0xd9]).buffer;
  const padded = new Uint8Array([0xff, 0xd8, 1, 0xff, 0xd9, 0, 0]).buffer;
  const cut = new Uint8Array([0xff, 0xd8, 1, 2, 3, 4, 5]).buffer;
  assert.equal(isCompleteImage(whole, 'image/jpeg'), true);
  assert.equal(isCompleteImage(padded, 'image/jpeg'), true);
  assert.equal(isCompleteImage(cut, 'image/jpeg'), false);
  assert.equal(isCompleteImage(cut, 'image/png'), true);
});

test('repairJpeg appends the end marker to a cut-off JPEG only', () => {
  const cut = new Uint8Array(2048);
  cut[0] = 0xff;
  cut[1] = 0xd8;
  const fixed = new Uint8Array(repairJpeg(cut.buffer, 'image/jpeg'));
  assert.equal(fixed.length, 2050);
  assert.ok(isCompleteImage(fixed.buffer, 'image/jpeg'));
  // Already whole, not a JPEG, or too small to be a frame: unchanged.
  const whole = new Uint8Array([...cut.slice(0, 1024), 0xff, 0xd9]);
  assert.equal(repairJpeg(whole.buffer, 'image/jpeg').byteLength, whole.length);
  assert.equal(repairJpeg(cut.buffer, 'image/png').byteLength, 2048);
  assert.equal(repairJpeg(new Uint8Array([0xff, 0xd8, 0]).buffer, 'image/jpeg').byteLength, 3);
});

test('camerasFromFeeds splits fields that list several cameras', () => {
  const body = JSON.stringify([
    { cameraLink: 'https://kamere.dars.si/k/A_0001.jpg;https://kamere.dars.si/k/B_0001.jpg' },
  ]);
  assert.deepEqual(camerasFromFeeds([body]).sort(), [
    'https://kamere.dars.si/k/A_0001.jpg',
    'https://kamere.dars.si/k/B_0001.jpg',
  ]);
});

import {
  TTL_MINUTES,
  fromMetadata,
  isLive,
  mergeReport,
  parseReport,
  reportId,
} from '../src/reports.js';
import worker from '../src/index.js';

test('reports: only known types inside Slovenia', () => {
  assert.deepEqual(parseReport({ type: 'radar', lat: 46.05, lon: 14.5 }), {
    type: 'radar',
    lat: 46.05,
    lon: 14.5,
  });
  assert.equal(parseReport({ type: 'ufo', lat: 46.05, lon: 14.5 }), null);
  assert.equal(parseReport({ type: 'radar', lat: 48.2, lon: 16.4 }), null); // Vienna
  assert.equal(parseReport({ type: 'radar', lat: '46.05', lon: 14.5 }), null);
  assert.equal(parseReport({ type: 'toString', lat: 46.05, lon: 14.5 }), null);
  assert.equal(parseReport(null), null);
});

test('reports: same type at the same spot is one report', () => {
  assert.equal(reportId('radar', 46.05012, 14.50031), reportId('radar', 46.05049, 14.50008));
  assert.notEqual(reportId('radar', 46.05, 14.5), reportId('policija', 46.05, 14.5));
  const now = 1_800_000_000_000;
  const first = mergeReport(null, { type: 'radar', lat: 46.05, lon: 14.5 }, now);
  assert.equal(first.count, 1);
  const again = mergeReport(first, { type: 'radar', lat: 46.05, lon: 14.5 }, now + 60000);
  assert.equal(again.count, 2);
  assert.equal(again.at, now + 60000);
  // An expired one starts over.
  const later = now + (TTL_MINUTES.radar + 1) * 60000;
  assert.equal(mergeReport(first, { type: 'radar', lat: 46.05, lon: 14.5 }, later).count, 1);
});

test('reports: expire after their type TTL', () => {
  const now = 1_800_000_000_000;
  const r = { type: 'zastoj', at: now };
  assert.equal(isLive(r, now + 44 * 60000), true);
  assert.equal(isLive(r, now + 46 * 60000), false);
  assert.equal(isLive({ type: 'ufo', at: now }, now), false);
  assert.equal(fromMetadata('reports/x', { type: 'radar', lat: 'a', lon: '1', at: '1' }), null);
});

/** In-memory stand-ins for the R2 bucket and the edge cache. */
function fakeEnv() {
  const objects = new Map();
  return {
    SNAPS: {
      async head(key) {
        return objects.has(key) ? { key, customMetadata: objects.get(key) } : null;
      },
      async put(key, _body, opts) {
        objects.set(key, opts.customMetadata);
      },
      async list({ prefix }) {
        return {
          truncated: false,
          objects: [...objects]
            .filter(([k]) => k.startsWith(prefix))
            .map(([key, customMetadata]) => ({ key, customMetadata })),
        };
      },
      async delete() {},
    },
  };
}

test('reports: POST stores a report and GET lists it', async () => {
  const cached = new Map();
  globalThis.caches = {
    default: {
      async match(req) {
        return cached.get(req.url)?.clone();
      },
      async put(req, res) {
        cached.set(req.url, res);
      },
      async delete(req) {
        cached.delete(req.url);
      },
    },
  };
  const env = fakeEnv();
  const ctx = { waitUntil() {} };
  const post = (body) =>
    worker.fetch(
      new Request('https://x.test/reports', { method: 'POST', body: JSON.stringify(body) }),
      env,
      ctx,
    );

  assert.equal((await post({ type: 'radar', lat: 46.05, lon: 14.5 })).status, 201);
  assert.equal((await post({ type: 'radar', lat: 46.05, lon: 14.5 })).status, 200);
  assert.equal((await post({ type: 'radar', lat: 0, lon: 0 })).status, 400);
  const bad = await worker.fetch(
    new Request('https://x.test/reports', { method: 'POST', body: 'nope' }),
    env,
    ctx,
  );
  assert.equal(bad.status, 400);

  const list = await worker.fetch(new Request('https://x.test/reports'), env, ctx);
  const { reports } = await list.json();
  assert.equal(reports.length, 1);
  assert.equal(reports[0].type, 'radar');
  assert.equal(reports[0].count, 2);

  // Other paths still refuse a POST.
  const cam = await worker.fetch(new Request('https://x.test/cam', { method: 'POST' }), env, ctx);
  assert.equal(cam.status, 405);
});
