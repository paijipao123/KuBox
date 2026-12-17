package simple.hook.kubox.core

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/**
 * Hook 工具:统一 fail-soft。定位失败只记日志,绝不让酷狗崩。
 * 类名直达(酷狗类名基本可读),方法按名+参数个数匹配,防小版本签名漂移。
 *
 * 底层为现代 libxposed API 102(XposedInterface.hook + intercept 链),
 * 对上层功能暴露与旧版一致的 before/after + param 抽象,功能代码不用改。
 */
object HookUtil {

    /** 由 HookEntry.onModuleLoaded 注入;未注入时 hook() 直接返回 0。 */
    @Volatile
    var xposed: XposedInterface? = null

    /** before/after 回调看到的参数视图。 */
    class HookParam(
        val thisObject: Any?,
        val args: Array<Any?>
    ) {
        /** after 可改写返回值。 */
        var result: Any? = null
    }

    fun findClass(cl: ClassLoader, name: String): Class<*>? = try {
        Class.forName(name, false, cl)
    } catch (t: Throwable) {
        KuLog.w("HookUtil", "类未找到: $name (${t.javaClass.simpleName})")
        null
    }

    /**
     * 按名找方法(遍历类层级);paramCount<0 表示不限。
     *
     * 安全红线:绝不爬进框架类(android/java/androidx 等包)找方法。
     * v0.2.0 血案:AdditionalLayout 没声明 onAttachedToWindow,旧逻辑一路
     * 爬到 android.view.View 并 hook 了它,结果全进程每个 View attach 都
     * 触发 GlassDock 全树扫描+日志,主线程被拖死、酷狗闪退卡死。
     * 方法只在框架父类里存在 = 定位失败,返回空,安静放弃。
     */
    fun findMethods(clazz: Class<*>, name: String, paramCount: Int = -1): List<Method> {
        val out = mutableListOf<Method>()
        var c: Class<*>? = clazz
        while (c != null && c != Any::class.java && !isFrameworkClass(c)) {
            for (m in c.declaredMethods) {
                if (m.name == name && (paramCount < 0 || m.parameterTypes.size == paramCount)) {
                    out.add(m)
                }
            }
            if (out.isNotEmpty()) break
            c = c.superclass
        }
        return out
    }

    /**
     * Hook 指定类的指定方法。before 返回非 null 时作为方法返回值并跳过原方法
     * (用 [SKIP] 表示返回 null/void)。after 在原方法后执行,可改 param.result。
     * 返回成功 hook 的方法数。
     */
    fun hook(
        cl: ClassLoader,
        className: String,
        methodName: String,
        paramCount: Int = -1,
        before: ((HookParam) -> Any?)? = null,
        after: ((HookParam) -> Unit)? = null
    ): Int {
        val xp = xposed
        if (xp == null) {
            KuLog.w("HookUtil", "XposedInterface 未注入,跳过 $className#$methodName")
            return 0
        }
        val clazz = findClass(cl, className) ?: return 0
        val methods = findMethods(clazz, methodName, paramCount)
        if (methods.isEmpty()) {
            KuLog.w("HookUtil", "方法未找到: $className#$methodName/$paramCount")
            return 0
        }
        var ok = 0
        for (m in methods) {
            try {
                m.isAccessible = true
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val param = HookParam(
                            chain.thisObject,
                            chain.args.toTypedArray()
                        )
                        if (before != null) {
                            val r = try {
                                before(param)
                            } catch (t: Throwable) {
                                KuLog.e("HookUtil", "before 异常 $className#$methodName", t)
                                null
                            }
                            if (r != null) return@intercept if (r === SKIP) null else r
                        }
                        param.result = chain.proceed()
                        if (after != null) {
                            try {
                                after(param)
                            } catch (t: Throwable) {
                                KuLog.e("HookUtil", "after 异常 $className#$methodName", t)
                            }
                        }
                        param.result
                    }
                ok++
            } catch (t: Throwable) {
                KuLog.e("HookUtil", "hook 失败 $className#$methodName", t)
            }
        }
        if (ok > 0) KuLog.i("HookUtil", "已 hook $className#$methodName x$ok")
        return ok
    }

    /** 框架类判定:hook 目标方法绝不能落在这些类上(影响面 = 全进程)。 */
    private fun isFrameworkClass(c: Class<*>): Boolean {
        val n = c.name
        return n.startsWith("android.") || n.startsWith("java.") ||
            n.startsWith("javax.") || n.startsWith("androidx.") ||
            n.startsWith("kotlin.") || n.startsWith("dalvik.")
    }

    /**
     * Hook 指定类的全部构造器(after 在构造完成后执行)。
     * v0.3.3 防原版底栏首帧闪现:view 一构造就 alpha=0。
     */
    fun hookConstructor(
        cl: ClassLoader,
        className: String,
        after: (HookParam) -> Unit
    ): Int {
        val xp = xposed ?: return 0
        val clazz = findClass(cl, className) ?: return 0
        var ok = 0
        for (ctor in clazz.declaredConstructors) {
            try {
                ctor.isAccessible = true
                xp.hook(ctor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val result = chain.proceed()
                        try {
                            after(
                                HookParam(
                                    chain.thisObject,
                                    chain.args.toTypedArray()
                                )
                            )
                        } catch (t: Throwable) {
                            KuLog.e("HookUtil", "构造器 after 异常 $className", t)
                        }
                        result
                    }
                ok++
            } catch (t: Throwable) {
                KuLog.e("HookUtil", "构造器 hook 失败 $className", t)
            }
        }
        if (ok > 0) KuLog.i("HookUtil", "已 hook 构造器 $className x$ok")
        return ok
    }

    /** before 返回此值 = 跳过原方法,返回 null(void 方法用)。 */
    val SKIP = Any()

    /** 反射读字段(遍历层级),失败返回 null。 */
    fun field(obj: Any?, name: String): Any? {
        if (obj == null) return null
        var c: Class<*>? = obj.javaClass
        while (c != null) {
            try {
                val f = c.getDeclaredField(name)
                f.isAccessible = true
                return f.get(obj)
            } catch (t: NoSuchFieldException) {
                c = c.superclass
            } catch (t: Throwable) {
                return null
            }
        }
        return null
    }

    /** 反射读静态字段。 */
    fun staticField(clazz: Class<*>, name: String): Any? = try {
        val f = clazz.getDeclaredField(name)
        f.isAccessible = true
        f.get(null)
    } catch (t: Throwable) {
        null
    }

    /** 反射调用无参方法,失败返回 null。 */
    fun call(obj: Any?, name: String): Any? {
        if (obj == null) return null
        return try {
            val ms = findMethods(obj.javaClass, name, 0)
            if (ms.isEmpty()) null else {
                ms[0].isAccessible = true
                ms[0].invoke(obj)
            }
        } catch (t: Throwable) {
            null
        }
    }
}
