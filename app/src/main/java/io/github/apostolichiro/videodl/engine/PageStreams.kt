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

    /** meta(name) and names(): what a page says about itself. */
    const val NAMES = """
  function meta(n, d) {
    var e = (d || document).querySelector('meta[property="' + n + '"],meta[name="' + n + '"]');
    return e && e.content || '';
  }
  // What the page calls itself, and the first heading that can be seen (in [root]).
  function names(root) {
    var head = '';
    ['h1', '[itemprop="name"]', 'h2', '[class*="title" i]', '[class*="subject" i]'].some(function(s) {
      return Array.from((root || document).querySelectorAll(s)).slice(0, 40).some(function(e) {
        var t = (e.innerText || '').trim().split('\n')[0], b = e.getBoundingClientRect();
        if (t.length < 2 || t.length > 200 || b.width < 1 || b.height < 1 || e.closest('header,nav,footer,aside')) return false;
        head = t;
        return true;
      });
    });
    return {og: meta('og:title') || meta('twitter:title'), head: head, doc: document.title, site: meta('og:site_name')};
  }
"""

    /**
     * [HOOK] for a page opened out of sight only to get its video: more of what it plays is held, and the player is
     * only offered the best quality.
     */
    val HOOK_ALONE by lazy { HOOK.replace("alone = false, HOLD = 100000000", "alone = true, HOLD = 400000000") }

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
     * answers untouched, nothing is asked for twice) and notices players that start. What a page's own player
     * received is kept for a while: the pieces of its playlists (the newest 40 MB), and what its script handed the
     * browser to play (up to 100 MB; what is on screen is dropped last). The latter is the video itself, wherever and however the script got it.
     *
     * The app can ask ({id, binary, ...}, answered as [LineMessage] says) for
     *  - {url, credentials, headers, policy}: a piece the player received already, or else the page fetches it;
     *  - {state, src}: what this frame plays, and how ([src]: not the video on screen but that one, also after the
     *    page went on to another, as long as its data is still here);
     *  - {which}: which of these videos of a feed is on screen;
     *  - {play, tap}: start the video without sound ([tap]: by pressing on it, where a player waits for that);
     *  - {record, rec, done, seek}: what the script handed over since the first [done] parts of each track, after
     *    moving the video to [seek];
     *    In a tab someone may be watching: [push] (1, 2, ...) makes its player get what is still missing without moving
     *    the video ([pullOn]); from 9 on the video itself is moved for a moment;
     *  - {ahead: source, ms}: starts with that already, for someone who is about to download it (without [ms]: stops);
     *  - {html}: what the page's address answers as the page's name when it is loaded anew;
     *  - {blob, at}: a piece of the file that a video has as its source inside the page.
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
  var alone = false, HOLD = 100000000, KEEP = 40000000;
  // What the player received: the playlists by the address asked for (how long they are, or the lists in them), the
  // addresses of the pieces they list (true for the small ones that are needed until the end), and the pieces.
  var lists = new Map(), listed = new Map(), kept = new Map(), size = 0;
  function nameOf(u) { return u.split(/[?#]/)[0].split('/').slice(-2).join('/').replace(/\.\w+$/, ''); }
  function noteList(text, from, asked) {
    var base = /^http/i.test(from) ? from : /^http/i.test(asked) ? asked : document.baseURI;
    var l = {asked: asked, secs: 0, kids: [], sounds: [], top: 0, tall: [], pieces: 0, start: '', of: null}, master = /#EXT-X-STREAM-INF/i.test(text), ranges = /#EXT-X-BYTERANGE/i.test(text);
    lists.delete(asked);
    lists.set(asked, l);
    if (lists.size > 60) lists.delete(lists.keys().next().value);
    if (listed.size > 30000) listed.clear();
    text.split('\n').forEach(function(t) {
      var m;
      t = t.trim();
      if (m = /^#EXTINF:\s*([\d.]+)/i.exec(t)) l.secs += +m[1];
      else if (m = /^#EXT-X-STREAM-INF.*RESOLUTION=\d+x(\d+)/i.exec(t)) { l.top = Math.max(l.top, +m[1]); l.tall.push(+m[1]); }
      else if (/^#EXT-X-MEDIA:/i.test(t)) { if (m = /URI="([^"]+)"/i.exec(t)) l.sounds.push(whole(m[1], base)); }
      else if (/^#EXT-X-(KEY|MAP):/i.test(t)) { if (m = /URI="([^"]+)"/i.exec(t)) listed.set(whole(m[1], base), true); }
      else if (t && t[0] !== '#') { t = whole(t, base); if (master) l.kids.push(t); else { if (!l.pieces++) l.start = nameOf(t); if (!ranges) listed.set(t, false); } }
    });
    // Some sites read the list themselves, change it, and give it to the player as a file made in the page.
    if (/^blob:/i.test(asked) && l.pieces) {
      var same = Array.from(lists.values()).filter(function(m) { return m !== l && /^http/i.test(m.asked) && m.pieces === l.pieces && Math.abs(m.secs - l.secs) < 0.01; });
      var sure = same.filter(function(m) { return m.start === l.start; });
      if (sure.length > 1) sure = sure.filter(function(m) { return !m.taken; });
      l.of = sure.length === 1 ? sure[0] : same.length === 1 ? same[0] : null;
      if (l.of) l.of.taken = true;
    }
  }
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
    for (var k of Array.from(kept.keys())) if (size > KEEP && k !== u && !listed.get(k)) drop(k);
  }
  function isList(b) {
    return b.byteLength > 7 && b.byteLength < 4000000 && /^(\xEF\xBB\xBF)?#EXTM3U/.test(String.fromCharCode.apply(null, new Uint8Array(b, 0, 10)));
  }
  function bytes(b, from, asked) {
    if (isList(b)) look(new TextDecoder().decode(b), from, asked);
    else keep(whole(asked), b);
  }
  function videos() { return Array.from(document.querySelectorAll('video')); }

  // What scripts hand the browser to play: one record for every MediaSource, with its tracks and their parts in the
  // order they came. Players that work with playlists, encrypted lists, disguised pieces or other viewers' data all
  // end here. A copy-protected video (DRM) is still locked at this point and is left alone.
  var records = [], blobs = new Map(), held = 0, count = 0, locked = new WeakSet(), MS = window.MediaSource;
  // Parts of [r] the app has already.
  function free(r) {
    r.tracks.forEach(function(t, i) { while (t.parts.length && t.from < (r.took && r.took[i] || 0)) { held -= t.parts.shift().b.byteLength; t.from++; } });
  }
  // Too much is held: first what was watched before, then what was loaded ahead (the last of it first), and the video on
  // screen only when there's nothing else.
  function tidy() {
    if (held <= HOLD) return;
    records.forEach(free);
    if (held <= HOLD) return;
    var m = mainVideo(), on = m && recordFor(m), old = [], ahead = [];
    records.forEach(function(r) { if (r !== on && !r.lost) (r.shown ? old : ahead).push(r); });
    old.concat(ahead.reverse(), on && !on.lost ? [on] : []).some(function(r) { if (held <= HOLD) return true; letGo(r, 'big'); });
  }
  function letGo(r, why) {
    r.tracks.forEach(function(t) { t.parts.forEach(function(p) { held -= p.b.byteLength; }); t.from += t.parts.length; t.parts = []; });
    r.lost = why;
  }
  if (MS && window.SourceBuffer) try { (function() {
    var url = URL.createObjectURL, add = MS.prototype.addSourceBuffer, of = new WeakMap(), tracks = new WeakMap();
    var append = SourceBuffer.prototype.appendBuffer, abort = SourceBuffer.prototype.abort, remove = SourceBuffer.prototype.remove;
    function recordOf(ms) {
      var r = of.get(ms);
      if (!r) {
        of.set(ms, r = {id: ++count, ms: new WeakRef(ms), url: '', tracks: [], bytes: 0, lost: '', long: 0, last: null});
        records.push(r);
        if (records.length > 8) letGo(records.shift(), 'old');
      }
      return r;
    }
    URL.createObjectURL = function(o) {
      var u = url.apply(URL, arguments);
      try {
        if (o instanceof MS) recordOf(o).url = u;
        else if (o instanceof Blob && (/^(video|audio)\//i.test(o.type) || (o.size > 300000 && !/script|image|font|wasm|pdf|zip/i.test(o.type)))) {
          blobs.set(u, o);
          if (blobs.size > 3) blobs.delete(blobs.keys().next().value);
        }
      } catch (e) {}
      return u;
    };
    MS.prototype.addSourceBuffer = function(mime) {
      var b = add.apply(this, arguments);
      try {
        var ms = this, r = recordOf(this), t = {mime: String(mime), parts: [], from: 0, r: r, have: 0};
        r.tracks.push(t);
        b.addEventListener('updateend', function() {
          try {
            for (var i = 0, n = 0; i < b.buffered.length; i++) n += b.buffered.end(i) - b.buffered.start(i);
            t.have = Math.max(t.have, n);
            if (isFinite(ms.duration) && ms.duration > 0) r.long = ms.duration;
          } catch (e) {}
        });
        tracks.set(b, t);
      } catch (e) {}
      return b;
    };
    SourceBuffer.prototype.appendBuffer = function(d) {
      var t = tracks.get(this), p = null;
      try {
        if (t && !t.r.lost) p = {b: ArrayBuffer.isView(d) ? d.buffer.slice(d.byteOffset, d.byteOffset + d.byteLength) : d.slice(0), at: this.timestampOffset};
      } catch (e) {}
      // When the browser's memory is full this throws, and the player gives the same part again later.
      append.apply(this, arguments);
      if (!p) return;
      t.parts.push(p);
      t.r.bytes += p.b.byteLength;
      held += p.b.byteLength;
      tidy();
    };
    // Players throw away what lies behind them. With a [lead] that would be what is being watched.
    SourceBuffer.prototype.remove = function(from, to) {
      var t = tracks.get(this), b = this, at, l = lead || (guard && Date.now() < guard.until ? guard : null);
      if (l && t && !b.updating && recordFor(l.v) === t.r && from < (at = l.was ? l.was.at : clock.get.call(l.v)) + 5 && to > at - 12) {
        // (Pictures go with the whole group they are in, which can be some seconds long.)
        if (at - 12 > from + 0.1) return remove.call(b, from, at - 12);
        setTimeout(function() { ['updatestart', 'update', 'updateend'].forEach(function(n) { b.dispatchEvent(new Event(n)); }); }, 0);
        return;
      }
      return remove.apply(b, arguments);
    };
    SourceBuffer.prototype.abort = function() {
      abort.apply(this, arguments);
      var t = tracks.get(this);
      if (t && !t.r.lost) t.parts.push({b: new ArrayBuffer(0), at: 0, cut: 1});
    };
  })(); } catch (e) {}
  document.addEventListener('encrypted', function(e) { locked.add(e.target); }, true);
  function recordFor(v) {
    var s = v.currentSrc || v.src || '';
    return records.filter(function(r) { return (r.url && r.url === s) || (v.srcObject && r.ms.deref() === v.srcObject); }).pop();
  }
  // Players get half a minute or so ahead of the video and then wait. For its script the video [lead.v] is [lead.by]
  // seconds further than it is, so it goes on to the end; what is seen and heard doesn't change.
  var clock = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, 'currentTime'), lead = null, guard = null;
  function leadOff() {
    var l = lead;
    lead = null;
    if (!l) return;
    clearTimeout(l.timer);
    // What the player wanted to throw away until now it may still do in a moment.
    guard = {v: l.v, until: Date.now() + 5000};
    try { delete l.v.currentTime; } catch (e) {}
    if (l.was) try { clock.set.call(l.v, l.was.at); l.v.muted = l.was.muted; } catch (e) {}
  }
  function leadOn(v, step) {
    var at = clock.get.call(v), end = at, long = isFinite(v.duration) ? v.duration : 0, l = lead, by;
    if (l && l.v !== v) { leadOff(); l = null; }
    for (var i = 0; i < v.buffered.length; i++) if (v.buffered.start(i) <= end + 0.5 && v.buffered.end(i) > end) end = v.buffered.end(i);
    if (!long || end >= long - 0.1) return leadOff();
    if (!l) {
      l = lead = {v: v, by: 0};
      Object.defineProperty(v, 'currentTime', {configurable: true, enumerable: true, get: function() { return clock.get.call(v) + l.by; }, set: function(t) {
        // The player's own small steps out of a gap are about a place the video isn't at.
        if (l.by && Math.abs(t - clock.get.call(v) - l.by) < 2) return;
        clock.set.call(v, t);
      }});
    }
    clearTimeout(l.timer);
    l.timer = setTimeout(leadOff, 3000);
    if (step >= 9) {
      if (!l.was) { l.was = {at: at, muted: v.muted}; v.muted = true; }
      l.by = 0;
      return clock.set.call(v, Math.max(0, Math.min(end - 0.1, long - 0.3)));
    }
    // How much the player is to see ahead of it: as much as makes it go on, since with little left it takes a lower quality.
    by = step === 1 ? Math.min(long - end + 3, end - at - 15) : step === 2 ? end - at - 6 : 1e9;
    l.by = Math.max(0, Math.min(Math.max(by, l.by), Math.min(end - 0.7, long - 1.5) - at));
  }
  // Lets the player of [v] get all of the video for the next [ms], a step further whenever it only waits.
  // [loading]: pieces on their way; [bad]: pieces that were refused or didn't come.
  var pull = null, loading = 0, bad = 0, drive = null;
  // The app moves the video someone is watching, which is the last thing it tries. It is silent for that time and is put
  // back afterwards, also when the app doesn't come back.
  function driveOn(v) {
    if (drive && drive.v !== v) driveOff();
    if (!drive) {
      drive = {v: v, at: clock.get.call(v), paused: v.paused, muted: v.muted, timer: setInterval(function() { if (Date.now() > drive.until) driveOff(); }, 1000)};
      v.muted = true;
    }
    drive.until = Date.now() + 40000;
  }
  function driveOff() {
    var d = drive;
    if (!d) return;
    drive = null;
    clearInterval(d.timer);
    try { d.v.currentTime = d.at; d.v.muted = d.muted; if (d.paused) d.v.pause(); } catch (e) {}
  }
  function pullOff() { if (pull) { clearInterval(pull.timer); pull = null; leadOff(); } }
  function pullOn(v, ms) {
    var p = pull, until = Date.now() + ms;
    if (p && p.v === v) { p.until = Math.max(p.until, until); return p; }
    pullOff();
    p = pull = {v: v, until: until, step: 1, end: 0, since: Date.now()};
    function go() {
      try {
        var end = v.buffered.length ? v.buffered.end(v.buffered.length - 1) : 0, now = Date.now();
        if (now > p.until || !v.isConnected || (v.duration && end >= v.duration - 0.1)) return pull === p && pullOff();
        if (end !== p.end || loading > 0) { p.end = end; p.since = now; }
        if (now - p.since > 400 && p.step < 3) { p.step++; p.since = now; }
        leadOn(v, p.step);
      } catch (e) {}
    }
    p.timer = setInterval(go, 200);
    go();
    return p;
  }
  // How much of its video a record has (0 to 1).
  function share(r) {
    return r.long && r.tracks.length ? Math.min.apply(null, r.tracks.map(function(t) { return t.have / r.long; })) : 0;
  }
  // What tells the videos a page shows one after the other apart, also when they share one <video>.
  function srcOf(v) {
    var r = v.srcObject && recordFor(v);
    return r ? 'rec:' + r.id : v.currentSrc || v.src || '';
  }
  // How a video gets its data: from a script ('script'), from the browser itself ('itself'), from a file the page
  // made ('blob'), or in a way that can't be seen from here ('worker', 'live', 'unseen').
  function kindOf(v) {
    var s = v.currentSrc || v.src || '';
    if (v.srcObject) return window.MediaStream && v.srcObject instanceof MediaStream ? 'live' : recordFor(v) ? 'script' : 'worker';
    if (/^blob:/i.test(s)) return recordFor(v) ? 'script' : blobs.has(s) ? 'blob' : 'unseen';
    return /^https?:/i.test(s) ? 'itself' : '';
  }
  function area(v) {
    var b = v.getBoundingClientRect(), w = Math.min(b.right, innerWidth) - Math.max(b.left, 0), h = Math.min(b.bottom, innerHeight) - Math.max(b.top, 0);
    return w > 0 && h > 0 ? w * h : 0;
  }
  // The video this frame is about: the one that fills most of the screen, playing before paused.
  function mainVideo() {
    var best = null, top = -1;
    videos().forEach(function(v) {
      var n = (kindOf(v) ? 1 : 0) * (1 + area(v) * (v.paused ? 1 : 3) + (isFinite(v.duration) ? Math.min(v.duration || 0, 36000) / 1000 : 0));
      if (n > top) { top = n; best = v; }
    });
    return best;
  }
  // The list of all qualities a list is in. (Also when it was the list of its sound that matched.)
  function parentOf(l) {
    var exact = null, alike = [], bare = l.asked.split('?')[0];
    lists.forEach(function(m) {
      var k = m.kids.concat(m.sounds);
      if (k.indexOf(l.asked) >= 0) exact = m;
      else if (k.some(function(u) { return u.split('?')[0] === bare; })) alike.push(m);
    });
    // Several alike: sites that give all their videos the same address with another token.
    return {l: exact || alike.pop() || l, sure: !!exact || alike.length < 1};
  }
  // The list that belongs to a video ({l}): the one that is as long, the closest and then the newest first. Not {sure}
  // when another video's could be meant: pages load the next ones ahead, and short ones are often about as long.
  function listsOf(v) {
    var d = v && isFinite(v.duration) ? v.duration : 0, near = [], groups = [], kid;
    if (d) lists.forEach(function(l) {
      var off = Math.abs(l.secs - d);
      if (l.secs && off <= Math.max(1.5, d * 0.02)) near.unshift({l: l, off: off < 0.05 ? 0 : off});
    });
    near.sort(function(a, b) { return a.off - b.off; });
    near.forEach(function(n) {
      var own = n.l.of || n.l, p = parentOf(own);
      if (!groups.some(function(g) { return g.l === p.l; })) groups.push({l: p.l, kid: own, off: n.off, sure: p.sure});
    });
    if (!groups.length) return {l: null, sure: false, all: []};
    kid = groups[0];
    return {l: kid.l, kid: kid.kid, sure: kid.sure && (groups.length < 2 || groups[1].off - kid.off > 0.25), all: groups.map(function(g) { return g.l.asked; })};
  }
""" + NAMES + """
  function state(src) {
    var v = src ? videos().filter(function(v) { return srcOf(v) === src; })[0] : mainVideo();
    if (src && !v) {
      // The page went on to another video; what this one's player handed over can still be here.
      var left = records.filter(function(r) { return r.url === src || 'rec:' + r.id === src; })[0];
      if (!left || !left.last) return {status: 200, page: location.href, videos: 0, lists: lists.size, kind: '', names: window === top ? names() : null};
      return Object.assign({}, left.last, {page: location.href, playing: 0, area: 0, bytes: left.bytes, lost: left.lost, have: share(left)});
    }
    var k = v ? kindOf(v) : '', r = v && recordFor(v), g = listsOf(v), l = g.l, s = v ? v.currentSrc || v.src || '' : '';
    var all = {
      status: 200, cur: v ? srcOf(v) : '', have: r ? share(r) : 0, page: location.href, videos: videos().length, lists: lists.size, kind: k, address: /^http/i.test(s) ? s : '', src: /^blob:/i.test(s) ? 'blob:' : s.split('?')[0], m3u8: /\.m3u8/i.test(s) ? 1 : 0,
      time: v ? v.currentTime : 0, length: v && isFinite(v.duration) ? v.duration || 0 : 0, endless: v && v.duration === Infinity ? 1 : 0, height: v ? v.videoHeight : 0,
      area: v ? area(v) : 0, playing: v && !v.paused ? 1 : 0, locked: v && (locked.has(v) || v.mediaKeys) ? 1 : 0, failed: v && v.error ? v.error.message || String(v.error.code) : '',
      asked: l ? l.asked : '', doubt: l && !g.sure ? 1 : 0, top: l ? l.top : 0, tall: l ? l.tall : [], choices: l ? l.kids.length : 0, names: window === top ? names() : null,
      masters: Array.from(lists.values()).filter(function(l) { return l.kids.length > 1; }).map(function(l) { return l.asked; }).slice(-5), rec: r ? r.id : 0, bytes: r ? r.bytes : 0, lost: r ? r.lost : '', sw: navigator.serviceWorker && navigator.serviceWorker.controller ? 1 : 0
    };
    if (r) { r.last = all; r.shown = 1; }
    return all;
  }
  // Numbers for elements, to tell whether one is the same as before.
  var numbers = new WeakMap(), nth = 0, slides = new Map();
  function number(e) {
    if (!numbers.has(e)) {
      numbers.set(e, ++nth);
      slides.set(nth, new WeakRef(e));
      if (slides.size > 80) slides.delete(slides.keys().next().value);
    }
    return numbers.get(e);
  }
  // Those that are still on the page, but not to be seen.
  function away() {
    return Array.from(slides.keys()).filter(function(n) { var e = slides.get(n).deref(); return e && e.isConnected && e.getBoundingClientRect().height > 0 && area(e) < innerWidth * innerHeight / 10; }).map(String);
  }
  // Only letters and digits count when names are compared.
  function norm(t) { return String(t || '').toLowerCase().replace(/[^\p{L}\p{N}]+/gu, ''); }
  // What can be read on (or right next to) the video [v]: blocks of text ({t, e}), top to bottom.
  function writtenOn(v) {
    var b = v.getBoundingClientRect(), l = Math.max(b.left, 0), r = Math.min(b.right, innerWidth), o = Math.max(b.top, 0), u = Math.min(Math.max(b.bottom, o + 200) + 80, innerHeight);
    var walk = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT), n = 0, t, out = [], of = new Map();
    while ((t = walk.nextNode()) && n++ < 6000) {
      if (!t.data.trim()) continue;
      var e = t.parentElement, c, x, y;
      if (!e || /^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE)$/.test(e.tagName)) continue;
      c = e.getBoundingClientRect(); x = (c.left + c.right) / 2; y = (c.top + c.bottom) / 2;
      if (c.width < 2 || c.height < 2 || x < l || x > r || y < o || y > u) continue;
      while (e.parentElement && getComputedStyle(e).display === 'inline' && !/^(BUTTON|A)$/.test(e.tagName)) e = e.parentElement;
      if (e.checkVisibility && !e.checkVisibility({checkOpacity: true, checkVisibilityCSS: true})) continue;
      if (of.has(e)) of.get(e).t += t.data; else { c = {t: t.data, e: e}; of.set(e, c); out.push(c); }
    }
    return out;
  }
  // The text among those that is most likely the video's name.
  function nameAmong(texts, v) {
    var best = '', top = 2, b = v.getBoundingClientRect();
    texts.forEach(function(x) {
      var t = x.t.replace(/\s+/g, ' ').trim().replace(/\s*(…|\.\.\.)?\s*더\s*보기$/, '').replace(/(\s*#[^\s#]+)+$/, ''), n = norm(t), s = 0, e = x.e, c = getComputedStyle(e), k;
      if (n.length < 4 || t.length > 160 || /^[@#]/.test(t) || !/\p{L}{2}/u.test(t)) return;
      if (/^[\d.,:\s]*(천|만|억|k|m|회|명|개|분|초|시간|일|주|달|개월|년)?\s*(전|조회|재생)?$/i.test(t) || /^(좋아요|싫어요|댓글|공유|신고|저장|구독|팔로우|팔로잉|더\s?보기|로그인|회원가입|광고|추천|검색|음소거|소리|재생|다음|이전|닫기|홈|쇼츠|전체\s?화면|다운로드)[\s\d.,천만]*$/.test(t)) return;
      if (e.closest('button,[role="button"],nav,header,footer,form,select,label,[class*="comment" i],[class*="toast" i]')) s -= 5;
      for (var i = 0, p = e; p && i < 3; p = p.parentElement, i++) {
        k = (p.className && p.className.baseVal === undefined ? p.className : '') + ' ' + p.id;
        if (/title|subject|(^|[\s_-])tit([\s_-]|$)/i.test(k)) s += 6 - i; else if (/desc|caption|text|cont/i.test(k)) s += 2;
        if (/nick|user|author|channel|writer|upload|profile|time|date|count/i.test(k)) s -= 6 - i;
      }
      if (/^H[1-4]$/.test(e.tagName)) s += 5;
      s += parseFloat(c.fontSize) / 6 + (+c.fontWeight >= 600 ? 1 : 0) + Math.min(n.length, 24) / 8;
      if ((e.getBoundingClientRect().top - b.top) > b.height / 2) s += 1;
      if (s > top) { top = s; best = t; }
    });
    return best;
  }
  // The entry of the site's data that its framework has tied to one of [els] (the nearest first): {id, title}.
  function entryOf(els) {
    function dig(roots) {
      var out = {}, seen = new Set(), next = roots.map(function(r) { return [r, 0]; }), n = 0;
      while (next.length && n++ < 400) {
        var q = next.shift(), o = q[0];
        if (!o || typeof o !== 'object' || seen.has(o) || o instanceof Node || o === window) continue;
        seen.add(o);
        var id = o.items_id || o.item_id || o.video_id || o.short_id, title = o.items_name || o.title || o.subject || o.name;
        if (!id && o.id && title && (o.play_addr || o.video || o.items_serial || o.duration || o.cover || o.thumb || o.thumbnail)) id = o.id;
        if (id && typeof id !== 'object') { if (!out[id]) out[id] = typeof title === 'string' ? title : ''; continue; }
        if (q[1] < 4) Object.keys(o).slice(0, 60).forEach(function(k) { if (!/^(_owner|return|child|sibling|stateNode|alternate|\x24(parent|root|refs|el))$/.test(k)) try { next.push([o[k], q[1] + 1]); } catch (e) {} });
      }
      return out;
    }
    for (var i = 0; i < els.length; i++) {
      var roots = [], e = els[i];
      try {
        Object.keys(e).forEach(function(k) {
          if (/^__reactProps/.test(k)) roots.push(e[k]);
          else if (/^__reactFiber|^__reactInternalInstance/.test(k)) for (var f = e[k], n = 0; f && n < 4; f = f.return, n++) roots.push(f.memoizedProps);
          else if (k === '__vue__') roots.push(e[k]['\x24props'], e[k]['\x24data']);
          else if (k === '__vueParentComponent') roots.push(e[k].props, e[k].setupState);
          else if (/^jQuery\d+$/.test(k)) roots.push(e[k]);
        });
        var d = roots.length ? dig(roots) : {}, ids = Object.keys(d);
        if (ids.length === 1) return {id: ids[0], title: d[ids[0]]};
        if (ids.length > 1) return null;
      } catch (x) {}
    }
    return null;
  }
  // Which of [items] ({id, title, cover, secs, urls}) is on screen: told by the list its player uses, and by what
  // the page has written around the video (its id in some attribute, its picture, its title).
  function which(items) {
    var v = mainVideo(), said = [], idSaid = [], text = '', box = v, best = '', top = 0, twice = false, by = '', shown = [];
    if (!v) return {status: 200, page: location.href, item: '', cur: ''};
    // Remembered for when the page goes on to the next one.
    state();
    function big(e) { return e === document.body || e === document.documentElement || e.scrollHeight > innerHeight * 1.4 || e.getBoundingClientRect().height > innerHeight * 1.4; }
    function hear(e) {
      Array.from(e.attributes).forEach(function(a) { 
        if (a.name === 'class' || !a.value || a.value.length > 3000) return;
        said.push(a.value);
        if (/(^|[-_])(id|no|seq|item|items|key)$/i.test(a.name)) idSaid.push(a.value);
      });
    }
    while (box.parentElement && !big(box.parentElement) && box.parentElement.querySelectorAll('video').length < 2) box = box.parentElement;
    [box].concat(Array.from(box.querySelectorAll('*')).slice(0, 500)).forEach(hear);
    text = box.innerText || '';
    // Around that only what is written on the boxes themselves: they can hold the other videos too.
    for (var p = box.parentElement, n = 0; p && p !== document.body && n < 4; p = p.parentElement, n++) hear(p);
    // One <video> can also lie over (or under) the slides.
    var b = v.getBoundingClientRect(), x = (Math.max(b.left, 0) + Math.min(b.right, innerWidth)) / 2, y = (Math.max(b.top, 0) + Math.min(b.bottom, innerHeight)) / 2;
    var slot = [];
    (document.elementsFromPoint(x, y) || []).forEach(function(e) {
      if (!big(e) && e !== v && e.tagName !== 'VIDEO' && area(e) > innerWidth * innerHeight / 2) slot.push(number(e));
      if (big(e) || box.contains(e)) return;
      [e].concat(Array.from(e.querySelectorAll('*')).slice(0, 200)).forEach(hear);
      text += '\n' + (e.innerText || '');
    });
    function bare(u) { return String(u || '').split(/[?#]/)[0]; }
    var l = listsOf(v), itself = /^http/i.test(v.currentSrc || v.src || '') ? v.currentSrc || v.src : '';
    var texts = writtenOn(v), all = norm(texts.map(function(x) { return x.t; }).join(' ')), cut = texts.filter(function(x) { return /(…|\.\.\.)\s*(더\s*보기)?\s*$/.test(x.t); }).map(function(x) { return norm(x.t.replace(/(…|\.\.\.).*$/, '')); }).filter(function(t) { return t.length > 5; });
    var entry = entryOf([v].concat(document.elementsFromPoint(x, y) || []).concat((function(p, l) { while (p && l.length < 6) { l.push(p); p = p.parentElement; } return l; })(v.parentElement, [])));
    var used = (itself ? [itself] : l.sure ? [l.l.asked, l.kid.asked] : []).map(function(u) { return whole(u); }), bares = used.map(bare), strong = false;
    var d = isFinite(v.duration) ? v.duration : 0;
    items.forEach(function(i) {
      var s = 0, id = String(i.id), cover = bare(i.cover).replace(/^https?:\/\/[^\/]+/, ''), mine, name = norm(i.title), read;
      // Without the token only where the rest of the address is one video's alone.
      if (i.urls.some(function(u) { return used.indexOf(whole(u)) >= 0; }) || (i.keyed || []).some(function(u) { return bares.indexOf(bare(whole(u))) >= 0; })) s += 20;
      mine = s > 0;
      if (entry && entry.id === id) { s += 30; mine = true; }
      // Its name can be read on the video.
      read = name.length > 3 && (all.indexOf(name) >= 0 || cut.some(function(t) { return name.indexOf(t) === 0; }));
      if (read) { shown.push(id); s += 10 + Math.min(name.length, 80) / 100; }
      // (A short number is easily something else's: a width, a place in a row.)
      if ((id.length > 2 ? said : idSaid).indexOf(id) >= 0) s += 4;
      else if (id.length > 2) {
        var at = new RegExp('(^|[^A-Za-z0-9])' + id.replace(/[^\w]/g, '\\$&') + '([^A-Za-z0-9]|$)');
        if (said.some(function(t) { return at.test(t); })) s += 3;
      }
      if (cover.length > 8 && said.some(function(t) { return t.indexOf(cover) >= 0; })) s += 4;
      if (d && i.secs && Math.abs(d - i.secs) <= 1) s += 1;
      if (s > top) { top = s; best = id; twice = false; strong = mine; by = read ? 'title' : ''; } else if (s === top) twice = true;
    });
    return {
      status: 200, page: location.href, item: top >= 3 && !twice ? best : entry ? entry.id : '', sure: (strong && !twice) || (entry && (twice || top < 3)) ? 1 : 0,
      read: by === 'title' && !twice ? 1 : 0, shown: shown.slice(0, 20), title: entry && entry.title || nameAmong(texts, v), entry: entry, cur: srcOf(v), secs: d, head: names(box).head,
      // The place on the page with what is written there: still the same when a player only starts over.
      away: away(), slot: slot.length && d ? slot.join() + '|' + Math.round(d * 10) + '|' + text.replace(/[\d\s:.,]+/g, '').slice(0, 300) : '',
      list: itself ? (/\.m3u8/i.test(itself) ? itself : '') : l.sure && /^http/i.test(l.l.asked) ? l.l.asked : '', maybe: itself ? [] : l.all.filter(function(u) { return /^http/i.test(u); }).slice(0, 4)
    };
  }
  function play(v) {
    try { v.muted = true; var p = v.play(); if (p) p.catch(function() {}); } catch (e) {}
  }
  function start(tap) {
    var v = mainVideo() || videos()[0];
    if (v) play(v);
    if (!tap) return;
    var b = v && area(v) ? v.getBoundingClientRect() : {left: 0, right: innerWidth, top: 0, bottom: innerHeight};
    var e = document.querySelector('.vjs-big-play-button,.jw-icon-display,.plyr__control--overlaid,[aria-label*="play" i],[aria-label*="재생"],[class*="play-b" i],[class*="btn-play" i]') ||
      document.elementFromPoint((b.left + b.right) / 2, (b.top + b.bottom) / 2);
    if (e && !e.closest('a[href]')) e.click();
  }
  // The parts of a record after the first q.done ones of each track: [track, cut, time offset, size, bytes] each.
  function record(q) {
    var s = state(), r = q.rec ? records.filter(function(r) { return r.id === q.rec; })[0] : recordFor(mainVideo() || {}), out = [], n = 0, all;
    s.now = s.rec;
    if (!r) return reply(q, s, null);
    s.rec = r.id;
    s.lost = r.lost;
    s.tracks = r.tracks.map(function(t) { return t.mime; });
    // The page may show another video by now (feeds go on by themselves at the end).
    var ms = r.ms.deref(), v = videos().filter(function(v) { return recordFor(v) === r; })[0];
    if (ms && isFinite(ms.duration) && ms.duration > 0) r.long = ms.duration;
    if (r.long) s.length = r.long;
    s.at = v ? clock.get.call(v) : 0;
    s.there = v ? 1 : 0;
    s.ended = ms && ms.readyState === 'ended' ? 1 : 0;
    s.more = 0;
    s.busy = listed.size ? loading : -1;
    s.bad = bad;
    if (!alone && q.drive) { if (q.drive === 1 && v) driveOn(v); else driveOff(); }
    var ours = alone || (drive && drive.v === v);
    if (!alone && v && q.push) try { if (q.push >= 9) { pullOff(); leadOn(v, 9); } else s.step = pullOn(v, 3000).step; } catch (e) {}
    r.took = q.done || [];
    r.tracks.forEach(function(t, i) {
      var from = q.done && q.done[i] || 0;
      if (from < t.from) s.lost = s.lost || 'big';
      // Nobody else needs these again, and the app has them.
      if (ours) while (t.from < from && t.parts.length) { held -= t.parts.shift().b.byteLength; t.from++; }
      for (var j = Math.max(from - t.from, 0); j < t.parts.length; j++) {
        if (n && n + t.parts[j].b.byteLength > 8000000) { s.more = 1; break; }
        out.push([i, t.parts[j]]);
        n += t.parts[j].b.byteLength;
      }
    });
    all = new Uint8Array(n + out.length * 16);
    var d = new DataView(all.buffer), at = 0;
    out.forEach(function(o) {
      d.setUint8(at, o[0]); d.setUint8(at + 1, o[1].cut || 0); d.setFloat64(at + 4, o[1].at); d.setUint32(at + 12, o[1].b.byteLength);
      all.set(new Uint8Array(o[1].b), at + 16);
      at += 16 + o[1].b.byteLength;
    });
    if (ours && v) {
      if (typeof q.seek === 'number') try { v.currentTime = q.seek; } catch (e) {}
      if (v.paused && (!v.ended || typeof q.seek === 'number')) play(v);
    }
    reply(q, s, all.buffer);
  }
  // The numbers in the page's address.
  function ids() {
    var out = [];
    try { new URLSearchParams(location.search).forEach(function(v, k) { if (/(^|_)(id|idx|no|seq|code)$/i.test(k) && v.length > 1) out.push(v); }); } catch (e) {}
    return out;
  }
  function look(text, from, asked) {
    if (typeof text !== 'string' || text.length > 4000000) return;
    // A playlist only lists its own pieces: it goes to the app as it is, with where it came from.
    if (/^\uFEFF?\s*#EXTM3U/.test(text)) {
      asked = whole(asked || from);
      noteList(text, from, asked);
      return tell({playlist: text, from: from || '', asked: asked});
    }
    if (!/\.m3u8/i.test(text)) {
      // Data about the page's own video without its address can still have its name.
      if (window === top && text.length < 2000000 && /^\uFEFF?\s*[\[{]/.test(text) && /name|title|subject/i.test(text) && (/"(items?|video|short)_?id"/i.test(text) || ids().some(function(i) { return text.indexOf(i) >= 0; }))) tell({from: from || '', data: text});
      return;
    }
    if (/^\uFEFF?\s*[\[{]/.test(text)) return tell({from: from || '', data: text});
    var list = [];
    find(text, document.baseURI, list);
    if (list.length) tell({loaded: [], written: list});
  }
  tell({hello: 1});
  // Sites that change pages without loading: not every way of doing that is reported to the app otherwise.
  if (window === top) (function() {
    var at = location.href;
    function moved() { if (location.href !== at) { at = location.href; tell({moved: 1}); } }
    ['pushState', 'replaceState'].forEach(function(n) {
      var real = history[n];
      history[n] = function() { var r = real.apply(this, arguments); moved(); return r; };
    });
    addEventListener('popstate', function() { setTimeout(moved, 0); });
    addEventListener('hashchange', moved);
  })();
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
    if (q.play) start(q.tap);
    if (q.play || q.state) return reply(q, state(q.src), null);
    if (q.which) return reply(q, which(q.which), null);
    if (q.record) return record(q);
    if (q.ahead) {
      var w = videos().filter(function(v) { return srcOf(v) === q.ahead; })[0];
      if (!q.ms) pullOff(); else if (w && w.duration <= 180 && recordFor(w)) pullOn(w, q.ms);
      return reply(q, {status: 200}, null);
    }
    if (q.html) return get.call(window, location.href, {credentials: 'same-origin'}).then(function(r) { return r.ok ? r.text() : ''; }).then(function(t) {
      var d = new DOMParser().parseFromString(t, 'text/html');
      reply(q, {status: 200, page: location.href, names: {og: meta('og:title', d) || meta('twitter:title', d), doc: d.title, site: meta('og:site_name', d)}}, null);
    }).catch(function(x) { reply(q, {status: 0, error: String(x)}, null); });
    if (q.blob) {
      var v = mainVideo(), f = v && blobs.get(v.currentSrc || v.src);
      if (!f) return reply(q, {status: 0, error: 'no file'}, null);
      return f.slice(q.at, q.at + 8000000).arrayBuffer().then(function(b) { reply(q, {status: 200, size: f.size}, b); }, function(x) { reply(q, {status: 0, error: String(x)}, null); });
    }
    if (!q.url) return;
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
    function plays(l) {
      var c = /CODECS="([^"]+)"/.exec(l);
      try { return !c || !MS || MS.isTypeSupported('video/mp4; codecs="' + c[1] + '"'); } catch (e) { return true; }
    }
    // One this phone can't play would leave the page's player with nothing.
    var some = lines.some(function(l) { return /^\s*#EXT-X-STREAM-INF/i.test(l) && plays(l); });
    lines.forEach(function(l, i) {
      if (!/^\s*#EXT-X-STREAM-INF/i.test(l) || (some && !plays(l))) return;
      var h = /RESOLUTION=\d+x(\d+)/.exec(l), w = /(?:[:,]|^)\s*BANDWIDTH=(\d+)/.exec(l), q = [h ? +h[1] : 0, w ? +w[1] : 0];
      if (q[0] > top[0] || (q[0] === top[0] && q[1] > top[1])) { top = q; best = i; }
    });
    return best === null ? text : lines.filter(function(l, i) {
      return i === best || i === best + 1 || !(/^\s*#EXT-X-(STREAM|I-FRAME-STREAM)-INF/i.test(l) || (l.trim() && l.trim()[0] !== '#'));
    }).join('\n');
  }
  if (get) window.fetch = function(what) {
    var answer = get.apply(this, arguments), asked = what && what.url || String(what), piece = listed.has(whole(asked));
    if (piece) loading++;
    function over() { if (piece) { piece = false; loading--; } }
    if (piece) answer.then(function(r) { if (r.status > 399) bad++; }, function(e) { over(); if (!e || e.name !== 'AbortError') bad++; });
    answer.then(function(r) {
      try {
        var type = r.headers.get('content-type') || '', long = +r.headers.get('content-length') || 0;
        if (/event-stream|ndjson/i.test(type)) return;
        if (r.status === 200 && listed.has(whole(asked))) r.clone().arrayBuffer().then(function(b) { over(); bytes(b, r.url, asked); }, over);
        else if (over(), long > 5000000) return;
        else if (/json|text|javascript|mpegurl/i.test(type) || /\.m3u8/i.test(asked)) r.clone().text().then(function(t) { look(t, r.url, asked); }, function() {});
        else if (/\/hls\//i.test(asked)) r.clone().arrayBuffer().then(function(b) { bytes(b, r.url, asked); }, function() {});
      } catch (e) {}
    }, function() {});
    if (!alone) return answer;
    return answer.then(function(r) {
      if (!/\.m3u8|\/hls\//i.test(asked) && !/mpegurl/i.test(r.headers.get('content-type') || '')) return r;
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
          var b = Object.getOwnPropertyDescriptor(XMLHttpRequest.prototype, 'response').get.call(this), a = addresses.get(this), from = this.responseURL;
          if (this.responseType === 'arraybuffer' && b) bytes(b, from, a);
          else if (this.responseType === 'blob' && b && listed.has(whole(a))) b.arrayBuffer().then(function(b) { bytes(b, from, a); });
        } catch (e) {}
      });
      if (alone) ['response', 'responseText'].forEach(function(n) {
        var real = Object.getOwnPropertyDescriptor(XMLHttpRequest.prototype, n).get;
        Object.defineProperty(this, n, {configurable: true, get: function() {
          var t = real.call(this);
          if (t instanceof ArrayBuffer && this.readyState === 4 && isList(t)) return new TextEncoder().encode(onlyBest(new TextDecoder().decode(t))).buffer;
          return typeof t === 'string' && this.readyState === 4 && /^\uFEFF?\s*#EXTM3U/.test(t) && /#EXT-X-STREAM-INF/i.test(t) ? onlyBest(t) : t;
        }});
      }, this);
    } catch (e) {}
    return open.apply(this, arguments);
  };
  var send = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.send = function() {
    try {
      if (listed.has(whole(addresses.get(this)))) {
        loading++;
        this.addEventListener('loadend', function() { loading--; if (this.status > 399) bad++; }, {once: true});
        this.addEventListener('error', function() { bad++; }, {once: true});
      }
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
    tell({cur: m && m.tagName === 'VIDEO' ? srcOf(m) : '', loaded: list, kind: m && m.tagName === 'VIDEO' ? kindOf(m) : '', written: [], seconds: m && m.tagName === 'VIDEO' && isFinite(m.duration) ? m.duration : 0});
  }, true);
})()"""
}
