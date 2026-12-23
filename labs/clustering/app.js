import { AudioEngine, DEFAULT_PLAYBACK_SETTINGS } from './lib/audio.js';

const $ = (id) => document.getElementById(id);

const el = {
  playBtn: $('playBtn'),
  restartBtn: $('restartBtn'),
  forceJumpBtn: $('forceJumpBtn'),
  modeOld: $('modeOld'),
  modeNew: $('modeNew'),
  status: $('status'),
  songList: $('songList'),
  songTitle: $('songTitle'),
  songMeta: $('songMeta'),
  statCards: $('statCards'),
  oldTrackSummary: $('oldTrackSummary'),
  newTrackSummary: $('newTrackSummary'),
  trackOld: $('trackOld'),
  trackNew: $('trackNew'),
  currentBeat: $('currentBeat'),
  jumpCount: $('jumpCount'),
  jumpLog: $('jumpLog'),
  oldLegend: $('oldLegend'),
  newLegend: $('newLegend'),
  oldLegendCount: $('oldLegendCount'),
  newLegendCount: $('newLegendCount'),
  jumpChance: $('jumpChance'),
  jumpChanceVal: $('jumpChanceVal'),
  jumpBars: $('jumpBars'),
  jumpBarsVal: $('jumpBarsVal'),
};

const state = {
  meta: null,
  songs: [],
  selectedId: null,
  audioContext: null,
  audioBuffer: null,
  oldAnalysis: null,
  newAnalysis: null,
  oldBeats: null,
  newBeats: null,
  timelineDuration: 1,
  mode: 'old',
  settings: { ...DEFAULT_PLAYBACK_SETTINGS },
  engine: null,
  engineToken: 0,
  isPlaying: false,
  loading: false,
  loadToken: 0,
  currentBeat: null,
  beatShownAt: 0,
  frozenSourceTime: null,
  jumpCount: 0,
  jumpLogEntries: [],
  rafId: 0,
  activeBeatEl: null,
  peerBeatEl: null,
};

function colorForCluster(cluster) {
  const id = Number(cluster) || 0;
  const hue = (id * 137.508 + 12) % 360;
  const sat = 62 + ((id % 3) * 7);
  const light = 53 + ((Math.floor(id / 3) % 3) * 4);
  return `hsl(${hue.toFixed(1)} ${sat}% ${light}%)`;
}

function activeBeats() {
  return state.mode === 'old' ? state.oldBeats : state.newBeats;
}

function modeLabel(mode = state.mode) {
  return mode === 'old' ? 'v1 (legacy)' : 'v2 (fixed)';
}

function setStatus(text, { error = false, playing = false } = {}) {
  el.status.textContent = text;
  el.status.classList.toggle('error', error);
  el.status.classList.toggle('playing', playing);
}

function clearJumpLog() {
  state.jumpCount = 0;
  state.jumpLogEntries = [];
  el.jumpCount.textContent = 'Jumps: 0';
  const empty = document.createElement('li');
  empty.className = 'muted';
  empty.textContent = 'No jumps yet.';
  el.jumpLog.replaceChildren(empty);
}

function clearCurrentBeatUI() {
  state.currentBeat = null;
  state.frozenSourceTime = null;
  if (state.activeBeatEl) state.activeBeatEl.classList.remove('active');
  if (state.peerBeatEl) state.peerBeatEl.classList.remove('peer');
  state.activeBeatEl = null;
  state.peerBeatEl = null;
  el.currentBeat.textContent = 'No beat yet — press Play.';
  el.currentBeat.classList.add('muted');
  updateCursor();
}

function resetSongView() {
  el.trackOld.replaceChildren();
  el.trackNew.replaceChildren();
  el.trackOld.classList.remove('active-mode', 'has-highlight');
  el.trackNew.classList.remove('active-mode', 'has-highlight');
  el.oldTrackSummary.textContent = '';
  el.newTrackSummary.textContent = '';
  el.oldLegend.replaceChildren();
  el.newLegend.replaceChildren();
  el.newLegendCount.textContent = '';
  el.statCards.replaceChildren();
  clearJumpLog();
  clearCurrentBeatUI();
}

