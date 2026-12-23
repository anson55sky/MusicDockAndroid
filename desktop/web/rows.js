// 长列表只挂载屏幕附近的行。筛选、全选和连续播放仍基于完整数组。
class SongRows {
  constructor(selector, rowHeight, create, update) {
    this.root = document.querySelector(selector);
    this.height = rowHeight;
    this.create = create;
    this.update = update;
    this.body = document.createElement("div");
    this.body.className = "song-window";
    this.cache = new Map();
    this.body.setAttribute("role","list");
    this.items = [];
    this.start = -1;
    this.end = -1;
    const schedule = () => {
      if (!this.items.length || this.frame) return;
      this.frame = requestAnimationFrame(() => {
        this.frame = 0;
        this.paint(false);
      });
    };
    window.addEventListener("scroll", schedule, {passive:true});
    window.addEventListener("resize", schedule);
    new ResizeObserver(schedule).observe(this.root);
  }

  clear() {
    cancelAnimationFrame(this.frame);
    this.frame = 0;
    this.start = this.end = -1;
    this.items = [];
    this.cache.clear();
    this.body.replaceChildren();
    this.root.replaceChildren();
    this.root.classList.remove("long-list");
  }

  show(items, header) {
    const previous = this.items;
    this.items = items;
    // 关键词变动但可见内容完全一致时，保留节点、焦点与已解码的缩略图。
    if (!this.update && this.end > 0 && previous.length === items.length) {
      let i = this.start;
      while (i < this.end && items[i] === previous[i]) i++;
      if (i === this.end) return;
    }
    if (this.body.parentNode !== this.root) this.root.replaceChildren(header(), this.body);
    this.root.classList.toggle("long-list", items.length > 40);
    this.paint(true);
  }

  paint(changed) {
    const {body, items, height, cache} = this;
    const count = items.length;
    if (!count) return;
    const top = count > 40 && window.scrollY > 0 ? Math.max(0, -body.getBoundingClientRect().top) : 0;
    const capacity = count > 40 ? Math.ceil(innerHeight / height) + 12 : count;
    const start = Math.max(0, Math.min(count - capacity, Math.floor(top / height) - 6));
    const end = Math.min(count, start + capacity);
    if (!changed && start === this.start && end === this.end) return;
    this.start = start;
    this.end = end;

    const visible = new Set(items.slice(start, end));
    for (const [item, row] of cache) {
      if (row.parentNode && !visible.has(item)) row.remove();
    }
    if (cache.size > capacity * 3) {
      for (const item of cache.keys()) if (!visible.has(item)) cache.delete(item);
    }

    let cursor = body.firstElementChild;
    for (let i = start; i < end; i++) {
      const item = items[i];
      let row = cache.get(item);
      if (!row) {
        row = this.create(item, i);
        row.setAttribute("role", "listitem");
        cache.set(item, row);
      }
      if (row !== cursor) body.insertBefore(row, cursor);
      else cursor = cursor.nextElementSibling;
      if (this.update) this.update(row, item);
      if (row.ariaPosInSet !== String(i+1)) row.ariaPosInSet = String(i+1);
      if (row.ariaSetSize !== String(count)) row.ariaSetSize = String(count);
    }
    const before = start * height + "px";
    const after = (count - end) * height + "px";
    if (body.style.paddingTop !== before) body.style.paddingTop = before;
    if (body.style.paddingBottom !== after) body.style.paddingBottom = after;
  }
}
