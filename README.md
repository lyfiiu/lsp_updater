# LSP Updater (LSP 模块自动更新器)

一个面向 **KernelSU / APatch** 的纯模块形态 **LSPosed 模块全自动更新器**。不额外安装任何 Android App（无包名、不增加被银行/风控检测的应用暴露面），直接在管理器内置的 **WebUI** 与 **Action 按钮** 中管理，支持后台定时静默更新与系统通知提醒。

> A zero-app KernelSU/APatch module that automatically checks and updates your installed LSPosed modules via a native WebUI, Action button, and low-overhead background daemon — with strict APK signature SHA-256 verification and no-downgrade protection.

---

## 核心特性 / Features

- **无新增 App 包名**：纯 DEX（`app_process`）+ Shell 守护进程 + KernelSU 原生 WebUI，不安装额外安装包。
- **全分支 LSPosed 兼容**：直接以隔离只读快照读取 LSPosed 配置数据库（`modules_config.db`，同时兼容原版 / JingMatrix / LSPosed-IT 两代数据库结构），无数据库时自动扫描 APK 兜底；彻底摆脱 `lspctl` 依赖，不受新版 LSPosed 对非 ADB Shell 的限制。
- **零 GitHub API 限频检测**：直接通过 `Xposed-Modules-Repo/<packageName>` 的 `releases/latest` 重定向、`releases.atom` 与 `expanded_assets` 解析最新版本与附件，不受 GitHub REST API 每小时 60 次匿名限流影响。
- **全自动后台定时更新**：极低占用守护进程 `lsp-updaterd`，默认每 **6 小时**自动检查并静默更新（可在 WebUI 中调整周期、开启仅 Wi-Fi、开启仅更新已启用模块或指定忽略/锁定版本列表）。
- **多层安全校验**：
  - **严格包名匹配**：自动跳过同 Release 中的辅助/宿主/非 Root 内嵌包（如 `nonroot`、`embedded`、`official`、`lspatch`），并校验 APK 二进制 `AndroidManifest.xml` 中的真实 `packageName`。
  - **严格防降级**：对比真实 `versionCode`（支持 `versionCodeMajor`），仅在远程高于本地时安装，不使用 `pm install -d`。
  - **APK 签名证书 SHA-256 校验**：纯 Java 解析 APK Signature Scheme v2 / v3 / v3.1 及 v1 JAR 证书指纹，签名不一致直接拦截安装并在 WebUI 标红警告。
  - **minSdk 兼容性检查**：防止安装高于当前系统 API 版本的模块包。
- **绝不自动重启**：支持更新包含 `system` 系统框架作用域的模块，但**绝不会自动重启手机**；更新后会在系统通知栏及 WebUI 顶部横幅提示手动软重启，软重启后（检测到 `system_server` PID 变化）横幅自动消除。
- **支持自定义仓库源与加速代理**：
  - GitHub 仓库：`github:owner/repo` 或带 Tag 前缀过滤 `github:owner/repo#prefix`
  - CodeFloe / Forgejo 仓库：`codefloe:owner/repo`
  - 可选配置自定义 GitHub 下载代理前缀
- **独立持久化存储**：所有配置、扫描状态、更新历史与轮转日志均保存在 `/data/adb/lsp_updater/`，升级模块不会丢失设置。

---

## 运行要求 / Requirements

- **Root 方案**：KernelSU / KernelSU-Next / APatch（支持 WebUI 与 Action）
- **Android 版本**：Android 10+（API 29+）
- **LSPosed**：任意分支 LSPosed（原版 / JingMatrix / LSPosed-IT 等，无需 `lspctl`）

---

## 安装与使用 / Usage

1. 在 **KernelSU 模块仓库** 直接搜索安装 **LSP Updater**，或从 [GitHub Releases](https://github.com/lyfiiu/lsp_updater/releases) 下载最新 ZIP 刷入并重启。
2. **WebUI 管理**：在 KernelSU 管理器模块页点击本模块的 **WebUI（打开）** 按钮，即可查看全部已安装 LSPosed 模块、一键检查、单个/批量更新、锁定版本（Pin）、绑定自定义源、调整定时策略及查看运行日志。
3. **Action 一键触发**：点击模块页的 **操作（Action）** 按钮可立即执行一次完整的检查与自动更新。
4. **命令行使用**（Root Shell）：
   ```sh
   /data/adb/modules/lsp_updater/bin/lsp-updater status
   /data/adb/modules/lsp_updater/bin/lsp-updater check --pretty
   /data/adb/modules/lsp_updater/bin/lsp-updater update all --pretty
   /data/adb/modules/lsp_updater/bin/lsp-updater update <package.name> --pretty
   /data/adb/modules/lsp_updater/bin/lsp-updater auto --pretty
   /data/adb/modules/lsp_updater/bin/lsp-updater test-notify
   ```

---

## 自定义源示例 / Custom Sources

对于未上架 `Xposed-Modules-Repo` 的第三方开源模块，可在 WebUI 中点击对应模块的「源」按钮进行绑定：

| 平台 | 格式示例 | 说明 |
| :--- | :--- | :--- |
| GitHub | `github:owner/repo` | 自动追踪最新正式 Release（支持可选预发布） |
| GitHub（按 Tag 前缀） | `github:owner/repo#xposed-` | 从 `releases.atom` 仅匹配指定前缀的 Tag |
| CodeFloe | `codefloe:owner/repo` | 通过 CodeFloe API 获取最新 Release 与 APK |
| 恢复默认 | `auto` | 切回默认的 `Xposed-Modules-Repo/<packageName>` |

---

## 从源码构建 / Build from Source

本项目完全开源且可复现构建，可通过 `build.sh` / `build.ps1` 直接从 `src/` 编译生成 DEX 并打包，仓库中不包含任何闭源或预编译二进制。

### Linux / macOS

需要 JDK 11+ 与 Android SDK（设置 `ANDROID_HOME`）：

```sh
chmod +x build.sh
./build.sh --zip
```

### Windows (PowerShell)

需要 JDK 11+ 与 Android SDK（设置 `ANDROID_HOME`，或通过 `-AndroidJar` / `-D8Jar` 指定路径）：

```powershell
.\build.ps1
```

---

## 数据与卸载 / Data & Uninstall

- 配置文件：`/data/adb/lsp_updater/config.json`
- 状态与历史：`/data/adb/lsp_updater/state.json`、`history.json`
- 运行日志：`/data/adb/lsp_updater/updater.log`
- 卸载模块时 `uninstall.sh` 会自动停止守护进程并清理临时下载目录 `/data/local/tmp/lsp_updater_dl`；`/data/adb/lsp_updater/` 下的配置会保留以便重装恢复（如需彻底清空可手动删除该目录）。

---

## 开源协议 / License

本项目基于 [GNU General Public License v3.0](LICENSE) 开源。
