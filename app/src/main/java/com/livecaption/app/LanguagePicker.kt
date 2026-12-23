package com.livecaption.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat

/**
 * The languages on the captions' toolbar: "English ▾ → Khmer ▾". A tap on one of them lists all that can
 * take its place, in the middle of the screen. What the user picks is saved in [prefs]; running captions
 * follow that. Like the captions, the list leaves the focus to the app underneath.
 */
class LanguagePicker(
    private val context: Context,
    private val prefs: Prefs,
    /** The user has opened a list, or picked something. */
    private val onUsed: () -> Unit,
) {
    /** One line of a list; [detail] is what has to be downloaded first, if anything. */
    private class Choice(val name: String, val detail: String?, val isCurrent: Boolean, val pick: () -> Unit)

    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val closeUnused = Runnable { close() }
    private var list: View? = null

    private val spoken = chip { open(R.string.spoken_language, spokenLanguages()) }
    private val arrow = text("→", 15f).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    private val target = chip { open(R.string.translate_to, targetLanguages()) }

    /** The line for the toolbar. */
    val view = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutDirection = View.LAYOUT_DIRECTION_LTR // The way the arrow points, whatever the phone's language.
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundResource(R.drawable.controls_background)
        setPadding(dp(6), 0, dp(6), 0)
        addView(spoken)
        addView(arrow)
        addView(target)
    }

    private val locale get() = context.resources.configuration.locales[0]
    private val needsSpoken get() = prefs.engine != TranslationEngine.LIVE

    /** Shows what is chosen; the line gets no wider than [width]. */
    fun update(width: Int) {
        val widest = (width - dp(48)) / if (needsSpoken) 2 else 1
        for (chip in listOf(spoken, target)) chip.maxWidth = widest
        // Gemini Live finds out by itself what is spoken.
        spoken.visibility = if (needsSpoken) View.VISIBLE else View.GONE
        val from = SpeechLanguage.byModelName(prefs.sourceModel).label
        spoken.text = withArrow(from)
        spoken.contentDescription = context.getString(R.string.control_spoken_language, from)
        val into = prefs.target?.displayName(locale)
        target.text = withArrow(into ?: context.getString(R.string.control_no_translation))
        target.contentDescription = into?.let { context.getString(R.string.control_target_language, it) }
            ?: context.getString(R.string.no_translation)
    }

    private fun withArrow(name: String) = "$name ▾"

    private fun spokenLanguages(): List<List<Choice>> {
        val current = SpeechLanguage.byModelName(prefs.sourceModel)
        fun choice(language: SpeechLanguage) = Choice(
            language.label,
            language.sizeMb.takeUnless { ModelManager.isInstalled(context, language) }?.let(::size),
            isCurrent = language == current,
        ) { prefs.sourceModel = language.modelName }
        val recent = listOf(current) + prefs.recentSources.mapNotNull { name -> SpeechLanguage.ALL.firstOrNull { it.modelName == name } }
        return groups(recent.distinct().map(::choice), SpeechLanguage.ALL.map(::choice))
    }

    private fun targetLanguages(): List<List<Choice>> {
        val current = prefs.target
        val all = TargetLanguage.offeredBy(prefs.engine, locale)
        fun choice(language: TargetLanguage?) = Choice(
            language?.displayName(locale) ?: context.getString(R.string.no_translation),
            OfflineKhmerTranslator.SIZE_MB.takeIf {
                prefs.engine == TranslationEngine.OFFLINE && language?.tag == TargetLanguage.KHMER &&
                    !OfflineKhmerTranslator.isInstalled(context)
            }?.let(::size),
            isCurrent = language == current,
        ) { prefs.targetTag = language?.tag.orEmpty() }
        val recent = listOf(current) + prefs.recentTargets.mapNotNull { tag -> all.firstOrNull { it?.tag == tag } }
        return groups(recent.distinct().map(::choice), all.map(::choice))
    }

    /** The latest languages come first, as soon as there is one to go back to. */
    private fun groups(recent: List<Choice>, all: List<Choice>) = if (recent.size > 1) listOf(recent, all) else listOf(all)

    private fun size(mb: Int) = context.getString(R.string.size_mb, mb)

    /** Lists the languages, with a line between the [groups]. */
    private fun open(title: Int, groups: List<List<Choice>>) {
        close()
        onUsed()
        val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        for ((i, group) in groups.withIndex()) {
            if (i > 0) rows.addView(line())
            group.forEach { rows.addView(row(it)) }
        }
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.panel_background)
            clipToOutline = true
            isClickable = true // Between the languages, a touch does nothing.
            ViewCompat.setAccessibilityPaneTitle(this, context.getString(title))
            addView(
                text(context.getString(title), 13f).apply {
                    setTextColor(FAINT)
                    setPadding(dp(20), dp(14), dp(20), dp(6))
                },
            )
            addView(ScrollView(context).apply { addView(rows) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        val metrics = context.resources.displayMetrics
        val size = FrameLayout.LayoutParams(
            minOf(dp(320), (metrics.widthPixels * 0.9f).toInt()), minOf(dp(480), (metrics.heightPixels * 0.8f).toInt()), Gravity.CENTER,
        )
        // It covers the screen, so that a touch next to the list closes it and nothing else.
        val cover = Cover().apply {
            setBackgroundColor(Color.argb(120, 0, 0, 0))
            setOnClickListener { close() }
            contentDescription = context.getString(R.string.control_close_list)
            addView(panel, size)
        }
        windowManager.addView(
            cover,
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT,
            ),
        )
        list = cover
        closeLater()
    }

    fun close() {
        handler.removeCallbacks(closeUnused)
        windowManager.removeView(list ?: return)
        list = null
    }

    private fun closeLater() {
        handler.removeCallbacks(closeUnused)
        handler.postDelayed(closeUnused, UNUSED_MS)
    }

    private inner class Cover : FrameLayout(context) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            closeLater()
            return super.dispatchTouchEvent(event)
        }
    }

    private fun row(choice: Choice) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)
        setPadding(dp(20), dp(8), dp(20), dp(8))
        setBackgroundResource(R.drawable.row_ripple)
        isSelected = choice.isCurrent
        val name = text(choice.name, 16f).apply { if (choice.isCurrent) typeface = Typeface.DEFAULT_BOLD }
        addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val note = if (choice.isCurrent) "✓" else choice.detail
        if (note != null) addView(text(note, 14f).apply { if (!choice.isCurrent) setTextColor(FAINT) })
        contentDescription = listOfNotNull(choice.name, choice.detail).joinToString(", ")
        setOnClickListener {
            close()
            choice.pick()
            onUsed()
        }
    }

    private fun line() = View(context).apply {
        setBackgroundColor(Color.argb(60, 255, 255, 255))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(6)
            bottomMargin = dp(6)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun chip(onClick: () -> Unit) = text("", 15f).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.MIDDLE // The arrow at the end stays.
        minHeight = dp(44)
        setPadding(dp(12), 0, dp(12), 0)
        setBackgroundResource(R.drawable.chip_ripple)
        setOnClickListener { onClick() }
    }

    private fun text(value: String, sizeSp: Float) = TextView(context).apply {
        text = value
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    private companion object {
        /** A list that was forgotten doesn't cover the screen for good. */
        const val UNUSED_MS = 30_000L
        val FAINT = Color.argb(170, 255, 255, 255)
    }
}
