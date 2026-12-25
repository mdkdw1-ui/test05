package com.dsa.test05

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

object PlaybackDebugLogUi {

    /**
     * v1.42: [hint] (실패 원인·조치 요약) 를 맨 위에 보여주고, [onRetry] 가 있으면 "이 영상 다시 시도" 버튼을 답니다.
     * 기존 호출(인자 2개)도 그대로 동작하도록 기본값을 둡니다.
     */
    fun showDialog(
        activity: Activity,
        summary: String,
        hint: String = "",
        onRetry: (() -> Unit)? = null
    ) {
        val version = try {
            activity.packageManager.getPackageInfo(activity.packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }
        val safeSummary = summary.ifBlank { "진단 정보가 없습니다" }
        val fullText = PlaybackDebugLog.dump(safeSummary, version)
        val pad = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 14f, activity.resources.displayMetrics
        ).toInt()

        val tv = TextView(activity).apply {
            text = fullText
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(Color.parseColor("#E5E7EB"))
            setBackgroundColor(Color.parseColor("#111827"))
            setPadding(pad, pad, pad, pad)
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(activity).apply {
            addView(tv)
        }
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        if (hint.isNotBlank()) {
            val hintView = TextView(activity).apply {
                text = hint
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(Color.parseColor("#FDE68A"))
                setBackgroundColor(Color.parseColor("#1F2937"))
                setPadding(pad, pad, pad, pad)
                setLineSpacing(0f, 1.15f)
            }
            wrap.addView(hintView)
        }
        if (onRetry != null) {
            val retryBtn = Button(activity).apply {
                text = "↻ 이 영상 다시 시도"
                setOnClickListener {
                    // 다이얼로그를 닫고 재시도합니다.
                    (this@apply.tag as? AlertDialog)?.dismiss()
                    onRetry()
                }
            }
            wrap.addView(retryBtn)
        }
        wrap.addView(scroll)

        val dialog = AlertDialog.Builder(activity)
            .setTitle("재생 진단 · 상세 로그")
            .setView(wrap)
            .setPositiveButton("전체 복사") { _, _ ->
                copyText(activity, "test05 상세 진단", fullText, "상세 로그를 복사했습니다")
            }
            .setNeutralButton("요약 복사") { _, _ ->
                copyText(activity, "test05 진단", safeSummary, "요약 로그를 복사했습니다")
            }
            .setNegativeButton("닫기", null)
            .create()

        // 다시 시도 버튼이 이 다이얼로그를 닫을 수 있게 연결합니다.
        if (onRetry != null) {
            for (i in 0 until wrap.childCount) {
                val child = wrap.getChildAt(i)
                if (child is Button && child.text.toString().startsWith("↻")) child.tag = dialog
            }
        }

        dialog.setOnShowListener {
            tv.setOnLongClickListener {
                copyText(activity, "test05 상세 진단", fullText, "상세 로그를 복사했습니다")
                true
            }
        }
        dialog.show()
    }

    private fun copyText(ctx: Context, label: String, text: String, okMsg: String) {
        try {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            Toast.makeText(ctx, okMsg, Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(ctx, "복사하지 못했습니다", Toast.LENGTH_SHORT).show()
        }
    }
}
