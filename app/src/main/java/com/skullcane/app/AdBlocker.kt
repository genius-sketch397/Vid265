package com.skullcane.app

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** "example.co.uk" and "m.example.co.uk" both give "example.co.uk". */
fun siteKey(host: String?): String {
    if (host.isNullOrEmpty()) return ""
    val h = host.lowercase().removePrefix("www.")
    if (h.contains(':') || h.all { it.isDigit() || it == '.' }) return h
    val parts = h.split('.')
    if (parts.size <= 2) return h
    val last = parts[parts.size - 1]
    val second = parts[parts.size - 2]
    val secondLevel = setOf("co", "com", "org", "net", "gov", "edu", "ac", "or", "ne")
    return if (last.length == 2 && second in secondLevel) {
        parts.takeLast(3).joinToString(".")
    } else {
        parts.takeLast(2).joinToString(".")
    }
}

object AdBlocker {
    @Volatile
    private var hosts: Set<String> = emptySet()

    @Volatile
    private var loaded = false

    private const val EXTRA_FILE = "adblock_extra.txt"
    private const val STALE_MS = 7L * 24 * 60 * 60 * 1000

    /** Downloaded lists: ad servers only, so nothing a video site needs for playback is lost. */
    private val SOURCES = listOf(
        "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=hosts&showintro=0&mimetype=plaintext",
        "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts"
    )

    /** Never blocked, whatever the lists say: players and CDNs that video sites depend on. */
    private val neverBlock = listOf(
        "googlevideo.com", "gstatic.com", "googleapis.com", "cloudflare.com", "jsdelivr.net",
        "unpkg.com", "akamaized.net", "akamaihd.net", "cloudfront.net", "ytimg.com", "youtube.com",
        "vimeo.com", "vimeocdn.com", "jwplatform.com", "jwpcdn.com", "mux.com", "mux.dev"
    )

    private val adPaths = listOf(
        "popunder", "pop-under", "/popads", "/pop.js", "/adserver", "/ad-server", "/adframe",
        "/banner_ads", "/prebid", "/pagead/", "/adsbygoogle", "/showads", "/ads/show"
    )

    private val mediaEnds = listOf(
        ".m3u8", ".m3u", ".ts", ".m4s", ".mp4", ".webm", ".mpd", ".vtt", ".srt", ".aac", ".mp3", ".key"
    )

    @Synchronized
    fun init(context: Context) {
        if (loaded) return
        val set = HashSet<String>()
        try {
            context.assets.open("adblock/hosts.txt").bufferedReader().useLines { lines ->
                for (raw in lines) addLine(set, raw)
            }
        } catch (e: Exception) {
            // No built-in list: the downloaded one may still work.
        }
        hosts = set
        loaded = true
        // The downloaded list is big, so read it in the background.
        val appContext = context.applicationContext
        Thread {
            try {
                val extra = File(appContext.filesDir, EXTRA_FILE)
                if (extra.exists()) {
                    val merged = HashSet<String>(hosts)
                    extra.bufferedReader().useLines { lines -> for (raw in lines) addLine(merged, raw) }
                    hosts = merged
                }
            } catch (e: Exception) {
                // keep the built-in list
            }
        }.start()
    }

    private fun addLine(set: MutableSet<String>, raw: String) {
        val line = raw.substringBefore('#').trim()
        if (line.isEmpty()) return
        val parts = line.split(Regex("\\s+"))
        val domain = (if (parts.size >= 2) parts[1] else parts[0]).lowercase()
        if (!domain.contains('.') || domain.contains('/') || domain.contains(':')) return
        if (domain == "0.0.0.0" || domain.startsWith("ip6-") || domain.endsWith(".localdomain")) return
        set.add(domain)
    }

    fun isBlocked(host: String?): Boolean {
        if (host.isNullOrEmpty()) return false
        val h = host.lowercase()
        for (ok in neverBlock) {
            if (h == ok || h.endsWith(".$ok")) return false
        }
        val set = hosts
        val labels = h.split('.')
        for (i in 0 until labels.size - 1) {
            if (labels.subList(i, labels.size).joinToString(".") in set) return true
        }
        return false
    }

    /** Third-party URLs that are plainly ad scripts, even when the domain is not on a list. Never media. */
    fun isAdUrl(uri: Uri): Boolean {
        val path = (uri.path ?: "").lowercase()
        if (mediaEnds.any { path.endsWith(it) }) return false
        return adPaths.any { path.contains(it) }
    }

    fun emptyResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

    fun size(): Int = hosts.size

    /** Downloads fresh lists. Call from a background thread. Returns the number of blocked domains, or -1. */
    fun update(context: Context): Int {
        val found = HashSet<String>()
        for (source in SOURCES) {
            try {
                val c = URL(source).openConnection() as HttpURLConnection
                c.connectTimeout = 15000
                c.readTimeout = 30000
                c.setRequestProperty("User-Agent", "Mozilla/5.0")
                if (c.responseCode in 200..299) {
                    var total = 0L
                    c.inputStream.bufferedReader().useLines { lines ->
                        for (raw in lines) {
                            total += raw.length + 1
                            if (total > 12L * 1024 * 1024) break
                            addLine(found, raw)
                        }
                    }
                }
                c.disconnect()
            } catch (e: Exception) {
                // try the next source
            }
        }
        if (found.size < 100) return -1
        return try {
            val file = File(context.filesDir, EXTRA_FILE)
            val tmp = File(context.filesDir, "$EXTRA_FILE.tmp")
            tmp.bufferedWriter().use { w ->
                for (d in found) {
                    w.write(d)
                    w.newLine()
                }
            }
            tmp.renameTo(file)
            val merged = HashSet<String>(found)
            context.assets.open("adblock/hosts.txt").bufferedReader().useLines { lines ->
                for (raw in lines) addLine(merged, raw)
            }
            hosts = merged
            merged.size
        } catch (e: Exception) {
            -1
        }
    }