function renderSongList() {
  const frag = document.createDocumentFragment();
  state.songs.forEach((song, i) => {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'song-item';
    btn.dataset.id = song.song_id;
    btn.title = `${song.title} — cluster ARI ${song.stats.cluster_ari_aligned.toFixed(3)}`;

    const title = document.createElement('span');
    title.className = 'title';
    title.textContent = song.title;

    const num = document.createElement('span');
    num.className = 'num';
    num.textContent = String(i + 1).padStart(2, '0');

    const badges = document.createElement('span');
    badges.className = 'badges';
    const clusters = document.createElement('span');
    clusters.innerHTML = `clusters <b>${song.stats.clusters_old} → ${song.stats.clusters_new}</b>`;
    const ari = document.createElement('span');
    ari.className = 'ari';
    ari.textContent = `ARI ${song.stats.cluster_ari_aligned.toFixed(3)}`;
    badges.append(clusters, ari);

    btn.append(title, num, badges);
    frag.appendChild(btn);
  });
  el.songList.replaceChildren(frag);
  updateSongSelection();
}

function updateSongSelection() {
  for (const btn of el.songList.querySelectorAll('.song-item')) {
    btn.classList.toggle('selected', btn.dataset.id === state.selectedId);
  }
}

function ensureAudioContext() {
  if (!state.audioContext) {
    const Ctx = window.AudioContext || window.webkitAudioContext;
    state.audioContext = new Ctx();
  }
  return state.audioContext;
}

function decodeAudio(ctx, arrayBuffer) {
  return new Promise((resolve, reject) => {
    try {
      const maybePromise = ctx.decodeAudioData(arrayBuffer, resolve, reject);
      if (maybePromise && typeof maybePromise.then === 'function') {
        maybePromise.then(resolve, reject);
      }
    } catch (err) {
      reject(err);
    }
  });
}

async function selectSong(song) {
  if (!song || (state.selectedId === song.song_id && state.audioBuffer)) return;
  const token = ++state.loadToken;
  const wasPlaying = state.isPlaying;

  destroyEngine();
  state.isPlaying = false;
  state.loading = true;
  state.selectedId = song.song_id;
  state.oldAnalysis = null;
  state.newAnalysis = null;
  state.oldBeats = null;
  state.newBeats = null;
  state.audioBuffer = null;
  updateSongSelection();
  updateModeUI();
  updateTransport();
  resetSongView();

  el.songTitle.textContent = song.title;
  el.songMeta.textContent = `${song.duration.toFixed(1)}s · ${song.tempo.toFixed(1)} BPM · source ${song.song_id.slice(0, 12)}…`;
  setStatus(`Loading “${song.title}”…`);

  try {
    const sid = song.song_id;
    const [oldRes, newRes, audioRes] = await Promise.all([
      fetch(`/data/old/${encodeURIComponent(sid)}.json`),
      fetch(`/data/new/${encodeURIComponent(sid)}.json`),
      fetch(`/audio/${encodeURIComponent(sid)}`),
    ]);
    if (!oldRes.ok) throw new Error(`old analysis HTTP ${oldRes.status}`);
    if (!newRes.ok) throw new Error(`new analysis HTTP ${newRes.status}`);
    if (!audioRes.ok) throw new Error(`audio HTTP ${audioRes.status}`);

    const [oldAnalysis, newAnalysis, arrayBuffer] = await Promise.all([
      oldRes.json(),
      newRes.json(),
      audioRes.arrayBuffer(),
    ]);
    if (token !== state.loadToken) return;

    if (!Array.isArray(oldAnalysis.segments) || oldAnalysis.segments.length === 0) {
      throw new Error('old analysis has no beats');
    }
    if (!Array.isArray(newAnalysis.segments) || newAnalysis.segments.length === 0) {
      throw new Error('new analysis has no beats');
    }

    state.oldAnalysis = oldAnalysis;
    state.newAnalysis = newAnalysis;
    state.oldBeats = oldAnalysis.segments;
    state.newBeats = newAnalysis.segments;
    const lastEnd = (beats) => {
      const b = beats[beats.length - 1];
      return b ? b.start + b.duration : 0;
    };
    state.timelineDuration = Math.max(
      Number(oldAnalysis.duration) || 0,
      Number(newAnalysis.duration) || 0,
      lastEnd(state.oldBeats),
      lastEnd(state.newBeats),
      1
    );

    renderStats(song);
    renderTimeline(el.trackOld, state.oldBeats, 'old');
    renderTimeline(el.trackNew, state.newBeats, 'new');
    renderTrackSummaries(song);
    renderLegends();
    updateModeUI();

    const ctx = ensureAudioContext();
    const audioBuffer = await decodeAudio(ctx, arrayBuffer);
    if (token !== state.loadToken) return;

    state.audioBuffer = audioBuffer;
    state.loading = false;
    createEngine();
    setStatus('Ready — press Play');
    updateTransport();

    if (wasPlaying) {
      await play();
    }
  } catch (err) {
    if (token !== state.loadToken) return;
    console.error(err);
    state.loading = false;
    state.audioBuffer = null;
    setStatus(`Load failed: ${err.message || err}`, { error: true });
    updateTransport();
  }
}

