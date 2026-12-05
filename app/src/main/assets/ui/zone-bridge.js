/*! zone-bridge.js — مكتبة ربط الواجهة بالمشغّل الأصلي (ZONE Player).
 *  تُحمَّل من أي صفحة تشتغل داخل التطبيق. خارج التطبيق تبقى آمنة (native=false).
 *  window.Zone.load({...}) / Zone.on('state', fn) ... انظر README. */
(function (w) {
  'use strict';
  var N = w.ZonePlayer || null;
  var L = {};

  function on(t, f) { (L[t] = L[t] || []).push(f); return function () { off(t, f); }; }
  function off(t, f) { L[t] = (L[t] || []).filter(function (x) { return x !== f; }); }
  function fire(t, d) {
    (L[t] || []).concat(L['*'] || []).forEach(function (f) { try { f(d, t); } catch (e) { console.error(e); } });
  }
  w.__zoneEvt = function (e) { if (e && e.t) fire(e.t, e); };

  function call(m) {
    if (!N || typeof N[m] !== 'function') return undefined;
    try { return N[m].apply(N, [].slice.call(arguments, 1)); } catch (e) { console.error(e); }
  }
  function js(s, d) { try { return JSON.parse(s); } catch (e) { return d; } }

  function headersFromText(t) {
    var h = {};
    String(t || '').split('\n').forEach(function (l) {
      var i = l.indexOf(':');
      if (i > 0) h[l.slice(0, i).trim()] = l.slice(i + 1).trim();
    });
    return h;
  }

  var Zone = {
    native: !!N,
    on: on, off: off,
    headersFromText: headersFromText,

    /** cfg: { url, type, headers, referer, origin, userAgent, hostHeaders, drm, subtitles, startMs, options } */
    load: function (cfg) {
      if (!N) { fire('error', { t: 'error', name: 'NO_NATIVE', msg: 'المشغّل الأصلي غير متاح (افتح الصفحة داخل التطبيق)' }); return false; }
      call('load', JSON.stringify(cfg)); return true;
    },
    play: function () { call('play'); },
    pause: function () { call('pause'); },
    toggle: function () { call('toggle'); },
    stop: function () { call('stop'); },
    seekTo: function (ms) { call('seekTo', +ms || 0); },
    seekBy: function (ms) { call('seekBy', +ms || 0); },
    goLive: function () { call('goLive'); },
    setSpeed: function (s) { call('setSpeed', +s || 1); },
    setVolume: function (v) { call('setVolume', +v); },
    setMuted: function (m) { call('setMuted', !!m); },
    setResize: function (m) { call('setResize', m); },          // fit | fill | zoom
    selectTrack: function (kind, id) { call('selectTrack', kind, String(id)); }, // video|audio|text , "auto"|"off"|"g:t"
    setMaxHeight: function (h) { call('setMaxHeight', +h || 0); },

    state: function () { return js(call('getState'), {}); },
    time: function () { return js(call('getTime'), {}); },
    tracks: function () { return js(call('getTracks'), { video: [], audio: [], text: [] }); },
    logs: function () { return js(call('getLogs'), []); },
    clearLogs: function () { call('clearLogs'); },
    info: function () { return js(call('getInfo'), {}); },
    launchUrl: function () { return call('getLaunchUrl') || ''; },

    /** فحص الرابط بنفس الهيدرز؛ النتيجة تصل بحدث 'probe' مع نفس الـid. */
    probe: function (cfg) { cfg = cfg || {}; cfg.id = cfg.id || String(Date.now()); call('probe', JSON.stringify(cfg)); return cfg.id; },

    ready: function () { call('ready'); },
    setUiUrl: function (u) { return !!call('setUiUrl', u || ''); },
    reloadUi: function () { call('reloadUi'); },
    useBundledUi: function () { call('useBundledUi'); },
    setPauseInBackground: function (b) { call('setPauseInBackground', !!b); },
    setTexture: function (b) { call('setTexture', !!b); },
    setDebugWeb: function (b) { call('setDebugWeb', !!b); },
    setOrientation: function (m) { call('setOrientation', m); },  // landscape | portrait | auto
    pip: function () { call('pip'); },
    exit: function () { call('exit'); },
    copy: function (t) { call('copy', String(t)); },
    openExternal: function (u) { call('openExternal', u); },

    /** يحوّل صف match_sources من قاعدة بياناتك إلى إعداد تشغيل. */
    fromSource: function (s, extra) {
      extra = extra || {};
      var t = String(s.stream_type || 'auto').toLowerCase();
      var lh = s.license_headers;
      if (typeof lh === 'string') lh = js(lh, {});
      var c = {
        url: s.url,
        type: (t === 'hls' || t === 'dash' || t === 'ts' || t === 'mp4') ? t : 'auto',
        referer: s.req_referer || '',
        origin: s.req_origin || '',
        userAgent: s.req_user_agent || '',
        headers: extra.headers || {},
        options: extra.options || {}
      };
      var dt = String(s.drm_type || (s.drm_key ? 'clearkey' : 'none')).toLowerCase();
      if (dt !== 'none' && (s.drm_key || s.license_url)) {
        c.drm = { type: dt, key: s.drm_key || '', licenseUrl: s.license_url || '', licenseHeaders: lh || {} };
      }
      if (extra.subtitles) c.subtitles = extra.subtitles;
      if (extra.startMs) c.startMs = extra.startMs;
      return c;
    }
  };

  w.Zone = Zone;
})(window);
