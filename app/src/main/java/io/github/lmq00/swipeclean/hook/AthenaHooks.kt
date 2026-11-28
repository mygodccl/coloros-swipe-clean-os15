package io.github.lmq00.swipeclean.hook

import android.content.Context
import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.lmq00.swipeclean.Config
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * athena 侧的划卡判定。
 *
 * 框架（`ActivityTaskSupervisor`）只负责移除任务，真正 force-stop 进程的是 athena
 * 自己的清理动作：
 *
 * ```
 * com.oplus.recents --REQUEST_CLEAR_SPEC_APP(type=13)-->
 *   com.oplus.athena.systemservice.action.prockill.clear.d#G0(Bundle)
 *     -> SwipeUpClearAction#R0(Bundle)
 *          - 该包还有其它任务 -> 跳过
 *          - 系统应用 -> 系统分支；普通应用 -> 决策方法（本模块挂这里）
 *          - 循环结束后 y0() 统一 removeTask（与杀不杀无关）
 *     -> 决策方法内：判定返回值 == 2 -> 厂商 force-stop；== 0 -> 完全不动
 * ```
 *
 * 判定类与决策方法在 ColorOS 15 / 16 上是**两套名字**，因此这里不写死：
 * 判定按「返回 int、首参 `ProcDetailInfo`、2~3 参」的形状挂，
 * 动作点按 [AthenaProfile] 定位。对照表见 [RomProfiles] 与 docs/references.md §11。
 *
 * 两处 Hook：
 *
 * 1. 判定类里所有「int + 首参 ProcDetailInfo」的方法 —— 名单内返回 `0`（保留），
 *    必杀返回 `2`。这一处同时覆盖内存清理、深度清理等其它调用方。
 * 2. 划卡决策方法 —— 保留直接跳过；必杀由本模块**直接调用 athena 自己的 force-stop**。
 *
 * 为什么必杀不能只靠判定返回值：决策方法里还有两道闸门（保护名单、最近任务锁），
 * 且框架侧 `killProcessesForRemovedTask` 对「有 started service / 有 receiver /
 * 非后台态」的进程只 `setWaitingToKill` 而不立即杀。直接调用 athena 自己的
 * force-stop 才和系统「清理」语义一致（理由见 docs/decisions.md §1）。
 *
 * 跳过决策方法不影响卡片移除：任务 id 在循环里就登记了，由后续 `y0()` 统一移除。
 */
internal object AthenaHooks {
    private const val TAG = ModuleMain.TAG
    private const val ATHENA_PACKAGE = "com.oplus.athena"

    /** 两版共用的公开模型；`pkgName` / `userId` 均为 public 字段。 */
    private const val PROC_DETAIL_INFO = "com.oplus.app.athena.ProcDetailInfo"

    /**
     * 判定返回值：保留进程。
     *
     * CO15 的决策方法只对 `0` 完全跳过，`1` 会继续走杀子进程分支，
     * 所以「划卡不杀」必须返回 `0`，不能沿用厂商自己的 `1`（persist）语义。
     */
    private const val STOP_KEEP = 0

    /** 判定返回值：强制结束进程。 */
    private const val STOP_FORCE_KILL = 2

    private val installed = AtomicBoolean(false)
    private var pkgField: Field? = null
    private var userField: Field? = null
    private var forceStopMethod: Method? = null
    private var amForceStop: Method? = null
    private var amService: Any? = null
    private var systemContext: Context? = null

    /** 当前命中的描述符，仅用于日志与排障。 */
    private var profile: AthenaProfile? = null

    /**
     * 兜底：`onPackageLoaded` 未按预期回调时，直接从 `ActivityThread#mPackages` 取
     * athena 的 `LoadedApk` ClassLoader 重试。system_server 内多包共存，这条路径稳定。
     */
    fun installWhenReady(module: XposedModule) {
        Thread {
            for (attempt in 1..30) {
                if (installed.get()) return@Thread
                val classLoader = athenaClassLoader()
                if (classLoader != null) {
                    install(module, classLoader)
                    if (installed.get()) return@Thread
                }
                Thread.sleep(2_000L)
            }
            module.log(Log.WARN, TAG, "athena classloader unavailable after retries")
        }.apply { isDaemon = true }.start()
    }

