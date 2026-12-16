# TCL TV Gemini 4 Live 实时大模型语音助手

专为 **TCL 智能电视（Android TV / 雷鸟系统，免 Root）** 打造的独立大模型实时语音助手 App。基于 **Google Gemini 4 Live (`v1beta`)** 原生双工 WebSocket 音频链路与 **sherpa-onnx 离线中文唤醒词引擎**，零改动电视系统网络设置，断电重启自动持久化生效。

![底部无框玄幻极光条效果图](docs/bottom_aurora_preview.jpg)

---

## 核心能力一览

- **大模型实时语音对话**：原生 OkHttp WebSocket 直连 `gemini-4-live`（16kHz 采音 / 24kHz 播音），内置硬件 AEC/NS + 播报期及尾音 `450ms` 静音门控，彻底解决电视大音量扬声器回声自打断问题。
- **底部无框玄幻极光条 UI**：透明浮层仅占屏幕最底部约 `88dp`，完全不遮挡正在观看的电影/YouTube/B站画面；中间深邃多色极光波浪随说话音量实时律动，向两侧与顶部羽化渐隐，右侧保留超迷你遥控器胶囊按键。
- **离线远场唤醒 + 屏保直接唤醒**：内置 `sherpa-onnx` 轻量中文 KWS 模型，支持自定义唤醒词（默认「小谷同学」）与远场动态软 AGC（兼顾客厅远距离唤醒与防杂音误报）；进入 Aerial 4K 屏保后也能直接喊醒退出屏保。
- **控制米家智能家电（跳过小爱音箱）**：通过局域网白名单桥接直接调用 MIoT 设备通道，精确控制指定房间灯具/排气扇（支持单控、全开/全关及状态查询），物理级隔离其他房间与关键电源插座。
- **语音读取经营报表（只读）**：通过 `NON_BLOCKING` Function Calling 按需对接局域网只读报表接口，口语化 3~4 句播报核心营业数据与历史趋势，平时闲聊零 Token 浪费。
- **本地故事检索与播放**：检索局域网/NAS 故事曲库，默认直接在电视本机 `MediaPlayer` 高音质播放并支持上/下集自动连播，也可按需点名家里小爱音箱播放。
- **语音打开电视软件**：通过 `PackageManager` 动态扫描电视已装应用并支持常见中文别名模糊匹配（B站/云视听小电视、YouTube、网易爆米花、MyTV、腾讯/爱奇艺/芒果TV、系统设置等），一句话秒拉起。
- **语音开关机与系统控制**：
  - 支持语音 **关机 / 息屏待机**（免 Root，基于标准无障碍 `GLOBAL_ACTION_LOCK_SCREEN`，零按键拦截不影响音量键）；
  - 息屏瞬间自动释放麦克风交还给电视底层低功耗 DSP，**完整保留待机状态下的原厂远场语音开机**；亮屏开机 2 秒后自动恢复「小谷同学」监听；
  - 支持语音调音量、静音、返回桌面，以及「退下吧 / 我要看电视 / 好了谢谢 / 拜拜」自然口语退出。

---

## 工程结构

```text
├── app/src/main/java/local/tcl/geminilive/
│   ├── MainActivity.java                 # 底部无框极光浮层 + 遥控器交互 + 本机故事播放器
│   ├── BottomAuroraWaveView.java         # 自定义 Canvas 玄幻多色极光动态波浪视图
│   ├── GeminiLiveClient.java             # Gemini 4 Live WebSocket 协议 + NON_BLOCKING 工具声明
│   ├── AudioDuplexManager.java           # 16kHz/24kHz 双工音频 + 硬件 AEC/NS + 450ms 防回声门控
│   ├── WakeWordService.java              # 离线 sherpa-onnx 唤醒服务 + 远场软 AGC + 息屏/亮屏联动
│   ├── TvToolExecutor.java               # 电视应用拉起 / 系统控制 / 局域网直连桥接执行器
│   ├── TvPowerAccessibilityService.java  # 极简无障碍息屏关机服务（零按键过滤）
│   └── BootReceiver.java                 # 开机自启监听
├── app/src/main/assets/kws/
│   └── keywords.txt                      # 自定义中文唤醒词音素配置（默认：小谷同学）
├── config/
│   └── gemini_config.properties.example  # 电视私有配置文件模板（零硬编码密钥）
└── server/
    └── mijia_whitelist_bridge.py.example # 局域网米家白名单开关桥接示例（跳过小爱音箱）
```

