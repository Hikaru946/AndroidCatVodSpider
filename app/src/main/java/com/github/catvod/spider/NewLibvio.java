package com.github.catvod.spider;

import android.content.Context;

import com.github.catvod.crawler.Spider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;

/**
 * LIBVIO (https://www.libvio.to) 专用爬虫
 * 已针对 GitHub 仓库 Hikaru946/AndroidCatVodSpider（multiThread 分支）适配：
 *   - 父类为 com.github.catvod.crawler.Spider，所有方法返回 String（JSON 字符串）
 *   - 依赖使用仓库自带的 okhttp3(3.12.13) 与 jsoup(1.15.3)
 *   - 放在 app/src/main/java/com/github/catvod/spider/Libvio.java
 *   - TVBox 中 "api" 写 "csp_Libvio"
 *
 * 域名在站点 JSON 的 ext 字段里修改（不打包换域名）：
 *   "ext": "https://www.libvio.to"      （不写 ext 时使用下方默认域名）
 */
public class NewLibvio extends Spider {

    // 默认域名（ext 未配置时的兜底）
    private static final String DEFAULT_BASE = "https://www.libvio.to";

    // 实际使用的根地址：init(context, extend) 会被 ext 覆盖
    private volatile String baseUrl = DEFAULT_BASE;

    // 固定浏览器 UA（实测该站会拒绝 OkHttp 默认的 okhttp/3.12.x UA，必须固定浏览器 UA）
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    // 私有内存 Cookie 罐：只存本实例用到的 Cookie，不和 TVBox 公共 Cookie 罐串味
    private final Map<String, String> cookieJar = new ConcurrentHashMap<>();

