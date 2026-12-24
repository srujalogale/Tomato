const $ = id => document.getElementById(id);
const saveVal = (k, v) => { try { localStorage.setItem("tomato_" + k, v); } catch (_) {} };
const loadVal = (k, fb = "") => { try { return localStorage.getItem("tomato_" + k) || fb; } catch (_) { return fb; } };
function showMsg(id, text, isErr) { const el = $(id); el.textContent = text; el.className = "msg show " + (isErr ? "err" : "ok"); }
function setBadge(id, s) { const el = $(id); const v = s || "—"; el.textContent = v; el.className = "badge " + v; }
function jwtSub(t) { try { return JSON.parse(atob(t.split(".")[1].replace(/-/g, "+").replace(/_/g, "/"))).sub || ""; } catch (_) { return ""; } }
async function api(method, path, body, token, extra) {
  const headers = Object.assign({}, extra || {});
  if (token) headers.Authorization = "Bearer " + token.trim();
  const init = { method, headers };
  if (body !== undefined) { headers["Content-Type"] = "application/json"; init.body = JSON.stringify(body); }
  const resp = await fetch(path, init);
  let data = null; try { data = await resp.json(); } catch (_) {}
  if (!resp.ok) throw new Error((data && data.error) ? `${data.error.code}: ${data.error.message}` : `HTTP ${resp.status}`);
  return data;
}
function formatEta(s) { return (s === null || s === undefined) ? "Unavailable" : (s < 60 ? `${s} sec` : `${Math.round(s / 60)} min (${s}s)`); }
function formatLoc(l) { return (!l || l.lat == null || l.lng == null) ? "Not assigned" : `${Number(l.lat).toFixed(5)}, ${Number(l.lng).toFixed(5)}`; }
