package simple.hook.kubox.core

/**
 * 功能二:隐藏底栏「视频」「会员专区」tab(配置层过滤)。
 *
 * 定位依据(recon,酷狗 20.9.4):
 * - com.kugou.android.app.tabting.x.manager.BottomTabConfigManager
 *   isCanShowTab(TingBottomTabEntity)Z 是 tab 列表组装的天然卡点;
 *   getVipTab()/getShortPlayTab() 返回对应实体;常量 AD_SOURCE_VIP。
 * - TingBottomTabEntity 字段 title/adSource/pageType/channelName;
 *   常量 AD_SOURCE_SHORT_PLAY / PAGE_TYPE_SHORT_PLAY。
 *
 * 识别策略(多重比对,任一命中):实体引用比对、adSource/pageType 常量比对、
 * title 文案兜底。只隐藏入口,不碰会员权益/金币逻辑。
 * 兜底:initShowTabList() 后再过滤 mAllShowTabList。
 */
object BottomTabHook {

    private const val TAG = "BottomTab"
    private const val CLS_MANAGER =
        "com.kugou.android.app.tabting.x.manager.BottomTabConfigManager"
    private const val CLS_ENTITY =
        "com.kugou.android.app.tabting.x.entity.TingBottomTabEntity"

    fun install(cl: ClassLoader) {
        var n = 0
        n += HookUtil.hook(cl, CLS_MANAGER, "isCanShowTab", 1, before = { param ->
            val entity = param.args.getOrNull(0) ?: return@hook null
            val kind = classify(param.thisObject, entity, cl)
            when (kind) {
                Kind.VIP -> if (Prefs.get(Prefs.KEY_HIDE_VIP_TAB)) {
                    KuLog.count("$TAG.hideVip")
                    KuLog.d(TAG, "isCanShowTab 拦截会员专区 tab")
                    false
                } else null
                Kind.SHORT_PLAY -> if (Prefs.get(Prefs.KEY_HIDE_SHORTPLAY_TAB)) {
                    KuLog.count("$TAG.hideShortPlay")
                    KuLog.d(TAG, "isCanShowTab 拦截视频 tab")
                    false
                } else null
                Kind.OTHER -> null
            }
        })

        // 兜底:列表组装完成后过滤一遍(防 isCanShowTab 被绕过/缓存直出)
        n += HookUtil.hook(cl, CLS_MANAGER, "initShowTabList", 0, after = { param ->
            try {
                val list = HookUtil.field(param.thisObject, "mAllShowTabList") as? MutableList<*>
                    ?: return@hook
                val it = list.iterator()
                var removed = 0
                while (it.hasNext()) {
                    val e = it.next() ?: continue
                    val kind = classify(param.thisObject, e, cl)
                    val hide = (kind == Kind.VIP && Prefs.get(Prefs.KEY_HIDE_VIP_TAB)) ||
                        (kind == Kind.SHORT_PLAY && Prefs.get(Prefs.KEY_HIDE_SHORTPLAY_TAB))
                    if (hide) {
                        it.remove()
                        removed++
                    }
                }
                if (removed > 0) KuLog.i(TAG, "initShowTabList 兜底过滤 $removed 个 tab")
            } catch (t: Throwable) {
                KuLog.e(TAG, "initShowTabList 过滤异常", t)
            }
        })

        KuLog.i(TAG, "BottomTabHook 安装完成,hook 点 $n")
    }

    private enum class Kind { VIP, SHORT_PLAY, OTHER }

    private fun classify(manager: Any?, entity: Any, cl: ClassLoader): Kind {
        try {
            // 1) 引用比对:getVipTab()/getShortPlayTab() 返回的正是对应实体
            if (entity === HookUtil.call(manager, "getVipTab")) return Kind.VIP
            if (entity === HookUtil.call(manager, "getShortPlayTab")) return Kind.SHORT_PLAY

            val adSource = (HookUtil.field(entity, "adSource") as? Number)?.toInt()
            val pageType = (HookUtil.field(entity, "pageType") as? Number)?.toInt()
            val title = HookUtil.field(entity, "title") as? String ?: ""
            val channel = HookUtil.field(entity, "channelName") as? String ?: ""

            // 2) 常量比对
            val mgrCls = HookUtil.findClass(cl, CLS_MANAGER)
            val entCls = HookUtil.findClass(cl, CLS_ENTITY)
            val adVip = mgrCls?.let { (HookUtil.staticField(it, "AD_SOURCE_VIP") as? Number)?.toInt() }
            val adShort = entCls?.let {
                (HookUtil.staticField(it, "AD_SOURCE_SHORT_PLAY") as? Number)?.toInt()
            }
            val pageShort = entCls?.let {
                (HookUtil.staticField(it, "PAGE_TYPE_SHORT_PLAY") as? Number)?.toInt()
            }
            if (adSource != null && adVip != null && adSource == adVip) return Kind.VIP
            if (adSource != null && adShort != null && adSource == adShort) return Kind.SHORT_PLAY
            if (pageType != null && pageShort != null && pageType == pageShort) return Kind.SHORT_PLAY

            // 3) 文案兜底
            if (title.contains("会员") || channel.contains("vip", ignoreCase = true)) return Kind.VIP
            if (title == "视频" || title.contains("短剧") ||
                channel.contains("short", ignoreCase = true)
            ) return Kind.SHORT_PLAY

            KuLog.d(TAG, "tab 未分类 title=$title channel=$channel adSource=$adSource pageType=$pageType")
        } catch (t: Throwable) {
            KuLog.e(TAG, "classify 异常", t)
        }
        return Kind.OTHER
    }
}
