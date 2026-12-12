package simple.hook.kubox.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView

/**
 * 功能:隐藏首页顶部 tab 栏(刷歌/推荐/乐库/AI唱/福利…那一栏)。
 * v0.2.4 用户新增需求,独立开关 KEY_HIDE_TOP_TAB,默认开。
 *
 * 定位依据(侦察产物 ~/workspace/kugou-mod/all_classes.txt,20.9.4):
 * v0.2.4 用的候选类名 KGTingMainSwipeTabView/KGXRecSwipeTabViewGroup
 * 在类名表里根本不存在,且真机文案扫描零命中——顶部栏应是
 * com.kugou.android.app.tabting.KG12DynamicSwipeTabView(Group)
 * 自定义绘制,文案不是 TextView。v0.2.5 改为:decor 全树 BFS
 * 有界扫描(浅层优先,防 DFS 被内容区深树耗尽预算;顶部区域外
 * 子树剪枝),类名直达候选优先,文案(TextView/contentDescription)
 * 定位兜底;仍失败且 DEBUG 开时 dump 顶部区域 view 树一次。
 * 藏后有限上收(高度上限把关,绝不误伤搜索框与下方内容)。
 *
 * 触发有界:只借 AdditionalLayout 自行声明的 onWindowFocusChanged 与
 * XTingMainFragment.onMainTabChanged 两个既有触发点(与 GlassDock
 * 同款,HookUtil 不爬框架类);扫描带节点/深度预算与最小间隔,
 * 已藏且仍在树内时只做 enforceHidden 零扫描。开关关:启动时零 hook;
 * 运行中关掉则下一次触发恢复显示。fail-soft:定位不到安静放弃。
 *
 * v0.2.6 真机反馈修复(v0.2.5 顶栏仍在):日志显示隐藏动作在进
 * 首页约 50 秒后、切 tab 时才触发(焦点变化启动时没等到),且只
 * 藏了上收后的单个容器 TingMainSwipeTabScrollContainer。本版:
 * 1. 新增 setMainBottomBarRoot 早期触发点(与 GlassDock 同款,
 *    进首页约 1 秒即触发),触发后 0.5/1.5/3s 有界重试;
 * 2. 候选本体(KGTingMainSwipeTabView 等)+ 上收容器 + 顶部区域
 *    内其它同类可见容器一并藏,不赌单层;
 * 3. 隐藏后 0.6/2s 校验复扫:仍有可见候选就补藏,日志记录
 *    隐藏前后 visibility/bounds,确认藏对层。
 *
 * v0.2.7 真机反馈修复(顶栏藏了但留大白空带+侧边两坨灰):
 * topdump 结构:TingMainLayout 下头部容器 KGUIRelativeLayout
 * y=0 h=255(状态栏 120+顶栏 135),搜索框 y=255,内容
 * y=393。顶栏本体 GONE 后头部容器没塌,白空带即它。本版:
 * 1. 头部容器高度收至 120(只留状态栏区),同行侧边栏按钮/
 *    汉堡图标一并藏,clipChildren 防溢出绘制;
 * 2. 布局落定后校验搜索框 y:仍在原位(绝对定位没自动补位)
 *    则搜索容器 translationY 上移顶栏高、内容 RecyclerView
 *    顶部 padding 减顶栏高,搜索+内容整体补位到顶部;
 * 3. 侧边灰条排查:topdump 有 MaskView w=1320(超屏宽 1080)
 *    与「关闭侧边栏」View w=1200,疑似侧边栏遮罩露灰边。
 *    主 tab 页把其 alpha 收至 0(只动 alpha 不动 visibility,
 *    只收一次;侧边栏打开时宿主重置 alpha 不受影响,打开
 *    功能不破坏),日志记录 bounds/alpha 供确认。
 * 全部原值存档,restore 还原;调整只做一次,幂等有界。
 */
object TopTabHook {

    private const val TAG = "TopTab"
    private const val CLS_ADDITIONAL = "com.kugou.android.app.additionalui.AdditionalLayout"
    private const val CLS_MAIN_FRAGMENT = "com.kugou.android.app.tabting.XTingMainFragment"

