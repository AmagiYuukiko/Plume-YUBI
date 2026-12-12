package com.yg.frenchasr.ui

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.yg.frenchasr.R
import com.yg.frenchasr.cloud.ModelManager
import com.yg.frenchasr.core.AsrSettings
import com.yg.frenchasr.core.Fmt
import com.yg.frenchasr.core.ModelSpec
import com.yg.frenchasr.core.ModelSpecs
import com.yg.frenchasr.core.Ui
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「模型管理」对话框：四张模型卡片 + 断点下载/取消/删除/切换。
 *
 * 从 `MainActivity` 里整块搬出来的（原 `showModelDialog` / `modelRow` / `bindDownload` / `uiButton`），
 * 行为、文案、token 全部保持原样，只把「改设置、重载模型、刷新主界面卡片」通过回调交回 Activity：
 *  - [onUseModel]：点了「使用」，由 Activity 负责 saveSettings + applySettingsToUi + reloadModel；
 *  - [onInstalledChanged]：安装状态变了（下载完成 / 删除 / 重新扫描），Activity 刷新模型卡片；
 *  - [onToast]：轻提示，走 Activity 的 Toast。
 *
 * 对话框是短命的：每次 [show] 新建一个，内部 `refresh()` 只重建卡片列表，不影响 Activity 状态。
 */
