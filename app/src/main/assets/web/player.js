var __defProp = Object.defineProperty;
var __defProps = Object.defineProperties;
var __getOwnPropDescs = Object.getOwnPropertyDescriptors;
var __getOwnPropSymbols = Object.getOwnPropertySymbols;
var __hasOwnProp = Object.prototype.hasOwnProperty;
var __propIsEnum = Object.prototype.propertyIsEnumerable;
var __defNormalProp = (obj, key, value) => key in obj ? __defProp(obj, key, { enumerable: true, configurable: true, writable: true, value }) : obj[key] = value;
var __spreadValues = (a, b) => {
  for (var prop in b || (b = {}))
    if (__hasOwnProp.call(b, prop))
      __defNormalProp(a, prop, b[prop]);
  if (__getOwnPropSymbols)
    for (var prop of __getOwnPropSymbols(b)) {
      if (__propIsEnum.call(b, prop))
        __defNormalProp(a, prop, b[prop]);
    }
  return a;
};
var __spreadProps = (a, b) => __defProps(a, __getOwnPropDescs(b));
var __objRest = (source, exclude) => {
  var target = {};
  for (var prop in source)
    if (__hasOwnProp.call(source, prop) && exclude.indexOf(prop) < 0)
      target[prop] = source[prop];
  if (source != null && __getOwnPropSymbols)
    for (var prop of __getOwnPropSymbols(source)) {
      if (exclude.indexOf(prop) < 0 && __propIsEnum.call(source, prop))
        target[prop] = source[prop];
    }
  return target;
};
const sampleTrack = {
  kind: "sample",
  uid: "sample:tide",
  title: "潮汐来信",
  album: "听海手记",
  artist_text: "拾音",
  cover_url: "static/tide.svg",
  duration: 60
};
const deck = { list: [], index: 0, mode: 0, followTimer: null, files: [], pendingSeek: null, epoch: 0 };
const modes = ["列表循环", "单曲循环", "随机播放"];
const LYRICS_POS_KEY = "musicdock.lyrics.pos";
function showLyricMessage(text) {
  $("#lyricsText").textContent = text;
  $("#verses").replaceChildren(el("p", { class: "lyric-message", text }));
}
function centerLine(animate = true) {
  var _a;
  const scroll = $("#verses");
  const line = scroll.querySelector(".current") || scroll.querySelector(".verse");
  if (!line || deck.followTimer || ((_a = state.lyrics.lines[0]) == null ? void 0 : _a.time) == null || !scroll.clientHeight) return;
  const top = line.offsetTop - (scroll.clientHeight - line.offsetHeight) / 2;
  if (animate && !matchMedia("(prefers-reduced-motion: reduce)").matches && "scrollBehavior" in document.documentElement.style) {
    scroll.scrollTo({ top, behavior: "smooth" });
  } else {
    scroll.scrollTop = top;
  }
}
function followLyrics() {
  clearTimeout(deck.followTimer);
  deck.followTimer = null;
  $("#lyricFollow").hidden = true;
  centerLine();
}
function browseLyrics() {
  var _a;
  if (((_a = state.lyrics.lines[0]) == null ? void 0 : _a.time) == null) return;
  clearTimeout(deck.followTimer);
  $("#lyricFollow").hidden = false;
  deck.followTimer = setTimeout(followLyrics, 4500);
}
function seekTime(time) {
  const audio = $("#audio");
  if (audio.readyState) {
    audio.currentTime = Number.isFinite(audio.duration) ? Math.min(time, audio.duration) : time;
  } else deck.pendingSeek = time;
  clearTimeout(deck.followTimer);
  deck.followTimer = null;
  $("#lyricFollow").hidden = true;
  syncLyrics(time, true);
}
function renderLyrics(lines) {
  var _a;
  const scroll = $("#verses");
  scroll.classList.toggle("untimed", ((_a = lines[0]) == null ? void 0 : _a.time) === null);
  scroll.replaceChildren(...lines.map(({ time, text }) => {
    if (time === null) return el("p", { class: "verse", text });
    return el("button", {
      class: "verse",
      type: "button",
      text,
      title: fmtDuration(time),
      onclick: () => seekTime(time)
    });
  }));
  scroll.scrollTop = 0;
  syncLyrics($("#audio").currentTime || 0, true);
  centerLine(false);
}
async function loadLyrics(embedded = "") {
  const track = state.playing;
  const token = ++state.lyrics.token;
  state.lyrics.lines = [];
  state.lyrics.active = -1;
  followLyrics();
  $("#verses").classList.remove("untimed");
  showLyricMessage("正在加载歌词…");
  try {
    let data;
    if (track.kind === "sample") data = { lrc: await (await fetch("static/tide.lrc")).text() };
    else if (track.kind === "local") {
      showLyricMessage("本地歌曲暂无歌词");
      return;
    } else if (track.kind === "file") {
      const bytes = track.lyricUrl ? new Uint8Array(await (await fetch(track.lyricUrl)).arrayBuffer()) : track.lyricFile ? new Uint8Array(await track.lyricFile.arrayBuffer()) : null;
      let lrc = bytes ? new TextDecoder().decode(bytes) : "";
      if (lrc.includes("�")) lrc = new TextDecoder("gb18030").decode(bytes);
      data = { lrc: lrc || embedded };
    } else data = await api(track.kind === "library" ? "api/library/".concat(track.id, "/lyrics") : "api/lyrics/".concat(encodeURIComponent(track.uid)));
    if (token !== state.lyrics.token) return;
    const lines = lyricRows(data);
    state.lyrics.lines = lines;
    if (!lines.length) {
      showLyricMessage(track.kind === "file" ? "选取音频时可同时选中同名 .lrc 歌词" : "这首歌暂时没有歌词");
      return;
    }
    renderLyrics(lines);
  } catch (e) {
    if (token === state.lyrics.token) showLyricMessage("歌词加载失败");
  }
}
function syncLyrics(time, force = false) {
  var _a, _b, _c;
  const { lines, active } = state.lyrics;
  if (!lines.length) return;
  if (lines[0].time === null) {
    $("#lyricsText").textContent = lines[0].text;
    return;
  }
  const index = lineAt(lines, time);
  if (!force && index === active) return;
  const rows = $("#verses").children;
  (_a = rows[active]) == null ? void 0 : _a.classList.remove("current");
  (_b = rows[index]) == null ? void 0 : _b.classList.add("current");
  state.lyrics.active = index;
  $("#lyricsText").textContent = ((_c = lines[index]) == null ? void 0 : _c.text) || state.playing.title;
  centerLine();
}
function toggleLyrics() {
  const target = $("#lyricsFloat");
  target.hidden = !target.hidden;
  $("#playerLyrics").classList.toggle("is-on", !target.hidden);
  if (!target.hidden) clampLyricsPosition();
}
function playTrack(track) {
  const list = visibleResults().map((item) => __spreadProps(__spreadValues({}, item), { kind: "preview" }));
  startList(list, list.findIndex((x) => x.uid === track.uid));
}
function playLibraryItem(item) {
  const list = filteredLibrary().filter((x) => x.exists !== false).map((x) => __spreadProps(__spreadValues({}, x), { kind: "library", uid: "library:" + x.id }));
  startList(list, list.findIndex((x) => x.id === item.id));
}
function playLocalItem(item) {
  const list = (state.localSongs || []).map((x) => __spreadProps(__spreadValues({}, x), { kind: "local" }));
  startList(list, list.findIndex((x) => x.id === item.id));
}
let nativeStopTimer = null;
function nativeCoverUrl(track) {
  if (!track) return "";
  let path = "";
  if (track.kind === "preview" && /^https?:\/\//i.test(track.cover_url || "")) {
    path = "api/artwork/".concat(encodeURIComponent(track.uid));
  } else if (track.kind === "library") {
    path = "api/library/".concat(track.id, "/cover");
  }
  return path ? location.origin + "/" + path : "";
}
function syncNativeNowPlaying(playing) {
  const bridge = window.ShiYinNative;
  if (!(bridge == null ? void 0 : bridge.updateNowPlaying) || !state.playing) return;
  const t = state.playing, audio = $("#audio");
  const dur = Number.isFinite(audio.duration) && audio.duration > 0 ? Math.round(audio.duration) : t.duration || 0;
  try {
    bridge.updateNowPlaying(
      String(t.title || "拾音"),
      String(t.artist_text || "正在播放"),
      dur,
      Boolean(playing),
      nativeCoverUrl(t)
    );
  } catch (e) {
  }
}
function nativePlaying(on) {
  var _a;
  if (nativeStopTimer) {
    clearTimeout(nativeStopTimer);
    nativeStopTimer = null;
  }
  if (on) {
    try {
      (_a = window.ShiYinNative) == null ? void 0 : _a.setPlaying(true);
    } catch (e) {
    }
    syncNativeNowPlaying(true);
    return;
  }
  nativeStopTimer = setTimeout(() => {
    var _a2;
    nativeStopTimer = null;
    const a = $("#audio");
    if (a && !a.paused) return;
    try {
      (_a2 = window.ShiYinNative) == null ? void 0 : _a2.setPlaying(false);
    } catch (e) {
    }
    syncNativeNowPlaying(false);
  }, 400);
}
window.ShiYinMediaControl = {
  handle(action) {
    const audio = $("#audio");
    if (action === "play") {
      if (audio.paused) playAudio();
    } else if (action === "pause") {
      audio.pause();
    } else if (action === "toggle") {
      togglePlayback();
    } else if (action === "next") {
      advance(1);
    } else if (action === "prev") {
      advance(-1);
    }
  }
};
function startList(list, index = 0, autoplay = true) {
  if (!list[index]) return toast("找不到文件", "请检查歌曲位置是否发生了变化。", "error");
  deck.list = list;
  for (const url of deck.files) URL.revokeObjectURL(url);
  deck.files = [];
  loadSong(index, autoplay);
  if (autoplay) switchView("now");
}
function songLabel(track) {
  if (track.kind === "sample") return "随乐诗";
  if (track.kind === "preview") return sourceMeta(track.source).short + " · 试听";
  if (track.kind === "local") return "本地文件";
  return track.quality === "flac" ? "本地无损" : "本地";
}
function showTitle(track) {
  $("#playerTitle").textContent = track.title;
  $("#playerArtist").textContent = [track.artist_text, track.album].filter(Boolean).join(" · ");
  $(".track-link").title = [track.title, track.artist_text, track.album].filter(Boolean).join(" · ");
  $("#orbCover").alt = (track.album || track.title) + " 专辑封面";
  document.title = track.title + " · " + track.artist_text + " — 拾音";
  if ("mediaSession" in navigator) {
    navigator.mediaSession.metadata = new MediaMetadata({ title: track.title, artist: track.artist_text, album: track.album });
  }
}
function setArtwork(url, backup = "") {
  const orb = $("#orbCover");
  const thumb = $("#playerCover");
  const next = new Image();
  if (setArtwork.pending) {
    setArtwork.pending.onload = setArtwork.pending.onerror = null;
    setArtwork.pending.removeAttribute("src");
  }
  setArtwork.pending = next;
  next.onload = () => {
    if (next !== setArtwork.pending) return;
    setArtwork.pending = null;
    orb.src = thumb.src = next.src;
    $("#orb").classList.toggle("has-texture", Boolean(uploadCover == null ? void 0 : uploadCover(next)));
  };
  next.onerror = () => {
    if (next !== setArtwork.pending) return;
    if (backup) setArtwork(backup);
    else if (url !== "static/sleeve.svg") setArtwork("static/sleeve.svg");
  };
  next.src = url;
}
function loadSong(index, autoplay = true) {
  const track = deck.list[index];
  if (!track) return;
  const audio = $("#audio");
  audio.pause();
  deck.index = index;
  deck.pendingSeek = null;
  state.playing = track;
  $("#player").hidden = false;
  document.body.classList.add("player-open");
  const epoch = ++deck.epoch;
  if (track.kind === "file" && window.musicDock) {
    window.musicDock.tags(track.file).then((tags) => {
      if (deck.epoch !== epoch || track !== state.playing) return;
      const _a = tags, { art, lrc } = _a, metadata = __objRest(_a, ["art", "lrc"]);
      Object.assign(track, metadata);
      if (art) setArtwork(art);
      showTitle(track);
      if (lrc && !track.lyricFile) loadLyrics(lrc);
    }).catch(() => {
    });
  }
  showTitle(track);
  $("#playerBadge").textContent = songLabel(track);
  $("#playerDownload").hidden = track.kind === "file" || track.kind === "local";
  const downloadLabel = track.kind === "library" ? "在文件夹中显示" : "下载当前歌曲";
  $("#playerDownload").title = downloadLabel;
  $("#playerDownload").setAttribute("aria-label", downloadLabel);
  if (track.kind === "library") setArtwork("api/library/".concat(track.id, "/cover"));
  else if (track.kind === "preview" && /^https?:\/\//i.test(track.cover_url)) {
    setArtwork("api/artwork/".concat(encodeURIComponent(track.uid)), track.cover_url);
  } else if (track.kind === "local") setArtwork("static/sleeve.svg");
  else setArtwork(track.kind === "sample" ? track.cover_url : "static/sleeve.svg");
  if (track.kind === "sample") audio.src = "static/tide.mp3";
  else if (track.kind === "file") {
    if (track.src) audio.src = track.src;
    else {
      if (deck.files[0]) URL.revokeObjectURL(deck.files.pop());
      deck.files.push(URL.createObjectURL(track.file));
      audio.src = deck.files[0];
    }
  } else if (track.kind === "library") audio.src = "api/library/".concat(track.id, "/stream");
  else if (track.kind === "local") audio.src = "api/local/stream?id=".concat(encodeURIComponent(track.id));
  else audio.src = "api/preview/".concat(encodeURIComponent(track.uid));
  loadLyrics();
  updatePlayerProgress();
  syncNativeNowPlaying(autoplay);
  if (autoplay) playAudio();
  if (state.view === "search") {
    for (const row of $$("#results [data-uid]")) row.classList.toggle("is-playing", row.dataset.uid === track.uid);
  }
}
function playAudio() {
  const audio = $("#audio");
  nativePlaying(true);
  audio.play().catch((error) => {
    if (error.name !== "AbortError" && !audio.error) toast("暂时无法播放", "请再点一次播放，或试试其他音源。", "error");
  });
}
function togglePlayback() {
  if ($("#audio").paused) playAudio();
  else $("#audio").pause();
}
function advance(step, ended = false) {
  const count = deck.list.length;
  if (!count) return;
  if (ended && deck.mode === 1 || count === 1) {
    seekTime(0);
    playAudio();
    return;
  }
  if (deck.mode === 2) step = 1 + Math.floor(Math.random() * (count - 1));
  loadSong((deck.index + step + count) % count);
}
function updatePlayerProgress() {
  var _a;
  const audio = $("#audio"), seek = $("#playerSeek");
  const current = audio.currentTime || 0;
  const duration = Number.isFinite(audio.duration) ? audio.duration : ((_a = state.playing) == null ? void 0 : _a.duration) || 0;
  const now = fmtDuration(current), total = duration ? fmtDuration(duration) : "--:--";
  if ($("#playerNow").textContent !== now) $("#playerNow").textContent = now;
  if ($("#playerTotal").textContent !== total) $("#playerTotal").textContent = total;
  seek.value = duration ? Math.round(current * 1e3 / duration) : 0;
  seek.style.setProperty("--pct", seek.value / 10 + "%");
  seek.setAttribute("aria-valuetext", fmtDuration(current) + " / " + fmtDuration(duration));
  syncLyrics(current);
}
function closePlayer() {
  state.playing = null;
  ++deck.epoch;
  if (setArtwork.pending) {
    setArtwork.pending.onload = setArtwork.pending.onerror = null;
    setArtwork.pending.removeAttribute("src");
    setArtwork.pending = null;
  }
  $("#orbCover").removeAttribute("src");
  $("#playerCover").removeAttribute("src");
  $("#verses").replaceChildren();
  $("#lyricsText").textContent = "";
  uploadCover == null ? void 0 : uploadCover(null);
  state.lyrics.token++;
  state.lyrics.lines = [];
  $("#audio").pause();
  $("#audio").removeAttribute("src");
  $("#audio").load();
  $("#player").hidden = $("#lyricsFloat").hidden = true;
  $("#playerLyrics").classList.remove("is-on");
  document.body.classList.remove("player-open", "is-playing");
  document.title = "拾音";
  deck.list = [];
  for (const url of deck.files) URL.revokeObjectURL(url);
  deck.files = [];
  if (state.view === "now") switchView("search");
  renderResults();
}
function showPlayList() {
  var _a;
  const body = el("div", { class: "up-next" });
  deck.list.forEach((track, index) => {
    body.append(el(
      "button",
      { class: index === deck.index ? "chosen" : "", onclick: () => {
        closeModal();
        if (deck.index !== index) loadSong(index);
        switchView("now");
      } },
      index === deck.index ? icon("wave") : String(index + 1),
      el("span", { text: track.title }),
      el("small", { text: track.artist_text })
    ));
  });
  openModal({ title: "播放列表 · " + deck.list.length, body });
  (_a = body.querySelector(".chosen")) == null ? void 0 : _a.scrollIntoView({ block: "nearest" });
}
function openFiles(files) {
  const list = [];
  const lyricFiles = new Map(files.filter((f) => /\.lrc$/i.test(f.name)).map((f) => [f.name.toLowerCase(), f]));
  const stem = (name) => name.replace(/\.[^.]+$/, "");
  for (const file of files) {
    if (!file.type.startsWith("audio/") && !/\.(mp3|m4a|wav|flac|ogg|opus|aac)$/i.test(file.name)) continue;
    const name = stem(file.name);
    const parts = name.split(" - ");
    const artist = parts.length > 1 ? parts.shift() : "本地音乐";
    list.push({
      title: parts.join(" - "),
      artist_text: artist,
      uid: "file:" + list.length,
      file,
      album: "",
      kind: "file",
      lyricFile: lyricFiles.get(name.toLowerCase() + ".lrc")
    });
  }
  if (list.length) startList(list);
  else toast("请选择音频文件", "可以同时选中同名的 .lrc 歌词文件。");
}
function openNativeFiles(entries) {
  const list = [];
  for (const entry of entries || []) {
    if (!entry || !entry.name || !entry.url) continue;
    const name = entry.name.replace(/\.[^.]+$/, "");
    const parts = name.split(" - ");
    const artist = parts.length > 1 ? parts.shift() : "本地音乐";
    list.push({
      title: parts.join(" - "),
      artist_text: artist,
      uid: "file:" + list.length,
      file: { name: entry.name, size: entry.size || 0 },
      src: entry.url,
      lyricUrl: entry.lrcUrl || "",
      album: "",
      kind: "file",
      lyricFile: null
    });
  }
  if (list.length) startList(list);
  else toast("请选择音频文件", "可以同时选中同名的 .lrc 歌词文件。");
}
window.openNativeFiles = openNativeFiles;
function initPlayer() {
  var _a;
  const audio = $("#audio");
  $("#playList").onclick = showPlayList;
  $("#nextBtn").onclick = () => advance(1);
  $("#prevBtn").onclick = () => advance(-1);
  $("#modeBtn").onclick = () => {
    deck.mode = (deck.mode + 1) % modes.length;
    const button = $("#modeBtn");
    button.title = modes[deck.mode];
    button.setAttribute("aria-label", button.title);
    button.replaceChildren(icon(deck.mode === 2 ? "shuffle" : "loop"));
    if (deck.mode === 1) button.append(el("sup", { text: "1" }));
    toast(button.title, "", "info", 1400);
  };
  $("#playerDownload").onclick = async () => {
    const track = state.playing;
    if (track.kind === "library") {
      try {
        await api("api/library/".concat(track.id, "/reveal"), { method: "POST", body: "{}" });
      } catch (error) {
        toast("无法定位文件", error.message, "error");
      }
    } else if (track.kind === "sample") {
      el("a", { href: "static/tide.mp3", download: "拾音 - 潮汐来信.mp3" }).click();
    } else enqueueTracks([track]);
  };
  $("#playerSeek").oninput = (event) => {
    var _a2;
    const duration = Number.isFinite(audio.duration) ? audio.duration : (_a2 = state.playing) == null ? void 0 : _a2.duration;
    if (duration) seekTime(duration * event.target.value / 1e3);
  };
  $("#localBtn").onclick = async () => {
    var _a2;
    if ((_a2 = window.musicDock) == null ? void 0 : _a2.pickFiles) {
      try {
        await window.musicDock.pickFiles();
      } catch (error) {
        toast("无法选择文件", "请稍后重试。", "error");
      }
    } else $("#localFiles").click();
  };
  $("#localFiles").onchange = (event) => {
    openFiles([...event.target.files]);
    event.target.value = "";
  };
  document.addEventListener("dragover", (event) => event.preventDefault());
  document.addEventListener("drop", (event) => {
    event.preventDefault();
    if (event.dataTransfer.files.length) openFiles([...event.dataTransfer.files]);
  });
  const volume = $("#volume");
  function updateVolume() {
    volume.value = audio.muted ? 0 : Math.round(audio.volume * 100);
    volume.style.setProperty("--pct", volume.value + "%");
    $("#muteBtn").replaceChildren(icon(+volume.value ? "sound" : "mute"));
    $("#muteBtn").title = +volume.value ? "静音" : "取消静音";
    $("#muteBtn").setAttribute("aria-label", $("#muteBtn").title);
  }
  audio.volume = Math.max(0, Math.min(1, Number((_a = localStorage.getItem("musicdock.volume")) != null ? _a : 0.8) || 0));
  updateVolume();
  audio.onvolumechange = updateVolume;
  volume.oninput = () => {
    audio.muted = false;
    audio.volume = volume.value / 100;
    localStorage.setItem("musicdock.volume", audio.volume);
  };
  $("#muteBtn").onclick = () => {
    if (!audio.volume) {
      audio.volume = 0.8;
      audio.muted = false;
    } else audio.muted = !audio.muted;
  };
  $("#lyricFollow").onclick = followLyrics;
  for (const event of ["wheel", "touchmove", "keydown"]) $("#verses").addEventListener(event, browseLyrics, { passive: true });
  new ResizeObserver(() => centerLine(false)).observe($("#verses"));
  audio.onended = () => {
    nativePlaying(false);
    advance(1, true);
  };
  audio.addEventListener("pause", () => nativePlaying(false));
  audio.onloadedmetadata = () => {
    if (deck.pendingSeek !== null) {
      seekTime(deck.pendingSeek);
      deck.pendingSeek = null;
    }
    updatePlayerProgress();
  };
  audio.ontimeupdate = updatePlayerProgress;
  audio.onseeked = updatePlayerProgress;
  audio.onerror = () => {
    nativePlaying(false);
    if (!state.playing) return;
    if (state.playing.kind === "preview" && state.playing.uid) {
      if (typeof markUnplayable === "function") markUnplayable(state.playing.uid);
      toast("无法试听", "这个音源暂时没有公开试听，已自动筛选，请换一首或切换音源。", "error");
    } else if (state.playing.kind === "local" && state.playing.id) {
      if (typeof markLocalUnplayable === "function") markLocalUnplayable(state.playing.id);
      toast("无法播放", "该本地文件格式不受支持或文件已失效，已自动隐藏。", "error");
    } else {
      toast("无法播放", "请检查文件位置和音频格式。", "error");
    }
  };
  if ("mediaSession" in navigator) {
    for (const [key, fn] of Object.entries({ play: playAudio, pause: () => audio.pause(), previoustrack: () => advance(-1), nexttrack: () => advance(1) })) {
      try {
        navigator.mediaSession.setActionHandler(key, fn);
      } catch (e) {
      }
    }
  }
  const stage = $("#view-now");
  if (stage) {
    let startY = 0, startX = 0, startTarget = null;
    stage.addEventListener("touchstart", (e) => {
      if (e.touches.length !== 1) return;
      startY = e.touches[0].clientY;
      startX = e.touches[0].clientX;
      startTarget = e.target;
    }, { passive: true });
    stage.addEventListener("touchend", (e) => {
      if (startTarget === null || !e.changedTouches.length) return;
      if (startTarget.closest("#verses, #playerSeek, input, button, a, .lyric-float")) {
        startTarget = null;
        return;
      }
      const dy = e.changedTouches[0].clientY - startY;
      const dx = e.changedTouches[0].clientX - startX;
      startTarget = null;
      if (Math.abs(dy) < 70 || Math.abs(dy) < Math.abs(dx) * 1.3) return;
      if (dy < 0) {
        advance(1);
        toast("下一首", state.playing && state.playing.title || "", "info");
      } else {
        advance(-1);
        toast("上一首", state.playing && state.playing.title || "", "info");
      }
    }, { passive: true });
  }
  startList([sampleTrack], 0, false);
}
