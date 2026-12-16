package local.tcl.geminilive;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.util.Log;

import org.json.JSONObject;

import java.net.Proxy;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

public class TvToolExecutor {
    private static final String TAG = "TvToolExecutor";
    private static final MediaType JSON_TYPE = MediaType.get("application/json; charset=utf-8");

    public static class ExecResult {
        public String resultText = "";
        public String mode = "";
        public String track = "";
        public String url = "";
        public boolean shouldCloseVoice = false;
        public boolean shouldPowerOff = false;
    }

    private static class AppEntry {
        final String packageName;
        final String label;
        final String labelLower;

        AppEntry(String pkg, String label) {
            this.packageName = pkg;
            this.label = label;
            this.labelLower = label.toLowerCase(Locale.ROOT);
        }
    }

    private final Context context;
    private final String bridgeBaseUrl;
    private final String mijiaBridgeBaseUrl;
    private final OkHttpClient lanClient;

    public TvToolExecutor(Context context, String bridgeBaseUrl) {
        this(context, bridgeBaseUrl, "http://192.168.1.100:8097");
    }

    public TvToolExecutor(Context context, String bridgeBaseUrl, String mijiaBridgeBaseUrl) {
        this.context = context.getApplicationContext();
        String base = (bridgeBaseUrl == null || bridgeBaseUrl.trim().isEmpty())
                ? "http://192.168.1.100:8096"
                : bridgeBaseUrl.trim();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        this.bridgeBaseUrl = base;

        String mBase = (mijiaBridgeBaseUrl == null || mijiaBridgeBaseUrl.trim().isEmpty())
                ? "http://192.168.1.100:8097"
                : mijiaBridgeBaseUrl.trim();
        if (mBase.endsWith("/")) {
            mBase = mBase.substring(0, mBase.length() - 1);
        }
        this.mijiaBridgeBaseUrl = mBase;

        this.lanClient = new OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(5, TimeUnit.SECONDS)
                .build();
    }

    public ExecResult execute(String toolName, JSONObject args) {
        ExecResult r = new ExecResult();
        try {
            if ("get_shop_daily_brief".equals(toolName)) {
                r.resultText = getJson(bridgeBaseUrl + "/api/shop/daily_brief").optString("result", "");
                return r;
            }
            if ("get_shop_history".equals(toolName)) {
                String kind = args != null ? args.optString("kind", "monthly") : "monthly";
                String dateFilter = args != null ? args.optString("date_filter", "") : "";
                String url = bridgeBaseUrl + "/api/shop/history?kind=" + enc(kind)
                        + "&date_filter=" + enc(dateFilter);
                r.resultText = getJson(url).optString("result", "");
                return r;
            }
            if ("search_local_stories".equals(toolName)) {
                String query = args != null ? args.optString("query", "") : "";
                String url = bridgeBaseUrl + "/api/stories/search?query=" + enc(query);
                r.resultText = getJson(url).optString("result", "");
                return r;
            }
            if ("play_local_story".equals(toolName)) {
                JSONObject body = new JSONObject();
                body.put("story_name", args != null ? args.optString("story_name", "") : "");
                body.put("episode", args != null ? args.optInt("episode", 0) : 0);
                body.put("action", args != null ? args.optString("action", "play") : "play");
                String sp = args != null ? args.optString("speaker", "本机") : "本机";
                if (sp == null || sp.trim().isEmpty() || "电视".equals(sp.trim())) {
                    sp = "本机";
                }
                body.put("speaker", sp);
                JSONObject resp = postJson(bridgeBaseUrl + "/api/stories/play", body);
                r.mode = resp.optString("mode", "");
                r.track = resp.optString("track", "");
                r.url = resp.optString("url", "");
                r.resultText = resp.optString("result", "");
                return r;
            }
            if ("open_tv_app".equals(toolName)) {
                String appName = args != null ? args.optString("app_name", "") : "";
                return openTvApp(appName);
            }
            if ("control_tv".equals(toolName)) {
                String action = args != null ? args.optString("action", "") : "";
                return controlTv(action);
            }
            if ("control_home_device".equals(toolName)) {
                JSONObject body = new JSONObject();
                body.put("target", args != null ? args.optString("target", "") : "");
                body.put("action", args != null ? args.optString("action", "on") : "on");
                JSONObject resp = postJson(mijiaBridgeBaseUrl + "/api/home/control", body);
                r.resultText = resp.optString("result", "执行完成");
                return r;
            }
            r.resultText = "不支持的工具: " + toolName;
            return r;
        } catch (Exception e) {
            Log.e(TAG, "Tool execution error: " + toolName, e);
            r.resultText = "内网接口或电视操作失败：" + e.getMessage();
            return r;
        }
    }

