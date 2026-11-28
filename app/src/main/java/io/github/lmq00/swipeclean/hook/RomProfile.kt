package io.github.lmq00.swipeclean.hook

/**
 * athena 侧的 ROM 描述符。
 *
 * 为什么需要：athena 的划卡链路只有少部分类名稳定（`ProcDetailInfo`、`OplusAthenaAmManager`），
 * 判定类与动作类在 ColorOS 15 / 16 上是**两套完全不同的名字**（16 的 `clear.v` 到了 15 是
 * `c2.u0`，`utils.p` 变成 `q2.p`）。这些单字母名同一 APK 内稳定、跨 ROM 版本必变，
 * 因此按 ROM 选一套描述符，而不是把某一版的名字写死在 Hook 里。
 *
 * 两套描述符都由实机素材反编译确认（出处见 docs/references.md §11）：
 *
 * | 项 | ColorOS 16 / Athena 6.0.1 | ColorOS 15 / Athena 5.3.0 |
 * |---|---|---|
 * | 判定类 | `com.oplus.athena.common.parser.athena.FilterHelper` | `i1.k0` |
 * | 判定方法 | `getStopTypeInner` / `getStopType` | `U0` / `V0` / `W0` |
 * | 划卡动作类 | `...prockill.clear.v` | `c2.u0` |
 * | 划卡决策方法 | `D0` | `x0` |
 * | force-stop 封装 | `com.oplus.athena.systemservice.utils.p#b` | `q2.p#b` |
 *
 * 判定方法不按名字挂：两版的共同形状是「返回 int、首参 `ProcDetailInfo`、2~3 个参数」，
 * 按形状挂可以把 CO16 的 `getStopTypeInner`/`getStopType` 与 CO15 的 `U0`/`V0`/`W0`
 * 用同一条规则覆盖，少一处写死。
 */
internal data class AthenaProfile(
    /** 日志里标识用的名字。 */
    val id: String,
    /** 判定类（FilterHelper 等价物）。 */
    val filterClass: String,
    /** 划卡动作类（SwipeUpClearAction 等价物）。 */
    val swipeClass: String,
    /** 划卡决策方法名。 */
    val swipeMethod: String,
    /** athena 自己的 force-stop 封装类。 */
    val forceStopClass: String,
    /** force-stop 封装方法名（签名固定为 Context,String,int,int,int,String,String）。 */
    val forceStopMethod: String,
)

internal object RomProfiles {

    /** ColorOS 16 / Athena 6.x：仓库原有目标，`references.md §1` 的素材。 */
    val ATHENA_6 = AthenaProfile(
        id = "coloros16/athena6",
        filterClass = "com.oplus.athena.common.parser.athena.FilterHelper",
        swipeClass = "com.oplus.athena.systemservice.action.prockill.clear.v",
        swipeMethod = "D0",
        forceStopClass = "com.oplus.athena.systemservice.utils.p",
        forceStopMethod = "b",
    )

    /**
     * ColorOS 15 / Athena 5.3.0（RMX5010 / V15.0.0，Android 15）：
     * 判定类 `i1.k0`（`B0()` 单例、`remove_task_filter_pkg` 就在这个类里），
     * 划卡动作类 `c2.u0`（`extends c2.d`，TAG 仍是 `SwipeUpClearAction`），
     * 决策方法 `x0(k0, q, b1.a, ClearRecord, ProcDetailInfo)`，
     * force-stop 封装 `q2.p#b`（内部走 `x1.c.i(..., 13, type + 2000, "o-stop(...)")`）。
     */
    val ATHENA_5 = AthenaProfile(
        id = "coloros15/athena5",
        filterClass = "i1.k0",
        swipeClass = "c2.u0",
        swipeMethod = "x0",
        forceStopClass = "q2.p",
        forceStopMethod = "b",
    )

    /** 按顺序探测：选第一个「判定类能被加载」的描述符。 */
    val ALL = listOf(ATHENA_6, ATHENA_5)
}
