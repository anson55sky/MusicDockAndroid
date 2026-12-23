// Only inspect visible header controls. Never read log-in forms, storage or cookies.
// Return 1 for an account control, -1 for a sign-in prompt, 0 if inconclusive.
(function (platform, openLogin) {
  if (location.protocol !== "https:" || location.port) return 0
  const rules = {
    netease: ["music.163.com", ".m-tophead .head img,.m-tophead a[href*='/user/home'] img", ".m-tophead a.link"],
    qq: ["y.qq.com", ".mod_top_login .top_login__cover,.mod_top_login .top_login__user img", ".mod_top_login a.top_login__link"],
    kuwo: ["www.kuwo.cn", ".nav_r .user_img_out img,.nav_r .user_icon img", ".nav_r .reg_text span"],
    kugou: ["www.kugou.com", ".cmhead1_d5._login + div img,._user img,.cmhead1_d6 img", ".cmhead1_d5._login"],
    "5sing": ["5sing.kugou.com", ".top_user a[href*='logout'],.top_user img,.top_bar a[href*='logout']", "a.top_login_btn,a[href='https://5sing.kugou.com/login']"]
  }
  const rule = rules[platform]
  if (!rule || location.hostname !== rule[0]) return 0
  const visible = e => {
    const style = getComputedStyle(e)
    return e.getClientRects().length && style.visibility === "visible" && style.opacity !== "0"
  }
  const find = css => Array.from(document.querySelectorAll(css)).find(visible)
  const signIn = find(rule[2])
  if (signIn) {
    if (openLogin && /登录|登入/.test(signIn.textContent.trim())) signIn.click()
    return -1
  }
  return find(rule[1]) ? 1 : 0
})
