package simple.hook.kubox

import android.app.Application
import android.content.Context
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage
import simple.hook.kubox.core.BottomTabHook
import simple.hook.kubox.core.ErlouHook
import simple.hook.kubox.core.GlassDock
import simple.hook.kubox.core.KuLog
import simple.hook.kubox.core.Prefs
import simple.hook.kubox.core.ThemeHook
import java.util.concurrent.atomic.AtomicBoolean

/**
 * KuBox 入口 —— 酷狗音乐 UI 净化模块。
 *
 * 架构:全部功能内置于模块本体(WAuxiliary/WeKit 式内置功能 + 设置开关),
 * 不做插件宿主/BeanShell 导入。每项功能独立开关,见 Prefs / 设置页。
 *
 * 时序:handleLoadPackage 只挂 Application.onCreate,等酷狗主进程就绪后
 * 用真实 classLoader 安装各功能 hook;仅主进程,子进程直接放行。
 * 全部 fail-soft:任何一步失败只记内置日志,绝不让酷狗崩。
 * 只做 view 层/配置层净化,不碰会员权益、金币收益、播放与广告 SDK。
 */
class HookEntry : IXposedHookLoadPackage {

    companion object {
        private val initialized = AtomicBoolean(false)
        // 已侦察适配版本;其它版本仍尝试类名直达,但日志会标注
        private const val TESTED_VERSION = "20.9.4"
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != Prefs.PKG_KUGOU) return
        if (lpparam.processName != Prefs.PKG_KUGOU) return // 仅主进程

        try {
            XposedBridge.hookMethod(
                Application::class.java.getDeclaredMethod("onCreate"),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!initialized.compareAndSet(false, true)) return
                        val app = param.thisObject as? Application ?: return
                        init(app)
                    }
                }
            )
        } catch (t: Throwable) {
            // 入口挂载失败也不能影响宿主启动
            try {
                KuLog.e("HookEntry", "挂载 Application.onCreate 失败", t)
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun init(app: Application) {
        try {
            val version = kugouVersion(app)
            KuLog.i(
                "HookEntry",
                "KuBox 初始化,酷狗版本=$version(侦察适配 $TESTED_VERSION)" +
                    if (version == TESTED_VERSION) "" else ",非适配版本,类名直达尝试中"
            )
            val cl = app.classLoader
            // 内置功能逐项安装,单项失败不影响其它项
            runFeature("BottomTab") { BottomTabHook.install(cl) }
            runFeature("Erlou") { ErlouHook.install(cl) }
            runFeature("GlassDock") { GlassDock.install(cl) }
            runFeature("Theme") { ThemeHook.install(cl) }
            KuLog.i("HookEntry", "KuBox 初始化完成")
        } catch (t: Throwable) {
            KuLog.e("HookEntry", "初始化异常", t)
        }
    }

    private fun runFeature(name: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            KuLog.e("HookEntry", "功能 $name 安装失败(已跳过)", t)
        }
    }

    private fun kugouVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(Prefs.PKG_KUGOU, 0).versionName ?: "?"
    } catch (t: Throwable) {
        "?"
    }
}
