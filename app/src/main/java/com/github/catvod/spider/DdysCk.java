package com.github.catvod.spider;

import android.content.Context;
import android.text.TextUtils;

import com.github.catvod.bean.Class;
import com.github.catvod.bean.Result;
import com.github.catvod.bean.Vod;
import com.github.catvod.crawler.Spider;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Util;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Request;
import okhttp3.Response;

/**
 * 低调影视 (ddys.app) —— 纯手动 Cookie 版：DdysCk（TVBox 中 "api" 写 "csp_DdysCk"）
 *
 * 特点：
 *  1. 纯手动 Cookie，不含任何 WebView、不自动过门、不弹窗。任何安卓设备（手机/平板/电视/盒子）通用。
 *  2. Cookie 有效期约 7 天。过期后接口会直接提示“Cookie 已过期”，在 JSON 里换一张新 Cookie 即可。
 *  3. 在你原版 Ddys.java 基础上精简：去掉已失效的 ALTCHA 自动握手，补全豆瓣简介和源内搜索结果。
 *
 * ext 支持三种写法（任选其一）：
 *  A. 直接只写 Cookie 字符串本身（最省事，域名自动用默认的 https://ddys.app）
 *  B. "https://ddys.app|你的Cookie字符串"（沿用你旧版的写法）
 *  C. "{\"site\":\"https://ddys.app\",\"cookie\":\"你的Cookie\"}"（对象形式，方便以后改域名）
 *
 * Cookie 获取方法：
 *  电脑浏览器打开 https://ddys.app 手动过一次门 → 按 F12 → Application（应用程序）→ Cookies →
 *  复制名字以 ddys_protect_ 开头那一行的 Value；或在 Network 里找任意 ddys.app 请求复制 Request Headers 里的 Cookie。
 *  注意：该 Cookie 是 HttpOnly，在 Console 里敲 document.cookie 看不到它。
 *
 * 站点结构（2026-12 实测）：
 *   分类页   https://ddys.app/category/{movie|drama|anime|airing}[/子分类]/page/{n}/
 *   详情页   https://ddys.app/{slug}/（文章页即详情+播放器）
 *   播放数据 文章页内 <script class="ddys-playlist-data"> JSON，游客公开节点在 nodeSources.v2 等 public 节点里
 *   防盗链   播放器请求头必须带 Referer（getHeaders 里已带）
 */
public class DdysCk extends Spider {

    private String siteUrl = "https://ddys.app";
    private volatile String cookie = "";

    @Override
    public void init(Context context, String extend) {
        try {
            super.init(context);
        } catch (Exception ignored) {
        }
        if (extend == null) return;
        String ext = extend.trim();
        if (ext.isEmpty()) return;

        if (ext.startsWith("{")) {
            // 对象写法：{"site":"https://ddys.app","cookie":"..."}
            try {
                JsonObject o = JsonParser.parseString(ext).getAsJsonObject();
                if (o.has("site") && !o.get("site").isJsonNull()) siteUrl = o.get("site").getAsString().trim();
                if (o.has("url") && !o.get("url").isJsonNull()) siteUrl = o.get("url").getAsString().trim();
                if (o.has("cookie") && !o.get("cookie").isJsonNull()) cookie = o.get("cookie").getAsString().trim();
            } catch (Exception ignored) {
            }
        } else if (ext.startsWith("http")) {
            // 域名|Cookie 写法
            String[] parts = ext.split("\\|", 2);
            siteUrl = parts[0].trim();
            if (parts.length > 1) cookie = parts[1].trim();
        } else {
            // 直接粘贴 Cookie 字符串本身（没写域名时）
            cookie = ext;
        }
        siteUrl = siteUrl.replaceAll("/+$", "");
    }

