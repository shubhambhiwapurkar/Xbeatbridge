package app.beatbridge.devices.screen

/** The page a browser opens to become a light (served by [ScreenServer] at /light). No `$` in the JS: this is a Kotlin raw string. */
internal object ScreenPage {
    val HTML = """<!DOCTYPE html>
<html lang="en"><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover,user-scalable=no">
<meta name="theme-color" content="#000000">
<meta name="apple-mobile-web-app-capable" content="yes">
<title>BeatBridge light</title>
<style>
  html,body{margin:0;height:100%;background:#000;overflow:hidden;touch-action:manipulation;
    font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;color:#fff;-webkit-user-select:none;user-select:none}
  #light{position:fixed;inset:0;background:#000}
  canvas{position:fixed;inset:0;width:100%;height:100%;display:none}
  #ui{position:fixed;left:50%;bottom:8%;transform:translateX(-50%);background:rgba(10,10,16,.78);
    border:1px solid rgba(255,255,255,.15);border-radius:18px;padding:16px 18px;text-align:center;
    backdrop-filter:blur(8px);-webkit-backdrop-filter:blur(8px);transition:opacity .4s;max-width:88vw}
  #ui.hide{opacity:0;pointer-events:none}
  #ui h1{font-size:17px;margin:0 0 4px}
  #ui p{font-size:13px;margin:0 0 12px;color:#bbb}
  .row{display:flex;gap:8px;justify-content:center;flex-wrap:wrap}
  button{background:#22222c;color:#fff;border:1px solid #444;border-radius:999px;padding:9px 15px;font-size:14px}
  button.on{background:linear-gradient(90deg,#ff2bd6,#7a5cff);border-color:transparent}
  #dot{display:inline-block;width:9px;height:9px;border-radius:50%;background:#f43;margin-right:6px;vertical-align:middle}
  #dot.ok{background:#3f6}
</style></head>
<body>
<div id="light"></div>
<canvas id="strip"></canvas>
<div id="ui">
  <h1><span id="dot"></span><span id="title">BeatBridge light</span></h1>
  <p id="hint">Tap anywhere for full screen. This screen follows the music.</p>
  <div class="row">
    <button data-mode="solid">Solid</button>
    <button data-mode="gradient">Gradient</button>
    <button data-mode="strip">Strip</button>
  </div>
</div>
<script>
(function(){
  var PIXELS = {solid: 1, gradient: 16, strip: 48};
  var store = window.localStorage || {getItem: function(){return null}, setItem: function(){}};
  var id = store.getItem('bbScreenId');
  if (!id) { id = (Math.random().toString(36).slice(2) + Date.now().toString(36)).slice(0, 12); store.setItem('bbScreenId', id); }
  var mode = store.getItem('bbMode') || 'solid';
  if (!PIXELS[mode]) mode = 'solid';
  var light = document.getElementById('light'), cv = document.getElementById('strip'), ctx = cv.getContext('2d');
  var ui = document.getElementById('ui'), dot = document.getElementById('dot'), title = document.getElementById('title');
  var es = null, frame = null, drawn = true, hideTimer = 0, lock = null, lastMsg = 0;

  function connect(){
    if (es) es.close();
    es = new EventSource('/light/stream?id=' + encodeURIComponent(id) + '&pixels=' + PIXELS[mode] + '&mode=' + mode);
    es.addEventListener('hello', function(e){
      try { var h = JSON.parse(e.data); if (h.id && h.id !== id) { id = h.id; store.setItem('bbScreenId', id); } title.textContent = h.name || 'BeatBridge light'; } catch (x) {}
      dot.className = 'ok'; lastMsg = Date.now();
    });
    es.addEventListener('ping', function(){ lastMsg = Date.now(); dot.className = 'ok'; });
    es.onmessage = function(e){
      var s = atob(e.data), n = s.length, b = new Uint8Array(n);
      for (var i = 0; i < n; i++) b[i] = s.charCodeAt(i);
      frame = b; drawn = false; lastMsg = Date.now(); dot.className = 'ok';
    };
    es.onerror = function(){
      dot.className = '';
      if (es.readyState === 2) setTimeout(connect, 1500);   // closed: the browser gave up, try again
    };
  }

  function rgb(b, i){ return 'rgb(' + b[i] + ',' + b[i + 1] + ',' + b[i + 2] + ')'; }

  function draw(){
    requestAnimationFrame(draw);
    if (drawn || !frame) return;
    drawn = true;
    var b = frame, n = Math.floor(b.length / 3);
    if (n === 0) return;
    var wide = window.innerWidth >= window.innerHeight;
    if (mode === 'strip') {
      var w = cv.width = Math.max(1, Math.floor(window.innerWidth * (window.devicePixelRatio || 1) / 4));
      var h = cv.height = Math.max(1, Math.floor(window.innerHeight * (window.devicePixelRatio || 1) / 4));
      for (var i = 0; i < n; i++) {
        ctx.fillStyle = rgb(b, i * 3);
        if (wide) ctx.fillRect(Math.floor(i * w / n), 0, Math.ceil(w / n) + 1, h);
        else ctx.fillRect(0, Math.floor(i * h / n), w, Math.ceil(h / n) + 1);
      }
    } else if (mode === 'gradient' && n > 1) {
      var stops = [];
      for (var j = 0; j < n; j++) stops.push(rgb(b, j * 3) + ' ' + Math.round(j * 100 / (n - 1)) + '%');
      light.style.background = 'linear-gradient(' + (wide ? 'to right' : 'to bottom') + ',' + stops.join(',') + ')';
    } else {
      var r = 0, g = 0, bl = 0;
      for (var k = 0; k < n; k++) { r += b[k * 3]; g += b[k * 3 + 1]; bl += b[k * 3 + 2]; }
      light.style.background = 'rgb(' + Math.round(r / n) + ',' + Math.round(g / n) + ',' + Math.round(bl / n) + ')';
    }
  }

  function setMode(m){
    mode = m; store.setItem('bbMode', m);
    cv.style.display = m === 'strip' ? 'block' : 'none';
    light.style.display = m === 'strip' ? 'none' : 'block';
    var bs = document.querySelectorAll('button[data-mode]');
    for (var i = 0; i < bs.length; i++) bs[i].className = bs[i].getAttribute('data-mode') === m ? 'on' : '';
    connect();
  }

  function keepAwake(){
    if (navigator.wakeLock && navigator.wakeLock.request && document.visibilityState === 'visible') {
      navigator.wakeLock.request('screen').then(function(l){ lock = l; }).catch(function(){});
    }
  }

  function showUi(){
    ui.className = '';
    clearTimeout(hideTimer);
    hideTimer = setTimeout(function(){ ui.className = 'hide'; }, 4000);
  }

  document.addEventListener('click', function(e){
    var m = e.target && e.target.getAttribute && e.target.getAttribute('data-mode');
    if (m) { setMode(m); showUi(); return; }
    var d = document.documentElement, rf = d.requestFullscreen || d.webkitRequestFullscreen;
    if (rf && !(document.fullscreenElement || document.webkitFullscreenElement)) { try { rf.call(d); } catch (x) {} }
    keepAwake();
    showUi();
  });
  document.addEventListener('visibilitychange', function(){ if (document.visibilityState === 'visible') { keepAwake(); if (!es || es.readyState === 2) connect(); } });
  // A stream that went quiet for a long time (sleeping Wi-Fi) is reopened.
  setInterval(function(){ if (lastMsg && Date.now() - lastMsg > 15000) { lastMsg = 0; connect(); } }, 5000);

  setMode(mode);
  keepAwake();
  showUi();
  requestAnimationFrame(draw);
})();
</script>
</body></html>
"""
}