class ModelDialogView(
    private val activity: Activity,
    private val models: ModelManager,
    private val settings: () -> AsrSettings,
    private val onUseModel: (ModelSpec) -> Unit,
    private val onInstalledChanged: () -> Unit,
    private val onToast: (String) -> Unit
) {

    /** 代码侧统一按钮工厂：颜色/字号/高度全部来自令牌 */
    private fun uiButton(text: String, primary: Boolean = false, small: Boolean = false): Button =
        Button(activity).apply {
            this.text = text
            setBackgroundResource(if (primary) R.drawable.bg_btn_primary else R.drawable.bg_btn)
            setTextColor(Ui.color(activity, if (primary) R.color.on_accent else R.color.text))
            Ui.textSize(this, R.dimen.fs_body_s)
            minHeight = Ui.dim(activity, if (small) R.dimen.btn_h_sm else R.dimen.btn_h)
            minWidth = 0
            stateListAnimator = null
            Ui.pad(this, 12, 0, 12, 0)
        }

    fun show() {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            Ui.pad(this, 20, 16, 20, 8)
        }
        val intro = TextView(activity).apply {
            text = "任选一个模型即可，不用全装：想最准用「Cohere」，想省内存用「Canary」，" +
                "要术语热词用「Qwen」，要中英流式用「Zipformer」，要事后精修用「Whisper」。\n" +
                "支持直接点开网盘 .yubipack 离线包导入，在线下载默认走国内魔搭镜像（支持断点续传）。"
            setTextColor(Ui.color(activity, R.color.text_soft))
            Ui.textSize(this, R.dimen.fs_body_s)
            setLineSpacing(Ui.dp(activity, 3f).toFloat(), 1f)
        }
        box.addView(intro)
        val title = TextView(activity).apply {
            text = "存放目录：${models.root.absolutePath}"
            setTextColor(Ui.color(activity, R.color.text_dim))
            Ui.textSize(this, R.dimen.fs_caption)
            setPadding(0, Ui.dim(activity, R.dimen.space_2), 0, 0)
        }
        box.addView(title)
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        box.addView(rows)

        fun refresh() {
            rows.removeAllViews()
            val current = settings()
            // 使用中的模型置顶，其次已下载好的，最后是还没下的
            val ordered = ModelSpecs.all.sortedWith(
                compareBy(
                    { if (it.id == current.modelId) 0 else 1 },
                    { if (it.resolve(models.root) != null) 0 else 1 }
                )
            )
            for (spec in ordered) {
                rows.addView(modelRow(spec) { refresh() })
            }
        }
        refresh()

        // 模型列表较长，放进固定高度的可滚动容器，并常显滚动条
        val scroller = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
            scrollBarSize = Ui.dp(activity, 6f)
            isFillViewport = true
            addView(box)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.60f).toInt()
            )
        }

        AlertDialog.Builder(activity)
            .setTitle("模型管理")
            .setView(scroller)
            .setPositiveButton("重新扫描") { _, _ ->
                refresh()
                onInstalledChanged()
                onToast("已重新扫描目录")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    // 模型卡片：收起时只有「名字 + 标签 + 一行表现」，点「详情」才展开长文案
    private fun modelRow(spec: ModelSpec, onChange: () -> Unit): View {
        val st = models.status(spec)
        val current = settings()
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            Ui.pad(this, 16, 14, 16, 14)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Ui.dim(activity, R.dimen.space_3)
            }
        }

        // ① 名字 + 状态胶囊（同一行，省掉一整行）
        val head = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(activity).apply {
            text = spec.label
            setTextColor(Ui.color(activity, R.color.text))
            Ui.textSize(this, R.dimen.fs_body)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val stateText = when (st.state) {
            ModelManager.State.READY -> "已就绪"
            ModelManager.State.PARTIAL -> "不完整"
            ModelManager.State.MISSING -> "未安装"
        }
        val status = TextView(activity).apply {
            setBackgroundResource(if (st.state == ModelManager.State.READY) R.drawable.bg_pill_ok else R.drawable.bg_pill_warn)
            Ui.pill(this, if (st.state == ModelManager.State.READY) Ui.Tone.OK else Ui.Tone.WARN, stateText)
            Ui.textSize(this, R.dimen.fs_micro)
            Ui.pad(this, 8, 3, 8, 3)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = Ui.dim(activity, R.dimen.space_2)
            }
        }
        head.addView(status)
        wrap.addView(head)

        // ② 标签行：最准 / 锁语言 / 3.5GB，扫一眼就能横向对比
        val tagsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, Ui.dim(activity, R.dimen.space_2), 0, 0)
        }
        for (tag in spec.tags) {
            tagsRow.addView(TextView(activity).apply {
                text = tag
                setTextColor(Ui.color(activity, R.color.accent))
                Ui.textSize(this, R.dimen.fs_micro)
                setBackgroundResource(R.drawable.bg_pill_accent)
                Ui.pad(this, 8, 3, 8, 3)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = Ui.dim(activity, R.dimen.space_2) }
            })
        }
        if (spec.id == current.modelId) {
            tagsRow.addView(TextView(activity).apply {
                text = "当前"
                Ui.pill(this, Ui.Tone.OK, "当前")
                Ui.textSize(this, R.dimen.fs_micro)
                Ui.pad(this, 8, 3, 8, 3)
            })
        }
        wrap.addView(tagsRow)

        // ③ 一行表现：体积 · 内存 · 是否可锁语言
        wrap.addView(TextView(activity).apply {
            text = spec.summaryText()
            setTextColor(Ui.color(activity, R.color.text_soft))
            Ui.textSize(this, R.dimen.fs_body_s)
            setPadding(0, Ui.dim(activity, R.dimen.space_2), 0, 0)
        })

        // ④ 详情开关 + 折叠区
        val detail = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, Ui.dim(activity, R.dimen.space_2), 0, 0)
        }
        detail.addView(TextView(activity).apply {
            text = spec.tagline
            setTextColor(Ui.color(activity, R.color.text_soft))
            Ui.textSize(this, R.dimen.fs_body_s)
            setLineSpacing(Ui.dp(activity, 2f).toFloat(), 1f)
        })
        detail.addView(TextView(activity).apply {
            text = "压缩 ${spec.packedMb} MB → 解压后约 ${spec.unpackedMb} MB · ${spec.ramText()}"
            setTextColor(Ui.color(activity, R.color.text_dim))
            Ui.textSize(this, R.dimen.fs_caption)
            setPadding(0, Ui.dim(activity, R.dimen.space_1), 0, 0)
        })
        detail.addView(TextView(activity).apply {
            text = spec.abilityText()
            setTextColor(Ui.color(activity, R.color.text_dim))
            Ui.textSize(this, R.dimen.fs_caption)
            setPadding(0, Ui.dim(activity, R.dimen.space_1), 0, 0)
        })
        detail.addView(TextView(activity).apply {
            text = spec.note
            setTextColor(Ui.color(activity, R.color.text_dim))
            Ui.textSize(this, R.dimen.fs_caption)
            setPadding(0, Ui.dim(activity, R.dimen.space_1), 0, 0)
        })
        if (spec.ramMb >= 3000) {
            detail.addView(TextView(activity).apply {
                text = "常驻内存约 ${(spec.ramMb / 1000.0)} GB，8 GB 机型可能被系统杀掉，建议 12 GB 以上再下"
                setTextColor(Ui.color(activity, R.color.warn))
                Ui.textSize(this, R.dimen.fs_caption)
                setBackgroundResource(R.drawable.bg_pill_warn)
                Ui.pad(this, 10, 7, 10, 7)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = Ui.dim(activity, R.dimen.space_2)
                }
            })
        }

        val toggle = TextView(activity).apply {
            text = "详情 ▾"
            setTextColor(Ui.color(activity, R.color.accent))
            Ui.textSize(this, R.dimen.fs_caption)
            setPadding(0, Ui.dim(activity, R.dimen.space_2), 0, 0)
            isClickable = true
            setOnClickListener {
                val show = detail.visibility != View.VISIBLE
                detail.visibility = if (show) View.VISIBLE else View.GONE
                text = if (show) "收起 ▴" else "详情 ▾"
            }
        }
        wrap.addView(toggle)
        wrap.addView(detail)

        // ⑤ 操作按钮
        val btns = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, Ui.dim(activity, R.dimen.space_3), 0, 0)
        }
        val dlBtn = uiButton(
            when (st.state) {
                ModelManager.State.READY -> "重新下载"
                ModelManager.State.PARTIAL -> "继续下载"
                ModelManager.State.MISSING -> "下载"
            },
            primary = true, small = true
        )
        if (st.state != ModelManager.State.READY) {
            btns.addView(dlBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        } else {
            btns.addView(uiButton(if (spec.id == current.modelId) "使用中" else "使用", primary = true, small = true).apply {
                isEnabled = spec.id != current.modelId
                setOnClickListener {
                    onUseModel(spec)
                    onChange()
                }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            btns.addView(uiButton("删除", small = true).apply {
                setOnClickListener {
                    models.delete(spec)
                    onChange()
                    onInstalledChanged()
                    onToast("已删除 ${spec.short}")
                }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = Ui.dim(activity, R.dimen.space_2)
            })
        }
        wrap.addView(btns)

        bindDownload(spec, status, dlBtn, onChange)
        return wrap
    }

    /** 下载按钮：未开始→下载；下载中→取消；失败→重试；完成后→重新下载 */
    private fun bindDownload(spec: ModelSpec, statusView: TextView, btn: Button, onChange: () -> Unit) {
        var job: ModelManager.Job? = null
        // 取消是用户主动行为，onDone 回来的 ok=false 不能报成失败
        val cancelRequested = AtomicBoolean(false)
        btn.setOnClickListener {
            val running = job
            if (running != null) {
                cancelRequested.set(true)
                running.cancel()
                job = null
                btn.text = "继续下载"
                Ui.pill(statusView, Ui.Tone.WARN, "已取消（已下载部分会保留，可续传）")
                onChange()
                return@setOnClickListener
            }
            cancelRequested.set(false)
            btn.text = "取消"
            Ui.pill(statusView, Ui.Tone.ACCENT, "准备下载…")
            job = models.download(
                spec,
                onProgress = { done, total, speed, stage ->
                    activity.runOnUiThread {
                        val pct = if (total > 0) (done * 100 / total) else 0
                        Ui.pill(statusView, Ui.Tone.ACCENT, "$stage $pct% · ${Fmt.mb(done)} / ${if (total > 0) Fmt.mb(total) else "?"} · $speed")
                    }
                },
                onDone = { ok, msg ->
                    activity.runOnUiThread {
                        val cancelled = cancelRequested.getAndSet(false)
                        job = null
                        btn.text = when {
                            cancelled -> "继续下载"
                            ok -> "重新下载"
                            else -> "重试"
                        }
                        Ui.pill(
                            statusView,
                            when {
                                cancelled -> Ui.Tone.WARN
                                ok -> Ui.Tone.OK
                                else -> Ui.Tone.ERR
                            },
                            msg
                        )
                        onChange()
                        onInstalledChanged()
                        if (ok && !cancelled) onToast("${spec.short} 已就绪，点「使用」即可切换")
                    }
                }
            ).start()
        }
    }
}
