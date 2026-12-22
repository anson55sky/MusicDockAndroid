// LRC timestamps may repeat on a line. Combine rows at the same time (e.g. bilingual LRC).
function parseLyrics(input) {
  const text = String(input || "").replace(/^\uFEFF/, "");
  const offset = Number(text.match(/\[offset:\s*([+-]?\d+)\]/i)?.[1] || 0) / 1000;
  const stamp = /\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?\]/g;
  const times = new Map(), plain = [];
  for (const raw of text.split(/\r\n?|\n/)) {
    const words = raw.replace(stamp, "").replace(/^\[(?:ar|ti|al|by|au|offset|re|ve|length|tool):.*?\]/ig, "")
      .replace(/<\d+:\d+(?:\.\d+)?>/g, "").trim();
    if (!words) continue;
    plain.push(words);
    for (const [, min, sec, fraction] of raw.matchAll(stamp)) {
      const time = Math.max(0, Number(min) * 60 + Number(sec) + Number("0." + (fraction || 0)) - offset);
      if (!times.has(time)) times.set(time, new Set());
      times.get(time).add(words);
    }
  }
  if (!times.size) return plain.map(text => ({ time: null, text }));
  return [...times].sort(([a],[b]) => a-b).map(([time, rows]) => ({time, text: [...rows].join("\n")}));
}

function lyricRows(payload) {
  const data = payload.lyrics || payload;
  const lines = parseLyrics(data.lrc);
  if (!data.translated || lines[0]?.time == null) return lines;
  const translation = new Map(parseLyrics(data.translated).map(row => [row.time, row.text]));
  for (const line of lines) {
    const second = translation.get(line.time);
    if (second && second !== line.text) line.text += "\n" + second;
  }
  return lines;
}

function lineAt(lines, time) {
  let lo = 0, hi = lines.length;
  while (lo < hi) {
    const mid = (lo + hi) >> 1;
    if (lines[mid].time <= time + .045) lo = mid + 1;
    else hi = mid;
  }
  return lo - 1;
}

if (typeof module !== "undefined") module.exports = {parseLyrics, lyricRows, lineAt};
