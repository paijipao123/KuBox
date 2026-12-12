package simple.hook.kubox.core

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 功能四:悬浮胶囊毛玻璃底栏(第一期,默认关)。
 *
 * 定位依据(recon + v0.2.1 真机 dump,酷狗 20.9.4):
 * - com.kugou.android.app.additionalui.AdditionalLayout(FrameLayout):
 *   同时装底栏与迷你播放条;自带 getMainBottomBarView()/
 *   getPlayingBarView()/setMainBottomBarRoot(View),类名直达;
 * - 真机结构:AdditionalLayout > LinearLayout > (PlayingBarRootLayout
 *   播放条 + BottomTabView > BottomMainTabLayout 原底栏),
 *   另有 BottomBackgroundView 底栏/播放条背景层、CompactPlayingBarView;
 * - 底栏 item 类名以 BottomTabItemView 结尾,会被隐藏的两个是
 *   VipTabBottomTabItemView(会员专区)/ShortPlayBottomTabItemView(视频);
 * - XTingMainFragment.onMainTabChanged(I) 同步选中态。
 *
 * v0.2.1 紧急修复(v0.2.0 真机闪退/卡死):旧版 hook 了
 * AdditionalLayout 未声明的 onAttachedToWindow,HookUtil 爬到
 * android.view.View,全进程每个 View attach 都触发全树扫描+日志。
 * 红线(保持不变):HookUtil 不爬框架类;只 hook AdditionalLayout
 * 自行声明的方法;开关关零 hook;挂载尝试有界;日志降噪。
 *
 * v0.2.2 真机反馈修复:
 * 1. 胶囊条目内建隐藏过滤:克隆时按类名/文案 + 同一份隐藏开关过滤
 *    视频/会员专区,不依赖 BottomTabHook 的配置层时序(真机上
 *    isCanShowTab 拦截晚于胶囊挂载,旧版把两个 tab 都克隆进胶囊);
 * 2. 胶囊锚点避开播放条:bottomMargin = 播放条顶到根底部的距离
 *    + 间距,播放条 layout 变化时跟随(旧版写死 14dp,压在播放条上);
 * 3. 隐藏原底栏时连 BottomTabView 容器一起 GONE 塌陷,并把
 *    BottomBackgroundView 背景层高度收至播放条高,消除底部白块
 *    占位;「5.5折」类折扣气泡(会员 tab 角标/运营浮层)一并隐藏,
 *    扫描严格排除播放条子树,绝不误伤播放条。
 *
 * 做法(镜像法):原底栏容器 GONE,模块自绘悬浮胶囊覆盖在
 * AdditionalLayout 底部偏上(播放条上方),条目文案从原 item 的
 * TextView 复制,点击转发原 item.performClick()。毛玻璃 = 半透明底
 * + 高光描边 + 圆角 + 阴影近似;动态背景模糊/折射留第二期。
 * 任何一步失败都恢复原底栏(fail-soft 底线:识别不到就安静放弃,
 * 绝不影响酷狗正常使用)。
 */
object GlassDock {

    private const val TAG = "GlassDock"
    private const val CLS_ADDITIONAL = "com.kugou.android.app.additionalui.AdditionalLayout"
    private const val CLS_MAIN_FRAGMENT = "com.kugou.android.app.tabting.XTingMainFragment"
    private const val CAPSULE_TAG = "kubox_glass_capsule"

    /** 全进程挂载尝试上限:超过就彻底放弃,本进程不再重试。 */
    private const val MAX_ATTEMPTS = 3
    /** 两次尝试最小间隔,防回调连发。 */
    private const val MIN_ATTEMPT_INTERVAL_MS = 2_000L
    /** 兜底扫描的深度/节点上限,保证单次扫描有界。 */
    private const val MAX_SCAN_DEPTH = 4
    private const val MAX_SCAN_NODES = 300
    /** DEBUG dump 行数上限。 */
    private const val MAX_DUMP_LINES = 60
    /** 胶囊与播放条之间的间距(dp)。 */
    private const val GAP_ABOVE_PLAYER_DP = 10
    /** 找不到播放条时的兜底 bottomMargin(dp)。 */
    private const val FALLBACK_BOTTOM_DP = 14

