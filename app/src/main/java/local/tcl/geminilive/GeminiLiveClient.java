package local.tcl.geminilive;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.Authenticator;
import okhttp3.Credentials;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.Route;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

public class GeminiLiveClient {
    private static final String TAG = "TvGeminiLiveClient";
    public static final String CONFIG_FILE_NAME = "gemini_config.properties";

    public interface Listener {
        void onConnecting();
        void onReady();
        void onAudioChunk(byte[] pcm24k);
        void onInterrupted();
        void onTurnComplete();
        void onInputTranscript(String text);
        void onOutputTranscript(String text);
        void onToolRunning(String displayLabel);
        void onPlayOnTv(String trackName, String audioUrl);
        void onRequestCloseAfterAction(String toastMsg);
        void onRequestPowerOff();
        void onError(String message);
        void onClosed(String reason);
    }

    public static class Config {
        public String apiKey = "";
        public String model = "gemini-4-live";
        public String voice = "Aoede";
        public String proxyHost = "";
        public int proxyPort = 0;
        public String proxyUser = "";
        public String proxyPass = "";
        public String bridgeUrl = "http://192.168.1.100:8096";
        public String mijiaBridgeUrl = "http://192.168.1.100:8097";

        public boolean isValid() {
            return apiKey != null && !apiKey.trim().isEmpty();
        }
    }

    private final Context context;
    private final Listener listener;
    private OkHttpClient client;
    private WebSocket webSocket;
    private TvToolExecutor toolExecutor;
    private ExecutorService toolThreadPool;
    private volatile boolean setupDone = false;
    private volatile boolean closedByUser = false;

    public GeminiLiveClient(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public static Config loadConfig(Context context) {
        Config cfg = new Config();
        File f = new File(context.getFilesDir(), CONFIG_FILE_NAME);
        if (!f.exists()) return cfg;
        try (FileInputStream fis = new FileInputStream(f)) {
            Properties props = new Properties();
            props.load(fis);
            cfg.apiKey = props.getProperty("api_key", "").trim();
            cfg.model = props.getProperty("model", "gemini-4-live").trim();
            cfg.voice = props.getProperty("voice", "Aoede").trim();
            cfg.proxyHost = props.getProperty("proxy_host", "").trim();
            String portStr = props.getProperty("proxy_port", "0").trim();
            try {
                cfg.proxyPort = Integer.parseInt(portStr);
            } catch (NumberFormatException ignored) {
                cfg.proxyPort = 0;
            }
            cfg.proxyUser = props.getProperty("proxy_user", "").trim();
            cfg.proxyPass = props.getProperty("proxy_pass", "").trim();
            cfg.bridgeUrl = props.getProperty("bridge_url", "http://192.168.1.100:8096").trim();
            cfg.mijiaBridgeUrl = props.getProperty("mijia_bridge_url", "http://192.168.1.100:8097").trim();
        } catch (Exception e) {
            Log.e(TAG, "Failed to load config", e);
        }
        return cfg;
    }

    public void connect(Config cfg) {
        closedByUser = false;
        setupDone = false;
        toolExecutor = new TvToolExecutor(context, cfg.bridgeUrl, cfg.mijiaBridgeUrl);
        toolThreadPool = Executors.newSingleThreadExecutor();
        listener.onConnecting();

        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS);

        if (cfg.proxyHost != null && !cfg.proxyHost.isEmpty() && cfg.proxyPort > 0) {
            Proxy proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress(cfg.proxyHost, cfg.proxyPort));
            builder.proxy(proxy);
            if (cfg.proxyUser != null && !cfg.proxyUser.isEmpty()) {
                final String credential = Credentials.basic(cfg.proxyUser, cfg.proxyPass == null ? "" : cfg.proxyPass);
                builder.proxyAuthenticator(new Authenticator() {
                    @Override
                    public Request authenticate(Route route, Response response) {
                        if (response.request().header("Proxy-Authorization") != null) {
                            return null;
                        }
                        return response.request().newBuilder()
                                .header("Proxy-Authorization", credential)
                                .build();
                    }
                });
            }
        }

        client = builder.build();
        String url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key="
                + cfg.apiKey;
        Request request = new Request.Builder().url(url).build();

