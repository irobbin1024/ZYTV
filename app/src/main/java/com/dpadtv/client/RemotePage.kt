package com.dpadtv.client

/**
 * 手机遥控网页（单文件，内联样式与脚本）。
 *
 * 注意：这是 Kotlin 原始字符串，里面的 JS 一律不用模板字符串和美元符号，
 * 否则会被 Kotlin 当成字符串插值。
 */
object RemotePage {
    fun html(): String = """
<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover">
<meta name="theme-color" content="#0a0a0d">
<title>ZYTV 遥控</title>
<style>
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
/* 禁止双击放大 / 双指缩放：遥控器要能连点，页面尺寸固定 */
html,body{touch-action:manipulation;-webkit-text-size-adjust:100%;text-size-adjust:100%;overscroll-behavior:none}
button,.chip,.card,.ep,.row,.pad,.keys,.tabs{touch-action:manipulation;-webkit-user-select:none;user-select:none;-webkit-touch-callout:none}
.pad,.keys{touch-action:none}
html,body{margin:0;background:#0a0a0d;color:#f5f5f7;font:16px/1.5 -apple-system,BlinkMacSystemFont,"PingFang SC","Helvetica Neue",system-ui,sans-serif}
body{padding-bottom:calc(76px + env(safe-area-inset-bottom))}
.top{position:sticky;top:0;z-index:5;background:rgba(10,10,13,.86);backdrop-filter:blur(18px);-webkit-backdrop-filter:blur(18px);padding:calc(10px + env(safe-area-inset-top)) 16px 12px}
.brand{display:flex;align-items:center;gap:10px;font-weight:800;font-size:20px;letter-spacing:.5px}
.logo{width:30px;height:30px;border-radius:8px;background:linear-gradient(135deg,#ffb54d,#ff733d 55%,#ed336e);display:flex;align-items:center;justify-content:center;color:#fff;font-size:17px;font-weight:900}
.brand .tv{background:linear-gradient(90deg,#ff9f47,#f2456e);-webkit-background-clip:text;background-clip:text;color:transparent}
.status{margin-left:auto;font-size:12px;font-weight:500;color:#6e6e78}
.status.ok{color:#4ade80}
.sbox{display:flex;gap:8px;margin-top:12px}
.sbox input{flex:1;min-width:0;height:46px;border-radius:14px;border:1px solid #2e2e37;background:#17171c;color:#f5f5f7;padding:0 16px;font-size:17px;outline:none}
.sbox input:focus{border-color:#ff8a3d}
.btn{height:46px;border:0;border-radius:14px;padding:0 18px;font-size:16px;font-weight:600;color:#1c0d02;background:linear-gradient(90deg,#ff8a3d,#ef3f6e);white-space:nowrap}
.btn.ghost{background:#24242b;color:#f5f5f7}
.btn:active{opacity:.7}
.view{display:none;padding:4px 16px 16px}
.view.on{display:block}
h3{font-size:13px;font-weight:600;color:#6e6e78;margin:18px 0 8px;letter-spacing:.5px}
.chips{display:flex;flex-wrap:wrap;gap:8px}
.chip{padding:7px 14px;border-radius:999px;background:#17171c;border:1px solid #2e2e37;color:#d4d4d8;font-size:14px}
.chip.on{background:#ff8a3d;border-color:#ff8a3d;color:#1c0d02;font-weight:600}
.grid{display:grid;grid-template-columns:repeat(3,1fr);gap:14px 10px}
.card .ph{position:relative;aspect-ratio:2/3;border-radius:12px;overflow:hidden;background:#24242b}
.card img{width:100%;height:100%;object-fit:cover;display:block}
.card .t{font-size:13px;margin-top:6px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.card .m{font-size:11px;color:#6e6e78}
.card:active .ph{transform:scale(.96)}
.hint{color:#6e6e78;font-size:14px;text-align:center;padding:30px 10px}
.spin{width:28px;height:28px;margin:30px auto;border:3px solid #2e2e37;border-top-color:#ff8a3d;border-radius:50%;animation:r 0.8s linear infinite}
@keyframes r{to{transform:rotate(360deg)}}
.dt{display:flex;gap:14px}
.dt .ph{width:112px;flex:none;aspect-ratio:2/3;border-radius:12px;overflow:hidden;background:#24242b}
.dt img{width:100%;height:100%;object-fit:cover}
.dt h2{margin:0 0 4px;font-size:21px;line-height:1.3}
.dt .meta{font-size:13px;color:#a1a1aa}
.desc{font-size:14px;color:#a1a1aa;margin-top:12px;display:-webkit-box;-webkit-line-clamp:4;-webkit-box-orient:vertical;overflow:hidden}
.desc.open{-webkit-line-clamp:unset}
.play{width:100%;margin-top:14px;height:52px;font-size:17px}
.eps{display:grid;grid-template-columns:repeat(5,1fr);gap:8px}
.ep{height:44px;border-radius:10px;background:#17171c;border:1px solid #2e2e37;color:#f5f5f7;font-size:15px;display:flex;align-items:center;justify-content:center;position:relative}
.ep.done{color:#6e6e78;background:#121216}
.ep.cur{border-color:#ff8a3d;color:#ff8a3d}
.ep.part:after{content:"";position:absolute;left:10px;right:10px;bottom:5px;height:2px;border-radius:2px;background:#ff8a3d}
.back{display:inline-flex;align-items:center;gap:4px;color:#ff8a3d;font-size:15px;margin:6px 0 12px}
.list .row{display:flex;gap:12px;align-items:center;padding:10px 0;border-bottom:1px solid #1d1d23}
.list .row img{width:52px;height:78px;border-radius:8px;object-fit:cover;background:#24242b;flex:none}
.list .row .t{font-size:15px}
.list .row .m{font-size:12px;color:#a1a1aa}
.list .row .go{margin-left:auto;color:#ff8a3d;font-size:14px;white-space:nowrap}
.pad{position:relative;width:min(78vw,300px);aspect-ratio:1;margin:28px auto 8px;border-radius:50%;background:radial-gradient(circle at 50% 40%,#24242b,#17171c);border:1px solid #2e2e37}
.pad button{position:absolute;border:0;background:transparent;color:#d4d4d8;font-size:26px;width:33%;height:33%}
.pad button:active,.pad button.down{color:#ff8a3d}
.pad .ok.down{background:#3a3a44}
.keys button.down{background:#2c2c34}
.pad .u{top:0;left:33.5%}.pad .d{bottom:0;left:33.5%}.pad .l{left:0;top:33.5%}.pad .r{right:0;top:33.5%}
.pad .ok{left:28%;top:28%;width:44%;height:44%;border-radius:50%;background:#2c2c34;color:#fff;font-size:18px;font-weight:700;box-shadow:0 6px 20px rgba(0,0,0,.4)}
.keys{display:grid;grid-template-columns:repeat(3,1fr);gap:10px;width:min(86vw,340px);margin:18px auto}
.keys button{height:50px;border-radius:14px;border:1px solid #2e2e37;background:#17171c;color:#f5f5f7;font-size:15px}
.keys button:active{background:#2c2c34}
.tabs{position:fixed;left:0;right:0;bottom:0;display:flex;background:rgba(16,16,20,.92);backdrop-filter:blur(18px);-webkit-backdrop-filter:blur(18px);border-top:1px solid #1d1d23;padding-bottom:env(safe-area-inset-bottom);z-index:6}
.tabs button{flex:1;height:60px;border:0;background:transparent;color:#6e6e78;font-size:12px;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:2px}
.tabs button b{font-size:20px;font-weight:400}
.tabs button.on{color:#ff8a3d}
.toast{position:fixed;left:50%;bottom:calc(92px + env(safe-area-inset-bottom));transform:translateX(-50%);background:rgba(36,36,43,.96);color:#f5f5f7;padding:10px 18px;border-radius:999px;font-size:14px;opacity:0;transition:opacity .2s;pointer-events:none;z-index:9;max-width:86vw;text-align:center}
.toast.on{opacity:1}
.tvin{display:none;margin:10px 0 0;background:#1d1410;border:1px solid #ff8a3d;border-radius:14px;padding:12px}
.tvin.on{display:block}
.tvin .lb{font-size:13px;color:#ff8a3d;margin-bottom:8px}
.tvin .rw{display:flex;gap:8px}
.tvin input{flex:1;min-width:0;height:46px;border-radius:12px;border:1px solid #2e2e37;background:#0f0f13;color:#f5f5f7;padding:0 14px;font-size:17px;outline:none}
.tvin input:focus{border-color:#ff8a3d}
.srv{background:#17171c;border:1px solid #2e2e37;border-radius:16px;padding:16px;margin:8px 0 6px}
.srv h4{margin:0 0 4px;font-size:17px}
.srv p{margin:0 0 12px;color:#a1a1aa;font-size:13px}
.srv label{display:block;font-size:12px;color:#6e6e78;margin:10px 0 4px}
.srv input{width:100%;height:46px;border-radius:12px;border:1px solid #2e2e37;background:#0f0f13;color:#f5f5f7;padding:0 14px;font-size:16px;outline:none}
.srv input:focus{border-color:#ff8a3d}
.srv .btn{width:100%;margin-top:14px}
</style>
</head>
<body>
<div class="top">
  <div class="brand"><div class="logo">Z</div><span>ZY<span class="tv">TV</span></span><span id="st" class="status">连接中…</span></div>
  <div class="tvin" id="tvin">
    <div class="lb" id="tvinl">电视正在输入</div>
    <form class="rw" id="tvinf">
      <input id="tvint" autocomplete="off" autocapitalize="off" autocorrect="off" enterkeyhint="done">
      <button class="btn" type="submit">完成</button>
    </form>
  </div>
  <form class="sbox" id="sf">
    <input id="kw" type="search" placeholder="输入片名，电视同步显示" autocomplete="off" enterkeyhint="search">
    <button class="btn" type="submit">搜索</button>
  </form>
</div>

<div id="v-search" class="view on">
  <div id="srv"></div>
  <div id="quick"></div>
  <div id="res"></div>
</div>
<div id="v-detail" class="view"></div>
<div id="v-recent" class="view"><div id="recent" class="list"></div></div>
<div id="v-remote" class="view">
  <div class="pad">
    <button class="u" data-k="up">▲</button>
    <button class="l" data-k="left">◀</button>
    <button class="ok" data-k="ok">OK</button>
    <button class="r" data-k="right">▶</button>
    <button class="d" data-k="down">▼</button>
  </div>
  <div class="keys">
    <button data-k="back">返回</button>
    <button data-k="playpause">播放 / 暂停</button>
    <button data-k="menu">菜单</button>
  </div>
  <div class="keys" style="grid-template-columns:1fr"><button onclick="showServer(true)">填写服务器地址</button></div>
  <div class="hint">方向键和 OK 会直接作用在电视当前的界面上</div>
</div>

<div class="tabs">
  <button id="t-search" class="on" onclick="tab('search')"><b>⌕</b>搜索</button>
  <button id="t-recent" onclick="tab('recent')"><b>◷</b>最近播放</button>
  <button id="t-remote" onclick="tab('remote')"><b>◎</b>遥控器</button>
</div>
<div id="toast" class="toast"></div>

<script>
var T = new URLSearchParams(location.search).get('t') || '';
var curTab = 'search', inDetail = false, draftTimer = null, lastQuery = '';
function el(id){return document.getElementById(id)}
function esc(s){return String(s==null?'':s).replace(/[&<>"']/g,function(c){return {'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]})}
function img(u){return u ? '/img?t=' + encodeURIComponent(T) + '&u=' + encodeURIComponent(u) : ''}
function toast(msg){var t=el('toast');t.textContent=msg;t.classList.add('on');clearTimeout(toast.h);toast.h=setTimeout(function(){t.classList.remove('on')},2200)}
function api(path, data){
  var body = new URLSearchParams(data || {}); body.set('t', T);
  return fetch(path, {method:'POST', headers:{'Content-Type':'application/x-www-form-urlencoded'}, body: body.toString()})
    .then(function(r){return r.json()})
    .then(function(j){ setOnline(true); if (j && j.ok === false && j.error) toast(j.error); return j })
    .catch(function(e){ setOnline(false); toast('连不上电视：确认手机和电视在同一个 Wi-Fi'); throw e });
}
function setOnline(ok){var s=el('st');s.textContent=ok?'已连接电视':'未连接';s.className='status'+(ok?' ok':'')}
function tab(name){
  curTab = name;
  ['search','recent','remote'].forEach(function(n){el('t-'+n).className = n==name?'on':''});
  el('v-search').className = 'view' + (name=='search' && !inDetail ? ' on' : '');
  el('v-detail').className = 'view' + (name=='search' && inDetail ? ' on' : '');
  el('v-recent').className = 'view' + (name=='recent' ? ' on' : '');
  el('v-remote').className = 'view' + (name=='remote' ? ' on' : '');
  el('sf').style.display = name=='search' ? '' : 'none';
  if (name=='recent') loadRecent();
}
function chips(title, arr, cls){
  if (!arr || !arr.length) return '';
  return '<h3>' + esc(title) + '</h3><div class="chips">' + arr.map(function(w){
    return '<span class="chip ' + (cls||'') + '" data-w="' + esc(w) + '">' + esc(w) + '</span>'}).join('') + '</div>';
}
var srvForced = false, srvUrl = '';
function showServer(force){
  srvForced = !!force; tab('search');
  renderServer({needed: true, url: srvUrl});
  setTimeout(function(){ var i = el('su'); if (i && !i.value) i.focus() }, 50);
}
function renderServer(sv){
  var box = el('srv');
  if (!sv || !(sv.needed || srvForced)) { box.innerHTML = ''; return }
  if (box.innerHTML && document.activeElement && box.contains(document.activeElement)) return;
  srvUrl = sv.url || srvUrl;
  box.innerHTML = '<div class="srv"><h4>连接 LibreTV 服务器</h4><p>在这里填好，电视会自动填入并连接</p>' +
    '<form id="sform"><label>服务器地址</label><input id="su" type="url" inputmode="url" autocapitalize="off" autocorrect="off" placeholder="http://192.168.1.10:8899" value="' + esc(sv.url || '') + '">' +
    '<label>访问密码</label><input id="sp" type="password" placeholder="没设密码可留空">' +
    '<button class="btn" type="submit">连接</button></form></div>';
  el('sform').addEventListener('submit', function(e){
    e.preventDefault();
    var u = el('su').value.trim(); if (!u) { el('su').focus(); return }
    var b = box.querySelector('.btn'); b.textContent = '连接中…'; b.disabled = true;
    api('/api/server', {url: u, pwd: el('sp').value}).then(function(j){
      b.disabled = false; b.textContent = '连接';
      if (j.ok) { toast(j.message || '已连接'); srvForced = false; srvUrl = u; box.innerHTML = ''; refreshState() }
    }).catch(function(){ b.disabled = false; b.textContent = '连接' });
  });
}
function refreshState(){
  return api('/api/state').then(function(st){ renderServer(st.server); renderQuick(st); return st });
}
function renderQuick(st){
  el('quick').innerHTML = chips('最近搜索', st.recent) + chips('热门', st.hot);
  Array.prototype.forEach.call(document.querySelectorAll('#quick .chip'), function(c){
    c.onclick = function(){ el('kw').value = c.getAttribute('data-w'); doSearch() };
  });
}
function renderResults(list, q){
  var box = el('res');
  if (!list) { box.innerHTML = ''; return }
  if (!list.length) { box.innerHTML = '<div class="hint">没找到「' + esc(q) + '」，换个片名试试</div>'; return }
  box.innerHTML = '<h3>「' + esc(q) + '」· ' + list.length + ' 部 · 点一下在电视上打开</h3><div class="grid">' + list.map(function(r){
    return '<div class="card" data-i="' + r.i + '"><div class="ph">' + (r.pic ? '<img loading="lazy" src="' + img(r.pic) + '">' : '') +
      '</div><div class="t">' + esc(r.title) + '</div><div class="m">' + esc(r.meta) + '</div></div>'}).join('') + '</div>';
  Array.prototype.forEach.call(box.querySelectorAll('.card'), function(c){
    c.onclick = function(){ openItem(+c.getAttribute('data-i')) };
  });
}
function doSearch(e){
  if (e) e.preventDefault();
  var kw = el('kw').value.trim();
  if (!kw) { el('kw').focus(); return }
  el('kw').blur(); lastQuery = kw; inDetail = false; tab('search');
  el('res').innerHTML = '<div class="spin"></div><div class="hint">电视正在搜索「' + esc(kw) + '」…</div>';
  api('/api/search', {kw: kw}).then(function(j){ renderResults(j.results || [], kw); if (j.failures) toast(j.failures + ' 个片源没响应') })
    .catch(function(){ el('res').innerHTML = '' });
}
function showDetail(d){
  inDetail = true; tab('search');
  var v = el('v-detail');
  if (!d || d.state == 'error') {
    v.innerHTML = '<a class="back" onclick="closeDetail()">‹ 结果</a><div class="hint">' + esc((d && d.error) || '打开失败') + '</div>';
    return;
  }
  var h = '<a class="back" onclick="closeDetail()">‹ 结果</a><div class="dt"><div class="ph">' + (d.pic ? '<img src="' + img(d.pic) + '">' : '') +
    '</div><div><h2>' + esc(d.title) + '</h2><div class="meta">' + esc(d.meta) + '</div></div></div>';
  if (d.desc) h += '<div class="desc" onclick="this.classList.toggle(\'open\')">' + esc(d.desc) + '</div>';
  if (d.episodes && d.episodes.length) {
    h += '<button class="btn play" onclick="play(-1)">▶ ' + esc(d.playLabel || '在电视上播放') + '</button>';
  }
  if (d.sources && d.sources.length > 1) {
    h += '<h3>来源（片源挂了就换一个）</h3><div class="chips">' + d.sources.map(function(s){
      return '<span class="chip ' + (s.current ? 'on' : '') + '" onclick="switchSrc(' + s.i + ')">' + esc(s.name) + '</span>'}).join('') + '</div>';
  }
  if (d.episodes && d.episodes.length > 1) {
    h += '<h3>选集 · 共 ' + d.episodes.length + ' 集</h3><div class="eps">' + d.episodes.map(function(e){
      return '<div class="ep ' + (e.status || '') + '" onclick="play(' + e.i + ')">' + (e.i + 1) + '</div>'}).join('') + '</div>';
  }
  v.innerHTML = h; window.scrollTo(0, 0);
}
function closeDetail(){ inDetail = false; tab('search') }
function openItem(i){
  inDetail = true; tab('search');
  el('v-detail').innerHTML = '<div class="spin"></div><div class="hint">电视正在打开详情…</div>';
  api('/api/open', {i: i}).then(showDetail).catch(function(){ closeDetail() });
}
function switchSrc(i){
  el('v-detail').innerHTML = '<div class="spin"></div><div class="hint">正在换源…</div>';
  api('/api/source', {i: i}).then(showDetail);
}
function play(ep){
  api('/api/play', {ep: ep}).then(function(j){ if (j.ok) toast(j.message || '已在电视上开始播放') });
}
function loadRecent(){
  var box = el('recent');
  box.innerHTML = '<div class="spin"></div>';
  api('/api/history').then(function(j){
    var items = j.items || [];
    if (!items.length) { box.innerHTML = '<div class="hint">还没有播放记录</div>'; return }
    box.innerHTML = items.map(function(h){
      return '<div class="row" data-i="' + h.i + '"><img src="' + img(h.pic) + '"><div><div class="t">' + esc(h.title) + '</div><div class="m">' + esc(h.sub) + '</div></div><span class="go">▶ 续播</span></div>'}).join('');
    Array.prototype.forEach.call(box.querySelectorAll('.row'), function(r){
      r.onclick = function(){ api('/api/resume', {i: r.getAttribute('data-i')}).then(function(j){ if (j.ok) toast(j.message || '已在电视上续播') }) };
    });
  });
}
el('sf').addEventListener('submit', doSearch);
el('kw').addEventListener('input', function(){
  clearTimeout(draftTimer);
  var v = el('kw').value;
  draftTimer = setTimeout(function(){ api('/api/draft', {text: v}).catch(function(){}) }, 250);
});
// 遥控按键：在 touchstart 就发出去并阻止默认行为 —— 不等 click（没有 300ms 延迟），
// 连点也不会被浏览器当成「双击放大」；鼠标点击走 click 兜底
function sendKey(k){ if (navigator.vibrate) navigator.vibrate(12); api('/api/key', {k: k}).catch(function(){}) }
Array.prototype.forEach.call(document.querySelectorAll('[data-k]'), function(b){
  var touched = 0;
  b.addEventListener('touchstart', function(e){ e.preventDefault(); touched = Date.now(); b.classList.add('down'); sendKey(b.getAttribute('data-k')) }, {passive: false});
  b.addEventListener('touchend', function(e){ e.preventDefault(); b.classList.remove('down') }, {passive: false});
  b.addEventListener('touchcancel', function(){ b.classList.remove('down') });
  b.addEventListener('click', function(){ if (Date.now() - touched > 600) sendKey(b.getAttribute('data-k')) });
});
// iOS Safari 无视 user-scalable=no：手势缩放和双击放大在这里统一拦掉
['gesturestart', 'gesturechange', 'gestureend'].forEach(function(t){
  document.addEventListener(t, function(e){ e.preventDefault() }, {passive: false});
});
// 电视在输入状态（自带键盘开着 / 焦点在输入框）：顶部出现「接管输入」框，
// 打字实时写进电视的输入框，「完成」= 电视上按确认 / 搜索。每 1.5 秒问一次电视状态
var tvinActive = false, tvinLast = '', tvinTimer = null, tvinSending = false;
function pollInput(){
  if (document.hidden) return;
  var body = new URLSearchParams(); body.set('t', T);
  fetch('/api/status', {method: 'POST', headers: {'Content-Type': 'application/x-www-form-urlencoded'}, body: body.toString()})
    .then(function(r){ return r.json() }).then(function(j){
      setOnline(true);
      var inp = j.input || {}, box = el('tvin'), f = el('tvint');
      if (inp.active) {
        el('tvinl').textContent = '电视正在输入：' + (inp.label || '文字');
        var type = inp.password ? 'password' : (inp.url ? 'url' : 'text');
        if (f.type != type) f.type = type;
        // 电视那边内容变了（用遥控器打的），且手机没在打字：同步过来
        if (!tvinActive || (document.activeElement !== f && inp.text !== tvinLast)) f.value = inp.text || '';
        tvinLast = inp.text || '';
        if (!tvinActive) { box.classList.add('on'); f.focus() }
      } else if (tvinActive) {
        box.classList.remove('on'); f.blur();
      }
      tvinActive = !!inp.active;
    }).catch(function(){ setOnline(false) });
}
el('tvint').addEventListener('input', function(){
  clearTimeout(tvinTimer);
  var v = el('tvint').value;
  tvinTimer = setTimeout(function(){ api('/api/input', {text: v, done: '0'}).catch(function(){}) }, 150);
});
el('tvinf').addEventListener('submit', function(e){
  e.preventDefault(); clearTimeout(tvinTimer);
  if (tvinSending) return; tvinSending = true;
  api('/api/input', {text: el('tvint').value, done: '1'}).then(function(j){
    tvinSending = false;
    if (j.ok) { toast('已在电视上确认'); el('tvint').blur(); setTimeout(pollInput, 300) }
  }).catch(function(){ tvinSending = false });
});
setInterval(pollInput, 1500);
pollInput();

// 电视换页（比如进了服务器设置）时，手机这边跟着出现对应的表单
setInterval(function(){ if (!document.hidden && curTab == 'search' && !inDetail) refreshState().catch(function(){}) }, 4000);
api('/api/state').then(function(st){
  renderServer(st.server);
  renderQuick(st);
  if (st.query) { el('kw').value = st.query; lastQuery = st.query }
  if (st.results && st.results.length) renderResults(st.results, st.query || '');
  if (st.detail) showDetail(st.detail);
}).catch(function(){});
</script>
</body>
</html>
"""
}
