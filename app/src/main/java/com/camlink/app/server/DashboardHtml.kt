package com.camlink.app.server

/**
 * Builds the single-page dashboard CamLink's embedded HTTP server serves at
 * `GET /` — one self-contained HTML string (markup, CSS and vanilla JS) with
 * no build step and no external fonts, images or scripts.
 *
 * The page polls `GET /api/status` once a second to mirror server state and
 * drives the pipeline through `GET /api/control?action=…&value=…`.
 *
 * Visual language: broadcast/video-gear dark — near-black page, solid surface
 * cards with hairline borders, monospaced instrument readouts. Solid fills
 * only (no gradients, no glassmorphism) and exactly one accent color
 * (`--accent` green) for LIVE/active states plus the single primary action per
 * control group; red (`--rec` / `--danger`) is reserved for recording and
 * error states.
 *
 * @param httpPort the port this dashboard itself is served on; used as a
 *   fallback before the first `/api/status` response arrives.
 */
object DashboardHtml {

    fun render(httpPort: Int): String = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1" />
<meta name="color-scheme" content="dark" />
<link rel="icon" href="data:," />
<title>CamLink Dashboard</title>
<style>
  :root {
    --bg:#0E1117; --surface:#161B22; --surface-alt:#1C2430; --border:#262C36;
    --text:#E6EDF3; --muted:#8B949E; --accent:#00E5A0; --accent-dim:#0A3D2C;
    --rec:#FF3B30; --rec-dim:#3A1414; --danger:#FF6B6B;
    --mono: ui-monospace, SFMono-Regular, Menlo, monospace;
  }
  * { box-sizing: border-box; }
  html { -webkit-text-size-adjust: 100%; }
  body {
    margin: 0;
    background: var(--bg);
    color: var(--text);
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    font-size: 14px;
    line-height: 1.5;
    -webkit-font-smoothing: antialiased;
  }
  h1, h2 { line-height: 1.2; }
  .mono { font-family: var(--mono); }

  /* ---------- header ---------- */
  header {
    display: flex; align-items: center; justify-content: space-between; gap: 16px;
    padding: 14px 20px;
    border-bottom: 1px solid var(--border);
  }
  .brand { display: flex; align-items: baseline; gap: 10px; flex-wrap: wrap; }
  h1 { margin: 0; font-size: 17px; font-weight: 600; letter-spacing: .01em; }
  .sub {
    font-family: var(--mono); font-size: 11px; font-weight: 500;
    letter-spacing: .08em; text-transform: uppercase; color: var(--muted);
  }
  .badge {
    font-family: var(--mono); font-size: 11px; font-weight: 600;
    letter-spacing: .08em; padding: 5px 10px; border-radius: 999px;
    white-space: nowrap;
  }
  .badge.live { background: var(--accent-dim); color: var(--accent); }
  .badge.starting { background: var(--surface-alt); color: var(--muted); }
  .badge.bad { background: var(--rec-dim); color: var(--danger); }
  .badge.rec { background: var(--rec-dim); color: var(--rec); }
  .badge.live-rec { background: var(--rec-dim); }
  .badge.live-rec .g { color: var(--accent); }
  .badge.live-rec .r { color: var(--rec); }

  /* ---------- layout ---------- */
  main {
    max-width: 1180px; margin: 0 auto; padding: 20px;
    display: grid; gap: 16px;
  }
  .card {
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: 10px;
    padding: 16px;
  }
  .card h2 {
    margin: 0 0 12px; font-size: 11px; font-weight: 600;
    text-transform: uppercase; letter-spacing: .05em; color: var(--muted);
  }

