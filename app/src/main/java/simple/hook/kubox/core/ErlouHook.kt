package simple.hook.kubox.core

/**
 * 功能一:屏蔽「我的」页下滑打开金币中心;首页二楼独立开关。
 *
 * 定位依据(recon,酷狗 20.9.4):
 * - com.kugou.android.app.tabting.x.mine.MinePageRefreshNestedScrollView
 *   (继承 KGUIVerticalPullToRefreshBase2):isReadyForPullStart()Z /
 *   onRefreshing(Z) / pullEvent(F)。
 *   策略:isReadyForPullStart 返回 false 让下拉手势不成立(连动画都不出),
 *   onRefreshing/pullEvent 再兜底吞掉触发。
 * - 首页二楼:com.kugou.android.app.newtingtab.widget.TingRecPullToRefreshRecyclerView
 *   方法签名未完全确认,运行时按名发现同名回调再 hook;默认关
 *   (用户只明确要求「我的」页,二楼是否关由他自己开)。
 */
object ErlouHook {

    private const val TAG = "Erlou"
    private const val CLS_MINE_PULL =
        "com.kugou.android.app.tabting.x.mine.MinePageRefreshNestedScrollView"
    private const val CLS_TING_PULL =
        "com.kugou.android.app.newtingtab.widget.TingRecPullToRefreshRecyclerView"

    fun install(cl: ClassLoader) {
        var n = 0

        // 「我的」页下滑:手势不成立
        n += HookUtil.hook(cl, CLS_MINE_PULL, "isReadyForPullStart", 0, before = {
            if (Prefs.get(Prefs.KEY_BLOCK_MINE_PULL)) {
                KuLog.count("$TAG.minePullBlocked")
                false
            } else null
        })
        // 兜底:刷新触发吞掉
        n += HookUtil.hook(cl, CLS_MINE_PULL, "onRefreshing", 1, before = {
            if (Prefs.get(Prefs.KEY_BLOCK_MINE_PULL)) {
                KuLog.count("$TAG.mineRefreshingBlocked")
                KuLog.d(TAG, "onRefreshing 已吞掉(我的页)")
                HookUtil.SKIP
            } else null
        })
        n += HookUtil.hook(cl, CLS_MINE_PULL, "pullEvent", 1, before = {
            if (Prefs.get(Prefs.KEY_BLOCK_MINE_PULL)) HookUtil.SKIP else null
        })

        // 首页二楼:按名发现回调(签名不确定,paramCount=-1 全匹配同名)
        n += HookUtil.hook(cl, CLS_TING_PULL, "isReadyForPullStart", -1, before = {
            if (Prefs.get(Prefs.KEY_BLOCK_ERLOU)) {
                KuLog.count("$TAG.erlouBlocked")
                false
            } else null
        })
        n += HookUtil.hook(cl, CLS_TING_PULL, "onRefreshing", -1, before = {
            if (Prefs.get(Prefs.KEY_BLOCK_ERLOU)) {
                KuLog.count("$TAG.erlouRefreshingBlocked")
                HookUtil.SKIP
            } else null
        })

        KuLog.i(TAG, "ErlouHook 安装完成,hook 点 $n")
    }
}
