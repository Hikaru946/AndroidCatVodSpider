package com.github.catvod.spider;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import com.github.catvod.crawler.Spider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 低调影视（ddys.app）自动过门学习版 —— DdysWeb（TVBox 中 api 写 csp_DdysWeb）
 *
 * 适配仓库：Hikaru946/AndroidCatVodSpider（multiThread 分支）
 *   - 父类 com.github.catvod.crawler.Spider，内容方法返回 String（JSON 字符串）
 *   - 建议放置路径：app/src/main/java/com/github/catvod/spider/DdysWeb.java
 *
 * 与仓库原有 Ddys.java 的区别（方便对照学习）：
 *   1. 旧 Ddys.java：先尝试 ALTCHA 纯 HTTP 算题（该接口已被站长关闭返回 401），失败后靠
 *      JSON ext 里手动塞 Cookie（"https://ddys.app|Cookie"），约 7 天 Cookie 到期就要重贴。
 *   2. 本 DdysWeb.java：遇到密码门时，自动在后台打开一个隐藏的安卓系统 WebView
 *      （用的是 Android 系统 WebView 组件，不要求手机装 Chrome 浏览器），自动填门密码、
 *      派发 MotionEvent 真实触摸事件点击 Cap 验证框、提交表单，再从系统 CookieManager
 *      取出服务器签发的 ddys_protect_ 门票。门票缓存在内存和 SharedPreferences 里，
 *      7 天左右到期或被门拦截时自动重新领取，正常情况下完全不用管 JSON 里的 Cookie。
 *
 * ext 配置写法（三种都兼容，最省事是留空或只写域名）：
 *   "ext": "https://ddys.app"                            —— 推荐：自动过门拿 Cookie（默认密码 ddys）
 *   "ext": "{\"site\":\"https://ddys.app\",\"pwd\":\"ddys\"}" —— 万一站长改了门密码，在这里改 pwd
 *   "ext": "https://ddys.app|ddys_protect_xxx=yyy"        —— 兼容你旧版写法：手动塞 Cookie 先用着，
 *                                                          失效后也会自动走 WebView 领新票兜底
 */
public class NewDdysWeb extends Spider {

    private static final String TAG = "DdysWeb";
    private static final String DEFAULT_SITE = "https://ddys.app";
    private static final String DEFAULT_PWD = "ddys";
    // 门页面特征：注意门禁页也返回 HTTP 200，所以绝不能只看状态码判断 Cookie 是否有效！
    private static final String GATE_MARK = "ddys-protect-gate";

    // 与 OkHttp 统一使用同一个手机浏览器 UA（不填 OKHttp 默认 UA）
    private static final String UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";

    private String siteUrl = DEFAULT_SITE;
    private String gatePwd = DEFAULT_PWD;

