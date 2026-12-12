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
    @Volatile private var hiddenBar: View? = null
    @Volatile private var lastScanMs = 0L
    @Volatile private var pendingPosted = false
    @Volatile private var loggedFound = false
    @Volatile private var dumpedTopOnce = false

    fun install(cl: ClassLoader) {
        // 开关关:一个 hook 都不装,零开销(改开关需重启酷狗才装 hook;
        // 已装 hook 时运行中关掉,下一次触发会恢复显示,见 onTrigger)
        if (!Prefs.get(Prefs.KEY_HIDE_TOP_TAB)) {
            KuLog.i(TAG, "隐藏顶部 tab 栏未开启,不装 hook")
            return
        }
        var n = 0
        n += HookUtil.hook(cl, CLS_ADDITIONAL, "onWindowFocusChanged", 1, after = { param ->
            val hasFocus = param.args.getOrNull(0) as? Boolean ?: return@hook
            if (!hasFocus) return@hook
            val root = param.thisObject as? View ?: return@hook
            schedule(root)
        })
        n += HookUtil.hook(cl, CLS_MAIN_FRAGMENT, "onMainTabChanged", 1, after = {
            val root = attachedDecor ?: return@hook
            schedule(root)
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

    private fun onTrigger(from: View) {
        try {
            val decor = from.rootView ?: from
            attachedDecor = decor
            if (!Prefs.get(Prefs.KEY_HIDE_TOP_TAB)) {
                restore()
                return
            }
            val bar = hiddenBar
            if (bar != null && isInTree(bar, decor)) {
                // 已藏且还在树内:只压回 GONE,零扫描
                enforceHidden(bar)
                return
            }
            val now = System.currentTimeMillis()
            if (now - lastScanMs < MIN_SCAN_INTERVAL_MS) return
            lastScanMs = now
            val found = locateTopBar(decor) ?: return
            hiddenBar = found
            enforceHidden(found)
            if (!loggedFound) {
                loggedFound = true
                KuLog.i(
                    TAG,
                    "已隐藏顶部 tab 栏: ${found.javaClass.name} h=${found.height}px"
                )
            }
            KuLog.count("$TAG.hidden")
        } catch (t: Throwable) {
            KuLog.e(TAG, "顶部栏隐藏异常(保持现状)", t)
        }
    }

    private fun enforceHidden(bar: View) {
        if (bar.visibility != View.GONE) bar.visibility = View.GONE
        if (bar.alpha != 0f) bar.alpha = 0f
    }

    private fun restore() {
        val bar = hiddenBar ?: return
        try {
            bar.visibility = View.VISIBLE
            bar.alpha = 1f
            KuLog.i(TAG, "顶部 tab 栏已恢复显示(开关关闭)")
        } catch (t: Throwable) {
            KuLog.e(TAG, "恢复顶部栏异常", t)
        }
        hiddenBar = null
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
    private fun locateTopBar(decor: View): View? {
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
                return null
            }
        }
        var t = target ?: return null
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
            return null
        }
        return t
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
