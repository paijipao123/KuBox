package simple.hook.kubox.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import simple.hook.kubox.core.KuLog
import simple.hook.kubox.core.Prefs

/**
 * KuBox 设置页:内置功能开关(WAuxiliary/WeKit 式),无插件导入。
 * 配置写共享目录 config.prop,酷狗进程实时读(玻璃底栏挂载状态需重启酷狗生效)。
 */
class SettingsActivity : Activity() {

    private data class Item(val key: String, val title: String, val desc: String)

    private val items = listOf(
        Item(Prefs.KEY_BLOCK_MINE_PULL, "屏蔽「我的」页下滑金币中心", "下拉手势不成立,不再打开金币中心"),
        Item(Prefs.KEY_BLOCK_ERLOU, "屏蔽首页二楼", "听页下拉二楼(金币/任务聚合),默认关,按需开"),
        Item(Prefs.KEY_HIDE_VIP_TAB, "隐藏「会员专区」tab", "只隐藏底栏入口,不影响 SVIP 权益"),
        Item(Prefs.KEY_HIDE_SHORTPLAY_TAB, "隐藏「视频」tab", "只隐藏底栏入口"),
        Item(Prefs.KEY_GLASS_DOCK, "悬浮胶囊液态玻璃底栏", "胶囊贴底、播放条上移,改后需重启酷狗"),
        Item(Prefs.KEY_HIDE_TOP_TAB, "隐藏首页顶部 tab 栏", "刷歌/推荐/乐库/AI唱那一栏,关掉恢复显示"),
        Item(Prefs.KEY_THEME_ENABLED, "自定义主题美化", "第一期占位框架,覆盖逻辑后续版本"),
        Item(Prefs.KEY_LOG_ENABLED, "内置日志", "写到酷狗目录 KuBox/logs,不依赖 LSPosed 导出"),
        Item(Prefs.KEY_LOG_DEBUG, "DEBUG 日志", "更详细的定位/命中记录,默认关")
    )

    private var bannerText: TextView? = null
    private var bannerButton: Button? = null
    private val switches = mutableListOf<Pair<Item, Switch>>()
    /** 程序化改开关状态时抑制监听,避免回滚/刷新触发重复写入。 */
    private var suppressSwitchEvents = false

    override fun onResume() {
        super.onResume()
        // 从系统权限页返回后必须重查:授权状态可能已变(v0.1.0 只在 onCreate
        // 查一次,授权后警告条不消失)。同时按配置文件刷新各开关状态。
        refreshPermissionBanner()
        suppressSwitchEvents = true
        for ((item, sw) in switches) sw.isChecked = Prefs.get(item.key)
        suppressSwitchEvents = false
    }

    private fun refreshPermissionBanner() {
        val show = !hasFileAccess()
        bannerText?.visibility = if (show) View.VISIBLE else View.GONE
        bannerButton?.visibility = if (show) View.VISIBLE else View.GONE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }

        root.addView(TextView(this).apply {
            text = "KuBox"
            textSize = 26f
        })
        root.addView(TextView(this).apply {
            text = "酷狗音乐 UI 净化 · 功能全部内置,逐项开关"
            textSize = 13f
            setPadding(0, dp(4), 0, dp(16))
        })

        // 警告条常驻视图树,显隐由 refreshPermissionBanner 按实时权限状态控制
        bannerText = TextView(this).apply {
            text = "⚠ 未授予「所有文件访问」权限,开关无法写入共享配置。点下方按钮开启一次即可。"
            textSize = 13f
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(bannerText)
        bannerButton = Button(this).apply {
            text = "授予文件访问权限"
            setOnClickListener { requestFileAccess() }
        }
        root.addView(bannerButton)
        refreshPermissionBanner()

        for (item in items) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(10), 0, dp(10))
            }
            val sw = Switch(this).apply {
                text = item.title
                textSize = 16f
                isChecked = Prefs.get(item.key)
                setOnCheckedChangeListener { _, checked ->
                    if (suppressSwitchEvents) return@setOnCheckedChangeListener
                    if (Prefs.set(item.key, checked)) {
                        toast("${item.title} ${if (checked) "已开启" else "已关闭"}")
                    } else {
                        val why = Prefs.lastError
                        toast(
                            if (!hasFileAccess()) "写入失败,请先授予文件访问权限"
                            else "写入失败${if (why != null) ":$why" else ""}"
                        )
                        suppressSwitchEvents = true
                        isChecked = !checked
                        suppressSwitchEvents = false
                    }
                }
            }
            switches.add(item to sw)
            row.addView(sw)
            row.addView(TextView(this).apply {
                text = item.desc
                textSize = 12f
                setPadding(dp(4), dp(2), 0, 0)
            })
            root.addView(row)
        }

        root.addView(Button(this).apply {
            text = "查看内置日志"
            setOnClickListener {
                startActivity(Intent(this@SettingsActivity, LogViewerActivity::class.java))
            }
        })
        root.addView(Button(this).apply {
            text = "清除日志"
            setOnClickListener {
                val n = KuLog.clearLogs()
                toast(
                    when {
                        n > 0 -> "已清除 $n 个日志文件"
                        n == 0 -> "没有日志文件可清"
                        else -> "清除失败(可能未授予文件访问权限)"
                    }
                )
            }
        })
        root.addView(TextView(this).apply {
            text = "\n配置与日志目录:\n${Prefs.sharedDir().absolutePath}\n" +
                "改开关后酷狗内即时生效(玻璃底栏需重启酷狗)。\n" +
                "适配酷狗 20.9.4;只做 UI 净化,不碰会员/金币/播放。"
            textSize = 12f
            setPadding(0, dp(16), 0, 0)
        })

        setContentView(ScrollView(this).apply {
            addView(
                root,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        })
    }

    private fun hasFileAccess(): Boolean =
        Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()

    private fun requestFileAccess() {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } catch (t: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (ignored: Throwable) {
                toast("无法打开权限设置,请手动到系统设置开启")
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
}