function renderStats(song) {
  const s = song.stats;
  const cards = [
    ['Clusters v1 (legacy) → v2 (fixed)', `${s.clusters_old} → ${s.clusters_new}`, `${s.clusters_new - s.clusters_old} (${((s.clusters_new - s.clusters_old) / s.clusters_old * 100).toFixed(1)}%)`],
    ['Segments (aligned)', `${s.segments_old} → ${s.segments_new}`, `${s.segments_new - s.segments_old} contiguous runs`],
    ['Jumpable beats', `${(s.jumpable_share_old * 100).toFixed(1)}% → ${(s.jumpable_share_new * 100).toFixed(1)}%`, `${s.jumpable_beats_old} → ${s.jumpable_beats_new} beats`],
    ['Avg jump candidates', `${s.avg_jump_candidates_old.toFixed(2)} → ${s.avg_jump_candidates_new.toFixed(2)}`, `${s.total_jump_candidates_old} → ${s.total_jump_candidates_new} total`],
    ['Cluster ARI', s.cluster_ari_aligned.toFixed(3), `1 = identical partition`],
    ['Beats', `${s.beats_old} → ${s.beats_new}`, `+1 v2 (fixed) lead-in beat`],
    ['Orphan segments', `${s.orphan_segments_old} → ${s.orphan_segments_new}`, `1-beat contiguous runs`],
    ['Median segment', `${s.segment_length_median_old} → ${s.segment_length_median_new} beats`, `min ${s.segment_length_min_new}, max ${s.segment_length_max_new}`],
  ];
  const frag = document.createDocumentFragment();
  for (const [label, value, sub] of cards) {
    const card = document.createElement('div');
    card.className = 'stat';
    const l = document.createElement('div');
    l.className = 'label';
    l.textContent = label;
    const v = document.createElement('div');
    v.className = 'value';
    v.textContent = value;
    const sb = document.createElement('div');
    sb.className = 'sub';
    sb.textContent = sub;
    card.append(l, v, sb);
    frag.appendChild(card);
  }
  el.statCards.replaceChildren(frag);
}

function renderTrackSummaries(song) {
  const s = song.stats;
  const common = (beats, clusters, segments, jumpable, avg, duration) =>
    `${beats} beats · ${clusters} clusters · ${segments} segments · ${(jumpable * 100).toFixed(1)}% jumpable · ${avg.toFixed(2)} cand/beat · ${duration.toFixed(1)}s`;
  el.oldTrackSummary.textContent = common(
    state.oldBeats.length,
    s.clusters_old,
    s.segments_old,
    s.jumpable_share_old,
    s.avg_jump_candidates_old,
    state.oldAnalysis.duration
  );
  el.newTrackSummary.textContent = common(
    state.newBeats.length,
    s.clusters_new,
    s.segments_new,
    s.jumpable_share_new,
    s.avg_jump_candidates_new,
    state.newAnalysis.duration
  );
}

function renderTimeline(track, beats, mode) {
  track.replaceChildren();
  const frag = document.createDocumentFragment();
  const duration = state.timelineDuration;
  beats.forEach((beat, index) => {
    const node = document.createElement('div');
    node.className = 'beat';
    node.dataset.index = String(index);
    node.dataset.cluster = String(beat.cluster);
    node.style.left = `${Math.max(0, Math.min(100, (beat.start / duration) * 100))}%`;
    node.style.width = `${Math.max(0.06, (beat.duration / duration) * 100)}%`;
    node.style.background = colorForCluster(beat.cluster);
    node.title =
      `Beat #${index} (id ${beat.id}) · ${beat.start.toFixed(2)}s +${beat.duration.toFixed(2)}s\n` +
      `cluster ${beat.cluster} · segment ${beat.segment} · ${(beat.jump_candidates || []).length} jump candidates`;
    frag.appendChild(node);
  });
  track.appendChild(frag);
  const cursor = document.createElement('div');
  cursor.className = 'track-cursor';
  track.appendChild(cursor);
  track.dataset.mode = mode;
}