    public ExecResult stepLocalTrack(String action, String currentTrack) {
        ExecResult r = new ExecResult();
        try {
            JSONObject body = new JSONObject();
            body.put("action", action);
            body.put("speaker", "本机");
            body.put("current_track", currentTrack == null ? "" : currentTrack);
            JSONObject resp = postJson(bridgeBaseUrl + "/api/stories/play", body);
            r.mode = resp.optString("mode", "");
            r.track = resp.optString("track", "");
            r.url = resp.optString("url", "");
            r.resultText = resp.optString("result", "");
        } catch (Exception e) {
            Log.e(TAG, "stepLocalTrack error", e);
            r.resultText = "切集失败: " + e.getMessage();
        }
        return r;
    }

    private ExecResult openTvApp(String rawName) {
        ExecResult r = new ExecResult();
        String query = rawName == null ? "" : rawName.trim();
        if (query.isEmpty()) {
            r.resultText = "请告诉我你想打开哪个电视应用。";
            return r;
        }
        String qLower = query.toLowerCase(Locale.ROOT);
        List<AppEntry> installed = queryLaunchableApps();

        // 1. Check alias table first for common TV apps
        String targetPkg = matchAliasPackage(qLower, installed);
        AppEntry matched = null;
        if (targetPkg != null) {
            for (AppEntry e : installed) {
                if (e.packageName.equals(targetPkg)) {
                    matched = e;
                    break;
                }
            }
            if (matched == null && launchPackage(targetPkg)) {
                r.resultText = "已为你打开 " + query;
                r.shouldCloseVoice = true;
                return r;
            }
        }

        // 2. Exact / contains match against installed app labels and package names
        if (matched == null) {
            for (AppEntry e : installed) {
                if (e.labelLower.equals(qLower)) {
                    matched = e;
                    break;
                }
            }
        }
        if (matched == null) {
            for (AppEntry e : installed) {
                if (e.labelLower.contains(qLower) || qLower.contains(e.labelLower)
                        || e.packageName.toLowerCase(Locale.ROOT).contains(qLower)) {
                    matched = e;
                    break;
                }
            }
        }

        if (matched == null) {
            StringBuilder sb = new StringBuilder("没在电视上找到「").append(query).append("」。当前已安装的常用应用有：");
            int count = 0;
            for (AppEntry e : installed) {
                if (e.packageName.equals(context.getPackageName())) continue;
                if (count > 0) sb.append("、");
                sb.append(e.label);
                count++;
                if (count >= 8) break;
            }
            r.resultText = sb.toString();
            return r;
        }

        if (launchPackage(matched.packageName)) {
            r.resultText = "已为你打开 " + matched.label;
            r.shouldCloseVoice = true;
        } else {
            r.resultText = "找到了 " + matched.label + "，但无法拉起它的主界面。";
        }
        return r;
    }

    private String matchAliasPackage(String q, List<AppEntry> installed) {
        Map<String, String[]> aliases = new LinkedHashMap<>();
        aliases.put("com.xiaodianshi.tv.yst", new String[]{"b站", "bilibili", "哔哩哔哩", "小电视", "云视听小电视", "bilibilitv"});
        aliases.put("com.google.android.youtube.tv", new String[]{"youtube", "油管", "优兔", "ytb"});
        aliases.put("com.netease.filmlytv", new String[]{"爆米花", "网易爆米花", "filmly", "网易电影"});
        aliases.put("com.github.mytv.android", new String[]{"mytv", "我的电视", "电视直播", "直播", "看电视", "港澳台"});
        aliases.put("app.opentv", new String[]{"opentv", "open tv"});
        aliases.put("app.orchard.tv", new String[]{"aerial", "视频桌面", "桌面", "主页"});
        aliases.put("com.tcl.settings", new String[]{"设置", "系统设置", "电视设置"});
        aliases.put("com.tcl.MultiScreenInteraction_TV", new String[]{"投屏", "多屏互动", "无线投屏"});
        aliases.put("com.tcl.ui_mediaCenter", new String[]{"媒体中心", "本地视频", "u盘", "文件管理"});
        aliases.put("com.ktcp.video", new String[]{"腾讯", "腾讯视频", "云视听极光", "极光"});
        aliases.put("com.gitvdemo.video", new String[]{"爱奇艺", "奇异果", "银河奇异果"});
        aliases.put("com.hunantv.license", new String[]{"芒果", "芒果tv"});
        aliases.put("com.cibn.tv", new String[]{"优酷", "酷喵"});

        for (Map.Entry<String, String[]> entry : aliases.entrySet()) {
            for (String kw : entry.getValue()) {
                if (q.contains(kw)) {
                    String pkg = entry.getKey();
                    for (AppEntry app : installed) {
                        if (app.packageName.equals(pkg)) return pkg;
                    }
                    // Also check if package is installed even without leanback intent
                    try {
                        context.getPackageManager().getPackageInfo(pkg, 0);
                        return pkg;
                    } catch (Exception ignored) {}
                }
            }
        }
        return null;
    }