    /** 折扣气泡文案(如「5.5折」):会员 tab 角标/运营浮层识别。 */
    private val DISCOUNT_REGEX = Regex("^\\d+(\\.\\d+)?折$")

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var capsule: LinearLayout? = null
    @Volatile private var originalBar: View? = null
    @Volatile private var attachedRoot: ViewGroup? = null
    @Volatile private var itemViews: List<View> = emptyList()
    /** 胶囊条目在原底栏全部条目中的下标(选中态索引映射用)。 */
    @Volatile private var itemOriginalIndices: List<Int> = emptyList()
    @Volatile private var currentLabels: List<String> = emptyList()
    @Volatile private var selectedCapsulePos: Int = 0

    /** 被我们隐藏的 view(原底栏容器/折扣气泡),restore 时逐一还原。 */
    private val hiddenViews = mutableListOf<View>()
    /** BottomBackgroundView 原始 LayoutParams.height,restore 时还原。 */
    @Volatile private var bgView: View? = null
    @Volatile private var bgOriginalHeight: Int = ViewGroup.LayoutParams.WRAP_CONTENT
    @Volatile private var playerView: View? = null
    @Volatile private var layoutListener: View.OnLayoutChangeListener? = null
    @Volatile private var listenerPlayer: View? = null
    @Volatile private var bgOriginalGravity: Int = Gravity.NO_GRAVITY

    private val attempts = AtomicInteger(0)
    private val gaveUp = AtomicBoolean(false)
    private val warnedOnce = AtomicBoolean(false)
    private val dumpedOnce = AtomicBoolean(false)
    @Volatile private var lastAttemptMs = 0L
    @Volatile private var pendingPosted = false

    fun install(cl: ClassLoader) {
        // 开关关:一个 hook 都不装,零开销(改开关需重启酷狗,设置页已注明)
        if (!Prefs.get(Prefs.KEY_GLASS_DOCK)) {
            KuLog.i(TAG, "悬浮胶囊底栏未开启,不装 hook")
            return
        }
        var n = 0
        // AdditionalLayout 自行声明的方法:底栏根 view 被设置时触发,
        // 参数即底栏容器,类名直达,不用扫树。触发次数天然有界。
        n += HookUtil.hook(cl, CLS_ADDITIONAL, "setMainBottomBarRoot", 1, after = { param ->
            val root = param.thisObject as? ViewGroup ?: return@hook
            val bar = param.args.getOrNull(0) as? View
            scheduleAttach(root, bar)
        })
        // 兜底触发点:同样是 AdditionalLayout 自行声明的方法,焦点变化才触发。
        n += HookUtil.hook(cl, CLS_ADDITIONAL, "onWindowFocusChanged", 1, after = { param ->
            val hasFocus = param.args.getOrNull(0) as? Boolean ?: return@hook
            if (!hasFocus) return@hook
            val root = param.thisObject as? ViewGroup ?: return@hook
            scheduleAttach(root, null)
        })
        // 选中态同步 + 顺带刷新(宿主切 tab 可能重显底栏/气泡,压回去)
        n += HookUtil.hook(cl, CLS_MAIN_FRAGMENT, "onMainTabChanged", 1, after = { param ->
            val idx = (param.args.getOrNull(0) as? Number)?.toInt() ?: return@hook
            mainHandler.post {
                setSelectedFromHost(idx)
                attachedRoot?.let { refreshMounted(it) }
            }
        })
        KuLog.i(TAG, "GlassDock 安装完成,hook 点 $n")
    }

    /** 合并连发触发:同一时刻最多排一个挂载任务。 */
    private fun scheduleAttach(root: ViewGroup, barHint: View?) {
        if (gaveUp.get() && capsule == null) return
        synchronized(this) {
            if (pendingPosted) return
            pendingPosted = true
        }
        mainHandler.post {
            synchronized(this) { pendingPosted = false }
            tryAttach(root, barHint)
        }
    }

