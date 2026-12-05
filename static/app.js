/* Parakeet FR Workbench — front-end (vanilla JS) */
(() => {
  "use strict";

  const $ = (s) => document.querySelector(s);
  const $$ = (s) => Array.from(document.querySelectorAll(s));

  const S = {
    ws: null,
    ready: false,
    running: false,
    source: null,
    ac: null,
    tap: null,
    resampler: null,
    mediaStream: null,
    pcm: null,
    pcmName: "",
    fileTimer: null,
    fileIdx: 0,
    fileStart: 0,
    player: null,
    finals: [],
    draft: "",
    cfg: {
      model_id: "cohere-2b",
      language_lock: true,
      language: "fr",
      num_threads: 4,
      enable_rolling_preview: true,
      preview_interval_ms: 500,
      min_preview_sec: 0.5,
      vad_threshold: 0.5,
      vad_min_silence_duration: 0.4,
      vad_min_speech_duration: 0.25,
      vad_max_speech_duration: 15,
      context_prompt: "",
      auto_translate: false,
      target_lang: "zh",
      gemini_model: "gemini-2.5-flash",
      context_sentences: 4,
      proxy_url: "",
    },
    wasapi: false,
    modelLoaded: false,
    playerUrl: null,
    lastText: "",
    models: [],
    modelState: "idle",
    lang: { lock: true, language: "fr", effective: "fr", note: "", lock_supported: true, supported: [] },
    tr: { auto: false, target_lang: "zh", target_choices: {}, model: "gemini-2.5-flash", model_choices: [], context_sentences: 4, proxy_url: "", effective_proxy: "", proxy_source: "", key: {}, api_base: "" },
    prompt: { text: "", support: "none", note: "", model_id: "", hotwords: "", hotwords_count: 0, hotword_note: "" },
    trById: {},
  };

  const MODEL_SHORT = {
    "cohere-2b": "Cohere 2B",
    "whisper-turbo": "Whisper Turbo",
    "parakeet-0.6b": "Parakeet 0.6B",
    "qwen3-asr-1.7b": "Qwen3-ASR",
  };
  const LANG_LABEL = {
    fr: "法语", en: "英语", zh: "中文", de: "德语", es: "西班牙语", it: "意大利语", pt: "葡萄牙语",
    nl: "荷兰语", pl: "波兰语", el: "希腊语", ja: "日语", ko: "韩语", vi: "越南语", ar: "阿拉伯语",
  };

  /* ------------------------------------------------------------------ ws */
  function wsUrl() {
    const proto = location.protocol === "https:" ? "wss" : "ws";
    return `${proto}://${location.host}/ws/transcribe`;
  }

  function setWsPill(ok, text) {
    const el = $("#pill-ws");
    el.className = "pill " + (ok ? "good" : "bad");
    el.innerHTML = `<i class="dot"></i>${text}`;
  }

  function connect() {
    const ws = new WebSocket(wsUrl());
    ws.binaryType = "arraybuffer";
    S.ws = ws;

    ws.onopen = () => setWsPill(true, "WS 已连接");
    ws.onclose = () => {
      S.ready = false;
      setWsPill(false, "WS 断开");
      setTimeout(connect, 1500);
    };
    ws.onerror = () => setWsPill(false, "WS 错误");
    ws.onmessage = (ev) => {
      let m;
      try {
        m = JSON.parse(ev.data);
      } catch {
        return;
      }
      handle(m);
    };
  }

  function send(obj) {
    if (S.ws && S.ws.readyState === 1) S.ws.send(JSON.stringify(obj));
  }

  function handle(m) {
    switch (m.type) {
      case "ready":
        S.ready = true;
        S.cfg = Object.assign(S.cfg, m.config || {});
        S.wasapi = !!(m.wasapi && m.wasapi.available);
        S.modelLoaded = !!m.model_loaded;
        S.modelState = m.model_state || (m.model_loaded ? "ready" : "loading");
        if (m.models) S.models = m.models;
        if (m.language) S.lang = m.language;
        if (m.translate) S.tr = m.translate;
        if (m.prompt) S.prompt = m.prompt;
        if (m.model_id) S.cfg.model_id = m.model_id;
        setModelPill(m.model_loaded, m.num_threads);
        renderModels();
        renderLanguage();
        syncUiFromCfg();
        refreshWasapi();
        break;
      case "model_state":
        S.modelLoaded = !!m.loaded;
        S.modelState = m.model_state || (m.loaded ? "ready" : "loading");
        if (m.model_id) S.cfg.model_id = m.model_id;
        if (m.num_threads) S.cfg.num_threads = m.num_threads;
        setModelPill(m.loaded, m.num_threads);
        setLangPill();
        renderModels();
        if (m.rss_mb) setMem(m.rss_mb, m.peak_mb);
        break;
      case "partial":
        S.draft = m.text || "";
        renderDraft();
        setMs(m.ms);
        setRtf(m.rtf);
        break;
      case "final":
        S.draft = "";
        renderDraft();
        if (m.text && m.text.trim()) addFinal(m);
        setMs(m.ms);
        setRtf(m.rtf);
        if (m.rss_mb) setMem(m.rss_mb, m.peak_mb);
        break;
      case "vad":
        setVad(m.speaking);
        break;
      case "status":
        setMem(m.rss_mb, m.peak_mb);
        if (m.model_state) {
          S.modelState = m.model_state;
          S.modelLoaded = m.model_state === "ready";
          setModelPill(S.modelLoaded, m.num_threads);
        }
        break;
      case "config":
        S.cfg = Object.assign(S.cfg, m.config || {});
        S.modelLoaded = !!m.model_loaded;
        S.modelState = m.model_state || (m.model_loaded ? "ready" : "loading");
        if (m.models) S.models = m.models;
        if (m.language) S.lang = m.language;
        if (m.translate) S.tr = m.translate;
        if (m.prompt) S.prompt = m.prompt;
        setModelPill(m.model_loaded, m.num_threads);
        setLangPill();
        renderModels();
        renderLanguage();
        syncUiFromCfg();
        break;
      case "prompt":
        if (m.prompt) S.prompt = m.prompt;
        if (m.config) S.cfg = Object.assign(S.cfg, m.config);
        if (m.model && m.model.loaded != null) {
          S.modelLoaded = !!m.model.loaded;
          S.modelState = m.model.model_state || S.modelState;
        }
        renderPrompt();
        break;
      case "translation_pending":
        setTranslation(m.id, { ok: null, pending: true });
        break;
      case "translation":
        setTranslation(m.id, m);
        break;
      case "wasapi":
        if (m.state === "running") toast(`后端 WASAPI 内录已启动（设备 ${m.device}）`);
        else toast("后端 WASAPI 内录已停止");
        break;
      case "flushed":
        toast("已强制定稿");
        break;
      case "reset":
        S.draft = "";
        renderDraft();
        break;
      case "error":
        toast("错误：" + m.message, true);
        break;
    }
  }

  /* ------------------------------------------------------------------ ui */
  function setModelPill(loaded, threads) {
    const el = $("#pill-model");
    const short = MODEL_SHORT[S.cfg.model_id] || S.cfg.model_id || "模型";
    el.className = "pill " + (loaded ? "good" : "bad");
    el.innerHTML = `<i class="dot"></i>${loaded ? short + " 就绪" : short + " 加载中…"}`;
    $("#pill-threads").textContent = `${threads || S.cfg.num_threads} 线程`;
  }

  function setLangPill() {
    const el = $("#pill-lang");
    const l = S.lang || {};
    const label = l.lock_supported === false ? "自动检测" : l.lock ? `${l.language} 锁定` : "自动检测";
    el.className = "pill " + (l.lock_supported === false ? "warn" : l.lock ? "good" : "");
    el.innerHTML = `<i class="dot"></i>语言：${label}`;
  }

  const MODEL_HINTS = {
    "cohere-2b": "Cohere Transcribe 2B（INT8）· 14 语种 · 最强法语，必须指定语言",
    "whisper-turbo": "Whisper Large-v3-Turbo（INT8）· 稳健多语，可锁定或自动检测",
    "parakeet-0.6b": "Parakeet TDT 0.6B v3（INT8）· 极速轻量，原生自动检测 25 种欧语",
  };

  function renderModels() {
    const box = $("#model-list");
    if (!box) return;
    const list = S.models && S.models.length ? S.models : [
      { id: "cohere-2b", label: "Cohere Transcribe 2B INT8", short: "Cohere 2B", approx: "~2.7 GB", note: "14 语种 · 最强法语", available: true },
      { id: "whisper-turbo", label: "Whisper Large-v3-Turbo INT8", short: "Whisper Turbo", approx: "~1.1 GB", note: "99 语种 · 稳健", available: true },
      { id: "parakeet-0.6b", label: "NeMo Parakeet TDT 0.6B v3 INT8", short: "Parakeet 0.6B", approx: "~0.65 GB", note: "25 语种自动检测", available: true },
    ];
    box.innerHTML = list
      .map((m) => {
        const active = m.active || m.id === S.cfg.model_id;
        const loading = active && S.modelState === "loading";
        const cls = ["model-card", active ? "active" : "", loading ? "loading" : "", m.available === false ? "missing" : ""]
          .filter(Boolean)
          .join(" ");
        return `<button class="${cls}" data-model="${m.id}" ${m.available === false ? "disabled" : ""}>
          <span class="mc-top"><b>${m.short || m.label}</b><em>${loading ? "加载中…" : m.approx || ""}</em></span>
          <span class="mc-note">${m.note || ""}${m.available === false ? " · 未下载" : ""}</span>
        </button>`;
      })
      .join("");
    const active = list.find((m) => m.id === S.cfg.model_id) || list[0];
    $("#model-state-hint").textContent =
      S.modelState === "loading" ? "加载中…" : S.modelState === "error" ? "加载失败" : active ? active.approx : "";
  }

  function renderLanguage() {
    const l = S.lang || {};
    $("#chk-langlock").checked = l.lock_supported === false ? true : !!l.lock;
    $("#lang-select").value = l.language || "fr";
    $$("#lang-quick .chip").forEach((c) => c.classList.toggle("active", c.dataset.lang === (l.language || "fr")));
    const badge = $("#lang-badge");
    if (l.lock_supported === false) {
      badge.textContent = `当前模型不支持锁定语言（自动检测）`;
      badge.className = "lang-badge warn";
    } else if (l.lock) {
      badge.textContent = `当前限制：${LANG_LABEL[l.language] || l.language} ${l.language} · 严格限制输出`;
      badge.className = "lang-badge";
    } else {
      badge.textContent = `未限制输出语言 · 自动检测`;
      badge.className = "lang-badge off";
    }
    $("#lang-note").textContent = l.note || MODEL_HINTS[S.cfg.model_id] || "";
    const lockEl = $("#chk-langlock");
    lockEl.disabled = l.lock_supported === false;
    setLangPill();
  }

  function switchModel(id) {
    if (id === S.cfg.model_id && S.modelState === "ready") return;
    S.cfg.model_id = id;
    S.modelState = "loading";
    renderModels();
    setModelPill(false, S.cfg.num_threads);
    toast(`切换到 ${MODEL_SHORT[id] || id}，模型加载中…`);
    applyConfig({ model_id: id }, true);
  }

  function setLanguage(lang) {
    S.cfg.language = lang;
    S.lang.language = lang;
    renderLanguage();
    applyConfig({ language: lang }, true);
  }

  function setLangLock(on) {
    S.cfg.language_lock = on;
    S.lang.lock = on;
    renderLanguage();
    applyConfig({ language_lock: on }, true);
  }

  function setMs(ms) {
    $("#m-ms").textContent = ms == null ? "— ms" : `${Math.round(ms)} ms`;
  }

  function setRtf(rtf) {
    const el = $("#m-rtf");
    if (rtf == null || !isFinite(rtf)) {
      el.textContent = "—";
      el.style.color = "";
      return;
    }
    el.textContent = rtf.toFixed(2);
    el.style.color = rtf < 0.6 ? "var(--ok)" : rtf < 1 ? "var(--warn)" : "var(--danger)";
  }

  function setMem(rss, peak) {
    $("#m-mem").textContent = `${rss ?? "—"} / ${peak ?? "—"} MB`;
    $("#pill-mem").textContent = `${rss ?? "—"} MB`;
  }

  function setVad(speaking) {
    const el = $("#m-vad");
    el.className = "vad-state" + (speaking ? " speaking" : "");
    el.innerHTML = `<i class="dot"></i>${speaking ? "说话中" : "静音"}`;
  }

  let levelRaf = 0;
  let levelVal = 0;
  function updateLevel(f32) {
    let sum = 0;
    for (let i = 0; i < f32.length; i++) sum += f32[i] * f32[i];
    const rms = Math.sqrt(sum / Math.max(1, f32.length));
    const db = 20 * Math.log10(Math.max(rms, 1e-6));
    levelVal = Math.max(levelVal * 0.55, db);
    if (levelRaf) return;
    levelRaf = requestAnimationFrame(() => {
      levelRaf = 0;
      const dbNow = levelVal;
      levelVal = 0;
      const pct = Math.max(0, Math.min(100, ((dbNow + 62) / 62) * 100));
      $("#meter-fill").style.width = pct.toFixed(1) + "%";
      $("#m-db").textContent = dbNow <= -61 ? "-∞ dBFS" : dbNow.toFixed(1) + " dBFS";
    });
  }

  function toast(msg, bad) {
    const box = document.getElementById("toast-box");
    const el = document.createElement("div");
    el.className = "toast" + (bad ? " bad" : "");
    el.textContent = msg;
    box.appendChild(el);
    setTimeout(() => el.remove(), 4200);
  }

  /* -------------------------------------------------------------- resampler */
  class Resampler {
    constructor(inRate, outRate) {
      this.ratio = inRate / outRate;
      this.pending = new Float32Array(0);
      this.pos = 0;
    }
    process(input) {
      if (!input || !input.length) return new Float32Array(0);
      const data = new Float32Array(this.pending.length + input.length);
      data.set(this.pending, 0);
      data.set(input, this.pending.length);
      const cap = Math.ceil(data.length / this.ratio) + 2;
      const out = new Float32Array(cap);
      let o = 0;
      let pos = this.pos;
      while (pos + 1 < data.length) {
        const i0 = Math.floor(pos);
        const f = pos - i0;
        out[o++] = data[i0] * (1 - f) + data[i0 + 1] * f;
        pos += this.ratio;
      }
      const consumed = Math.min(Math.floor(pos), data.length);
      this.pending = data.slice(consumed);
      this.pos = pos - consumed;
      return out.subarray(0, o);
    }
  }

  const WORKLET_SRC = `
class ParakeetTap extends AudioWorkletProcessor {
  constructor() { super(); this.size = 4096; this.buf = new Float32Array(this.size); this.n = 0; }
  process(inputs) {
    const ch = inputs[0] && inputs[0][0];
    if (!ch) return true;
    for (let i = 0; i < ch.length; i++) {
      this.buf[this.n++] = ch[i];
      if (this.n === this.size) { this.port.postMessage(this.buf.slice(0)); this.n = 0; }
    }
    return true;
  }
}
registerProcessor('parakeet-tap', ParakeetTap);
`;

  /* --------------------------------------------------------------- pcm out */
  function pushPcm16k(f32) {
    if (!f32 || !f32.length) return;
    updateLevel(f32);
    if (!S.ws || S.ws.readyState !== 1) return;
    const n = f32.length;
    const i16 = new Int16Array(n);
    for (let i = 0; i < n; i++) {
      let v = f32[i];
      v = v < -1 ? -1 : v > 1 ? 1 : v;
      i16[i] = v < 0 ? v * 0x8000 : v * 0x7fff;
    }
    S.ws.send(i16.buffer);
  }

  async function attachStream(stream) {
    stopAudioGraph();
    const ac = new AudioContext({ latencyHint: "interactive" });
    await ac.resume();
    const src = ac.createMediaStreamSource(stream);
    let node = null;
    try {
      const url = URL.createObjectURL(new Blob([WORKLET_SRC], { type: "application/javascript" }));
      await ac.audioWorklet.addModule(url);
      node = new AudioWorkletNode(ac, "parakeet-tap");
      const rs = new Resampler(ac.sampleRate, 16000);
      node.port.onmessage = (e) => pushPcm16k(rs.process(e.data));
      src.connect(node);
      const mute = ac.createGain();
      mute.gain.value = 0;
      node.connect(mute);
      mute.connect(ac.destination);
    } catch (err) {
      console.warn("AudioWorklet 不可用，回退 ScriptProcessor", err);
      node = ac.createScriptProcessor(4096, 1, 1);
      const rs = new Resampler(ac.sampleRate, 16000);
      node.onaudioprocess = (ev) => pushPcm16k(rs.process(ev.inputBuffer.getChannelData(0)));
      src.connect(node);
      node.connect(ac.destination);
    }
    S.ac = ac;
    S.tap = node;
  }

  function stopAudioGraph() {
    if (S.tap) {
      try {
        S.tap.disconnect();
      } catch {}
      S.tap = null;
    }
    if (S.ac) {
      try {
        S.ac.close();
      } catch {}
      S.ac = null;
    }
  }

  async function listDevices() {
    try {
      const devs = await navigator.mediaDevices.enumerateDevices();
      const sel = $("#mic-device");
      const cur = sel.value;
      sel.innerHTML = '<option value="">默认麦克风</option>';
      devs
        .filter((d) => d.kind === "audioinput")
        .forEach((d, i) => {
          const o = document.createElement("option");
          o.value = d.deviceId;
          o.textContent = d.label || `音频输入 ${i + 1}`;
          sel.appendChild(o);
        });
      if (cur) sel.value = cur;
    } catch {}
  }

  /* ------------------------------------------------------------ transports */
  async function startMic() {
    try {
      const devId = $("#mic-device").value;
      const constraints = {
        audio: {
          deviceId: devId ? { exact: devId } : undefined,
          echoCancellation: false,
          noiseSuppression: false,
          autoGainControl: false,
          channelCount: 1,
        },
      };
      const stream = await navigator.mediaDevices.getUserMedia(constraints);
      S.mediaStream = stream;
      await attachStream(stream);
      S.running = true;
      S.source = "mic";
      setRunningUi(true, "mic");
      send({ type: "reset" });
      toast("麦克风采集已开始");
    } catch (err) {
      toast("麦克风启动失败：" + err.message, true);
    }
  }

  async function startSystem() {
    try {
      const stream = await navigator.mediaDevices.getDisplayMedia({
        video: true,
        audio: { echoCancellation: false, noiseSuppression: false, autoGainControl: false },
      });
      if (!stream.getAudioTracks().length) {
        stream.getTracks().forEach((t) => t.stop());
        toast("未捕获到音频轨道：请在共享弹窗中勾选「分享音频 / 分享标签页音频」", true);
        return;
      }
      $("#sysvideo").srcObject = new MediaStream(stream.getVideoTracks());
      S.mediaStream = stream;
      await attachStream(stream);
      S.running = true;
      S.source = "system";
      setRunningUi(true, "system");
      send({ type: "reset" });
      toast("系统/标签页声音采集中");
    } catch (err) {
      toast("系统内录启动失败：" + err.message, true);
    }
  }

  function stopAll() {
    S.running = false;
    if (S.mediaStream) {
      S.mediaStream.getTracks().forEach((t) => t.stop());
      S.mediaStream = null;
    }
    if (S.player) {
      try {
        S.player.pause();
      } catch {}
    }
    if (S.fileTimer) {
      cancelAnimationFrame(S.fileTimer);
      S.fileTimer = null;
    }
    stopAudioGraph();
    send({ type: "flush" });
    send({ type: "wasapi_stop" });
    setRunningUi(false);
    setVad(false);
  }

  async function loadSample() {
    try {
      const resp = await fetch("/api/sample/french_demo.wav");
      if (!resp.ok) throw new Error("示例音频缺失");
      const buf = await resp.arrayBuffer();
      await loadAudioBuffer(buf, "french_demo.wav");
    } catch (err) {
      toast("加载示例失败：" + err.message, true);
    }
  }

  async function loadAudioBuffer(arrayBuf, name) {
    const ctx = new AudioContext({ sampleRate: 16000 });
    try {
      const audioBuf = await ctx.decodeAudioData(arrayBuf.slice(0));
      const n = audioBuf.length;
      const chs = audioBuf.numberOfChannels;
      const mono = new Float32Array(n);
      for (let c = 0; c < chs; c++) {
        const d = audioBuf.getChannelData(c);
        for (let i = 0; i < n; i++) mono[i] += d[i] / chs;
      }
      S.pcm = mono;
      S.pcmName = name;
      S.fileIdx = 0;
      if (S.playerUrl) {
        try {
          URL.revokeObjectURL(S.playerUrl);
        } catch {}
      }
      S.playerUrl = URL.createObjectURL(new Blob([arrayBuf]));
      S.player.src = S.playerUrl;
      const dur = n / 16000;
      $("#file-info").textContent = `${name} · ${dur.toFixed(2)} s · 16 kHz mono · ${n.toLocaleString()} frames`;
      ["#btn-file-play", "#btn-file-fast"].forEach((id) => ($(id).disabled = false));
      toast(`已加载 ${name}（${dur.toFixed(1)} 秒）`);
    } catch (err) {
      toast("音频解码失败：" + err.message, true);
    } finally {
      try {
        await ctx.close();
      } catch {}
    }
  }

  function playFile(fast) {
    if (!S.pcm) return;
    S.running = true;
    S.source = "file";
    S.fileIdx = 0;
    send({ type: "reset" });
    setRunningUi(true, "file");
    const total = S.pcm.length;
    const chunk = fast ? 16000 : 1600;
    const start = performance.now();
    let sentChunks = 0;

    if (!fast && $("#chk-playback").checked && S.player) {
      S.player.currentTime = 0;
      S.player.play().catch(() => {});
    }

    const tick = () => {
      if (!S.running) return;
      if (fast) {
        if (S.fileIdx >= total) return finishFile();
        pushPcm16k(S.pcm.subarray(S.fileIdx, Math.min(total, S.fileIdx + chunk)));
        S.fileIdx += chunk;
        S.fileTimer = requestAnimationFrame(tick);
        return;
      }
      const due = Math.floor((performance.now() - start) / 100) + 1;
      let guard = 0;
      while (sentChunks < due && S.fileIdx < total && guard++ < 20) {
        pushPcm16k(S.pcm.subarray(S.fileIdx, Math.min(total, S.fileIdx + chunk)));
        S.fileIdx += chunk;
        sentChunks++;
      }
      const prog = Math.min(1, S.fileIdx / total);
      $("#file-info").textContent = `${S.pcmName} · 回放中 ${(prog * 100).toFixed(0)}% · ${(S.fileIdx / 16000).toFixed(1)} / ${(total / 16000).toFixed(1)} s`;
      if (S.fileIdx >= total) return finishFile();
      S.fileTimer = requestAnimationFrame(tick);
    };
    tick();
  }

  function finishFile() {
    S.running = false;
    if (S.fileTimer) {
      cancelAnimationFrame(S.fileTimer);
      S.fileTimer = null;
    }
    send({ type: "flush" });
    setRunningUi(false);
    toast("文件流式推送完成，已请求定稿");
  }

  /* ---------------------------------------------------------------- wasapi */
  async function refreshWasapi() {
    const sel = $("#wasapi-device");
    const hint = $("#wasapi-hint");
    try {
      const r = await fetch("/api/wasapi/devices");
      const j = await r.json();
      if (!j.available) {
        sel.innerHTML = '<option value="">后端 WASAPI 不可用</option>';
        sel.disabled = true;
        $("#btn-wasapi-start").disabled = true;
        hint.textContent = "后端 WASAPI 不可用：" + (j.error || "未知原因") + "（仍可使用浏览器内录）";
        return;
      }
      sel.disabled = false;
      sel.innerHTML = "";
      (j.devices || []).forEach((d) => {
        const o = document.createElement("option");
        o.value = d.index;
        o.textContent = `${d.name}${d.default ? "（系统默认输出）" : ""} · ${d.channels}ch · ${d.sample_rate} Hz`;
        if (d.default) o.selected = true;
        sel.appendChild(o);
      });
      if (!j.devices || !j.devices.length) {
        sel.innerHTML = '<option value="">未发现 Loopback 设备</option>';
        $("#btn-wasapi-start").disabled = true;
        hint.textContent = "pyaudiowpatch 已安装，但未枚举到 WASAPI Loopback 设备。";
        return;
      }
      $("#btn-wasapi-start").disabled = false;
      hint.textContent = `后端 WASAPI 可用，已发现 ${j.devices.length} 个 Loopback 设备；请选择当前正在播放声音的设备（空闲端点不会产生音频包）。`;
    } catch (err) {
      hint.textContent = "WASAPI 设备查询失败：" + err.message;
    }
  }

  /* ---------------------------------------------------------------- render */
  function addFinal(m) {
    S.finals.push(m);
    const empty = $("#empty-state");
    if (empty) empty.remove();
    const wrap = document.createElement("div");
    wrap.className = "fin";
    wrap.dataset.id = m.id || "";
    const rtf = m.rtf;
    const cls = rtf < 0.6 ? "rtf-good" : rtf < 1 ? "rtf-mid" : "rtf-bad";
    wrap.innerHTML = `
      <div class="fin-meta">
        <span class="t">${fmtClock(m.start)} → ${fmtClock(m.end)}</span>
        <span class="tag model">${MODEL_SHORT[m.model_id] || m.model_id || S.cfg.model_id} · ${m.language || "auto"}</span>
        <span class="tag">${m.dur.toFixed(2)} s</span>
        <span class="tag">${Math.round(m.ms)} ms</span>
        <span class="tag ${cls}">RTF ${rtf.toFixed(2)}</span>
      </div>
      <p class="fin-src"></p>
      <div class="fin-tr" data-tr></div>`;
    wrap.querySelector(".fin-src").textContent = m.text;
    if (m.id) {
      wrap.querySelector(".fin-tr").innerHTML = m.auto_translate
        ? '<span class="tr-loading">翻译中…</span>'
        : '<button class="btn tiny ghost" data-retry="1">翻译</button>';
    }
    $("#finals").appendChild(wrap);
    $("#finals").scrollTop = $("#finals").scrollHeight;
    $("#final-count").textContent = S.finals.length;
  }

  function finWrap(id) {
    return $(`#finals .fin[data-id="${id}"]`);
  }

  function setTranslation(id, m) {
    if (!id) return;
    S.trById[id] = m;
    const wrap = finWrap(id);
    if (!wrap) return;
    const box = wrap.querySelector("[data-tr]");
    if (!box) return;
    if (m.pending) {
      box.innerHTML = '<span class="tr-loading">翻译中…</span>';
      return;
    }
    if (!m.ok) {
      box.innerHTML = `<span class="tr-err">翻译失败：${escapeHtml(m.error || "未知错误")}</span>
        <button class="btn tiny ghost" data-retry="1">重试</button>`;
      return;
    }
    const changed = m.changed && m.corrected_source;
    box.innerHTML = `
      <div class="tr-line"><span class="tr-tag">${escapeHtml(m.model || "Gemini")} · ${escapeHtml(m.target || S.cfg.target_lang)} · ${Math.round(m.ms || 0)} ms</span>
        <span class="tr-text"></span></div>
      ${changed ? '<details class="tr-diff"><summary>云端纠错后的原文</summary><p></p></details>' : ""}`;
    box.querySelector(".tr-text").textContent = m.translation || "";
    if (changed) box.querySelector(".tr-diff p").textContent = m.corrected_source;
  }

  function escapeHtml(s) {
    return String(s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
  }

  function requestTranslation(id, text) {
    const item = S.finals.find((f) => f.id === id);
    send({ type: "translate", id, text: text || (item ? item.text : "") });
    setTranslation(id, { pending: true });
  }

  function renderPrompt() {
    const p = S.prompt || {};
    const ta = $("#prompt-text");
    if (ta && document.activeElement !== ta) ta.value = p.text || "";
    $("#prompt-support").textContent =
      p.support === "full" ? "本地生效" : p.support === "partial" ? "尝试本地生效" : "仅用于云端纠错";
    const hint = $("#prompt-hint");
    const bits = [p.note || "—"];
    if (p.hotwords) bits.push(`已生效热词 ${p.hotwords_count} 个：${p.hotwords}`);
    if (p.hotword_note) bits.push(p.hotword_note);
    hint.textContent = bits.join(" · ");
    hint.className = "hint" + (p.support === "none" ? " warn" : "");
  }

  function renderTranslate() {
    const t = S.tr || {};
    $("#chk-autotr").checked = !!t.auto;
    const sel = $("#tr-target");
    const choices = t.target_choices || {};
    sel.innerHTML = Object.keys(choices).length
      ? Object.entries(choices).map(([k, v]) => `<option value="${k}">${v}（${k}）</option>`).join("")
      : '<option value="zh">简体中文</option>';
    sel.value = t.target_lang || "zh";
    const dl = $("#tr-models");
    dl.innerHTML = (t.model_choices || []).map((m) => `<option value="${m}"></option>`).join("");
    const modelEl = $("#tr-model");
    if (document.activeElement !== modelEl) modelEl.value = t.model || "gemini-2.5-flash";
    $("#rng-ctx").value = t.context_sentences ?? 4;
    $("#v-ctx").textContent = t.context_sentences ?? 4;
    const proxyEl = $("#tr-proxy");
    if (document.activeElement !== proxyEl) proxyEl.value = t.proxy_url || "";
    const key = t.key || {};
    $("#tr-key-hint").textContent = key.has_key ? `Key 已配置 · ${key.masked}` : "未配置 Key";
    $("#tr-key-hint").className = "hint" + (key.has_key ? "" : " warn");
    $("#tr-key-status").textContent = key.has_key ? `${key.masked}（${key.source}）` : "未配置";
    $("#tr-hint").textContent =
      `代理：${t.proxy_source || "直连"}${t.effective_proxy ? " · " + t.effective_proxy : ""} · 端点 ${t.api_base || "—"}`;
    $$('input[type="range"]').forEach(paintRange);
  }

  function renderDraft() {
    const el = $("#draft");
    el.textContent = S.draft || "（等待语音…）";
    el.className = "draft" + (S.draft ? " live" : "");
  }

  function fmtClock(sec) {
    if (sec == null || !isFinite(sec)) return "00:00";
    const m = Math.floor(sec / 60);
    const s = Math.floor(sec % 60);
    return `${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}`;
  }

  function fmtSrt(sec) {
    const ms = Math.max(0, Math.round(sec * 1000));
    const h = Math.floor(ms / 3600000);
    const m = Math.floor((ms % 3600000) / 60000);
    const s = Math.floor((ms % 60000) / 1000);
    const r = ms % 1000;
    return `${String(h).padStart(2, "0")}:${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")},${String(r).padStart(3, "0")}`;
  }

  function setRunningUi(running, src) {
    ["#btn-stop", "#btn-sys-stop", "#btn-file-stop", "#btn-wasapi-stop"].forEach((id) => ($(id).disabled = !running));
    ["#btn-mic-start", "#btn-sys-start", "#btn-file-play", "#btn-file-fast", "#btn-wasapi-start"].forEach(
      (id) => ($(id).disabled = running)
    );
  }

  /* ---------------------------------------------------------------- export */
  function download(name, text, mime) {
    const blob = new Blob([text], { type: mime || "text/plain;charset=utf-8" });
    const a = document.createElement("a");
    a.href = URL.createObjectURL(blob);
    a.download = name;
    a.click();
    setTimeout(() => URL.revokeObjectURL(a.href), 2000);
  }

  function plainText() {
    return S.finals.map((f) => f.text).join("\n");
  }

  function srtText() {
    return S.finals
      .map((f, i) => `${i + 1}\n${fmtSrt(f.start)} --> ${fmtSrt(f.end)}\n${f.text}\n`)
      .join("\n");
  }

  function trOf(id) {
    const t = S.trById[id];
    return t && t.ok && t.translation ? t.translation : "";
  }

  function plainTextBi() {
    return S.finals
      .map((f) => {
        const t = trOf(f.id);
        return t ? `${f.text}\n${t}` : f.text;
      })
      .join("\n\n");
  }

  function srtTextBi() {
    return S.finals
      .map((f, i) => {
        const t = trOf(f.id);
        return `${i + 1}\n${fmtSrt(f.start)} --> ${fmtSrt(f.end)}\n${f.text}${t ? "\n" + t : ""}\n`;
      })
      .join("\n");
  }

  /* ---------------------------------------------------------------- config */
  let cfgTimer = null;
  function applyConfig(patch, immediate) {
    Object.assign(S.cfg, patch);
    if (immediate) {
      send({ type: "config", ...S.cfg });
      return;
    }
    clearTimeout(cfgTimer);
    cfgTimer = setTimeout(() => send({ type: "config", ...S.cfg }), 220);
  }

  function syncUiFromCfg() {
    $$("#thread-tabs .seg").forEach((b) => b.classList.toggle("active", +b.dataset.th === S.cfg.num_threads));
    $("#chk-preview").checked = !!S.cfg.enable_rolling_preview;
    $("#rng-interval").value = S.cfg.preview_interval_ms;
    $("#v-interval").textContent = S.cfg.preview_interval_ms;
    $("#rng-minprev").value = S.cfg.min_preview_sec;
    $("#v-minprev").textContent = Number(S.cfg.min_preview_sec).toFixed(1);
    $("#rng-th").value = S.cfg.vad_threshold;
    $("#v-th").textContent = Number(S.cfg.vad_threshold).toFixed(2);
    $("#rng-sil").value = S.cfg.vad_min_silence_duration;
    $("#v-sil").textContent = Number(S.cfg.vad_min_silence_duration).toFixed(2);
    $("#rng-max").value = S.cfg.vad_max_speech_duration;
    $("#v-max").textContent = Math.round(S.cfg.vad_max_speech_duration);
    $$('input[type="range"]').forEach(paintRange);
    renderModels();
    renderLanguage();
    renderPrompt();
    renderTranslate();
  }

  function paintRange(el) {
    const min = +el.min;
    const max = +el.max;
    const p = ((+el.value - min) / (max - min)) * 100;
    el.style.setProperty("--p", p + "%");
  }

  /* ------------------------------------------------------------------ boot */
  function bind() {
    // model cards
    $("#model-list").addEventListener("click", (e) => {
      const btn = e.target.closest("[data-model]");
      if (btn && !btn.disabled) switchModel(btn.dataset.model);
    });

    // language lock
    $("#chk-langlock").onchange = (e) => setLangLock(e.target.checked);
    $$("#lang-quick .chip").forEach((c) => (c.onclick = () => setLanguage(c.dataset.lang)));
    $("#lang-select").onchange = (e) => setLanguage(e.target.value);

    // source tabs
    $$("#src-tabs .seg").forEach((b) => {
      b.onclick = () => {
        $$("#src-tabs .seg").forEach((x) => x.classList.remove("active"));
        b.classList.add("active");
        $$(".panel").forEach((p) => p.classList.toggle("hidden", p.dataset.panel !== b.dataset.src));
      };
    });

    // threads
    $$("#thread-tabs .seg").forEach((b) => {
      b.onclick = () => {
        $$("#thread-tabs .seg").forEach((x) => x.classList.remove("active"));
        b.classList.add("active");
        applyConfig({ num_threads: +b.dataset.th }, true);
        toast(`推理线程数切换为 ${b.dataset.th}（模型重建中…）`);
      };
    });

    $("#chk-preview").onchange = (e) => applyConfig({ enable_rolling_preview: e.target.checked }, true);

    const pairs = [
      ["#rng-interval", "preview_interval_ms", "#v-interval", (v) => v],
      ["#rng-minprev", "min_preview_sec", "#v-minprev", (v) => Number(v).toFixed(1)],
      ["#rng-th", "vad_threshold", "#v-th", (v) => Number(v).toFixed(2)],
      ["#rng-sil", "vad_min_silence_duration", "#v-sil", (v) => Number(v).toFixed(2)],
      ["#rng-max", "vad_max_speech_duration", "#v-max", (v) => Math.round(v)],
    ];
    pairs.forEach(([id, key, out, fmt]) => {
      const el = $(id);
      el.oninput = () => {
        paintRange(el);
        $(out).textContent = fmt(el.value);
        applyConfig({ [key]: +el.value });
      };
    });

    // transports
    $("#btn-mic-start").onclick = startMic;
    $("#btn-sys-start").onclick = startSystem;
    $("#btn-stop").onclick = stopAll;
    $("#btn-sys-stop").onclick = stopAll;
    $("#btn-file-stop").onclick = stopAll;
    $("#btn-wasapi-stop").onclick = () => {
      send({ type: "wasapi_stop" });
      setRunningUi(false);
    };
    $("#btn-wasapi-start").onclick = () => {
      const idx = +$("#wasapi-device").value;
      if (Number.isNaN(idx)) return;
      send({ type: "wasapi_start", device: idx });
      setRunningUi(true, "wasapi");
    };
    $("#btn-flush").onclick = () => send({ type: "flush" });
    $("#btn-reset").onclick = () => {
      send({ type: "reset" });
      S.draft = "";
      renderDraft();
      toast("会话已重置");
    };

    // file
    $("#file-pick").onclick = (e) => {
      e.preventDefault();
      $("#file-input").click();
    };
    $("#file-input").onchange = async (e) => {
      const f = e.target.files[0];
      if (f) await loadAudioBuffer(await f.arrayBuffer(), f.name);
    };
    const dz = $("#dropzone");
    dz.ondragover = (e) => {
      e.preventDefault();
      dz.classList.add("drag");
    };
    dz.ondragleave = () => dz.classList.remove("drag");
    dz.ondrop = async (e) => {
      e.preventDefault();
      dz.classList.remove("drag");
      const f = e.dataTransfer.files[0];
      if (f) await loadAudioBuffer(await f.arrayBuffer(), f.name);
    };
    $("#btn-sample").onclick = loadSample;
    $("#btn-file-play").onclick = () => playFile(false);
    $("#btn-file-fast").onclick = () => playFile(true);

    // transcript
    $("#btn-clear").onclick = () => {
      S.finals = [];
      S.draft = "";
      S.trById = {};
      $("#finals").innerHTML =
        '<div class="empty" id="empty-state"><p>尚无定稿结果</p><p class="hint">选择左上角任一音频源开始采集，说话停顿时会自动定稿。</p></div>';
      $("#final-count").textContent = "0";
      renderDraft();
    };
    $("#btn-copy").onclick = async () => {
      try {
        await navigator.clipboard.writeText(plainText());
        toast("已复制定稿文本");
      } catch {
        toast("复制失败（浏览器权限）", true);
      }
    };
    $("#btn-txt").onclick = () => download("transcript.txt", plainText());
    $("#btn-srt").onclick = () => download("transcript.srt", srtText());
    $("#btn-txt-bi").onclick = () => download("transcript_bilingual.txt", plainTextBi());
    $("#btn-srt-bi").onclick = () => download("transcript_bilingual.srt", srtTextBi());

    // per-item translate / retry
    $("#finals").addEventListener("click", (e) => {
      const btn = e.target.closest("[data-retry]");
      if (!btn) return;
      const wrap = btn.closest(".fin");
      const id = wrap && wrap.dataset.id;
      const item = S.finals.find((f) => f.id === id);
      if (id) requestTranslation(id, item ? item.text : "");
    });

    // prompt
    $("#btn-prompt-apply").onclick = () => {
      const text = $("#prompt-text").value || "";
      S.cfg.context_prompt = text;
      S.prompt.text = text;
      send({ type: "prompt", text });
      toast("提示词已提交，模型将按需重建…");
    };
    $("#btn-prompt-clear").onclick = () => {
      $("#prompt-text").value = "";
      S.cfg.context_prompt = "";
      S.prompt.text = "";
      send({ type: "prompt", text: "" });
      toast("提示词已清空");
    };

    // cloud translation
    $("#chk-autotr").onchange = (e) => {
      S.cfg.auto_translate = e.target.checked;
      S.tr.auto = e.target.checked;
      applyConfig({ auto_translate: e.target.checked }, true);
    };
    $("#tr-target").onchange = (e) => {
      S.cfg.target_lang = e.target.value;
      S.tr.target_lang = e.target.value;
      applyConfig({ target_lang: e.target.value }, true);
    };
    $("#tr-model").onchange = (e) => {
      S.cfg.gemini_model = e.target.value;
      S.tr.model = e.target.value;
      applyConfig({ gemini_model: e.target.value }, true);
    };
    $("#rng-ctx").oninput = (e) => {
      paintRange(e.target);
      $("#v-ctx").textContent = e.target.value;
      S.cfg.context_sentences = +e.target.value;
      applyConfig({ context_sentences: +e.target.value });
    };
    $("#tr-proxy").onchange = (e) => {
      S.cfg.proxy_url = e.target.value;
      applyConfig({ proxy_url: e.target.value }, true);
    };
    $("#btn-tr-save").onclick = async () => {
      const key = $("#tr-key").value.trim();
      try {
        const r = await fetch("/api/secrets", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ gemini_api_key: key }),
        });
        const j = await r.json();
        S.tr.key = j;
        $("#tr-key").value = "";
        renderTranslate();
        toast(j.has_key ? `Key 已保存（${j.masked}）` : "Key 已清除");
      } catch (err) {
        toast("保存失败：" + err.message, true);
      }
    };
    $("#btn-tr-test").onclick = async () => {
      $("#tr-hint").textContent = "测试中…";
      try {
        const r = await fetch("/api/translate/test", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ model: S.cfg.gemini_model, proxy_url: S.cfg.proxy_url }),
        });
        const j = await r.json();
        $("#tr-hint").textContent = `${j.message || (j.ok ? "连通" : "失败")} · status=${j.status ?? "—"} · ${j.ms ?? "—"} ms · 代理 ${j.proxy || "直连"}`;
        toast(j.ok ? "Gemini 连通正常" : "测试未通过：" + (j.error || j.message || ""), !j.ok);
      } catch (err) {
        $("#tr-hint").textContent = "测试请求失败：" + err.message;
        toast("测试请求失败：" + err.message, true);
      }
    };

    const player = $("#player");
    S.player = player;
    player.onloadedmetadata = () => {};
  }

  async function boot() {
    const box = document.createElement("div");
    box.id = "toast-box";
    document.body.appendChild(box);

    bind();
    connect();
    listDevices();
    navigator.mediaDevices &&
      navigator.mediaDevices.addEventListener &&
      navigator.mediaDevices.addEventListener("devicechange", listDevices);

    try {
      const r = await fetch("/api/status");
      const j = await r.json();
      S.modelLoaded = !!j.model.loaded;
      S.modelState = j.model.model_state || (j.model.loaded ? "ready" : "loading");
      if (j.models) S.models = j.models;
      if (j.language) S.lang = j.language;
      if (j.translate) S.tr = j.translate;
      if (j.prompt) S.prompt = j.prompt;
      if (j.model.model_id) S.cfg.model_id = j.model.model_id;
      setModelPill(j.model.loaded, j.model.num_threads);
      S.cfg = Object.assign(S.cfg, j.config || {});
      syncUiFromCfg();
      setMem(j.rss_mb, j.peak_mb);
      const s = j.sample || {};
      if (s.exists) {
        $("#file-info").textContent = `内置示例 ${s.name} · ${s.duration}s · ${s.sample_rate} Hz`;
      }
      if (j.wasapi) refreshWasapi();
    } catch (err) {
      toast("状态接口不可用：" + err.message, true);
    }
  }

  document.addEventListener("DOMContentLoaded", boot);
})();