    private Map<String, String> getHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", Util.CHROME);
        headers.put("Referer", siteUrl + "/");
        if (!cookie.isEmpty()) headers.put("Cookie", cookie);
        return headers;
    }

    /* ==================== 纯 Cookie 请求（不带任何自动过门） ==================== */

    private String fetch(String path) throws Exception {
        if (cookie.isEmpty()) {
            throw new Exception("DdysCk 未填写 Cookie：请在配置 ext 中填入 Cookie（可直接填 Cookie，或写 https://ddys.app|Cookie）");
        }
        String url = path.startsWith("http") ? path : siteUrl + (path.startsWith("/") ? path : "/" + path);
        Response resp = OkHttp.newCall(new Request.Builder().url(url).headers(okhttp3.Headers.of(getHeaders())).build());
        String body = resp.body() == null ? "" : resp.body().string();

        // 门禁页也是 HTTP 200，所以必须检查页面里的门禁特征，不能只看状态码
        if (body.contains("ddys-protect-gate") || body.contains("ddys-protect-panel")) {
            throw new Exception("DdysCk 的 Cookie 已过期或失效：请在电脑浏览器重新过一次门取新 Cookie，更新 JSON 里的 ext 后刷新配置");
        }
        return body;
    }

    /* ==================== 出错可视化兜底（绝不向 TVBox 抛异常导致笼统“抓取失败”） ==================== */

    private String errorResult(String method, Exception e) {
        String msg = method + " 出错: " + (e == null ? "unknown" : String.valueOf(e.getMessage()));
        try {
            android.util.Log.e("DdysCk", msg, e);
        } catch (Throwable ignored) {
        }
        List<Vod> list = new ArrayList<>();
        list.add(new Vod("https://ddys.app/", "【DdysCk报错】" + msg, "", "请截图或复制本行文字发给开发者"));
        List<Class> classes = new ArrayList<>();
        classes.add(new Class("/category/movie", "电影"));
        classes.add(new Class("/category/drama", "剧集"));
        return Result.string(classes, list);
    }

    /* ==================== 首页 ==================== */

    @Override
    public String homeContent(boolean filter) throws Exception {
        try {
            Document doc = Jsoup.parse(fetch("/"));
            List<Class> classes = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            for (Element a : doc.select("a[href*=/category/]")) {
                String path = a.attr("href").replace(siteUrl, "").replaceAll("/+$", "");
                String name = a.text().trim();
                // 只保留一级分类（形如 /category/movie），避免把几十个子分类全堆进频道列表
                if (path.matches("/category/[^/]+") && !name.isEmpty() && seen.add(path)) {
                    classes.add(new Class(path, name));
                }
            }
            if (classes.isEmpty()) {
                classes.add(new Class("/category/movie", "电影"));
                classes.add(new Class("/category/drama", "剧集"));
                classes.add(new Class("/category/airing", "连载剧集"));
            }
            List<Vod> list = parsePostList(doc);
            if (list.size() > 30) list = list.subList(0, 30);
            return Result.string(classes, list);
        } catch (Exception e) {
            return errorResult("首页", e);
        }
    }

    @Override
    public String homeVideoContent() throws Exception {
        try {
            Document doc = Jsoup.parse(fetch("/"));
            List<Vod> list = parsePostList(doc);
            return list.isEmpty() ? "" : Result.string(list.get(0));
        } catch (Exception e) {
            return errorResult("推荐", e);
        }
    }

    /* ==================== 分类列表 ==================== */

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        try {
            String path = tid + (pg == null || pg.isEmpty() || "1".equals(pg) ? "/" : "/page/" + pg + "/");
            Document doc = Jsoup.parse(fetch(path));
            List<Vod> list = parsePostList(doc);
            int page = parseInt(pg, 1), count = page;
            for (Element a : doc.select("a[href*=/page/]")) {
                Matcher m = Pattern.compile("/page/(\\d+)/").matcher(a.attr("href"));
                if (m.find()) count = Math.max(count, Integer.parseInt(m.group(1)));
            }
            return Result.get().vod(list).page(page, count, Math.max(1, list.size()), count * Math.max(1, list.size())).string();
        } catch (Exception e) {
            return errorResult("分类" + tid, e);
        }
    }

    /* ==================== 详情（文章页即详情+播放） ==================== */

    @Override
    public String detailContent(List<String> ids) throws Exception {
        try {
        String id = ids.get(0);
        Document doc = Jsoup.parse(fetch(id));

        Vod vod = new Vod();
        vod.setVodId(id);
        Element h1 = doc.selectFirst("h1.entry-title, h1.post-box-title, h1.post-title, h1");
        vod.setVodName(h1 == null ? "" : h1.text().trim());

        // 详情海报：部分文章卡片背景图有值，为空时退回豆瓣缓存封面图
        Element box = doc.selectFirst("article.post-box .post-box-image, .post-box-image");
        String pic = box == null ? "" : picFromStyle(box);
        if (pic.isEmpty()) {
            Element poster = doc.selectFirst(".doulist-subject .post img, .post-image img");
            if (poster != null) pic = poster.attr("src").trim();
        }
        vod.setVodPic(pic);

        // 简介：从豆瓣信息块 (.doulist-subject .abstract) 里截取“简介:”之后的文字
        Element desc = doc.selectFirst(".doulist-subject .abstract");
        if (desc != null) {
            String txt = desc.text().replaceFirst("(?s)^.*?简介\\s*[:：]\\s*", "").trim();
            vod.setVodContent(txt.length() > 0 ? txt : desc.text());
        }

        Element data = doc.selectFirst("script.ddys-playlist-data");
        if (data == null) return Result.string(vod);
        JsonObject d = JsonParser.parseString(data.html()).getAsJsonObject();

        List<String> fromNames = new ArrayList<>(), playUrls = new ArrayList<>();
        for (JsonElement nodeEl : d.getAsJsonArray("nodes")) {
            JsonObject node = nodeEl.getAsJsonObject();
            String nodeId = node.get("id").getAsString();
            if (node.has("access") && "vip".equals(node.get("access").getAsString())) continue;
            List<String> eps = new ArrayList<>();
            for (JsonElement seasonEl : d.getAsJsonArray("seasons")) {
                JsonObject season = seasonEl.getAsJsonObject();
                String seasonTitle = season.has("title") ? season.get("title").getAsString() : "";
                boolean multi = d.getAsJsonArray("seasons").size() > 1;
                for (JsonElement trackEl : season.getAsJsonArray("tracks")) {
                    JsonObject track = trackEl.getAsJsonObject();
                    JsonObject sources = track.has("nodeSources") && track.get("nodeSources").isJsonObject()
                            ? track.getAsJsonObject("nodeSources") : null;
                    String url = sources != null && sources.has(nodeId)
                            ? sources.get(nodeId).getAsString() : (track.has("src") ? track.get("src").getAsString() : "");
                    if (url.isEmpty() || !url.startsWith("http")) continue;
                    String name = track.has("title") && !track.get("title").getAsString().isEmpty()
                            ? track.get("title").getAsString() : "第" + (track.has("episode") ? track.get("episode").getAsInt() : eps.size() + 1) + "集";
                    if (name.matches("\\d+")) name = "第" + name + "集";
                    if (multi && !seasonTitle.isEmpty()) name = seasonTitle + "·" + name;
                    eps.add(name + "$" + url);
                }
            }
            if (!eps.isEmpty()) {
                fromNames.add(node.get("label").getAsString());
                playUrls.add(TextUtils.join("#", eps));
            }
        }
        if (!fromNames.isEmpty()) {
            vod.setVodPlayFrom(TextUtils.join("$$$", fromNames));
            vod.setVodPlayUrl(TextUtils.join("$$$", playUrls));
        }
        return Result.string(vod);
        } catch (Exception e) {
            return errorResult("详情", e);
        }
    }

    /* ==================== 搜索（兼容分类卡片与搜索页纯文字卡片） ==================== */

    @Override
    public String searchContent(String key, boolean quick) throws Exception {
        try {
            Document doc = Jsoup.parse(fetch("/?s=" + URLEncoder.encode(key, "UTF-8")));
            LinkedHashMap<String, Vod> map = new LinkedHashMap<>();
            for (Element box : doc.select("article")) {
                Element title = box.selectFirst(".post-box-title a, h2.post-title a, h3.post-title a, .entry-header a[rel=bookmark]");
                if (title == null) continue;
                String id = box.attr("data-href").trim();
                if (id.isEmpty()) id = title.attr("href").trim();
                String name = title.text().trim();
                if (id.isEmpty() || name.isEmpty() || map.containsKey(id)) continue;

                String pic = picFromStyle(box.selectFirst(".post-box-image"));
                String remark = text(box, ".post-box-meta");
                if (remark.isEmpty()) remark = text(box, ".entry-content p");
                if (remark.isEmpty()) remark = text(box, ".meta_date time");
                if (remark.length() > 30) remark = remark.substring(0, 30) + "...";
                map.put(id, new Vod(id, name, pic, remark));
            }
            return Result.string(new ArrayList<>(map.values()));
        } catch (Exception e) {
            return errorResult("搜索", e);
        }
    }

    /* ==================== 播放 ==================== */

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        // 与你旧版一致：直链 MP4 直接播，header 带 Referer / UA / Cookie
        return Result.get().url(id).header(getHeaders()).string();
    }

    /* ==================== 工具方法 ==================== */

    private List<Vod> parsePostList(Document doc) {
        List<Vod> list = new ArrayList<>();
        for (Element box : doc.select("article.post-box")) {
            String id = box.attr("data-href").trim();
            Element title = box.selectFirst(".post-box-title a");
            if (title == null) continue;
            if (id.isEmpty()) id = title.attr("href").trim();
            if (id.isEmpty() || title.text().trim().isEmpty()) continue;
            String pic = picFromStyle(box.selectFirst(".post-box-image"));
            String remark = text(box, ".post-box-meta");
            list.add(new Vod(id, title.text().trim(), pic, remark));
        }
        return list;
    }

    private String picFromStyle(Element el) {
        if (el == null) return "";
        Matcher m = Pattern.compile("url\\(([^)]+)\\)").matcher(el.attr("style"));
        if (m.find()) return m.group(1).trim().replace("\"", "").replace("'", "");
        return "";
    }

    private String text(Element root, String css) {
        Element e = root.selectFirst(css);
        return e == null ? "" : e.text().trim();
    }

    private int parseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return fallback;
        }
    }
}