    // 私有网络客户端：不碰 App 公共 OkHttp 的拦截器和 Cookie 罐，行为完全自己掌控
    private final OkHttpClient httpClient = new OkHttpClient.Builder()
            .protocols(Arrays.asList(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build();

    // 当前门票（只存 ddys_protect_xxx=yyy 这一段）与它的过期时间（毫秒）
    private volatile String cookie = "";
    private volatile long cookieExpireAt = 0;
    // 票版本号：多线程同时撞到门时，只让一个线程去开 WebView 重领，其他线程等它领完直接用新票
    private volatile long cookieEpoch = 0;
    private final Object gateLock = new Object();

    private Context appContext;
    private Context hostContext;

    // ==================== 初始化与 ext 解析 ====================

    @Override
    public void init(Context context) throws Exception {
        super.init(context);
        this.appContext = context.getApplicationContext();
        this.hostContext = context;
        loadSavedCookie();
    }

    @Override
    public void init(Context context, String extend) throws Exception {
        init(context);
        if (extend == null) return;
        String s = extend.trim();
        if (s.length() == 0) return;
        try {
            if (s.startsWith("{")) {
                JSONObject obj = new JSONObject(s);
                String site = obj.optString("site", "").trim();
                if (site.length() == 0) site = obj.optString("host", "").trim();
                if (site.length() > 0) siteUrl = stripSlash(site);
                String pwd = obj.optString("pwd", "").trim();
                if (pwd.length() > 0) gatePwd = pwd;
                String ck = obj.optString("cookie", "").trim();
                if (ck.length() > 0) setCookie(ck, false);
            } else if (s.contains("|")) {
                String[] parts = s.split("\\|", 2);
                if (parts[0].trim().startsWith("http")) siteUrl = stripSlash(parts[0].trim());
                if (parts.length > 1 && parts[1].trim().length() > 0) setCookie(parts[1].trim(), false);
            } else if (s.startsWith("http")) {
                siteUrl = stripSlash(s);
            }
        } catch (Exception e) {
            Log.e(TAG, "解析 ext 出错: " + e.getMessage());
        }
    }

    @Override
    public void destroy() {
        super.destroy();
    }

    // ==================== 五个 TVBox 业务入口（返回 JSON 字符串） ====================

    @Override
    public String homeContent(boolean filter) throws Exception {
        JSONObject result = new JSONObject();
        try {
            Document doc = Jsoup.parse(fetch("/"), siteUrl);
            List<ClassItem> classes = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            // 只取 /category/xxx 一级分类做顶部频道，避免把几十个二级子分类全塞进顶部标签栏
            for (Element a : doc.select("a[href*=/category/]")) {
                String href = a.attr("href").replace(siteUrl, "");
                Matcher m = Pattern.compile("^/category/([a-z0-9-]+)/?$").matcher(href);
                if (!m.find()) continue;
                String path = "/category/" + m.group(1);
                String name = a.text().trim();
                if (name.isEmpty() || !seen.add(path)) continue;
                classes.add(new ClassItem(path, name));
            }
            if (classes.isEmpty()) {
                classes.add(new ClassItem("/category/movie", "所有电影"));
                classes.add(new ClassItem("/category/drama", "剧集"));
                classes.add(new ClassItem("/category/airing", "连载剧集"));
                classes.add(new ClassItem("/category/anime", "动画"));
            } else if (!seen.contains("/category/drama")) {
                // 顶栏菜单有时只链接“连载剧集”而不直接链接总“剧集”分类，这里补一个，6页内容不至于看不到
                classes.add(1, new ClassItem("/category/drama", "剧集"));
            }
            JSONArray classArr = new JSONArray();
            for (ClassItem c : classes) {
                JSONObject o = new JSONObject();
                o.put("type_id", c.id);
                o.put("type_name", c.name);
                classArr.put(o);
            }
            result.put("class", classArr);
            result.put("list", parseCards(doc, 30));
        } catch (Exception e) {
            Log.e(TAG, "homeContent 失败: " + e.getMessage());
        }
        return result.toString();
    }

    @Override
    public String homeVideoContent() throws Exception {
        JSONObject result = new JSONObject();
        try {
            Document doc = Jsoup.parse(fetch("/"), siteUrl);
            result.put("list", parseCards(doc, 30));
        } catch (Exception e) {
            Log.e(TAG, "homeVideoContent 失败: " + e.getMessage());
        }
        return result.toString();
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        JSONObject result = baseListResult();
        int page = parseInt(pg, 1);
        try {
            String baseTid = tid == null ? "" : tid.trim().replace(siteUrl, "");
            while (baseTid.endsWith("/")) baseTid = baseTid.substring(0, baseTid.length() - 1);
            if (!baseTid.startsWith("/")) baseTid = "/" + baseTid;
            String path = page <= 1 ? (baseTid + "/") : (baseTid + "/page/" + page + "/");

            Document doc = Jsoup.parse(fetch(path), siteUrl);
            JSONArray list = parseCards(doc, 0);

            // 分页关键细节：WordPress 分页导航常常只写“1 2 下一页”，按链接最大页码会把总页数误判成 2。
            // 所以改为看有没有“下一页”按钮（a.next）：有就告诉 TVBox 还有下一页（page+1），没有就是最后一页。
            boolean hasNext = doc.selectFirst(".pagination a.next, a.next.page-numbers") != null;
            int pagecount = hasNext ? (page + 1) : page;
            if (list.length() == 0) pagecount = page;

            result.put("page", page);
            result.put("pagecount", pagecount);
            result.put("limit", Math.max(1, list.length()));
            result.put("total", pagecount * Math.max(1, list.length()));
            result.put("list", list);
        } catch (Exception e) {
            Log.e(TAG, "categoryContent 失败: " + e.getMessage());
        }
        return result.toString();
    }

    @Override
    public String detailContent(List<String> ids) throws Exception {
        JSONObject result = new JSONObject();
        try {
            String id = ids.get(0); // 文章完整 URL，例如 https://ddys.app/love-actually/
            Document doc = Jsoup.parse(fetch(id), siteUrl);

            JSONObject vod = new JSONObject();
            vod.put("vod_id", id);
            vod.put("vod_name", firstText(doc, "h1.post-title, h1.entry-title, h1"));

            // 封面：当前主题详情页 .post-image 的背景图常为空 url()，优先读 og:image，再读豆瓣信息块里的封面
            String pic = "";
            Element og = doc.selectFirst("meta[property=og:image]");
            if (og != null) pic = og.attr("content").trim();
            if (pic.length() == 0) pic = attrOr(doc.selectFirst(".doulist-subject img"), "src", "");
            if (pic.length() == 0) pic = picFromStyle(doc.selectFirst(".post-image"));
            if (pic.startsWith("//")) pic = "https:" + pic;
            vod.put("vod_pic", pic);

            // 备注：把“最后更新于 ...”提出来放在角标位置，一眼知道更新到哪一天
            String pageText = textOr(doc.selectFirst(".entry"), "");
            Matcher um = Pattern.compile("最后更新于\\s*([0-9]{4}-[0-9]{2}-[0-9]{2}(?:\\s+[0-9:]{4,8})?)").matcher(pageText);
            vod.put("vod_remarks", um.find() ? um.group(1) : "");

            // 豆瓣信息块（.doulist-subject .abstract）里用 <br> 分隔了导演/演员/简介等行
            String director = "", actor = "", content = "";
            Element abs = doc.selectFirst(".doulist-subject .abstract");
            if (abs != null) {
                // 注意：必须先按原始 HTML 的 <br> / <p> 切开，再逐段转纯文本！
                // 如果直接先 Jsoup.text()，换行会被压成空格导致整段连成一行，导演/演员就拆不出来了。
                String[] segs = abs.html().split("(?i)<br\\s*/?>|</p>\\s*<p[^>]*>");
                for (String seg : segs) {
                    String line = Jsoup.parse(seg).text().trim();
                    if (line.matches("^导演\\s*[:：].*")) {
                        director = line.replaceFirst("^导演\\s*[:：]\\s*", "").trim();
                    } else if (line.matches("^演员\\s*[:：].*")) {
                        actor = line.replaceFirst("^演员\\s*[:：]\\s*", "").trim();
                    } else if (line.matches("^简介\\s*[:：].*")) {
                        content = line.replaceFirst("^简介\\s*[:：]\\s*", "").trim();
                    }
                }
            }
            if (content.length() == 0) {
                // 兜底：正文里挑一段长度正常的纯文字，避开网盘链接和提示语
                for (Element p : doc.select(".entry > p")) {
                    String t = p.text().trim();
                    if (t.length() > 25 && !t.contains("网盘") && !t.contains("PikPak") && !t.contains("点击打开")) {
                        content = t;
                        break;
                    }
                }
            }
            vod.put("vod_director", director);
            vod.put("vod_actor", actor);
            vod.put("vod_content", content);

            fillPlaylists(doc, vod);

            JSONArray list = new JSONArray();
            list.put(vod);
            result.put("list", list);
        } catch (Exception e) {
            Log.e(TAG, "detailContent 失败: " + e.getMessage());
        }
        return result.toString();
    }

    @Override
    public String searchContent(String key, boolean quick) throws Exception {
        return searchContent(key, quick, "1");
    }

    @Override
    public String searchContent(String key, boolean quick, String pg) throws Exception {
        JSONObject result = baseListResult();
        try {
            int page = parseInt(pg, 1);
            String enc = URLEncoder.encode(key, "UTF-8");
            String path = page <= 1 ? ("/?s=" + enc) : ("/search/" + enc + "/page/" + page + "/");
            Document doc = Jsoup.parse(fetch(path), siteUrl);
            JSONArray list = parseCards(doc, 0);
            boolean hasNext = doc.selectFirst(".pagination a.next, a.next.page-numbers") != null;
            int pagecount = list.length() == 0 ? page : (hasNext ? page + 1 : page);
            result.put("page", page);
            result.put("pagecount", pagecount);
            result.put("limit", Math.max(1, list.length()));
            result.put("total", pagecount * Math.max(1, list.length()));
            result.put("list", list);
        } catch (Exception e) {
            Log.e(TAG, "searchContent 失败: " + e.getMessage());
        }
        return result.toString();
    }

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        JSONObject result = new JSONObject();
        result.put("parse", 0); // 直链，无需嗅探解析
        result.put("url", id);
        // 视频服务器（v2.ddys.app）只查 Referer，不带 Cookie 也能 206；带 Cookie 反而多余，这里只给 Referer 和 UA
        JSONObject header = new JSONObject();
        header.put("Referer", siteUrl + "/");
        header.put("User-Agent", UA);
        // 按你仓库 AppYsV2 的习惯，header 存 JSON 字符串
        result.put("header", header.toString());
        return result.toString();
    }

    // ==================== 列表与详情解析 ====================

    private JSONArray parseCards(Document doc, int limit) {
        JSONArray arr = new JSONArray();
        Set<String> seen = new LinkedHashSet<>();

        // 1) 分类页/首页用的网格卡片：article.post-box（带 data-href、背景图封面）
        for (Element box : doc.select("article.post-box")) {
            String id = box.attr("data-href").trim();
            Element link = box.selectFirst(".post-box-title a");
            if (id.length() == 0 && link != null) id = link.attr("href").trim();
            String name = firstText(box, ".post-box-title a");
            if (id.length() == 0 || name.length() == 0 || !seen.add(id)) continue;
            String pic = picFromStyle(box.selectFirst(".post-box-image"));
            String remark = firstText(box, ".post-box-meta");
            arr.put(cardJson(id, name, pic, remark));
            if (limit > 0 && arr.length() >= limit) return arr;
        }

        // 2) 搜索结果页用的纯文字卡片：普通 article + h2.post-title（没有 post-box 类，也没有封面图）
        for (Element box : doc.select("main article")) {
            if (box.hasClass("post-box")) continue;
            Element link = box.selectFirst("h2.post-title a, .entry-header h2 a");
            if (link == null) continue;
            String id = link.attr("href").trim();
            String name = link.text().trim();
            if (id.length() == 0 || name.length() == 0 || !seen.add(id)) continue;
            String pic = picFromStyle(box.selectFirst(".post-image"));
            String remark = firstText(box, ".meta_categories");
            arr.put(cardJson(id, name, pic, remark));
            if (limit > 0 && arr.length() >= limit) return arr;
        }
        return arr;
    }

    private JSONObject cardJson(String id, String name, String pic, String remark) {
        JSONObject o = new JSONObject();
        try {
            o.put("vod_id", id); // 用文章完整 URL 当 vod_id，详情页直接抓它
            o.put("vod_name", name);
            o.put("vod_pic", pic);
            o.put("vod_remarks", remark);
        } catch (Exception ignored) {}
        return o;
    }

    private void fillPlaylists(Document doc, JSONObject vod) throws Exception {
        Element dataEl = doc.selectFirst("script.ddys-playlist-data");
        if (dataEl == null) {
            vod.put("vod_play_from", "");
            vod.put("vod_play_url", "");
            return;
        }
        JSONObject data = new JSONObject(dataEl.html());
        JSONArray nodes = data.optJSONArray("nodes");
        JSONArray seasons = data.optJSONArray("seasons");
        if (nodes == null || seasons == null) return;

        JSONObject defaults = data.optJSONObject("nodeDefaults");
        String defaultPublic = defaults != null ? defaults.optString("public", "v2") : "v2";

        List<String> fromNames = new ArrayList<>();
        List<String> lineUrls = new ArrayList<>();

        for (int i = 0; i < nodes.length(); i++) {
            JSONObject node = nodes.getJSONObject(i);
            // 只取游客公开节点（通常是 v2 亚太线路），跳过 VIP 节点
            if ("vip".equals(node.optString("access", ""))) continue;
            String nodeId = node.optString("id");
            String label = node.optString("label", nodeId);
            List<String> eps = new ArrayList<>();
            for (int s = 0; s < seasons.length(); s++) {
                JSONObject season = seasons.getJSONObject(s);
                String seasonTitle = season.optString("title", "");
                JSONArray tracks = season.optJSONArray("tracks");
                if (tracks == null) continue;
                for (int t = 0; t < tracks.length(); t++) {
                    JSONObject track = tracks.getJSONObject(t);
                    JSONObject sources = track.optJSONObject("nodeSources");
                    String url = sources != null ? sources.optString(nodeId, "") : "";
                    if (url.length() == 0 && nodeId.equals(defaultPublic)) url = track.optString("src", "");
                    if (!url.startsWith("http")) continue;

                    String name = track.optString("title", "").trim();
                    // JSON 里剧集 title 常是纯数字 "1"、"2"，转成 TVBox 上更直观的“第1集”
                    if (name.length() == 0) name = "第" + track.optInt("episode", t + 1) + "集";
                    else if (name.matches("\\d+")) name = "第" + name + "集";
                    if (seasons.length() > 1 && seasonTitle.length() > 0) name = seasonTitle + "·" + name;
                    eps.add(name + "$" + url);
                }
            }
            if (eps.size() > 0) {
                fromNames.add(label);
                lineUrls.add(join(eps, "#"));
            }
        }
        vod.put("vod_play_from", join(fromNames, "$$$"));
        vod.put("vod_play_url", join(lineUrls, "$$$"));
    }

    private String picFromStyle(Element el) {
        if (el == null) return "";
        Matcher m = Pattern.compile("url\\(\\s*['\"]?([^)'\"]+?)['\"]?\\s*\\)").matcher(el.attr("style"));
        if (m.find()) {
            String u = m.group(1).trim();
            return u.startsWith("http") || u.startsWith("//") ? u : "";
        }
        return "";
    }

    // ==================== HTTP 请求与“门禁拦截自动重领” ====================

    private String fetch(String path) throws Exception {
        String url = path.startsWith("http") ? path : siteUrl + (path.startsWith("/") ? path : "/" + path);
        for (int attempt = 0; attempt < 3; attempt++) {
            // 门票快到期了（剩余不足 10 分钟），主动提前重领，不等请求失败
            if (cookie.length() > 0 && cookieExpireAt > 0 && System.currentTimeMillis() > cookieExpireAt - 10 * 60 * 1000L) {
                Log.i(TAG, "Cookie 临近过期，提前自动重领");
                passGateByWebView(false);
            }
            String body = httpGet(url);
            // 注意：门禁页状态码也是 200，必须检查页面特征字符串
            if (!body.contains(GATE_MARK)) return body;
            Log.i(TAG, "检测到门禁页（Cookie 失效或未进门），第 " + (attempt + 1) + " 次自动过门...");
            long verBefore = cookieEpoch;
            passGateByWebView(true, verBefore);
        }
        throw new Exception("ddys 自动过门失败：多次重试后仍被门禁页拦截，请检查网络或稍后重试");
    }

    private String httpGet(String url) throws Exception {
        Request.Builder rb = new Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", UA)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .header("Referer", siteUrl + "/");
        if (cookie.length() > 0) rb.header("Cookie", cookie);
        try (Response resp = httpClient.newCall(rb.build()).execute()) {
            return resp.body() != null ? resp.body().string() : "";
        }
    }

    // ==================== 方案一核心：安卓 WebView 自动过门领 Cookie ====================

    /** 保证不并发重复开多个 WebView；expectEpoch 用于多线程去重 */
    private void passGateByWebView(boolean force) throws Exception {
        passGateByWebView(force, 0L);
    }

    private void passGateByWebView(boolean force, long expectEpoch) throws Exception {
        synchronized (gateLock) {
            if (force && expectEpoch != 0L && cookieEpoch != expectEpoch) {
                // 在我们排队等锁的时候，别的线程已经把新票领好了，直接用现成的
                return;
            }
            if (!force && cookie.length() > 0 && cookieExpireAt > System.currentTimeMillis() + 10 * 60 * 1000L) {
                return;
            }
            runWebViewGateOnce();
        }
    }

    /** 统一把要在安卓主线程执行的同步小任务投递过去执行（注意：任务里不能阻塞等待 JS 回调！） */
    private void runOnMain(final Runnable action) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
            return;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final Exception[] err = new Exception[1];
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try { action.run(); } catch (Exception e) { err[0] = e; } finally { latch.countDown(); }
            }
        });
        if (!latch.await(15, TimeUnit.SECONDS)) throw new Exception("主线程 WebView 操作超时");
        if (err[0] != null) throw err[0];
    }

    /** 在后台线程调用 JS 并同步拿返回值。绝不能在主线程里 await，否则回调也在主线程，会死锁！ */
    private String evalJs(final WebView wv, final String js) throws Exception {
        final String[] holder = new String[1];
        final CountDownLatch latch = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try {
                    wv.evaluateJavascript(js, new ValueCallback<String>() {
                        @Override public void onReceiveValue(String value) {
                            holder[0] = value;
                            latch.countDown();
                        }
                    });
                } catch (Exception e) {
                    latch.countDown();
                }
            }
        });
        latch.await(6, TimeUnit.SECONDS);
        return unquote(holder[0]);
    }

    private void sleep(long ms) throws Exception {
        Thread.sleep(ms);
    }

    /** 在 CSS 坐标 (cssX, cssY) 处派发一次真实手指触摸（ACTION_DOWN + 延迟 ACTION_UP）。 */
    private void tapCss(final WebView wv, final float cssX, final float cssY) throws Exception {
        runOnMain(new Runnable() {
            @Override public void run() {
                // getBoundingClientRect() 给的是 CSS 像素，dispatchTouchEvent 要的是 View 像素，乘 getScale() 换算！
                final float x = cssX * wv.getScale();
                final float y = cssY * wv.getScale();
                final long downTime = SystemClock.uptimeMillis();
                MotionEvent down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0);
                wv.dispatchTouchEvent(down);
                down.recycle();
                // 手指按下停留约 100ms 再抬起，不像机器 0ms 瞬点；用 postDelayed 不卡主线程
                new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override public void run() {
                        try {
                            long upTime = SystemClock.uptimeMillis();
                            MotionEvent up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, x, y, 0);
                            wv.dispatchTouchEvent(up);
                            up.recycle();
                        } catch (Exception ignored) {}
                    }
                }, 110);
            }
        });
        sleep(220); // 等抬起事件真正发出去
    }

    /** 通过 JS 拿到元素中心点坐标（返回 "x,y" 字符串，避免引号转义麻烦），找不到返回空串 */
    private String centerOf(final WebView wv, final String jsExprForEl) throws Exception {
        String script = "(function(){var el=" + jsExprForEl + ";if(!el)return '';" +
                "var r=el.getBoundingClientRect();if(r.width<=0||r.height<=0)return '';" +
                "return Math.round(r.left+r.width/2)+','+Math.round(r.top+r.height/2);})()";
        return evalJs(wv, script);
    }

    private void tapSelectorOrThrow(WebView wv, String jsExprForEl, String desc) throws Exception {
        String xy = centerOf(wv, jsExprForEl);
        if (xy == null || xy.isEmpty() || !xy.contains(",")) throw new Exception("找不到可点击的" + desc);
        String[] parts = xy.split(",");
        tapCss(wv, Float.parseFloat(parts[0]), Float.parseFloat(parts[1]));
    }

    private void runWebViewGateOnce() throws Exception {
        if (Looper.getMainLooper() == null) throw new Exception("安卓主线程 Looper 不可用");
        final Context ctx = hostContext != null ? hostContext : appContext;
        if (ctx == null) throw new Exception("爬虫未拿到 Context，无法启动 WebView 过门");

        final WebView[] box = new WebView[1];
        final ViewGroup[] parentBox = new ViewGroup[1];

        // 1. 在主线程创建 WebView 并加载门禁页
        runOnMain(new Runnable() {
            @Override public void run() {
                CookieManager cm = CookieManager.getInstance();
                cm.setAcceptCookie(true);
                WebView wv = new WebView(ctx);
                box[0] = wv;
                cm.setAcceptThirdPartyCookies(wv, true);

                WebSettings st = wv.getSettings();
                st.setJavaScriptEnabled(true);
                st.setDomStorageEnabled(true);
                st.setDatabaseEnabled(true);
                st.setMediaPlaybackRequiresUserGesture(false);
                st.setSupportZoom(false);
                st.setBuiltInZoomControls(false);
                st.setUseWideViewPort(false);
                st.setLoadWithOverviewMode(false);
                st.setUserAgentString(UA);

                // 尽量挂到前台 Activity 窗口下（全尺寸但 alpha=0.01 近乎全透明），让渲染和可见性状态正常；
                // 找不到 Activity 时兜底用离屏布局 + onResume()，保证页面布局尺寸不为 0、document.hidden 不为 true。
                Activity act = findActivity(ctx);
                int vw = 1080, vh = 1920;
                if (act != null && act.getWindowManager() != null) {
                    android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
                    act.getWindowManager().getDefaultDisplay().getRealMetrics(dm);
                    vw = Math.max(800, dm.widthPixels);
                    vh = Math.max(1200, dm.heightPixels);
                }
                if (act != null && !act.isFinishing()) {
                    ViewGroup decor = (ViewGroup) act.getWindow().getDecorView();
                    FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(vw, vh);
                    decor.addView(wv, lp);
                    parentBox[0] = decor;
                    wv.setAlpha(0.01f);
                } else {
                    wv.measure(View.MeasureSpec.makeMeasureSpec(vw, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(vh, View.MeasureSpec.EXACTLY));
                    wv.layout(0, 0, vw, vh);
                }
                wv.setVisibility(View.VISIBLE);
                wv.onResume();
                wv.resumeTimers();

                wv.setWebViewClient(new WebViewClient() {
                    @Override public boolean shouldOverrideUrlLoading(WebView view, String url) {
                        return false; // 所有跳转都在 WebView 内部完成
                    }
                });

                // 清掉 CookieManager 里旧的 ddys_protect_ 残票，防止后面误把残票当新票收进来
                String old = cm.getCookie(siteUrl + "/");
                if (old != null) {
                    for (String item : old.split(";")) {
                        String kv = item.trim();
                        int eq = kv.indexOf('=');
                        if (eq > 0 && kv.substring(0, eq).startsWith("ddys_protect_")) {
                            cm.setCookie(siteUrl + "/", kv.substring(0, eq) + "=; Path=/; Max-Age=0");
                        }
                    }
                }
                wv.loadUrl(siteUrl + "/");
            }
        });

        try {
            // 2. 等门禁表单和 Cap 组件加载出来（最多等 25 秒）
            boolean ready = false;
            long t0 = System.currentTimeMillis();
            while (System.currentTimeMillis() - t0 < 25000) {
                String st = evalJs(box[0],
                        "document.querySelector('#ddys_protect_password') ? " +
                        "((window.customElements && customElements.get('cap-widget') && " +
                        "document.querySelector('cap-widget') && document.querySelector('cap-widget').shadowRoot && " +
                        "document.querySelector('cap-widget').shadowRoot.querySelector('[part=\"trigger\"]')) ? 'READY' : 'LOADING') " +
                        ": 'NO_GATE'");
                if ("READY".equals(st)) { ready = true; break; }
                if ("NO_GATE".equals(st)) {
                    // 没出现门页：可能已经处于登录态，直接看 CookieManager 有没有票
                    String ck = extractProtectCookie(CookieManager.getInstance().getCookie(siteUrl + "/"));
                    if (ck.length() > 0) { acceptNewCookie(ck); return; }
                }
                sleep(500);
            }
            if (!ready) throw new Exception("门禁页面加载超时（25秒未出现密码框或验证组件），请检查盒子能否打开 " + siteUrl);

            // 3. 先在密码输入框上点一下（产生真实聚焦/触摸行为记录），再填入密码
            tapSelectorOrThrow(box[0], "document.querySelector('#ddys_protect_password')", "密码输入框");
            evalJs(box[0], "(function(){var i=document.querySelector('#ddys_protect_password');" +
                    "i.value=" + JSONObject.quote(gatePwd) + ";" +
                    "i.dispatchEvent(new Event('input',{bubbles:true}));" +
                    "i.dispatchEvent(new Event('change',{bubbles:true}));return 'ok';})()");
            sleep(400);

            // 4. 点击 Cap 验证框，最多尝试 3 次；每次等最多 20 秒算出 token
            boolean solved = false;
            for (int attempt = 1; attempt <= 3 && !solved; attempt++) {
                tapSelectorOrThrow(box[0],
                        "document.querySelector('cap-widget').shadowRoot.querySelector('[part=\"trigger\"]')",
                        "人机验证框");
                long ts = System.currentTimeMillis();
                while (System.currentTimeMillis() - ts < 20000) {
                    sleep(800);
                    String tok = evalJs(box[0],
                            "(function(){var w=document.querySelector('cap-widget');" +
                            "if(w && w.token) return 'OK';" +
                            "var b=document.querySelector('[data-ddys-protect-submit]');" +
                            "return (b && !b.disabled) ? 'OK' : '';})()");
                    if ("OK".equals(tok)) { solved = true; break; }
                }
                Log.i(TAG, "Cap 验证第 " + attempt + " 次尝试结果: " + (solved ? "通过" : "未通过，重试"));
            }
            if (!solved) throw new Exception("WebView 模拟触摸未通过 Cap 验证（Cap 交互策略可能有升级）");

            // 5. 点击“进入”提交按钮（只走真实触摸点击，不盲目重复 JS submit，避免一次性令牌被二次消耗）
            tapSelectorOrThrow(box[0], "document.querySelector('[data-ddys-protect-submit]')", "进入按钮");

            // 6. 从系统 CookieManager 里捞出新签发的 ddys_protect_ 门票（最多等 20 秒）
            long tc = System.currentTimeMillis();
            boolean reTapped = false;
            while (System.currentTimeMillis() - tc < 20000) {
                String raw = CookieManager.getInstance().getCookie(siteUrl + "/");
                String ck = extractProtectCookie(raw);
                if (ck.length() > 0) {
                    CookieManager.getInstance().flush();
                    acceptNewCookie(ck);
                    Log.i(TAG, "WebView 自动过门成功，已拿到新 Cookie");
                    return;
                }
                // 5 秒还没拿到票且人还停在门禁页上，再补点一次提交按钮
                if (!reTapped && System.currentTimeMillis() - tc > 5000) {
                    reTapped = true;
                    String stillGate = evalJs(box[0], "document.querySelector('#ddys_protect_password') ? '1' : '0'");
                    if ("1".equals(stillGate)) {
                        tapSelectorOrThrow(box[0], "document.querySelector('[data-ddys-protect-submit]')", "进入按钮");
                    }
                }
                sleep(500);
            }
            throw new Exception("已提交密码表单，但 20 秒内未在 CookieManager 中拿到 ddys_protect_ Cookie（可能密码已改或服务器拒发）");
        } finally {
            // 7. 无论如何都在主线程销毁临时 WebView，绝不泄漏内存
            runOnMain(new Runnable() {
                @Override public void run() {
                    WebView wv = box[0];
                    if (wv != null) {
                        try {
                            wv.loadUrl("about:blank");
                            if (parentBox[0] != null) parentBox[0].removeView(wv);
                            wv.removeAllViews();
                            wv.destroy();
                        } catch (Exception ignored) {}
                    }
                }
            });
        }
    }

    // ==================== Cookie 存取与辅助方法 ====================

    private String extractProtectCookie(String cookieHeader) {
        if (cookieHeader == null) return "";
        StringBuilder sb = new StringBuilder();
        for (String item : cookieHeader.split(";")) {
            String kv = item.trim();
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            String name = kv.substring(0, eq);
            String val = kv.substring(eq + 1);
            if (name.startsWith("ddys_protect_") && val.length() > 0) {
                if (sb.length() > 0) sb.append("; ");
                sb.append(name).append("=").append(val);
            }
        }
        return sb.toString();
    }

    private void setCookie(String raw, boolean save) {
        // 允许用户传完整 Cookie 头（里面可能混了别的统计 Cookie），只挑 ddys_protect_ 提取
        String extracted = extractProtectCookie(raw);
        String use = extracted.length() > 0 ? extracted : raw.trim();
        acceptNewCookieInternal(use, save);
    }

    private void acceptNewCookie(String ck) {
        acceptNewCookieInternal(ck, true);
    }

    private void acceptNewCookieInternal(String ck, boolean save) {
        this.cookie = ck;
        this.cookieExpireAt = parseExpireAt(ck);
        this.cookieEpoch++;
        if (save && appContext != null) {
            try {
                SharedPreferences sp = appContext.getSharedPreferences("ddys_web_store", Context.MODE_PRIVATE);
                sp.edit().putString("gate_cookie", ck).putLong("gate_expire", cookieExpireAt).apply();
            } catch (Exception ignored) {}
        }
    }

    private void loadSavedCookie() {
        if (appContext == null) return;
        try {
            SharedPreferences sp = appContext.getSharedPreferences("ddys_web_store", Context.MODE_PRIVATE);
            String ck = sp.getString("gate_cookie", "");
            long exp = sp.getLong("gate_expire", 0);
            // 本地存票只要还没过期就可以先试着用；服务器就算提前废票，fetch 里也会靠门禁页特征自动重领
            if (ck.length() > 0 && (exp == 0 || exp > System.currentTimeMillis() + 60 * 1000L)) {
                this.cookie = ck;
                this.cookieExpireAt = exp;
            }
        } catch (Exception ignored) {}
    }

    /** Cookie 值解开后形如 v2|site|1|1|1798909492|签名，第 5 段就是 Unix 秒级到期时间戳 */
    private long parseExpireAt(String ck) {
        try {
            int eq = ck.indexOf('=');
            String val = eq >= 0 ? ck.substring(eq + 1) : ck;
            String decoded = URLDecoder.decode(val, "UTF-8");
            String[] parts = decoded.split("\\|");
            if (parts.length >= 5) return Long.parseLong(parts[4].trim()) * 1000L;
        } catch (Exception ignored) {}
        return 0;
    }

    private static Activity findActivity(Context ctx) {
        while (ctx instanceof android.content.ContextWrapper) {
            if (ctx instanceof Activity) return (Activity) ctx;
            Context base = ((android.content.ContextWrapper) ctx).getBaseContext();
            if (base == null || base == ctx) break;
            ctx = base;
        }
        return ctx instanceof Activity ? (Activity) ctx : null;
    }

    private static String unquote(String jsResult) {
        if (jsResult == null || jsResult.equals("null")) return "";
        try {
            return new JSONArray("[" + jsResult + "]").getString(0);
        } catch (Exception e) {
            String s = jsResult.trim();
            if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) return s.substring(1, s.length() - 1);
            return s;
        }
    }

    private String stripSlash(String s) {
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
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

    private String firstText(Element root, String selector) {
        if (root == null) return "";
        Element el = root.selectFirst(selector);
        return el != null ? el.text().trim() : "";
    }

    private String textOr(Element el, String def) {
        return el != null ? el.text().trim() : def;
    }

    private String attrOr(Element el, String attr, String def) {
        return el != null ? el.attr(attr).trim() : def;
    }

    private int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    private String join(List<String> items, String sep) {
        StringBuilder sb = new StringBuilder();
        for (String s : items) {
            if (sb.length() > 0) sb.append(sep);
            sb.append(s);
        }
        return sb.toString();
    }

    /** 内部小结构，仅用于首页分类拼接 */
    private static class ClassItem {
        final String id;
        final String name;
        ClassItem(String id, String name) { this.id = id; this.name = name; }
    }
}
