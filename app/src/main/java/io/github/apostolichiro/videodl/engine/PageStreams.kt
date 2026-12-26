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
     * answers untouched, nothing is asked for twice) and notices players that start. When the app asks for an
     * address ({id, url, credentials, headers, binary}), the page fetches it and answers as [LineMessage] says.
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
  function whole(u) { try { return new URL(u, document.baseURI).href; } catch (e) { return ''; } }
  function look(text, from, asked) {
    if (typeof text !== 'string' || text.length > 4000000) return;
    // A playlist only lists its own pieces: it goes to the app as it is, with where it came from.
    if (/^\uFEFF?\s*#EXTM3U/.test(text)) return tell({playlist: text, from: from || '', asked: whole(asked || from)});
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
    var q;
    try { q = JSON.parse(e.data); } catch (x) { return; }
    if (!q || !q.id || !q.url) return;
    get.call(window, q.url, {credentials: q.credentials, headers: q.headers || {}}).then(function(r) {
      return r.arrayBuffer().then(function(b) { reply(q, {status: r.status, url: r.url}, r.ok ? b : null); });
    }).catch(function(x) { reply(q, {status: 0, error: String(x)}, null); });
  };
  if (get) window.fetch = function(what) {
    var answer = get.apply(this, arguments), asked = what && what.url || String(what);
    answer.then(function(r) {
      try {
        var type = r.headers.get('content-type') || '', size = +r.headers.get('content-length') || 0;
        if ((/json|text|javascript|mpegurl/i.test(type) || /\.m3u8/i.test(asked)) && !/event-stream|ndjson/i.test(type) && size < 5000000) r.clone().text().then(function(t) { look(t, r.url, asked); }, function() {});
      } catch (e) {}
    }, function() {});
    return answer;
  };
  var addresses = new WeakMap(), open = XMLHttpRequest.prototype.open;
  XMLHttpRequest.prototype.open = function(method, address) {
    try { addresses.set(this, String(address)); } catch (e) {}
    return open.apply(this, arguments);
  };
  var send = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.send = function() {
    try {
      this.addEventListener('load', function() {
        try {
          var t = this.responseType;
          if (t === '' || t === 'text') look(this.responseText, this.responseURL, addresses.get(this));
          else if (t === 'json') look(JSON.stringify(this.response), this.responseURL);
        } catch (e) {}
      }, {once: true});
    } catch (e) {}
    return send.apply(this, arguments);
  };
  document.addEventListener('playing', function(e) {
    var m = e.target, s = m && m.currentSrc, list = [];
    if (s && /\.m3u8/i.test(s)) add(list, s, document.baseURI);
    tell({loaded: list, written: [], seconds: m && m.tagName === 'VIDEO' && isFinite(m.duration) ? m.duration : 0});
  }, true);
})()"""
}