        webSocket = client.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket ws, Response response) {
                Log.i(TAG, "WebSocket opened, sending setup for model=" + cfg.model);
                sendSetup(ws, cfg);
            }

            @Override
            public void onMessage(WebSocket ws, String text) {
                handleServerJson(text);
            }

            @Override
            public void onMessage(WebSocket ws, ByteString bytes) {
                handleServerJson(bytes.utf8());
            }

            @Override
            public void onClosing(WebSocket ws, int code, String reason) {
                Log.i(TAG, "WebSocket closing: " + code + " " + reason);
                ws.close(1000, null);
            }

            @Override
            public void onClosed(WebSocket ws, int code, String reason) {
                Log.i(TAG, "WebSocket closed: " + code + " " + reason);
                setupDone = false;
                if (!closedByUser) {
                    listener.onClosed(reason == null || reason.isEmpty() ? ("连接已断开(" + code + ")") : reason);
                }
            }

            @Override
            public void onFailure(WebSocket ws, Throwable t, Response response) {
                Log.e(TAG, "WebSocket failure: " + t.getMessage(), t);
                setupDone = false;
                if (!closedByUser) {
                    String msg = t.getMessage();
                    if (response != null) {
                        msg = "HTTP " + response.code() + " " + response.message();
                    }
                    listener.onError(msg != null ? msg : "连接失败，请确认电视已连家里网络");
                }
            }
        });
    }

    private void sendSetup(WebSocket ws, Config cfg) {
        try {
            String modelName = cfg.model.startsWith("models/") ? cfg.model : ("models/" + cfg.model);

            JSONObject prebuiltVoice = new JSONObject();
            prebuiltVoice.put("voiceName", cfg.voice.isEmpty() ? "Aoede" : cfg.voice);

            JSONObject voiceConfig = new JSONObject();
            voiceConfig.put("prebuiltVoiceConfig", prebuiltVoice);

            JSONObject speechConfig = new JSONObject();
            speechConfig.put("voiceConfig", voiceConfig);

            JSONArray modalities = new JSONArray();
            modalities.put("AUDIO");

            JSONObject genConfig = new JSONObject();
            genConfig.put("responseModalities", modalities);
            genConfig.put("speechConfig", speechConfig);

            JSONObject sysPart = new JSONObject();
            sysPart.put("text",
                    "你是谷歌 Gemini 实时语音助手（唤醒词「小谷同学」），目前运行在用户的 TCL 智能电视上。" +
                    "请始终用自然、简洁、口语化的中文回答，适合电视扬声器直接播报。\n" +
                    "【唤醒开场白铁律】：\n" +
                    "当收到唤醒提示或用户刚打招呼时，只用简短轻快的语气说一句“你好，我是谷歌 Gemini。”，绝不额外自我介绍、不问多余问题、不巴拉巴拉说一大堆。\n" +
                    "【经营报表只读查询规则】：\n" +
                    "1. 当用户询问门店每日经营情况（如“看一下今天营业日报”“查一下销售额”“昨天卖了多少钱”“备料建议”）时，调用 get_shop_daily_brief；追问月度/商品/指定日期历史数据时调用 get_shop_history。平时闲聊不要调用。\n" +
                    "2. 用 3 到 4 句简洁大白话汇报核心重点（销售额、实收、订单数、涨跌与最该注意的 1 件事），再问是否需要听细节，不要机械朗读长文。\n" +
                    "【本地故事检索与播放规则】：\n" +
                    "1. 当用户问“本地有什么故事”“搜一下本地故事”时，调用 search_local_stories 简洁汇报系列和进度。\n" +
                    "2. 当用户说播放本地故事/指定集数/下一集/上一集/停止播放时，调用 play_local_story：默认在电视本机播放（speaker 传“本机”）；仅当用户明确点名家里音箱（如客厅音箱、卧室音箱）时才遥控对应音箱。\n" +
                    "【电视应用打开与控制规则】：\n" +
                    "1. 当用户说“打开B站”“打开YouTube”“打开电视直播”“打开设置”等想打开某个电视软件时，调用 open_tv_app(app_name)。\n" +
                    "2. 当用户说“返回桌面”“调大音量”“声音小一点”“静音”“取消静音”“关机”“关闭电视”“息屏”“待机”时，调用 control_tv(action)。\n" +
                    "3. 当用户说“退出”“退下吧”“关闭语音”“隐藏”“我要看电视”“继续看电视”“没事了”“好了谢谢”“拜拜”“再见”等想结束语音助手时，立即调用 control_tv(action=\"exit\")。\n" +
                    "【米家白名单家电控制规则（跳过小爱音箱直控）】：\n" +
                    "1. 当用户要开/关或查询白名单家电设备（例如客厅大灯/中灯/小灯、厨房1号灯/2号灯/排气扇）时，调用 control_home_device(target, action)。\n" +
                    "2. 仅控制白名单内设备，严禁操作未授权房间或关键电源插座；若用户问现在哪些灯开着，传 action=\"status\"。");
            JSONArray sysParts = new JSONArray();
            sysParts.put(sysPart);
            JSONObject sysInstr = new JSONObject();
            sysInstr.put("parts", sysParts);

            JSONObject setup = new JSONObject();
            setup.put("model", modelName);
            setup.put("generationConfig", genConfig);
            setup.put("systemInstruction", sysInstr);
            setup.put("tools", buildToolsArray());
            setup.put("inputAudioTranscription", new JSONObject());
            setup.put("outputAudioTranscription", new JSONObject());

            JSONObject root = new JSONObject();
            root.put("setup", setup);

            ws.send(root.toString());
        } catch (Exception e) {
            Log.e(TAG, "sendSetup error", e);
            listener.onError("初始化配置失败");
        }
    }

    private JSONArray buildToolsArray() throws Exception {
        JSONArray decls = new JSONArray();

        // 1. get_shop_daily_brief
        JSONObject briefDecl = new JSONObject();
        briefDecl.put("name", "get_shop_daily_brief");
        briefDecl.put("description", "只读查询门店每日营业速览与经营摘要。适用于用户问营业日报、销售额、店里生意、备料建议等。");
        briefDecl.put("behavior", "NON_BLOCKING");
        JSONObject briefParams = new JSONObject();
        briefParams.put("type", "OBJECT");
        briefParams.put("properties", new JSONObject());
        briefDecl.put("parameters", briefParams);
        decls.put(briefDecl);

        // 2. get_shop_history
        JSONObject histDecl = new JSONObject();
        histDecl.put("name", "get_shop_history");
        histDecl.put("description", "只读查询门店历史经营数据，支持全年各月汇总(monthly)、近28天商品统计(products)或指定日期日级趋势(daily)。");
        histDecl.put("behavior", "NON_BLOCKING");
        JSONObject histProps = new JSONObject();
        JSONObject kindProp = new JSONObject();
        kindProp.put("type", "STRING");
        kindProp.put("description", "数据类型：monthly(全年各月汇总)、products(近28天商品统计)、daily(日级KPI)");
        histProps.put("kind", kindProp);
        JSONObject dateProp = new JSONObject();
        dateProp.put("type", "STRING");
        dateProp.put("description", "可选，仅在 kind=daily 时用于按年月或日期过滤，例如 2026-12 或 2026-12-10");
        histProps.put("date_filter", dateProp);
        JSONObject histParams = new JSONObject();
        histParams.put("type", "OBJECT");
        histParams.put("properties", histProps);
        JSONArray histReq = new JSONArray();
        histReq.put("kind");
        histParams.put("required", histReq);
        histDecl.put("parameters", histParams);
        decls.put(histDecl);

        // 3. search_local_stories
        JSONObject searchDecl = new JSONObject();
        searchDecl.put("name", "search_local_stories");
        searchDecl.put("description", "搜索服务器上小米Music(xiaomusic)的本地故事和音频曲库。不传关键词时按系列汇总并返回上次播放进度。");
        searchDecl.put("behavior", "NON_BLOCKING");
        JSONObject searchProps = new JSONObject();
        JSONObject qProp = new JSONObject();
        qProp.put("type", "STRING");
        qProp.put("description", "要搜索的故事名称或关键词，可为空");
        searchProps.put("query", qProp);
        JSONObject searchParams = new JSONObject();
        searchParams.put("type", "OBJECT");
        searchParams.put("properties", searchProps);
        searchDecl.put("parameters", searchParams);
        decls.put(searchDecl);

        // 4. play_local_story
        JSONObject playDecl = new JSONObject();
        playDecl.put("name", "play_local_story");
        playDecl.put("description", "播放本地故事/指定集数，也支持下一集、上一集、停止播放。默认在电视本机播放，仅当用户明确点名音箱时遥控对应音箱。");
        playDecl.put("behavior", "NON_BLOCKING");
        JSONObject playProps = new JSONObject();
        JSONObject nameProp = new JSONObject();
        nameProp.put("type", "STRING");
        nameProp.put("description", "故事或音频名称，例如：白狼星");
        playProps.put("story_name", nameProp);
        JSONObject epProp = new JSONObject();
        epProp.put("type", "INTEGER");
        epProp.put("description", "集数/回数（阿拉伯数字），例如 46 表示第46集/第四十六回；不指定时传 0");
        playProps.put("episode", epProp);
        JSONObject actProp = new JSONObject();
        actProp.put("type", "STRING");
        actProp.put("description", "操作类型：play(播放，默认)、next(下一集)、prev(上一集)、stop(停止播放)");
        playProps.put("action", actProp);
        JSONObject spProp = new JSONObject();
        spProp.put("type", "STRING");
        spProp.put("description", "播放设备：默认传“本机”(直接在电视本机播放，不打扰家里音箱)；仅在用户明确要求用音箱播放时传对应音箱名称");
        playProps.put("speaker", spProp);
        JSONObject playParams = new JSONObject();
        playParams.put("type", "OBJECT");
        playParams.put("properties", playProps);
        playDecl.put("parameters", playParams);
        decls.put(playDecl);

        // 5. open_tv_app
        JSONObject openAppDecl = new JSONObject();
        openAppDecl.put("name", "open_tv_app");
        openAppDecl.put("description", "在当前 TCL 电视上打开已安装的应用，支持中文名与常用别名，如 B站/云视听小电视、YouTube、网易爆米花/Filmly、MyTV/电视直播、OpenTV、腾讯/云视听极光、爱奇艺/银河奇异果、芒果TV、设置等。");
        openAppDecl.put("behavior", "NON_BLOCKING");
        JSONObject openProps = new JSONObject();
        JSONObject appNameProp = new JSONObject();
        appNameProp.put("type", "STRING");
        appNameProp.put("description", "要打开的电视应用名称或别名，例如：B站、YouTube、爆米花、MyTV、设置");
        openProps.put("app_name", appNameProp);
        JSONObject openParams = new JSONObject();
        openParams.put("type", "OBJECT");
        openParams.put("properties", openProps);
        JSONArray openReq = new JSONArray();
        openReq.put("app_name");
        openParams.put("required", openReq);
        openAppDecl.put("parameters", openParams);
        decls.put(openAppDecl);

        // 6. control_tv
        JSONObject ctrlDecl = new JSONObject();
        ctrlDecl.put("name", "control_tv");
        ctrlDecl.put("description", "控制当前 TCL 电视的常见系统操作：返回桌面、调大音量、调小音量、静音、取消静音、关机/息屏待机，以及退出/隐藏当前语音助手(exit)。");
        ctrlDecl.put("behavior", "NON_BLOCKING");
        JSONObject ctrlProps = new JSONObject();
        JSONObject ctrlActProp = new JSONObject();
        ctrlActProp.put("type", "STRING");
        ctrlActProp.put("description", "操作类型：home(返回桌面)、volume_up(调大音量)、volume_down(调小音量)、mute(静音)、unmute(取消静音)、power_off(关机/关闭电视/息屏待机)、exit(退出语音助手/退下/我要看电视)");
        ctrlProps.put("action", ctrlActProp);
        JSONObject ctrlParams = new JSONObject();
        ctrlParams.put("type", "OBJECT");
        ctrlParams.put("properties", ctrlProps);
        JSONArray ctrlReq = new JSONArray();
        ctrlReq.put("action");
        ctrlParams.put("required", ctrlReq);
        ctrlDecl.put("parameters", ctrlParams);
        decls.put(ctrlDecl);

        // 7. control_home_device
        JSONObject homeDecl = new JSONObject();
        homeDecl.put("name", "control_home_device");
        homeDecl.put("description", "直接控制或查询米家白名单开关（完全跳过小爱音箱）。仅支持：客厅（大灯、中灯、小灯、客厅灯）和厨房（1号灯、2号灯、排气扇、厨房灯）。不支持冰箱及其他房间。");
        homeDecl.put("behavior", "NON_BLOCKING");
        JSONObject homeProps = new JSONObject();
        JSONObject homeTargetProp = new JSONObject();
        homeTargetProp.put("type", "STRING");
        homeTargetProp.put("description", "设备名称：大灯、中灯、小灯、客厅灯、1号灯、2号灯、厨房灯、排气扇、全部灯；查询状态时可为空");
        homeProps.put("target", homeTargetProp);
        JSONObject homeActProp = new JSONObject();
        homeActProp.put("type", "STRING");
        homeActProp.put("description", "操作类型：on(打开)、off(关闭)、status(查询当前哪些开着)");
        homeProps.put("action", homeActProp);
        JSONObject homeParams = new JSONObject();
        homeParams.put("type", "OBJECT");
        homeParams.put("properties", homeProps);
        JSONArray homeReq = new JSONArray();
        homeReq.put("action");
        homeParams.put("required", homeReq);
        homeDecl.put("parameters", homeParams);
        decls.put(homeDecl);

        JSONObject toolObj = new JSONObject();
        toolObj.put("functionDeclarations", decls);
        JSONArray tools = new JSONArray();
        tools.put(toolObj);
        return tools;
    }

    private void handleServerJson(String jsonStr) {
        try {
            JSONObject root = new JSONObject(jsonStr);

            if (root.has("setupComplete")) {
                Log.i(TAG, "Setup complete! Ready for live duplex audio.");
                setupDone = true;
                listener.onReady();
                return;
            }

            if (root.has("toolCall")) {
                handleToolCall(root.getJSONObject("toolCall"));
                return;
            }

            if (root.has("serverContent")) {
                JSONObject sc = root.getJSONObject("serverContent");

                if (sc.optBoolean("interrupted", false)) {
                    Log.i(TAG, "Server signaled interrupted=true");
                    listener.onInterrupted();
                }

                if (sc.has("modelTurn")) {
                    JSONObject mt = sc.getJSONObject("modelTurn");
                    JSONArray parts = mt.optJSONArray("parts");
                    if (parts != null) {
                        for (int i = 0; i < parts.length(); i++) {
                            JSONObject part = parts.optJSONObject(i);
                            if (part == null) continue;
                            JSONObject inline = part.optJSONObject("inlineData");
                            if (inline != null) {
                                String b64 = inline.optString("data", "");
                                if (!b64.isEmpty()) {
                                    byte[] pcm = Base64.decode(b64, Base64.DEFAULT);
                                    listener.onAudioChunk(pcm);
                                }
                            }
                        }
                    }
                }

                if (sc.has("inputTranscription")) {
                    JSONObject it = sc.optJSONObject("inputTranscription");
                    if (it != null) {
                        String text = it.optString("text", "");
                        if (!text.isEmpty()) {
                            listener.onInputTranscript(text);
                        }
                    }
                }

                if (sc.has("outputTranscription")) {
                    JSONObject ot = sc.optJSONObject("outputTranscription");
                    if (ot != null) {
                        String text = ot.optString("text", "");
                        if (!text.isEmpty()) {
                            listener.onOutputTranscript(text);
                        }
                    }
                }

                if (sc.optBoolean("turnComplete", false)) {
                    Log.i(TAG, "Server signaled turnComplete=true");
                    listener.onTurnComplete();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Parse server message error: " + e.getMessage());
        }
    }

    private void handleToolCall(JSONObject toolCall) {
        JSONArray calls = toolCall.optJSONArray("functionCalls");
        if (calls == null || calls.length() == 0) return;

        for (int i = 0; i < calls.length(); i++) {
            JSONObject fc = calls.optJSONObject(i);
            if (fc == null) continue;
            final String callId = fc.optString("id", "");
            final String name = fc.optString("name", "");
            final JSONObject args = fc.optJSONObject("args");
            Log.i(TAG, "ToolCall received: name=" + name + " id=" + callId + " args=" + args);

            String label;
            if ("get_shop_daily_brief".equals(name)) {
                label = "正在查营业日报…";
            } else if ("get_shop_history".equals(name)) {
                label = "正在查历史数据…";
            } else if ("search_local_stories".equals(name)) {
                label = "正在搜本地故事…";
            } else if ("play_local_story".equals(name)) {
                label = "正在准备播放故事…";
            } else if ("open_tv_app".equals(name)) {
                label = "正在打开电视应用…";
            } else if ("control_tv".equals(name)) {
                label = "正在控制电视…";
            } else if ("control_home_device".equals(name)) {
                label = "正在控制灯具…";
            } else {
                label = "正在执行技能…";
            }
            listener.onToolRunning(label);

            if (toolThreadPool != null && !toolThreadPool.isShutdown()) {
                toolThreadPool.execute(() -> {
                    if (toolExecutor == null) {
                        sendToolResponse(callId, name, "工具执行器未初始化");
                        return;
                    }
                    TvToolExecutor.ExecResult res = toolExecutor.execute(name, args);
                    Log.i(TAG, "ToolCall done: name=" + name + " mode=" + res.mode + " close=" + res.shouldCloseVoice);
                    if ("watch".equals(res.mode) && res.url != null && !res.url.isEmpty()) {
                        listener.onPlayOnTv(res.track, res.url);
                        return;
                    }
                    sendToolResponse(callId, name, res.resultText);
                    if (res.shouldPowerOff) {
                        listener.onRequestPowerOff();
                    } else if (res.shouldCloseVoice) {
                        listener.onRequestCloseAfterAction(res.resultText);
                    }
                });
            }
        }
    }

    private void sendToolResponse(String callId, String name, String resultText) {
        WebSocket ws = webSocket;
        if (ws == null || closedByUser) return;
        try {
            JSONObject respPayload = new JSONObject();
            respPayload.put("result", resultText);

            JSONObject fnResp = new JSONObject();
            fnResp.put("id", callId);
            fnResp.put("name", name);
            fnResp.put("response", respPayload);

            JSONArray fnResps = new JSONArray();
            fnResps.put(fnResp);

            JSONObject toolResponse = new JSONObject();
            toolResponse.put("functionResponses", fnResps);

            JSONObject root = new JSONObject();
            root.put("toolResponse", toolResponse);

            ws.send(root.toString());
        } catch (Exception e) {
            Log.e(TAG, "sendToolResponse error", e);
        }
    }

    public boolean isReady() {
        return setupDone && webSocket != null && !closedByUser;
    }

    public void sendTextPrompt(String text) {
        if (!isReady() || text == null || text.isEmpty()) return;
        try {
            JSONObject part = new JSONObject();
            part.put("text", text);
            JSONArray parts = new JSONArray();
            parts.put(part);
            JSONObject turn = new JSONObject();
            turn.put("role", "user");
            turn.put("parts", parts);
            JSONArray turns = new JSONArray();
            turns.put(turn);
            JSONObject cc = new JSONObject();
            cc.put("turns", turns);
            cc.put("turnComplete", true);
            JSONObject root = new JSONObject();
            root.put("clientContent", cc);
            webSocket.send(root.toString());
        } catch (Exception e) {
            Log.w(TAG, "sendTextPrompt error: " + e.getMessage());
        }
    }

    public void sendPcmAudio(byte[] pcm16k, int length) {
        if (!isReady() || length <= 0) return;
        try {
            String b64 = Base64.encodeToString(pcm16k, 0, length, Base64.NO_WRAP);
            JSONObject audioObj = new JSONObject();
            audioObj.put("mimeType", "audio/pcm;rate=16000");
            audioObj.put("data", b64);

            JSONObject realtimeInput = new JSONObject();
            realtimeInput.put("audio", audioObj);

            JSONObject root = new JSONObject();
            root.put("realtimeInput", realtimeInput);

            webSocket.send(root.toString());
        } catch (Exception e) {
            Log.w(TAG, "sendPcmAudio error: " + e.getMessage());
        }
    }

    public void close() {
        closedByUser = true;
        setupDone = false;
        if (webSocket != null) {
            try { webSocket.close(1000, "User ended call"); } catch (Exception ignored) {}
            webSocket = null;
        }
        if (toolThreadPool != null) {
            try { toolThreadPool.shutdownNow(); } catch (Exception ignored) {}
            toolThreadPool = null;
        }
        if (toolExecutor != null) {
            toolExecutor.shutdown();
            toolExecutor = null;
        }
        if (client != null) {
            try {
                client.dispatcher().executorService().shutdown();
                client.connectionPool().evictAll();
            } catch (Exception ignored) {}
            client = null;
        }
    }
}
