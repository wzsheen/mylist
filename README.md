# 一笔勾消 · MyList

一个**本地优先**的待办 + 便签 App：数据默认只存在本机，不登录、不上传、不用注册；可选开启局域网同步，在同一 Wi-Fi 下让手机和电脑互相发现并自动同步。

网页做界面，Android 用 Capacitor 做壳 + 原生 Java 补网页做不到的事（桌面小组件、系统通知、语音、应用内更新），Windows 桌面版用 Electron 打包。

![platform](https://img.shields.io/badge/platform-Android-3DDC84)
![platform](https://img.shields.io/badge/platform-Windows-0078D4)
![minSdk](https://img.shields.io/badge/minSdk-24-blue)
![license](https://img.shields.io/badge/license-MIT-green)

## 下载安装

从 [Releases](https://github.com/wzsheen/mylist/releases) 下载最新版本：

- **Android**：`mylist-vX.Y-Android.apk`，直接装。只发 arm64 包，Android 7.0 及以上。
- **Windows**：`mylist-vX.Y-Windows.exe`，安装包，支持托盘、开机自启、全局快捷键，并可和手机局域网同步。

手机装之前要知道两件事：

- 首次打开要在设置里放开**通知权限**和**精确提醒**（系统默认是关的），否则截止提醒可能晚到或被压住。
- 小米 / 红米还要在系统里打开**自启动**、把**省电策略**设为「无限制」，否则后台闹钟可能被清掉。这两项 App 自己改不了。

## 功能

- **待办管理**：新增、编辑、完成、删除、撤销，四象限优先度，分类标签，图片附件
- **便签**：卡片式便签墙 + 独立编辑页，支持分类、置顶、搜索、图片、语音转文字、Markdown 快捷输入，可一键转为待办
- **截止时间**：越接近越红（24 小时内渐变），剩 1 小时开始呼吸动画，逾期变黄
- **截止提醒**：到期前 2 小时 / 1 小时 / 逾期 3 小时各提醒一次；同一分钟一条走单条通知、多条自动合并成收件箱
- **分类排序**：分类列表可长按拖拽调整排序，首页分类与设置内列表同步；新建任务的默认分类跟随排序后的第一位
- **已完成清理**：已完成待办可设定时间自动清理
- **桌面小组件**（Android）：4×2，可直接在桌面勾选、就地输入、按住说话
- **语音记录**：可用系统识别、离线中文模型（约 65 MB），或腾讯云 / 讯飞 / Whisper 的云端识别
- **局域网同步**：同一 Wi-Fi 下手机和电脑打开即互相发现，配对后自动同步（图片不同步）
- **应用内更新**：启动时自动检查更新，有新版本从底部弹出提示；也可在设置页底部手动「检查更新」，下载后交给系统安装器，覆盖安装不丢数据
- **备份**：导出 / 导入 JSON
- **主题**：浅色 / 深色 / 跟随系统

## 技术栈

| 层 | 用什么 |
|---|---|
| 前端 | 单文件 `index.html`，原生 JavaScript，**无框架、无打包、无构建步骤** |
| 存储 | IndexedDB（待办 / 便签）+ localStorage（设置） |
| Android 壳 | Capacitor 8（`webDir` = `app/www`） |
| Android 原生 | Java，手写 `addJavascriptInterface` 桥（没用 Capacitor 插件机制） |
| Windows 桌面 | Electron 45 + electron-builder（NSIS 安装包） |

## 目录

```
index.html                  前端全部代码：样式、逻辑、视图都在这一个文件里
app/
  www/                      Capacitor 的 webDir（发布前把 index.html 复制进来）
  android/                  Android 工程
    app/src/main/java/com/sheenlee/todolist/
      MainActivity.java     桥注册、安全区、返回键
      ReminderScheduler.java / ReminderReceiver.java / ReminderBootReceiver.java  截止提醒
      Updater.java          应用内更新（拉清单、下载、调安装器）
      QuickWidget.java / WidgetStore.java / WidgetGlow.java / WidgetTick.java     桌面小组件
      SpeechBridge.java / OfflineSpeech.java / AsrClient.java                    语音
      SyncBridge.java       局域网同步的 Android 侧桥接
    app/src/main/res/       布局、图标、字符串
desktop/                    Windows 桌面版（Electron）
  main.js                   主进程：窗口、托盘、开机自启、全局快捷键、更新检查、局域网同步
  preload.js                预加载脚本，向页面暴露桌面桥
  lan.js                    局域网发现（UDP 公告）与同步服务（51888 端口 HTTP）
release/update.json         应用内更新的版本清单模板（含 Android 顶层字段与 windows 段）
```

## 只想看界面，不装 APK

`index.html` 是自包含的单文件，起个静态服务就能直接用：

```bash
python3 -m http.server 8765        # Windows 用 py -m http.server 8765
```

然后打开 `http://localhost:8765/index.html`。

**不要直接双击 `index.html`**：`file://` 打开时浏览器会把它当不安全来源，麦克风权限被禁，语音输入用不了；走 `http://localhost` 才行。原生那部分（小组件、系统通知、应用内更新）在浏览器里本来就不存在，会静默跳过。

## 自己构建

### Android

需要：JDK 17+、Android SDK（compileSdk 36）、Node 18+。

```bash
git clone git@github.com:wzsheen/mylist.git
cd mylist
```

```bash
cd app
npm install
npx cap copy android          # 把 www/ 同步进 android/app/src/main/assets/public/
cd android
./gradlew assembleDebug       # 模拟器可装（含 x86_64）
./gradlew assembleRelease     # 真机交付（只打 arm64-v8a）
```

产物在 `app/android/app/build/outputs/apk/`。

> 改了 `index.html` 之后记得同步到 `app/www/index.html` 和 `app/android/app/src/main/assets/public/index.html`，否则进 APK 的还是旧页面。仓库里 `assets/public/` 被 gitignore（Capacitor 生成物），clone 后跑一次 `npx cap copy` 就行。

### Windows 桌面版

需要：Node 18+，在 Windows 上构建。

```bash
cd desktop
npm install
npm start                     # 本地开发运行
npm run dist                  # 打 NSIS 安装包到 desktop/dist/
```

桌面版页面直接取 `desktop/../app/www`（electron-builder 的 `extraResources`），所以改完 `index.html` 也要同步到 `app/www/index.html`。安装包命名规则是 `${productName}-Windows-v${version}.${ext}`，即 `一笔勾消-Windows-vX.Y.Z.exe`。

## 签名

正式签名要两个本地文件，**都不进仓库**：

- `app/android/keystore/todo.jks`
- `app/android/keystore.properties`（内容见下）

```properties
storeFile=../keystore/todo.jks
storePassword=你的口令
keyAlias=todo
keyPassword=你的口令
```

两者缺任一个，构建会自动退回 debug 签名——能编译、能装，但装不上已经用正式签名发布过的版本（Android 不允许签名变更覆盖安装）。

## 应用内更新怎么配

`release/update.json` 是一个静态 JSON，放到任意可 https 访问的地方：

```json
{
  "versionCode": 82,
  "versionName": "1.4",
  "url": "https://github.com/wzsheen/mylist/releases/download/v1.4/mylist-v1.4-Android.apk",
  "size": 44283657,
  "notes": "- 新增局域网同步：同一 Wi-Fi 下手机和电脑打开即互相发现，配对后自动同步（图片不同步）\n- 新增自动更新：启动时自动检查更新，有新版本从底部弹出提示",
  "windows": {
    "versionCode": 82,
    "versionName": "1.4",
    "url": "https://github.com/wzsheen/mylist/releases/download/v1.4/mylist-v1.4-Windows.exe",
    "size": 123939404,
    "notes": "- 新增局域网同步：同一 Wi-Fi 下手机和电脑打开即互相发现，配对后自动同步（图片不同步）\n- 新增自动更新：启动时自动检查更新，有新版本从底部弹出提示"
  }
}
```

- Android 读顶层字段；Windows 桌面版读 `windows` 段。
- 两边都只比对 `versionCode`，`notes` 每行一条，弹窗按行渲染。
- Android 下载后校验文件大小和 APK 文件头（`PK`），再交给系统安装器；装之前会自动申请「安装未知应用」权限。
- Windows 下载 `.exe` 安装包后校验大小并拉起安装程序。

地址有两种填法，`UPDATE_FEED` 常量优先，为空时回落到 localStorage：

```js
// index.html 中 UPDATE_FEED 常量
var UPDATE_FEED = 'https://raw.githubusercontent.com/wzsheen/mylist/main/release/update.json';
```

```js
// 或者运行时临时指定，改完刷新即生效，不用重新打包
localStorage.setItem('todo_update_feed', 'https://example.com/update.json');
```

> 国内直连 `github.com` 的下载链接不一定稳，`raw.githubusercontent.com` 也可能被墙。真要长期用，把 `update.json` 和安装包放对象存储（COS / OSS）更靠谱，代码不用改，只换这一个地址。

## 已知限制（都是真事，不是免责声明）

- Android 主要在小米 / 红米上验证，WebView 各版本差异没做全量兼容；Windows 桌面版在 Windows 10/11 x64 上验证。
- **提醒不是保证送达**：国产 ROM 还有两道闸——自启动、省电策略，任一道没放开，闹钟都可能被系统掐掉。App 里能做的只有提示和引导，做不到强制。
- **精确闹钟**在 Android 12+ 默认不给，没授权时提醒可能晚几分钟；深度 Doze 下再晚一些。
- **语音云识别**要自己填服务商密钥（腾讯云 / 讯飞 / OpenAI），密钥只存在本机。
- **局域网同步**要求手机和电脑在同一个 Wi-Fi，且需要配对，图片不参与同步；部分路由器的 AP 隔离会挡住设备互相发现。
- `index.html` 是一个单文件，改起来直接、但没有类型检查和模块隔离。

## 许可

MIT，见 [LICENSE](LICENSE)。
