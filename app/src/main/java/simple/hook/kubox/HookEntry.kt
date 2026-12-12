package simple.hook.kubox

import android.app.Application
import android.content.Context
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import simple.hook.kubox.core.BottomTabHook
import simple.hook.kubox.core.ErlouHook
import simple.hook.kubox.core.GlassDock
import simple.hook.kubox.core.HookUtil
import simple.hook.kubox.core.KuLog
import simple.hook.kubox.core.Prefs
import simple.hook.kubox.core.ThemeHook
import simple.hook.kubox.core.TopTabHook
import java.util.concurrent.atomic.AtomicBoolean

/**
 * KuBox 入口 —— 酷狗音乐 UI 净化模块。
 *
 * 架构:全部功能内置于模块本体(WAuxiliary/WeKit 式内置功能 + 设置开关),
 * 不做插件宿主/BeanShell 导入。每项功能独立开关,见 Prefs / 设置页。
 *
 * 框架:现代 libxposed API 102,声明在 META-INF/xposed/
 * (java_init.list / scope.list / module.prop,staticScope=true 锁死仅酷狗)。
 *
 * 时序:onPackageReady 只挂 Application.onCreate,等酷狗主进程就绪后
 * 用真实 classLoader 安装各功能 hook;仅主进程,子进程直接放行。
 * 全部 fail-soft:任何一步失败只记内置日志,绝不让酷狗崩。
 * 只做 view 层/配置层净化,不碰会员权益、金币收益、播放与广告 SDK。
 */
class HookEntry : XposedModule() {

    companion object {
        private val initialized = AtomicBoolean(false)
        // 已侦察适配版本;其它版本仍尝试类名直达,但日志会标注
        private const val TESTED_VERSION = "20.9.4"
    }

    @Volatile
    private var processName: String = ""

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processName = param.processName
        HookUtil.xposed = this
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (param.packageName != Prefs.PKG_KUGOU) return
        if (processName != Prefs.PKG_KUGOU) return // 仅主进程
        if (!param.isFirstPackage) return

        try {
            hook(Application::class.java.getDeclaredMethod("onCreate"))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    if (initialized.compareAndSet(false, true)) {
                        (chain.thisObject as? Application)?.let { init(it) }
                    }
                    result
                }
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
            runFeature("TopTab") { TopTabHook.install(cl) }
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