    private fun tryAttach(root: ViewGroup, barHint: View?) {
        try {
            if (!Prefs.get(Prefs.KEY_GLASS_DOCK)) return
            // 已挂载且根没变:只做轻量刷新(条目变化/气泡重现/位置跟随),
            // 不计尝试次数,绝不全树重扫挂载流程
            if (capsule != null && attachedRoot === root && capsule?.parent === root) {
                refreshMounted(root)
                return
            }
            if (gaveUp.get()) return
            val now = System.currentTimeMillis()
            if (now - lastAttemptMs < MIN_ATTEMPT_INTERVAL_MS) return
            lastAttemptMs = now
            if (attempts.incrementAndGet() > MAX_ATTEMPTS) {
                gaveUp.set(true)
                warnOnce("胶囊挂载尝试已达上限 $MAX_ATTEMPTS 次,本进程放弃(原底栏保持原样)")
                return
            }
            dumpTreeOnce(root)
            val bar = identifyBottomBar(root, barHint)
            if (bar == null) {
                if (attempts.get() >= MAX_ATTEMPTS) gaveUp.set(true)
                warnOnce("未识别到底栏容器,放弃胶囊(原底栏保持原样)")
                return
            }
            // 换了根/底栏:先恢复旧的再挂新的
            if (capsule != null) restore()
            originalBar = bar
            attachedRoot = root
            val ctx = root.context
            val cap = buildCapsule(ctx)
            val lp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(ctx, FALLBACK_BOTTOM_DP)
            }
            root.addView(cap, lp)
            capsule = cap
            if (!rebuildItems(root)) return // rebuild 失败已 restore
            hideOriginalBar(root, bar)
            playerView = findPlayerView(root)
            attachLayoutListeners(root)
            reposition(root)
            // 隐藏底栏后播放条会下移,等 layout 落定再校准一次(有界,仅一次)
            cap.post { enforceHidden(); reposition(root) }
            cap.postDelayed({ enforceHidden(); reposition(root) }, 600)
            cap.postDelayed({ enforceHidden(); reposition(root) }, 1500)
            KuLog.i(
                TAG,
                "悬浮胶囊已挂载,条目 ${itemViews.size} 个 ${currentLabels}," +
                    "原底栏已隐藏塌陷,播放条=${playerView?.javaClass?.simpleName}"
            )
            KuLog.count("$TAG.attached")
        } catch (t: Throwable) {
            KuLog.e(TAG, "胶囊挂载失败,恢复原底栏", t)
            restore()
            if (attempts.get() >= MAX_ATTEMPTS) gaveUp.set(true)
        }
    }

    /**
     * 已挂载时的轻量刷新(焦点变化/切 tab 触发,次数天然有界):
     * 条目集合变了就重建(仍走内建隐藏过滤),宿主重显的底栏容器/
     * 折扣气泡再压回去,胶囊位置按播放条当前位置校准。
     */
    private fun refreshMounted(root: ViewGroup) {
        try {
            if (capsule == null || attachedRoot !== root) return
            val bar = originalBar ?: return
            val labels = filteredItems(bar).map { it.second }
            if (labels.isNotEmpty() && labels != currentLabels) {
                KuLog.i(TAG, "底栏条目变化 $currentLabels -> $labels,重建胶囊")
                if (!rebuildItems(root)) return
            }
            hideOriginalBar(root, bar)
            if (playerView == null) {
                playerView = findPlayerView(root)
                attachLayoutListeners(root)
            }
            reposition(root)
        } catch (t: Throwable) {
            KuLog.e(TAG, "胶囊刷新异常(保持现状)", t)
        }
    }

    private fun warnOnce(msg: String) {
        if (warnedOnce.compareAndSet(false, true)) KuLog.w(TAG, msg)
    }

    // ---------- 隐藏原底栏 / 白块塌陷 / 折扣气泡 ----------

    /**
     * 隐藏原底栏并塌陷占位:
     * 1. 优先隐藏 bar 的 BottomTabView 祖先容器(GONE 后在父
     *    LinearLayout 里高度塌陷为 0,播放条下移贴底),找不到才
     *    只隐藏 bar 本身——只藏 bar 会留下容器白块(v0.2.1 真机);
     * 2. BottomBackgroundView 背景层高度收至播放条高,消除背景白块
     *    (播放条区域的背景保留,不塌播放条);
     * 3. 折扣气泡一并隐藏(见 hidePromoBubbles)。
     * 幂等:刷新时重复调用只补压宿主重显的部分。
     */
    private fun hideOriginalBar(root: ViewGroup, bar: View) {
        val before = hiddenViews.size
        val container = findAncestor(bar, root) {
            it.javaClass.name.endsWith(".BottomTabView")
        } ?: bar
        hideView(container)
        if (container !== bar) hideView(bar)
        // 防藏错对象:有界扫描树内所有底栏容器一并隐藏(排除播放条子树)。
        // v0.2.1 只藏了识别到的那一个,真机原底栏仍可见——可能识别到
        // 的是未上树的副本,或可见底栏是另一个实例。
        var budget = MAX_SCAN_NODES
        fun walk(v: View, depth: Int) {
            if (budget-- <= 0 || depth > MAX_SCAN_DEPTH + 1) return
            if (v === capsule || isPlayerClass(v.javaClass.name)) return
            val name = v.javaClass.name
            if (name.endsWith(".BottomTabView") || name.endsWith(".BottomMainTabLayout")) {
                hideView(v)
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(root, 0)
        // 条目本身也藏:容器被宿主恢复时条目仍不可见。
        // 胶囊点击转发 performClick 不受 GONE 影响。
        collectTabItems(bar).forEach { hideView(it) }
        if (hiddenViews.size > before) {
            KuLog.i(
                TAG,
                "已隐藏原底栏相关 view ${hiddenViews.size - before} 个: " +
                    hiddenViews.takeLast(hiddenViews.size - before)
                        .joinToString { it.javaClass.simpleName }
            )
        }
        enforceHidden()
        collapseBackground(root)
        hidePromoBubbles(root)
    }

    private fun hideView(v: View) {
        if (v.visibility != View.GONE) v.visibility = View.GONE
        // 双保险:宿主若把 visibility 恢复回来,alpha 0 仍不可见,
        // 再由 layout 回调 enforceHidden 把 GONE 压回去(不占位)
        if (v.alpha != 0f) v.alpha = 0f
        if (!hiddenViews.contains(v)) hiddenViews.add(v)
    }

    /**
     * 维持隐藏:宿主后续布局/切 tab 可能恢复原底栏 visibility
     * (v0.2.1 真机:日志说已隐藏,截图里原底栏透过半透明胶囊
     * 还看得见)。在根 layout 回调与刷新时有界地压回 GONE;
     * 无变化时零操作,不会形成 layout 循环。
     */
    private fun enforceHidden() {
        for (v in hiddenViews) {
            if (v.visibility != View.GONE) v.visibility = View.GONE
            if (v.alpha != 0f) v.alpha = 0f
        }
    }

    /** 在 bar 到 root 的父链上找满足条件的祖先(不含 root 本身)。 */
    private fun findAncestor(bar: View, root: ViewGroup, pred: (View) -> Boolean): View? {
        var p = bar.parent as? View
        while (p != null && p !== root) {
            if (pred(p)) return p
            p = p.parent as? View
        }
        return null
    }

    /**
     * BottomBackgroundView:AdditionalLayout 直属的底栏背景层。
     * 原高度覆盖「播放条+底栏」区域,底栏隐藏后多出的部分就是
     * 白块。把高度收至播放条实际高度(贴底锚定不变),播放条
     * 背景不受影响。找不到播放条时先不动,等 refresh 再收。
     */
    private fun collapseBackground(root: ViewGroup) {
        val bg = bgView ?: findDirectChild(root) {
            it.javaClass.name.endsWith(".BottomBackgroundView")
        } ?: return
        if (bgView == null) {
            bgView = bg
            bgOriginalHeight = bg.layoutParams?.height
                ?: ViewGroup.LayoutParams.WRAP_CONTENT
            bgOriginalGravity = (bg.layoutParams as? FrameLayout.LayoutParams)?.gravity
                ?: Gravity.NO_GRAVITY
        }
        val player = playerView ?: findPlayerView(root) ?: return
        if (playerView == null) playerView = player
        val target = player.height
        if (target <= 0) return
        val lp = bg.layoutParams ?: return
        if (lp.height != target) {
            lp.height = target
            // 贴底锚定:高度收小后仍盖住播放条区域,不悬在上方
            if (lp is FrameLayout.LayoutParams) {
                lp.gravity = (lp.gravity and Gravity.HORIZONTAL_GRAVITY_MASK) or Gravity.BOTTOM
            }
            bg.layoutParams = lp
            KuLog.d(TAG, "BottomBackgroundView 高度收至播放条高 ${target}px(原 $bgOriginalHeight)")
        }
    }

    private fun findDirectChild(root: ViewGroup, pred: (View) -> Boolean): View? {
        for (i in 0 until root.childCount) {
            val c = root.getChildAt(i)
            if (pred(c)) return c
        }
        return null
    }

    /**
     * 隐藏折扣气泡(如「5.5折」,会员 tab 角标/运营浮层,真机上位于
     * 原底栏容器之外,藏底栏藏不掉它)。仅在隐藏会员专区开关开时
     * 执行。有界扫描,严格排除:胶囊自身、播放条子树、原底栏子树。
     * 隐藏对象向上收至「子树内只有这一处文案」的最高祖先,不误伤
     * 同容器里的其它元素。
     */
    private fun hidePromoBubbles(root: ViewGroup) {
        if (!Prefs.get(Prefs.KEY_HIDE_VIP_TAB)) return
        var budget = MAX_SCAN_NODES
        fun walk(v: View, depth: Int) {
            if (budget-- <= 0 || depth > MAX_SCAN_DEPTH + 2) return
            if (v === capsule || v === originalBar) return
            if (isPlayerClass(v.javaClass.name)) return
            if (v is TextView) {
                val text = v.text?.toString()?.trim().orEmpty()
                if (DISCOUNT_REGEX.matches(text)) {
                    var target: View = v
                    var p = v.parent as? ViewGroup
                    while (p != null && p !== root && subtreeTextCount(p) <= 1 &&
                        !containsTabOrPlayer(p)
                    ) {
                        target = p
                        p = p.parent as? ViewGroup
                    }
                    if (target.visibility != View.GONE) {
                        KuLog.i(TAG, "隐藏折扣气泡「$text」(${target.javaClass.simpleName})")
                    }
                    hideView(target)
                    return
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
        }
        walk(root, 0)
    }

    /** 子树内非空 TextView 数量(有界),气泡祖先收拢判定用。 */
    private fun subtreeTextCount(v: View): Int {
        var count = 0
        var budget = 60
        fun walk(x: View, depth: Int) {
            if (budget-- <= 0 || depth > MAX_SCAN_DEPTH) return
            if (x is TextView && !x.text.isNullOrBlank()) count++
            if (x is ViewGroup) for (i in 0 until x.childCount) walk(x.getChildAt(i), depth + 1)
        }
        walk(v, 0)
        return count
    }

    private fun containsTabOrPlayer(v: View): Boolean {
        var budget = 60
        fun walk(x: View, depth: Int): Boolean {
            if (budget-- <= 0 || depth > MAX_SCAN_DEPTH) return false
            val name = x.javaClass.name
            if (name.endsWith("BottomTabItemView") || isPlayerClass(name)) return true
            if (x is ViewGroup) {
                for (i in 0 until x.childCount) if (walk(x.getChildAt(i), depth + 1)) return true
            }
            return false
        }
        return walk(v, 0)
    }

    private fun isPlayerClass(name: String): Boolean =
        name.contains("PlayingBar") || name.contains("CompactPlayingBarView")

    // ---------- 播放条定位 / 胶囊锚点 ----------

    /**
     * 找当前可见的迷你播放条:优先 PlayingBarRootLayout(真机 dump
     * 中 vis=0 的那个),其次 getPlayingBarView() 直达,最后
     * CompactPlayingBarView。只认可见且有高度的候选。
     */
    private fun findPlayerView(root: ViewGroup): View? {
        val candidates = mutableListOf<View>()
        var budget = MAX_SCAN_NODES
        fun walk(v: View, depth: Int) {
            if (budget-- <= 0 || depth > MAX_SCAN_DEPTH) return
            val name = v.javaClass.name
            if (name.endsWith(".PlayingBarRootLayout") ||
                name.endsWith(".CompactPlayingBarView")
            ) {
                candidates.add(v)
                return // 不进播放条子树
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(root, 0)
        (HookUtil.call(root, "getPlayingBarView") as? View)?.let { candidates.add(it) }
        return candidates.firstOrNull { it.visibility == View.VISIBLE && it.height > 0 }
            ?: candidates.firstOrNull { it.visibility == View.VISIBLE }
    }

    /**
     * 胶囊锚点:bottomMargin = 播放条顶部到根底部的距离 + 间距,
     * 即胶囊底边悬在播放条上方 GAP 处。播放条隐藏/高度变化时由
     * layout 监听跟随;找不到播放条退回固定小边距。
     */
    private fun reposition(root: ViewGroup) {
        val cap = capsule ?: return
        val lp = cap.layoutParams as? FrameLayout.LayoutParams ?: return
        val player = playerView?.takeIf { it.visibility == View.VISIBLE && it.height > 0 }
        val margin = if (player != null && root.height > 0) {
            val playerTopInRoot = topInRoot(player, root)
            if (playerTopInRoot in 0..root.height) {
                (root.height - playerTopInRoot) + dp(root.context, GAP_ABOVE_PLAYER_DP)
            } else {
                player.height + dp(root.context, GAP_ABOVE_PLAYER_DP)
            }
        } else if (player != null) {
            player.height + dp(root.context, GAP_ABOVE_PLAYER_DP)
        } else {
            dp(root.context, FALLBACK_BOTTOM_DP)
        }
        if (kotlin.math.abs(lp.bottomMargin - margin) > 1) {
            lp.bottomMargin = margin
            cap.layoutParams = lp
            KuLog.d(TAG, "胶囊锚点 bottomMargin=${margin}px(播放条高=${player?.height})")
        }
        // 背景层高度随播放条走(播放条高度可能晚于挂载才定下来)
        collapseBackground(root)
    }

    /** view 顶部在 root 坐标系中的 y(沿父链累加 top,断链用屏幕坐标兜底)。 */
    private fun topInRoot(v: View, root: ViewGroup): Int {
        var y = v.top
        var p = v.parent as? View
        while (p != null && p !== root) {
            y += p.top
            p = p.parent as? View
        }
        if (p === root) return y
        val locV = IntArray(2)
        val locR = IntArray(2)
        v.getLocationOnScreen(locV)
        root.getLocationOnScreen(locR)
        return locV[1] - locR[1]
    }

    /**
     * 给播放条和根挂 layout 监听:播放条出现/隐藏/变高、根尺寸
     * 变化时校准胶囊锚点。监听只挂在两个具体 view 上,次数有界,
     * 不是 hook,不影响其它 view。restore 时摘除。
     */
    private fun attachLayoutListeners(root: ViewGroup) {
        var listener = layoutListener
        if (listener == null) {
            listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (capsule != null && attachedRoot === root) {
                    enforceHidden()
                    reposition(root)
                }
            }
            layoutListener = listener
            root.addOnLayoutChangeListener(listener)
        }
        // 播放条可能晚于挂载才找到,找到后补挂监听(只挂一次)
        val player = playerView
        if (player != null && listenerPlayer !== player) {
            listenerPlayer?.removeOnLayoutChangeListener(listener)
            player.addOnLayoutChangeListener(listener)
            listenerPlayer = player
        }
    }

    // ---------- 底栏识别(与 v0.2.1 一致) ----------

    /**
     * 识别底栏容器,优先级:
     * 1. setMainBottomBarRoot 的参数(宿主亲手给的);
     * 2. AdditionalLayout.getMainBottomBarView() 直达;
     * 3. 有界兜底扫描(深度/节点上限内找含 BottomTabItemView 直接子级、
     *    且不含迷你播放条的容器)。
     * 候选必须通过校验:不是播放条、子树(有界)内含 tab item。
     */
    private fun identifyBottomBar(root: ViewGroup, barHint: View?): View? {
        val player = HookUtil.call(root, "getPlayingBarView") as? View
        val candidates = listOfNotNull(
            barHint,
            HookUtil.call(root, "getMainBottomBarView") as? View
        )
        for (c in candidates) {
            // 必须真在 root 树内:藏一个未上树的副本等于没藏(v0.2.1 真机)
            if (c !== root && c !== player && isDescendantOf(c, root) && isBottomBar(c)) return c
        }
        return scanForBottomBar(root, player)
    }

    private fun isDescendantOf(v: View, root: ViewGroup): Boolean {
        var p = v.parent as? View
        while (p != null) {
            if (p === root) return true
            p = p.parent as? View
        }
        return false
    }

    /** 候选校验:自身不是播放条,且有界子树内含 BottomTabItemView。 */
    private fun isBottomBar(v: View): Boolean {
        if (v.javaClass.name.contains("CompactPlayingBarView")) return false
        if (v.javaClass.name.endsWith("BottomTabItemView")) return false
        return containsTabItem(v, 0, intArrayOf(MAX_SCAN_NODES))
    }

    /** 有界查找:深度和节点预算双上限,单次调用最多访问 MAX_SCAN_NODES 个节点。 */
    private fun containsTabItem(v: View, depth: Int, budget: IntArray): Boolean {
        if (budget[0]-- <= 0 || depth > MAX_SCAN_DEPTH) return false
        if (v.javaClass.name.endsWith("BottomTabItemView")) return true
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                if (containsTabItem(v.getChildAt(i), depth + 1, budget)) return true
            }
        }
        return false
    }

    /** 兜底扫描:单遍有界遍历,不做每节点子树重扫(旧版 O(n²) 是卡死元凶之一)。 */
    private fun scanForBottomBar(root: ViewGroup, player: View?): View? {
        var best: View? = null
        var bestDepth = -1
        var budget = MAX_SCAN_NODES
        fun walk(v: View, depth: Int) {
            if (budget-- <= 0 || depth > MAX_SCAN_DEPTH) return
            if (v !is ViewGroup || v === player) return
            if (v.javaClass.name.contains("CompactPlayingBarView")) return
            if (v !== root && depth > bestDepth) {
                val directTab = (0 until v.childCount).any {
                    v.getChildAt(it).javaClass.name.endsWith("BottomTabItemView")
                }
                if (directTab) {
                    best = v
                    bestDepth = depth
                }
            }
            for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(root, 0)
        return best
    }

    private fun collectTabItems(bar: View): List<View> {
        val out = mutableListOf<View>()
        var budget = MAX_SCAN_NODES
        fun walk(v: View, depth: Int) {
            if (budget-- <= 0 || depth > MAX_SCAN_DEPTH) return
            if (v.javaClass.name.endsWith("BottomTabItemView")) {
                out.add(v)
                return
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(bar, 0)
        return out.filter { it.visibility == View.VISIBLE || hiddenViews.contains(it) }
    }

    // ---------- 胶囊构建 / 内建隐藏过滤 ----------

    /**
     * 该条目是否被隐藏开关命中:类名直达(VipTab/ShortPlay 的
     * BottomTabItemView 子类)+ 文案兜底,与 BottomTabHook 同一份
     * 开关。内建在胶囊构建里,不依赖配置层过滤的时序。
     */
    private fun isHiddenTab(item: View, label: String?): Boolean {
        val name = item.javaClass.name
        if (Prefs.get(Prefs.KEY_HIDE_VIP_TAB) &&
            (name.contains("VipTabBottomTabItemView") ||
                (label != null && label.contains("会员")))
        ) return true
        if (Prefs.get(Prefs.KEY_HIDE_SHORTPLAY_TAB) &&
            (name.contains("ShortPlayBottomTabItemView") ||
                label == "视频" || (label != null && label.contains("短剧")))
        ) return true
        return false
    }

    /** 过滤后的胶囊条目:(原条目 view, 文案, 原下标)。 */
    private fun filteredItems(bar: View): List<Triple<View, String, Int>> {
        return collectTabItems(bar).mapIndexedNotNull { index, item ->
            val label = findLabel(item)
            if (isHiddenTab(item, label)) {
                KuLog.d(TAG, "胶囊过滤隐藏条目 ${item.javaClass.simpleName} label=$label")
                null
            } else {
                Triple(item, label ?: "Tab${index + 1}", index)
            }
        }
    }

    private fun buildCapsule(ctx: Context): LinearLayout {
        val cap = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            tag = CAPSULE_TAG
            val padH = dp(ctx, 10)
            val padV = dp(ctx, 8)
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(ctx, 28).toFloat()
                // 毛玻璃近似:半透明白 + 高光描边(动态模糊第二期)
                setColor(Color.argb(165, 248, 248, 250))
                setStroke(dp(ctx, 1), Color.argb(110, 255, 255, 255))
            }
            elevation = dp(ctx, 10).toFloat()
        }
        return cap
    }

    /** 返回是否成功;失败已 restore,调用方不要再隐藏原底栏。 */
    private fun rebuildItems(root: ViewGroup): Boolean {
        val cap = capsule ?: return false
        val bar = originalBar ?: return false
        val items = filteredItems(bar)
        if (items.isEmpty()) {
            warnOnce("胶囊条目为空(过滤后),恢复原底栏")
            restore()
            if (attempts.get() >= MAX_ATTEMPTS) gaveUp.set(true)
            return false
        }
        itemViews = items.map { it.first }
        itemOriginalIndices = items.map { it.third }
        currentLabels = items.map { it.second }
        cap.removeAllViews()
        val ctx = root.context
        items.forEachIndexed { pos, (item, label, _) ->
            val tv = TextView(ctx).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(ctx, 14), dp(ctx, 7), dp(ctx, 14), dp(ctx, 7))
                setOnClickListener {
                    try {
                        item.performClick()
                        setSelectedCapsulePos(pos)
                        KuLog.count("$TAG.click")
                    } catch (t: Throwable) {
                        KuLog.e(TAG, "胶囊点击转发失败 label=$label", t)
                    }
                }
            }
            cap.addView(tv)
        }
        setSelectedCapsulePos(selectedCapsulePos.coerceIn(0, items.size - 1))
        return true
    }

    /**
     * 条目文案:收集子树内全部非空文本,优先非角标文案
     * (折扣气泡/纯数字红点不算标题),避免把「5.5折」当 tab 名。
     */
    private fun findLabel(item: View): String? {
        val texts = mutableListOf<String>()
        var budget = 60
        fun walk(v: View, depth: Int) {
            if (budget-- <= 0 || depth > MAX_SCAN_DEPTH) return
            if (v is TextView) {
                val t = v.text?.toString()?.trim().orEmpty()
                if (t.isNotEmpty()) texts.add(t)
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(item, 0)
        return texts.firstOrNull { !DISCOUNT_REGEX.matches(it) && !it.all { c -> c.isDigit() } }
            ?: texts.firstOrNull()
    }

    /** 宿主 tab 索引 -> 胶囊位置(经原下标映射;隐藏 tab 无高亮)。 */
    private fun setSelectedFromHost(hostIndex: Int) {
        val pos = itemOriginalIndices.indexOf(hostIndex)
        if (pos < 0) {
            KuLog.d(TAG, "onMainTabChanged 索引 $hostIndex 不在胶囊条目 $itemOriginalIndices,忽略")
            return
        }
        setSelectedCapsulePos(pos)
    }

    private fun setSelectedCapsulePos(pos: Int) {
        val cap = capsule ?: return
        if (pos < 0 || pos >= cap.childCount) return
        selectedCapsulePos = pos
        for (i in 0 until cap.childCount) {
            val tv = cap.getChildAt(i) as? TextView ?: continue
            if (i == pos) {
                tv.setTextColor(Color.rgb(0, 122, 255))
                tv.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(tv.context, 18).toFloat()
                    setColor(Color.argb(70, 0, 122, 255))
                }
            } else {
                tv.setTextColor(Color.rgb(60, 60, 67))
                tv.background = null
            }
        }
    }

    private fun restore() {
        try {
            layoutListener?.let { l ->
                attachedRoot?.removeOnLayoutChangeListener(l)
                listenerPlayer?.removeOnLayoutChangeListener(l)
            }
            // 还原被隐藏的底栏容器/气泡与背景层高度
            hiddenViews.forEach {
                it.visibility = View.VISIBLE
                it.alpha = 1f
            }
            bgView?.let { bg ->
                bg.layoutParams?.let { lp ->
                    lp.height = bgOriginalHeight
                    if (lp is FrameLayout.LayoutParams) lp.gravity = bgOriginalGravity
                    bg.layoutParams = lp
                }
            }
            (capsule?.parent as? ViewGroup)?.removeView(capsule)
        } catch (t: Throwable) {
            KuLog.e(TAG, "恢复原底栏异常", t)
        }
        hiddenViews.clear()
        bgView = null
        playerView = null
        layoutListener = null
        listenerPlayer = null
        capsule = null
        originalBar = null
        attachedRoot = null
        itemViews = emptyList()
        itemOriginalIndices = emptyList()
        currentLabels = emptyList()
    }

    /**
     * 运行时 dump 子 view 结构供对照定位:仅 DEBUG 开时、每进程最多一次、
     * 最多 MAX_DUMP_LINES 行,含尺寸/位置(白块类问题靠它定位)。
     * 正常模式零输出。
     */
    private fun dumpTreeOnce(root: View) {
        if (!Prefs.get(Prefs.KEY_LOG_DEBUG)) return
        if (!dumpedOnce.compareAndSet(false, true)) return
        var lines = 0
        fun walk(v: View, depth: Int) {
            if (lines >= MAX_DUMP_LINES || depth > 3) return
            lines++
            KuLog.d(
                TAG,
                "  ".repeat(depth) + v.javaClass.name + " vis=" + v.visibility +
                    " h=" + v.height + " top=" + v.top +
                    " lpH=" + (v.layoutParams?.height ?: -999)
            )
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
        }
        walk(root, 0)
        KuLog.d(TAG, "视图树 dump 结束(限 $MAX_DUMP_LINES 行,每进程一次)")
    }

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density + 0.5f).toInt()
}