    /** Refreshes the downloaded lists in the background once a week. */
    fun updateIfStale(context: Context) {
        val appContext = context.applicationContext
        val file = File(appContext.filesDir, EXTRA_FILE)
        if (file.exists() && System.currentTimeMillis() - file.lastModified() < STALE_MS) return
        Thread { update(appContext) }.start()
    }

    /**
     * Runs in the page. Hides ad slots, stops scripted pop-ups that were not started by a tap, and
     * removes the invisible full-screen "click catchers" and fake "you won / withdraw money" boxes
     * that ad scripts add on top of the page.
     */
    const val COSMETIC_JS = """
(function(){try{
  if (window.__mhShield) return;
  window.__mhShield = true;
  var N = window.MhShield;
  function hit(){ try { if (N) N.hit(); } catch(e){} }

  var css = [
    'ins.adsbygoogle','.adsbygoogle','[id^="google_ads_iframe"]','[id^="div-gpt-ad"]','[data-google-query-id]',
    'ins[data-ad-client]','ins[data-ad-slot]','iframe[src*="doubleclick.net"]','iframe[src*="googlesyndication.com"]',
    'a[href*="popunder"]','[id*="popunder"]','[class*="popunder"]','[id^="taboola-"]','[class*="taboola"]',
    '[id^="outbrain"]','[class*="outbrain"]','iframe[src*="adsterra"]','iframe[src*="exoclick"]',
    'iframe[src*="juicyads"]','iframe[src*="popads"]','iframe[src*="propellerads"]'
  ].join(',') + '{display:none!important}';
  function addCss(){
    if (document.getElementById('__mh_shield')) return;
    var s = document.createElement('style'); s.id = '__mh_shield'; s.textContent = css;
    (document.head || document.documentElement).appendChild(s);
  }
  addCss();

  try {
    var wo = window.open;
    window.open = function(){
      try { if (navigator.userActivation && !navigator.userActivation.isActive) { hit(); return null; } } catch(e){}
      return wo.apply(this, arguments);
    };
  } catch(e){}

  var SCAM = /withdraw (your )?money|you(?:'|\u2019| ha)ve won|congratulations[^.]{0,60}(winner|won|selected|iphone|gift|prize)|your payment has|claim (your )?(prize|reward|gift)|virus(es)? (was |were |has been )?(detected|found)|your (device|phone|browser) (is|has been|may be) (infected|damaged|at risk)|click ["']?allow["']? to (continue|verify|watch)|press ["']?allow["']? to/i;

  function zi(cs){ var v = parseInt(cs.zIndex, 10); return isNaN(v) ? 0 : v; }
  function kill(el){
    try {
      el.remove(); hit();
      var b = document.body;
      if (b && getComputedStyle(b).overflow === 'hidden') b.style.setProperty('overflow', 'auto', 'important');
    } catch(e){}
  }
  function check(el){
    try {
      if (!el || el.nodeType !== 1) return;
      var t = el.tagName;
      if (t === 'SCRIPT' || t === 'STYLE' || t === 'LINK' || t === 'META' || t === 'HEAD' ||
          t === 'BODY' || t === 'HTML' || t === 'IFRAME' || t === 'VIDEO') return;
      var cs = getComputedStyle(el);
      if (cs.position !== 'fixed' && cs.position !== 'absolute') return;
      if (el.querySelector && el.querySelector('video,audio')) return;
      var r = el.getBoundingClientRect();
      var big = r.width >= innerWidth * 0.85 && r.height >= innerHeight * 0.7;
      var text = (el.innerText || '').slice(0, 800);
      if (SCAM.test(text) && (big || zi(cs) >= 100)) { kill(el); return; }
      if (big && cs.position === 'fixed' && zi(cs) >= 1000) {
        var bg = cs.backgroundColor;
        var clear = (bg === 'rgba(0, 0, 0, 0)' || bg === 'transparent' || parseFloat(cs.opacity) < 0.15);
        var hollow = text.trim().length === 0 &&
          !(el.querySelector && el.querySelector('button,input,img,svg,canvas,select,textarea,iframe'));
        if (clear && hollow) kill(el);
      }
    } catch(e){}
  }
  function scan(){
    try {
      addCss();
      var b = document.body, h = document.documentElement, i;
      if (b) for (i = 0; i < b.children.length; i++) check(b.children[i]);
      if (h) for (i = 0; i < h.children.length; i++) check(h.children[i]);
    } catch(e){}
  }
  var timer = null;
  new MutationObserver(function(muts){
    for (var i = 0; i < muts.length; i++) {
      var m = muts[i];
      if (m.target === document.body || m.target === document.documentElement) {
        if (timer) return;
        timer = setTimeout(function(){ timer = null; scan(); }, 120);
        return;
      }
    }
  }).observe(document.documentElement, {childList: true, subtree: true});
  setInterval(scan, 1500);
  document.addEventListener('DOMContentLoaded', scan);
}catch(e){}})();
"""
}