function renderLegends() {
  renderLegend(el.oldLegend, state.oldBeats, 'old');
  renderLegend(el.newLegend, state.newBeats, 'new');
  const oldCount = new Set(state.oldBeats.map((b) => b.cluster)).size;
  const newCount = new Set(state.newBeats.map((b) => b.cluster)).size;
  el.oldLegendCount.textContent = `(${oldCount} clusters)`;
  el.newLegendCount.textContent = `(${newCount} clusters)`;
}

function renderLegend(container, beats, mode) {
  const counts = new Map();
  for (const beat of beats) {
    counts.set(beat.cluster, (counts.get(beat.cluster) || 0) + 1);
  }
  const clusters = [...counts.keys()].sort((a, b) => a - b);
  const frag = document.createDocumentFragment();
  for (const cluster of clusters) {
    const chip = document.createElement('span');
    chip.className = 'legend-chip';
    chip.dataset.mode = mode;
    chip.dataset.cluster = String(cluster);
    const sw = document.createElement('span');
    sw.className = 'swatch';
    sw.style.background = colorForCluster(cluster);
    const text = document.createElement('span');
    text.textContent = `C${cluster} · ${counts.get(cluster)}`;
    chip.append(sw, text);
    chip.addEventListener('mouseenter', () => highlightCluster(mode, cluster));
    chip.addEventListener('mouseleave', () => clearClusterHighlight(mode));
    frag.appendChild(chip);
  }
  container.replaceChildren(frag);
}

function highlightCluster(mode, cluster) {
  const track = mode === 'old' ? el.trackOld : el.trackNew;
  track.classList.add('has-highlight');
  for (const node of track.querySelectorAll('.beat')) {
    node.classList.toggle('hl', Number(node.dataset.cluster) === Number(cluster));
  }
}

function clearClusterHighlight(mode) {
  const track = mode === 'old' ? el.trackOld : el.trackNew;
  track.classList.remove('has-highlight');
  for (const node of track.querySelectorAll('.beat.hl')) node.classList.remove('hl');
}

function updateModeUI() {
  el.modeOld.classList.toggle('active', state.mode === 'old');
  el.modeNew.classList.toggle('active', state.mode === 'new');
  el.trackOld.classList.toggle('active-mode', state.mode === 'old');
  el.trackNew.classList.toggle('active-mode', state.mode === 'new');
}

function updateTransport() {
  const ready = Boolean(state.engine && state.audioBuffer && !state.loading);
  el.playBtn.disabled = !ready;
  el.restartBtn.disabled = !ready;
  el.playBtn.textContent = state.isPlaying ? '⏸ Pause' : '▶ Play';
  const canForce =
    ready && state.isPlaying && state.currentBeat && (state.currentBeat.jump_candidates || []).length > 0;
  el.forceJumpBtn.disabled = !canForce;
  const modesReady = Boolean(state.oldBeats && state.newBeats && !state.loading);
  el.modeOld.disabled = !modesReady;
  el.modeNew.disabled = !modesReady;
}

function destroyEngine() {
  state.engineToken++;
  if (state.engine) {
    try {
      state.engine.stop();
    } catch (err) {
      console.error(err);
    }
    state.engine = null;
  }
}

function createEngine() {
  destroyEngine();
  if (!state.audioContext || !state.audioBuffer) return null;
  const beats = activeBeats();
  if (!beats) return null;
  const token = state.engineToken;
  const engine = new AudioEngine(
    state.audioContext,
    state.audioBuffer,
    beats,
    (beat) => {
      if (token !== state.engineToken) return;
      handleBeat(beat);
    },
    (jump) => {
      if (token !== state.engineToken) return;
      handleJump(jump);
    },
    undefined,
    null,
    null
  );
  engine.setPlaybackSettings(state.settings);
  state.engine = engine;
  return engine;
}

async function play() {
  if (!state.engine || state.loading) return;
  try {
    await state.audioContext.resume();
  } catch (err) {
    console.error(err);
  }
  if (!state.engine) return;
  state.frozenSourceTime = null;
  state.isPlaying = true;
  state.beatShownAt = performance.now();
  state.engine.play();
  setStatus(`Playing — ${modeLabel()}`, { playing: true });
  updateTransport();
  ensureAnimation();
}

