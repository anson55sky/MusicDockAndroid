use crate::*;
use curl::easy::{Easy, List};
use std::{cell::RefCell, fmt::Write as _, time::Duration};

pub fn encode(input: &str) -> String {
    let mut out = String::new();
    for b in input.bytes() {
        if b.is_ascii_alphanumeric() || b"-_.~".contains(&b) {
            out.push(b as char)
        } else {
            let _ = write!(&mut out, "%{b:02X}");
        }
    }
    out
}
pub fn decode(input: &str) -> String {
    let mut bytes = Vec::new();
    let mut it = input.bytes();
    while let Some(b) = it.next() {
        if b == b'%' {
            let mut pair = it.clone();
            if let (Some(a), Some(c)) = (pair.next(), pair.next())
                && let (Some(h), Some(l)) = ((a as char).to_digit(16), (c as char).to_digit(16))
            {
                bytes.push((16 * h + l) as u8);
                it = pair;
                continue;
            }
        }
        bytes.push(if b == b'+' { b' ' } else { b });
    }
    String::from_utf8_lossy(&bytes).into_owned()
}
pub fn param(q: &str, key: &str) -> String {
    q.split('&')
        .filter_map(|p| p.split_once('='))
        .find(|(k, _)| *k == key)
        .map(|(_, v)| decode(v))
        .unwrap_or_default()
}
pub fn http_url(url: &str) -> bool {
    url.starts_with("https://") || url.starts_with("http://")
}
fn request(url: &str, referer: &str, headers: &[&str]) -> Result<Easy> {
    if !http_url(url) {
        return Err("音源没有公开地址".into());
    }
    let mut h = Easy::new();
    h.url(url)?;
    // libcurl 默认还允许重定向到 FTP。只接受 HTTP(S)，不给外部音源本地文件权限。
    unsafe {
        let allowed =
            (curl_sys::CURLPROTO_HTTP | curl_sys::CURLPROTO_HTTPS) as std::os::raw::c_long;
        for option in [
            curl_sys::CURLOPT_PROTOCOLS,
            curl_sys::CURLOPT_REDIR_PROTOCOLS,
        ] {
            if curl_sys::curl_easy_setopt(h.raw(), option, allowed) != 0 {
                return Err("无法限定网络协议".into());
            }
        }
    }
    h.follow_location(true)?;
    h.max_redirections(6)?;
    h.useragent("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")?;
    h.connect_timeout(Duration::from_secs(7))?;
    h.timeout(Duration::from_secs(12))?;
    if !referer.is_empty() {
        h.referer(referer)?;
    }
    let mut list = List::new();
    list.append("Accept-Language: zh-CN,zh;q=0.9,en;q=0.8")?;
    for s in headers {
        list.append(s)?;
    }
    h.http_headers(list)?;
    h.fail_on_error(true)?;
    Ok(h)
}
pub fn fetch(
    url: &str,
    referer: &str,
    post: &str,
    headers: &[&str],
    max: usize,
) -> Result<Vec<u8>> {
    let mut h = request(url, referer, headers)?;
    if !post.is_empty() {
        h.post_fields_copy(post.as_bytes())?;
    }
    h.accept_encoding("")?;
    let mut data = Vec::new();
    {
        let mut t = h.transfer();
        t.write_function(|chunk| {
            if data.len() + chunk.len() > max {
                return Ok(0);
            }
            data.extend_from_slice(chunk);
            Ok(chunk.len())
        })?;
        t.perform()?;
    }
    Ok(data)
}
pub fn text(url: &str, referer: &str) -> Result<String> {
    Ok(String::from_utf8(fetch(url, referer, "", &[], 8 << 20)?)?)
}
pub fn parse_json(input: &str) -> Result<V> {
    let input = input.trim().trim_start_matches('\u{feff}');
    if let Ok(v) = serde_json::from_str(input) {
        return Ok(v);
    }
    let a = input.find(['{', '[']).ok_or("音源响应不是 JSON")?;
    let b = input
        .rfind(['}', ']'])
        .filter(|b| *b >= a)
        .ok_or("音源响应不完整")?;
    let s = &input[a..=b];
    if let Ok(v) = serde_json::from_str(s) {
        return Ok(v);
    }
    // 酷我有单引号字符串，逐字符处理，不能把歌名内的撇号替换掉。
    let mut out = String::new();
    let mut quote = None;
    let mut chars = s.chars();
    while let Some(c) = chars.next() {
        match quote {
            Some(q) if c == q => {
                out.push('"');
                quote = None;
            }
            Some(_) if c == '\\' => {
                if let Some(n) = chars.next() {
                    if n != '\'' && n != '&' {
                        out.push('\\')
                    }
                    out.push(n)
                }
            }
            Some(_) if c == '"' => out.push_str("\\\""),
            None if c == '\'' || c == '"' => {
                quote = Some(c);
                out.push('"');
            }
            _ => out.push(c),
        }
    }
    Ok(serde_json::from_str(&out)?)
}
pub fn json_req(url: &str, r: &str, post: &str, headers: &[&str]) -> Result<V> {
    parse_json(std::str::from_utf8(&fetch(
        url,
        r,
        post,
        headers,
        8 << 20,
    )?)?)
}
pub fn get(url: &str, r: &str) -> Result<V> {
    json_req(url, r, "", &[])
}

#[derive(Default)]
pub struct Info {
    pub status: u16,
    pub length: Option<u64>,
    pub range: String,
    pub mime: String,
}
pub fn stream(
    url: &str,
    referer: &str,
    range: &str,
    stop: &dyn Fn() -> bool,
    consume: &mut dyn FnMut(&Info, &[u8]) -> std::io::Result<()>,
) -> Result<()> {
    let mut h = request(url, referer, &[])?;
    h.timeout(Duration::ZERO)?;
    h.low_speed_time(Duration::from_secs(60))?;
    h.low_speed_limit(1)?;
    if !range.is_empty() {
        h.range(range)?;
    }
    h.progress(true)?;
    let meta = RefCell::new(Info::default());
    let mut failure = None;
    let mut received = false;
    let result = {
        let mut t = h.transfer();
        t.progress_function(|_, _, _, _| !stop())?;
        t.header_function(|bytes| {
            let line = String::from_utf8_lossy(bytes);
            let mut m = meta.borrow_mut();
            if line.starts_with("HTTP/") {
                *m = Info::default();
                m.status = line
                    .split_whitespace()
                    .nth(1)
                    .and_then(|v| v.parse().ok())
                    .unwrap_or(0);
            } else if let Some((k, v)) = line.split_once(':') {
                let v = v.trim();
                if v.chars().any(char::is_control) {
                    return false;
                }
                match k.to_ascii_lowercase().as_str() {
                    "content-length" => m.length = v.parse().ok(),
                    "content-range" => m.range = v.into(),
                    "content-type" => m.mime = v.into(),
                    _ => {}
                }
            }
            true
        })?;
        t.write_function(|data| {
            let m = meta.borrow();
            if matches!(m.status, 200 | 206) {
                if let Err(e) = consume(&m, data) {
                    failure = Some(e);
                    return Ok(0);
                }
                received = true;
            }
            Ok(data.len())
        })?;
        t.perform()
    };
    if let Some(e) = failure {
        return Err(e.into());
    }
    result?;
    if !received {
        return Err("音源无数据".into());
    }
    Ok(())
}