---

## 快速构建与部署（TCL Android TV 实测流程）

### 1. 准备依赖（因体积原因未提交二进制模型与 AAR）
1. 下载 [`sherpa-onnx` Android AAR](https://github.com/k2-fsa/sherpa-onnx/releases) 放入 `app/libs/sherpa-onnx.aar`。
2. 下载轻量中文唤醒模型 `sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01`，将其中的 `encoder-*.int8.onnx`、`decoder-*.onnx`、`joiner-*.int8.onnx`、`tokens.txt` 放入 `app/src/main/assets/kws/`。
3. 使用 JDK 17 + Android SDK 34 + Gradle 8.7 执行编译：
   ```bash
   ./gradlew assembleDebug
   ```

### 2. 安装到 TCL 电视
TCL 雷鸟 Android 14 系统默认拦截静默 `adb install`，推送 APK 到下载目录并通过系统安装器确认安装即可：
```bash
adb connect <TV_IP>:5555
adb push app/build/outputs/apk/debug/app-debug.apk /sdcard/Download/TclGeminiLive.apk
```
在电视屏幕弹出的系统安装界面用遥控器点击 **「安装」**。

### 3. 写入私有配置文件（零硬编码密钥）
参考 [`config/gemini_config.properties.example`](config/gemini_config.properties.example) 填好你的 Gemini API Key（以及可选的 App 内部代理与局域网桥接地址），推送至 App 私有目录：
```bash
adb push gemini_config.properties /data/local/tmp/cfg.properties
adb shell "run-as local.tcl.geminilive sh -c 'mkdir -p files && cat /data/local/tmp/cfg.properties > files/gemini_config.properties && chmod 600 files/gemini_config.properties'"
adb shell "rm -f /data/local/tmp/cfg.properties"
```

### 4. 一次性持久化权限与防烧屏优化（重启永久保留）
```bash
# 授予录音、悬浮窗、省电白名单
adb shell pm grant local.tcl.geminilive android.permission.RECORD_AUDIO
adb shell appops set local.tcl.geminilive SYSTEM_ALERT_WINDOW allow
adb shell dumpsys deviceidle whitelist +local.tcl.geminilive

# 启用语音关机无障碍服务（请保留电视原有的无障碍服务，用冒号追加）
adb shell appops set local.tcl.geminilive ACCESS_RESTRICTED_SETTINGS allow

# （可选）关闭 Android 14 右上角绿色麦克风隐私指示点，防止电视长期常亮烧屏残影
adb shell cmd device_config put privacy camera_mic_icons_enabled false default
adb shell cmd device_config put privacy mic_indicators_enabled false default
adb shell cmd device_config set_sync_disabled_for_tests persistent

# （可选）仅静默原厂小T的“麦克风被占用”Toast 提示（不卸载小T，保留待机语音开机）
adb shell appops set com.tcl.walleve TOAST_WINDOW ignore
```

---

## 安全与隐私说明
- 所有 API Key、代理凭据、内网地址与米家设备 ID 均通过运行时配置文件或服务端环境变量注入，**仓库内不包含任何真实密钥或个人隐私信息**。
- App 内部代理仅作用于本 App 的 OkHttp WebSocket 连接，**绝不修改电视系统 Wi-Fi 或全局代理**；局域网报表/故事/家电接口均强制使用 `Proxy.NO_PROXY` 直连。

## License
[MIT License](LICENSE)
