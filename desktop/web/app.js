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
const $ = (selector, root = document) => root.querySelector(selector);
const $$ = (selector, root = document) => [...root.querySelectorAll(selector)];
const ACTIVE_STATES = /* @__PURE__ */ new Set(["queued", "resolving", "downloading", "tagging"]);
const SUGGESTIONS = ["晴天 周杰伦", "五月天 温柔", "久石让 summer", "lofi"];
const SOURCE_WEIGHT = {
  netease: 9,
  kuwo: 8,
  qq: 7,
  kugou: 7,
  audius: 5,
  ccmixter: 5,
  wikimedia: 5,
  jamendo: 4,
  fma: 4,
  internetarchive: 3,
  "5sing": 2
};
const LOW_PRIORITY_WORDS = ["伴奏", "翻唱", "原唱", "cover", "karaoke", "ktv", "纯音乐"];
const state = {
  view: "now",
  // 「在文件夹中显示」打开的是系统文件管理器，文案跟着平台走
  isWindows: /windows/i.test(navigator.userAgent || ""),
  isMac: /macintosh|mac os/i.test(navigator.userAgent || ""),
  sources: [],
  enabled: /* @__PURE__ */ new Set(),
  results: /* @__PURE__ */ new Map(),
  order: [],
  unplayable: new Set((() => {
    try {
      return JSON.parse(localStorage.getItem("shiyin.unplayable") || "[]");
    } catch (e) {
      return [];
    }
  })()),
  hideUnplayable: localStorage.getItem("shiyin.hideUnplayable") !== "0",
  selected: /* @__PURE__ */ new Set(),
  quality: "lossless",
  search: {
    active: false,
    done: false,
    keyword: "",
    total: 0,
    expected: 0,
    status: {}
  },
  queue: { active: [], recent: [] },
  library: [],
  localSongs: [],
  localFilter: "",
  localLoaded: false,
  localUnplayable: new Set((() => {
    try {
      return JSON.parse(localStorage.getItem("shiyin.localUnplayable") || "[]");
    } catch (e) {
      return [];
    }
  })()),
  settings: null,
  playing: null,
  searchSource: null,
  libraryFilter: "",
  animatedRows: /* @__PURE__ */ new Set(),
  lyrics: { lines: [], active: -1, token: 0 }
};
let blankTemplate = null;
function icon(name, cls = "") {
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  if (cls) svg.setAttribute("class", cls);
  svg.setAttribute("aria-hidden", "true");
  const use = document.createElementNS("http://www.w3.org/2000/svg", "use");
  use.setAttribute("href", "#i-".concat(name));
  svg.append(use);
  return svg;
}
function el(tag, props = {}, ...children) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(props)) {
    if (value === void 0 || value === null || value === false) continue;
    if (key === "class") node.className = value;
    else if (key === "text") node.textContent = value;
    else if (key === "html") node.innerHTML = value;
    else if (key === "style") node.setAttribute("style", value);
    else if (key === "dataset") Object.assign(node.dataset, value);
    else if (key.startsWith("on") && typeof value === "function") {
      node.addEventListener(key.slice(2).toLowerCase(), value);
    } else if (key === "checked") node.checked = value;
    else if (value === true) node.setAttribute(key, "");
    else node.setAttribute(key, value);
  }
  for (const child of children) {
    if (child === null || child === void 0 || child === false) continue;
    node.append(child instanceof Node ? child : document.createTextNode(String(child)));
  }
  return node;
}
function normalizeMatch(text) {
  return String(text || "").toLowerCase().replace(/[\s\-_·.,，。!！?？()（）\[\]【】'"]+/g, "");
}
function sortResults() {
  var _a, _b;
  const target = normalizeMatch(state.search.keyword);
  const tokens = state.search.keyword.split(/\s+/).map(normalizeMatch).filter(Boolean);
  const score = (track) => {
    const title = normalizeMatch(track.title);
    const haystack = title + normalizeMatch(track.artist_text);
    const matched = tokens.filter((token) => haystack.includes(token)).length;
    const titleHits = tokens.filter((token) => title.includes(token)).length;
    const exact = title === target ? 1 : 0;
    const penalty = LOW_PRIORITY_WORDS.some((word) => title.includes(word)) ? 1 : 0;
    return (SOURCE_WEIGHT[track.source] || 3) * 100 + exact * 25 - penalty * 18 + (tokens.length && matched === tokens.length ? 10 : 0) + titleHits * 4 + matched * 2 + (track.lossless ? 3 : 0);
  };
  const scores = (_b = (_a = state.search).scores) != null ? _b : _a.scores = /* @__PURE__ */ new Map();
  for (const uid of state.order) {
    if (!scores.has(uid)) scores.set(uid, score(state.results.get(uid)));
  }
  state.order.sort((a, b) => scores.get(b) - scores.get(a));
}
function fmtDuration(seconds) {
  const total = Math.max(0, Math.floor(Number(seconds) || 0));
  const h = Math.floor(total / 3600);
  const m = Math.floor(total % 3600 / 60);
  const s = total % 60;
  return h ? "".concat(h, ":").concat(String(m).padStart(2, "0"), ":").concat(String(s).padStart(2, "0")) : "".concat(m, ":").concat(String(s).padStart(2, "0"));
}
function fmtBytes(bytes) {
  const value = Number(bytes) || 0;
  if (value >= 1024 ** 3) return "".concat((value / 1024 ** 3).toFixed(2), " GB");
  if (value >= 1024 ** 2) return "".concat((value / 1024 ** 2).toFixed(1), " MB");
  if (value >= 1024) return "".concat((value / 1024).toFixed(0), " KB");
  return "".concat(value, " B");
}
function fmtSpeed(bytesPerSecond) {
  const value = Number(bytesPerSecond) || 0;
  if (value <= 0) return "";
  return "".concat((value / 1024 / 1024).toFixed(1), " MB/s");
}
function sourceMeta(key) {
  return state.sources.find((item) => item.key === key) || {
    key,
    name: key,
    short: key,
    accent: "#8d9187"
  };
}
function safeColor(value) {
  return /^#[0-9a-f]{3,8}$/i.test(value || "") ? value : "#8d9187";
}
function toast(title, message = "", kind = "info", timeout = 4200) {
  const container = $("#toasts");
  const node = el(
    "div",
    { class: "toast ".concat(kind === "error" ? "is-error" : kind === "success" ? "is-success" : "") },
    el("div", {}, el("strong", { text: title }), message ? el("p", { text: message }) : null)
  );
  node.onclick = () => node.remove();
  container.prepend(node);
  while (container.children.length > 2) container.lastElementChild.remove();
  setTimeout(() => {
    node.style.opacity = "0";
    node.style.transform = "translateX(12px)";
    node.style.transition = "opacity 180ms ease, transform 180ms ease";
    setTimeout(() => node.remove(), 220);
  }, timeout);
}
async function api(path, options = {}) {
  const _a = options, { timeout = 6e4 } = _a, rest = __objRest(_a, ["timeout"]);
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeout);
  try {
    const response = await fetch(path, __spreadProps(__spreadValues({
      headers: __spreadValues({ "Content-Type": "application/json" }, rest.headers || {})
    }, rest), {
      signal: rest.signal || controller.signal
    }));
    let payload = {};
    try {
      payload = await response.json();
    } catch (e) {
      payload = {};
    }
    if (!response.ok) {
      const detail = typeof payload.detail === "string" ? payload.detail : "请求失败（".concat(response.status, "）");
      throw new Error(detail);
    }
    return payload;
  } catch (error) {
    if (error.name === "AbortError") throw new Error("请求超时，请稍后重试");
    throw error;
  } finally {
    clearTimeout(timer);
  }
}
async function init() {
  blankTemplate = $("#blankState").cloneNode(true);
  bindGlobalEvents();
  document.addEventListener("click", (event) => {
    if (!event.target.closest(".source-board")) $(".source-board").open = false;
  });
  buildSuggestions();
  renderSearchHistory();
  initAmbient();
  initPlayer();
  initAccounts();
  await Promise.all([loadSources(), loadSettings()]);
  connectEvents();
  routeFromHash();
  refreshLibraryStats();
  checkUpdate();
  const initialQuery = new URLSearchParams(location.search).get("q");
  if (initialQuery) {
    switchView("search");
    $("#searchInput").value = initialQuery;
    runSearch(initialQuery);
  }
}
function bindGlobalEvents() {
  $$("[data-view]").forEach((node) => {
    node.addEventListener("click", (event) => {
      event.preventDefault();
      switchView(node.dataset.view);
    });
  });
  $("#searchForm").addEventListener("submit", (event) => {
    event.preventDefault();
    const keyword = $("#searchInput").value.trim();
    if (!keyword) {
      $("#searchInput").focus();
      return;
    }
    runSearch(keyword);
  });
  $("#qualitySelect").addEventListener("change", (event) => {
    state.quality = event.target.value;
    localStorage.setItem("musicdock.quality", state.quality);
  });
  $("#sourceFilter").addEventListener("click", (event) => {
    const chip = event.target.closest("[data-source]");
    if (!chip) return;
    toggleSource(chip.dataset.source);
  });
  $("#results").addEventListener("click", (event) => {
    const suggestion = event.target.closest("[data-q]");
    if (suggestion) {
      $("#searchInput").value = suggestion.dataset.q;
      runSearch(suggestion.dataset.q);
      return;
    }
    const action = event.target.closest("[data-act]");
    if (action) {
      const row = action.closest("[data-uid]");
      const track = state.results.get(row == null ? void 0 : row.dataset.uid);
      if (!track) return;
      if (action.dataset.act === "preview") playTrack(track);
      if (action.dataset.act === "download") enqueueTracks([track]);
    }
  });
  $("#results").addEventListener("change", (event) => {
    if (event.target.id === "selectAll") {
      const checked = event.target.checked;
      for (const track of visibleResults()) {
        if (checked) state.selected.add(track.uid);
        else state.selected.delete(track.uid);
      }
      renderResults();
      updateSelectionBar();
      return;
    }
    if (event.target.classList.contains("row-check")) {
      const row = event.target.closest("[data-uid]");
      if (!row) return;
      if (event.target.checked) state.selected.add(row.dataset.uid);
      else state.selected.delete(row.dataset.uid);
      row.classList.toggle("is-selected", event.target.checked);
      updateSelectionBar();
    }
  });
  $("#clearSelection").addEventListener("click", () => {
    state.selected.clear();
    renderResults();
    updateSelectionBar();
  });
  $("#downloadSelected").addEventListener("click", () => {
    const tracks = [...state.selected].map((uid) => state.results.get(uid)).filter(Boolean);
    if (!tracks.length) return;
    enqueueTracks(tracks);
    state.selected.clear();
    renderResults();
    updateSelectionBar();
  });
  $("#queueBtn").addEventListener("click", openQueue);
  $("#closeQueue").addEventListener("click", closeQueue);
  $("#overlay").addEventListener("click", closeQueue);
  $("#queueFolderBtn").addEventListener("click", openMusicFolder);
  $("#folderBtn").addEventListener("click", openMusicFolder);
  $("#libraryFolderBtn").addEventListener("click", openMusicFolder);
  $("#openFolderBtn").addEventListener("click", openMusicFolder);
  $("#hideUnplayableBtn").addEventListener("click", () => {
    state.hideUnplayable = !state.hideUnplayable;
    localStorage.setItem("shiyin.hideUnplayable", state.hideUnplayable ? "1" : "0");
    $("#hideUnplayableBtn").textContent = state.hideUnplayable ? "已隐藏无法试听" : "显示全部";
    renderResults();
    updateSearchMeta();
  });
  $("#hideUnplayableBtn").textContent = state.hideUnplayable ? "已隐藏无法试听" : "显示全部";
  $("#libraryFilter").addEventListener("input", (event) => {
    state.libraryFilter = event.target.value.trim();
    renderLibrary();
  });
  $("#localFilter").addEventListener("input", (event) => {
    state.localFilter = event.target.value.trim();
    renderLocal();
  });
  $("#scanLocalBtn").addEventListener("click", () => loadLocalSongs(true));
  $("#pickFolderBtn").addEventListener("click", async () => {
    var _a, _b;
    if ((_a = window.ShiYinNative) == null ? void 0 : _a.pickFolder) {
      window.ShiYinNative.pickFolder();
    } else if ((_b = window.musicDock) == null ? void 0 : _b.pickFolder) {
      const path = await window.musicDock.pickFolder();
      if (path) {
        await api("api/local/folders", { method: "POST", body: JSON.stringify({ path }) });
        loadLocalSongs(true);
      }
    } else {
      toast("当前版本不支持选目录", "请使用拾音 Android 版。", "error");
    }
  });
  $("#clearFoldersBtn").addEventListener("click", async () => {
    await api("api/local/folders", { method: "DELETE", body: "{}" });
    loadLocalSongs(true);
  });
  $("#localList").addEventListener("click", handleLocalAction);
  window.onShiyinFolderPicked = () => loadLocalSongs(true);
  $("#settingsForm").addEventListener("submit", saveSettings);
  $("#checkUpdateBtn").addEventListener("click", () => checkUpdate(true));
  $("#libraryList").addEventListener("click", handleLibraryAction);
  $("#playlistBtn").addEventListener("click", openPlaylistModal);
  $("#modalClose").addEventListener("click", closeModal);
  $("#modalLayer").addEventListener("click", (event) => {
    if (event.target.id === "modalLayer") closeModal();
  });
  $("#playerToggle").addEventListener("click", togglePlayback);
  $("#playerClose").addEventListener("click", closePlayer);
  $("#playerLyrics").addEventListener("click", toggleLyrics);
  initLyricsDrag();
  const audio = $("#audio");
  audio.addEventListener("play", () => {
    $("#playerToggle").replaceChildren(icon("pause"));
    $("#playerToggle").setAttribute("aria-label", "暂停");
    document.body.classList.add("is-playing");
  });
  audio.addEventListener("pause", () => {
    $("#playerToggle").replaceChildren(icon("play"));
    $("#playerToggle").setAttribute("aria-label", "播放");
    document.body.classList.remove("is-playing");
  });
  document.addEventListener("keydown", (event) => {
    var _a;
    const tag = (_a = document.activeElement) == null ? void 0 : _a.tagName;
    const typing = tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT";
    if (event.key === "/" && !typing) {
      event.preventDefault();
      switchView("search");
      $("#searchInput").focus();
    }
    if (event.key === "Escape") {
      if (!$("#modalLayer").hidden) closeModal();
      else if ($("#queueDrawer").classList.contains("is-open")) closeQueue();
      else if (state.view === "now") switchView("search");
    }
    if (event.code === "Space" && !typing && tag !== "BUTTON" && state.playing && $("#modalLayer").hidden) {
      event.preventDefault();
      togglePlayback();
    }
  });
  window.addEventListener("hashchange", routeFromHash);
}
function buildSuggestions() {
  const container = $("#suggestions");
  container.replaceChildren();
  for (const keyword of SUGGESTIONS) {
    container.append(el("button", { type: "button", dataset: { q: keyword }, text: keyword }));
  }
}
async function loadSources() {
  try {
    const payload = await api("api/sources");
    state.sources = payload.sources;
    let saved = null;
    try {
      saved = JSON.parse(localStorage.getItem("musicdock.sources") || "null");
    } catch (e) {
      saved = null;
    }
    const valid = new Set(state.sources.map((source) => source.key));
    const initial = Array.isArray(saved) ? saved.filter((key) => valid.has(key)) : null;
    let known = null;
    try {
      known = JSON.parse(localStorage.getItem("musicdock.sources.known") || "null");
    } catch (e) {
      known = null;
    }
    let merged = initial;
    if (initial && initial.length) {
      const seen = new Set(Array.isArray(known) ? known : initial);
      for (const source of state.sources) {
        if (!seen.has(source.key) && source.default_enabled && !merged.includes(source.key)) {
          merged = [...merged, source.key];
        }
      }
    }
    state.enabled = new Set(
      merged && merged.length ? merged : state.sources.filter((source) => source.default_enabled).map((source) => source.key)
    );
    localStorage.setItem("musicdock.sources.known", JSON.stringify(state.sources.map((source) => source.key)));
    if (merged && merged.length) localStorage.setItem("musicdock.sources", JSON.stringify(merged));
    if (!state.enabled.size) state.enabled.add(state.sources[0].key);
    renderSourceFilter();
    renderSourceBoard();
    renderSourceNotes();
  } catch (error) {
    toast("音源列表加载失败", error.message, "error");
  }
}
async function loadSettings() {
  try {
    const settings = await api("api/settings");
    state.settings = settings;
    $("#saveDir").value = settings.save_dir;
    $("#concurrency").value = String(settings.concurrency);
    $("#mirrorToggle").checked = settings.mirror_enabled;
    const quality = localStorage.getItem("musicdock.quality");
    state.quality = quality || settings.quality_pref || "lossless";
    $("#qualitySelect").value = state.quality;
    $("#defaultQuality").value = settings.quality_pref || "lossless";
    $("#versionText").textContent = "v".concat(settings.version);
  } catch (error) {
    toast("设置加载失败", error.message, "error");
  }
}
async function refreshLibraryStats() {
  try {
    const payload = await api("api/library?limit=1");
    const stats = payload.stats || { count: 0, size: 0 };
    $("#libraryStats").textContent = stats.count ? "".concat(stats.count, " 首 · ").concat(fmtBytes(stats.size)).concat(state.settings ? " · ".concat(state.settings.save_dir) : "") : "还没有下载记录。";
  } catch (e) {
  }
}
function renderSourceFilter() {
  const container = $("#sourceFilter");
  container.replaceChildren();
  for (const source of state.sources) {
    const on = state.enabled.has(source.key);
    const chip = el(
      "button",
      {
        type: "button",
        class: "chip ".concat(on ? "is-on" : "is-off"),
        dataset: { source: source.key },
        title: source.note,
        "aria-pressed": on ? "true" : "false"
      },
      el("span", { class: "dot", style: "--c:".concat(safeColor(source.accent)) }),
      source.short
    );
    container.append(chip);
  }
}
function renderSourceBoard() {
  var _a;
  const board = $("#sourceBoard");
  board.replaceChildren();
  for (const source of state.sources) {
    const status = state.search.status[source.key] || {};
    let uiState = "idle";
    let label = "待命";
    if (!state.enabled.has(source.key)) {
      uiState = "off";
      label = "关闭";
    } else if (state.search.active && !status.done) {
      uiState = status.error ? "error" : "busy";
      label = status.error ? "失败" : "搜索中";
    } else if (status.done) {
      uiState = status.error ? "error" : "ok";
      label = status.error ? "失败" : "".concat((_a = status.count) != null ? _a : 0, " 首");
    }
    board.append(
      el(
        "li",
        { dataset: { state: uiState }, title: status.error || source.note || "" },
        el("span", { class: "dot" }),
        el("span", { class: "b-name", text: source.name }),
        el("span", { class: "b-state", text: label })
      )
    );
  }
  const enabled = state.sources.filter((source) => state.enabled.has(source.key));
  if (state.search.active) {
    const done = enabled.filter((source) => {
      var _a2;
      return (_a2 = state.search.status[source.key]) == null ? void 0 : _a2.done;
    }).length;
    $("#sourceSummary").textContent = "".concat(done, "/").concat(enabled.length, " 已返回");
  } else if (state.search.done) {
    $("#sourceSummary").textContent = "".concat(state.search.total, " 首");
  } else {
    $("#sourceSummary").textContent = "".concat(enabled.length, " / ").concat(state.sources.length, " 启用");
  }
}
function renderSourceNotes() {
  const list = $("#sourceNotes");
  list.replaceChildren();
  for (const source of state.sources) {
    list.append(
      el(
        "li",
        {},
        el("span", { class: "dot", style: "--c:".concat(safeColor(source.accent)) }),
        el("span", { class: "name", text: source.name }),
        el("span", { text: source.note || (source.supports_lossless ? "支持无损" : "公开音源") })
      )
    );
  }
}
function toggleSource(key) {
  if (state.enabled.has(key)) {
    if (state.enabled.size === 1) {
      toast("至少保留一个音源", "全部关掉就搜不了歌了。", "error");
      return;
    }
    state.enabled.delete(key);
  } else {
    state.enabled.add(key);
  }
  localStorage.setItem("musicdock.sources", JSON.stringify([...state.enabled]));
  renderSourceFilter();
  renderSourceBoard();
}
function visibleResults() {
  return state.order.map((uid) => state.results.get(uid)).filter(Boolean).filter((item) => !state.hideUnplayable || !state.unplayable.has(item.uid));
}
function markUnplayable(uid) {
  if (!uid) return;
  state.unplayable.add(uid);
  if (state.unplayable.size > 500) {
    state.unplayable = new Set([...state.unplayable].slice(-500));
  }
  try {
    localStorage.setItem("shiyin.unplayable", JSON.stringify([...state.unplayable]));
  } catch (e) {
  }
  if (state.view === "search") renderResults();
}
let preflightToken = 0;
async function preflightResults() {
  const token = ++preflightToken;
  const uids = state.order.slice(0, 20).filter((uid) => !state.unplayable.has(uid));
  if (!uids.length) return;
  try {
    const payload = await api("api/preview-check", {
      method: "POST",
      body: JSON.stringify({ uids })
    });
    if (token !== preflightToken) return;
    const map = payload.results || {};
    let hidden = 0;
    for (const [uid, ok] of Object.entries(map)) {
      if (ok === false && !state.unplayable.has(uid)) {
        state.unplayable.add(uid);
        hidden++;
      }
    }
    if (hidden) {
      try {
        localStorage.setItem("shiyin.unplayable", JSON.stringify([...state.unplayable].slice(-500)));
      } catch (e) {
      }
      if (state.view === "search") renderResults();
      updateSearchMeta();
    }
  } catch (e) {
  }
}
function runSearch(keyword) {
  var _a;
  saveSearchHistory(keyword);
  (_a = state.searchSource) == null ? void 0 : _a.close();
  document.body.classList.add("has-search");
  const url = new URL(location.href);
  url.searchParams.set("q", keyword);
  history.replaceState(null, "", url);
  state.search = {
    active: true,
    done: false,
    keyword,
    total: 0,
    expected: state.enabled.size,
    status: {}
  };
  resultsWindow.clear();
  state.results.clear();
  state.order = [];
  state.selected.clear();
  state.animatedRows.clear();
  updateSelectionBar();
  document.body.classList.add("is-searching");
  $(".source-board").open = false;
  $("#searchBtn").disabled = true;
  $("#searchBtn").textContent = "搜索中";
  renderSourceBoard();
  renderResults();
  updateSearchMeta();
  const keys = [...state.enabled].join(",");
  const source = new EventSource(
    "api/search/stream?q=".concat(encodeURIComponent(keyword), "&sources=").concat(encodeURIComponent(keys), "&limit=12")
  );
  state.searchSource = source;
  let received = false;
  source.onmessage = (event) => {
    var _a2;
    if (source !== state.searchSource) return;
    let payload;
    try {
      payload = JSON.parse(event.data);
    } catch (e) {
      return;
    }
    if (payload.type === "start") {
      for (const item of payload.sources) {
        state.search.status[item.key] = { done: false, count: 0, error: null };
      }
      renderSourceBoard();
      return;
    }
    if (payload.type === "result") {
      received = true;
      state.search.status[payload.source] = {
        done: true,
        count: payload.count,
        error: payload.error,
        ms: payload.ms
      };
      if ((_a2 = payload.tracks) == null ? void 0 : _a2.length) {
        for (const track of payload.tracks) {
          if (!state.results.has(track.uid)) {
            state.results.set(track.uid, track);
            state.order.push(track.uid);
          }
        }
      }
      state.search.total = state.order.length;
      sortResults();
      renderSourceBoard();
      renderResults();
      updateSearchMeta();
      return;
    }
    if (payload.type === "done") {
      finishSearch();
      return;
    }
    if (payload.type === "error") {
      finishSearch(payload.message);
    }
  };
  source.onerror = () => {
    if (!state.search.active || source !== state.searchSource) return;
    source.close();
    if (!received) fallbackSearch(keyword);
    else finishSearch("连接中断，已收到部分结果");
  };
}
async function fallbackSearch(keyword) {
  const owner = state.search;
  try {
    const keys = [...state.enabled].join(",");
    const payload = await api(
      "api/search?q=".concat(encodeURIComponent(keyword), "&sources=").concat(encodeURIComponent(keys), "&limit=12")
    );
    if (owner !== state.search) return;
    for (const [key, result] of Object.entries(payload.results)) {
      state.search.status[key] = { done: true, count: result.count, error: result.error, ms: result.ms };
      for (const track of result.tracks) {
        if (!state.results.has(track.uid)) {
          state.results.set(track.uid, track);
          state.order.push(track.uid);
        }
      }
    }
    state.search.total = state.order.length;
    sortResults();
    finishSearch();
  } catch (error) {
    if (owner === state.search) finishSearch(error.message);
  }
}
function finishSearch(message = "") {
  var _a;
  state.search.active = false;
  state.search.done = true;
  (_a = state.searchSource) == null ? void 0 : _a.close();
  state.searchSource = null;
  document.body.classList.remove("is-searching");
  $("#searchBtn").disabled = false;
  $("#searchBtn").textContent = "搜索";
  renderSourceBoard();
  renderResults();
  updateSearchMeta(message);
  preflightResults();
  if (!state.order.length) {
    toast("没有找到结果", "换个关键词，或者少开几个音源再试。", "error");
  }
}
function updateSearchMeta(message = "") {
  const meta = $("#searchMeta");
  meta.replaceChildren();
  const enabledCount = state.enabled.size;
  if (state.search.active) {
    meta.append(el("span", { class: "spinner" }));
    const done = Object.values(state.search.status).filter((item) => item.done).length;
    meta.append(
      el("span", { class: "meta-strong", text: "正在搜索「".concat(state.search.keyword, "」") }),
      el("span", { text: "已收到 ".concat(state.search.total, " 首 · ").concat(done, "/").concat(enabledCount, " 个音源返回") })
    );
    return;
  }
  if (state.search.done) {
    const failed = Object.entries(state.search.status).filter(([, value]) => value.error);
    meta.append(
      el("span", { class: "meta-strong", text: "「".concat(state.search.keyword, "」") }),
      el("span", { text: "".concat(state.search.total, " 首") })
    );
    if (failed.length) {
      meta.append(
        el("span", {
          text: "".concat(failed.length, " 个音源失败"),
          title: failed.map(([key, value]) => "".concat(sourceMeta(key).name, ": ").concat(value.error)).join("\n")
        })
      );
    }
    if (state.hideUnplayable && state.unplayable.size) {
      const hidden = state.order.filter((uid) => state.unplayable.has(uid)).length;
      if (hidden) meta.append(el("span", { text: "已隐藏 ".concat(hidden, " 首无法试听") }));
    }
    if (message) meta.append(el("span", { text: message }));
  }
}
const resultsWindow = new SongRows("#results", 69, trackRow, (row, track) => {
  var _a;
  const checked = state.selected.has(track.uid);
  row.classList.toggle("is-selected", checked);
  row.classList.toggle("is-playing", ((_a = state.playing) == null ? void 0 : _a.uid) === track.uid);
  const box = row.querySelector(".row-check");
  if (box.checked !== checked) box.checked = checked;
});
function syncSelectAll() {
  const box = $("#selectAll");
  if (box) {
    box.checked = state.order.length > 0 && state.selected.size === state.order.length;
    box.indeterminate = state.selected.size > 0 && !box.checked;
  }
}
function renderResults() {
  const container = $("#results");
  if (state.view !== "search") {
    if (container.childElementCount) resultsWindow.clear();
    return;
  }
  if (!state.order.length) resultsWindow.clear();
  container.classList.toggle(
    "is-empty",
    !state.order.length && !state.search.active && !state.search.done
  );
  if (state.search.active && !state.order.length) {
    for (let i = 0; i < 5; i += 1) container.append(skeletonRow(i));
    return;
  }
  if (!state.order.length) {
    if (state.search.done) {
      container.append(emptyResults());
    } else {
      container.append(blankTemplate.cloneNode(true));
    }
    return;
  }
  resultsWindow.show(visibleResults(), resultHead);
  syncSelectAll();
}
function resultHead() {
  const allSelected = visibleResults().every((track) => state.selected.has(track.uid));
  return el(
    "div",
    { class: "result-head" },
    el(
      "label",
      { class: "check" },
      el("input", {
        type: "checkbox",
        id: "selectAll",
        checked: allSelected,
        "aria-label": "全选当前结果"
      })
    ),
    el("span", { text: "歌曲" }),
    el("span", { text: "专辑" }),
    el("span", { text: "时长" }),
    el("span", { text: "音质" }),
    el("span", { text: "音源" }),
    el("span", { text: "操作", style: "text-align:right" })
  );
}
function trackRow(track, index = 0) {
  var _a;
  const meta = sourceMeta(track.source);
  const selected = state.selected.has(track.uid);
  const playing = ((_a = state.playing) == null ? void 0 : _a.uid) === track.uid;
  const isNew = !state.animatedRows.has(track.uid);
  if (isNew) state.animatedRows.add(track.uid);
  const row = el("div", {
    class: "track-row".concat(selected ? " is-selected" : "").concat(playing ? " is-playing" : "").concat(isNew ? " row-enter" : ""),
    dataset: { uid: track.uid },
    style: "--i:".concat(Math.min(index, 12))
  });
  row.append(
    el(
      "label",
      { class: "check" },
      el("input", {
        type: "checkbox",
        class: "row-check",
        checked: selected,
        "aria-label": "选择 ".concat(track.title)
      })
    ),
    el(
      "div",
      { class: "track-main" },
      coverNode(track, "cover"),
      el(
        "div",
        { class: "track-text" },
        el("span", { class: "t-title", text: track.title, title: track.title }),
        el("span", { class: "t-artist", text: track.artist_text, title: track.artist_text })
      )
    ),
    el("div", { class: "t-album", text: track.album || "—", title: track.album || "" }),
    el("div", { class: "t-duration", text: track.duration ? fmtDuration(track.duration) : "—" }),
    el(
      "div",
      { class: "col-quality" },
      el("span", {
        class: "badge q-".concat(track.max_quality),
        text: track.max_quality === "flac" ? "无损" : track.max_quality_label
      })
    ),
    el(
      "div",
      { class: "col-source" },
      el(
        "span",
        { class: "source-pill" },
        el("span", { class: "dot", style: "--c:".concat(safeColor(meta.accent)) }),
        meta.short
      )
    ),
    el(
      "div",
      { class: "row-actions" },
      el(
        "button",
        {
          type: "button",
          class: "row-btn",
          dataset: { act: "preview" },
          title: "试听",
          "aria-label": "试听 ".concat(track.title)
        },
        icon("play")
      ),
      el(
        "button",
        {
          type: "button",
          class: "row-btn is-accent",
          dataset: { act: "download" },
          title: "下载",
          "aria-label": "下载 ".concat(track.title)
        },
        icon("download")
      )
    )
  );
  return row;
}
function skeletonRow(index) {
  return el(
    "div",
    { class: "skeleton-row" },
    el("span"),
    el(
      "div",
      { class: "track-main" },
      el("span", { class: "sk sk-cover" }),
      el("div", { style: "flex:1" }, el("div", { class: "sk sk-title" }), el("div", { class: "sk sk-sub" }))
    ),
    el("span", { class: "sk sk-album" }),
    el("span", { class: "sk sk-duration" }),
    el("span", { class: "sk sk-quality" }),
    el("span", { class: "sk sk-source" }),
    el("span")
  );
}
function emptyResults() {
  return el(
    "div",
    { class: "blank-state" },
    el(
      "div",
      { class: "blank-art", "aria-hidden": "true" },
      ...[28, 54, 42, 72, 46, 62, 34, 58, 40, 68, 44, 60].map(
        (height) => el("span", { style: "--h:".concat(height, "%") })
      )
    ),
    el("h2", { text: "没有找到" }),
    el("p", { text: "换个关键词试试，或者打开更多音源。" }),
    el(
      "div",
      { class: "suggestions" },
      ...SUGGESTIONS.slice(0, 3).map(
        (keyword) => el("button", { type: "button", dataset: { q: keyword }, text: keyword })
      )
    )
  );
}
function coverNode(track, className) {
  if (track.cover_url && /^https?:\/\//i.test(track.cover_url)) {
    const image = el("img", {
      class: className,
      src: track.cover_url,
      alt: "",
      loading: "lazy",
      referrerpolicy: "no-referrer"
    });
    image.addEventListener("error", () => {
      image.replaceWith(fallbackCover(className));
    }, { once: true });
    return image;
  }
  return fallbackCover(className);
}
function fallbackCover(className) {
  return el("div", { class: "".concat(className, " cover-fallback") }, icon("music"));
}
function updateSelectionBar() {
  syncSelectAll();
  const bar = $("#selectionBar");
  const count = state.selected.size;
  bar.hidden = count === 0;
  $("#selectionCount").textContent = String(count);
}
async function enqueueTracks(tracks) {
  if (!tracks.length) return;
  try {
    const payload = await api("api/downloads", {
      method: "POST",
      body: JSON.stringify({
        items: tracks.map((track) => ({ uid: track.uid })),
        quality: state.quality
      })
    });
    toast(
      "已加入队列",
      "".concat(payload.count, " 首 · ").concat(state.quality === "lossless" ? "无损优先" : state.quality === "standard" ? "标准音质" : "最高音质"),
      "success"
    );
    openQueue();
  } catch (error) {
    toast("加入队列失败", error.message, "error");
  }
}
function connectEvents() {
  const events = new EventSource("api/events");
  events.onmessage = (event) => {
    let payload;
    try {
      payload = JSON.parse(event.data);
    } catch (e) {
      return;
    }
    if (payload.type === "snapshot") {
      state.queue = payload.data;
      renderQueue();
      return;
    }
    if (payload.type === "job") {
      applyJob(payload.job);
      return;
    }
    if (payload.type === "library") {
      if (state.view === "library") loadLibrary();
      else refreshLibraryStats();
    }
  };
}
function applyJob(job) {
  const index = state.queue.active.findIndex((item) => item.id === job.id);
  if (index >= 0 && ACTIVE_STATES.has(job.status)) {
    state.queue.active[index] = job;
    const row = $("#queueActive").children[index];
    if (row && row.dataset.job === job.id) updateJobRow(row, job, true);
    return;
  }
  const wasDone = state.queue.recent.some((item) => item.id === job.id && item.status === job.status);
  state.queue.active = state.queue.active.filter((item) => item.id !== job.id);
  state.queue.recent = state.queue.recent.filter((item) => item.id !== job.id);
  if (ACTIVE_STATES.has(job.status)) {
    state.queue.active.unshift(job);
    if (state.queue.active.length > 1 && $("#queueDrawer").classList.contains("is-open")) {
      $("#queueActive").prepend(queueItem(job, true));
      updateQueueCount();
      return;
    }
  } else {
    state.queue.recent.unshift(job);
    state.queue.recent = state.queue.recent.slice(0, 30);
    if (!wasDone && job.status === "done") {
      toast("下载完成", "".concat(job.track.title, " · ").concat(job.quality_label), "success", 2600);
    }
    if (!wasDone && job.status === "failed") {
      toast("下载失败", "".concat(job.track.title, "：").concat(job.error), "error", 6200);
    }
  }
  renderQueue();
}
function updateQueueCount() {
  const activeCount = state.queue.active.length;
  $("#queueCount").hidden = activeCount === 0;
  $("#queueCount").textContent = String(activeCount);
  $("#queueSummary").textContent = activeCount ? "".concat(activeCount, " 个任务进行中") : state.queue.recent.length ? "队列空闲" : "还没有任务";
}
function renderQueue() {
  updateQueueCount();
  const activeContainer = $("#queueActive");
  const recentContainer = $("#queueRecent");
  activeContainer.replaceChildren();
  recentContainer.replaceChildren();
  if (!$("#queueDrawer").classList.contains("is-open")) return;
  if (!state.queue.active.length) {
    activeContainer.append(el("p", { class: "queue-empty", text: "队列空闲。搜索后点下载即可。" }));
  } else {
    const fragment = document.createDocumentFragment();
    for (const job of state.queue.active) fragment.append(queueItem(job, true));
    activeContainer.append(fragment);
  }
  if (!state.queue.recent.length) {
    recentContainer.append(el("p", { class: "queue-empty", text: "还没有完成的任务。" }));
  } else {
    for (const job of state.queue.recent.slice(0, 8)) recentContainer.append(queueItem(job, false));
  }
}
function updateJobRow(row, job, active) {
  const percent = Math.max(0, Math.min(100, Number(job.percent) || 0));
  const subtitle = active ? job.status === "downloading" ? "".concat(fmtBytes(job.bytes_done), " / ").concat(fmtBytes(job.bytes_total), " · ").concat(fmtSpeed(job.speed) || "连接中") : job.status_text : job.status === "done" ? "".concat(job.quality_label || "", " · ").concat(fmtBytes(job.bytes_done)) : job.error || job.status_text;
  row.querySelector(".q-sub").textContent = "".concat(job.track.artist_text, " · ").concat(subtitle);
  if (active) {
    row.querySelector(".q-progress span").style.width = percent + "%";
    row.querySelector(".q-meta span:first-child").textContent = job.status === "downloading" ? percent.toFixed(1) + "%" : job.status_text;
    row.querySelector(".q-meta span:last-child").textContent = job.note || job.quality_label || "";
  }
}
function queueItem(job, active) {
  const item = el(
    "div",
    { class: "queue-item", dataset: { job: job.id } },
    coverNode(job.track, "cover"),
    el(
      "div",
      { style: "min-width:0" },
      el("div", { class: "q-title", text: job.track.title, title: job.track.title }),
      el("div", { class: "q-sub" }),
      active ? el(
        "div",
        {},
        el("div", { class: "q-progress" }, el("span")),
        el("div", { class: "q-meta" }, el("span"), el("span"))
      ) : null
    ),
    active ? el(
      "button",
      {
        type: "button",
        class: "icon-btn q-cancel",
        title: "取消",
        "aria-label": "取消下载",
        onclick: () => cancelJob(job.id)
      },
      icon("close")
    ) : el("span", { title: job.path || "", style: "align-self:center;color:var(--faint);font-size:10px;text-align:right" }, job.status === "done" ? "完成" : "失败")
  );
  updateJobRow(item, job, active);
  return item;
}
async function cancelJob(jobId) {
  try {
    await api("api/downloads/".concat(jobId), { method: "DELETE" });
  } catch (error) {
    toast("取消失败", error.message, "error");
  }
}
function openQueue() {
  $("#queueDrawer").classList.add("is-open");
  $("#queueDrawer").setAttribute("aria-hidden", "false");
  $("#overlay").hidden = false;
  document.body.classList.add("drawer-open");
  renderQueue();
}
function closeQueue() {
  $("#queueDrawer").classList.remove("is-open");
  $("#queueDrawer").setAttribute("aria-hidden", "true");
  $("#overlay").hidden = true;
  document.body.classList.remove("drawer-open");
  renderQueue();
}
async function openMusicFolder() {
  var _a;
  if ((_a = window.ShiYinNative) == null ? void 0 : _a.pickFolder) {
    switchView("local");
    return;
  }
  try {
    await api("api/open-folder", { method: "POST", body: "{}" });
  } catch (error) {
    toast("无法打开目录", error.message, "error");
  }
}
const libraryWindow = new SongRows("#libraryList", 69, libraryRow);
let indexedSongs = null, searchTexts = [];
let libraryRequest = 0;
function filteredLibrary() {
  const keyword = state.libraryFilter.toLowerCase();
  if (!keyword) return state.library;
  if (indexedSongs !== state.library) {
    indexedSongs = state.library;
    searchTexts = indexedSongs.map((item) => [item.title, item.artist_text, item.album || ""].join(" ").toLowerCase());
  }
  return indexedSongs.filter((_, i) => searchTexts[i].includes(keyword));
}
async function loadLibrary() {
  const request = ++libraryRequest;
  const container = $("#libraryList");
  if (!state.library.length) {
    container.replaceChildren(
      ...Array.from({ length: 4 }, () => skeletonRow(0))
    );
  }
  try {
    const payload = await api("api/library?limit=500");
    if (state.view !== "library" || request !== libraryRequest) return;
    state.library = payload.items;
    const stats = payload.stats || { count: 0, size: 0 };
    $("#libraryStats").textContent = stats.count ? "".concat(stats.count, " 首 · ").concat(fmtBytes(stats.size)).concat(state.settings ? " · ".concat(state.settings.save_dir) : "") : "还没有下载记录。";
    renderLibrary();
  } catch (error) {
    if (state.view !== "library" || request !== libraryRequest) return;
    libraryWindow.clear();
    container.replaceChildren(el("p", { class: "queue-empty", text: "曲库加载失败：".concat(error.message) }));
  }
}
function renderLibrary() {
  const container = $("#libraryList");
  const items = filteredLibrary();
  if (!items.length) {
    libraryWindow.clear();
    container.append(
      el(
        "div",
        { class: "library-empty" },
        el("h2", { text: state.library.length ? "没有匹配的曲目" : "曲库还是空的" }),
        el("p", {
          text: state.library.length ? "换个筛选词试试。" : "去搜索页找一首歌，下载后会出现在这里。"
        }),
        state.library.length ? null : el(
          "button",
          { class: "btn btn-primary", type: "button", onclick: () => switchView("search") },
          "去搜索"
        )
      )
    );
    return;
  }
  libraryWindow.show(
    items,
    () => el(
      "div",
      { class: "lib-head" },
      el("span", { text: "歌曲" }),
      el("span", { text: "音质" }),
      el("span", { text: "音源" }),
      el("span", { text: "大小" }),
      el("span", { text: "下载时间" }),
      el("span", { text: "操作", style: "text-align:right" })
    )
  );
}
function libraryRow(item) {
  const meta = sourceMeta(item.source);
  const row = el("div", { class: "lib-row", dataset: { id: String(item.id) } });
  row.append(
    el(
      "div",
      { class: "track-main" },
      coverNode({ cover_url: item.cover_url }, "cover"),
      el(
        "div",
        { class: "track-text" },
        el("span", { class: "t-title", text: item.title, title: item.title }),
        el(
          "span",
          { class: "t-artist" },
          item.artist_text,
          item.exists === false ? el("span", { class: "lib-missing", text: " · 文件已丢失" }) : null
        )
      )
    ),
    el(
      "div",
      {},
      el("span", {
        class: "badge q-".concat(item.quality || "unknown"),
        text: item.quality === "flac" ? "无损" : item.quality === "320k" ? "320K" : item.quality === "128k" ? "128K" : "未知"
      })
    ),
    el(
      "div",
      { class: "lib-source" },
      el(
        "span",
        { class: "source-pill" },
        el("span", { class: "dot", style: "--c:".concat(safeColor(meta.accent)) }),
        meta.short
      )
    ),
    el("div", { class: "lib-size", text: fmtBytes(item.size) }),
    el("div", { class: "lib-date", text: (item.created_at || "").replace("T", " ").slice(0, 16) }),
    el(
      "div",
      { class: "row-actions" },
      el(
        "button",
        { type: "button", class: "row-btn", dataset: { lib: "play", id: String(item.id) }, title: "播放", "aria-label": "播放" },
        icon("play")
      ),
      el(
        "button",
        { type: "button", class: "row-btn", dataset: { lib: "cover", id: String(item.id) }, title: "下载专辑封面", "aria-label": "下载专辑封面" },
        icon("download")
      ),
      el(
        "button",
        { type: "button", class: "row-btn", dataset: { lib: "reveal", id: String(item.id) }, title: state.isWindows ? "在资源管理器中显示" : state.isMac ? "在 Finder 中显示" : "在文件管理器中显示", "aria-label": "在文件夹中显示" },
        icon("folder")
      ),
      el(
        "button",
        { type: "button", class: "row-btn", dataset: { lib: "delete", id: String(item.id) }, title: "删除", "aria-label": "删除" },
        icon("trash")
      )
    )
  );
  return row;
}
function coverFilename(header, fallback) {
  if (!header) return fallback;
  const utf8 = header.match(/filename\*=UTF-8''([^;]+)/i);
  if (utf8) {
    try {
      return decodeURIComponent(utf8[1]);
    } catch (e) {
      return fallback;
    }
  }
  const plain = header.match(/filename="?([^";]+)"?/i);
  return plain ? plain[1] : fallback;
}
async function handleLibraryAction(event) {
  const button = event.target.closest("[data-lib]");
  if (!button) return;
  const id = Number(button.dataset.id);
  const item = state.library.find((entry) => entry.id === id);
  if (!item) return;
  if (button.dataset.lib === "play") {
    playLibraryItem(item);
    return;
  }
  if (button.dataset.lib === "cover") {
    try {
      const response = await fetch("api/library/".concat(id, "/cover"));
      if (!response.ok) {
        let detail = "这首没有可用封面";
        try {
          detail = (await response.json()).detail || detail;
        } catch (e) {
        }
        throw new Error(detail);
      }
      const blob = await response.blob();
      const objectUrl = URL.createObjectURL(blob);
      const link = document.createElement("a");
      link.href = objectUrl;
      link.download = coverFilename(
        response.headers.get("Content-Disposition"),
        "".concat(item.artist_text, " - ").concat(item.title, ".jpg")
      );
      document.body.append(link);
      link.click();
      link.remove();
      URL.revokeObjectURL(objectUrl);
      toast("封面已保存", item.title, "success");
    } catch (error) {
      toast("没有取到封面", error.message, "error");
    }
    return;
  }
  if (button.dataset.lib === "reveal") {
    try {
      await api("api/library/".concat(id, "/reveal"), { method: "POST", body: "{}" });
    } catch (error) {
      toast("无法定位文件", error.message, "error");
    }
    return;
  }
  if (button.dataset.lib === "delete") {
    const ok = await confirmDialog(
      "删除这首？",
      "会同时删除本地文件「".concat(item.title, "」。这个操作不能撤销。")
    );
    if (!ok) return;
    if (state.playing && state.playing.kind === "library" && state.playing.id === id) {
      closePlayer();
      await new Promise((resolve) => setTimeout(resolve, 150));
    }
    try {
      await api("api/library/".concat(id, "?delete_file=true"), { method: "DELETE" });
      state.library = state.library.filter((entry) => entry.id !== id);
      deck.list = deck.list.filter((track) => track.kind !== "library" || track.id !== id);
      if (state.playing) deck.index = deck.list.indexOf(state.playing);
      renderLibrary();
      refreshLibraryStats();
      toast("已删除", item.title, "success");
    } catch (error) {
      toast("删除失败", error.message, "error");
    }
  }
}
function clampLyricsPosition() {
  const node = $("#lyricsFloat");
  if (node.hidden || !node.style.left) return;
  const left = Math.min(
    Math.max(0, parseFloat(node.style.left) || 0),
    Math.max(0, window.innerWidth - node.offsetWidth)
  );
  const top = Math.min(
    Math.max(0, parseFloat(node.style.top) || 0),
    Math.max(0, window.innerHeight - node.offsetHeight)
  );
  node.style.left = "".concat(left, "px");
  node.style.top = "".concat(top, "px");
}
function initLyricsDrag() {
  const node = $("#lyricsFloat");
  try {
    const saved = JSON.parse(localStorage.getItem(LYRICS_POS_KEY) || "null");
    if (saved && Number.isFinite(saved.left) && Number.isFinite(saved.top)) {
      node.style.transform = "none";
      node.style.left = "".concat(saved.left, "px");
      node.style.top = "".concat(saved.top, "px");
      clampLyricsPosition();
    }
  } catch (e) {
  }
  let dragging = false;
  let startX = 0;
  let startY = 0;
  let originLeft = 0;
  let originTop = 0;
  node.addEventListener("pointerdown", (event) => {
    if (event.button !== void 0 && event.button !== 0) return;
    const rect = node.getBoundingClientRect();
    dragging = true;
    node.classList.add("is-dragging");
    node.style.transform = "none";
    node.style.left = "".concat(rect.left, "px");
    node.style.top = "".concat(rect.top, "px");
    originLeft = rect.left;
    originTop = rect.top;
    startX = event.clientX;
    startY = event.clientY;
    try {
      node.setPointerCapture(event.pointerId);
    } catch (e) {
    }
    event.preventDefault();
  });
  node.addEventListener("pointermove", (event) => {
    if (!dragging) return;
    const left = Math.min(
      Math.max(0, originLeft + event.clientX - startX),
      Math.max(0, window.innerWidth - node.offsetWidth)
    );
    const top = Math.min(
      Math.max(0, originTop + event.clientY - startY),
      Math.max(0, window.innerHeight - node.offsetHeight)
    );
    node.style.left = "".concat(left, "px");
    node.style.top = "".concat(top, "px");
  });
  const finish = (event) => {
    if (!dragging) return;
    dragging = false;
    node.classList.remove("is-dragging");
    try {
      node.releasePointerCapture(event.pointerId);
    } catch (e) {
    }
    localStorage.setItem(
      LYRICS_POS_KEY,
      JSON.stringify({
        left: Math.round(parseFloat(node.style.left) || 0),
        top: Math.round(parseFloat(node.style.top) || 0)
      })
    );
  };
  node.addEventListener("pointerup", finish);
  node.addEventListener("pointercancel", finish);
  window.addEventListener("resize", clampLyricsPosition);
}
async function saveSettings(event) {
  event.preventDefault();
  try {
    const payload = await api("api/settings", {
      method: "PUT",
      body: JSON.stringify({
        save_dir: $("#saveDir").value.trim(),
        concurrency: Number($("#concurrency").value),
        mirror_enabled: $("#mirrorToggle").checked,
        quality_pref: $("#defaultQuality").value
      })
    });
    state.settings = __spreadValues(__spreadValues({}, state.settings || {}), payload);
    $("#qualitySelect").value = $("#defaultQuality").value;
    state.quality = $("#defaultQuality").value;
    localStorage.setItem("musicdock.quality", state.quality);
    toast("设置已保存", payload.restart_required ? "并发数会在重启服务后生效。" : "已立即生效。", "success");
    refreshLibraryStats();
  } catch (error) {
    toast("保存失败", error.message, "error");
  }
}
function openPlaylistModal() {
  const form = el(
    "form",
    { class: "playlist-form" },
    el("input", {
      type: "url",
      id: "playlistUrl",
      placeholder: "粘贴网易云 / 酷我 / QQ 音乐歌单链接",
      autocomplete: "off",
      spellcheck: "false"
    }),
    el("button", { class: "btn btn-primary", type: "submit" }, "解析")
  );
  const status = el("p", { class: "fine", text: "支持 music.163.com、kuwo.cn、y.qq.com 的公开歌单。" });
  const result = el("div");
  let requestId = 0;
  form.addEventListener("submit", async (event) => {
    event.preventDefault();
    const url = $("#playlistUrl").value.trim();
    if (!url) return;
    $("#modalFoot").replaceChildren();
    const current = ++requestId;
    status.textContent = "正在解析歌单…";
    result.replaceChildren();
    try {
      const payload = await api("api/playlist", {
        method: "POST",
        body: JSON.stringify({ url })
      });
      if (current !== requestId || !form.isConnected || $("#modalLayer").hidden) return;
      status.textContent = "".concat(payload.title, " · ").concat(payload.count, " 首");
      renderPlaylistResult(result, payload, status);
    } catch (error) {
      if (current !== requestId) return;
      status.textContent = "解析失败：".concat(error.message);
    }
  });
  openModal({ title: "导入歌单", body: el("div", {}, form, status, result) });
  setTimeout(() => {
    var _a;
    return (_a = $("#playlistUrl")) == null ? void 0 : _a.focus();
  }, 50);
}
function renderPlaylistResult(container, payload, status) {
  if (!payload.tracks.length) {
    container.append(el("p", { class: "fine", text: "这个歌单没有可下载的曲目。" }));
    return;
  }
  const selected = new Set(payload.tracks.map((track) => track.uid));
  const head = el(
    "div",
    { class: "playlist-result-head" },
    el("span", { text: "".concat(payload.count, " 首") }),
    el(
      "label",
      { class: "check", style: "gap:8px;color:var(--muted)" },
      el("input", {
        type: "checkbox",
        checked: true,
        "aria-label": "全选歌单曲目",
        onchange: (event) => {
          selected.clear();
          if (event.target.checked) payload.tracks.forEach((track) => selected.add(track.uid));
          $$(".pl-check", container).forEach((input) => {
            input.checked = event.target.checked;
          });
          $("#modalDownload").textContent = "下载 ".concat(selected.size, " 首");
        }
      }),
      "全选"
    )
  );
  const list = el("div", { class: "playlist-list" });
  for (const track of payload.tracks) {
    const checkbox = el("input", {
      type: "checkbox",
      class: "pl-check",
      checked: true,
      "aria-label": "选择 ".concat(track.title),
      onchange: (event) => {
        if (event.target.checked) selected.add(track.uid);
        else selected.delete(track.uid);
        $("#modalDownload").textContent = "下载 ".concat(selected.size, " 首");
      }
    });
    list.append(
      el(
        "div",
        { class: "playlist-item" },
        el("label", { class: "check" }, checkbox),
        el("span", { class: "pl-title", text: track.title, title: track.title }),
        el("span", { class: "pl-artist", text: track.artist_text })
      )
    );
  }
  container.replaceChildren(head, list);
  const foot = $("#modalFoot");
  foot.replaceChildren(
    el("button", { class: "btn btn-ghost", type: "button", onclick: () => {
      const tracks = payload.tracks.filter((track) => selected.has(track.uid));
      if (!tracks.length) {
        status.textContent = "至少选一首。";
        return;
      }
      closeModal();
      startList(tracks.map((track) => __spreadProps(__spreadValues({}, track), { kind: "preview" })));
    } }, icon("play"), "播放所选"),
    el(
      "button",
      { class: "btn btn-primary", id: "modalDownload", type: "button" },
      "下载 ".concat(selected.size, " 首"),
      el("span", { style: "display:none" })
    )
  );
  $("#modalDownload").addEventListener("click", async () => {
    const tracks = payload.tracks.filter((track) => selected.has(track.uid));
    if (!tracks.length) {
      status.textContent = "至少选一首。";
      return;
    }
    await enqueueTracks(tracks);
    closeModal();
  });
}
function openModal({ title, body, footer = null, onClose = null }) {
  $("#modalTitle").textContent = title;
  $("#modalBody").replaceChildren(body);
  const foot = $("#modalFoot");
  foot.replaceChildren();
  if (footer) foot.append(...Array.isArray(footer) ? footer : [footer]);
  $("#modalLayer").hidden = false;
  document.body.classList.add("modal-open");
  $("#modalLayer").dataset.onClose = "";
  state.modalOnClose = onClose;
}
function closeModal() {
  $("#modalLayer").hidden = true;
  document.body.classList.remove("modal-open");
  const callback = state.modalOnClose;
  state.modalOnClose = null;
  $("#modalBody").replaceChildren();
  $("#modalFoot").replaceChildren();
  if (typeof callback === "function") callback();
}
function confirmDialog(title, message, confirmLabel = "确认删除") {
  return new Promise((resolve) => {
    let settled = false;
    const finish = (value) => {
      if (settled) return;
      settled = true;
      closeModal();
      resolve(value);
    };
    openModal({
      title,
      body: el("p", { style: "margin:0;color:var(--text-2);font-size:13px;line-height:1.8", text: message }),
      footer: [
        el("button", { class: "btn btn-ghost", type: "button", onclick: () => finish(false) }, "取消"),
        el("button", { class: "btn btn-danger", type: "button", onclick: () => finish(true) }, confirmLabel)
      ],
      onClose: () => finish(false)
    });
  });
}
function filteredLocal() {
  const kw = state.localFilter.toLowerCase();
  return state.localSongs.filter(
    (item) => !state.localUnplayable.has(item.id) && (!kw || [item.title, item.artist_text, item.album, item.origin].join(" ").toLowerCase().includes(kw))
  );
}
function markLocalUnplayable(id) {
  if (!id) return;
  state.localUnplayable.add(id);
  try {
    localStorage.setItem("shiyin.localUnplayable", JSON.stringify([...state.localUnplayable].slice(-1e3)));
  } catch (e) {
  }
  if (state.view === "local") renderLocal();
}
function localRow(item) {
  const row = el("div", { class: "lib-row", dataset: { lid: item.id } });
  row.append(
    el(
      "div",
      { class: "track-main" },
      coverNode({}, "cover"),
      el(
        "div",
        { class: "track-text" },
        el("span", { class: "t-title", text: item.title, title: item.title }),
        el(
          "span",
          { class: "t-artist" },
          item.artist_text ? item.artist_text + " · " : "",
          el("span", { class: "lib-origin", text: item.origin || "本地" })
        )
      )
    ),
    el("div", { class: "lib-size", text: fmtBytes(item.size || 0) }),
    el(
      "div",
      { class: "row-actions" },
      el("button", { type: "button", class: "row-btn", dataset: { local: "play", id: item.id }, title: "在拾音内播放", "aria-label": "播放" }, icon("play"))
    )
  );
  return row;
}
function renderLocal() {
  var _a;
  const container = $("#localList");
  const list = filteredLocal();
  if (!list.length) {
    const hint = state.localPermission === false ? "没有读取音频的权限。点下方按钮授权，或点「选目录」指定文件夹。" : "没有扫描到本地歌曲。点「扫描」重新读取，或点「选目录」指定文件夹。";
    container.replaceChildren(
      el(
        "div",
        { class: "blank-state" },
        el("h2", { text: "没有扫描到本地歌曲" }),
        el("p", { text: hint }),
        state.localPermission === false && ((_a = window.ShiYinNative) == null ? void 0 : _a.requestAudioPermission) ? el("button", {
          type: "button",
          class: "btn btn-primary",
          onclick: () => {
            window.ShiYinNative.requestAudioPermission();
            setTimeout(() => loadLocalSongs(true), 1500);
          }
        }, "授予读取音频权限") : null
      )
    );
    return;
  }
  container.replaceChildren(...list.map(localRow));
}
let localPollTimer = null;
function stopLocalPoll() {
  if (localPollTimer) {
    clearInterval(localPollTimer);
    localPollTimer = null;
  }
}
function showLocalProgress(stage, scanned, total, count) {
  const box = $("#localScanProgress");
  if (!box) return;
  box.hidden = false;
  const pct = total > 0 ? Math.min(100, Math.round(scanned / total * 100)) : 0;
  const fill = el("div", { class: "scan-progress-fill" + (total > 0 ? " determined" : "") });
  if (total > 0) fill.style.width = Math.max(4, pct) + "%";
  box.replaceChildren(
    el(
      "div",
      { class: "scan-progress" },
      el("span", { class: "scan-spinner" }),
      el(
        "div",
        { class: "scan-progress-info" },
        el("strong", { text: stage || "正在扫描本地歌曲" }),
        el("small", { text: total > 0 ? "已检查 ".concat(scanned, "/").concat(total, " · 已找到 ").concat(count, " 首") : "已找到 ".concat(count, " 首，正在继续读取…") }),
        el("div", { class: "scan-progress-bar" }, fill)
      ),
      el("span", { class: "scan-pct", text: total > 0 ? pct + "%" : "" })
    )
  );
}
function hideLocalProgress() {
  const box = $("#localScanProgress");
  if (box) box.hidden = true;
}
function applyLocalPayload(payload) {
  state.localSongs = payload.items || [];
  state.localPermission = payload.permission !== false;
  const folders = payload.folders || [];
  $("#localStats").textContent = "".concat(state.localSongs.length, " 首本地歌曲") + (folders.length ? " · 已选 ".concat(folders.length, " 个目录") : " · 点「选目录」可指定文件夹");
}
async function loadLocalSongs(force = false) {
  if (!force && state.localLoaded) {
    renderLocal();
    return;
  }
  stopLocalPoll();
  const container = $("#localList");
  container.replaceChildren(...Array.from({ length: 3 }, () => skeletonRow(0)));
  showLocalProgress("正在读取本地歌曲", 0, 0, state.localSongs.length);
  try {
    const payload = await api("api/local" + (force ? "?refresh=1" : ""), { timeout: 15e3 });
    applyLocalPayload(payload);
    if (!payload.scanning) {
      state.localLoaded = true;
      hideLocalProgress();
      renderLocal();
      return;
    }
    const p = payload.progress || {};
    showLocalProgress(p.stage || "正在扫描本地歌曲", p.scanned || 0, p.total || 0, state.localSongs.length);
    const started = Date.now();
    localPollTimer = setInterval(async () => {
      try {
        const prog = await api("api/local/progress", { timeout: 8e3 });
        if (prog.running) {
          showLocalProgress(prog.stage, prog.scanned || 0, prog.total || 0, prog.count || 0);
          if (Date.now() - started > 3e4) {
            stopLocalPoll();
            hideLocalProgress();
            renderLocal();
            toast("扫描耗时较长", "已显示当前结果，可点「扫描」重试。", "error");
          }
          return;
        }
        stopLocalPoll();
        const final = await api("api/local", { timeout: 15e3 });
        applyLocalPayload(final);
        state.localLoaded = true;
        hideLocalProgress();
        renderLocal();
      } catch (error) {
        stopLocalPoll();
        hideLocalProgress();
        renderLocal();
        toast("扫描中断", error.message, "error");
      }
    }, 350);
  } catch (error) {
    hideLocalProgress();
    container.replaceChildren(
      el(
        "div",
        { class: "blank-state" },
        el("h2", { text: "扫描失败" }),
        el("p", { text: error.message }),
        el("button", { type: "button", class: "btn btn-primary", onclick: () => loadLocalSongs(true) }, "重试")
      )
    );
  }
}
function handleLocalAction(event) {
  const button = event.target.closest("[data-local]");
  if (!button || button.dataset.local !== "play") return;
  const item = state.localSongs.find((x) => x.id === button.dataset.id);
  if (item) playLocalItem(item);
}
const SEARCH_HISTORY_KEY = "shiyin.searchHistory";
function searchHistory() {
  try {
    const raw = JSON.parse(localStorage.getItem(SEARCH_HISTORY_KEY) || "[]");
    return Array.isArray(raw) ? raw.filter((x) => typeof x === "string").slice(0, 10) : [];
  } catch (e) {
    return [];
  }
}
function saveSearchHistory(keyword) {
  const text = (keyword || "").trim();
  if (!text) return;
  const list = searchHistory().filter((x) => x !== text);
  list.unshift(text);
  localStorage.setItem(SEARCH_HISTORY_KEY, JSON.stringify(list.slice(0, 10)));
  renderSearchHistory();
}
function renderSearchHistory() {
  const box = $("#searchHistory");
  if (!box) return;
  const list = searchHistory();
  box.hidden = !list.length;
  if (!list.length) return;
  box.replaceChildren(
    el("span", { class: "history-label", text: "最近搜索" }),
    ...list.map((word) => el("button", { type: "button", text: word, onclick: () => runSearch(word) })),
    el("button", {
      type: "button",
      class: "history-clear",
      text: "清空",
      onclick: () => {
        localStorage.removeItem(SEARCH_HISTORY_KEY);
        renderSearchHistory();
      }
    })
  );
}
async function checkUpdate(manual = false) {
  try {
    if (manual) {
      const btn = $("#checkUpdateBtn");
      if (btn) {
        btn.disabled = true;
        btn.textContent = "检查中…";
      }
    }
    const info = await api("api/update" + (manual ? "?refresh=1" : ""));
    if (manual) {
      const btn = $("#checkUpdateBtn");
      if (btn) {
        btn.disabled = false;
        btn.textContent = "检查更新";
      }
    }
    if (!info || !info.has_update || !info.latest) {
      if (manual) toast("已是最新版本", "当前 v".concat((info == null ? void 0 : info.current) || "2.2.2"), "success");
      return;
    }
    if (!manual && localStorage.getItem("shiyin.ignoredVersion") === info.latest) return;
    const notes = (info.notes || "").split("\n").map((line) => line.replace(/^#+\s*/, "").trim()).filter((line) => line && !line.startsWith("---") && !/^[-\s]+$/.test(line)).slice(0, 8).join("\n");
    const body = el(
      "div",
      {},
      el("p", { text: "当前版本 ".concat(info.current, "，发现新版本 ").concat(info.latest, "。建议更新以获得新功能与修复。") }),
      notes ? el("pre", { class: "update-notes", text: notes }) : null
    );
    openModal({
      title: "发现新版本",
      body,
      footer: [
        el("button", {
          type: "button",
          class: "btn btn-ghost",
          onclick: () => {
            localStorage.setItem("shiyin.ignoredVersion", info.latest);
            closeModal();
          }
        }, "暂不更新"),
        el("button", {
          type: "button",
          class: "btn btn-primary",
          onclick: () => {
            closeModal();
            window.open(info.url || "https://github.com/anson55sky/MusicDockAndroid/releases/latest", "_blank", "noopener,noreferrer");
          }
        }, "立即更新")
      ],
      onClose: () => {
        localStorage.setItem("shiyin.ignoredVersion", info.latest);
      }
    });
  } catch (e) {
    if (manual) {
      const btn = $("#checkUpdateBtn");
      if (btn) {
        btn.disabled = false;
        btn.textContent = "检查更新";
      }
      toast("检查失败", "暂时无法连接更新服务器，请稍后再试。", "error");
    }
  }
}
function switchView(view) {
  if (!["now", "search", "library", "local", "settings"].includes(view)) view = "search";
  if (view === "now" && !state.playing) startList([sampleTrack], 0, false);
  document.body.dataset.view = view;
  const previous = state.view;
  state.view = view;
  if (previous === "library" && view !== previous) {
    libraryRequest++;
    libraryWindow.clear();
    state.library = [];
    indexedSongs = null;
    searchTexts = [];
  }
  $$(".view").forEach((section) => {
    section.hidden = section.id !== "view-".concat(view);
    if (section.hidden) section.classList.remove("view-enter");
  });
  if (view !== previous && (view === "search" || previous === "search")) renderResults();
  const activeView = $("#view-".concat(view));
  if (activeView && view !== previous) activeView.classList.add("view-enter");
  $$("button[data-view]").forEach((tab) => {
    tab.classList.toggle("is-active", tab.dataset.view === view);
  });
  if (location.hash !== "#".concat(view)) {
    const url = new URL(location.href);
    url.hash = view;
    history.replaceState(null, "", url);
  }
  if (view === "library") loadLibrary();
  if (view === "local") loadLocalSongs();
  if (view === "settings") loadSettings();
  window.scrollTo(0, 0);
}
function routeFromHash() {
  const view = location.hash.replace("#", "");
  switchView(["now", "search", "library", "local", "settings"].includes(view) ? view : location.search ? "search" : "now");
}
init();
