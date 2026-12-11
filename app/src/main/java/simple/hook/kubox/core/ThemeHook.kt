package simple.hook.kubox.core

/**
 * 自定义主题美化(第一期:占位 + 基础框架)。
 *
 * 架构说明:KuBox 全部功能内置于模块本体(WAuxiliary/WeKit 式内置功能 +
 * 设置开关),不做插件宿主/BeanShell 导入。本文件即主题功能的内置落点。
 *
 * 后续路线(recon):view 层覆盖主框架(听/我的/底栏/迷你播放条),
 * 主题包 = 文件夹 + theme.prop(颜色/背景图/圆角/透明度),首次加载解析缓存;
 * XTingMainFragment.onSkinAllChanged() 可作重新应用触发点。
 * 不碰酷狗官方付费皮肤解锁。
 */
object ThemeHook {

    private const val TAG = "Theme"

    fun install(cl: ClassLoader) {
        if (!Prefs.get(Prefs.KEY_THEME_ENABLED)) {
            KuLog.i(TAG, "主题美化未开启(第一期占位)")
            return
        }
        // 占位:先挂换肤回调探针,记录触发时机,为第二期覆盖做准备
        val n = HookUtil.hook(
            cl,
            "com.kugou.android.app.tabting.XTingMainFragment",
            "onSkinAllChanged", 0,
            after = { KuLog.count("$TAG.skinChanged") }
        )
        KuLog.i(TAG, "主题框架探针已装,hook 点 $n(覆盖逻辑第二期)")
    }
}