function pause() {
  if (!state.engine || !state.isPlaying) return;
  const time = getCurrentSourceTime();
  state.engine.pause();
  state.isPlaying = false;
  state.frozenSourceTime = time;
  setStatus('Paused');
  updateTransport();
  updateCursor();
}

function restart() {
  if (!state.engine) return;
  clearJumpLog();
  if (state.activeBeatEl) state.activeBeatEl.classList.remove('active');
  if (state.peerBeatEl) state.peerBeatEl.classList.remove('peer');
  state.activeBeatEl = null;
  state.peerBeatEl = null;
  state.currentBeat = null;
  state.frozenSourceTime = null;
  state.isPlaying = true;
  state.beatShownAt = performance.now();
  state.engine.restart();
  setStatus(`Playing — ${modeLabel()}`, { playing: true });
  updateTransport();
  ensureAnimation();
}

function setMode(mode) {
  if (mode === state.mode || state.loading || !state.oldBeats || !state.newBeats) return;
  const wasPlaying = state.isPlaying;
  const sourceTime = getCurrentSourceTime();

  state.mode = mode;
  destroyEngine();
  state.isPlaying = false;
  state.currentBeat = null;
  state.frozenSourceTime = sourceTime;
  if (state.activeBeatEl) state.activeBeatEl.classList.remove('active');
  if (state.peerBeatEl) state.peerBeatEl.classList.remove('peer');
  state.activeBeatEl = null;
  state.peerBeatEl = null;
  clearJumpLog();
  updateModeUI();
  createEngine();
  if (state.engine) seekEngineToTime(sourceTime);
  if (wasPlaying) {
    play();
  } else {
    setStatus('Paused');
    updateTransport();
    updateCursor();
  }
}

function nearestBeatIndex(beats, time) {
  let best = 0;
  let bestDiff = Infinity;
  for (let i = 0; i < beats.length; i++) {
    const diff = Math.abs(beats[i].start - time);
    if (diff < bestDiff) {
      bestDiff = diff;
      best = i;
    }
  }
  return best;
}

function seekEngineToTime(time) {
  const beats = activeBeats();
  if (!state.engine || !beats) return;
  const index = nearestBeatIndex(beats, time);
  const beat = beats[index];
  if (!beat) return;
  state.frozenSourceTime = beat.start;
  state.engine.seekToTime(beat.start);
}

function getCurrentSourceTime() {
  if (state.isPlaying && state.currentBeat) {
    const elapsed = Math.max(0, (performance.now() - state.beatShownAt) / 1000);
    return state.currentBeat.start + Math.min(elapsed, state.currentBeat.duration || 0);
  }
  if (state.frozenSourceTime != null) return state.frozenSourceTime;
  return state.currentBeat ? state.currentBeat.start : 0;
}

function updateCursor() {
  const time = getCurrentSourceTime();
  const pct = Math.max(0, Math.min(100, (time / state.timelineDuration) * 100));
  const hasCursor = Boolean(state.currentBeat || state.frozenSourceTime != null);
  for (const track of [el.trackOld, el.trackNew]) {
    const cursor = track.querySelector('.track-cursor');
    if (!cursor) continue;
    cursor.classList.toggle('visible', hasCursor);
    cursor.style.left = `${pct}%`;
  }
}

function ensureAnimation() {
  if (state.rafId) return;
  const tick = () => {
    state.rafId = 0;
    updateCursor();
    if (state.isPlaying) {
      state.rafId = requestAnimationFrame(tick);
    }
  };
  state.rafId = requestAnimationFrame(tick);
}

function beatByIndex(beats, index) {
  if (!beats || index < 0 || index >= beats.length) return null;
  return beats[index];
}

function highlightCurrentBeat(beat) {
  const beats = activeBeats();
  const index = beats ? beats.indexOf(beat) : -1;
  if (state.activeBeatEl) state.activeBeatEl.classList.remove('active');
  if (state.peerBeatEl) state.peerBeatEl.classList.remove('peer');
  state.activeBeatEl = null;
  state.peerBeatEl = null;
  if (index < 0) return;

  const track = state.mode === 'old' ? el.trackOld : el.trackNew;
  const active = track.querySelector(`.beat[data-index="${index}"]`);
  if (active) {
    active.classList.add('active');
    state.activeBeatEl = active;
  }

  const otherTrack = state.mode === 'old' ? el.trackNew : el.trackOld;
  const peerIndex = state.mode === 'old' ? index + 1 : index - 1;
  const peer = otherTrack.querySelector(`.beat[data-index="${peerIndex}"]`);
  if (peer) {
    peer.classList.add('peer');
    state.peerBeatEl = peer;
  }
}