    /** 顶部栏文案(真机截图:刷歌/推荐/乐库/AI唱/福利/乐…)。 */
    private val TOP_LABELS = setOf("刷歌", "推荐", "乐库", "AI唱", "福利")
    /** 候选容器类名(侦察类名表实查):Group 优先于 View 本体。 */
    private val CANDIDATE_CLASSES = listOf(
        "KG12DynamicSwipeTabViewGroup",
        "KG12DynamicSwipeTabView",
        "KGXRecSwipeTabViewGroup",
        "KGTingMainSwipeTabView"
    )
    /** 扫描预算:BFS 浅层优先 + 顶部区域剪枝,给足但有界。 */
    private const val MAX_SCAN_NODES = 8000
    private const val MAX_SCAN_DEPTH = 20
    /** 两次扫描最小间隔,防焦点/切 tab 连发。 */
    private const val MIN_SCAN_INTERVAL_MS = 2_000L
    /** 顶部栏高度上限(dp):超过必是误定位(把内容区算进来了),放弃。 */
    private const val MAX_BAR_HEIGHT_DP = 110
    /** 上收祖先时允许比共同祖先多出的高度(dp)。 */
    private const val CLIMB_SLACK_DP = 28
    /** 文案必须落在屏幕上方区域(占根高比例),防误伤下方同名文案。 */
    private const val TOP_ZONE_RATIO = 0.28f

    private val mainHandler = Handler(Looper.getMainLooper())
    /** 已隐藏的顶栏相关 view(候选本体+上收容器+同类容器),逐一 enforce。 */
    private val hiddenBars = mutableListOf<View>()
    /** 内容补位调整过的 view 及原 topMargin,restore 还原。 */
    private val adjustedContent = mutableListOf<Pair<View, Int>>()
    @Volatile private var collapseChecked = false
    @Volatile private var lastScanMs = 0L
    @Volatile private var pendingPosted = false
    @Volatile private var retryScheduled = false
    @Volatile private var verifyRounds = 0
    @Volatile private var loggedFound = false
    @Volatile private var dumpedTopOnce = false
    /** 头部容器原 lp 高度,restore 还原(v0.2.7)。 */
    private val adjustedHeights = mutableListOf<Pair<View, Int>>()
    /** 补位 translationY 原值,restore 还原。 */
    private val adjustedTranslations = mutableListOf<Pair<View, Float>>()
    /** 内容 RecyclerView 原顶部 padding,restore 还原。 */
    private val adjustedPaddings = mutableListOf<Pair<View, Int>>()
    /** 侧边栏遮罩原 alpha,restore 还原。 */
    private val savedMaskAlphas = mutableListOf<Pair<View, Float>>()
    @Volatile private var headerCollapsed = false
    @Volatile private var contentShifted = false
    @Volatile private var maskTamed = false

    fun install(cl: ClassLoader) {
        // 开关关:一个 hook 都不装,零开销(改开关需重启酷狗才装 hook;
        // 已装 hook 时运行中关掉,下一次触发会恢复显示,见 onTrigger)
        if (!Prefs.get(Prefs.KEY_HIDE_TOP_TAB)) {
            KuLog.i(TAG, "隐藏顶部 tab 栏未开启,不装 hook")
            return
        }
        var n = 0
        // 早期触发点(v0.2.6):与 GlassDock 同款,进首页约 1 秒即触发;
        // v0.2.5 只等焦点变化/切 tab,真机上等了约 50 秒才藏
        n += HookUtil.hook(cl, CLS_ADDITIONAL, "setMainBottomBarRoot", 1, after = { param ->
            val root = param.thisObject as? View ?: return@hook
            schedule(root)
            scheduleRetries(root)
        })
        n += HookUtil.hook(cl, CLS_ADDITIONAL, "onWindowFocusChanged", 1, after = { param ->
            val hasFocus = param.args.getOrNull(0) as? Boolean ?: return@hook
            if (!hasFocus) return@hook
            val root = param.thisObject as? View ?: return@hook
            schedule(root)
            scheduleRetries(root)
        })
        n += HookUtil.hook(cl, CLS_MAIN_FRAGMENT, "onMainTabChanged", 1, after = {
            val root = attachedDecor ?: return@hook
            schedule(root)
            scheduleRetries(root)
        })
        KuLog.i(TAG, "TopTabHook 安装完成,hook 点 $n")
    }