  /* ---------- live view + controls ---------- */
  .live {
    display: grid;
    grid-template-columns: minmax(0, 1fr) 330px;
    gap: 18px; align-items: start;
  }
  @media (max-width: 899px) {
    .live { grid-template-columns: 1fr; }
  }
  #preview {
    display: block; width: 100%;
    aspect-ratio: 16 / 9; object-fit: contain;
    background: #000;
    border: 1px solid var(--border);
    border-radius: 8px;
  }
  .meta { margin: 8px 0 0; font-family: var(--mono); font-size: 12px; color: var(--muted); }

  .controls { display: flex; flex-direction: column; gap: 14px; }
  .group { display: flex; flex-direction: column; gap: 8px; }
  .group + .group { border-top: 1px solid var(--border); padding-top: 12px; }
  .glabel {
    display: block; font-size: 11px; font-weight: 600;
    text-transform: uppercase; letter-spacing: .05em; color: var(--muted);
  }
  .field { display: flex; flex-direction: column; gap: 5px; }
  .label {
    display: flex; align-items: baseline; justify-content: space-between; gap: 8px;
    font-size: 11px; font-weight: 600;
    text-transform: uppercase; letter-spacing: .05em; color: var(--muted);
  }
  .readout { font-family: var(--mono); font-size: 13px; font-weight: 600; color: var(--text); }
  .btnrow { display: flex; flex-wrap: wrap; gap: 8px; }
  .btnrow .btn { flex: 1 1 120px; }

  /* ---------- controls ---------- */
  .btn {
    background: var(--surface-alt);
    color: var(--text);
    border: 1px solid var(--border);
    border-radius: 8px;
    padding: 7px 12px;
    font-family: inherit; font-size: 13px; font-weight: 600; line-height: 1.5;
    cursor: pointer;
  }
  .btn:hover:not(:disabled) { border-color: var(--muted); }
  .btn:focus-visible { outline: 2px solid var(--accent); outline-offset: 1px; }
  .btn:disabled { opacity: .5; cursor: not-allowed; }
  .btn.accent { background: var(--accent); border-color: var(--accent); color: #05201A; }
  .btn.accent:hover:not(:disabled) { border-color: var(--accent); }
  .btn.rec { background: var(--rec-dim); border-color: var(--border); color: var(--rec); }
  .btn.red { background: var(--rec-dim); border-color: var(--border); color: var(--danger); }
  .btn.fired { background: var(--accent-dim); border-color: var(--accent); color: var(--accent); }
  .btn.mini { padding: 5px 10px; font-size: 12px; }

  select, input[type=text] {
    width: 100%;
    background: var(--surface-alt);
    color: var(--text);
    border: 1px solid var(--border);
    border-radius: 8px;
    padding: 7px 10px;
    font-family: var(--mono); font-size: 13px; line-height: 1.5;
  }
  select:focus-visible, input[type=text]:focus-visible {
    outline: 2px solid var(--accent); outline-offset: 1px;
  }
  select option { background: var(--surface-alt); color: var(--text); }

  input[type=range] {
    -webkit-appearance: none; appearance: none;
    width: 100%; height: 20px; margin: 0;
    background: transparent; cursor: pointer;
  }
  input[type=range]:focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
  input[type=range]::-webkit-slider-runnable-track {
    height: 6px; background: var(--border); border-radius: 3px;
  }
  input[type=range]::-webkit-slider-thumb {
    -webkit-appearance: none; appearance: none;
    width: 16px; height: 16px; margin-top: -5px;
    background: var(--accent); border: none; border-radius: 50%;
  }
  input[type=range]::-moz-range-track {
    height: 6px; background: var(--border); border-radius: 3px;
  }
  input[type=range]::-moz-range-thumb {
    width: 16px; height: 16px;
    background: var(--accent); border: none; border-radius: 50%;
  }

  .udp-row { display: flex; gap: 8px; align-items: flex-end; }
  .udp-row .grow { flex: 1 1 auto; min-width: 0; }
  .udp-row .port { flex: 0 0 96px; }
  .udp-row .btn { margin-bottom: 0; }

  #action-msg {
    margin: 0; min-height: 20px;
    font-family: var(--mono); font-size: 13px; color: var(--danger);
    overflow-wrap: anywhere;
  }

  /* ---------- status rows ---------- */
  .row {
    display: flex; align-items: baseline; justify-content: space-between;
    gap: 16px; padding: 7px 0;
    border-bottom: 1px solid var(--border);
  }
  .row:last-child { border-bottom: none; }
  .k { color: var(--muted); font-size: 13px; }
  .v {
    font-family: var(--mono); font-size: 13px; font-weight: 600;
    text-align: right; overflow-wrap: anywhere;
  }
  .v.err { color: var(--danger); }

  /* ---------- endpoints ---------- */
  .ep { padding: 9px 0; border-bottom: 1px solid var(--border); }
  .ep:last-child { border-bottom: none; }
  .ep-head {
    display: flex; align-items: center; justify-content: space-between; gap: 8px;
    margin-bottom: 5px;
  }
  .ep-k {
    font-size: 11px; font-weight: 600;
    text-transform: uppercase; letter-spacing: .05em; color: var(--muted);
  }
  code {
    display: block;
    background: var(--surface-alt);
    border: 1px solid var(--border);
    border-radius: 6px;
    padding: 8px 10px;
    font-family: var(--mono); font-size: 13px; color: var(--text);
    white-space: pre-wrap; overflow-wrap: anywhere;
  }
  .note { margin: 5px 0 0; font-family: var(--mono); font-size: 12px; color: var(--muted); }
  .sec-head {
    margin: 16px 0 4px; font-size: 11px; font-weight: 600;
    text-transform: uppercase; letter-spacing: .05em; color: var(--muted);
  }

  footer {
    padding: 6px 20px 28px; text-align: center;
    font-family: var(--mono); font-size: 12px; color: var(--muted);
  }
