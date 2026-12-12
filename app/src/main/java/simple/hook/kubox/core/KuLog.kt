package simple.hook.kubox.core

import android.os.Process
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * KuBox 内置日志:模块自己落盘、自己查看,不依赖 LSPosed 导出。
 *
 * - 位置:[Prefs.logDir] = /sdcard/Android/media/com.kugou.android/KuBox/logs/
 * - 分级 D/I/W/E;DEBUG 默认关(设置页开关),总开关默认开;
 * - 按天分文件 kubox-yyyyMMdd.log,单文件超 2MB 滚动为 .1,保留 7 天自动清理;
 * - hook 命中计数:count(tag) 累计,每满 100 次汇总一行,便于对照「装了没生效」;
 * - 异步单线程写盘,hook 热路径只入队;任何异常都吞掉,绝不影响宿主。
 * - 日志不记账号/token/歌单,只记类名、方法、开关状态与异常栈。
 */
object KuLog {

    private const val MAX_FILE_BYTES = 2L * 1024 * 1024
    private const val KEEP_DAYS = 7
    private const val COUNT_SUMMARY_EVERY = 100L

    /**
     * 有界队列:日志洪水时丢弃新日志而不是无限堆积拖死宿主
     * (v0.2.0 GlassDock 误 hook View.onAttachedToWindow 时的教训)。
     */
    private val executor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(512),
        { r -> Thread(r, "KuBox-Log").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardPolicy()
    )
    private val counters = ConcurrentHashMap<String, AtomicLong>()
    /** 上次清理的日期(yyyyMMdd);跨天后重新清理,不只跑进程首日。 */
    @Volatile private var lastCleanupDay = ""

    private fun ts(): String =
        SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())

    private fun todayFile(): File {
        val day = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        return File(Prefs.logDir(), "kubox-$day.log")
    }

    fun d(tag: String, msg: String) {
        if (!Prefs.get(Prefs.KEY_LOG_DEBUG)) return
        write("D", tag, msg)
    }

    fun i(tag: String, msg: String) = write("I", tag, msg)
    fun w(tag: String, msg: String) = write("W", tag, msg)
    fun e(tag: String, msg: String, t: Throwable? = null) =
        write("E", tag, if (t == null) msg else "$msg | ${t.javaClass.name}: ${t.message}")

    /** hook 命中/拦截计数,定期汇总落盘。 */
    fun count(tag: String) {
        val n = counters.getOrPut(tag) { AtomicLong(0) }.incrementAndGet()
        if (n % COUNT_SUMMARY_EVERY == 0L) {
            write("I", "Count", "$tag 累计命中 $n 次")
        }
    }

    fun counterSnapshot(): Map<String, Long> = counters.mapValues { it.value.get() }

    /**
     * 清除全部日志文件(设置页/日志查看页按钮调用,模块进程)。
     * 只删 logs 目录下 kubox-*.log*,不动配置。返回删除的文件数,
     * 失败返回 -1。酷狗进程随后写日志会自动重建文件。
     */
    fun clearLogs(): Int {
        return try {
            val dir = Prefs.logDir()
            val files = dir.listFiles()
                ?.filter { it.isFile && it.name.startsWith("kubox-") }
                ?: return 0
            var deleted = 0
            for (f in files) if (f.delete()) deleted++
            if (deleted == files.size) deleted else -1
        } catch (t: Throwable) {
            -1
        }
    }

    private fun write(level: String, tag: String, msg: String) {
        if (!Prefs.get(Prefs.KEY_LOG_ENABLED)) return
        val line = "${ts()} $level/${Process.myPid()} [$tag] $msg\n"
        try {
            executor.execute {
                try {
                    val dir = Prefs.logDir()
                    if (!dir.exists()) dir.mkdirs()
                    val day = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
                    if (day != lastCleanupDay) {
                        lastCleanupDay = day
                        cleanupOld(dir)
                    }
                    val f = todayFile()
                    if (f.exists() && f.length() > MAX_FILE_BYTES) {
                        val rolled = File(dir, f.name + ".1")
                        if (rolled.exists()) rolled.delete()
                        f.renameTo(rolled)
                    }
                    f.appendText(line, Charsets.UTF_8)
                } catch (t: Throwable) {
                    // 落盘失败静默,绝不影响宿主
                }
            }
        } catch (t: Throwable) {
            // 队列异常静默
        }
    }

    private fun cleanupOld(dir: File) {
        try {
            val cutoff = System.currentTimeMillis() - KEEP_DAYS * 24L * 60 * 60 * 1000
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("kubox-") && f.lastModified() < cutoff) {
                    f.delete()
                }
            }
        } catch (t: Throwable) {
            // ignore
        }
    }
}
