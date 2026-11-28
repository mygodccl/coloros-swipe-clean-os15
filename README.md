# 划卡控制（ColorOS Swipe Clean）

ColorOS / realme UI 上自由控制「最近任务划卡能否杀死 App」的 LSPosed 模块。
适配 **ColorOS 15 / 16**，已在 **realme UI 6.0（realme GT7 Pro）** 实机验证。

系统内置了一套白名单（`remove_task_filter_pkg` / `remove_task_filter_proc` 等）决定划掉卡片后
进程是否被杀，普通用户无法修改。本模块在判定点上做运行时 Hook，提供 UI 让用户按 App 选择行为。

## 行为

| 选项 | 效果 |
| --- | --- |
| 默认 | 完全跟随系统原逻辑 |
| 划卡不杀 | 划掉卡片后进程保留（卡片照常消失） |
| 划卡必杀 | 划掉卡片后强制结束进程（即使持有前台服务） |

**应用分身（多开）**：分身是独立的系统 user，与本体**包名相同、uid 不同**
（如拼多多本体 `10367`、分身 `99810367`）。

列表里本体条目下会展开出该应用的分身子项：**图标沿用 ColorOS 原生分身图标**（右下角带
序号角标），标题为 `拼多多 · 分身1` / `拼多多 · 分身2`，**本体与每个分身各自独立设置**：
给本体设「必杀」不影响分身，反之亦然。

> 分身序号按 ROM 的 user serial 排名得出（实测与图标角标里的数字一致）；
> 取不到序号时标题退回显示真实 userId（`拼多多 · #998`）。

> 分身枚举走 `LauncherApps`，只覆盖带桌面入口的应用；没有桌面图标的分身应用不会列出。

## 使用

- 顶部搜索框按应用名/包名过滤；右侧 **系统应用** 开关决定是否列出系统应用。
- 点击任意一行弹出选择：默认 / 划卡不杀 / 划卡必杀。
- **长按任意一行进入批量选择**：标题栏变为「已选 N 项 / 全选」，行尾箭头换成勾选框，
  底部出现 **默认 / 划卡不杀 / 划卡必杀** 三个批量按钮，一次应用到全部选中项。
  选择模式下搜索与系统应用开关仍然可用，「全选」只作用于当前筛选结果——
  因此可以「先搜索再全选」批量处理一批应用。按返回键或左上角 ✕ 退出。
- 行尾显示当前设置：未设置（默认）为弱化色，已设置为主题色。
- 改动即时生效，无需重启。

## 原理

划卡后进程会不会被杀由**两条独立路径**决定，模块两条都挂：

```
路径 A（框架）：ActivityTaskSupervisor#killTaskProcessesIfPossible(Task)
  -> ActivityTaskSupervisorExtImpl#getRemoveTaskFilterType(WindowProcessController)
    -> OplusAthenaManager#getRemoveTaskFilterType(WindowProcessController)

路径 B（athena）：SwipeUpClearAction#e1 -> G0 -> D0（划卡决策点）
  -> FilterHelper#getStopTypeInner
  -> stopType == 2 时 utils.p.b(...) 强制结束进程
```

| 路径 | 保留 | 强杀 |
| --- | --- | --- |
| A `getRemoveTaskFilterType` | `1` / `2` | `3` |
| B `FilterHelper#getStopTypeInner` | `0` | `2` |

实测只改返回值不够：框架侧 `killProcessesForRemovedTask` 对「有 started service / 有 receiver /
非后台态」的进程只 `setWaitingToKill` 不立即杀，athena 侧 `D0` 内还有保护名单闸门，
微信这类常驻应用两条都会被放行。因此模块额外挂 `D0` 本身：必杀时直接调用 athena 自己的
force-stop（`utils.p.b`），与系统清理走同一条路。

`G0` 的闸门（通话中 `Z0`、同包多任务 `J0`）都同时比较 `pkgName` 与 `userId`，
因此本体与各分身互不影响。

