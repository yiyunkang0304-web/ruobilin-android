# 若比邻·远程控制 · 安卓版（WebView 套壳）

把电脑端「若比邻」网页控制台（`hipc/`，端口 8000）装进一个原生安卓 App，免去每次开浏览器输地址。

- 包名：`com.ruobilin.remote`，显示名：**若比邻**
- Kotlin + Gradle（AGP 8.5.2 / Gradle 8.7 / JDK 17 / compileSdk 34 / minSdk 26）
- 单个 `MainActivity`：全屏 WebView（无地址栏），状态栏 `#f2f2f7` 浅色沉浸
- 启动自动探测：已保存地址 → `http://192.168.1.3:8000`（局域网，约 1.5s 超时）→ `http://100.106.93.122:8000`（Tailscale）→ 全失败显示原生错误页，可手填地址保存
- Cookie 持久化（登录一次记住，按地址分别记忆），返回键：能后退则后退，否则退出
- `usesCleartextTraffic=true`（内网是 http）；申请 `INTERNET` 权限（Android 9 及以下另带 `WRITE_EXTERNAL_STORAGE(maxSdk=28)` 用于保存截图）
- v1.1：下拉刷新（SwipeRefreshLayout）；长按桌面图标快捷方式「截屏 / 睡眠」（`res/xml/shortcuts.xml`，经 `shortcut_action` extra 传给页面 `#act=` 或 `window.__rbAct`）；JS 桥 `AndroidBridge.saveImage` 把截图保存到相册（Android 10+ 走 MediaStore `Pictures/若比邻`）

## 目录

```
.github/workflows/build.yml   云端编译：assembleDebug → artifact + Release
design/icon-v6-512.png(.b64)  图标原图（b64 文本便于推送，CI 解码）
tools/gen_icons.py            Pillow 生成 mipmap 各密度 ic_launcher / ic_launcher_foreground
app/src/main/...              源码与资源
```

## 出包

推到 `main` 分支即自动触发 GitHub Actions，产物：
- Actions Artifact：`ruobilin-debug-apk`
- Release `v1.1`：`ruobilin-v1.1.apk`（可直接下载安装）

本地构建（需 JDK 17 + Android SDK，且先生成图标）：

```
pip install pillow
base64 -d design/icon-v6-512.png.b64 > design/icon-v6-512.png   # Git Bash
python tools/gen_icons.py
gradle assembleDebug
```
