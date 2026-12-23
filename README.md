# Live Caption

An Android app that shows real-time subtitles in a floating box on top of any app, translates
them, and can speak the translation into your headphones.

## Translation engines

Pick one under **Translation engine**:

| | Offline | Gemini | Gemini Live |
| --- | --- | --- | --- |
| How | Vosk speech-to-text → ML Kit (or NLLB for Khmer) | Vosk speech-to-text → Gemini text translation | Audio → Gemini 4 Live Translate → translated speech + captions |
| Spoken languages | 25 (you choose which) | 25 (you choose which) | 70+, detected automatically (Khmer included) |
| Target languages | ~59 + Khmer | ~59 + Khmer + Live languages | 78 (Khmer included) |
| Voice in headphones | Phone's text-to-speech voice | Phone's voice, or Gemini's natural voice if you turn it on | Gemini's natural voice, close to real time |
| Needs | One-time model downloads | Internet + Gemini API key | Internet + Gemini API key |
| Without internet | Works | The phone goes on by itself, once it has the models | The phone goes on by itself, once it has the models |
| What leaves the phone | Nothing that is said | Caption text | The audio, and Khmer captions with [wrong letters](#translation-quality) |

```
Offline / Gemini:  audio ─▶ Vosk ─▶ TranslationPipeline ─▶ ML Kit / NLLB / Gemini ─▶ overlay
                                                                              └──▶ phone's or Gemini's voice ─▶ headphones
Gemini Live:       audio ─▶ LiveTranslator (WebSocket) ─▶ translated speech ─▶ headphones
                                                       └─▶ both transcripts ─▶ overlay
```

**Gemini API key**: create one for free at <https://aistudio.google.com/apikey> and paste it
into the key field. Both Gemini engines work on the free tier; Google limits free keys per
minute and per day. On a paid key, Live Translate costs about $0.037 per minute of audio, and
the Gemini engine's natural voice about $0.50 per hour of speech, $1 from January 2027
(Google's pricing page, December 2026).

**Usage reports**: Google's ML Kit, which translates offline into all languages but Khmer, tells
Google how it is used: the phone's model, the app's version, the speed and the languages, for
example, but not what was said ([Google's list](https://developers.google.com/ml-kit/android-data-disclosure)).
ONNX Runtime, which calculates offline Khmer, brings a part along that would report to Microsoft.
The app leaves it out, and `ManifestTest` fails if an update of the library brings it back.

| Helping Gemini translate | Choosing its voice |
| --- | --- |
| ![Gemini settings: topic, tone and your own words](docs/screenshots/gemini-settings.png) | ![Gemini's natural voice](docs/screenshots/gemini-voice.png) |

## Changing the language

Tap the floating subtitles, then tap a language above the toolbar: on the left what is spoken, on
the right what it is translated into. The languages you used last come first. The two lists in
the app's settings do the same, also while captions run.

| Tap the subtitles, then a language | Pick another one |
| --- | --- |
| ![The languages above the toolbar](docs/screenshots/overlay-controls.png) | ![The list of languages](docs/screenshots/language-list.png) |

- **Captions don't stop**: they go on as they are until the new language is ready, which can take
  a download; a line above the subtitles shows how far it is. As the sound isn't interrupted
  either, Android doesn't ask again whether it may be captured.
- **The last sentence comes along**: if it is still on the screen, or still being translated, it
  appears in the new language (Offline and Gemini).
- **If a language can't be used**, for example because its download needs internet, a message
  says why, and the captions stay in the old one.
- **Gemini Live** finds out by itself what is spoken, so there is only one language to choose.
  The connection for the new one opens while the old one still works, and both hear the same.
  Speech that is already in the language you translate into is shown as it is, because Gemini has
  nothing to say about it.
- **Not every engine has every language**: Burmese, for example, needs Gemini. The settings say
  so when an engine doesn't have yours, and keep it for the next one that does.
- The **engine** and the **audio source** can only be changed while no captions run.

## When the internet drops

The Gemini engines need the internet. When it drops, the phone goes on listening and translating
by itself, with the models of the Offline engine, and Gemini takes over again as soon as it can be
reached. The same happens when your Gemini key has used up its limit.

| Getting ready | While the phone translates |
| --- | --- |
| ![Keep translating without internet: settings](docs/screenshots/offline-backup.png) | ![A crossed-out cloud in the subtitles](docs/screenshots/offline-sign.png) |

**Do this once**: pick the language to translate into, then tap **Download** under **Keep
translating without internet** (on Wi-Fi). Khmer takes about 690 MB, other languages usually 60 to
120 MB. The download goes on while you use other apps, and continues where it stopped if it is cut
off. Without these models, captions wait for Gemini.

| | Gemini | Gemini Live |
| --- | --- | --- |
| The phone takes over | 2 s after Android loses its connection, when an answer takes longer than 4 s, or when the key's limit is used up | 2 s after the connection is lost, or when the key's limit is used up |
| What was being said | The phone translates the sentence that Gemini didn't | The phone first listens again to what Gemini hasn't translated yet (it keeps the last 15 s) |
| Gemini is asked again | As soon as Android finds a working connection; otherwise after 5, 10, 20 and then every 40 s | The same way, after 1, 2, 4, 8 and then every 15 s |
| Gemini takes over | With the next sentence | After the sentence that the phone is listening to, within 5 s |

- **What you see**: a crossed-out cloud replaces the status dot, and the notification says that the
  phone translates. The reason is shown once, as a short message.
- **What you hear**: the phone's voice reads the translations, if you have turned the voice on and
  the phone has one for the language.
- **The first sentence takes longer**, because the models are only loaded when they are needed
  (Khmer takes 0.6 GB of memory). They are freed five minutes after Gemini is back.
- **Dead connections**: sometimes the phone shows a network, but nothing gets through. Gemini Live's
  connection is tested every 5 s, so that is noticed after 5 to 10 s, which the 15 s of sound cover.
- **The spoken language**: Gemini Live recognizes it by itself, but the phone has to know it. Pick
  it under **Without internet, listen for**. If you have downloaded several, the phone listens for
  the one that Gemini heard last.
- **Starting without internet** works too.

## Subtitles

![Subtitle styles](docs/screenshots/subtitle-styles.png)

Tap the floating subtitles for a toolbar; it hides again after a few seconds:

![Subtitle toolbar](docs/screenshots/overlay-controls.png)

| Button | Does |
| --- | --- |
| English ▾ → Khmer ▾ | [Change the language](#changing-the-language) that is spoken, or the one it is translated into |
| ⏸ / ▶ | Pause or resume (pausing finishes the sentence in progress first) |
| 🔊 | Voice on / off (a headphone icon means it is waiting for headphones) |
| A− / A+ | Smaller / bigger text |
| Aa | Next style: Box, Outline (film-style, no box), High contrast (yellow on black) |
| ▭ | Show or hide the original text above the translation |
| 📄 | Open the transcript of this session (read it, summarize what was said so far) |
| 🔒 | Lock: touches go through to the app underneath, e.g. a video's controls. Unlock from the notification or by opening Live Caption |
| ⚙ | Open Live Caption settings |
| ✕ | Stop captions |

- **Sentence by sentence** (on by default): each sentence starts on its own line. The newest one
  is always shown whole at the bottom, and earlier sentences stay above it, slightly dimmed,
  while they fit in the chosen number of lines. When a new sentence starts, the oldest one makes
  room instead of the text running together and being cut mid-sentence. Sentence ends are found
  in many scripts: `.` `?` `!` and Khmer `។`, Chinese and Japanese `。`, Hindi `।` and others.
  Numbers like "3.5" and abbreviations like "Mr." are not taken as ends. Turn it off in settings
  for one running line of text.

  ![Sentence by sentence vs continuous](docs/screenshots/sentence-modes.png)

- **Moving:** drag the subtitles up or down; the position is remembered.
- **Readability:** a fixed number of lines (1–4) keeps the box from jumping, and the newest
  words stay visible at the bottom.
- **Dimmed words:** words that may still change (speech still being recognised) are drawn
  dimmer.
- **Status dot:** grey when listening, pulsing green when the translation is being spoken,
  amber when connecting, dark when paused. A crossed-out cloud in the same colours means that the
  phone translates because Gemini can't be reached.
- **Messages:** what there is to say about the captions (a lost connection, a language that can't
  be used) appears above them for a few seconds.
- **Notification:** has Pause/Resume, Unlock (when locked) and Stop.

In settings, the **Subtitles** section has a live preview with style, text size, background,
lines and alignment. These settings, and the voice settings, apply to running captions
immediately.

![Subtitle settings](docs/screenshots/subtitle-settings.png)

## Who is speaking

| In the subtitles | Settings |
| --- | --- |
| ![Speakers in the subtitles](docs/screenshots/speakers.png) | ![Who is speaking settings](docs/screenshots/speaker-settings.png) |

- **Voice type**: each sentence gets a 👨 man, 👩 woman or 🧒 child marker, guessed on the
  phone from the pitch of the voice (YIN pitch tracking on the captured audio). Once a speaker
  is recognised, their voice type comes from all their sentences, which is steadier than one.
- **Speaker numbers** (Offline and Gemini engines): different people are told apart as
  Speaker 1, 2, 3… using voiceprints (x-vectors) from Vosk's 13 MB speaker model, downloaded
  once. In the subtitles, each speaker after the first gets their own colour, as in TV
  subtitles. A voice that is only somewhat unfamiliar becomes a new speaker when it comes back,
  so one odd sentence (a laugh, a shout) doesn't add a person; until then it shows as the
  closest speaker. Sentences under about a second stay with the last speaker unless the pitch
  says otherwise. Gemini Live doesn't report who is speaking, so it gets voice types without
  numbers.
- **Matching voice**: the phone voice reading translations speaks lower for men and higher for
  women and children. Android doesn't say whether a voice is male or female, so the same voice
  is pitched up or down. Set to **Automatic**, Gemini's natural voice changes between a man's, a
  woman's and a young voice, and Gemini Live imitates each speaker.
- **Transcripts**: speaker labels are saved ("Speaker 2 · Woman") and appear in the transcript
  screen, in .txt and .srt exports, and in the text sent for summaries.

How it was tuned, on real recordings:

| Check | Data | Result |
| --- | --- | --- |
| Man vs woman line | 222 gender-labelled Khmer recordings (Google FLEURS) | Men 112–143 Hz, women 211–236 Hz (5th–95th percentile); any line from 155 to 180 Hz was right for all; the app uses 170 Hz |
| Voice type in the app | 60 of those recordings, through the app's own pitch tracker | 57 right, 0 wrong, 3 too quiet to judge |
| Same line, other voices | 40 English readers (LibriSpeech dev-clean, 20 men and 20 women) | Speakers split 20/20 at 170 Hz. Single recordings fell on the other side of the line from their speaker 3–5% of the time, so voice type is judged per speaker, not per sentence |
| Child line | Same 40 readers | One adult woman's median was 263 Hz, so "child" starts at 290 Hz. No recordings of children were available to test |
| Comparing voiceprints | 27 of those readers, 1,457 sentences | Same person: median similarity 0.64; different people: 0.22. At the app's 0.55 threshold, 0.6% of different-people pairs look alike and 75% of same-person pairs match directly (comparing against a speaker's running average matches more) |
| Who said each sentence | Conversations of 2, 3 or 4 of those readers taking turns, 200 of each, replayed through the app's code (about 33 sentences per person, one recording session each, like one video) | 92.9% (2 people), 91.4% (3) and 90.1% (4) of sentences got the right speaker number. With each person's sentences mixed from recordings made on different days: 92.5%, 89.8%, 88.7% |

Tried and not used: taking an average voiceprint (from the Khmer recordings) away before
comparing voices didn't help on the English readers (balanced error 7.6% with and without it on
the 27 readers; 6.1% → 6.5% on the 40), because what voiceprints share depends on the recording.

Known limits: the main mistake is an extra number. In about half of the replayed 2-person
conversations (55%), someone also showed up under a third number at some point, when a couple
of their sentences sounded unlike the rest; overall 7% of sentences got a wrong number. Ending
up with fewer numbers than people was rare (under 2% of conversations). Pitch can't tell a high-voiced man from a woman, or an older child from a
woman (children with lower voices show as women). Loud music under speech confuses both. These
numbers come from clean read speech; real videos with music, noise or overlapping voices will
do worse.

## Transcripts and summaries

While captions run, every finished line (original, translation and time) is saved on the phone,
one file per session. Changing the language starts a new one. Turn this off under **Transcripts
and summaries** in settings.

| Saved sessions | A transcript with its summary |
| --- | --- |
| ![Saved transcripts](docs/screenshots/transcripts.png) | ![Transcript and summary](docs/screenshots/transcript-summary.png) |

- **Summary**: written by Gemini with your key: a title, a short overview, key points, and
  action items when there are decisions, tasks or questions. It is written in the translation
  language by default; you can pick the spoken language, the phone's language or English
  instead. While captions run, "Summarize so far" covers everything said up to that point.
- **Tap a line to hear it** in the phone's voice, for example to repeat a sentence you missed;
  tap again to stop. Running captions keep quiet meanwhile, and don't caption it.
- **Share / Copy** the transcript, with its summary, as text.
- **Save as file**: a text file (`.txt`), or a subtitle file (`.srt`) with the translation and
  original for each line, timed from when captions started.
- **Delete**: one transcript, or all of them (the one being recorded is kept).

Files are written as captions arrive, so a transcript survives the app being closed. Sessions in
which nothing was said are not kept. Transcripts are excluded from backups.

## Spoken translation in headphones

Turn on **Speak the translation in my headphones**. Then:

- **Headphones only by default**: wired, USB, Bluetooth or hearing aids. Without them the
  voice waits (headphone icon on the captions) unless "Use the phone speaker" is on.
- **Mute button**: the speaker button on the floating captions mutes or unmutes the voice at
  any time.
- **Ducking**: other apps' audio is lowered while the translation speaks. Some apps pause
  instead of lowering; turn off "Lower other audio" if that happens.
- **No feedback**: the app's own voice is excluded from audio capture, so it is never
  captioned again. In Microphone mode without headphones, the microphone is muted while the
  phone speaks.
- **Gemini Live voice**:
  - **Start buffer**: each phrase starts after a ~0.25 s buffer, so network hiccups don't make
    it stutter.
  - **Catching up**: when it falls behind the video it speeds up in steps (×1.1, ×1.25, ×1.4)
    and returns to normal speed gradually. More than 12 s behind, it jumps from one pause to a
    later one, so words aren't cut in half.
  - **Subtitles in sync**: translated subtitles appear when the voice says the words, not
    seconds earlier. This can be switched off.
  - **Your choice of voice**: automatic (imitates the speaker), a woman's or a man's.
  - **Louder voice**: optional, so it stands out over the original audio.
- **Natural voice for the Gemini engine** (optional): finished sentences are read by Google's
  speech model instead of the phone's voice. The next sentence is prepared while one plays. If
  the speech takes longer than 4 s to come, or the key is out of quota, the phone's voice reads
  the sentence and Gemini's is tried again later. It is off by default because it uses up the
  key's quota, or costs money on a paid key.
- **Phone voice**: the next sentence is queued while the current one plays, so there is no gap,
  and an installed, high-quality voice is preferred over a network voice, which adds a delay
  before each sentence.
- **Keeping up** (phone and natural voice): translations often take longer to say than the
  original. The app learns how fast the voice speaks, and with more waiting it talks up to 1.5
  times faster. Only when speaking everything would take more than 12 s, it skips the oldest
  sentences, never the newest.

What that does, from replaying 47 minutes of read English (12 LibriSpeech speakers) through the
app's rules for ending sentences and choosing what to speak, by how long the translation takes
to say compared with the original (at 2.7 words a second). The delay is from when a sentence is
recognized as finished to when its translation starts to be spoken, without the time it takes to
translate:

| Translation takes | Delay before, median (90%) | Delay now | Skipped before | Skipped now |
| --- | --- | --- | --- | --- |
| As long | 6.4 s (16.7) | 2.9 s (7.8) | 0.4% | 0.4% |
| 1.25 times | 13.2 s (26.0) | 5.4 s (9.9) | 9.7% | 5.6% |
| 1.5 times | 19.3 s (38.3) | 6.8 s (11.9) | 19.9% | 14.7% |

The price is speed: on average the voice talks 1.36 times as fast as normal in the middle row
(1.17 before). Real videos have more pauses than read books, which gives it more time.

For the Offline and Gemini engines, the settings screen checks that your phone has a
text-to-speech voice for the target language, offers to download it, and has a **Test voice**
button (it plays Gemini's voice when that is on). Speech Services by Google includes Khmer.

## Translation quality

- **Context**: Gemini receives the last three captions and their translations, so names,
  pronouns and terms stay consistent. It is told the text comes from speech recognition, so it
  can fix misheard words, and whether the speaker sounds like a man, a woman or a child, so it
  can pick fitting polite words.
- **Topic, tone and your own words** (both Gemini engines): say what you are watching
  ("football match", "physics lecture"), choose a natural, polite or casual tone, and list names
  and terms under **My words**: `word = translation` is always translated that way, and a word on
  its own line is never translated.
- **Shorter sentences**: fluent speakers rarely pause long enough for the speech recognizer to
  end a sentence, so the app also ends long ones at short, quiet pauses. In 20 minutes of read
  English (8 LibriSpeech speakers) a sentence was finished after 4.6 s instead of 9.2 s
  (median), for slightly more word errors (11.0% instead of 10.7%). Translations into Khmer
  were as good in pieces as whole (chrF 42.7 and 42.6 on 60 long sentences).
- **Finished sentences first**: Gemini also translates the sentence still being spoken, every 6
  seconds from 10 words on, but drops that work as soon as a finished sentence is waiting.
- **Model**: Gemini uses `gemini-3.5-flash-lite` (low latency, tuned for translation). When it is
  out of quota or overloaded, `gemini-flash-latest` steps in, whose quota is counted
  separately; it also replaces the first model for keys that can't use that one.
- **No dropped sentences**: when Gemini fails or is slow, the phone translates the sentence if it
  has the [models](#when-the-internet-drops). Otherwise a request that fails or takes longer than
  10 s is sent again, up to three times, and if sentences pile up, or Google's rate limit is hit,
  they are merged and translated together after the pause. What is said while the phone is too
  busy to listen waits up to 5 s to be recognized.
- **Sentence clean-up**: finished sentences get a capital letter and end punctuation before
  translation.
- **Khmer without Thai letters**: Gemini Live writes down what its own voice says, and sometimes
  takes Khmer for Thai. The app tells it that the voice speaks Khmer (`km-KH`); as Google calls
  that a hint and not a guarantee, it also checks the captions. Thai and Lao letters are replaced
  by Khmer ones at once, which makes many words right that the languages share (ប្រទេស, ពេល, រៀន),
  and the others look about as they sound. A second or so later the sentence appears as Gemini's
  text model spells it, and the transcript gets the same correction. Only sentences with such
  letters are sent there, together with what was just said, and at most 12 a minute. If the key's
  limit is used up, the replaced letters stay. Translations of the Gemini engine are checked in
  the same way. The Offline engine's model can't write Thai letters into Khmer.
- **Chinese and Japanese**: the word spaces that speech recognition inserts are removed.
- **Offline Khmer**: the model's space after every word is replaced by invisible joiners, so it
  reads like normal Khmer. Decoding loops are cut. The sentence still being spoken is translated
  too, as often as the phone can manage.
- **Offline Khmer speed**: the published model file converts its whole 256,000-entry vocabulary
  table from 8-bit to 32-bit numbers for every word it writes. The app brings its own small
  description of the model (`app/src/main/assets/nllb`, made by `tools/nllb_graphs.py`) that
  leaves this out and reads the weights from the same published files. On 100 caption-length
  FLORES-200 sentences and a 4-core PC, a sentence took about 0.5 s instead of 9 s, with 0.6 GB
  of memory instead of 3.9 GB. The quality stayed the same (chrF 39.8 instead of 39.7, spaces
  included). Phone processors calculate slightly differently, but translate as well: 39.5 on an
  emulated Cortex-A76, a difference within chance. Phones are slower than that PC; it hasn't
  been timed on one yet.
- **Offline Khmer beam search**: NLLB keeps two candidate translations and returns the more
  likely complete one, instead of always taking the single most likely next word. On the same
  100 sentences, given lowercase and without punctuation like speech-recognition output, chrF
  (character overlap with professional Khmer translations, spaces ignored) rose from 43.1 to
  45.0, better in 996 of 1,000 resampled test sets, for about 15% more time per sentence.

## Build

Requires JDK 17+ and the Android SDK (platform 36).

```
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest
```

Every push also builds the APK in GitHub Actions (see the run's **Artifacts**).

`./gradlew testDebugUnitTest -Pscreenshots` also tests the settings, the Quick Settings button,
running captions that change their language, the phone's voice and the transcript screen, and
renders pictures of the UI to `app/build/screenshots/`, with Robolectric (it downloads
Robolectric's Android runtime, ~200 MB, so it is off by default).

`NllbModelTest` runs the real offline Khmer model on a desktop JVM when `NLLB_DIR` points at a
folder with `tokenizer.json` and the two `.onnx` files; it is skipped otherwise. The Gemini
and Live Translate tests run against local fake servers; they do not call Google.

`SpeakersTest` checks voice types on real recordings when `VOICE_DATA` points at a folder of
16 kHz PCM files with a `labels.txt` (`name,MAN` per line), and replays conversations from
real voiceprints when `SPEAKERS_DATA` points at a file of exported voiceprints
(`speaker,pitch,frames,128 numbers` per line); both are skipped otherwise.

## Use

1. Pick the engine, the languages, and the audio source. With a Gemini engine, tap
   **Download** once if captions should [go on without internet](#when-the-internet-drops).
2. Tap **Start captions** and grant: microphone/audio recording, "Display over other apps",
   and (for device audio) the screen-capture prompt.
3. Switch to any app. Drag the caption box up or down; tap it for its buttons and to
   [change the language](#changing-the-language); tap ✕ or the notification to stop.

**Quick Settings button**: tap **Add a Quick Settings button** at the bottom of the settings
screen. Afterwards you can start captions with your saved settings from any app, by swiping
down and tapping **Live captions**; tap it again to stop them.

## Device audio without the screen-sharing question

Android has no sound-only permission: an app can hear other apps' sound only through screen
capture (`MediaProjection` with `AudioPlaybackCapture`), so Android asks "share your screen?"
each time device-audio captions start. Live Caption uses only the sound; it never creates a
virtual display, so nothing on the screen is recorded. (Microphone mode needs no such question,
but it hears the room rather than the phone's own sound.)

Android skips the question for an app whose "project media" app op is allowed. An app can't
allow it for itself, but you can, once, from a computer with USB or wireless debugging:

```
adb shell appops set com.livecaption.app PROJECT_MEDIA allow
```

Afterwards **Start captions** goes straight to captions, and the settings screen says the
question is off. Android may still show its screen-sharing icon while captions run. The setting
lets Live Caption start capture without asking until you undo it (or uninstall the app):

```
adb shell appops set com.livecaption.app PROJECT_MEDIA default
```

The settings screen shows the right command under **Audio source**; tap it to copy it.

## Known limits

- **Blocked apps**: apps can opt out of audio capture. Phone/VoIP calls and some streaming and
  music apps cannot be captioned from device audio; use Microphone mode.
- **Spoken language (Offline and Gemini)**: the phone listens for one language at a time. When
  people go on in another one, you have to [choose it](#changing-the-language); only Gemini Live
  notices by itself.
- **Speech recognition (Offline and Gemini)**: small Vosk models favour speed over accuracy.
  Vosk's larger English model (`vosk-model-en-us-0.22-lgraph`, 128 MB) made about a quarter fewer
  word errors on LibriSpeech (7.6% vs 10.1% on clean speech, 17.1% vs 21.1% on harder speech) but
  needed 4.3 times the processing, more than most phones can keep up with live, so the app keeps
  the small models.
- **Gemini Live connections** last up to an hour (`gemini-4-live-translate`). The app opens the
  next one before the old one ends. Keys that can't use that model get the older
  `gemini-3.5-live-translate-preview`.
- **Khmer captions in Gemini Live** are what Gemini understood of its own voice. The app notices
  words in the wrong letters, but not a word that is written in Khmer and still wrong.
- **Without internet** translations are as good as the Offline engine's, not Gemini's. In Gemini
  Live, the phone knows only the 25 spoken languages of the Offline engine, so it can't take over
  for others (Khmer speech, for example). A download that ends while captions run counts from the
  next start of captions, or from the next change of the language.
- **Offline Khmer** needs a 650 MB download and is less accurate than Gemini.
  NLLB-200 is licensed CC-BY-NC 4.0 (non-commercial use only).

## Code map

| File | Role |
| --- | --- |
| `MainActivity` | Settings screen, voice check and preview |
| `CaptionStarter` | Starting captions: permissions and Android's screen-sharing question |
| `CaptionTileService` | The Quick Settings button |
| `CapturePrompt` | Whether Android's screen-sharing question is turned off, and the adb commands |
| `CaptionService` | Foreground service: holds what stays when the language changes (sound, window, notification), and changes from one `CaptionSession` to the next |
| `CaptionSession` | Captions in one pair of languages: capture → recognise/translate → overlay, voice and transcript |
| `SoundInput` | The captured sound: other apps' or the microphone's |
| `CaptionOverlay` | Floating, draggable subtitle window and its toolbar (pause, voice, size, style, lock…) |
| `LanguagePicker` | The languages on that toolbar, and the lists to choose others from |
| `SubtitleView` | The caption box: styles, outlined text, newest lines at the bottom, status dot |
| `CaptionScheduler` | Shows Gemini Live's text when its voice speaks it, in order |
| `Sentences` | Finds sentence ends; `SentenceBuffer` holds caption text as sentences |
| `SentenceCutter` | Ends long sentences at short pauses while listening |
| `Speakers` | Pitch tracking, man/woman/child, and telling speakers apart (`SpeakerTracker`) |
| `TranslationPipeline` | What to translate when: drafts, merging, context, trying again, rate limits |
| `TranslationStyle` | Topic, tone and the user's own words, as instructions for Gemini |
| `TextTranslator` | ML Kit, Gemini and offline-Khmer translators |
| `SpeechToText` | Vosk speech recognition: captured sound → words and who said them |
| `LiveTranslate` | Gemini Live Translate WebSocket session and reconnecting manager |
| `KhmerSpelling` | Gemini Live's Khmer captions without Thai letters: which sentences are corrected when; `KhmerCorrector` asks Gemini's text model |
| `KhmerLetters` | Khmer letters for Thai and Lao ones |
| `BackupTranslator` | Gemini engine without internet: the phone translates until Gemini answers again |
| `LiveBackup` | Gemini Live without internet: who gets the sound, and what the phone still has to hear |
| `Connection` | Whether the phone has a working connection, and when it switches to another network |
| `OfflineModels`, `DownloadService` | Which models the phone needs to translate by itself, and their download |
| `Narrator` | Reads translations aloud in one language, with whichever voice is there |
| `VoiceOutput` | Text-to-speech voice, PCM player, ducking, headphone detection |
| `NaturalVoice` | Gemini's speech model for finished sentences, with the phone's voice as backup |
| `SpeechQueue` | Which sentences to speak and how fast (`PlaybackPacing` and `PauseSkipper` for Gemini Live) |
| `Transcript` | Saving sessions (`TranscriptStore`), and text/.srt export (`TranscriptFormat`) |
| `Gemini` | Shared Gemini API calls and model fallback; `Summarizer` |
| `TranscriptsActivity`, `TranscriptActivity` | Saved sessions; one transcript with summary, share and save |
| `Languages`, `SpeechLanguage`, `TextTidy` | The languages to translate into, per engine; the ones the phone can listen to; text clean-up |
| `NllbTranslator`, `NllbTokenizer` | Offline NLLB-200 inference (greedy or beam search) and its tokenizer |
| `tools/nllb_graphs.py` | Makes the model descriptions in `app/src/main/assets/nllb` |
| `ModelManager` | Downloads (parts of) model files, checks and unpacks them |
| `CaptionLine` | Rolling subtitle text buffers |
