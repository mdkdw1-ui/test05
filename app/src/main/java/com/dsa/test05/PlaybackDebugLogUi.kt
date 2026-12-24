package com.dsa.test05

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

object PlaybackDebugLogUi {
    fun showDialog(activity: Activity, summary: String) {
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
            addView(scroll)
        }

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
