package simple.hook.kubox.core

import android.os.Environment
import java.io.File
import java.util.Properties

/**
 * KuBox 配置:共享目录下的 config.prop(酷狗进程与模块 App 读写同一份)。
 *
 * 路径:/sdcard/Android/media/com.kugou.android/KuBox/config.prop
 * - 酷狗进程:自己的应用专属 media 目录,无需授权可读写;
 * - 模块 App:需「所有文件访问」权限才能读写(设置页引导开启)。
 *
 * 注意不能用 Android/data/<pkg>/files:Android 11+ 起「所有文件访问」
 * 明确不包含其他 App 的 Android/data 与 Android/obb 目录,模块 App
 * 写酷狗专属目录会被系统拒绝(v0.1.0 真机 bug);Android/media 不在
 * 排除名单内,两边都能通。
 *
 * 读取带 mtime 缓存:设置页改开关后,酷狗进程下一次回调即生效,无需重启
 * (玻璃底栏的挂载/卸载除外,见 GlassDock)。
 */
object Prefs {

    const val PKG_KUGOU = "com.kugou.android"

    // 开关 key 与默认值(第一期)
    const val KEY_BLOCK_MINE_PULL = "block_mine_pull"       // 我的页下滑金币中心,默认开
    const val KEY_BLOCK_ERLOU = "block_erlou"               // 首页二楼,默认关(用户未明确要求)
    const val KEY_HIDE_VIP_TAB = "hide_vip_tab"             // 隐藏会员专区 tab,默认开
    const val KEY_HIDE_SHORTPLAY_TAB = "hide_shortplay_tab" // 隐藏视频 tab,默认开
    const val KEY_GLASS_DOCK = "glass_dock"                 // 悬浮玻璃底栏,默认关(高风险项)
    const val KEY_HIDE_TOP_TAB = "hide_top_tab"             // 隐藏首页顶部 tab 栏,默认开
    const val KEY_THEME_ENABLED = "theme_enabled"           // 自定义主题(本期占位),默认关
    const val KEY_LOG_ENABLED = "log_enabled"               // 内置日志总开关,默认开
    const val KEY_LOG_DEBUG = "log_debug"                   // DEBUG 级,默认关

    private val DEFAULTS = mapOf(
        KEY_BLOCK_MINE_PULL to true,
        KEY_BLOCK_ERLOU to false,
        KEY_HIDE_VIP_TAB to true,
        KEY_HIDE_SHORTPLAY_TAB to true,
        KEY_GLASS_DOCK to false,
        KEY_HIDE_TOP_TAB to true,
        KEY_THEME_ENABLED to false,
        KEY_LOG_ENABLED to true,
        KEY_LOG_DEBUG to false
    )

    /** KuBox 共享目录(配置 + 日志)。 */
    fun sharedDir(): File {
        @Suppress("DEPRECATION")
        val root = Environment.getExternalStorageDirectory()
        return File(root, "Android/media/$PKG_KUGOU/KuBox")
    }

    fun configFile(): File = File(sharedDir(), "config.prop")
    fun logDir(): File = File(sharedDir(), "logs")

    @Volatile private var cache: Properties? = null
    @Volatile private var cacheMtime: Long = -1L
    @Volatile private var lastCheckMs: Long = 0L

    private fun load(): Properties {
        // 热路径节流:1 秒内直接用缓存,不反复 stat 配置文件
        // (hook 回调/日志每行都会调 get,改开关最多延迟 1 秒生效)
        val now = System.currentTimeMillis()
        val hit = cache
        if (hit != null && now - lastCheckMs < 1_000L) return hit
        lastCheckMs = now
        val f = configFile()
        val mtime = if (f.exists()) f.lastModified() else 0L
        if (hit != null && mtime == cacheMtime) return hit
        val p = Properties()
        try {
            if (f.exists()) f.inputStream().use { p.load(it.reader(Charsets.UTF_8)) }
        } catch (t: Throwable) {
            // 读不到就用默认值,fail-soft
        }
        cache = p
        cacheMtime = mtime
        return p
    }

    fun get(key: String): Boolean {
        val v = load().getProperty(key) ?: return DEFAULTS[key] ?: false
        return v.trim().equals("true", ignoreCase = true) || v.trim() == "1"
    }

    /** 最近一次写入失败原因(设置页 toast 诊断用)。 */
    @Volatile var lastError: String? = null
        private set

    /** 设置页写入(模块进程调用)。返回是否成功,失败原因见 [lastError]。 */
    fun set(key: String, value: Boolean): Boolean {
        return try {
            val dir = sharedDir()
            if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
                lastError = "无法创建目录 ${dir.absolutePath}"
                return false
            }
            val p = Properties()
            val f = configFile()
            if (f.exists()) f.inputStream().use { p.load(it.reader(Charsets.UTF_8)) }
            p.setProperty(key, value.toString())
            f.outputStream().use { p.store(it.writer(Charsets.UTF_8), "KuBox config") }
            cache = null
            cacheMtime = -1L
            lastCheckMs = 0L
            lastError = null
            true
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            false
        }
    }

    fun defaults(): Map<String, Boolean> = DEFAULTS
}