    private fun athenaClassLoader(): ClassLoader? = runCatching {
        val activityThread = Class.forName("android.app.ActivityThread")
        val current = activityThread.getMethod("currentActivityThread").invoke(null) ?: return null
        val packages = activityThread.getDeclaredField("mPackages")
            .apply { isAccessible = true }
            .get(current) as? Map<*, *> ?: return null
        val reference = packages[ATHENA_PACKAGE] as? java.lang.ref.WeakReference<*> ?: return null
        val loadedApk = reference.get() ?: return null
        loadedApk.javaClass.getMethod("getClassLoader").invoke(loadedApk) as? ClassLoader
    }.getOrNull()

    fun install(module: XposedModule, classLoader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return

        val picked = pickProfile(classLoader)
        if (picked == null) {
            installed.set(false)
            module.log(
                Log.WARN,
                TAG,
                "athena profile not matched: " + RomProfiles.ALL.joinToString { it.filterClass },
            )
            return
        }
        profile = picked
        module.log(Log.INFO, TAG, "athena profile: ${picked.id}")

        val clazz = runCatching { Class.forName(picked.filterClass, false, classLoader) }.getOrNull()
        if (clazz == null) {
            installed.set(false)
            module.log(Log.WARN, TAG, "athena class not found: ${picked.filterClass}")
            return
        }

        var hooked = 0
        for (method in clazz.declaredMethods) {
            if (method.returnType != Int::class.javaPrimitiveType) continue
            if (method.parameterCount !in 2..3) continue
            if (method.parameterTypes[0].name != PROC_DETAIL_INFO) continue
            hookStopType(module, method)
            hooked++
        }
        module.log(Log.INFO, TAG, "athena hooks installed: $hooked")

        resolveForceStop(classLoader, picked)
        installSwipeHook(module, classLoader, picked)
    }

    /** 选第一个「判定类能被加载」的描述符。 */
    private fun pickProfile(classLoader: ClassLoader): AthenaProfile? =
        RomProfiles.ALL.firstOrNull { candidate ->
            runCatching { Class.forName(candidate.filterClass, false, classLoader) }.isSuccess
        }

    /** 判定方法：名单内返回 0（保留）/ 2（强杀），其余交回系统。 */
    private fun hookStopType(module: XposedModule, method: Method) {
        module.hook(method).intercept { chain ->
            val info = chain.getArg(0)
            val pkg = packageOf(info)
            val userId = userOf(info)
            val key = if (pkg == null) null else Config.key(pkg, userId)
            when (if (pkg == null) Config.MODE_DEFAULT else ConfigBridge.modeOf(module, pkg, userId)) {
                Config.MODE_KEEP -> {
                    module.log(Log.INFO, TAG, "athena keep: $key")
                    STOP_KEEP
                }
                Config.MODE_KILL -> {
                    // 锁定卡片优先：厂商语义是「锁定即不清理」，必杀名单不该越过它。
                    if (RecentLock.isLocked(pkg, userId)) {
                        module.log(Log.INFO, TAG, "athena locked keep: $key")
                        STOP_KEEP
                    } else {
                        module.log(Log.INFO, TAG, "athena force kill: $key locked=false")
                        STOP_FORCE_KILL
                    }
                }
                else -> chain.proceed()
            }
        }
    }

