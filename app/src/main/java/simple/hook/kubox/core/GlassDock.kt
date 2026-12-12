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
 * 定位依据(recon,酷狗 20.9.4):
 * - com.kugou.android.app.additionalui.AdditionalLayout(FrameLayout):
 *   同时装底栏与 CompactPlayingBarView 迷你播放条;自带
 *   getMainBottomBarView()/getPlayingBarView()/setMainBottomBarRoot(View),
 *   类名直达,不需要全树启发式扫描;
 * - 底栏 item 类名以 BottomTabItemView 结尾,迷你播放条类名含
 *   CompactPlayingBarView——识别时严格区分,绝不误伤播放条;
 * - XTingMainFragment.onMainTabChanged(I) 同步选中态。
 *
 * v0.2.1 紧急修复(v0.2.0 真机闪退/卡死):
 * 旧版 hook AdditionalLayout.onAttachedToWindow,但该类并未声明此方法,
 * HookUtil 爬层级爬到了 android.view.View 并 hook 了它——全进程每个
 * View attach 都触发一次全树 dump + O(n²) 扫描 + 警告日志,主线程被
 * 拖死。现在:
 * 1. HookUtil 已禁止爬进框架类找方法(见 HookUtil.findMethods);
 * 2. 本功能只 hook AdditionalLayout 自行声明的方法
 *    (setMainBottomBarRoot / onWindowFocusChanged),触发次数天然有界;
 * 3. 开关关时根本不装 hook;挂载尝试全进程最多 MAX_ATTEMPTS 次,
 *    失败安静放弃,警告只打一次;
 * 4. 识别优先 getMainBottomBarView() 直达,兜底扫描有深度/节点上限;
 * 5. 视图树 dump 仅 DEBUG 且限行数、每进程最多一次。
 *
 * 做法(镜像法):原底栏容器 GONE,模块自绘悬浮胶囊覆盖在
 * AdditionalLayout 底部,条目文案从原 item 的 TextView 复制,点击转发
 * 原 item.performClick()。毛玻璃 = 半透明底 + 高光描边 + 圆角 + 阴影近似;
 * 动态背景模糊/折射留第二期。任何一步失败都恢复原底栏(fail-soft 底线:
 * 识别不到就安静放弃,绝不影响酷狗正常使用)。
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

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var capsule: LinearLayout? = null
    @Volatile private var originalBar: View? = null
    @Volatile private var attachedRoot: ViewGroup? = null
    @Volatile private var itemViews: List<View> = emptyList()
    @Volatile private var selectedIndex: Int = 0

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
        // 选中态同步(索引为近似映射,点击时也会本地更新)
        n += HookUtil.hook(cl, CLS_MAIN_FRAGMENT, "onMainTabChanged", 1, after = { param ->
            val idx = (param.args.getOrNull(0) as? Number)?.toInt() ?: return@hook
            mainHandler.post { setSelected(idx, fromHost = true) }
        })
        KuLog.i(TAG, "GlassDock 安装完成,hook 点 $n")
    }

    /** 合并连发触发:同一时刻最多排一个挂载任务。 */
    private fun scheduleAttach(root: ViewGroup, barHint: View?) {
        if (gaveUp.get()) return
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
            // 已挂载且根没变:什么都不做(绝不重扫)
            if (capsule != null && attachedRoot === root && capsule?.parent === root) return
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
                bottomMargin = dp(ctx, 14)
            }
            root.addView(cap, lp)
            capsule = cap
            if (!rebuildItems(root)) return // rebuild 失败已 restore
            bar.visibility = View.GONE
            KuLog.i(TAG, "悬浮胶囊已挂载,条目 ${itemViews.size} 个,原底栏已隐藏")
            KuLog.count("$TAG.attached")
        } catch (t: Throwable) {
            KuLog.e(TAG, "胶囊挂载失败,恢复原底栏", t)
            restore()
            if (attempts.get() >= MAX_ATTEMPTS) gaveUp.set(true)
        }
    }

    private fun warnOnce(msg: String) {
        if (warnedOnce.compareAndSet(false, true)) KuLog.w(TAG, msg)
    }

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
            if (c !== root && c !== player && isBottomBar(c)) return c
        }
        return scanForBottomBar(root, player)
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
        return out.filter { it.visibility == View.VISIBLE }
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
        val items = collectTabItems(bar)
        if (items.isEmpty()) {
            warnOnce("底栏条目为空,恢复原底栏")
            restore()
            if (attempts.get() >= MAX_ATTEMPTS) gaveUp.set(true)
            return false
        }
        itemViews = items
        cap.removeAllViews()
        val ctx = root.context
        items.forEachIndexed { index, item ->
            val label = findLabel(item, 0) ?: "Tab${index + 1}"
            val tv = TextView(ctx).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(ctx, 14), dp(ctx, 7), dp(ctx, 14), dp(ctx, 7))
                setOnClickListener {
                    try {
                        item.performClick()
                        setSelected(index, fromHost = false)
                        KuLog.count("$TAG.click")
                    } catch (t: Throwable) {
                        KuLog.e(TAG, "胶囊点击转发失败 label=$label", t)
                    }
                }
            }
            cap.addView(tv)
        }
        setSelected(selectedIndex, fromHost = false)
        return true
    }

    private fun findLabel(item: View, depth: Int): String? {
        if (depth > MAX_SCAN_DEPTH) return null
        if (item is TextView && item.text.isNotBlank()) return item.text.toString()
        if (item is ViewGroup) {
            for (i in 0 until item.childCount) {
                val s = findLabel(item.getChildAt(i), depth + 1)
                if (!s.isNullOrBlank()) return s
            }
        }
        return null
    }

    private fun setSelected(index: Int, fromHost: Boolean) {
        val cap = capsule ?: return
        if (index < 0 || index >= cap.childCount) {
            if (fromHost) KuLog.d(TAG, "onMainTabChanged 索引 $index 超出胶囊条目 ${cap.childCount},忽略")
            return
        }
        selectedIndex = index
        for (i in 0 until cap.childCount) {
            val tv = cap.getChildAt(i) as? TextView ?: continue
            if (i == index) {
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
            originalBar?.visibility = View.VISIBLE
            (capsule?.parent as? ViewGroup)?.removeView(capsule)
        } catch (t: Throwable) {
            KuLog.e(TAG, "恢复原底栏异常", t)
        }
        capsule = null
        originalBar = null
        attachedRoot = null
        itemViews = emptyList()
    }

    /**
     * 运行时 dump 子 view 结构供对照定位:仅 DEBUG 开时、每进程最多一次、
     * 最多 MAX_DUMP_LINES 行。正常模式零输出。
     */
    private fun dumpTreeOnce(root: View) {
        if (!Prefs.get(Prefs.KEY_LOG_DEBUG)) return
        if (!dumpedOnce.compareAndSet(false, true)) return
        var lines = 0
        fun walk(v: View, depth: Int) {
            if (lines >= MAX_DUMP_LINES || depth > 3) return
            lines++
            KuLog.d(TAG, "  ".repeat(depth) + v.javaClass.name + " vis=" + v.visibility)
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