CO15（Athena 5.3.0）把这些类全量混淆了（判定 `i1.k0`、动作 `c2.u0`、force-stop `q2.p`），
模块不认类名、只按形状与描述符挂载，对照表见 [`docs/references.md`](docs/references.md) §11。

模块另有一处与杀不杀无关的 Hook：放行**本模块自己**的 provider 冷启动
（`OplusAppStartupManager#shouldPreventStartProvider`），否则 ColorOS 会拦掉配置拉取。
只对本模块包名生效，不改变其它应用的启动策略。

细节、返回值语义与出处见 [`docs/references.md`](docs/references.md)，
模块结构与配置通道见 [`docs/architecture.md`](docs/architecture.md)。

## 安装

1. 安装 APK。
2. LSPosed 中启用模块。作用域会显示全部应用，其中 **系统框架** 由 `scope.list` 预勾选为推荐项。
   本模块的 Hook 全在 system_server（进程名 `system`），勾选其它应用不会生效（也无害）。
3. 重启设备。
4. 打开 App 设置名单即可。**改动即时生效，无需重启**；重装模块 APK 后也不需要重启设备。

> 配置由 Hook 侧（system_server）主动向 App 的 `ContentProvider` 拉取，配合配置变更广播：
> 系统启动时自动拉一次，之后每次改配置即时推送。拉取只会启动 App 进程，
> 不弹界面、不发通知。

## 构建

需要 Android SDK（platform 36 / build-tools 36）与 JDK 17：

```bash
./gradlew assembleRelease
```

APK 产物：`app/build/outputs/apk/release/app-release.apk`。
签名密钥不入库（存于 GitHub Secrets），CI 构建出的 APK 使用固定签名，因此可直接覆盖安装。
克隆仓库自行构建时没有密钥，会自动退回 debug 签名，产出的 APK 同样可安装，
但无法覆盖由官方 Release 安装的版本。

本地构建指定版本号（不指定则用 `app/build.gradle.kts` 里的默认值）：

```bash
./gradlew assembleRelease -PappVersionName=1.5 -PappVersionCode=6
```

### CI

| 触发 | 工作流 | 产出 |
| --- | --- | --- |
| push 到 `main`（改动非 `**.md` / `docs/**`） | `Build APK`（`.github/workflows/build.yml`） | Actions 的 Artifacts 里 `swipe-clean-release.zip`；没配密钥时回落 debug 签名 |
| 推 `v*` tag（如 `v1.5`） | `Release APK`（`.github/workflows/release.yml`） | 正式签名 APK + 自动创建的 GitHub Release（资产 `swipe-clean-v1.5.apk`） |

`Release APK` 的行为：

- **版本号从 tag 推导**：`versionName` = tag 去掉 `v`（`v1.5` → `1.5`），
  `versionCode` = 仓库提交数（单调递增，不必手工维护）。
- **不回落 debug 签名**：`KEYSTORE_B64` 缺失会直接失败并提示配置 Secrets，
  避免发布出无法覆盖安装的包；构建后还会用 `keytool -printcert` 校验证书不是 `CN=Android Debug`。
- 已存在同名 Release 时只覆盖上传 APK，不重建 Release 条目。
- 也可在 Actions 页手动 `Run workflow` 并填一个已存在的 tag。

发布新版本只需三步：

```bash
git tag v1.5
git push origin v1.5
```

（需要仓库有写权限；`GITHUB_TOKEN` 由 workflow 自带的 `permissions: contents: write` 提供。）

## 兼容性

