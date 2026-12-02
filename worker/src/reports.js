// Driver reports (radar, police, accident, obstacle, jam).
//
//   GET  /reports                  → {"reports": [{id,type,lat,lon,at,count}]}
//   POST /reports {type,lat,lon}   → {"report": {...}} (201)
//
// Sent from the phone map, Android Auto and CarPlay. A report lives for a
// while (TTL_MINUTES per type) and then drops out of the list; nobody has to
// remove it. One R2 object per report under `reports/`, with the report
// itself in the object's custom metadata, so one list call returns them all.
//
// There are no accounts. What keeps the list sane:
//  - only known types, only positions inside Slovenia;
//  - the same type at the same spot (~100 m grid) is one report: a repeat
//    raises its count and restarts its clock instead of adding a pin;
//  - at most MAX_ACTIVE live reports.

const PREFIX = 'reports/';
const LIST_CACHE_SECONDS = 30;
const MAX_ACTIVE = 500;
const MAX_BODY_BYTES = 512;

/** Minutes a report of each type stays on the map. */
export const TTL_MINUTES = {
  radar: 120,
  policija: 60,
  nesreca: 90,
  ovira: 90,
  zastoj: 45,
};

// Slovenia with a little margin.
const BOUNDS = { minLat: 45.3, maxLat: 46.95, minLon: 13.3, maxLon: 16.7 };

/** A valid {type, lat, lon} from a request body, or null. */
export function parseReport(body) {
  if (!body || typeof body !== 'object') return null;
  const { type, lat, lon } = body;
  if (!Object.hasOwn(TTL_MINUTES, type)) return null;
  if (typeof lat !== 'number' || typeof lon !== 'number') return null;
  if (!Number.isFinite(lat) || !Number.isFinite(lon)) return null;
  if (lat < BOUNDS.minLat || lat > BOUNDS.maxLat) return null;
  if (lon < BOUNDS.minLon || lon > BOUNDS.maxLon) return null;
  return { type, lat, lon };
}

/** Same type on the same ~100 m grid cell → same id. */
export function reportId(type, lat, lon) {
  return `${type}_${lat.toFixed(3)}_${lon.toFixed(3)}`;
}

export function isLive(report, now) {
  const ttl = TTL_MINUTES[report.type];
  if (!ttl) return false;
  const age = now - report.at;
  return age >= 0 && age < ttl * 60000;
}

/** The stored report of an R2 object (from its custom metadata), or null. */
export function fromMetadata(key, meta) {
  if (!meta) return null;
  const report = {
    id: key.slice(PREFIX.length),
    type: meta.type,
    lat: Number(meta.lat),
    lon: Number(meta.lon),
    at: Number(meta.at),
    count: Number(meta.count) || 1,
  };
  if (![report.lat, report.lon, report.at].every(Number.isFinite)) return null;
  return report;
}

/** A new report, or [existing] seen once more. */
export function mergeReport(existing, incoming, now) {
  if (existing && isLive(existing, now)) {
    return { ...existing, at: now, count: Math.min(existing.count + 1, 99) };
  }
  return {
    id: reportId(incoming.type, incoming.lat, incoming.lon),
    type: incoming.type,
    lat: Number(incoming.lat.toFixed(5)),
    lon: Number(incoming.lon.toFixed(5)),
    at: now,
    count: 1,
  };
}

function json(body, status = 200, maxAge = 0) {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      'Content-Type': 'application/json; charset=utf-8',
      'Cache-Control': maxAge ? `public, max-age=${maxAge}` : 'no-store',
      'Access-Control-Allow-Origin': '*',
    },
  });
}

/** Every stored report, split into live and expired (keys). */
async function listReports(env, now) {
  const live = [];
  const expired = [];
  let cursor;
  do {
    const page = await env.SNAPS.list({
      prefix: PREFIX,
      include: ['customMetadata'],
      cursor,
    });
    for (const obj of page.objects) {
      const report = fromMetadata(obj.key, obj.customMetadata);
      if (report && isLive(report, now)) live.push(report);
      else expired.push(obj.key);
    }
    cursor = page.truncated ? page.cursor : undefined;
  } while (cursor);
  live.sort((a, b) => b.at - a.at);
  return { live, expired };
}

function listCacheKey(request) {
  return new Request(new URL('/reports', request.url).toString());
}

async function handleList(request, env, ctx) {
  const cache = caches.default;
  const key = listCacheKey(request);
  const hit = await cache.match(key);
  if (hit) return hit;

  const { live, expired } = await listReports(env, Date.now());
  if (expired.length) ctx.waitUntil(env.SNAPS.delete(expired.slice(0, 1000)));
  const res = json({ reports: live }, 200, LIST_CACHE_SECONDS);
  ctx.waitUntil(cache.put(key, res.clone()));
  return res;
}

async function handleCreate(request, env, ctx) {
  const text = await request.text();
  if (text.length > MAX_BODY_BYTES) return json({ error: 'Too large' }, 413);
  let body;
  try {
    body = JSON.parse(text);
  } catch {
    return json({ error: 'Bad JSON' }, 400);
  }
  const incoming = parseReport(body);
  if (!incoming) return json({ error: 'Bad report' }, 400);

  const now = Date.now();
  const key = PREFIX + reportId(incoming.type, incoming.lat, incoming.lon);
  const head = await env.SNAPS.head(key);
  const existing = head ? fromMetadata(key, head.customMetadata) : null;
  const repeat = existing && isLive(existing, now);
  if (!repeat) {
    const { live } = await listReports(env, now);
    if (live.length >= MAX_ACTIVE) return json({ error: 'Too many reports' }, 429);
  }
  const report = mergeReport(existing, incoming, now);
  await env.SNAPS.put(key, '', {
    customMetadata: {
      type: report.type,
      lat: String(report.lat),
      lon: String(report.lon),
      at: String(report.at),
      count: String(report.count),
    },
  });
  // The sender's next list (same Cloudflare location) shows the report.
  ctx.waitUntil(caches.default.delete(listCacheKey(request)));
  return json({ report }, repeat ? 200 : 201);
}

export async function handleReports(request, env, ctx) {
  if (request.method === 'POST') return handleCreate(request, env, ctx);
  if (request.method === 'GET' || request.method === 'HEAD') {
    return handleList(request, env, ctx);
  }
  return json({ error: 'Method not allowed' }, 405);
}
