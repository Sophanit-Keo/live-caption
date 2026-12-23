package com.livecaption.app

import android.content.Context
import kotlinx.coroutines.delay
import org.vosk.SpeakerModel
import java.io.IOException

/** The models that translate speech on the phone, without internet. (Tests put others in their place.) */
open class OfflineModels(private val context: Context) {

    /** Something to download once. */
    class Model(
        val sizeMb: Int,
        val isInstalled: suspend () -> Boolean,
        /** Downloads it, or what is still missing of it. Not every model tells the percentage, and a negative one means unpacking. */
        val download: suspend (onProgress: (Int) -> Unit) -> Unit,
    )

    /** What it takes to translate text from [source]'s language into [target]; null if the phone can't. */
    open fun forText(source: SpeechLanguage, target: TargetLanguage): List<Model>? = when {
        source.translateTag == target.tag -> null
        target.tag == TargetLanguage.KHMER -> listOf(
            Model(
                OfflineKhmerTranslator.SIZE_MB,
                { OfflineKhmerTranslator.isInstalled(context) },
                { OfflineKhmerTranslator.download(context, it) },
            ),
        )
        target.mlKit != null -> listOf(source.translateTag, target.mlKit).filter { it != MlKitTranslator.BUILT_IN }.map { tag ->
            Model(MlKitTranslator.SIZE_MB, { MlKitTranslator.isInstalled(tag) }, { MlKitTranslator.download(context, tag) })
        }
        else -> null
    }

    /** What it takes to translate [source] speech into [target]; null if the phone can't. */
    fun forSpeech(source: SpeechLanguage, target: TargetLanguage): List<Model>? {
        val speech = Model(source.sizeMb, { ModelManager.isInstalled(context, source) }, { ModelManager.ensure(context, source, it) })
        return forText(source, target)?.let { listOf(speech) + it }
    }

    /** Downloads what it takes to recognize [language], unless it is there; [onProgress] is as for [ModelManager.ensure]. */
    open suspend fun fetchSpeech(language: SpeechLanguage, onProgress: (Int) -> Unit) {
        ModelManager.ensure(context, language, onProgress)
    }

    /** Recognizes [language], and tells speakers apart with the model [speakers], if given. */
    open suspend fun speech(language: SpeechLanguage, speakers: SpeakerModel? = null): SpeechToText =
        VoskSpeech.open(ModelManager.ensure(context, language) {}, speakers)

    /** Translates from [source]'s language into [target] with these models. */
    open fun translator(source: SpeechLanguage, target: TargetLanguage): TextTranslator =
        if (target.tag == TargetLanguage.KHMER) OfflineKhmerTranslator(context, source.translateTag)
        else MlKitTranslator(context, source.translateTag, target.mlKit!!)

    companion object {
        /** Tries after a download was cut off, unless it got any further meanwhile. */
        private const val RETRIES = 5
        private const val RETRY_AFTER_MS = 2_000L

        /** Whether [models] can be used without internet. */
        suspend fun areInstalled(models: List<Model>?) = models != null && models.all { it.isInstalled() }

        /**
         * Downloads what is missing of [models]; [onProgress] gets the percentage of all of it.
         * What was cut off goes on where it stopped, for as long as that leads anywhere.
         */
        suspend fun download(models: List<Model>, onProgress: (Int) -> Unit) {
            val missing = models.filterNot { it.isInstalled() }
            val totalMb = missing.sumOf { it.sizeMb }
            var doneMb = 0
            var reached = 0
            var failures = 0
            for (model in missing) {
                while (true) {
                    try {
                        model.download { percent ->
                            val all = (doneMb * 100 + model.sizeMb * percent) / totalMb
                            if (all <= reached) return@download
                            reached = all
                            failures = 0
                            onProgress(all)
                        }
                        break
                    } catch (e: IOException) {
                        if (e is DamagedDownloadException || failures == RETRIES) throw e
                        delay(RETRY_AFTER_MS * ++failures)
                    }
                }
                doneMb += model.sizeMb
                reached = doneMb * 100 / totalMb
                onProgress(reached)
            }
        }
    }
}
