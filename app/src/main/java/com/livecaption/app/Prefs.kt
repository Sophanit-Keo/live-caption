package com.livecaption.app

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Calls [onChange] (main thread) whenever a setting changes; returns a handle for [unwatch]. */
    fun watch(onChange: (key: String?) -> Unit): SharedPreferences.OnSharedPreferenceChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key -> onChange(key) }
            .also { sp.registerOnSharedPreferenceChangeListener(it) }

    fun unwatch(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        sp.unregisterOnSharedPreferenceChangeListener(listener)

    init {
        // Version 0.1 stored the Khmer engine inside the language choice.
        when (sp.getString("targetTag", "")) {
            "km-gemini" -> sp.edit { putString("targetTag", "km"); putString("engine", TranslationEngine.GEMINI.name) }
            "km-offline" -> sp.edit { putString("targetTag", "km"); putString("engine", TranslationEngine.OFFLINE.name) }
        }
    }

    /** The language that is spoken: a [SpeechLanguage.modelName]. */
    var sourceModel: String
        get() = sp.getString("sourceModel", null) ?: SpeechLanguage.ALL[0].modelName
        set(v) = chooseLanguages(v, targetTag)

    /**
     * The language that the user wants translations in (see [TargetLanguage.tag]), or empty for captions
     * without translation. Not every engine has it: [target] is what the chosen one does.
     */
    var targetTag: String
        get() = sp.getString("targetTag", "") ?: ""
        set(v) = chooseLanguages(sourceModel, v)

    /** Changes both together, so that nobody gets to see one old and one new. */
    fun chooseLanguages(source: String, target: String) {
        fun newestFirst(new: String, old: String, before: List<String>) =
            (listOf(new, old) + before).filter { it.isNotEmpty() }.distinct().take(MAX_RECENT).joinToString(",")
        val oldSource = sourceModel
        val oldTarget = targetTag
        sp.edit {
            if (source != oldSource) {
                putString("sourceModel", source)
                putString("recentSources", newestFirst(source, oldSource, recentSources))
            }
            if (target != oldTarget) {
                putString("targetTag", target)
                putString("recentTargets", newestFirst(target, oldTarget, recentTargets))
            }
        }
    }

    /** The languages chosen last, newest first: the user often goes back and forth between a few. */
    val recentSources: List<String> get() = recent("recentSources")
    val recentTargets: List<String> get() = recent("recentTargets")

    private fun recent(key: String) = sp.getString(key, null)?.split(',').orEmpty()

    /** What the chosen engine translates into; null for captions without translation. */
    val target: TargetLanguage? get() = TargetLanguage.chosen(targetTag, engine)

    /** The languages of captions with the chosen engine. */
    val languages: LanguagePair
        get() {
            val spoken = SpeechLanguage.byModelName(sourceModel)
            // Translating into the spoken language is pointless. Gemini Live finds out by itself what is spoken.
            return LanguagePair(spoken, target?.takeIf { engine == TranslationEngine.LIVE || it.tag != spoken.translateTag })
        }

    var engine: TranslationEngine
        get() = TranslationEngine.fromName(sp.getString("engine", null))
        set(v) = sp.edit { putString("engine", v.name) }

    /** The user's Gemini API key, for the Gemini and Gemini Live engines. */
    var geminiApiKey: String
        get() = sp.getString("cloudApiKey", "") ?: ""
        set(v) = sp.edit { putString("cloudApiKey", v) }

    /** The phone translates while Gemini can't be reached, if it has the models for that (Gemini engines). */
    var offlineBackup: Boolean
        get() = sp.getBoolean("offlineBackup", true)
        set(v) = sp.edit { putBoolean("offlineBackup", v) }

    var useMicrophone: Boolean
        get() = sp.getBoolean("useMicrophone", false)
        set(v) = sp.edit { putBoolean("useMicrophone", v) }

    var showOriginal: Boolean
        get() = sp.getBoolean("showOriginal", true)
        set(v) = sp.edit { putBoolean("showOriginal", v) }

    var textSizeSp: Float
        get() = sp.getFloat("textSizeSp", 20f)
        set(v) = sp.edit { putFloat("textSizeSp", v.coerceIn(MIN_TEXT_SP, MAX_TEXT_SP)) }

    var subtitleStyle: SubtitleStyle
        get() = SubtitleStyle.fromName(sp.getString("subtitleStyle", null))
        set(v) = sp.edit { putString("subtitleStyle", v.name) }

    /** Opacity of the caption box background, 0–1. */
    var boxOpacity: Float
        get() = sp.getFloat("boxOpacity", 0.7f)
        set(v) = sp.edit { putFloat("boxOpacity", v.coerceIn(0f, 1f)) }

    /** Lines of translated text shown at once. */
    var captionLines: Int
        get() = sp.getInt("captionLines", 2)
        set(v) = sp.edit { putInt("captionLines", v.coerceIn(1, 4)) }

    var centered: Boolean
        get() = sp.getBoolean("centered", true)
        set(v) = sp.edit { putBoolean("centered", v) }

    /** Each sentence on its own line(s), instead of one running text. */
    var sentenceMode: Boolean
        get() = sp.getBoolean("sentenceMode", true)
        set(v) = sp.edit { putBoolean("sentenceMode", v) }

    /** Distance of the caption box from the bottom of the screen, in pixels; -1 = default. */
    var overlayY: Int
        get() = sp.getInt("overlayY", -1)
        set(v) = sp.edit { putInt("overlayY", v) }

    /** Mark who is speaking in the subtitles (man / woman / child, and a colour per speaker). */
    var showSpeakers: Boolean
        get() = sp.getBoolean("showSpeakers", true)
        set(v) = sp.edit { putBoolean("showSpeakers", v) }

    /** Tell different speakers apart with Vosk's speaker model (Offline and Gemini engines). */
    var identifySpeakers: Boolean
        get() = sp.getBoolean("identifySpeakers", true)
        set(v) = sp.edit { putBoolean("identifySpeakers", v) }

    /** The phone voice speaks lower for men and higher for women and children. */
    var matchVoice: Boolean
        get() = sp.getBoolean("matchVoice", true)
        set(v) = sp.edit { putBoolean("matchVoice", v) }

    fun appearance() = SubtitleAppearance(
        subtitleStyle, textSizeSp, boxOpacity, captionLines, centered, showOriginal, sentenceMode, showSpeakers,
    )

    /** Gemini Live: show translated text when its voice says it, instead of as soon as it arrives. */
    var syncCaptions: Boolean
        get() = sp.getBoolean("syncCaptions", true)
        set(v) = sp.edit { putBoolean("syncCaptions", v) }

    /** Make Gemini's voices louder so they stand out over the original audio. */
    var voiceBoost: Boolean
        get() = sp.getBoolean("voiceBoost", true)
        set(v) = sp.edit { putBoolean("voiceBoost", v) }

    /** Optional description of what is being watched ("a football match"), to help translation. */
    var topic: String
        get() = sp.getString("topic", "") ?: ""
        set(v) = sp.edit { putString("topic", v) }

    /** How polite the translation sounds (Gemini engines). */
    var tone: Tone
        get() = Tone.fromName(sp.getString("tone", null))
        set(v) = sp.edit { putString("tone", v.name) }

    /** The user's own names and terms, one per line; see [TranslationStyle.parseTerms] (Gemini engines). */
    var terms: String
        get() = sp.getString("terms", "") ?: ""
        set(v) = sp.edit { putString("terms", v) }

    fun translationStyle() = TranslationStyle(topic.trim(), tone, TranslationStyle.parseTerms(terms))

    /** Keep a transcript of each captions session on the phone (for reading, summaries, export). */
    var saveTranscripts: Boolean
        get() = sp.getBoolean("saveTranscripts", true)
        set(v) = sp.edit { putBoolean("saveTranscripts", v) }

    /** English name of the language summaries were last written in; empty = translation language. */
    var summaryLanguage: String
        get() = sp.getString("summaryLanguage", "") ?: ""
        set(v) = sp.edit { putString("summaryLanguage", v) }

    /** Speak translations aloud (with Gemini's voices, or the phone's text-to-speech). */
    var voiceEnabled: Boolean
        get() = sp.getBoolean("voiceEnabled", true)
        set(v) = sp.edit { putBoolean("voiceEnabled", v) }

    /** Speak with a natural voice from Gemini instead of the phone's (Gemini engine). */
    var naturalVoice: Boolean
        get() = sp.getBoolean("naturalVoice", false)
        set(v) = sp.edit { putBoolean("naturalVoice", v) }

    /** Who Gemini's voices sound like (Gemini Live and [naturalVoice]). */
    var voiceChoice: VoiceChoice
        get() = VoiceChoice.fromName(sp.getString("voiceChoice", null))
        set(v) = sp.edit { putString("voiceChoice", v.name) }

    /** Speech rate when a finished sentence is read aloud (1 = normal). */
    var voiceRate: Float
        get() = sp.getFloat("voiceRate", 1f)
        set(v) = sp.edit { putFloat("voiceRate", v) }

    /** Lower other apps' audio while a translation is spoken. */
    var duckOthers: Boolean
        get() = sp.getBoolean("duckOthers", true)
        set(v) = sp.edit { putBoolean("duckOthers", v) }

    /** Speak through the phone's speaker when no headphones are connected. */
    var allowSpeaker: Boolean
        get() = sp.getBoolean("allowSpeaker", false)
        set(v) = sp.edit { putBoolean("allowSpeaker", v) }

    companion object {
        const val MIN_TEXT_SP = 12f
        const val MAX_TEXT_SP = 40f
        private const val MAX_RECENT = 4

        /** The languages; running captions change to them at once. */
        val LANGUAGE_KEYS = setOf("sourceModel", "targetTag")

        /** Settings that change how captions look; applied to running captions at once. */
        val APPEARANCE_KEYS =
            setOf(
                "textSizeSp", "subtitleStyle", "boxOpacity", "captionLines", "centered", "showOriginal", "sentenceMode",
                "showSpeakers",
            )
    }
}