function renderCurrentBeat(beat) {
  const beats = activeBeats();
  const index = beats ? beats.indexOf(beat) : -1;
  const candidates = beat.jump_candidates || [];
  const frag = document.createDocumentFragment();

  const line = document.createElement('div');
  line.innerHTML =
    `<strong>Beat #${index}</strong> · source <strong>${beat.start.toFixed(2)}s</strong> +${beat.duration.toFixed(2)}s ` +
    `<span class="muted">(beat id ${beat.id})</span>`;
  frag.appendChild(line);

  const pills = document.createElement('div');
  pills.className = 'beat-pills';
  const addPill = (text, color) => {
    const pill = document.createElement('span');
    pill.className = 'pill';
    if (color) {
      const sw = document.createElement('span');
      sw.className = 'swatch';
      sw.style.background = color;
      pill.appendChild(sw);
    }
    pill.appendChild(document.createTextNode(text));
    pills.appendChild(pill);
  };
  addPill(`cluster C${beat.cluster}`, colorForCluster(beat.cluster));
  addPill(`segment ${beat.segment}`);
  addPill(`${candidates.length} jump candidate${candidates.length === 1 ? '' : 's'}`);
  frag.appendChild(pills);

  if (candidates.length) {
    const cand = document.createElement('div');
    cand.className = 'muted';
    cand.style.marginTop = '6px';
    const shown = candidates.slice(0, 16).join(', ');
    const more = candidates.length > 16 ? ` … (+${candidates.length - 16})` : '';
    cand.textContent = `Jump targets (beat ids): ${shown}${more}`;
    frag.appendChild(cand);
  }

  el.currentBeat.classList.remove('muted');
  el.currentBeat.replaceChildren(frag);
}

function handleBeat(beat) {
  state.currentBeat = beat;
  state.beatShownAt = performance.now();
  state.frozenSourceTime = null;
  highlightCurrentBeat(beat);
  renderCurrentBeat(beat);
  updateForceJump();
  updateCursor();
}

function updateForceJump() {
  const ready = Boolean(state.engine && state.audioBuffer && !state.loading);
  el.forceJumpBtn.disabled = !(
    ready &&
    state.isPlaying &&
    state.currentBeat &&
    (state.currentBeat.jump_candidates || []).length > 0
  );
}

function handleJump(jump) {
  if (!jump || !jump.count) return;
  state.jumpCount = jump.count;
  const beats = activeBeats();
  const fromIndex = beats ? beats.indexOf(jump.from) : -1;
  const toIndex = beats ? beats.indexOf(jump.to) : -1;
  state.jumpLogEntries.unshift({
    count: jump.count,
    from: jump.from,
    to: jump.to,
    fromIndex,
    toIndex,
    mode: state.mode,
  });
  if (state.jumpLogEntries.length > 100) state.jumpLogEntries.pop();
  el.jumpCount.textContent = `Jumps: ${state.jumpCount}`;
  renderJumpLog();

  const track = state.mode === 'old' ? el.trackOld : el.trackNew;
  const target = toIndex >= 0 ? track.querySelector(`.beat[data-index="${toIndex}"]`) : null;
  if (target) {
    target.classList.add('jump-flash');
    setTimeout(() => target.classList.remove('jump-flash'), 1500);
  }
  updateForceJump();
}

function renderJumpLog() {
  if (!state.jumpLogEntries.length) {
    const empty = document.createElement('li');
    empty.className = 'muted';
    empty.textContent = 'No jumps yet.';
    el.jumpLog.replaceChildren(empty);
    return;
  }
  const frag = document.createDocumentFragment();
  for (const entry of state.jumpLogEntries) {
    const li = document.createElement('li');
    const swFrom = document.createElement('span');
    swFrom.className = 'swatch';
    swFrom.style.background = colorForCluster(entry.from.cluster);
    const swTo = document.createElement('span');
    swTo.className = 'swatch';
    swTo.style.background = colorForCluster(entry.to.cluster);
    li.append(
      document.createTextNode(`#${entry.count} `),
      swFrom,
      document.createTextNode(`${entry.fromIndex} (C${entry.from.cluster} @${entry.from.start.toFixed(2)}s) → `),
      swTo,
      document.createTextNode(`${entry.toIndex} (C${entry.to.cluster} @${entry.to.start.toFixed(2)}s)`)
    );
    frag.appendChild(li);
  }
  el.jumpLog.replaceChildren(frag);
}