    /** 最近一次触发拿到的 decor 根,切 tab 时复用(无 root 参数可用)。 */
    @Volatile private var attachedDecor: View? = null

    private fun schedule(from: View) {
        synchronized(this) {
            if (pendingPosted) return
            pendingPosted = true
        }
        mainHandler.post {
            synchronized(this) { pendingPosted = false }
            onTrigger(from)
        }
    }

    /**
     * 早期有界重试(v0.2.6):进首页时顶栏可能还没 layout 好
     * (高度为 0 被候选校验过滤),0.5/1.5/3s 各补扫一次;
     * 已藏成功后重试退化为 enforce+校验,不再全扫。只排一轮。
     */
    private fun scheduleRetries(from: View) {
        synchronized(this) {
            if (retryScheduled) return
            retryScheduled = true
        }
        for (delay in longArrayOf(500, 1_500, 3_000)) {
            mainHandler.postDelayed({ onTrigger(from, bypassInterval = true) }, delay)
        }
        mainHandler.postDelayed({ synchronized(this) { retryScheduled = false } }, 3_500)
    }

    private fun onTrigger(from: View, bypassInterval: Boolean = false) {
        try {
            val decor = from.rootView ?: from
            attachedDecor = decor
            if (!Prefs.get(Prefs.KEY_HIDE_TOP_TAB)) {
                restore()
                return
            }
            if (hiddenBars.isNotEmpty() && hiddenBars.any { isInTree(it, decor) }) {
                // 已藏且还在树内:只压回 GONE,零扫描(校验复扫另行有界触发)
                hiddenBars.forEach { enforceHidden(it) }
                // 头部塌陷/遮罩收起若还没做成(等 layout),在此补做,幂等
                collapseHeader(decor)
                tameSideMask(decor)
                return
            }
            val now = System.currentTimeMillis()
            if (!bypassInterval && now - lastScanMs < MIN_SCAN_INTERVAL_MS) return
            lastScanMs = now
            val found = locateTopBars(decor)
            if (found.isEmpty()) return
            hideBars(found, decor)
            KuLog.count("$TAG.hidden")
            scheduleVerify(decor)
        } catch (t: Throwable) {
            KuLog.e(TAG, "顶部栏隐藏异常(保持现状)", t)
        }
    }

    /** 隐藏一组顶栏 view 并记录隐藏前后 visibility/bounds,确认藏对层。 */
    private fun hideBars(bars: List<View>, decor: View) {
        val loc = IntArray(2)
        for (bar in bars) {
            if (hiddenBars.contains(bar)) {
                enforceHidden(bar)
                continue
            }
            bar.getLocationInWindow(loc)
            KuLog.i(
                TAG,
                "隐藏顶部栏 ${bar.javaClass.name} vis=${bar.visibility} " +
                    "x=${loc[0]} y=${loc[1]} w=${bar.width} h=${bar.height}"
            )
            hiddenBars.add(bar)
            enforceHidden(bar)
        }
        if (!loggedFound) {
            loggedFound = true
            KuLog.i(TAG, "已隐藏顶部 tab 栏 ${hiddenBars.size} 个 view")
        }
        // 隐藏后校验:等 layout 落定看目标是否真不可见
        mainHandler.postDelayed({
            for (bar in hiddenBars) {
                bar.getLocationInWindow(loc)
                KuLog.d(
                    TAG,
                    "顶栏校验 ${bar.javaClass.simpleName} vis=${bar.visibility} " +
                        "shown=${bar.isShown} y=${loc[1]} h=${bar.height}"
                )
            }
            collapseHeader(decor)
            tameSideMask(decor)
        }, 300)
    }