    private List<AppEntry> queryLaunchableApps() {
        PackageManager pm = context.getPackageManager();
        Map<String, AppEntry> map = new LinkedHashMap<>();

        Intent leanbackIntent = new Intent(Intent.ACTION_MAIN);
        leanbackIntent.addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
        collectApps(pm, leanbackIntent, map);

        Intent launcherIntent = new Intent(Intent.ACTION_MAIN);
        launcherIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        collectApps(pm, launcherIntent, map);

        return new ArrayList<>(map.values());
    }

    private void collectApps(PackageManager pm, Intent intent, Map<String, AppEntry> out) {
        List<ResolveInfo> list = pm.queryIntentActivities(intent, 0);
        if (list == null) return;
        for (ResolveInfo ri : list) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (pkg == null || out.containsKey(pkg)) continue;
            CharSequence labelCs = ri.loadLabel(pm);
            String label = (labelCs != null && labelCs.length() > 0) ? labelCs.toString().trim() : pkg;
            out.put(pkg, new AppEntry(pkg, label));
        }
    }

    private boolean launchPackage(String pkg) {
        try {
            PackageManager pm = context.getPackageManager();
            Intent intent = pm.getLeanbackLaunchIntentForPackage(pkg);
            if (intent == null) {
                intent = pm.getLaunchIntentForPackage(pkg);
            }
            if (intent == null) return false;
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            context.startActivity(intent);
            Log.i(TAG, "Launched TV package: " + pkg);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "launchPackage failed: " + pkg, e);
            return false;
        }
    }

    private ExecResult controlTv(String rawAction) {
        ExecResult r = new ExecResult();
        String act = rawAction == null ? "" : rawAction.trim().toLowerCase(Locale.ROOT);
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);

        if ("exit".equals(act) || "close".equals(act) || "hide".equals(act)
                || "退出".equals(act) || "退下".equals(act) || "关闭语音".equals(act) || "我要看电视".equals(act)) {
            r.resultText = "好的，有需要随时叫我。";
            r.shouldCloseVoice = true;
            return r;
        }
        if ("power_off".equals(act) || "sleep".equals(act) || "standby".equals(act)
                || "关机".equals(act) || "关闭电视".equals(act) || "息屏".equals(act) || "待机".equals(act)) {
            if (!TvPowerAccessibilityService.isAvailable()) {
                r.resultText = "语音关机控制服务未开启，请先启用小谷语音关机无障碍服务。";
                return r;
            }
            r.resultText = "好的，马上为你关闭电视。";
            r.shouldPowerOff = true;
            return r;
        }
        if ("home".equals(act) || "返回桌面".equals(act) || "回桌面".equals(act)) {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(home);
            r.resultText = "好的，已返回电视桌面。";
            r.shouldCloseVoice = true;
            return r;
        }
        if (am != null) {
            if ("volume_up".equals(act) || "调大音量".equals(act) || "大声点".equals(act)) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI);
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI);
                r.resultText = "已调大音量。";
                return r;
            }
            if ("volume_down".equals(act) || "调小音量".equals(act) || "小声点".equals(act)) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI);
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI);
                r.resultText = "已调小音量。";
                return r;
            }
            if ("mute".equals(act) || "静音".equals(act)) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI);
                r.resultText = "已静音。";
                return r;
            }
            if ("unmute".equals(act) || "取消静音".equals(act)) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI);
                r.resultText = "已取消静音。";
                return r;
            }
        }
        r.resultText = "暂不支持的电视控制操作：" + rawAction;
        return r;
    }

    private JSONObject getJson(String url) throws Exception {
        Request req = new Request.Builder().url(url).get().build();
        try (Response resp = lanClient.newCall(req).execute()) {
            String raw = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) {
                JSONObject err = new JSONObject();
                err.put("result", "接口返回错误 HTTP " + resp.code());
                return err;
            }
            return new JSONObject(raw);
        }
    }

    private JSONObject postJson(String url, JSONObject body) throws Exception {
        Request req = new Request.Builder()
                .url(url)
                .post(RequestBody.create(body.toString(), JSON_TYPE))
                .build();
        try (Response resp = lanClient.newCall(req).execute()) {
            String raw = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) {
                JSONObject err = new JSONObject();
                err.put("result", "接口返回错误 HTTP " + resp.code());
                return err;
            }
            return new JSONObject(raw);
        }
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s == null ? "" : s, "UTF-8");
    }

    public void shutdown() {
        try {
            lanClient.dispatcher().executorService().shutdown();
            lanClient.connectionPool().evictAll();
        } catch (Exception ignored) {}
    }
}
