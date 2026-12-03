# LSPosed 模块仓库提交清单

## 1. 提交入口

在 https://github.com/Xposed-Modules-Repo/submission 新建 Issue，标题固定格式：

```
[submission] io.github.muort521.gallerydav
```

正文（可直接粘贴）：

```markdown
### 模块信息

- 包名：`io.github.muort521.gallerydav`
- 名称：ColorOS相册云同步
- 源码仓库：https://github.com/muort521/GalleryDav
- 支持 / 反馈：https://github.com/muort521/GalleryDav/issues
- 作用域：`com.coloros.gallery3d`（ColorOS 相册）
- 最低系统：Android 10 (API 29)
- 框架：LSPosed / Vector，libxposed API 102

### 功能简介

把 ColorOS 相册接上用户自建的 WebDAV/云盘：拍照后自动增量上传，云端新增可反向拉回本地相册；配置项注入相册「设置 → 云同步」，与原生设置项同款样式；模块自身无 Activity / Service / 权限声明，同步逻辑运行在相册进程内。

### 其它

- 模块无任何联网上报，只与用户配置的 WebDAV 服务器通信。
- release 附带签名 APK，标签遵循 `[versionCode]-[versionName]`。
```

## 2. 提交前的准备（必须全部满足）

| 项 | 要求 | 当前状态 |
| --- | --- | --- |
| 包名归属 | `com.*` 需自证域名所有权（根域名 TXT：`lsposed-modules-repo-verification=<github 用户名>`）；无域名则须用 `io.github.muort521.*` | 已改为 `io.github.muort521.gallerydav` |
| APK 元数据 | `META-INF/xposed/module.prop`（minApiVersion/targetApiVersion）、`scope.list`、`java_init.list` | 已具备 |
| 版本号 | 每次发版 versionCode 递增 | 已有规则 |
| Release 标签 | `[versionCode]-[versionName]`，例如 `170-1.7.0` | 发版工作流已改为自动生成 |
| Release 标题 | versionName，例如 `1.7.0` | 同上 |
| Release 内容 | 变更日志（release notes） | 用 `RELEASE_NOTES_v<版本>.md` |
| Release 附件 | 签名 APK | 工作流产物 |
| 仓库内容 | 只放 `SUMMARY` + `README.md`（+ 截图），**不要放源码** | 见 `lsposed-repo/` |

## 3. 拿到仓库后要做的（仓库由 bot 创建并邀请你为 maintainer）

1. 仓库名必须是包名，Description 填模块名「ColorOS相册云同步」，Homepage 填 issues 页。
2. 上传 `lsposed-repo/SUMMARY` 与 `lsposed-repo/README.md`（截图可另放 `screenshots/` 并在 README 里引用）。
3. 发第一个 Release：标签 `170-1.7.0`、标题 `1.7.0`、正文为更新日志、附件为 `GalleryDav-1.7.0.apk`。
4. 之后每次发版按同样格式提交 Release，bot 会自动更新索引；索引更新后约 3 个工作日上架。
5. 只改 APK 不重新提交 Release 的话，bot 感知不到，tag 不会更新——发新版一定要新建 Release。

## 4. 自动化（可选）

仓库 secrets 里加 `LSPOSED_REPO_TOKEN`（对 `Xposed-Modules-Repo/<包名>` 有写权限的 PAT），发版工作流会额外把同一份 Release 推到模块仓库，标签、标题、正文、APK 与你自己的仓库保持一致。