    /**
     * 头部容器塌陷(v0.2.7):顶栏本体 GONE 后,装它的头部容器
     * (真机 KGUIRelativeLayout y=0 h=255=状态栏 120+顶栏 135)
     * 没塌,留下一大片白空带。本版把头部高度收至 h-顶栏高
     * (只留状态栏区),同行侧边栏按钮/汉堡图标一并藏,clip
     * 防子 view 溢出绘制。只调一次、原值存档 restore 还原。
     * 布局落定后校验搜索框位置,没自动补位再手动上移内容。
     */
    private fun collapseHeader(decor: View) {
        if (headerCollapsed || hiddenBars.isEmpty()) return
        try {
            val barH = hiddenBars.maxOfOrNull { it.height }?.takeIf { it > 0 }
                ?: return
            // 找头部容器:hiddenBar 父链上高度约 状态栏+顶栏、
            // 贴顶、近全宽的祖先(真机 h=255,顶栏 h=135)
            var header: View? = null
            val loc = IntArray(2)
            for (bar in hiddenBars) {
                var p = bar.parent as? View
                while (p != null && p !== decor) {
                    p.getLocationInWindow(loc)
                    if (p.height in (barH + 60)..(barH + 220) &&
                        loc[1] <= 20 &&
                        (decor.width <= 0 || p.width >= decor.width * 9 / 10)
                    ) {
                        if (header == null || p.height < header.height) header = p
                        break
                    }
                    p = p.parent as? View
                }
            }
            val head = header ?: run {
                KuLog.d(TAG, "顶栏补位:未找到头部容器,跳过塌陷")
                headerCollapsed = true
                return
            }
            // 同行残留(侧边栏按钮/汉堡图标):头部内位于顶栏行
            // (y>=头部高-顶栏高-10)、高度在栏量级的可见子 view
            // 一并藏,不留悬空图标;含搜索框的容器绝不藏
            val rowTop = head.height - barH - 10
            val rowViews = mutableListOf<View>()
            fun collect(v: View, depth: Int) {
                if (depth > 3 || rowViews.size > 12) return
                if (v !== head && v.visibility == View.VISIBLE &&
                    !hiddenBars.contains(v)
                ) {
                    v.getLocationInWindow(loc)
                    if (loc[1] >= rowTop && v.height in 20..(barH + 40) &&
                        !containsSearchHint(v)
                    ) {
                        rowViews.add(v)
                        return
                    }
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) collect(v.getChildAt(i), depth + 1)
                }
            }
            collect(head, 0)
            for (v in rowViews) {
                KuLog.i(
                    TAG,
                    "隐藏顶栏同行残留 ${v.javaClass.simpleName} " +
                        "w=${v.width} h=${v.height}"
                )
                hiddenBars.add(v)
                enforceHidden(v)
            }
            if (head is ViewGroup) head.clipChildren = true
            val lp = head.layoutParams
            val target = (head.height - barH).coerceAtLeast(0)
            if (lp != null && lp.height != target) {
                adjustedHeights.add(head to lp.height)
                lp.height = target
                head.layoutParams = lp
                head.requestLayout()
                (head.parent as? View)?.requestLayout()
                KuLog.i(
                    TAG,
                    "顶栏补位:头部容器 ${head.javaClass.simpleName} " +
                        "高度收至 ${target}px(原 ${target + barH}px)"
                )
            }
            headerCollapsed = true
            // 布局落定后校验搜索框是否已补位到顶部
            mainHandler.postDelayed({ shiftContentUpIfNeeded(decor, barH) }, 350)
        } catch (t: Throwable) {
            KuLog.e(TAG, "顶栏头部塌陷异常(保持现状)", t)
            headerCollapsed = true
        }
    }

    /**
     * 内容补位校验(v0.2.7):头部塌陷后若搜索框仍在原 y
     * (真机原 y=292,补位后应约 157),说明是绝对定位没自动
     * 上移,手动:搜索容器 translationY 上移顶栏高,内容
     * RecyclerView 顶部 padding 减顶栏高(内容随之上移且
     * 底部仍填满)。只做一次,原值存档 restore 还原。
     */
    private fun shiftContentUpIfNeeded(decor: View, barH: Int) {
        if (contentShifted) return
        try {
            val hint = findSearchHintView(decor) ?: run {
                contentShifted = true
                return
            }
            val loc = IntArray(2)
            hint.getLocationInWindow(loc)
            // 补位成功时搜索提示 y 约 状态栏120+框内偏移37=157;
            // 仍 >210 说明空带还在(v0.2.6 阈值太宽误判已上移)
            if (loc[1] <= 210) {
                KuLog.d(TAG, "顶栏补位:搜索框已到顶部 y=${loc[1]},无需手动上移")
                contentShifted = true
                return
            }
            // 搜索容器:KG11SearcherView 的祖先中直接挂在
            // TingMainLayout 下的那层,translationY 上移
            val searcher = findViewByClass(decor, "KG11SearcherView") ?: hint
            var container: View = searcher
            var p = searcher.parent as? View
            while (p != null && p !== decor &&
                p.javaClass.simpleName != "TingMainLayout"
            ) {
                container = p
                p = p.parent as? View
            }
            if (adjustedTranslations.none { it.first === container }) {
                adjustedTranslations.add(container to container.translationY)
                container.translationY -= barH
                KuLog.i(
                    TAG,
                    "顶栏补位:搜索容器 ${container.javaClass.simpleName} " +
                        "上移 ${barH}px(搜索框原 y=${loc[1]})"
                )
            }
            // 内容列表:顶部 padding 减顶栏高,内容整体补位
            for (cls in listOf(
                "TingRecPullToRefreshRecyclerView", "TingRecRecyclerView"
            )) {
                val rv = findViewByClass(decor, cls) ?: continue
                if (rv.paddingTop >= barH / 2 &&
                    adjustedPaddings.none { it.first === rv }
                ) {
                    adjustedPaddings.add(rv to rv.paddingTop)
                    rv.setPadding(
                        rv.paddingLeft, rv.paddingTop - barH,
                        rv.paddingRight, rv.paddingBottom
                    )
                    KuLog.i(TAG, "顶栏补位:内容 $cls 顶部 padding 减 ${barH}px")
                }
                break
            }
            contentShifted = true
            collapseChecked = true
        } catch (t: Throwable) {
            KuLog.e(TAG, "顶栏内容补位异常(保持现状)", t)
            contentShifted = true
        }
    }

    /** 有界 BFS 按类名 simpleName 找第一个可见 view。 */
    private fun findViewByClass(decor: View, simpleName: String): View? {
        var budget = MAX_SCAN_NODES
        val queue = ArrayDeque<Pair<View, Int>>()
        queue.add(decor to 0)
        while (queue.isNotEmpty()) {
            if (budget-- <= 0) break
            val (v, depth) = queue.removeFirst()
            if (depth > MAX_SCAN_DEPTH) continue
            if (v !== decor && v.javaClass.simpleName == simpleName &&
                v.visibility == View.VISIBLE
            ) return v
            if (v is ViewGroup && v.visibility == View.VISIBLE) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i) to depth + 1)
            }
        }
        return null
    }

    /**
     * 侧边灰条收起(v0.2.7):topdump 里 MaskView w=1320、
     * 「关闭侧边栏」View w=1200,均超屏宽 1080 且 vis=0,
     * 疑似侧边栏遮罩在左右边缘露灰边。只把 alpha 收至 0
     * (不动 visibility/点击),且只收一次:侧边栏打开时宿主
     * 重置 alpha 的话遮罩照常工作,不破坏打开功能;日志记录
     * bounds/alpha/translationX 供确认是不是它。
     */
    private fun tameSideMask(decor: View) {
        if (maskTamed || decor.width <= 0) return
        try {
            var budget = MAX_SCAN_NODES
            val loc = IntArray(2)
            val queue = ArrayDeque<Pair<View, Int>>()
            queue.add(decor to 0)
            var found = 0
            while (queue.isNotEmpty()) {
                if (budget-- <= 0) break
                val (v, depth) = queue.removeFirst()
                if (depth > MAX_SCAN_DEPTH) continue
                if (v !== decor && v.width > decor.width &&
                    v.visibility == View.VISIBLE &&
                    (v.javaClass.simpleName == "MaskView" ||
                        v.contentDescription?.toString() == "关闭侧边栏")
                ) {
                    v.getLocationInWindow(loc)
                    KuLog.i(
                        TAG,
                        "侧边遮罩候选 ${v.javaClass.simpleName} " +
                            "x=${loc[0]} y=${loc[1]} w=${v.width} h=${v.height} " +
                            "alpha=${v.alpha} tx=${v.translationX}"
                    )
                    if (v.alpha > 0.01f) {
                        savedMaskAlphas.add(v to v.alpha)
                        v.alpha = 0f
                        found++
                    }
                }
                if (v is ViewGroup && v.visibility == View.VISIBLE) {
                    for (i in 0 until v.childCount) {
                        queue.add(v.getChildAt(i) to depth + 1)
                    }
                }
            }
            if (found > 0) KuLog.i(TAG, "侧边遮罩 alpha 已收起 $found 个")
            maskTamed = true
        } catch (t: Throwable) {
            KuLog.e(TAG, "侧边遮罩收起异常(保持现状)", t)
            maskTamed = true
        }
    }

    /** 有界找搜索提示文案 view(「猜你想搜」),补位判定锚点。 */
    private fun findSearchHintView(decor: View): View? {
        var budget = MAX_SCAN_NODES
        val queue = ArrayDeque<Pair<View, Int>>()
        queue.add(decor to 0)
        while (queue.isNotEmpty()) {
            if (budget-- <= 0) break
            val (v, depth) = queue.removeFirst()
            if (depth > MAX_SCAN_DEPTH) continue
            if (v is TextView && v.text?.toString()?.contains("猜你想搜") == true) {
                return v
            }
            if (v is android.view.ViewGroup && v.visibility == View.VISIBLE) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i) to depth + 1)
            }
        }
        return null
    }

    /**
     * 隐藏后校验复扫(有界 2 轮:0.6s/2s):若顶部区域仍有可见的
     * 同类候选容器(藏错层/宿主又加了一层),补藏之;没有则结束。
     */
    private fun scheduleVerify(decor: View) {
        if (verifyRounds >= 2) return
        verifyRounds++
        val delay = if (verifyRounds == 1) 600L else 2_000L
        mainHandler.postDelayed({
            try {
                if (!Prefs.get(Prefs.KEY_HIDE_TOP_TAB)) return@postDelayed
                hiddenBars.forEach { enforceHidden(it) }
                val extra = locateTopBars(decor)
                    .filter { !hiddenBars.contains(it) && it.isShown }
                if (extra.isNotEmpty()) {
                    KuLog.i(TAG, "顶栏校验发现残留可见容器 ${extra.size} 个,补藏")
                    hideBars(extra, decor)
                } else {
                    KuLog.d(TAG, "顶栏校验通过,无残留可见容器")
                }
                scheduleVerify(decor)
            } catch (t: Throwable) {
                KuLog.e(TAG, "顶栏校验异常(保持现状)", t)
            }
        }, delay)
    }

    private fun enforceHidden(bar: View) {
        if (bar.visibility != View.GONE) bar.visibility = View.GONE
        if (bar.alpha != 0f) bar.alpha = 0f
    }

    private fun restore() {
        if (hiddenBars.isEmpty() && adjustedHeights.isEmpty() &&
            savedMaskAlphas.isEmpty()
        ) return
        try {
            hiddenBars.forEach {
                it.visibility = View.VISIBLE
                it.alpha = 1f
            }
            adjustedContent.forEach { (v, origTop) ->
                (v.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { lp ->
                    lp.topMargin = origTop
                    v.layoutParams = lp
                }
            }
            adjustedHeights.forEach { (v, origH) ->
                v.layoutParams?.let { lp ->
                    lp.height = origH
                    v.layoutParams = lp
                }
            }
            adjustedTranslations.forEach { (v, origTy) -> v.translationY = origTy }
            adjustedPaddings.forEach { (v, origTop) ->
                v.setPadding(v.paddingLeft, origTop, v.paddingRight, v.paddingBottom)
            }
            savedMaskAlphas.forEach { (v, origAlpha) -> v.alpha = origAlpha }
            KuLog.i(TAG, "顶部 tab 栏已恢复显示(开关关闭)")
        } catch (t: Throwable) {
            KuLog.e(TAG, "恢复顶部栏异常", t)
        }
        hiddenBars.clear()
        adjustedContent.clear()
        adjustedHeights.clear()
        adjustedTranslations.clear()
        adjustedPaddings.clear()
        savedMaskAlphas.clear()
        collapseChecked = false
        headerCollapsed = false
        contentShifted = false
        maskTamed = false
        verifyRounds = 0
    }

    private fun isInTree(v: View, root: View): Boolean {
        var p: View? = v
        while (p != null) {
            if (p === root) return true
            p = p.parent as? View
        }
        return false
    }

    /**
     * 定位顶部栏(v0.2.5):decor 全树 BFS 有界扫描,一次收集
     * 1. 类名直达候选(KG12DynamicSwipeTabViewGroup 等,自定义
     *    绘制无 TextView 文案,这是主路线):可见、位于顶部区域、
     *    高度在栏量级、宽度够大才认定,Group 优先;
     * 2. 文案命中(TextView 文本或任意 view 的 contentDescription
     *    等于 刷歌/推荐/乐库/AI唱/福利)兜底:至少 3 个不同文案
     *    且含「推荐」取共同祖先。
     * BFS 浅层优先防 DFS 被内容区深树耗尽预算;顶部区域之下的
     * 子树剪枝(深度>=3 且整棵在顶部区下方)。选中目标后有限
     * 上收(父高不超上限、不含搜索框)。仍失败且 DEBUG 开时
     * dump 顶部区域 view 树一次供下轮定位。
     */
    private fun locateTopBars(decor: View): List<View> {
        val ctx = decor.context
        val maxBarH = dp(ctx, MAX_BAR_HEIGHT_DP)
        val minBarH = dp(ctx, 20)
        val topZone = if (decor.height > 0) (decor.height * TOP_ZONE_RATIO).toInt()
        else Int.MAX_VALUE
        val hits = mutableListOf<Pair<String, View>>()
        val candidates = mutableListOf<View>()
        var budget = MAX_SCAN_NODES
        val loc = IntArray(2)
        val queue = ArrayDeque<Pair<View, Int>>()
        queue.add(decor to 0)
        while (queue.isNotEmpty()) {
            if (budget-- <= 0) break
            val (v, depth) = queue.removeFirst()
            if (depth > MAX_SCAN_DEPTH) continue
            if (v !== decor && v.visibility != View.VISIBLE) continue
            if (v !== decor) {
                v.getLocationInWindow(loc)
                val top = loc[1]
                // 剪枝:整棵子树都在顶部区域下方,不再深入
                if (depth >= 3 && top > topZone) continue
                if (top in 0..topZone) {
                    val simple = v.javaClass.simpleName
                    if (simple in CANDIDATE_CLASSES &&
                        v.height in minBarH..maxBarH &&
                        (decor.width <= 0 || v.width > decor.width / 2)
                    ) {
                        candidates.add(v)
                    }
                    val text = when {
                        v is TextView -> v.text?.toString()?.trim().orEmpty()
                        else -> v.contentDescription?.toString()?.trim().orEmpty()
                    }
                    if (text in TOP_LABELS) hits.add(text to v)
                    if (v is TextView) {
                        val cd = v.contentDescription?.toString()?.trim().orEmpty()
                        if (cd in TOP_LABELS && cd != text) hits.add(cd to v)
                    }
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i) to depth + 1)
            }
        }
        var target: View?
        if (candidates.isNotEmpty()) {
            // Group 优先,其次更宽的(整栏而非单个 tab)
            target = candidates.minWithOrNull(
                compareBy<View> { CANDIDATE_CLASSES.indexOf(it.javaClass.simpleName) }
                    .thenByDescending { it.width }
            )
            KuLog.d(TAG, "顶部栏类名直达命中 ${target?.javaClass?.name}")
        } else {
            val labels = hits.map { it.first }.toSet()
            if (labels.size >= 3 && "推荐" in labels) {
                var common: View? = hits.first().second
                for ((_, tv) in hits.drop(1)) {
                    common = commonAncestor(common, tv) ?: break
                }
                target = common
            } else {
                KuLog.d(TAG, "顶部栏定位失败 类名候选=0 文案命中=$labels,本次不隐藏")
                dumpTopZoneOnce(decor, topZone)
                return emptyList()
            }
        }
        var t = target ?: return emptyList()
        // 有限上收:父容器高度仍在栏高量级才收,防误伤搜索框/内容
        val slack = dp(ctx, CLIMB_SLACK_DP)
        while (true) {
            val parent = t.parent as? View ?: break
            if (parent === decor) break
            if (parent.height <= 0 || parent.height > maxBarH) break
            if (parent.height > t.height + slack) break
            if (containsSearchHint(parent)) break
            t = parent
        }
        if (t === decor || t.height > maxBarH) {
            KuLog.d(TAG, "顶部栏候选高度异常 h=${t.height},放弃隐藏")
            return emptyList()
        }
        // v0.2.6:不赌单层——上收容器 + 候选本体 + 顶部区域内
        // 其它同类可见容器一并藏(真机藏的对象大概率对,问题在
        // 触发太晚;多藏同类层防残留,高度/区域校验已把关)
        val out = mutableListOf<View>()
        out.add(t)
        for (c in candidates) if (!out.contains(c)) out.add(c)
        return out
    }

    /**
     * 定位失败诊断:DEBUG 开时 dump 顶部区域 view 树一次(每进程),
     * 类名+文案+bounds,限 80 行,供下轮对顶部栏结构定位。
     */
    private fun dumpTopZoneOnce(decor: View, topZone: Int) {
        if (!Prefs.get(Prefs.KEY_LOG_DEBUG) || dumpedTopOnce) return
        dumpedTopOnce = true
        var budget = MAX_SCAN_NODES
        var lines = 0
        val loc = IntArray(2)
        val queue = ArrayDeque<Pair<View, Int>>()
        queue.add(decor to 0)
        while (queue.isNotEmpty() && lines < 80) {
            if (budget-- <= 0) break
            val (v, depth) = queue.removeFirst()
            if (depth > MAX_SCAN_DEPTH) continue
            v.getLocationInWindow(loc)
            if (depth >= 3 && loc[1] > topZone) continue
            if (v.height > 0 && loc[1] in 0..topZone) {
                val text = if (v is TextView) v.text?.toString()?.take(20).orEmpty()
                else v.contentDescription?.toString()?.take(20).orEmpty()
                KuLog.d(
                    TAG,
                    "topdump ${"  ".repeat(depth)}${v.javaClass.name} " +
                        "vis=${v.visibility} y=${loc[1]} w=${v.width} h=${v.height}" +
                        if (text.isNotEmpty()) " text=$text" else ""
                )
                lines++
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i) to depth + 1)
            }
        }
        KuLog.d(TAG, "topdump 结束(限 80 行,每进程一次)")
    }

    private fun commonAncestor(a: View?, b: View): View? {
        if (a == null) return null
        val chainA = mutableSetOf<View>()
        var p: View? = a
        while (p != null) {
            chainA.add(p)
            p = p.parent as? View
        }
        var q: View? = b
        while (q != null) {
            if (q in chainA) return q
            q = q.parent as? View
        }
        return null
    }

    /** 子树内是否有搜索框提示文案(「猜你想搜」),有则绝不上收至此。 */
    private fun containsSearchHint(v: View): Boolean {
        var budget = 200
        fun walk(x: View, depth: Int): Boolean {
            if (budget-- <= 0 || depth > 8) return false
            if (x is TextView) {
                val t = x.text?.toString().orEmpty()
                if (t.contains("猜你想搜")) return true
            }
            if (x is ViewGroup) {
                for (i in 0 until x.childCount) if (walk(x.getChildAt(i), depth + 1)) return true
            }
            return false
        }
        return walk(v, 0)
    }

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density + 0.5f).toInt()
}