    // 独立的 OkHttpClient（不复用 App 公共 OkHttp 拦截器；OkHttp 3.12 默认支持 HTTP/2，这里显式声明）
    private final OkHttpClient httpClient = new OkHttpClient.Builder()
            .protocols(Arrays.asList(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build();

    // ======================= TVBox / CatVod 固定入口（返回 String） =======================

    @Override
    public void init(Context context) throws Exception {
        super.init(context);
    }

    @Override
    public void init(Context context, String extend) throws Exception {
        super.init(context);
        applyExtendDomain(extend);
    }

    private void applyExtendDomain(String extend) {
        if (extend == null) return;
        String s = extend.trim();
        if (s.length() == 0) return;
        try {
            if (s.startsWith("{")) {
                JSONObject obj = new JSONObject(s);
                String host = obj.optString("host", "").trim();
                if (host.length() == 0) host = obj.optString("url", "").trim();
                s = host;
            }
            while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
            if (s.startsWith("http://") || s.startsWith("https://")) {
                this.baseUrl = s;
            }
        } catch (Exception ignored) {}
    }

    /** 首页频道列表 */
    @Override
    public String homeContent(boolean filter) throws Exception {
        try {
            String[][] navs = {
                    {"1", "电影"}, {"2", "剧集"}, {"4", "番剧"},
                    {"3", "综艺"}, {"15", "日韩"}, {"16", "欧美"}
            };
            JSONArray classes = new JSONArray();
            for (String[] nav : navs) {
                JSONObject item = new JSONObject();
                item.put("type_id", nav[0]);
                item.put("type_name", nav[1]);
                classes.put(item);
            }
            JSONObject result = new JSONObject();
            result.put("class", classes);
            return result.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    /** 首页推荐：取电影第 1 页 */
    @Override
    public String homeVideoContent() throws Exception {
        return categoryContent("1", "1", false, new HashMap<String, String>());
    }

    /** 分类列表：实测第1页 /type/1.html，第2页 /type/1-2.html */
    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        JSONObject result = baseListResult();
        try {
            int page = parseIntSafe(pg, 1);
            String path = (page <= 1) ? ("/type/" + tid + ".html") : ("/type/" + tid + "-" + page + ".html");
            String html = getHtml(path);
            Document doc = Jsoup.parse(html, baseUrl);

            JSONArray list = parseCards(doc);
            int pagecount = parsePageCount(doc, page);
            if (list.length() == 0) pagecount = page;

            result.put("page", page);
            result.put("pagecount", pagecount);
            result.put("limit", list.length());
            result.put("total", pagecount * Math.max(1, list.length()));
            result.put("list", list);
        } catch (Exception e) {
            e.printStackTrace();
        }
        return result.toString();
    }

    /** 详情页：vod_id 约定为纯数字影片 ID */
    @Override
    public String detailContent(List<String> ids) throws Exception {
        try {
            String vodId = extractDigits(ids.get(0));
            String html = getHtml("/detail/" + vodId + ".html");
            Document doc = Jsoup.parse(html, baseUrl);

            JSONObject vod = new JSONObject();
            vod.put("vod_id", vodId);
            vod.put("vod_name", firstText(doc, "h1.title"));

            String pic = attrOr(doc.selectFirst(".vod-poster img"), "data-original", "");
            if (pic.length() == 0 || pic.startsWith("data:")) {
                pic = attrOr(doc.selectFirst(".vod-poster img"), "src", "");
            }
            vod.put("vod_pic", pic);
            vod.put("vod_remarks", firstText(doc, ".score"));

            Map<String, String> specs = new HashMap<>();
            for (Element row : doc.select(".vod-spec-row")) {
                Element dt = row.selectFirst("dt");
                Element dd = row.selectFirst("dd");
                if (dt != null && dd != null) specs.put(dt.text().trim(), dd.text().trim());
            }

            String headMetaText = textOr(doc.selectFirst(".vod-head-meta"), "");
            Matcher ym = Pattern.compile("(19|20)\\d{2}").matcher(headMetaText);
            vod.put("vod_year", ym.find() ? ym.group() : "");

            StringBuilder typeSb = new StringBuilder();
            for (Element a : doc.select("a[href*=\"/show/\"]")) {
                String t = a.text().trim();
                if (t.length() > 0 && t.length() <= 10 && !t.matches(".*\\d{4}.*")
                        && !t.matches("最新|人气|高分|全部")) {
                    if (typeSb.length() > 0) typeSb.append(",");
                    typeSb.append(t);
                }
            }
            vod.put("vod_type", typeSb.toString());
            vod.put("vod_director", valueOr(specs.get("导演")));
            vod.put("vod_actor", valueOr(specs.get("主演")));
            vod.put("vod_content", firstText(doc, ".detail-sketch"));

            // 多线路剧集：线路间 "$$$" 分隔，集数间 "#" 分隔，单集为 "名称$播放页URL"
            Map<String, String> sourceNames = new HashMap<>();
            for (Element btn : doc.select("button.detail-source-tab")) {
                sourceNames.put(btn.attr("data-sid"), btn.text().trim());
            }
            List<String> fromList = new ArrayList<>();
            List<String> urlList = new ArrayList<>();
            for (Element pane : doc.select("div.detail-source-pane")) {
                String sid = pane.attr("data-sid");
                String sourceName = valueOr(sourceNames.get(sid));
                if (sourceName.length() == 0) sourceName = "线路" + sid;

                List<String> epList = new ArrayList<>();
                for (Element a : pane.select("li a")) {
                    String href = a.attr("href");
                    if (!href.startsWith("/w/")) continue; // 过滤网盘等站外链接，只取站内在线播放
                    String epName = a.text().trim();
                    if (epName.length() == 0) epName = a.attr("title").trim();
                    epList.add(epName + "$" + baseUrl + href);
                }
                if (epList.size() > 0) {
                    fromList.add(sourceName);
                    urlList.add(join(epList, "#"));
                }
            }
            // 部分影片站方只放夸克网盘无在线源，此时 fromList 为空，TVBox 正常显示无在线片源
            vod.put("vod_play_from", join(fromList, "$$$"));
            vod.put("vod_play_url", join(urlList, "$$$"));

            JSONArray list = new JSONArray();
            list.put(vod);
            JSONObject result = new JSONObject();
            result.put("list", list);
            return result.toString();
        } catch (Exception e) {
            e.printStackTrace();
            return "{}";
        }
    }

    @Override
    public String searchContent(String key, boolean quick) throws Exception {
        return searchContent(key, quick, "1");
    }

    @Override
    public String searchContent(String key, boolean quick, String pg) throws Exception {
        JSONObject result = baseListResult();
        try {
            String encoded = URLEncoder.encode(key, "UTF-8");
            String url = "/search/-------------.html?wd=" + encoded;
            Document doc = Jsoup.parse(getHtml(url), baseUrl);
            JSONArray list = parseCards(doc);
            result.put("page", 1);
            result.put("pagecount", 1);
            result.put("limit", list.length());
            result.put("total", list.length());
            result.put("list", list);
        } catch (Exception e) {
            e.printStackTrace();
        }
        return result.toString();
    }

    /** 播放取流：从 player_aaaa 取 MP4 明文地址，必须附带 Referer 防盗链头 */
    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        try {
            String playPageUrl = id.startsWith("http") ? id : id;
            String html = getHtml(playPageUrl);
            String jsonText = extractAssignedJson(html, "player_aaaa");
            String mp4Url = "";
            if (jsonText != null) {
                JSONObject player = new JSONObject(jsonText);
                mp4Url = player.optString("url", "");
            }
            if (mp4Url.length() == 0) {
                Matcher m = Pattern.compile("\"url\"\\s*:\\s*\"(https?:[^\"]+\\.(?:mp4|m3u8)[^\"]*)\"").matcher(html);
                if (m.find()) mp4Url = m.group(1);
            }

            JSONObject result = new JSONObject();
            if (mp4Url.length() == 0) {
                result.put("parse", 1);
                result.put("url", playPageUrl);
                return result.toString();
            }

            result.put("parse", 0);
            result.put("playUrl", "");
            result.put("url", mp4Url);

            JSONObject header = new JSONObject();
            header.put("Referer", baseUrl + "/");
            header.put("User-Agent", UA);
            // 本仓库写法（参考 AppYsV2）：header 以 JSON 字符串形式放进结果里
            result.put("header", header.toString());
            return result.toString();
        } catch (Exception e) {
            e.printStackTrace();
            return "{}";
        }
    }

    // ======================= 核心网络层：OkHttp + PoW 自动换证与过期重算 =======================

    private String getHtml(String startUrl) throws Exception {
        int powRetries = 0;
        int redirectHops = 0;
        final String originUrl = startUrl.startsWith("http")
                ? startUrl
                : baseUrl + (startUrl.startsWith("/") ? startUrl : "/" + startUrl);
        String currentUrl = originUrl;

        while (true) {
            Request.Builder rb = new Request.Builder()
                    .url(currentUrl)
                    .get()
                    .header("User-Agent", UA)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", "zh-CN,zh;q=0.9")
                    .header("Upgrade-Insecure-Requests", "1");

            String ck = buildCookieHeader();
            if (ck.length() > 0) rb.header("Cookie", ck);

            try (Response response = httpClient.newCall(rb.build()).execute()) {
                updateCookies(response);
                int code = response.code();

                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = response.header("Location");
                    if (loc != null && loc.length() > 0 && redirectHops < 8) {
                        currentUrl = new URL(new URL(currentUrl), loc).toString();
                        redirectHops++;
                        continue;
                    }
                }

                String body = response.body() != null ? response.body().string() : "";
                boolean challenged = (code == 403) || response.header("x-cdn-challenge") != null;
                if (challenged && body.contains("__cdn_pow") && powRetries < 2) {
                    powRetries++;
                    solvePowCookie(body);
                    currentUrl = originUrl;
                    redirectHops = 0;
                    continue;
                }
                return body;
            }
        }
    }

    private void solvePowCookie(String html) throws Exception {
        String ts = matchFirst(html, "TS\\s*=\\s*\"([^\"]+)\"");
        String sig = matchFirst(html, "SIG\\s*=\\s*\"([^\"]+)\"");
        String diff = matchFirst(html, "DIFF\\s*=\\s*\"([^\"]+)\"");
        String mode = matchFirst(html, "MODE\\s*=\\s*\"([^\"]+)\"");
        if (ts.length() == 0 || sig.length() == 0 || diff.length() == 0) {
            throw new RuntimeException("PoW 页面参数提取失败");
        }
        if (mode.length() == 0) mode = "auto";

        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        long nonce = 0;
        while (nonce < 50000000L) {
            byte[] input = (sig + nonce).getBytes(StandardCharsets.UTF_8);
            byte[] hash = sha256.digest(input);
            if (hexStartsWith(hash, diff)) break;
            nonce++;
        }

        cookieJar.put("__cdn_pow", ts + "_" + mode + "_" + nonce + "_" + sig);
        Thread.sleep(150);
    }

    private boolean hexStartsWith(byte[] hash, String diff) {
        for (int i = 0; i < diff.length(); i++) {
            int expect = Character.digit(diff.charAt(i), 16);
            if (expect < 0) return false;
            int actual = (i % 2 == 0) ? ((hash[i / 2] & 0xF0) >>> 4) : (hash[i / 2] & 0x0F);
            if (actual != expect) return false;
        }
        return true;
    }

    private void updateCookies(Response response) {
        List<String> setCookies = response.headers().values("Set-Cookie");
        for (String line : setCookies) {
            if (line == null) continue;
            String firstPart = line.split(";", 2)[0].trim();
            int eq = firstPart.indexOf('=');
            if (eq <= 0) continue;
            String name = firstPart.substring(0, eq);
            String value = firstPart.substring(eq + 1);
            if (value.length() == 0 || line.toLowerCase().contains("max-age=0")) cookieJar.remove(name);
            else cookieJar.put(name, value);
        }
    }

    private String buildCookieHeader() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : cookieJar.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append("=").append(e.getValue());
        }
        return sb.toString();
    }

    // ======================= 解析小工具 =======================

    private JSONArray parseCards(Document doc) {
        JSONArray arr = new JSONArray();
        for (Element box : doc.select("div.stui-vodlist__box")) {
            Element a = box.selectFirst("a.stui-vodlist__thumb");
            if (a == null) continue;
            String id = extractDigits(a.attr("href"));
            if (id.length() == 0) continue;

            String name = a.attr("title").trim();
            if (name.length() == 0) name = textOr(box.selectFirst("h4.title a"), "");

            String pic = a.attr("data-original").trim();
            if (pic.length() == 0) pic = a.attr("src").trim();
            if (pic.startsWith("//")) pic = "https:" + pic;

            JSONObject item = new JSONObject();
            try {
                item.put("vod_id", id);
                item.put("vod_name", name);
                item.put("vod_pic", pic);
                item.put("vod_remarks", textOr(box.selectFirst(".pic-text"), ""));
            } catch (Exception ignored) {}
            arr.put(item);
        }
        return arr;
    }

    private int parsePageCount(Document doc, int currentPage) {
        for (Element pageBox : doc.select(".stui-page")) {
            Matcher m = Pattern.compile("\\d+\\s*/\\s*(\\d+)").matcher(pageBox.text());
            if (m.find()) {
                int pc = parseIntSafe(m.group(1), currentPage);
                if (pc > 0) return pc;
            }
        }
        for (Element a : doc.select("a")) {
            if (a.text().contains("尾页")) {
                Matcher m = Pattern.compile("-(\\d+)\\.html").matcher(a.attr("href"));
                if (m.find()) return Math.max(currentPage, parseIntSafe(m.group(1), currentPage));
            }
        }
        return currentPage;
    }

    private JSONObject baseListResult() {
        JSONObject r = new JSONObject();
        try {
            r.put("page", 1);
            r.put("pagecount", 1);
            r.put("limit", 0);
            r.put("total", 0);
            r.put("list", new JSONArray());
        } catch (Exception ignored) {}
        return r;
    }

    private String extractAssignedJson(String html, String varName) {
        int idx = html.indexOf(varName);
        if (idx < 0) return null;
        int start = html.indexOf('{', idx);
        if (start < 0) return null;

        int depth = 0;
        boolean inStr = false, escaped = false;
        for (int i = start; i < html.length(); i++) {
            char c = html.charAt(i);
            if (inStr) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inStr = false;
            } else {
                if (c == '"') inStr = true;
                else if (c == '{') depth++;
                else if (c == '}') {
                    depth--;
                    if (depth == 0) return html.substring(start, i + 1);
                }
            }
        }
        return null;
    }

    private String matchFirst(String s, String regex) {
        Matcher m = Pattern.compile(regex).matcher(s);
        return m.find() ? m.group(1) : "";
    }

    private String firstText(Document doc, String selector) {
        return textOr(doc.selectFirst(selector), "");
    }

    private String textOr(Element el, String fallback) {
        return el != null ? el.text().trim() : fallback;
    }

    private String attrOr(Element el, String attr, String fallback) {
        return el != null ? el.attr(attr).trim() : fallback;
    }

    private String valueOr(String s) {
        return s == null ? "" : s;
    }

    private String extractDigits(String s) {
        if (s == null) return "";
        Matcher m = Pattern.compile("(\\d{3,})").matcher(s);
        return m.find() ? m.group(1) : "";
    }

    private int parseIntSafe(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private String join(List<String> items, String sep) {
        StringBuilder sb = new StringBuilder();
        for (String s : items) {
            if (sb.length() > 0) sb.append(sep);
            sb.append(s);
        }
        return sb.toString();
    }
}
