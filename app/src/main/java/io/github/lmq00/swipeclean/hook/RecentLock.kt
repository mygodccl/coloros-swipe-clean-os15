package io.github.lmq00.swipeclean.hook

import android.os.Bundle
import android.util.Log
import java.lang.reflect.Method

/**
 * 「最近任务锁定」状态查询。
 *
 * ColorOS 把锁定的卡片以 `pkg#userId` 串的形式发布成一条公共配置
 * `recent_lock_list`（经 `OplusCommonConfig` → `OplusActivityManager`），
 * athena 的划卡决策方法里 `F0()` 读的就是这份数据（`i1.k0#M0(userId)`）。
 *
 * 本模块的「必杀」会跳过 athena 的决策方法直接 force-stop，因此绕过了 `F0()` 那道闸门，
 * 锁定语义需要在这里自行补上。这里读的就是同一条配置，避免各版本内部缓存不一致。
 */
internal object RecentLock {
    private const val TAG = ModuleMain.TAG
    private const val CONFIG_CLASS = "com.oplus.util.OplusCommonConfig"
    private const val CONFIG_KEY = "recent_lock_list"

    /** 厂商调用 `getConfigInfoAsUser` 时传的 flag，与 athena `c2()` 保持一致。 */
    private const val FLAG = 1

    private var getInstance: Method? = null
    private var getConfig: Method? = null

    /** 反射不可用时置位，避免每次判定都抛异常刷日志。 */
    private var unavailable = false

    /** 首次读到非空列表时把内容打出来，方便排障。 */
    private var dumped = false

    fun isLocked(pkg: String?, userId: Int): Boolean {
        if (pkg == null || unavailable) return false
        val entries = entries(userId) ?: return false
        if (!dumped && entries.isNotEmpty()) {
            dumped = true
            Log.i(TAG, "recent lock list(u$userId)=$entries")
        }
        return entries.any { it == "$pkg#$userId" }
    }

    /** 读不到时返回 null（反射失败），配置为空时返回空表。 */
    private fun entries(userId: Int): List<String>? = runCatching {
        val clazz = Class.forName(CONFIG_CLASS)
        val instance = (getInstance ?: clazz.getMethod("getInstance").also { getInstance = it })
            .invoke(null) ?: return null
        val method = getConfig ?: clazz.getMethod(
            "getConfigInfoAsUser",
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        ).also { getConfig = it }
        val bundle = method.invoke(instance, CONFIG_KEY, FLAG, userId) as? Bundle
            ?: return emptyList()
        bundle.getStringArrayList(CONFIG_KEY) ?: emptyList()
    }.getOrElse {
        unavailable = true
        Log.w(TAG, "recent lock config unavailable, locked cards will not be protected", it)
        null
    }
}