function forceJump() {
  if (!state.engine || !state.isPlaying || !state.currentBeat) return;
  const candidates = state.currentBeat.jump_candidates || [];
  const beats = activeBeats();
  if (!candidates.length || !beats) return;
  const beatId = candidates[Math.floor(Math.random() * candidates.length)];
  const target = beats.find((b) => b.id === beatId) || beats[beatId];
  if (target) state.engine.jumpToBeat(target);
}

function updateSettingsUI() {
  el.jumpChance.value = String(state.settings.remixLevel);
  el.jumpChanceVal.textContent = `${Math.round(state.settings.remixLevel * 100)}%`;
  el.jumpBars.value = String(state.settings.shortestJumpBars);
  el.jumpBarsVal.textContent = `${state.settings.shortestJumpBars} bar${state.settings.shortestJumpBars === 1 ? '' : 's'}`;
}

function applySettings() {
  if (state.engine) state.engine.setPlaybackSettings(state.settings);
}

function handleTrackClick(ev) {
  const track = ev.currentTarget;
  const clickedMode = track.dataset.mode;
  const clickedIndex = ev.target.closest('.beat')?.dataset.index;
  const rect = track.getBoundingClientRect();
  const frac = Math.max(0, Math.min(1, (ev.clientX - rect.left) / rect.width));
  const clickedTime = frac * state.timelineDuration;

  if (clickedMode !== state.mode) {
    setMode(clickedMode);
  }
  const beats = activeBeats();
  if (!beats || !state.engine) return;
  const beat =
    clickedIndex != null
      ? beats[Number(clickedIndex)]
      : beats[nearestBeatIndex(beats, clickedTime)];
  if (!beat) return;
  state.frozenSourceTime = beat.start;
  state.engine.seekToTime(beat.start);
  updateCursor();
}

function bindEvents() {
  el.playBtn.addEventListener('click', () => (state.isPlaying ? pause() : play()));
  el.restartBtn.addEventListener('click', restart);
  el.forceJumpBtn.addEventListener('click', forceJump);
  el.modeOld.addEventListener('click', () => setMode('old'));
  el.modeNew.addEventListener('click', () => setMode('new'));
  el.trackOld.addEventListener('click', handleTrackClick);
  el.trackNew.addEventListener('click', handleTrackClick);

  el.songList.addEventListener('click', (ev) => {
    const btn = ev.target.closest('.song-item');
    if (!btn) return;
    const song = state.songs.find((s) => s.song_id === btn.dataset.id);
    if (song) selectSong(song);
  });

  el.jumpChance.addEventListener('input', () => {
    state.settings = { ...state.settings, remixLevel: Number(el.jumpChance.value) };
    updateSettingsUI();
    applySettings();
  });
  el.jumpBars.addEventListener('input', () => {
    state.settings = { ...state.settings, shortestJumpBars: Number(el.jumpBars.value) };
    updateSettingsUI();
    applySettings();
  });

  window.addEventListener('keydown', (ev) => {
    if (ev.code !== 'Space') return;
    if (ev.target instanceof HTMLInputElement || ev.target instanceof HTMLButtonElement) return;
    if (!state.engine) return;
    ev.preventDefault();
    if (state.isPlaying) pause();
    else play();
  });
}

async function init() {
  bindEvents();
  updateSettingsUI();
  updateTransport();
  try {
    const res = await fetch('/data/meta.json');
    if (!res.ok) throw new Error(`meta HTTP ${res.status}`);
    const meta = await res.json();
    state.meta = meta;
    state.songs = meta.songs || [];
    renderSongList();
    if (state.songs.length) {
      await selectSong(state.songs[0]);
    } else {
      setStatus('No songs in meta.json', { error: true });
    }
  } catch (err) {
    console.error(err);
    setStatus(`Failed to load demo metadata: ${err.message || err}`, { error: true });
  }
}

init();
