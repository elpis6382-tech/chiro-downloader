package io.github.apostolichiro.videodl.engine

/**
 * The scripts that find .m3u8 addresses inside a web page. Both report {page, loaded, written}: what a player
 * loaded, and what is only written somewhere. [HOOK] also reports {page, from, data} for data (JSON) with such
 * addresses in it, which [PageData] reads, and {seconds}, how long the video is that just started.
 */
object PageStreams {
    /** The name [HOOK] sends its messages to. */
    const val LISTENER = "vdStreams"

    /**
     * find(text, base, list): the addresses in a text. Walks outwards from each ".m3u8" instead of using one big
     * pattern, which would take very long on pages with large pictures inside their HTML.
     */
    private const val FIND = """
  function add(list, u, base) {
    try { u = new URL(u, base).href; } catch (e) { return; }
    if (/^https?:.*\.m3u8/i.test(u) && list.indexOf(u) < 0 && list.length < 12) list.push(u);
  }
  // [t] is the text around a ".m3u8" and [end] where that starts in it. The address can be inside another one
  // (player.shtml?file=https%3A%2F%2F...) or behind a label ([1080p]https://...).
  function addText(list, t, end, base) {
    var head = t.slice(0, end), i = head.search(/https?%3A%2F%2F(?!.*https?%3A)/i);
    if (i >= 0) {
      try { t = decodeURIComponent(t.slice(i).split('&')[0]); } catch (e) { return; }
    } else if ((i = head.search(/https?:\/\/(?!.*https?:\/\/)/i)) > 0) {
      t = t.slice(i);
    } else if (head.indexOf('?') >= 0 || /^[\w-]+=/.test(head)) {
      t = t.slice(head.lastIndexOf('=') + 1);
    }
    add(list, t, base);
  }
  function find(h, base, list) {
    if (!/\.m3u8/i.test(h)) return;
    h = h.replace(/\\u002f/gi, '/').replace(/\\\//g, '/').replace(/\\u0026/gi, '&').replace(/&amp;/g, '&').replace(/&quot;/g, '"');
    var stop = /[\s"'<>()`\\]/, at = /\.m3u8/gi, m;
    while ((m = at.exec(h)) && list.length < 12) {
      var a = m.index, b = m.index + 5;
      while (a > 0 && m.index - a < 2000 && !stop.test(h[a - 1])) a--;
      if (/^(\?|%3F)/i.test(h.substr(b, 3))) while (b < h.length && b - m.index < 2000 && !stop.test(h[b])) b++;
      addText(list, h.slice(a, b), m.index - a, base);
    }
  }
"""

    /**
     * [HOOK] for a page opened out of sight only to get its video: more is kept, and the player is only offered the
     * best quality.
     */
    val HOOK_ALONE by lazy { HOOK.replace("alone = false, KEEP = 40000000", "alone = true, KEEP = 150000000") }

    /** Looks through the page as it is now, and its frames where the browser allows it. */
    const val SCAN = "(function(){" + FIND + """
  var loaded = [], written = [];
  function scan(d, w, depth) {
    var base = d.baseURI;
    try { w.performance.getEntriesByType('resource').forEach(function(e) { if (/\.m3u8/i.test(e.name)) add(loaded, e.name, base); }); } catch (e) {}
    d.querySelectorAll('video,source').forEach(function(m) { var s = m.currentSrc || m.src; if (s && /\.m3u8/i.test(s)) add(loaded, s, base); });
    find(d.documentElement ? d.documentElement.outerHTML : '', base, written);
    if (depth < 2) d.querySelectorAll('iframe').forEach(function(f) { try { if (f.contentDocument) scan(f.contentDocument, f.contentWindow, depth + 1); } catch (e) {} });
  }
  scan(document, window, 0);
  return {page: location.href, loaded: loaded, written: written};
})()"""

