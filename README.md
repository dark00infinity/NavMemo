# NavMemo

**Save it once. Ask when you forget.**

**Website and download:** [dark00infinity.github.io/NavMemo](https://dark00infinity.github.io/NavMemo/)

An Android app for people who forget things. Snap a photo of where you put the keys and add a line (*"spare keys, blue drawer behind the chargers"*), write a quick note, or just keep the screenshots you already take: train tickets, bills, Wi-Fi passwords. Weeks later, ask in plain words: *"where are my keys?"*, *"my train ticket to Jaipur"*, *"when is the electricity bill due?"*. NavMemo answers with the note or picture it came from, and if nothing matches it says so instead of guessing. There is nothing to file or tag.

Because you will keep codes and private things in it, everything runs on your phone, including the AI model that writes the answers.

Everything is stored encrypted on your phone: your files with AES-256-GCM, and the searchable text, notes and search vectors in a SQLCipher (AES-256) database. The keys are random, made on your phone and kept in the Android Keystore; they are not tied to your fingerprint, and nothing is backed up to the cloud. There is no account, no cloud sync and no analytics.

<p align="center">
  <a href="docs/promo/navmemo-ad-forget.mp4"><img src="docs/promo/navmemo-ad-forget.gif" width="280" alt="15-second ad: a note about the spare keys is saved, and three weeks later the question 'where are my keys?' is answered with that note" /></a>
</p>

<p align="center"><em><a href="docs/promo/navmemo-ad-forget.mp4">Watch the 15-second ad with sound</a>, or the older ones about <a href="docs/promo/navmemo-ad-15s.mp4">finding a ticket</a> and <a href="docs/promo/navmemo-ad.mp4">a 30-second tour</a>. The ads use sample data.</em></p>

<p align="center">
  <img src="docs/screenshots/01-home.png" width="23%" alt="Home: search box and tiles to add a photo, scan, file or note" />
  <img src="docs/screenshots/03-answer.png" width="23%" alt="Answer to a question, with the source it came from" />
  <img src="docs/screenshots/04-viewer.png" width="23%" alt="A saved receipt with Edit, Share and Delete" />
  <img src="docs/screenshots/07-home-dark.png" width="23%" alt="Home in the dark theme" />
</p>

*Real screens from a Galaxy S24, answered on-device by Gemma 4 E2B: search as you type, then Ask for an answer with its source.*

## Features

- **Save it once, ask later.** Snap a photo of the thing and add a line about it, or just type a note the way you would say it. No folders or tags; ask for it in your own words whenever you forget.
- **Ask or search.** One box does both: keyword search, and natural-language questions answered from your own saved items with sources.
- **Reads your photos and PDFs.** Text in photos, screenshots and PDF pages is extracted on-device (ML Kit OCR) so bills, receipts and notes become searchable.
- **Write a note.** Type a note straight into the app; it is saved, encrypted and searchable like everything else.
- **Add context.** After saving a photo you can attach a short note (for example, "he is my friend") that becomes part of what the search can find.
- **Understands dates.** Ask about "yesterday", "45 days ago", "last friday", "last week" or a specific day such as "12 oct", and the answer comes from what you saved then. Words like "uploaded" or "saved" make the date mean when you saved it (and the answer lists everything saved then); otherwise the date is just part of the question, as in "is my bill due today?". If nothing was saved on that day, it says so. The model is told today's date and when each item was saved, and dates inside documents are labelled like "(tomorrow)" or "(3 days ago)", so questions such as "is my bill overdue?" or "how many days until check-in?" are answered correctly.
- **Watched folders (optional).** Pick folders such as Screenshots or Downloads and new files are added automatically. Access uses Android's folder picker, so the app never asks for broad storage permission.
- **App lock (optional).** Fingerprint or face unlock when opening the app.
- **Works offline.** After the one-time AI download, nothing leaves the device. One function depends on Google Play services: **Scan a document** uses the ML Kit Document Scanner, which is a Play services feature (the scanner module may be fetched by Play services the first time it is used; the scan is processed on the phone). On a phone without Play services that one button says it is not available; everything else works.

## How it works

1. A file is copied into app-private storage, encrypted with `EncryptedFile` (AES-256-GCM, Android Keystore).
2. Text is extracted (OCR for images, the text layer for digital PDFs and OCR for scanned pages), split into chunks, and each chunk is turned into an embedding with Google's MediaPipe text embedder. Search uses EmbeddingGemma 300M, a one-time download of about 184 MB (Wi-Fi only, resumable, checksum-verified); until it is in place a small embedder bundled in the app keeps search working, and everything is re-embedded in the background after the switch. The embedder accepts at most 512 tokens, so a longer chunk is embedded from its beginning.
3. Embeddings are kept in the database as float vectors and searched with an exact scan over an in-memory int8 copy (one byte per dimension plus a scale), so a search is exact and 50,000 chunks need about 40 MB.
4. Vector results are fused with keyword results (reciprocal rank fusion) and nudged by any date phrase in the question.
5. For questions, the top passages go to an on-device language model (Gemma 4 E2B) which writes the answer. Without the model, search still works and answers fall back to showing the best matching passage.

## Requirements

- Android 10 (API 29) or newer
- 64-bit ARM device (arm64-v8a). The app is built for 64-bit ARM only.
- About 6 GB of RAM for the AI model (phones with less than about 4.5 GB report this instead of downloading it, and search keeps working), and about 3 GB of free storage for its download

## Build

Open the project in Android Studio, or use Gradle with **JDK 17** (JDK 21 also works). The Robolectric
tests cannot run on JDK 22 or newer yet, so keep `JAVA_HOME` on 17 or 21 when running them.

```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
./gradlew :app:lintRelease :app:assembleRelease
```

The repository does not include `gradle/wrapper/gradle-wrapper.jar`. If `./gradlew` fails to start, run `gradle wrapper` once with a locally installed Gradle, or just open the project in Android Studio.

## Testing

`./gradlew :app:testDebugUnitTest` runs about 810 unit and integration tests in about a minute, with no device needed (use JDK 17: Robolectric fails on JDK 22 and newer):

- **Pure logic**: date handling (daylight saving, time zones, leap days, year boundaries, English, French and Hindi), word weighting, rank fusion and context selection, chunking (emoji, no-separator text, 1 MB input), answer clean-up and no-answer detection, prompt building, download resume and integrity rules, device support, file-name safety, folder-scan policy.
- **Vector search**: the real `VectorStore` and `RandomProjection` with thousands of vectors, recall and speed checks, cache invalidation, corrupt data and concurrent inserts.
- **Database and pipeline** (Robolectric, real Room): date-range queries, uniqueness, SQL-injection and wildcard input, deletes, the full file-processing pipeline including failures, cancellation and re-indexing, and the full retrieval pipeline including date questions.
- **View model**: asking, streaming, failures, cancellation, stale searches.

Robolectric needs JDK 17 or 21.

`DeviceMlTest` (12 tests) runs on a device or emulator against the real engines that unit tests cannot reach: ML Kit text recognition, Android's PDF renderer, the bundled embedder, and the whole search path, including questions that share no words with the stored text. Run it without losing the app's data (Gradle's `connectedAndroidTest` uninstalls the app afterwards, which would delete a downloaded model):

```bash
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r -t app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -e class com.memoryvault.app.DeviceMlTest \
    com.memoryvault.app.test/androidx.test.runner.AndroidJUnitRunner
```

### English quality suite

`EnglishQualityTest` checks the whole path in English with the real model: a collection of 20 items (bills, PDFs, photos with notes, text files, one note that tries to give orders) and 83 questions in nine groups: direct lookups, questions that share no words with the item, day and period questions, date reasoning ("is my bill overdue"), yes/no, things that are not saved, messy phrasing, and hidden instructions. It needs the model downloaded on the device and takes about 45 seconds per question on an emulator.

```bash
adb shell am instrument -w -e class com.memoryvault.app.quality.EnglishQualityTest#answersAreCorrect \
    -e categories lookup,semantic com.memoryvault.app.test/androidx.test.runner.AndroidJUnitRunner
adb shell am instrument -w -e class com.memoryvault.app.quality.EnglishQualityTest#retrievalFindsTheRightItem ...
adb shell "am instrument -w -e class com.memoryvault.app.quality.EnglishQualityTest#explainOneQuestion -e explain 'where am I flying to' ..."
```

Last result on the Gemma 4 E2B emulator build: 82 of 83 answers correct. The one miss gives the wifi name but leaves out the password.

`HeldOutQualityTest` is the same kind of check on a second collection that the search was never tuned on: 26 new items among 150 look-alike invoices, receipts and appointments, and 89 differently worded questions (several phrasings per fact, typos, one-word queries, questions whose answer is not saved). Last result: retrieval put the right item in the top five for 75 of 79 answerable questions, and 77 of 89 answers were correct (87%). Direct lookups did well (50 of 52); the weak spots are questions whose answer is not saved (6 of 10: the model sometimes answers from a similar item), typos, and "due this week" style questions, which look at the saved date rather than the due date. The 99% on the first collection overstates real-world quality, so treat the held-out figure as the honest one.

Experiments on the "answer from a loosely related item" weakness, all on the Gemma 4 E2B emulator build (the held-out set was used to choose between them, so it is no longer untouched):

- Raw search signals (top dense score, margin, rare-word coverage) do not separate answerable from not-saved questions: the medians overlap (dense 0.46 vs 0.43), so a threshold would refuse many valid paraphrase questions.
- A separate yes/no relevance call on the retrieved text refused 10 of 10 not-saved questions but also 13 of 75 answerable ones, and about doubles answer time.
- Having the model quote its evidence, give a verdict and then answer, in one call, with the quote checked against the retrieved text, improved not-saved questions (8 of 10) but lowered overall correctness (held-out 69 of 89, first set 68 of 83) because the 2B model is inconsistent in following the format and in judging. It was not adopted.

Search quality changes after those experiments (same emulator, same two question sets):

- Typos in long words are corrected from the user's own saved text, identifiers that text recognition misread (`A|-101`, `1O1`) are matched under their saved spelling, and two-letter substring matches are no longer used for keyword search.
- Search now uses EmbeddingGemma 300M instead of the bundled 100-d encoder. It is downloaded once (about 184 MB, Wi-Fi only, resumable, checksum-verified); until then the bundled encoder is used, and after the switch every item is re-embedded in the background from its stored text. Retrieval with the right item in the top five: held-out 75 of 79 (was 74), first set 71 of 71; ranked first: held-out 72 (was 66), first set 69 (was 66).
- Answers with the model: held-out 78 of 89 correct (88%), first set 82 of 83 (98%). The held-out set is no longer untouched, so treat these as the same kind of estimate as before, not a fresh measurement.

`LockedQualityTest` is a third collection (42 items among 160 look-alikes, 232 questions) written after the first two had been used for decisions and kept for measurement only. First result, with EmbeddingGemma search and the Gemma 4 E2B model on the emulator:

- Retrieval: right item in the top five for 166 of 168 answerable questions (98%), ranked first for 153 (91%).
- Answers: 208 of 232 correct (89.7%). Answerable questions: 165 of 171 (96.5%). Questions about things never saved: 19 of 20. Near-misses (a related item is saved, the fact asked for is not): 24 of 41 (59%).
- Of the 17 near-miss failures, 5 were correct refusals worded as "the context does not mention ..." instead of the app's own not-found message, and about 12 were wrong answers drawn from a related item (a class teacher taken from a Spanish class, a blood group taken from a driving licence, a "sponsor" answered with the project lead).

After that result the prompt was changed to include one refusal example ("a related item is not an answer"). Re-running the locked set's refusal groups afterwards (no longer a clean test, since the change was made after seeing those failures): near-misses 29 of 41 (was 24), never-saved 18 of 20 (was 19, one sampling difference). On the two design sets the change gave held-out near-misses 8 of 10 (was 7) and left the first set's not-saved, yes/no and lookup groups at 100%.

Search index at scale (Galaxy S24, 768-dimension vectors, 256 MB app heap, synthetic clustered chunks plus one real document, first search builds the in-memory index):

| Chunks | Old index (per-vector objects + random-projection codes) | Current index (flat int8 array, exact scan) |
|---|---|---|
| 10,000 | first search 24.3 s, 75 MB of heap | 2.9 s, 12 MB |
| 30,000 | out of memory | 7.5 s, 29 MB |
| 50,000 | out of memory | 10.8 s, 46 MB |

A later search costs about one second, nearly all of it embedding the question; scanning 50,000 vectors takes well under 100 ms. The index is also built in the background right after the app starts. Retrieval on the three question sets did not drop (right item in the top five: locked 167 of 168, held-out 76 of 79, first set 71 of 71).

Speed on a real phone (Samsung Galaxy S24, Exynos 2400, 8 GB), one question with a retrieved-text prompt of about 1,500 to 2,000 characters:

| Runtime | Time to first word | Whole answer |
|---|---|---|
| llama.cpp, CPU (current engine) | 25 to 53 s | 25 to 53 s |
| LiteRT-LM, CPU | 3.0 s | 3.8 s |
| LiteRT-LM, GPU | 0.9 s | 1.8 s (first start: 13.9 s to load, 2.6 s afterwards) |

Same Gemma 4 E2B weights; the speed difference is the runtime. LiteRT-LM 0.17 and later are built with Kotlin 2.4, which this project's Kotlin 2.3 and Hilt cannot read (0.16.0 builds), and its Flow-based streaming call needs a newer kotlinx.coroutines than the project uses (the callback form works). Answer quality with LiteRT-LM is below.

The app now answers with LiteRT-LM (GPU first, CPU as fallback); llama.cpp was removed once the CPU path had been measured (task P9.4). Quality on the same three question sets, run on the Galaxy S24 itself at about 3 to 5 seconds per question:

| Set | LiteRT-LM on the phone | llama.cpp on the emulator (earlier runs) |
|---|---|---|
| Locked (232 questions) | 213 correct (92%); near-misses 35 of 41 | 208 (90%); near-misses 24 of 41 (29 after the prompt change) |
| Held-out (89) | 81 correct (91%) | 78 (88%) |
| First set (83) | 80 correct (96%) | 82 (98%) |

These are not a controlled comparison: the prompt gained a refusal example and the sampler now uses a lower temperature (0.3) between the llama.cpp runs and these, and the test harness now answers pure day questions from the database as the app does. The locked-set near-miss figure is therefore no longer a clean measurement.



### Robustness checks (18 October 2026)

Robustness is measured directly with `InvarianceTest`: the same question is changed in a way that should not change the answer, and a question counts as lost when it was found as asked and is not afterwards. On the 71 first-set questions with a known item (all 71 found in the top five as asked, 68 ranked first), with EmbeddingGemma search on the Galaxy S24:

| Change to the question | Still in the top five, before the fixes | after |
|---|---|---|
| One typo (two letters swapped) | 65 of 71 | 69 of 71 |
| Two typos | 62 of 71 | 65 of 71 |
| Typed in capitals with "???" | 70 of 71 | 71 of 71 |
| Wrapped in chatter ("hey so I was wondering...") | 68 of 71 | 69 of 71 |
| Vault three times fuller (120 more look-alike items) | not measured | 70 of 71 |

The fixes were two: a word with two neighbouring letters swapped is corrected from five letters (it used to be six, and swaps were not handled at all), and a question typed in capitals is lower-cased and repeated punctuation collapsed before it is searched. The "before" column is the same run with both fixes switched off. The chatter row has no typos or capitals, so its one-question difference shows the run-to-run noise at this size; read every row to within one or two questions. An earlier run that accidentally used the bundled search model instead of EmbeddingGemma showed the capitals problem much larger (37 of 64 ranked first); it is not used in the table.

Model answers are also checked after they are written: every number, amount, date or reference in an answer must occur in the text the model was given, otherwise the app shows the matching sentence from the saved text instead (`AnswerVerifier`). It compares digits, so it works in any language, and treats "9,600" and "9600" as the same. It cannot tell a right value taken from the wrong field, or a wrong value that also occurs elsewhere in the text. On the first set (83 answers) the result was 77 correct (92%); the check rejected one correct answer in an earlier run (a missing thousands comma, now handled) and none after. The answers that still fail are model judgement: two refusals of answerable questions (insurance policy number, internet login), one role mix-up ("who owns testing" answered "you"), and two answers that were right but not in the form the test expects.

Two ideas from the research were tried and not kept:

- **Ambiguity detection** (tell the user when several items could answer the question). Using how the question's words spread over items, it called 7 of 168 locked-set questions ambiguous although one item answers each, and it also fired on questions that should say "not found" (it was matching weak words, and "rent" inside "parents"). It missed the real case it was built for. Removed.
- **Fact cards** (the model writes "label: value" pairs for each item at indexing time, kept only when the value occurs word for word in the source). On the first set it produced 116 cards, 88 passed the guard (75%), and an expected value was recovered for 51 of 54 questions (94%, a lenient test). But it took 3.7 seconds per chunk (the bar was 2), the model often wrote label and value on separate lines, and nothing here measured whether kept cards were right. Not shipped; it would need constrained output to be reliable.

More ideas measured on the Galaxy S24 (18 October 2026) and not kept. The answer judge now ignores formatting ("9,600" and "9600", "17 November" and "November 17"), so these are lenient scores; two runs of the same code differ by up to three questions on the held-out set, so read every difference to within three.

- **Small BERT readers instead of or beside Gemma** (`tinyroberta-squad2`, `minilm-uncased-squad2`, run on a laptop on the exact text the app gives the model): they found the value for 56 to 75% of answerable questions against about 96% for Gemma, were right where Gemma was wrong on only 1 to 3 questions per set, and used as a veto they would have refused 38 to 44% of answerable questions to catch 2 of 6 near-miss mistakes.
- **Choose the line first, then answer** (the model gives line numbers over reordered copies of the lines and answers only from the lines most asks agree on): first set 77 of 83 against 79, and 5 to 11 seconds a question against 2 to 5. It fixed the insurance policy number question and hurt date reasoning and yes/no. Used only as a gate for "answer or refuse", the locked near-misses were 34 of 41 (gate) and 37 of 41 (answer from the chosen lines) against 35 of 41; the model picks the same wrong line every time, so agreement does not expose a near-miss.
- **A second, short search for long chatty questions:** no change on the typo and chatter tests, and the held-out retrieval fell from 75 to 72 of 79 in the top five.
- **Rewording the answer prompt** so a name in the text is never "you": 369 correct against 371 over the three sets.

### Dates written inside the items (20 October 2026)

A date in a question used to mean only "when was this saved", and only in the past ("last week", "3 days ago"). Questions such as "which bills are due this week", "what is due tomorrow" or "what do I have next month" were not understood: the phrase was ignored or matched items saved in that period. Now the phrases for the future ("tomorrow", "in 3 days", "next week", "next friday", from the phone's locale data like the past ones) are read, the dates written in each item's text are recorded in a new table (database version 12, filled for existing items by the background re-index), and a question about a coming period finds the items whose own dates fall in it. A past period still means when the item was saved; today and this week mean both.

Measured on the Galaxy S24 with 21 questions built from items of known dates (the right items for each period worked out from the calendar): with the feature on, all 33 of the dated items reached the model (16 of 16 questions had every one); with it off, 18 of 33 did (8 of 16). The answers named every right item for 8 of 21 questions, against 3 of 21 with it off: the model mostly names one item where several are due, and often names the nearest item when nothing falls in the period. The three question sets were unchanged (first set 78 of 83, held-out 79 of 89, locked 214 of 232, the same totals as before).

**Lists of dated items.** When a period picks out several items ("which bills are due next week"), the app asks the model once whether the question wants a list, then asks it about each item separately (is this one of the things asked for?) and builds the answer from the items' own text, one line each, instead of asking for a one-sentence answer. On the 21 due-date questions the answers named exactly the right items for 12 (it was 8), with precision 0.81, recall 0.88 and F1 0.84 over the items named. Asking every question whether it wants a list was tried first and was worse: the model called 14, 26 and 39 ordinary questions per set lists, the three sets fell from 371 to 355 correct of 404, and answers took 12 to 18 seconds. With the list path limited to dated lists, the sets scored first set 78 of 83, held-out 79 of 89 and locked 212 of 232 (214 before; the two locked questions that changed were date-reasoning questions with no list involved and look like sampling variation, since the model answers at temperature 0.3). Known weakness: for "today" and "this week" both readings are offered, so "what did I add today" can be answered with the items dated today (it failed before as well).

More results from the same days:

- **Prompt size:** three retrieved chunks instead of five scored +7 of 386 questions on the PC (16-bit model) and 5 fewer of 386 on the phone (4-bit model), so five stay. A gain measured on the PC did not carry over to the phone.
- **Which small model:** Gemma 4 E2B answered 343 of 386 questions on the PC against 316 to 327 for Qwen3-1.7B, Qwen3.5-2B, SmolLM3-3B and granite-4.2-3b, on the same prompts.
- **Fine-tuning for refusals** (LoRA on the PC, trained on machine-written records, adapter strength set after training): on kinds of record never seen in training, refusing the questions the record cannot answer rose from 35% to 54% on the 4-bit model with almost no loss on answerable ones (a significant gain). On the human-written question sets it made no consistent difference (changes of -3 to +3 questions per set), so it was not shipped.
- **Zero-shot NER as a reader** (GLiNER, the question as the label): it found the right value for 42 to 56% of lookups and recovered at most 2 questions per set that the model got wrong. Not used.
- **Open Knowledge Format:** a Markdown-and-metadata folder format for curated knowledge. It does not help accuracy; it could serve later as an export format.

### Design notes

- No hand-written word lists or regular expressions decide meaning. Which words of a question matter is learned from your own stored text (rare words count more). Dates come from the phone's locale data: relative phrases ("yesterday", "last friday", "3 days ago") from ICU, month names and numeric date order from `java.time`, in every language set on the phone plus English. Dates, sizes and "x minutes ago" are formatted by the platform.
- Everything the app tells the user is a string resource (`UserMessage` codes for errors), so it can be translated.

A release build is shrunk with R8. To run a release build on an x86_64 emulator, include that ABI:
`./gradlew :app:assembleRelease -Pabis=arm64-v8a,x86_64`. Real devices need only the default (arm64-v8a).

### Release signing

Release builds are signed from a local, git-ignored `keystore.properties` in the project root:

```properties
storeFile=/path/to/your.keystore
storePassword=...
keyAlias=...
keyPassword=...
```

Without that file, `assembleRelease` produces an unsigned APK. Keep your keystore safe: losing it means you can no longer publish updates under the same app identity.

## Project layout

```
app/src/main/java/com/memoryvault/app/
  core/          data (Room, repositories, settings), domain models, theme
  ml/            embeddings, vector search, retrieval, LLM, file processing, model download
  feature_*/     screens and view models (home, upload, viewer, settings)
  di/            Hilt modules
```

## Status and known limitations

This is an early version, tested on a Galaxy S24 (SM-S921B, Android 16) and on emulators. The unit tests, lint and the debug and test builds pass in CI; the on-device suites below are run by hand with `adb shell am instrument` (never `connectedAndroidTest`, which uninstalls the app and deletes the downloaded models). In particular:

- Answers are written by Gemma 4 E2B on Google's LiteRT-LM (GPU first, CPU as the fallback). The download is about 2.6 GB (2,588,147,712 bytes), pinned to one commit of the model repository and checked against a SHA-256. An answer takes about 3 to 5 seconds on the S24. llama.cpp has been removed (task P9.4): on the S24 CPU, LiteRT-LM scored L232 212, H89 78 and F83 78 against 217, 78 and 81 on the GPU (see `docs/review-fixes/PROGRESS.md`, R2.8b). An old GGUF download left on a phone is deleted once the current model is in place.
- Without the model, search still works and a question shows the closest text from the saved items, with a note that the answer model is not installed.
- PDF text is read from the file's own text layer where it has one (through Jetpack `androidx.pdf`, which opens the file in a separate, isolated process), and from OCR of the drawn page where it has not (first 20 pages). Password-protected PDFs are reported as an error.
- Model downloads are checked against a pinned SHA-256, but the model comes from a third-party Hugging Face repository.
- The quality sets only contain short items (the longest chunk in them is 153 characters), so they cannot show how search behaves on long documents. Long chunks were found on 3 November 2026 to be rejected by the embedder (about 1,500 characters of prose, or 1,100 to 1,250 of a bill) and are now embedded from their beginning; sizing chunks to the limit is task P4.1.
- The test harness uses the small bundled embedder unless it is given `-e embedder models/embedding_gemma.task`; a run without it looks 5 to 10 points worse than the app really is.

## Support

NavMemo is free, with no ads and no tracking. If it helps you, you can support its development on [GitHub Sponsors](https://github.com/sponsors/dark00infinity).

## Licence

© 2027 Deepak Singh. All rights reserved. The source is public so anyone can check what the app does with their data; it is not licensed for reuse, modification or redistribution. To ask about using it, write to deepak02899@gmail.com.