| ROM | 底座 / 版本 | 状态 |
| --- | --- | --- |
| **realme UI 6.0**（realme GT7 Pro，`RMX5010` / `V15.0.0`） | ColorOS 15 / Android 15 / Athena 5.3.0 | ✅ **已实机验证**（锁定、必杀、分身列表均实测通过） |
| **ColorOS 15** | Android 15 / Athena 5.3.0（`versionCode 530`） | ✅ 已支持（与 GT7 Pro 同一套锚点，靠描述符探测命中） |
| ColorOS 16 | Android 16 / Athena 6.0.1（`versionCode 601`，构建提交 `62c260e`） | ✅ 上游已支持并实机验证 |

- athena 侧两套类名（CO16 未混淆 / CO15 全量混淆）由 `hook/RomProfile.kt` 的描述符描述，
  运行时按「判定类能否 `Class.forName`」选第一套命中的；装载日志里的
  `athena profile: coloros15/athena5` 就是走了 CO15 那套（取证与对照表见 docs/references.md §11）。
- 其它 ColorOS / realme UI 版本可能因框架类名或 athena 混淆映射变化而失效；失效时模块只记录日志
  （`athena profile not matched` / `athena swipe hook missing`），不改变系统行为。

## 已知限制

- **系统应用不受名单控制**：`G0()` 把 `procDetailInfo.system == true` 的应用交给另一分支 `I0()`，
  该分支不经过 `getStopType`。UI 默认不显示系统应用，与此一致。
- **最近任务里锁定过的卡片**：锁定即不被清理，卡片照常消失——这与系统语义一致，本模块跟随。
  注意必杀是「跳过 athena 决策方法直接 force-stop」，会绕过系统自带的锁定闸门，
  因此模块自己补了锁定判断（读 `OplusCommonConfig` 的 `recent_lock_list`，见 docs/decisions.md §10）；
  自检方法是看 logcat 里的 `recent lock list(u0)=[…]` 是否含该应用（为空则锁定保护不生效）。
- **同一 userId 下同包多任务**：某应用在**同一个 user** 里有多张卡片时，划掉其中一张不会杀进程——
  athena 的 `J0()` 检测到该包还有其它任务会跳过整段处理。本体与分身是不同 user，
  **不受此限制影响**。属系统既有行为，模块不介入。
- **没有桌面入口的分身应用不会列出**：分身枚举走 `LauncherApps`，只覆盖带
  `MAIN`/`LAUNCHER` 入口的应用。
- 「划卡不杀」名单同时会让该应用不被 athena 的后台内存清理回收（两者共用同一判定入口）。

## 排查

模块没生效时按顺序检查：

1. LSPosed 里模块是否启用、作用域里 **系统框架** 是否勾选（必须是进程名 `system`）。
2. 日志：`/data/adb/lspd/log/modules_*.log` 里搜 `SwipeClean`，正常应有
   `swipe hooks installed: 2` / `app startup hooks installed: 1` / `athena hooks installed: 3` /
   `athena swipe hooks installed: 1`，随后是 `config restored from cache: …`、
   `config bridge ready (attempt=N)` 与 `config loaded: …`。
   划卡时的判定日志形如 `athena swipe force kill: <pkg>#<userId> locked=false`、
   `athena swipe locked keep: <pkg>#<userId>`、`swipe-up force kill: …`。
3. 若出现 `swipe-up keep:` / `athena swipe keep:` 但进程仍死，属未覆盖的路径，请附日志反馈。
4. **改了配置但不生效**：先看模块日志里有没有 `config loaded: keep=[…] kill=[…]`。
   - **有且内容正确** → 配置已到 Hook 侧，问题在判定链（看下一条）。
   - **没有** → 配置没拉到。正常启动应依次出现 `app startup hooks installed: 1` 与
     `config bridge ready (attempt=N)`；若出现 `config bridge not ready after N attempts`，
     说明 ColorOS 拦掉了 provider 冷启动（`logcat` 里搜 `OplusAppStartupManager`），
     见 [`docs/architecture.md`](docs/architecture.md) 的「第 5 个 Hook」。

开发与接手说明见 [`AGENTS.md`](AGENTS.md)。