</style>
</head>
<body>

<header>
  <div class="brand">
    <h1>CamLink</h1>
    <span class="sub">USB VIDEO &rarr; OBS</span>
  </div>
  <span id="status-badge" class="badge starting">CHECKING</span>
</header>

<main>

  <!-- Live view with its controls beside it (below it on narrow screens) -->
  <section class="card live" aria-label="Live view and controls">
    <div class="view">
      <h2>Live view</h2>
      <img id="preview" src="/mjpeg/live" alt="Live camera preview" />
      <p class="meta" id="preview-meta">MJPEG preview</p>
    </div>

    <div class="controls">

      <div class="group" role="group" aria-label="Output">
        <span class="glabel">Output</span>
        <div class="btnrow">
          <button id="btn-keyframe" class="btn accent" type="button"
                  title="Request an IDR frame from the encoder now">Force keyframe</button>
          <button id="btn-record" class="btn" type="button"
                  title="Start recording the stream to the phone">Start recording</button>
          <button id="btn-snapshot" class="btn" type="button"
                  title="Save a still frame on the phone">Snapshot</button>
        </div>
      </div>

      <div class="group" role="group" aria-label="Stream">
        <span class="glabel">Stream</span>
        <div class="field">
          <label class="label" for="sel-resolution">Resolution</label>
          <select id="sel-resolution">
            <option value="1920x1080">1920x1080</option>
            <option value="1280x720">1280x720</option>
            <option value="960x540">960x540</option>
            <option value="640x480">640x480</option>
          </select>
        </div>
        <div class="field">
          <label class="label" for="sel-bitrate">Bitrate</label>
          <select id="sel-bitrate">
            <option value="1500">1.5 Mbps</option>
            <option value="3000">3 Mbps</option>
            <option value="5000">5 Mbps</option>
            <option value="8000">8 Mbps</option>
            <option value="10000">10 Mbps</option>
            <option value="12000">12 Mbps</option>
          </select>
        </div>
        <div class="btnrow">
          <button id="btn-stream" class="btn accent" type="button"
                  title="Start streaming H.264 over UDP and RTSP">Start stream</button>
        </div>
      </div>

      <div class="group" role="group" aria-label="Preview MJPEG">
        <span class="glabel">Preview (MJPEG)</span>
        <div class="field">
          <label class="label" for="rng-quality">
            <span>Quality</span><span class="readout" id="quality-readout">80</span>
          </label>
          <input id="rng-quality" type="range" min="30" max="100" step="1" value="80" />
        </div>
        <div class="field">
          <label class="label" for="sel-mjpeg-res">Resolution</label>
          <select id="sel-mjpeg-res">
            <option value="320x180">320x180</option>
            <option value="480x270">480x270</option>
            <option value="640x360">640x360</option>
            <option value="960x540">960x540</option>
            <option value="1280x720">1280x720</option>
          </select>
        </div>
      </div>

      <div class="group" role="group" aria-label="UDP destination">
        <span class="glabel">UDP destination</span>
        <div class="udp-row">
          <div class="field grow">
            <label class="label" for="in-udp-ip">IP</label>
            <input id="in-udp-ip" type="text" placeholder="192.168.1.50"
                   autocomplete="off" spellcheck="false" inputmode="decimal" />
          </div>
          <div class="field port">
            <label class="label" for="in-udp-port">Port</label>
            <input id="in-udp-port" type="text" placeholder="5001"
                   autocomplete="off" inputmode="numeric" />
          </div>
          <button id="btn-udp" class="btn" type="button"
                  title="Set where the stream is sent">Apply</button>
        </div>
      </div>

      <p id="action-msg" role="status" aria-live="polite"></p>
    </div>
  </section>

  <section class="card" aria-label="Status">
    <h2>Status</h2>
    <div class="row"><span class="k">Device</span><span class="v" id="s-device">&mdash;</span></div>
    <div class="row"><span class="k">HDMI signal</span><span class="v" id="s-signal">&mdash;</span></div>
    <div class="row"><span class="k">Source</span><span class="v" id="s-source">&mdash;</span></div>
    <div class="row"><span class="k">Format / transfer</span><span class="v" id="s-format">&mdash;</span></div>
    <div class="row"><span class="k">Resolution</span><span class="v" id="s-resolution">&mdash;</span></div>
    <div class="row"><span class="k">Target / measured FPS</span><span class="v" id="s-fps">&mdash;</span></div>
    <div class="row"><span class="k">Bitrate</span><span class="v" id="s-bitrate">&mdash;</span></div>
    <div class="row"><span class="k">Encoder status</span><span class="v" id="s-encoder">&mdash;</span></div>
    <div class="row"><span class="k">UVC frames (encoded / dropped)</span><span class="v" id="s-frames">&mdash;</span></div>
    <div class="row"><span class="k">UDP packets sent</span><span class="v" id="s-udp-sent">&mdash;</span></div>
    <div class="row"><span class="k">RTSP clients</span><span class="v" id="s-rtsp-clients">&mdash;</span></div>
    <div class="row"><span class="k">RTSP endpoint</span><span class="v" id="s-rtsp-url">&mdash;</span></div>
    <div class="row"><span class="k">UDP endpoint</span><span class="v" id="s-udp-url">&mdash;</span></div>
    <div class="row"><span class="k">Dashboard URL</span><span class="v" id="s-dash-url">&mdash;</span></div>
    <div class="row"><span class="k">Recording</span><span class="v" id="s-recording">off</span></div>
    <div class="row"><span class="k">Battery</span><span class="v" id="s-battery">&mdash;</span></div>
    <div class="row"><span class="k">Last error</span><span class="v" id="s-error">none</span></div>
  </section>

  <section class="card" aria-label="Endpoints and OBS setup">
    <h2>Endpoints &amp; OBS</h2>

    <div class="ep">
      <div class="ep-head">
        <span class="ep-k">UDP</span>
        <button class="btn mini" type="button" data-copy="ep-udp" title="Copy the UDP URL">Copy</button>
      </div>
      <code id="ep-udp">udp://0.0.0.0:5001</code>
      <p class="note" id="ep-udp-note">sending to &mdash;</p>
    </div>

    <div class="ep">
      <div class="ep-head">
        <span class="ep-k">RTSP</span>
        <button class="btn mini" type="button" data-copy="ep-rtsp" title="Copy the RTSP URL">Copy</button>
      </div>
      <code id="ep-rtsp">rtsp://&lt;phone-ip&gt;:8554/live</code>
    </div>

    <div class="ep">
      <div class="ep-head">
        <span class="ep-k">Dashboard</span>
        <button class="btn mini" type="button" data-copy="ep-dash" title="Copy the dashboard URL">Copy</button>
      </div>
      <code id="ep-dash">http://&lt;phone-ip&gt;:${httpPort}/</code>
    </div>

    <p class="sec-head">Setup</p>

    <div class="ep">
      <div class="ep-head">
        <span class="ep-k">OBS UDP</span>
        <button class="btn mini" type="button" data-copy="ins-obs-udp" title="Copy OBS UDP steps">Copy</button>
      </div>
      <code id="ins-obs-udp">Sources &rarr; + &rarr; Media Source &rarr; uncheck Local File &rarr; Input: udp://0.0.0.0:5001 &rarr; Input Format: mpegts &rarr; Network Buffering: 0</code>
    </div>

    <div class="ep">
      <div class="ep-head">
        <span class="ep-k">OBS RTSP</span>
        <button class="btn mini" type="button" data-copy="ins-obs-rtsp" title="Copy OBS RTSP steps">Copy</button>
      </div>
      <code id="ins-obs-rtsp">Sources &rarr; + &rarr; Media Source &rarr; uncheck Local File &rarr; Input: rtsp://&lt;phone-ip&gt;:8554/live</code>
    </div>

    <div class="ep">
      <div class="ep-head">
        <span class="ep-k">ffplay UDP</span>
        <button class="btn mini" type="button" data-copy="ins-ffplay-udp" title="Copy the ffplay UDP command">Copy</button>
      </div>
      <code id="ins-ffplay-udp">ffplay -fflags nobuffer -flags low_delay -probesize 32 -analyzeduration 0 -f mpegts udp://0.0.0.0:5001</code>
    </div>

    <div class="ep">
      <div class="ep-head">
        <span class="ep-k">ffplay RTSP</span>
        <button class="btn mini" type="button" data-copy="ins-ffplay-rtsp" title="Copy the ffplay RTSP command">Copy</button>
      </div>
      <code id="ins-ffplay-rtsp">ffplay -rtsp_transport udp -fflags nobuffer rtsp://&lt;phone-ip&gt;:8554/live</code>
    </div>
  </section>

