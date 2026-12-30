/* 网页话筒：浏览器 → WebRTC DataChannel → 电视混音输出。
   只做一件事：把麦克风 PCM 送到电视，不做点歌、房间、队列。 */
(function () {
  'use strict';

  var $ = function (id) { return document.getElementById(id); };
  var btn = $('micBtn'), titleEl = $('title'), subEl = $('sub'), statEl = $('stat'),
      tvChip = $('tvChip'), meter = $('meter');
  var bars = [].slice.call(meter.children);

  // 用 http 打开时跳到电视的 https 端口（getUserMedia 只认安全上下文）
  (function () {
    if (location.protocol === 'https:') return;
    var port = String(window.__HTTPS_PORT__ || '');
    if (/^[0-9]+$/.test(port)) {
      location.replace('https://' + location.hostname + ':' + port + '/');
    }
  })();

  var ROOM = 'default';
  var cid = (function () {
    var v = null;
    try { v = localStorage.getItem('mictv.cid'); } catch (e) { /* 隐私模式 */ }
    if (!v) {
      v = 'm' + Math.random().toString(36).slice(2, 10);
      try { localStorage.setItem('mictv.cid', v); } catch (e) { /* */ }
    }
    return v;
  })();
  // 电视上显示的就是这个：手机型号，不再拼随机串。
  // iOS 的 UA 不带型号，只能按屏幕逻辑分辨率分组推测；安卓 UA 里直接有型号。
  var deviceName = (function () {
    var ua = navigator.userAgent || '';
    if (/iPad/.test(ua)) return 'iPad';
    if (/iPhone|iPod/.test(ua)) {
      var w = Math.min(screen.width, screen.height);
      var h = Math.max(screen.width, screen.height);
      var models = {
        '320x568': 'iPhone SE',
        '375x667': 'iPhone 8',
        '414x736': 'iPhone 8 Plus',
        '375x812': 'iPhone X',
        '414x896': 'iPhone 11',
        '390x844': 'iPhone 13',
        '428x926': 'iPhone 13 Pro Max',
        '393x852': 'iPhone 15',
        '430x932': 'iPhone 15 Pro Max',
        '402x874': 'iPhone 16 Pro',
        '440x956': 'iPhone 16 Pro Max'
      };
      return models[w + 'x' + h] || 'iPhone';
    }
    if (/Android/i.test(ua)) {
      var m = ua.match(/Android[^;]*;\s*([^;)]+)/);
      var model = m ? m[1].split(' Build')[0].replace(/;\s*wv$/, '').trim() : '';
      if (model && !/^wv$/i.test(model)) return model;
      return '安卓手机';
    }
    return '手机';
  })();

  var S = {
    phase: 'idle',   // idle | starting | running | error
    tv: false, tvKnown: false, sig: 'closed', ctl: false,
    stats: null, interrupted: '', err: '', level: 0,
    paused: false    // 切到后台被主动断开，回到页面要手动重连
  };
  var X = {
    ws: null, pc: null, pcm: null, ctl: null, stream: null, actx: null, src: null, node: null,
    gain: null, wake: null, retry: 0, retryT: null, offerT: null, tvT: null, peak: 0,
    meterT: null, watching: false, epoch: 0, wantWake: false
  };

  // ---------------------------------------------------------------- 渲染

  function render() {
    var live = S.phase === 'running';
    btn.classList.toggle('live', live && !S.interrupted && S.tv && S.ctl);
    btn.classList.toggle('busy', S.phase === 'starting' || (live && (!S.tv || !S.ctl || !!S.interrupted)));
    btn.classList.toggle('error', S.phase === 'error');

    tvChip.classList.toggle('on', live && S.tv);
    tvChip.lastElementChild.textContent = live
      ? (S.tv ? (S.ctl ? '电视已连接' : '正在握手') : (S.tvKnown ? '电视没在线' : '寻找电视'))
      : '未开始';

    if (S.phase === 'error') {
      titleEl.textContent = '连接失败';
      subEl.textContent = S.err || '点一下麦克风重试';
    } else if (S.phase === 'starting') {
      titleEl.textContent = '正在连接电视…';
      subEl.textContent = '允许麦克风权限，马上就好';
    } else if (live) {
      if (S.interrupted) {
        titleEl.textContent = '点一下恢复';
        subEl.textContent = S.interrupted + '，恢复后会自动接着连';
      } else if (!S.tv) {
        titleEl.textContent = S.tvKnown ? '电视没在线' : '正在寻找电视…';
        subEl.textContent = S.tvKnown
          ? '确认电视开着「电视话筒」，手机和电视同一个 Wi-Fi；点圆钮可断开'
          : '连上局域网信令后会自动配对；点圆钮可断开';
      } else if (!S.ctl) {
        titleEl.textContent = '正在建立连接…';
        subEl.textContent = '局域网直连，不需要外网；点圆钮可断开';
      } else if (S.stats && S.stats.state === 'live') {
        titleEl.textContent = '点一下停止连接';
        subEl.textContent = '正在说话 · 音量在电视上用遥控器调';
      } else {
        titleEl.textContent = '点一下停止连接';
        subEl.textContent = '已连接，可以说话了';
      }
    } else {
      titleEl.textContent = S.paused ? '点一下重新连接' : '点一下开始连接';
      subEl.textContent = S.paused
        ? '切到后台时已自动断开，点麦克风重新连上电视'
        : '手机就是话筒，点一下麦克风就连上电视';
    }

    meter.classList.toggle('on', live && !S.interrupted);
    if (!live) {
      statEl.textContent = '未连接';
    } else if (!S.tv || !S.ctl) {
      statEl.textContent = '等待电视…';
    } else if (!S.stats) {
      statEl.textContent = '已连接 · 等待数据';
    } else {
      statEl.textContent = '缓冲 ' + (S.stats.buffer_ms || 0) + ' ms · 延迟 ' + (S.stats.delay_ms || 0) + ' ms';
    }
  }

  // ---------------------------------------------------------------- 电平条

  function startMeter() {
    if (X.meterT) return;
    X.meterT = setInterval(function () {
      var lv = Math.min(1, Math.sqrt(X.peak / 32768));
      X.peak = X.peak * 0.55;
      S.level = lv;
      var lit = Math.round(lv * bars.length);
      for (var i = 0; i < bars.length; i++) {
        var h = i < lit ? (0.35 + 0.65 * (i + 1) / bars.length) : 0.08;
        bars[i].style.transform = 'scaleY(' + h.toFixed(2) + ')';
      }
    }, 90);
  }

  // ---------------------------------------------------------------- 音频采集

  function addWorklet(ctx) {
    if (!ctx.audioWorklet || !window.AudioWorkletNode) return Promise.resolve(false);
    return ctx.audioWorklet.addModule('pcm-worklet.js?v=1').then(function () { return true; });
  }

  function packet(int16, seq) {
    var buf = new ArrayBuffer(8 + int16.length * 2);
    var dv = new DataView(buf);
    dv.setUint32(0, seq >>> 0, true);
    dv.setUint32(4, 48000, true);
    new Int16Array(buf, 8).set(int16);
    return buf;
  }

  function buildGraph(ctx, stream) {
    X.src = ctx.createMediaStreamSource(stream);
    X.gain = ctx.createGain();
    X.gain.gain.value = 0;          // 接 destination 让采集持续跑，但不出声
    X.gain.connect(ctx.destination);
    if (ctx.audioWorklet && window.AudioWorkletNode) {
      X.node = new AudioWorkletNode(ctx, 'pcm-sender', {
        numberOfInputs: 1, numberOfOutputs: 1, channelCount: 1,
        processorOptions: { batch: 256, sampleRate: 48000 }
      });
      X.node.port.onmessage = function (e) { sendPcm(e.data); };
      X.src.connect(X.node);
      X.node.connect(X.gain);
    } else {
      // 老浏览器兜底：4096 帧一次，按 512 帧切包（电视只收 64–1024 帧）
      var seq = 0, carry = new Int16Array(0);
      X.node = ctx.createScriptProcessor(4096, 1, 1);
      X.node.onaudioprocess = function (ev) {
        var data = ev.inputBuffer.getChannelData(0);
        var merged = new Int16Array(carry.length + data.length);
        merged.set(carry, 0);
        for (var i = 0; i < data.length; i++) {
          var s = Math.max(-1, Math.min(1, data[i]));
          merged[carry.length + i] = s < 0 ? s * 32768 : s * 32767;
        }
        var off = 0;
        while (merged.length - off >= 512) {
          var chunk = merged.subarray(off, off + 512);
          seq++;
          sendPcm(packet(chunk, seq));
          off += 512;
        }
        carry = merged.slice(off);
      };
      X.src.connect(X.node);
      X.node.connect(X.gain);
    }
    var track = stream.getAudioTracks()[0];
    if (track) track.onmute = track.onunmute = track.onended = checkInterrupt;
    if (ctx) ctx.onstatechange = checkInterrupt;
  }

  function peakOf(buf) {
    var v = new Int16Array(buf, 8);
    var p = 0;
    for (var i = 0; i < v.length; i++) {
      var a = v[i] < 0 ? -v[i] : v[i];
      if (a > p) p = a;
    }
    if (p > X.peak) X.peak = p;
  }

  function sendPcm(buf) {
    peakOf(buf);
    var dc = X.pcm;
    if (!dc || dc.readyState !== 'open' || S.interrupted || S.phase !== 'running') return;
    if (dc.bufferedAmount > 96 * 1024) return;      // 网络卡顿就丢帧，别越积越多
    try { dc.send(buf); } catch (e) { /* 通道正在关 */ }
  }

  // ---------------------------------------------------------------- 信令 / WebRTC

  function sig(obj) {
    if (X.ws && X.ws.readyState === 1) X.ws.send(JSON.stringify(obj));
  }

  function ctlSend(obj) {
    if (X.ctl && X.ctl.readyState === 'open') X.ctl.send(JSON.stringify(obj));
  }

  function backoff() {
    var wait = Math.min(8000, 400 * Math.pow(2, X.retry));
    X.retry = Math.min(X.retry + 1, 6);
    return wait;
  }

  function connectSignal() {
    clearTimeout(X.retryT);
    var proto = location.protocol === 'https:' ? 'wss' : 'ws';
    var url = proto + '://' + location.host + '/ws/signal?room=' + encodeURIComponent(ROOM) +
      '&role=phone&id=' + encodeURIComponent(cid) + '&name=' + encodeURIComponent(deviceName);
    var ws;
    try { ws = new WebSocket(url); } catch (e) { onSignalDead(); return; }
    X.ws = ws;
    ws.onopen = function () {
      S.sig = 'open';
      S.tvKnown = false;
      X.retry = 0;
      clearTimeout(X.tvT);
      X.tvT = setTimeout(function () {
        if (X.ws === ws && !S.tv) { S.tvKnown = true; render(); }
      }, 1800);
      render();
    };
    ws.onmessage = function (ev) {
      var m;
      try { m = JSON.parse(ev.data); } catch (e) { return; }
      if (m.type === 'peer' && m.role === 'tv') {
        if (m.state === 'join') { S.tv = true; S.tvKnown = true; render(); makeOffer(); }
        else { S.tv = false; S.tvKnown = true; teardownPeer(); render(); }
      } else if (m.type === 'answer' && X.pc) {
        if (m.error) { fail(new Error(m.error === 'full' ? '电视上麦克风已满（最多 4 部）' : '电视端麦克风不可用')); return; }
        if (m.sdp) X.pc.setRemoteDescription({ type: 'answer', sdp: m.sdp }).catch(function (e) { console.error(e); });
      } else if (m.type === 'ice' && X.pc && m.candidate) {
        X.pc.addIceCandidate({ candidate: m.candidate, sdpMid: m.sdpMid, sdpMLineIndex: m.sdpMLineIndex }).catch(function () {});
      }
    };
    ws.onclose = function (ev) {
      if (X.ws !== ws) return;
      X.ws = null;
      S.sig = 'closed';
      S.tv = false;
      S.tvKnown = true;
      teardownPeer();
      render();
      if (S.phase !== 'running') return;
      if (ev.code === 4000 || ev.code === 4001) {
        fail(new Error(ev.code === 4000 ? '这台手机在别处也开着麦，已停止' : '电视上麦克风已满（最多 4 部）'));
        return;
      }
      X.retryT = setTimeout(connectSignal, backoff());
    };
  }

  function onSignalDead() {
    if (S.phase !== 'running') return;
    X.retryT = setTimeout(connectSignal, backoff());
  }

  function teardownPeer() {
    clearTimeout(X.offerT);
    var pc = X.pc;
    X.pc = null; X.pcm = null; X.ctl = null;
    S.ctl = false;
    S.stats = null;
    if (pc) {
      pc.onconnectionstatechange = pc.onicecandidate = null;
      try { pc.close(); } catch (e) { /* */ }
    }
  }

  function makeOffer() {
    if (S.phase !== 'running') return;
    teardownPeer();
    var pc;
    try { pc = new RTCPeerConnection({ iceServers: [] }); } catch (e) { fail(e); return; }
    X.pc = pc;
    pc.onicecandidate = function (e) {
      if (e.candidate && X.pc === pc) {
        sig({ type: 'ice', candidate: e.candidate.candidate, sdpMid: e.candidate.sdpMid, sdpMLineIndex: e.candidate.sdpMLineIndex });
      }
    };
    pc.onconnectionstatechange = function () {
      if (X.pc !== pc) return;
      if (pc.connectionState === 'failed' || pc.connectionState === 'closed') {
        teardownPeer();
        render();
        if (S.tv) setTimeout(function () { if (S.phase === 'running' && S.tv) makeOffer(); }, 900);
      }
    };
    var pcm = pc.createDataChannel('pcm', { ordered: false, maxRetransmits: 0 });
    pcm.binaryType = 'arraybuffer';
    var ctl = pc.createDataChannel('ctl');
    X.pcm = pcm;
    X.ctl = ctl;
    ctl.onopen = function () {
      if (X.pc !== pc) return;
      clearTimeout(X.offerT);
      S.ctl = true;
      ctlSend({ t: 'hello', v: 1, kind: 'web', name: deviceName, frames: 256 });
      if (S.interrupted) ctlSend({ t: 'interrupted', on: true });
      render();
    };
    ctl.onclose = function () { if (X.pc === pc) { S.ctl = false; render(); } };
    ctl.onmessage = function (ev) {
      var m;
      try { m = JSON.parse(ev.data); } catch (e) { return; }
      if (m.t === 'stats') { S.stats = m; render(); }
      else if (m.t === 'hello' && m.error === 'version') fail(new Error('电视端和话筒版本对不上，请更新电视应用'));
    };
    if (X.node && X.node.port) X.node.port.postMessage({ t: 'reset' });
    X.offerT = setTimeout(function () {
      if (X.pc === pc && !S.ctl) { teardownPeer(); if (S.tv) makeOffer(); }
    }, 8000);
    render();
    pc.createOffer().then(function (offer) {
      return pc.setLocalDescription(offer).then(function () { return offer; });
    }).then(function (offer) {
      sig({ type: 'offer', sdp: offer.sdp });
    }).catch(function (e) { fail(e); });
  }

  // ---------------------------------------------------------------- 打断与恢复

  function checkInterrupt() {
    if (S.phase !== 'running') return;
    var t = X.stream && X.stream.getAudioTracks()[0];
    var why = '';
    if (document.visibilityState === 'hidden') why = '页面切到后台';
    else if (!t || t.readyState === 'ended') why = '麦克风被系统收回';
    else if (t.muted) why = '麦克风被别的应用占用';
    else if (X.actx && X.actx.state !== 'running') why = '浏览器暂停了声音';
    if (why === S.interrupted) return;
    S.interrupted = why;
    if (S.ctl) ctlSend({ t: 'interrupted', on: !!why });
    render();
  }

  // iOS 上“切后台再回来自动恢复”十有八九连不上，所以干脆：切后台就彻底断开，
  // 回前台不自动连，等用户点一下麦克风重新走一遍完整流程（授权、信令、WebRTC 都重来）。
  function watchVisibility() {
    if (X.watching) return;
    X.watching = true;
    document.addEventListener('visibilitychange', function () {
      if (document.visibilityState === 'hidden') {
        if (S.phase === 'running' || S.phase === 'starting') {
          stop();
          S.paused = true;
          render();
        }
        return;
      }
      if (S.paused) render();
    });
  }

  // 屏幕常亮：iOS 16.4+ / Chrome 支持 navigator.wakeLock，申请成功就不会自动锁屏
  function requestWake() {
    if (!X.wantWake || !navigator.wakeLock) return;
    if (X.wake && !X.wake.released) return;
    navigator.wakeLock.request('screen').then(function (w) {
      X.wake = w;
      // 系统可能自己收回（切到别的 App、低电量策略），能补就补一次
      w.addEventListener('release', function () {
        if (X.wake === w) X.wake = null;
        if (X.wantWake && S.phase === 'running' && document.visibilityState === 'visible') {
          setTimeout(requestWake, 800);
        }
      });
    }, function () {
      // 不支持或被拒绝：只能用系统设置里的“自动锁定”兜底
    });
  }

  function releaseWake() {
    X.wantWake = false;
    try { if (X.wake) X.wake.release(); } catch (e) { /* */ }
    X.wake = null;
  }

  // ---------------------------------------------------------------- 生命周期

  function closeAudio() {
    try { if (X.node) { X.node.port && (X.node.port.onmessage = null); X.node.onaudioprocess = null; X.node.disconnect(); } } catch (e) { /* */ }
    try { if (X.src) X.src.disconnect(); } catch (e) { /* */ }
    try { if (X.gain) X.gain.disconnect(); } catch (e) { /* */ }
    if (X.stream) {
      X.stream.getTracks().forEach(function (t) { t.onmute = t.onunmute = t.onended = null; t.stop(); });
    }
    if (X.actx) { try { X.actx.close(); } catch (e) { /* */ } }
    X.node = X.src = X.gain = X.stream = X.actx = null;
  }

  function stop() {
    X.epoch++;                       // 让还在 await 的 start() 结果作废
    clearInterval(X.meterT); X.meterT = null;
    clearTimeout(X.retryT); clearTimeout(X.offerT); clearTimeout(X.tvT);
    X.retry = 0;
    X.peak = 0;
    teardownPeer();
    if (X.ws) { var w = X.ws; X.ws = null; w.onclose = null; try { w.close(); } catch (e) { /* */ } }
    releaseWake();
    closeAudio();
    S.phase = 'idle'; S.tv = false; S.tvKnown = false; S.sig = 'closed'; S.ctl = false;
    S.stats = null; S.interrupted = ''; S.err = ''; S.level = 0; S.paused = false;
    for (var i = 0; i < bars.length; i++) bars[i].style.transform = 'scaleY(0.08)';
    render();
  }

  function fail(e) {
    console.error('[mictv]', e);
    var name = e && e.name;
    var msg = (e && e.message) || '打不开麦克风';
    if (name === 'NotAllowedError' || name === 'SecurityError') msg = '没有麦克风权限：在浏览器设置里允许这个网站用麦克风';
    else if (name === 'NotFoundError') msg = '没找到麦克风';
    stop();
    S.phase = 'error';
    S.err = msg;
    render();
  }

  function start() {
    if (S.phase === 'starting' || S.phase === 'running') return;
    clearTimeout(X.retryT);
    var epoch = ++X.epoch;
    S.phase = 'starting'; S.err = ''; S.interrupted = ''; S.paused = false;
    render();
    if (!window.isSecureContext) { fail(new Error('这个页面不是 https，浏览器不让用麦克风')); return; }
    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) { fail(new Error('浏览器不支持麦克风接口，请用 Chrome 或 Safari')); return; }
    if (!window.RTCPeerConnection) { fail(new Error('浏览器不支持 WebRTC，请用 Chrome 或 Safari')); return; }

    var streamP = navigator.mediaDevices.getUserMedia({
      audio: { channelCount: 1, echoCancellation: false, noiseSuppression: false, autoGainControl: false },
      video: false
    });
    var ctx = new AudioContext({ sampleRate: 48000, latencyHint: 0 });
    var ctxP = (function () {
      var resumed = ctx.resume().catch(function () {});
      if (ctx.sampleRate !== 48000) {
        return ctx.close().catch(function () {}).then(function () {
          throw new Error('这台手机录音只能是 ' + ctx.sampleRate + ' Hz，电视只收 48 kHz');
        });
      }
      return addWorklet(ctx).then(function () {
        return Promise.race([resumed, new Promise(function (r) { setTimeout(r, 2500); })]);
      }).then(function () { return ctx; }, function (e) {
        try { ctx.close(); } catch (err) { /* */ }
        throw e;
      });
    })();

    Promise.all([streamP, ctxP]).then(function (res) {
      var stream = res[0], audio = res[1];
      if (epoch !== X.epoch) {          // 期间已经被断开（比如切到后台）
        try { stream.getTracks().forEach(function (t) { t.stop(); }); } catch (e) { /* */ }
        try { audio.close(); } catch (e) { /* */ }
        return;
      }
      X.actx = audio;
      X.stream = stream;
      buildGraph(audio, stream);
      S.phase = 'running';
      S.tv = false;
      watchVisibility();
      X.wantWake = true;
      requestWake();
      startMeter();
      connectSignal();
      checkInterrupt();
      render();
    }).catch(function (e) {
      try { ctx.close(); } catch (err) { /* */ }
      if (epoch !== X.epoch) return;    // 已经断开，别把错误态又画出来
      fail(e);
    });
  }

  // 一个按钮两种状态：未连接 → 连接；已连接 → 断开。
  // 唯一例外是浏览器把声音挂起了：这时点一下必须是“恢复”，否则用户在回来时没法救活声音。
  btn.addEventListener('click', function () {
    if (S.phase === 'starting') return;
    if (S.phase === 'running') {
      if (X.actx && X.actx.state !== 'running' && X.actx.state !== 'closed') {
        X.actx.resume().catch(function () { /* 需要用户再点一下 */ });
        requestWake();
        setTimeout(checkInterrupt, 150);
        return;
      }
      stop();
      return;
    }
    start();
  });

  render();
  if (!window.isSecureContext) {
    titleEl.textContent = '请用电视上的 https 地址打开';
    subEl.textContent = '浏览器只允许 https 页面使用麦克风';
  }
})();
