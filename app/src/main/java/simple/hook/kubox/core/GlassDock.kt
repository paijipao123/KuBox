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

/**
 * 功能四:悬浮胶囊毛玻璃底栏(第一期,默认关)。
 *
 * 定位依据(recon,酷狗 20.9.4):
 * - com.kugou.android.app.additionalui.AdditionalLayout(FrameLayout):
 *   同时装底栏与 CompactPlayingBarView 迷你播放条,字段 N/w 为两个
 *   LinearLayout(其一为底栏容器),需运行时识别;
 * - 底栏 item 类名以 BottomTabItemView 结尾(Vip/ShortPlay/Audio/MakeMoney/
 *   Ting/Mine 等),迷你播放条类名含 CompactPlayingBarView——识别时严格区分,
 *   绝不误伤播放条;
 * - XTingMainFragment.onMainTabChanged(I) 同步选中态。
 *
 * 第一期做法(镜像法):原底栏容器 GONE,模块自绘悬浮胶囊覆盖在
 * AdditionalLayout 底部,条目文案从原 item 的 TextView 复制,点击转发
 * 原 item.performClick()。毛玻璃 = 半透明底 + 高光描边 + 圆角 + 阴影近似;
 * 动态背景模糊/折射留第二期。任何一步失败都恢复原底栏并记日志(fail-soft)。
 */
object GlassDock {

    private const val TAG = "GlassDock"
    private const val CLS_ADDITIONAL = "com.kugou.android.app.additionalui.AdditionalLayout"
    private const val CLS_MAIN_FRAGMENT = "com.kugou.android.app.tabting.XTingMainFragment"
    private const val CAPSULE_TAG = "kubox_glass_capsule"

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var capsule: LinearLayout? = null
    @Volatile private var originalBar: View? = null
    @Volatile private var itemViews: List<View> = emptyList()
    @Volatile private var selectedIndex: Int = 0

    fun install(cl: ClassLoader) {
        var n = 0
        // AdditionalLayout 挂到窗口后尝试装胶囊(此时子 view 已组装)
        n += HookUtil.hook(cl, CLS_ADDITIONAL, "onAttachedToWindow", 0, after = { param ->
            val root = param.thisObject as? ViewGroup ?: return@hook
            mainHandler.post { tryAttach(root) }
        })
        n += HookUtil.hook(cl, CLS_ADDITIONAL, "onDetachedFromWindow", 0, after = {
            restore()
        })
        // 选中态同步(索引为近似映射,点击时也会本地更新)
        n += HookUtil.hook(cl, CLS_MAIN_FRAGMENT, "onMainTabChanged", 1, after = { param ->
            val idx = (param.args.getOrNull(0) as? Number)?.toInt() ?: return@hook
            mainHandler.post { setSelected(idx, fromHost = true) }
        })
        KuLog.i(TAG, "GlassDock 安装完成,hook 点 $n(开关默认关)")
    }

    private fun tryAttach(root: ViewGroup) {
        try {
            if (!Prefs.get(Prefs.KEY_GLASS_DOCK)) return
            if (capsule != null && capsule?.parent === root) {
                rebuildItems(root)
                return
            }
            dumpTree(root, 0)
            val bar = findBottomBar(root)
            if (bar == null) {
                KuLog.w(TAG, "未识别到底栏容器,放弃胶囊(原底栏保持原样)")
                return
            }
            originalBar = bar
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
            rebuildItems(root)
            bar.visibility = View.GONE
            KuLog.i(TAG, "悬浮胶囊已挂载,条目 ${itemViews.size} 个,原底栏已隐藏")
            KuLog.count("$TAG.attached")
        } catch (t: Throwable) {
            KuLog.e(TAG, "胶囊挂载失败,恢复原底栏", t)
            restore()
        }
    }

    /** 识别底栏容器:含 BottomTabItemView 后代、且不含迷你播放条的最小容器。 */
    private fun findBottomBar(root: ViewGroup): View? {
        var best: View? = null
        var bestDepth = -1
        fun walk(v: View, depth: Int) {
            if (v !is ViewGroup) return
            val hasTab = hasDescendant(v) { it.javaClass.name.endsWith("BottomTabItemView") }
            val hasPlayer = hasDescendant(v) { it.javaClass.name.contains("CompactPlayingBarView") }
            if (hasTab && !hasPlayer && v !== root && depth > bestDepth) {
                // 优先更深的容器(更贴近底栏本体),但其直接子级应含 tab item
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

    private fun hasDescendant(v: View, pred: (View) -> Boolean): Boolean {
        if (pred(v)) return true
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                if (hasDescendant(v.getChildAt(i), pred)) return true
            }
        }
        return false
    }

    private fun collectTabItems(bar: View): List<View> {
        val out = mutableListOf<View>()
        fun walk(v: View) {
            if (v.javaClass.name.endsWith("BottomTabItemView")) {
                out.add(v)
                return
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(bar)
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

    private fun rebuildItems(root: ViewGroup) {
        val cap = capsule ?: return
        val bar = originalBar ?: return
        val items = collectTabItems(bar)
        if (items.isEmpty()) {
            KuLog.w(TAG, "底栏条目为空,恢复原底栏")
            restore()
            return
        }
        itemViews = items
        cap.removeAllViews()
        val ctx = root.context
        items.forEachIndexed { index, item ->
            val label = findLabel(item) ?: "Tab${index + 1}"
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
    }

    private fun findLabel(item: View): String? {
        if (item is TextView && item.text.isNotBlank()) return item.text.toString()
        if (item is ViewGroup) {
            for (i in 0 until item.childCount) {
                val s = findLabel(item.getChildAt(i))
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
        itemViews = emptyList()
    }

    /** 运行时 dump 子 view 结构到日志,供真机对照定位(仅 DEBUG)。 */
    private fun dumpTree(v: View, depth: Int) {
        if (depth > 4) return
        KuLog.d(TAG, "  ".repeat(depth) + v.javaClass.name + " vis=" + v.visibility)
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) dumpTree(v.getChildAt(i), depth + 1)
        }
    }

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density + 0.5f).toInt()
}
