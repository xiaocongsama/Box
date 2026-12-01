package com.github.tvbox.osc.api;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.widget.Toast;

import com.github.tvbox.osc.util.HawkConfig;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lzy.okgo.OkGo;
import com.orhanobut.hawk.Hawk;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import okhttp3.Response;

/**
 * 老人版远程多源自动故障转移与本地记忆管理器：
 * 1. 优先从国内 Gitee 直连拉取最新的 elder-sources.json 并缓存到本地。
 * 2. 本地通过 Hawk 记住上一次成功加载的源，下次开机直接秒连该源，不会每次都从第一个重试。
 * 3. 当当前源失效/过期时，自动强刷公网最新清单并顺延切换到下一条可用源，成功后更新本地记录。
 */
public class ElderSourceManager {

    private static final String KEY_ACTIVE_URL = "elder_active_vod_url";
    private static final String KEY_REMOTE_CACHE = "elder_remote_sources_cache";

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static final List<String> REMOTE_LIST_URLS = Arrays.asList(
            "https://gitee.com/xiaocongsama/elder_-sources/raw/master/elder-sources.json",
            "https://gitee.com/xiaocongsama/elder_-sources/raw/main/elder-sources.json",
            "https://fastly.jsdelivr.net/gh/xiaocongsama/TV@fongmi/elder-sources.json",
            "https://gcore.jsdelivr.net/gh/xiaocongsama/TV@fongmi/elder-sources.json"
    );

    private static final String FALLBACK_JSON = "{\n" +
            "  \"urls\": [\n" +
            "    {\"name\": \"饭太硬主力\", \"url\": \"http://www.饭太硬.com/tv\"},\n" +
            "    {\"name\": \"肥猫主力\", \"url\": \"http://肥猫.com/\"},\n" +
            "    {\"name\": \"OK主力\", \"url\": \"http://ok321.top/tv\"},\n" +
            "    {\"name\": \"饭太硬备用\", \"url\": \"http://www.饭太硬.net/tv\"},\n" +
            "    {\"name\": \"摸鱼儿备用\", \"url\": \"http://我不是.摸鱼儿.top\"},\n" +
            "    {\"name\": \"肥猫备用\", \"url\": \"http://肥猫.net/\"}\n" +
            "  ]\n" +
            "}";

    private static class SourceEntry {
        final String name;
        final String url;

        SourceEntry(String name, String url) {
            this.name = name;
            this.url = url;
        }
    }

    public static void loadWithFailover(boolean useCache, ApiConfig.LoadConfigCallback finalCallback, Activity activity) {
        // 后台静默更新公网源清单到本地缓存，不阻塞当前开机加载
        new Thread(ElderSourceManager::refreshRemoteList).start();

        String initialUrl = resolveInitialUrl();
        Set<String> tried = new LinkedHashSet<>();
        if (!TextUtils.isEmpty(initialUrl)) {
            tried.add(initialUrl);
            Hawk.put(HawkConfig.API_URL, initialUrl);
        }
        loadCandidate(initialUrl, useCache, tried, false, finalCallback, activity);
    }

    private static String resolveInitialUrl() {
        String activeUrl = Hawk.get(KEY_ACTIVE_URL, "");
        if (!TextUtils.isEmpty(activeUrl)) return activeUrl;

        String existing = Hawk.get(HawkConfig.API_URL, "");
        if (!TextUtils.isEmpty(existing)) return existing;

        List<SourceEntry> candidates = getCachedCandidates();
        return candidates.isEmpty() ? "" : candidates.get(0).url;
    }

    private static void loadCandidate(String url, boolean useCache, Set<String> tried, boolean refreshedRemote,
                                      ApiConfig.LoadConfigCallback finalCallback, Activity activity) {
        if (TextUtils.isEmpty(url)) {
            tryNextCandidate(tried, refreshedRemote, finalCallback, activity);
            return;
        }
        Hawk.put(HawkConfig.API_URL, url);
        ApiConfig.get().loadConfig(useCache, new ApiConfig.LoadConfigCallback() {
            @Override
            public void retry() {
                finalCallback.retry();
            }

            @Override
            public void success() {
                // 加载成功：持久化记住当前可用源，下次开机直接用它秒开
                Hawk.put(KEY_ACTIVE_URL, url);
                Hawk.put(HawkConfig.API_URL, url);
                finalCallback.success();
            }

            @Override
            public void error(String msg) {
                tryNextCandidate(tried, refreshedRemote, finalCallback, activity);
            }
        }, activity);
    }

    private static void tryNextCandidate(Set<String> tried, boolean refreshedRemote,
                                         ApiConfig.LoadConfigCallback finalCallback, Activity activity) {
        if (!refreshedRemote) {
            new Thread(() -> {
                refreshRemoteList();
                MAIN_HANDLER.post(() -> tryNextCandidate(tried, true, finalCallback, activity));
            }).start();
            return;
        }

        List<SourceEntry> candidates = getCachedCandidates();
        for (SourceEntry entry : candidates) {
            if (TextUtils.isEmpty(entry.url) || tried.contains(entry.url)) continue;
            tried.add(entry.url);
            MAIN_HANDLER.post(() -> {
                if (activity != null && !activity.isFinishing()) {
                    Toast.makeText(activity, "正在自动切换线路：" + entry.name, Toast.LENGTH_SHORT).show();
                }
            });
            loadCandidate(entry.url, false, tried, true, finalCallback, activity);
            return;
        }

        finalCallback.error("所有视频源暂时不可用，请检查网络或更新 Gitee 源清单");
    }

    private static synchronized void refreshRemoteList() {
        for (String listUrl : REMOTE_LIST_URLS) {
            try (Response response = OkGo.<String>get(listUrl).execute()) {
                if (response != null && response.isSuccessful() && response.body() != null) {
                    String body = response.body().string();
                    if (!parseEntries(body).isEmpty()) {
                        Hawk.put(KEY_REMOTE_CACHE, body);
                        return;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static List<SourceEntry> getCachedCandidates() {
        Map<String, SourceEntry> ordered = new LinkedHashMap<>();
        String cached = Hawk.get(KEY_REMOTE_CACHE, "");
        for (SourceEntry e : parseEntries(cached)) {
            if (!TextUtils.isEmpty(e.url)) ordered.put(e.url, e);
        }
        for (SourceEntry e : parseEntries(FALLBACK_JSON)) {
            if (!TextUtils.isEmpty(e.url) && !ordered.containsKey(e.url)) ordered.put(e.url, e);
        }
        return new ArrayList<>(ordered.values());
    }

    private static List<SourceEntry> parseEntries(String json) {
        List<SourceEntry> list = new ArrayList<>();
        if (TextUtils.isEmpty(json)) return list;
        try {
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj != null && obj.has("urls") && obj.get("urls").isJsonArray()) {
                JsonArray arr = obj.getAsJsonArray("urls");
                for (JsonElement el : arr) {
                    if (!el.isJsonObject()) continue;
                    JsonObject item = el.getAsJsonObject();
                    String url = item.has("url") ? item.get("url").getAsString().trim() : "";
                    String name = item.has("name") ? item.get("name").getAsString().trim() : "备用线路";
                    if (!TextUtils.isEmpty(url)) {
                        list.add(new SourceEntry(name, url));
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return list;
    }
}
