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
 * 顶部栏相关类名候选有 tabting/widget/swipetab/KGTingMainSwipeTabView
 * 与 tabting/x/view/KGXRecSwipeTabViewGroup(推荐页顶部 swipe tab 组),
 * 但侦察未拿到其方法签名,硬 hook 声明方法不可靠;故采用文案定位:
 * 在 decor 树内有界扫描找 刷歌/推荐/乐库/AI唱/福利 文案 TextView,
 * 取共同祖先,若祖先链上有上述候选类名优先藏该节点,否则藏共同祖先
 * 并有限上收(高度上限把关,绝不误伤搜索框与下方内容)。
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
    /** 候选容器类名(侦察类名表),祖先链命中优先藏它。 */
    private val CANDIDATE_CLASSES = listOf(
        "KGXRecSwipeTabViewGroup",
        "KGTingMainSwipeTabView"
    )
    /** 扫描预算:decor 树比 AdditionalLayout 大,给足但有界。 */
    private const val MAX_SCAN_NODES = 3000
    private const val MAX_SCAN_DEPTH = 16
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
     * 文案定位:有界扫描 decor,收集顶部区域内文案命中
     * TOP_LABELS 的可见 TextView;需至少 3 个不同文案且含「推荐」
     * 才认定是顶部栏(防单点同名误伤)。取共同祖先,祖先链上有
     * 候选容器类名则优先该节点;再有限上收(父高不超上限且只比
     * 当前高一点点,防把搜索框/内容一起藏掉)。高度超上限放弃。
     */
    private fun locateTopBar(decor: View): View? {
        val ctx = decor.context
        val maxBarH = dp(ctx, MAX_BAR_HEIGHT_DP)
        val topZone = if (decor.height > 0) (decor.height * TOP_ZONE_RATIO).toInt()
        else Int.MAX_VALUE
        val hits = mutableListOf<Pair<String, TextView>>()
        var budget = MAX_SCAN_NODES
        val loc = IntArray(2)
        fun walk(v: View, depth: Int) {
            if (budget-- <= 0 || depth > MAX_SCAN_DEPTH) return
            if (v.visibility == View.VISIBLE && v is TextView) {
                val text = v.text?.toString()?.trim().orEmpty()
                if (text in TOP_LABELS) {
                    v.getLocationInWindow(loc)
                    if (loc[1] in 0..topZone) hits.add(text to v)
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
        }
        walk(decor, 0)
        val labels = hits.map { it.first }.toSet()
        if (labels.size < 3 || "推荐" !in labels) {
            KuLog.d(TAG, "顶部栏文案命中不足 $labels,本次不隐藏")
            return null
        }
        // 共同祖先:所有命中文案的父链交集里最深的那个
        var common: View? = hits.first().second
        for ((_, tv) in hits.drop(1)) {
            common = commonAncestor(common, tv) ?: return null
        }
        var target: View = common ?: return null
        // 祖先链候选类名优先(侦察类名表:KGTingMainSwipeTabView 等)
        var p: View? = target
        while (p != null && p !== decor) {
            val simple = p.javaClass.simpleName
            if (simple in CANDIDATE_CLASSES && p.height in 1..maxBarH) {
                target = p
                break
            }
            p = p.parent as? View
        }
        // 有限上收:父容器高度仍在栏高量级才收,防误伤搜索框/内容
        val slack = dp(ctx, CLIMB_SLACK_DP)
        while (true) {
            val parent = target.parent as? View ?: break
            if (parent === decor) break
            if (parent.height <= 0 || parent.height > maxBarH) break
            if (parent.height > target.height + slack) break
            if (containsSearchHint(parent)) break
            target = parent
        }
        if (target === decor || target.height > maxBarH) {
            KuLog.d(TAG, "顶部栏候选高度异常 h=${target.height},放弃隐藏")
            return null
        }
        return target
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
