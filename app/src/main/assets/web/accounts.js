function initAccounts() {
  const platforms = [
    ["netease","网易云音乐","云","#c63440","https://music.163.com/"],
    ["qq","QQ 音乐","QQ","#127c59","https://y.qq.com/"],
    ["kuwo","酷我音乐","我","#b0781d","https://www.kuwo.cn/"],
    ["kugou","酷狗音乐","K","#1677d1","https://www.kugou.com/"],
    ["5sing","5sing 原创音乐","5","#438743","https://5sing.kugou.com/index.html"]
  ];
  const bridge = window.musicDock;
  if (bridge?.mac) document.documentElement.classList.add("mac");
  function showAccounts() {
    const body = el("div", {}, el("p",{class:"platform-info",text: bridge ?
      "用手机扫描平台官方二维码，登录状态独立保存在本机。登录后可从网易云、QQ 音乐或酷我导入公开歌单。" :
      "将打开平台官网，请在官网完成登录。网页版可复制网易云、QQ 音乐或酷我的公开歌单链接，返回音乐坞导入。"}));
    for (const [key,name,letter,tone,url] of platforms) {
      const launch = el("button",{class:"btn btn-ghost",text:bridge ? "扫码登录" : "官网扫码",onclick:async () => {
        if (!bridge) return window.open(url,"_blank","noopener,noreferrer");
        try { await bridge.open(key); }
        catch { toast("打开失败", "请检查网络后重试。","error"); }
      }});
      const reset = bridge && el("button",{class:"text-btn",text:"清除",title:"清除此平台在本机的登录数据",onclick:async () => {
        if (!await confirmDialog("清除" + name + "的登录数据？","将关闭这个平台的窗口并清除本机上的网站数据。下载的歌曲会保留。","清除")) return showAccounts();
        try { await bridge.clear(key); toast("已清除登录数据",name,"success"); }
        catch { toast("清除失败", "请稍后再试。", "error"); }
        showAccounts();
      }});
      body.append(el("div",{class:"platform"},el("span",{class:"monogram",style:"--tone:"+tone,text:letter}),
        el("div",{},el("strong",{text:name}),el("small",{text: key === "kuwo" ? "阅读平台协议后选择微信或 QQ" : key === "qq" ? "手机 QQ 或微信" : name + " App"})),el("div",{},reset,launch)));
    }
    openModal({title:"扫码登录",body,footer:[
      el("button",{class:"btn btn-ghost",onclick:openPlaylistModal},icon("list"),"导入歌单")
    ]});
  }
  $("#accountsBtn").onclick = showAccounts;
  bridge?.onPlaylist(url => {
    openPlaylistModal();
    $("#playlistUrl").value = url;
    $("#playlistUrl").form.requestSubmit();
  });
}
