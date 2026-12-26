package com.dsa.test05

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object PlaybackDebugLogUi {

    /**
     * v1.42: [hint] (실패 원인·조치 요약) 를 맨 위에 보여주고, [onRetry] 가 있으면 "이 영상 다시 시도" 버튼을 답니다.
     * 기존 호출(인자 2개)도 그대로 동작하도록 기본값을 둡니다.
     *
     * v1.44: 복사·공유 버튼을 다이얼로그 본문에 추가했습니다.
     *  - 📄 .txt 파일 공유: cacheDir/debug_logs/test05-log-<videoId>-<yyyyMMdd-HHmmss>.txt 로 전체 로그를 저장해
     *    시스템 공유 시트(FileProvider + ACTION_SEND)로 첨부 전송 → 채팅 글자 수 한도와 무관하게 1줄도 안 잘림.
     *  - 핵심 로그 복사: 1,500자 이내 핵심 요약 + 핵심 이벤트만 압축 → 채팅에 붙여도 안 잘림.
     *  - 전체 복사: 제한 없이 전체(잘림 없음) + 토스트 "복사됨 (N줄 / M자)".
     *  - 요약 복사: 요약 한 줄.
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

        val tiny = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 4f, activity.resources.displayMetrics
        ).toInt()

        fun actionButton(label: String, onClick: () -> Unit): Button =
            Button(activity).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(tiny, tiny, tiny, tiny)
                isAllCaps = false
                setOnClickListener { onClick() }
            }

        fun addRow(left: Button, right: Button) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            row.addView(left, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(right, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            wrap.addView(row)
        }

        val coreBtn = actionButton("핵심 로그 복사") {
            val coreText = PlaybackDebugLog.buildCoreLog(safeSummary, PlaybackDebugLog.snapshot(), version)
            copyText(activity, "test05 핵심 로그", coreText, "핵심 로그 복사됨")
        }
        val fullBtn = actionButton("전체 복사") {
            copyText(activity, "test05 상세 진단", fullText, "복사됨")
        }
        val shareBtn = actionButton("📄 .txt 파일 공유") {
            shareLogFile(activity, safeSummary, fullText)
        }
        val summaryBtn = actionButton("요약 복사") {
            copyText(activity, "test05 진단", safeSummary, "요약 복사됨")
        }
        addRow(coreBtn, fullBtn)
        addRow(shareBtn, summaryBtn)
        wrap.addView(scroll)

        val dialog = AlertDialog.Builder(activity)
            .setTitle("재생 진단 · 상세 로그")
            .setView(wrap)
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
                copyText(activity, "test05 상세 진단", fullText, "복사됨")
                true
            }
        }
        dialog.show()
    }

    /** 전체 로그 문자열을 UTF-8 .txt 파일로 저장하고 시스템 공유 시트로 첨부합니다. */
    private fun shareLogFile(activity: Activity, summary: String, fullText: String): Boolean {
        return try {
            val dir = File(activity.cacheDir, "debug_logs")
            if (!dir.exists()) dir.mkdirs()
            val videoId = PlaybackDebugLog.extractVideoId(summary)
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val file = File(dir, PlaybackDebugLog.exportFileName(videoId, stamp))
            file.writeText(fullText, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(
                activity,
                activity.packageName + ".fileprovider",
                file
            )
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, file.name)
                putExtra(Intent.EXTRA_TITLE, file.name)
                clipData = ClipData.newUri(activity.contentResolver, file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(send, "로그 파일 공유").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(chooser)
            val st = PlaybackDebugLog.statsOf(fullText)
            Toast.makeText(
                activity,
                "로그 파일 저장 · ${st.lines}줄 / ${st.chars}자 (${file.name})",
                Toast.LENGTH_LONG
            ).show()
            true
        } catch (_: Exception) {
            Toast.makeText(activity, "로그 파일을 공유하지 못했습니다", Toast.LENGTH_SHORT).show()
            false
        }
    }

    private fun copyText(ctx: Context, label: String, text: String, okPrefix: String) {
        try {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            val st = PlaybackDebugLog.statsOf(text)
            Toast.makeText(ctx, "$okPrefix (${st.lines}줄 / ${st.chars}자)", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(ctx, "복사하지 못했습니다", Toast.LENGTH_SHORT).show()
        }
    }
}
