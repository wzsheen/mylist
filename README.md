# 一笔勾消 · MyList

一个**纯本地**的待办 App：数据只存在手机里，不登录、不联网、不上传。

网页做界面、Capacitor 做壳、原生 Java 补网页做不到的事（桌面小组件、系统通知、语音、应用内更新）。

![platform](https://img.shields.io/badge/platform-Android-3DDC84)
![minSdk](https://img.shields.io/badge/minSdk-24-blue)
![license](https://img.shields.io/badge/license-MIT-green)

## 功能

- **待办管理**：新增、编辑、完成、删除、撤销，四象限优先度，分类标签，图片附件
- **截止时间**：越接近越红（24 小时内渐变），剩 1 小时开始呼吸动画，逾期变黄
- **截止提醒**：到期前 2 小时 / 1 小时 / 逾期 3 小时各提醒一次；同一分钟一条走单条通知、多条自动合并成收件箱
- **桌面小组件**：4×2，可直接在桌面勾选、就地输入、按住说话
- **语音记录**：可用系统识别、离线中文模型（约 65 MB），或腾讯云 / 讯飞 / Whisper 的云端识别
- **应用内更新**：设置页底部「检查更新」，下载后交给系统安装器，覆盖安装不丢数据
- **备份**：导出 / 导入 JSON
- **主题**：浅色 / 深色 / 跟随系统

## 技术栈

| 层 | 用什么 |
|---|---|
| 前端 | 单文件 `index.html`，原生 JavaScript，**无框架、无打包、无构建步骤** |
| 存储 | IndexedDB（待办）+ localStorage（设置） |
| 壳 | Capacitor 8（`webDir` = `app/www`） |
| 原生 | Java，手写 `addJavascriptInterface` 桥（没用 Capacitor 插件机制） |

## 目录

```
index.html                  前端全部代码：样式、逻辑、视图都在这一个文件里
启动.bat / 启动-手机.bat     本地起静态服务预览
app/
  www/                      Capacitor 的 webDir（发布前把 index.html 复制进来）
  android/                  Android 工程
    app/src/main/java/com/sheenlee/todolist/
      MainActivity.java     桥注册、安全区、返回键
      ReminderScheduler.java / ReminderReceiver.java / ReminderBootReceiver.java  截止提醒
      Updater.java          应用内更新（拉清单、下载、调安装器）
      QuickWidget.java / WidgetStore.java / WidgetGlow.java / WidgetTick.java     桌面小组件
      SpeechBridge.java / OfflineSpeech.java / AsrClient.java                    语音
    app/src/main/res/       布局、图标、字符串
发布/update.json            应用内更新的版本清单模板
```

## 自己构建

需要：JDK 17+、Android SDK（compileSdk 36）、Node 18+。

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

`发布/update.json` 是一个静态 JSON，放到任意可 https 访问的地方：

```json
{
  "versionCode": 76,
  "versionName": "1.5",
  "url": "https://example.com/yibigouxiao-v1.5.apk",
  "size": 16751446,
  "notes": "这一版改了什么"
}
```

然后把地址填进 `index.html` 里的 `UPDATE_FEED` 常量。App 只比对 `versionCode`，下载后校验文件大小和 APK 文件头，再交给系统安装器。

## 已知限制（都是真事，不是免责声明）

- **只在 Android 上验证过**，主要在小米 / 红米上跑；WebView 各版本差异没做全量兼容。
- **提醒不是保证送达**：国产 ROM 还有两道闸——自启动、省电策略，任一道没放开，闹钟都可能被系统掐掉。App 里能做的只有提示和引导，做不到强制。
- **精确闹钟**在 Android 12+ 默认不给，没授权时提醒可能晚几分钟；深度 Doze 下再晚一些。
- **语音云识别**要自己填服务商密钥（腾讯云 / 讯飞 / OpenAI），密钥只存在本机。
- `index.html` 是一个 5000 行左右的单文件，改起来直接、但没有类型检查和模块隔离。

## 许可

MIT，见 [LICENSE](LICENSE)。
