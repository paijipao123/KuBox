package simple.hook.kubox.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import simple.hook.kubox.core.KuLog
import simple.hook.kubox.core.Prefs
import java.io.File

/**
 * 内置日志查看页:按文件查看、关键词过滤、复制、分享。
 * 日志由酷狗进程写入共享目录,本页直接读(需文件访问权限,设置页引导)。
 */
class LogViewerActivity : Activity() {

    private lateinit var titleView: TextView
    private lateinit var bodyView: TextView
    private lateinit var filterInput: EditText
    private var files: List<File> = emptyList()
    private var index: Int = 0
    private var rawText: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        titleView = TextView(this).apply { textSize = 15f }
        root.addView(titleView)

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(Button(this).apply {
            text = "切换文件"
            setOnClickListener {
                if (files.isNotEmpty()) {
                    index = (index + 1) % files.size
                    loadCurrent()
                }
            }
        })
        btnRow.addView(Button(this).apply {
            text = "刷新"
            setOnClickListener { refreshFiles() }
        })
        btnRow.addView(Button(this).apply {
            text = "复制"
            setOnClickListener { copyLog() }
        })
        btnRow.addView(Button(this).apply {
            text = "分享"
            setOnClickListener { shareLog() }
        })
        btnRow.addView(Button(this).apply {
            text = "清除日志"
            setOnClickListener { clearLogs() }
        })
        root.addView(btnRow)

        filterInput = EditText(this).apply {
            hint = "关键词过滤(如 BottomTab / Erlou / E/)"
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) = applyFilter()
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        root.addView(filterInput)

        bodyView = TextView(this).apply {
            textSize = 11f
            setTextIsSelectable(true)
        }
        root.addView(
            ScrollView(this).apply { addView(bodyView) },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        setContentView(root)
        refreshFiles()
    }

    private fun refreshFiles() {
        val dir = Prefs.logDir()
        files = try {
            dir.listFiles()
                ?.filter { it.isFile && it.name.startsWith("kubox-") }
                ?.sortedByDescending { it.lastModified() }
                ?: emptyList()
        } catch (t: Throwable) {
            emptyList()
        }
        index = 0
        loadCurrent()
    }

    private fun loadCurrent() {
        val f = files.getOrNull(index)
        if (f == null) {
            titleView.text = "暂无日志\n目录:${Prefs.logDir().absolutePath}\n" +
                "(确认已授予文件访问权限,且酷狗已启动过)"
            rawText = ""
            bodyView.text = ""
            return
        }
        titleView.text = "${f.name}  (${index + 1}/${files.size},${f.length() / 1024} KB)"
        rawText = try {
            // 只读尾部 512KB(RandomAccessFile seek),不全量读入内存
            val maxTail = 512 * 1024
            java.io.RandomAccessFile(f, "r").use { raf ->
                val len = raf.length()
                val start = if (len > maxTail) len - maxTail else 0L
                raf.seek(start)
                val buf = ByteArray((len - start).toInt())
                raf.readFully(buf)
                String(buf, Charsets.UTF_8)
            }
        } catch (t: Throwable) {
            "读取失败:${t.message}(可能未授予文件访问权限)"
        }
        applyFilter()
    }

    private fun applyFilter() {
        val kw = filterInput.text.toString().trim()
        bodyView.text = if (kw.isEmpty()) rawText
        else rawText.lineSequence().filter { it.contains(kw, ignoreCase = true) }
            .joinToString("\n")
    }

    private fun clearLogs() {
        val n = KuLog.clearLogs()
        Toast.makeText(
            this,
            when {
                n > 0 -> "已清除 $n 个日志文件"
                n == 0 -> "没有日志文件可清"
                else -> "清除失败(可能未授予文件访问权限)"
            },
            Toast.LENGTH_SHORT
        ).show()
        refreshFiles()
    }

    private fun copyLog() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("KuBox日志", bodyView.text))
        Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
    }

    private fun shareLog() {
        val text = bodyView.text.toString()
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "KuBox 日志 ${files.getOrNull(index)?.name ?: ""}")
            putExtra(Intent.EXTRA_TEXT, if (text.length > 100_000) text.takeLast(100_000) else text)
        }
        startActivity(Intent.createChooser(intent, "分享日志"))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
}