    /** 划卡决策方法：保留跳过；必杀异步调用 athena 的 force-stop 后跳过。 */
    private fun installSwipeHook(
        module: XposedModule,
        classLoader: ClassLoader,
        picked: AthenaProfile,
    ) {
        val clazz = runCatching { Class.forName(picked.swipeClass, false, classLoader) }.getOrNull()
        if (clazz == null) {
            module.log(Log.WARN, TAG, "swipe class not found: ${picked.swipeClass}")
            return
        }

        // 参数位置按类型找，不写死下标：两版的决策方法都是「末位 ProcDetailInfo」，
        // 但参数顺序一旦变化也不至于取错对象。
        var hooked = 0
        for (method in clazz.declaredMethods) {
            if (method.name != picked.swipeMethod) continue
            val infoIndex = method.parameterTypes.indexOfFirst { it.name == PROC_DETAIL_INFO }
            if (infoIndex < 0) continue

            module.hook(method).intercept { chain ->
                val info = chain.getArg(infoIndex)
                val pkg = packageOf(info)
                val userId = userOf(info)
                val key = if (pkg == null) null else Config.key(pkg, userId)
                val mode = if (pkg == null) {
                    Config.MODE_DEFAULT
                } else {
                    ConfigBridge.modeOf(module, pkg, userId)
                }
                when {
                    mode == Config.MODE_KEEP -> {
                        module.log(Log.INFO, TAG, "athena swipe keep: $key")
                        null
                    }
                    mode == Config.MODE_KILL && pkg != null -> {
                        if (RecentLock.isLocked(pkg, userId)) {
                            module.log(Log.INFO, TAG, "athena swipe locked keep: $key")
                        } else {
                            module.log(Log.INFO, TAG, "athena swipe force kill: $key locked=false")
                            forceStopAsync(pkg, userId)
                        }
                        // 任务卡片的移除由 athena 的 y0() 统一完成，这里只管杀不杀。
                        null
                    }
                    else -> chain.proceed()
                }
            }
            hooked++
        }
        module.log(Log.INFO, TAG, "athena swipe hooks installed: $hooked")
        if (hooked == 0) {
            module.log(
                Log.WARN,
                TAG,
                "athena swipe hook missing: ${picked.swipeClass}#${picked.swipeMethod}" +
                    " (必杀可能被决策方法内的闸门拦下)",
            )
        }
    }

    private fun resolveForceStop(classLoader: ClassLoader, picked: AthenaProfile) {
        forceStopMethod = runCatching {
            Class.forName(picked.forceStopClass, false, classLoader).getMethod(
                picked.forceStopMethod,
                Context::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
                String::class.java,
            )
        }.onFailure { Log.w(TAG, "athena force-stop helper not found: ${picked.forceStopClass}", it) }
            .getOrNull()

        // 兜底：athena 的 force-stop 最终也落到 IActivityManager#forceStopPackage。
        // 只在 athena 封装缺失时启用，避免绕过厂商自身的账务/统计逻辑。
        amForceStop = runCatching {
            Class.forName("android.app.IActivityManager").getMethod(
                "forceStopPackage",
                String::class.java,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
        amService = runCatching {
            Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
        }.getOrNull()

        systemContext = ModuleMain.systemContext()
        Log.i(
            TAG,
            "athena force-stop: helper=${forceStopMethod != null}" +
                " amFallback=${amForceStop != null && amService != null}",
        )
    }

    /**
     * 直接走 athena 自己的 force-stop（内部 `x1.c.i(..., 13, type + 2000, "o-stop(type)")`，
     * 与系统清理同一条路）。放到后台线程，避免在划卡流程里同步调用造成重入。
     */
    private fun forceStopAsync(pkg: String, userId: Int) {
        val context = systemContext
        Thread {
            val viaAthena = forceStopMethod?.let { method ->
                runCatching { method.invoke(null, context, pkg, userId, 0, 0, null, "swipe clean") }
                    .onFailure { Log.w(TAG, "athena force-stop failed: $pkg#$userId", it) }
                    .isSuccess
            } ?: false
            if (!viaAthena) {
                val service = amService
                val method = amForceStop
                if (service != null && method != null) {
                    runCatching { method.invoke(service, pkg, userId) }
                        .onFailure { Log.w(TAG, "am force-stop fallback failed: $pkg#$userId", it) }
                } else {
                    Log.w(TAG, "force-stop unavailable: $pkg#$userId")
                }
            }
        }.apply { isDaemon = true }.start()
    }

    /** `ProcDetailInfo#pkgName` 是 public 字段，无需 setAccessible。 */
    private fun packageOf(info: Any?): String? {
        if (info == null) return null
        val field = pkgField ?: runCatching { info.javaClass.getField("pkgName") }
            .onFailure { Log.w(TAG, "ProcDetailInfo.pkgName not found", it) }
            .getOrNull() ?: return null
        pkgField = field
        return runCatching { field.get(info) as? String }.getOrNull()
    }

    /** `ProcDetailInfo#userId` 同样是 public 字段。 */
    private fun userOf(info: Any?): Int {
        if (info == null) return 0
        val field = userField ?: runCatching { info.javaClass.getField("userId") }
            .getOrNull() ?: return 0
        userField = field
        return runCatching { field.getInt(info) }.getOrDefault(0)
    }
}
