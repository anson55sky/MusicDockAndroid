/* 旧版 WebView 兼容层（ES5 写法，必须最先加载）。
 * 部分国产 ROM / 未更新的系统 WebView 内核较旧（Chromium < 80）：
 * - 不支持 ?. / ??= 等新语法 -> 6 个业务脚本已用 esbuild 转译到 chrome58；
 * - 不支持 dvh / aspect-ratio / :is() / inset 等新 CSS -> 样式表已写回退；
 * - 缺少 replaceChildren / ResizeObserver / matchAll 等内置 API -> 这里补齐。
 */
(function () {
  var supportsDvh = false;
  try {
    supportsDvh = !!(window.CSS && CSS.supports && CSS.supports("height", "100dvh"));
  } catch (e) {}
  window.__shiyinLegacyWebView = !supportsDvh;

  // Chromium < 86：replaceChildren
  if (window.Element && !Element.prototype.replaceChildren) {
    var replaceChildren = function () {
      while (this.firstChild) this.removeChild(this.firstChild);
      for (var i = 0; i < arguments.length; i++) {
        var node = arguments[i];
        this.appendChild(node instanceof Node ? node : document.createTextNode(String(node)));
      }
    };
    Element.prototype.replaceChildren = replaceChildren;
    if (window.Document) Document.prototype.replaceChildren = replaceChildren;
    if (window.DocumentFragment) DocumentFragment.prototype.replaceChildren = replaceChildren;
  }

  // Chromium < 64：ResizeObserver（退化为窗口 resize + 首次回调）
  if (!window.ResizeObserver) {
    window.ResizeObserver = function (callback) {
      this._callback = callback;
      this._targets = [];
      var self = this;
      this._onResize = function () {
        try { self._callback(self._targets, self); } catch (e) {}
      };
      window.addEventListener("resize", this._onResize);
    };
    window.ResizeObserver.prototype.observe = function (target) {
      if (this._targets.indexOf(target) < 0) this._targets.push(target);
      var self = this;
      setTimeout(function () { self._onResize(); }, 0);
    };
    window.ResizeObserver.prototype.unobserve = function (target) {
      var i = this._targets.indexOf(target);
      if (i >= 0) this._targets.splice(i, 1);
    };
    window.ResizeObserver.prototype.disconnect = function () {
      window.removeEventListener("resize", this._onResize);
      this._targets = [];
    };
  }

  // Chromium < 66：AbortController（旧 fetch 不支持 signal 时也不会报错）
  if (!window.AbortController) {
    window.AbortController = function () {
      var listeners = [];
      this.signal = {
        aborted: false,
        addEventListener: function (type, fn) { if (type === "abort") listeners.push(fn); },
        removeEventListener: function (type, fn) {
          var i = listeners.indexOf(fn);
          if (i >= 0) listeners.splice(i, 1);
        }
      };
      this.abort = function () {
        if (this.signal.aborted) return;
        this.signal.aborted = true;
        for (var i = 0; i < listeners.length; i++) { try { listeners[i](); } catch (e) {} }
      };
    };
  }

  // Chromium < 73：String.prototype.matchAll
  if (!String.prototype.matchAll) {
    String.prototype.matchAll = function (regexp) {
      var flags = regexp.flags || "";
      if (flags.indexOf("g") < 0) flags += "g";
      var re = new RegExp(regexp.source, flags);
      var out = [];
      var m;
      while ((m = re.exec(this)) !== null) {
        out.push(m);
        if (m[0] === "") re.lastIndex += 1;
      }
      return out;
    };
  }

  // 旧内核的 AudioContext 带前缀
  if (!window.AudioContext && window.webkitAudioContext) window.AudioContext = window.webkitAudioContext;

  // 脚本错误可见化：老内核若仍不兼容，在屏幕底部直接显示原因，方便用户截图反馈
  window.addEventListener("error", function (event) {
    try {
      if (window.__shiyinErrorShown) return;
      window.__shiyinErrorShown = true;
      var box = document.createElement("div");
      box.setAttribute("style", "position:fixed;left:0;right:0;bottom:0;z-index:99999;background:#3a1111;color:#ffd9d9;font:12px/1.5 monospace;padding:10px 12px;white-space:pre-wrap;word-break:break-all;");
      box.textContent = "页面脚本出错：" + (event.message || event.error) +
        (event.filename ? "\n" + event.filename + ":" + event.lineno : "") +
        "\n" + navigator.userAgent;
      (document.body || document.documentElement).appendChild(box);
    } catch (e) {}
  });
})();