    /**
     * Runs in every page before its own scripts: reads along with the data the page fetches (the page gets its
     * answers untouched, nothing is asked for twice) and notices players that start. The pieces a page's own
     * player received are kept for a while (the newest 40 MB of them).
     *
     * The app can ask ({id, binary, ...}, answered as [LineMessage] says) for
     *  - {url, credentials, headers, policy}: a piece the player received already, or else the page fetches it;
     *  - {play}: start the page's videos without sound, and say whether the browser plays them all by itself;
     *  - {url, player}: only what the player itself receives. Its video is moved to where that piece belongs.
     * Stays out of login and "are you human" frames.
     */
    const val HOOK = "(function(){" + FIND + """
  var out = window.vdStreams;
  if (!out || /(^|\.)(google\.com|gstatic\.com|recaptcha\.net|hcaptcha\.com|challenges\.cloudflare\.com)$/i.test(location.hostname)) return;
  var me = Math.random().toString(36).slice(2) + Date.now().toString(36);
  function tell(what) {
    what.page = location.href;
    what.me = me;
    try { out.postMessage(JSON.stringify(what)); } catch (e) {}
  }
  function whole(u, base) { try { return new URL(u, base || document.baseURI).href; } catch (e) { return ''; } }
  // What the player received: the playlists by the address asked for, where each piece they list belongs (start and
  // length in seconds), and the pieces themselves, oldest first.
  var alone = false, KEEP = 40000000;
  var lists = new Map(), listed = new Map(), kept = new Map(), size = 0, wants = [], timer = 0, arrived = 0;
  function noteList(text, from, asked) {
    var base = from || asked, at = 0, long = 0, master = /#EXT-X-STREAM-INF/i.test(text);
    lists.set(asked, {text: text, url: base});
    if (listed.size > 30000) listed.clear();
    if (!master && !/#EXT-X-BYTERANGE/i.test(text)) text.split('\n').forEach(function(l) {
      var m;
      l = l.trim();
      if (m = /^#EXTINF:\s*([\d.]+)/i.exec(l)) long = +m[1];
      else if (/^#EXT-X-(KEY|MAP):/i.test(l)) { if (m = /URI="([^"]+)"/i.exec(l)) listed.set(whole(m[1], base), [0, 0]); }
      else if (l && l[0] !== '#') { listed.set(whole(l, base), [at, long]); at += long; long = 0; }
    });
    serve();
  }
  function longOf(u) { var t = listed.get(u); return t ? t[1] : 0; }
  function drop(u) {
    var b = kept.get(u);
    if (b) { size -= b.byteLength; kept.delete(u); }
  }
  // The player hands its own copy on (often to a worker, which leaves it empty), so this has to be another one.
  function keep(u, bytes) {
    if (!bytes || !bytes.byteLength || !listed.has(u)) return;
    drop(u);
    try { kept.set(u, bytes.slice(0)); } catch (e) { return; }
    size += bytes.byteLength;
    arrived = Date.now();
    serve();
    // Keys and the first part of fMP4 (no length of their own) are small, and needed until the end.
    for (var k of Array.from(kept.keys())) if (size > KEEP && k !== u && longOf(k)) drop(k);
  }
  function isList(b) {
    return b.byteLength > 7 && b.byteLength < 4000000 && /^(\xEF\xBB\xBF)?#EXTM3U/.test(String.fromCharCode.apply(null, new Uint8Array(b, 0, 10)));
  }
  function bytes(b, from, asked) {
    if (isList(b)) look(new TextDecoder().decode(b), from, asked);
    else keep(whole(asked), b);
  }
  // A list the player asked for, by its address or (every visit can have another token) by its name.
  function listFor(u) {
    if (lists.has(u)) return lists.get(u);
    var name = u.split('?')[0], found = null;
    lists.forEach(function(l, k) { if (k.split('?')[0] === name) found = l; });
    return found;
  }
  function serve() {
    wants = wants.filter(function(q) {
      var u = whole(q.url), l = /\.m3u8|\/hls\//i.test(u) && !listed.has(u) ? listFor(u) : null, b = l ? new TextEncoder().encode(l.text).buffer : kept.get(u);
      if (!b) return true;
      reply(q, {status: 200, url: l ? l.url : u, kept: 1}, b);
      if (!l && alone && longOf(u)) drop(u);
      return false;
    });
    if (!wants.length) { clearInterval(timer); timer = 0; }
  }
  function videos() { return Array.from(document.querySelectorAll('video')); }
  function byItself(v) { return /^https?:/i.test(v.currentSrc || v.src || ''); }
  function start(v) {
    try { v.muted = true; var p = v.play(); if (p) p.catch(function() {}); } catch (e) {}
  }
  // Moves the player's video to the first piece that is still missing, unless it is about to get there.
  function drive() {
    serve();
    var next = null, v = videos().sort(function(a, b) { return (b.duration || 0) - (a.duration || 0); })[0];
    wants.forEach(function(q) { var t = listed.get(whole(q.url)); if (t && t[1] && (!next || t[0] < next[0])) next = t; });
    if (!v || !next) return;
    if (v.paused) start(v);
    if (next[0] < v.currentTime - 1 || next[0] > v.currentTime + 20 || Date.now() - arrived > 3000) {
      arrived = Date.now();
      try { v.currentTime = next[0] + Math.min(next[1] / 3, 1) + (Math.abs(v.currentTime - next[0]) < 1.5 ? next[1] / 3 : 0); } catch (e) {}
    }
  }
  function look(text, from, asked) {
    if (typeof text !== 'string' || text.length > 4000000) return;
    // A playlist only lists its own pieces: it goes to the app as it is, with where it came from.
    if (/^\uFEFF?\s*#EXTM3U/.test(text)) {
      asked = whole(asked || from);
      noteList(text, from, asked);
      return tell({playlist: text, from: from || '', asked: asked});
    }
    if (!/\.m3u8/i.test(text)) return;
    if (/^\uFEFF?\s*[\[{]/.test(text)) return tell({from: from || '', data: text});
    var list = [];
    find(text, document.baseURI, list);
    if (list.length) tell({loaded: [], written: list});
  }
  tell({hello: 1});
  var get = window.fetch;
  // The app asks this page to fetch something for it, like the page's own player does.
  function reply(q, what, body) {
    what.id = q.id;
    var size = body ? body.byteLength : 0;
    try {
      if (q.binary) {
        var head = new TextEncoder().encode(JSON.stringify(what)), all = new Uint8Array(4 + head.length + size);
        new DataView(all.buffer).setUint32(0, head.length);
        all.set(head, 4);
        if (size) all.set(new Uint8Array(body), 4 + head.length);
        out.postMessage(all.buffer);
      } else {
        var f = new FileReader();
        f.onload = function() { what.data = size ? String(f.result).split(',')[1] : ''; out.postMessage(JSON.stringify({answer: what})); };
        f.readAsDataURL(new Blob([body || '']));
      }
    } catch (e) {
      if (body) reply(q, {status: 0, error: String(e)}, null);
    }
  }
  if (get) out.onmessage = function(e) {
    var q, b, o;
    try { q = JSON.parse(e.data); } catch (x) { return; }
    if (!q || !q.id) return;
    if (q.play) {
      videos().forEach(start);
      return reply(q, {status: 200, itself: videos().some(byItself) ? 1 : 0}, null);
    }
    if (!q.url) return;
    if (q.player) {
      wants.push(q);
      if (!timer) timer = setInterval(drive, 400);
      return serve();
    }
    if (b = kept.get(whole(q.url))) return reply(q, {status: 200, url: whole(q.url), kept: 1}, b);
    o = {credentials: q.credentials, headers: q.headers || {}};
    if (q.policy) o.referrerPolicy = q.policy;
    get.call(window, q.url, o).then(function(r) {
      return r.arrayBuffer().then(function(b) { reply(q, {status: r.status, url: r.url}, r.ok ? b : null); });
    }).catch(function(x) { reply(q, {status: 0, error: String(x)}, null); });
  };
  // Of a list of qualities only the best one (chosen like the app does): that is then what the player gets.
  function onlyBest(text) {
    var best = null, top = [-1, -1], lines = text.split('\n');
    lines.forEach(function(l, i) {
      if (!/^\s*#EXT-X-STREAM-INF/i.test(l)) return;
      var h = /RESOLUTION=\d+x(\d+)/.exec(l), w = /(?:[:,]|^)\s*BANDWIDTH=(\d+)/.exec(l), q = [h ? +h[1] : 0, w ? +w[1] : 0];
      if (q[0] > top[0] || (q[0] === top[0] && q[1] > top[1])) { top = q; best = i; }
    });
    return best === null ? text : lines.filter(function(l, i) {
      return i === best || i === best + 1 || !(/^\s*#EXT-X-(STREAM|I-FRAME-STREAM)-INF/i.test(l) || (l.trim() && l.trim()[0] !== '#'));
    }).join('\n');
  }
  if (get) window.fetch = function(what) {
    var answer = get.apply(this, arguments), asked = what && what.url || String(what);
    answer.then(function(r) {
      try {
        var type = r.headers.get('content-type') || '', long = +r.headers.get('content-length') || 0;
        if (/event-stream|ndjson/i.test(type)) return;
        if (r.status === 200 && listed.has(whole(asked))) r.clone().arrayBuffer().then(function(b) { bytes(b, r.url, asked); }, function() {});
        else if (long > 5000000) return;
        else if (/json|text|javascript|mpegurl/i.test(type) || /\.m3u8/i.test(asked)) r.clone().text().then(function(t) { look(t, r.url, asked); }, function() {});
        else if (/\/hls\//i.test(asked)) r.clone().arrayBuffer().then(function(b) { bytes(b, r.url, asked); }, function() {});
      } catch (e) {}
    }, function() {});
    if (!alone || !/\.m3u8|\/hls\//i.test(asked)) return answer;
    return answer.then(function(r) {
      return r.clone().text().then(function(t) {
        if (!/#EXT-X-STREAM-INF/i.test(t)) return r;
        var one = new Response(onlyBest(t), {status: r.status, headers: r.headers});
        Object.defineProperty(one, 'url', {value: r.url});
        return one;
      });
    });
  };
  var addresses = new WeakMap(), open = XMLHttpRequest.prototype.open;
  XMLHttpRequest.prototype.open = function(method, address) {
    try {
      addresses.set(this, String(address));
      // First in line: the player's own listener may hand the bytes on, after which they are gone from here.
      this.addEventListener('readystatechange', function() {
        try {
          if (this.readyState !== 4 || this.status !== 200) return;
          var b = this.response, a = addresses.get(this), from = this.responseURL;
          if (this.responseType === 'arraybuffer' && b) bytes(b, from, a);
          else if (this.responseType === 'blob' && b && listed.has(whole(a))) b.arrayBuffer().then(function(b) { bytes(b, from, a); });
        } catch (e) {}
      });
      if (alone) ['response', 'responseText'].forEach(function(n) {
        var real = Object.getOwnPropertyDescriptor(XMLHttpRequest.prototype, n).get;
        Object.defineProperty(this, n, {configurable: true, get: function() {
          var t = real.call(this);
          return typeof t === 'string' && this.readyState === 4 && /^\uFEFF?\s*#EXTM3U/.test(t) && /#EXT-X-STREAM-INF/i.test(t) ? onlyBest(t) : t;
        }});
      }, this);
    } catch (e) {}
    return open.apply(this, arguments);
  };
  var send = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.send = function() {
    try {
      this.addEventListener('load', function() {
        try {
          var t = this.responseType, real = Object.getOwnPropertyDescriptor(XMLHttpRequest.prototype, 'responseText').get;
          if (t === '' || t === 'text') look(real.call(this), this.responseURL, addresses.get(this));
          else if (t === 'json') look(JSON.stringify(this.response), this.responseURL);
        } catch (e) {}
      }, {once: true});
    } catch (e) {}
    return send.apply(this, arguments);
  };
  document.addEventListener('playing', function(e) {
    var m = e.target, s = m && m.currentSrc, list = [];
    if (s && /\.m3u8/i.test(s)) add(list, s, document.baseURI);
    tell({loaded: list, itself: list.length, written: [], seconds: m && m.tagName === 'VIDEO' && isFinite(m.duration) ? m.duration : 0});
  }, true);
})()"""
}