</main>

<footer>CamLink &middot; local network only &middot; no cloud</footer>

<script>
(function () {
  'use strict';

  var HTTP_PORT_FALLBACK = ${httpPort};
  var POLL_MS = 1000;
  var DEBOUNCE_MS = 200;
  var REC_OVERRIDE_MS = 2500;
  var FLASH_MS = 1400;

  var lastStatus = null;
  var pollInFlight = false;
  var recOverride = null;      // optimistic record state; null = follow server
  var recOverrideUntil = 0;
  var udpPrefilled = false;
  var qualityTimer = null;

  function byId(id) { return document.getElementById(id); }

  function num(v, fallback) {
    var x = Number(v);
    return isFinite(x) ? x : fallback;
  }
  function str(v, fallback) {
    return (v === null || v === undefined || v === '') ? fallback : String(v);
  }
  function setText(id, text) {
    var el = byId(id);
    if (el) el.textContent = text;
  }

  /* mm:ss — recording duration readout */
  function formatElapsed(seconds) {
    var total = Math.max(0, Math.floor(num(seconds, 0)));
    var m = Math.floor(total / 60);
    var s = total % 60;
    return (m < 10 ? '0' : '') + m + ':' + (s < 10 ? '0' : '') + s;
  }

  function setBadge(text, cls, innerHtml) {
    var b = byId('status-badge');
    if (!b) return;
    b.className = 'badge ' + cls;
    if (innerHtml) b.innerHTML = innerHtml;   // only static strings are passed here
    else b.textContent = text;
  }

  /* Server values only move a select when the user isn't touching it and the
     reported value actually exists among its options (the server may report
     a negotiated size that isn't on our list). */
  function setSelectValue(el, value) {
    if (!el || value === null || value === undefined || value === '') return;
    if (document.activeElement === el) return;
    var v = String(value);
    var found = Array.prototype.some.call(el.options, function (o) { return o.value === v; });
    if (!found) return;
    if (el.value !== v) el.value = v;
  }

  function paintRecord(rec) {
    var b = byId('btn-record');
    if (!b) return;
    b.textContent = rec ? 'Stop recording' : 'Start recording';
    b.classList.toggle('rec', rec);
    b.title = rec ? 'Stop recording to the phone' : 'Start recording the stream to the phone';
  }

  /* Stream button derives from the server's streaming state, never from a
     local flag: accent while stopped, red while live, disabled while the
     encoder reports STARTING. */
  function paintStream(streaming, starting) {
    var b = byId('btn-stream');
    if (!b) return;
    if (streaming) {
      b.className = 'btn red';
      b.textContent = 'Stop stream';
      b.title = 'Stop the H.264 stream to OBS';
      b.disabled = false;
    } else if (starting) {
      b.className = 'btn';
      b.textContent = 'Starting…';
      b.title = 'The encoder is starting';
      b.disabled = true;
    } else {
      b.className = 'btn accent';
      b.textContent = 'Start stream';
      b.title = 'Start streaming H.264 over UDP and RTSP';
      b.disabled = false;
    }
  }

  function render(s) {
    lastStatus = s;

    /* --- recording: reconcile the optimistic click with server truth --- */
    var serverRec = !!s.recording;
    if (recOverride !== null) {
      if (serverRec === recOverride || Date.now() > recOverrideUntil) recOverride = null;
    }
    var rec = recOverride !== null ? recOverride : serverRec;

    /* --- badge --- */
    var streaming = !!s.streaming;
    var enc = str(s.encoder_status, 'STOPPED');
    if (enc === 'STARTING') {
      setBadge('STARTING', 'starting');
    } else if (streaming && rec) {
      setBadge('', 'live-rec', '<span class="g">LIVE</span> &middot; <span class="r">REC</span>');
    } else if (streaming) {
      setBadge('LIVE', 'live');
    } else if (rec) {
      setBadge('REC', 'rec');
    } else if (enc === 'ERROR') {
      setBadge('ERROR', 'bad');
    } else if (s.placeholder === 'device_lost') {
      setBadge('NO DEVICE', 'bad');
    } else if (s.placeholder === 'no_signal') {
      setBadge('NO SIGNAL', 'bad');
    } else {
      setBadge('STOPPED', 'bad');
    }

    /* --- status rows --- */
    var device = str(s.device_name, '') || str(s.device_id, '') || '—';
    setText('s-device', device);

    var sig = s.hdmi_signal;
    var sigEl = byId('s-signal');
    if (sigEl) {
      sigEl.textContent = sig === true ? 'present' : sig === false ? 'absent' : 'unknown';
      sigEl.classList.toggle('err', sig === false);
    }
    setText('s-source',
      s.placeholder === 'device_lost' ? 'state card · no device'
        : s.placeholder === 'no_signal' ? 'state card · no signal'
        : (s.previewing === false ? 'idle' : 'live'));

    setText('s-format', str(s.format, '—') + ' / ' + str(s.transfer, '—'));
    setText('s-resolution', str(s.resolution, '—'));
    setText('s-fps',
      num(s.target_fps, 0).toFixed(1) + ' / ' + num(s.measured_fps, 0).toFixed(1) + ' fps');
    setText('s-bitrate', Math.round(num(s.bitrate_kbps, 0)) + ' kbps');
    setText('s-encoder', enc);
    setText('s-frames',
      Math.round(num(s.total_encoded_frames, 0)) + ' / ' + Math.round(num(s.dropped_frames, 0)));

    var sent = Math.round(num(s.udp_packets_sent, 0));
    var sendErr = Math.round(num(s.udp_send_errors, 0));
    setText('s-udp-sent', sendErr > 0 ? sent + ' (' + sendErr + ' err)' : String(sent));

    setText('s-rtsp-clients',
      s.rtsp_up === false ? 'down' : String(Math.round(num(s.rtsp_clients, 0))));

    /* --- endpoints (status card + copy blocks) --- */
    var phoneIp = str(s.phone_ip, '—');
    var httpPort = Math.round(num(s.http_port, HTTP_PORT_FALLBACK));
    var rtspPort = Math.round(num(s.rtsp_port, 8554));
    var udpIp = str(s.udp_destination_ip, '—');
    var udpPort = Math.round(num(s.udp_destination_port, 5001));

    var rtspUrl = 'rtsp://' + phoneIp + ':' + rtspPort + '/live';
    var udpUrl = 'udp://0.0.0.0:' + udpPort;
    var dashUrl = 'http://' + phoneIp + ':' + httpPort + '/';
    setText('s-rtsp-url', rtspUrl);
    setText('s-udp-url', udpUrl);
    setText('s-dash-url', dashUrl);
    setText('ep-udp', udpUrl);
    setText('ep-udp-note', 'sending to ' + udpIp + ':' + udpPort);
    setText('ep-rtsp', rtspUrl);
    setText('ep-dash', dashUrl);

    setText('s-recording', rec ? 'REC ' + formatElapsed(s.record_seconds) : 'off');

    var batt = num(s.battery_percent, -1);
    setText('s-battery', batt >= 0 ? Math.round(batt) + '%' : '—');

    var errEl = byId('s-error');
    if (errEl) {
      var lastErr = str(s.last_error, '');
      errEl.textContent = lastErr === '' ? 'none' : lastErr;
      errEl.classList.toggle('err', lastErr !== '');
    }

    /* --- preview meta line --- */
    var pv = s.placeholder ? 'state card'
      : (s.previewing === false ? 'idle' : 'live');
    setText('preview-meta',
      str(s.mjpeg_resolution, '—') + ' · q' + Math.round(num(s.mjpeg_quality, 0)) + ' · ' + pv);

    /* --- mirrors for controls --- */
    paintRecord(rec);
    paintStream(streaming, enc === 'STARTING');

    setSelectValue(byId('sel-resolution'), s.resolution);
    setSelectValue(byId('sel-bitrate'), s.bitrate_kbps);
    setSelectValue(byId('sel-mjpeg-res'), s.mjpeg_resolution);

    var q = Math.round(num(s.mjpeg_quality, 80));
    var rng = byId('rng-quality');
    if (rng && document.activeElement !== rng) {
      rng.value = String(Math.min(100, Math.max(30, q)));
      setText('quality-readout', String(q));
    }

    /* Prefill the UDP fields once, then leave them alone so typing is never
       overwritten mid-edit. */
    if (!udpPrefilled) {
      var ipEl = byId('in-udp-ip');
      var portEl = byId('in-udp-port');
      if (ipEl && s.udp_destination_ip) ipEl.value = String(s.udp_destination_ip);
      if (portEl && s.udp_destination_port) portEl.value = String(s.udp_destination_port);
      if (ipEl && portEl && s.udp_destination_ip && s.udp_destination_port) udpPrefilled = true;
    }
  }

  async function refreshStatus() {
    if (pollInFlight) return;
    pollInFlight = true;
    try {
      var r = await fetch('/api/status', { cache: 'no-store' });
      if (!r.ok) throw new Error('HTTP ' + r.status);
      var s = await r.json();
      if (!s || typeof s !== 'object') throw new Error('bad status payload');
      render(s);
    } catch (e) {
      // Keep the last rendered values; only the badge flags the loss of contact.
      setBadge('UNREACHABLE', 'bad');
    } finally {
      pollInFlight = false;
    }
  }

  async function ctrl(action, params) {
    var p = new URLSearchParams();
    p.set('action', action);
    if (params) {
      Object.keys(params).forEach(function (k) { p.set(k, String(params[k])); });
    }
    var msg = byId('action-msg');
    try {
      var r = await fetch('/api/control?' + p.toString(), { cache: 'no-store' });
      var j = await r.json();
      if (!j || j.ok !== true) {
        if (msg) msg.textContent = (j && j.error) ? String(j.error) : 'Request failed';
        return false;
      }
      if (msg) msg.textContent = '';
      return true;
    } catch (e) {
      if (msg) {
        msg.textContent = 'Request failed: ' + (e && e.message ? e.message : String(e));
      }
      return false;
    } finally {
      refreshStatus();
    }
  }

  /* --- clipboard (navigator.clipboard needs a secure context, which a plain
         http:// phone-IP dashboard never is, so execCommand is the fallback) --- */
  function legacyCopy(text) {
    try {
      var ta = document.createElement('textarea');
      ta.value = text;
      ta.setAttribute('readonly', '');
      ta.style.position = 'fixed';
      ta.style.opacity = '0';
      document.body.appendChild(ta);
      ta.select();
      var ok = document.execCommand('copy');
      document.body.removeChild(ta);
      return ok;
    } catch (e) {
      return false;
    }
  }
  function copyText(text) {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      return navigator.clipboard.writeText(text).then(
        function () { return true; },
        function () { return legacyCopy(text); }
      );
    }
    return Promise.resolve(legacyCopy(text));
  }
  function flash(btn, text) {
    if (!btn.getAttribute('data-label')) btn.setAttribute('data-label', btn.textContent);
    btn.textContent = text;
    window.clearTimeout(btn._flashTimer);
    btn._flashTimer = window.setTimeout(function () {
      btn.textContent = btn.getAttribute('data-label');
    }, FLASH_MS);
  }

  function bind() {
    var keyframe = byId('btn-keyframe');
    if (keyframe) keyframe.addEventListener('click', function () { ctrl('keyframe'); });

    var record = byId('btn-record');
    if (record) {
      record.addEventListener('click', function () {
        // Flip the button immediately, reconcile against the next poll.
        var current = recOverride !== null ? recOverride : !!(lastStatus && lastStatus.recording);
        var target = !current;
        recOverride = target;
        recOverrideUntil = Date.now() + REC_OVERRIDE_MS;
        paintRecord(target);
        ctrl('record', { value: target ? '1' : '0' });
      });
    }

    var snapshot = byId('btn-snapshot');
    if (snapshot) {
      snapshot.addEventListener('click', function () {
        snapshot.classList.add('fired');
        window.setTimeout(function () { snapshot.classList.remove('fired'); }, 600);
        ctrl('snapshot');
      });
    }

    var stream = byId('btn-stream');
    if (stream) {
      stream.addEventListener('click', function () {
        var live = !!(lastStatus && lastStatus.streaming);
        ctrl(live ? 'stop' : 'start');
      });
    }

    var resSel = byId('sel-resolution');
    if (resSel) {
      resSel.addEventListener('change', function () { ctrl('resolution', { value: resSel.value }); });
    }
    var brSel = byId('sel-bitrate');
    if (brSel) {
      brSel.addEventListener('change', function () { ctrl('bitrate', { value: brSel.value }); });
    }
    var mrSel = byId('sel-mjpeg-res');
    if (mrSel) {
      mrSel.addEventListener('change', function () { ctrl('mjpeg_resolution', { value: mrSel.value }); });
    }

    var rng = byId('rng-quality');
    if (rng) {
      rng.addEventListener('input', function () {
        setText('quality-readout', rng.value);
        window.clearTimeout(qualityTimer);
        qualityTimer = window.setTimeout(function () {
          ctrl('mjpeg_quality', { value: rng.value });
        }, DEBOUNCE_MS);
      });
    }

    var udpBtn = byId('btn-udp');
    if (udpBtn) {
      udpBtn.addEventListener('click', function () {
        var ipEl = byId('in-udp-ip');
        var portEl = byId('in-udp-port');
        var msg = byId('action-msg');
        var ip = ipEl ? ipEl.value.trim() : '';
        var port = portEl ? portEl.value.trim() : '';
        if (!ip || !port) {
          if (msg) msg.textContent = 'UDP destination needs an IP and a port';
          return;
        }
        if (!/^[A-Za-z0-9.\-]+${'$'}/.test(ip)) {
          if (msg) msg.textContent = 'Invalid IP address: ' + ip;
          return;
        }
        var portNum = Number(port);
        if (!/^\d{1,5}${'$'}/.test(port) || portNum < 1 || portNum > 65535) {
          if (msg) msg.textContent = 'Port must be between 1 and 65535';
          return;
        }
        ctrl('udp_destination', { ip: ip, port: port });
      });
    }

    Array.prototype.forEach.call(document.querySelectorAll('[data-copy]'), function (btn) {
      btn.addEventListener('click', function () {
        var el = document.getElementById(btn.getAttribute('data-copy'));
        if (!el) return;
        copyText(el.textContent || '').then(function (ok) {
          flash(btn, ok ? 'Copied' : 'Failed');
        });
      });
    });

    refreshStatus();
    window.setInterval(refreshStatus, POLL_MS);
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', bind);
  } else {
    bind();
  }
})();
</script>
</body>
</html>
""".trimIndent()
}
