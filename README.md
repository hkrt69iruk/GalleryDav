# ColorOS相册云同步

LSPosed 模块：把 WebDAV/云盘 相册同步注入 ColorOS / OPPO 相册设置页，照片和视频自动备份到自己的 WebDAV/云盘 服务器，无需第三方 App，不申请任何权限。

## 功能特性

- **零权限、零组件**：模块本身没有 Activity / Service，不申请任何权限；同步代码运行在相册进程内，沿用相册的存储与网络权限。
- **原生设置页集成**：在相册「设置」中插入「云同步」分组，样式跟随相册（COUI Preference）；「云提供商」一行右侧显示当前提供商，点右侧切换、点行内其它位置进入全屏二级页，WebDAV 的服务器地址、账号、密码、远端根目录在二级页的配置对话框中填写。
- **增量同步**：扫描 MediaStore 并与本地账本比对（大小 / 修改时间 / 远端路径），只上传新增或变更的媒体，失败条目退避重试。
- **目录组织**：按「相册名 / 年 / 月」在远端自动分目录存放。
- **多种触发**：相册媒体变更后 5 秒防抖同步、每小时兜底对账、手动「立即同步」；网络未就绪时挂起等恢复，不误报失败。
- **条件控制**：仅 Wi-Fi、仅充电时后台同步（条件不满足时挂起，恢复后自动补跑）；可选是否包含视频、是否自动同步。
- **状态可见**：内置连接测试，设置页展示上次同步结果与实时进度（每秒刷新）。

## 工作原理

1. 模块通过 libxposed API 102 注入相册进程（`com.coloros.gallery3d`）。
2. Hook 设置页 `onCreatePreferences`，向相册设置列表插入「云同步」分组；「云提供商」行点开后是自绘的全屏二级页，WebDAV 配置在二级页的对话框中维护。
3. 同步守护线程运行在相册进程内：监听 MediaStore 变化触发增量同步，并定期全量对账。
4. 上传使用 WebDAV 协议（MKCOL 建目录、PUT 上传），配置保存在相册私有 SharedPreferences 中。

## 环境要求

- Android 10+（minSdk 29）
- 已安装 LSPosed ，支持 libxposed API 102
- 目标应用：ColorOS / OPPO 相册（`com.coloros.gallery3d`）
- 模块包名：`io.github.muort521.gallerydav`（上架 Xposed-Modules-Repo 需要可自证的包名）。早期自用版是 `com.muort.gallerydav`，两者互相独立——从旧包切过来先卸载旧的，否则两个模块会同时挂钩相册

## 使用方法

1. 安装模块 APK。
2. 在 LSPosed 中启用模块，作用域勾选「相册」。
3. 打开相册 → 设置 → 云同步 → 云提供商 → WebDAV，填写服务器地址、账号、密码，按需修改远端根目录（默认 `/GalleryDav`）并保存。
4. 返回设置页点「测试连接」确认可用，然后打开「自动同步」或点「立即同步」。

## 构建

需要 JDK 21 与 Android SDK 37（build-tools 37.0.0）。release 构建从 `E:\AI\keystore.properties` 读取签名配置，可按需修改 [app/build.gradle.kts](app/build.gradle.kts)。

```powershell
.\gradlew assembleRelease
```

抓现场用的测试包（带日志，签名不变，可直接覆盖安装）：

```powershell
.\gradlew assembleRelease -PverboseLogs=true
```

## 技术栈

Java 21 · Gradle Kotlin DSL · libxposed API 102 · AndroidX Preference · WebDAV（HTTP PUT / MKCOL / PROPFIND）
