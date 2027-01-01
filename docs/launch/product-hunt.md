# Product Hunt launch kit

Everything the Product Hunt submission form asks for, ready to paste. Maker profile: https://www.producthunt.com/@deepak_singh94

## Before launch day

1. **Publish the website and the first APK** (steps below). The launch links to https://dark00infinity.github.io/NavMemo/, which has the download button, install steps, the ad and the privacy policy.
2. **Use the name NavMemo, not Memory Vault.** The app, its icon, the ads, the store images and the repository are all called NavMemo.
3. **Warm up the account.** Product Hunt shows new makers less; for a week or two before, upvote and comment on a few launches you genuinely like.
4. **Schedule the launch** from the submission form. A Product Hunt day runs from 12:01 AM to 11:59 PM Pacific time, which is 1:31 PM IST to 1:29 PM IST the next day, so launch at 12:01 AM PT to get the whole day. Tuesday to Thursday has the most visitors and the most competition; a weekend is quieter and easier to rank on.
5. **Tell people ahead of time** (friends, colleagues, communities you are part of) that you are launching and that you would love their feedback. Product Hunt forbids asking for upvotes and can demote a launch for it; ask people to try it and comment instead.

## The website and the APK

The page lives in `site/`. `python site/build.py` builds it into `_site/` with the privacy policy and images from `docs/`, and the "Website" GitHub Actions workflow publishes it whenever those files change on `main`. The download button finds the newest GitHub release and links its `.apk` file, showing its version, size and SHA-256 checksum, so a new release needs no change to the page.

One-time setup:

1. **Fill in the privacy policy.** `docs/privacy_policy.md` still says CONTACT NAME, CONTACT EMAIL and DATE OF PUBLICATION, and the build refuses to publish until they are replaced. Use an address you are happy to show publicly.
2. **Turn on Pages.** On GitHub: repository Settings > Pages > Source: GitHub Actions. Then push, or run the "Website" workflow by hand from the Actions tab.
3. **Make the release key, once, and keep it safe.** The APK must be signed with your own release key, never the debug key. Android installs an update only when it is signed with the same key, so this key decides who can ever update the app:
   - Back the `.jks` file and its passwords up somewhere outside this computer. If it is lost, everyone who installed the APK has to uninstall to get a new version, and uninstalling deletes their vault.
   - When you set up the app in Play Console, choose to use this same key as the app signing key (Play App Signing lets you upload your own key instead of having Google generate one). Then the Play version updates the APK in place, with no export and import. If Google generates the key instead, APK users have to export, uninstall and reinstall from Play.

Each release:

1. Raise `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Build with the release key: `./gradlew :app:assembleRelease`, with `keystore.properties` pointing at it.
3. Create a GitHub release tagged like `v1.0.0`, attach `app-release.apk` renamed to `NavMemo-1.0.0.apk`, and write what changed. GitHub shows each file's SHA-256, and so does the website.
4. Install it on your own phone from the website once, the way a visitor would.

## Submission form

**Name** (7 of 40 characters)

NavMemo

**Tagline** (57 of 60)

Save it once, ask when you forget. Private, on your phone

**Description** (307 of 500)

For everyone who forgets things. Snap a photo and add a line ("spare keys: blue drawer"), write a note, or keep the screenshots you already take: tickets, bills, passwords. Later, just ask: "Where are my keys?" "When does my train leave?" NavMemo answers on your phone, with the source. Encrypted, no cloud.

**Launch tags** (3 at most): Android, Privacy, Artificial Intelligence

**Pricing**: Free

**Thumbnail**: `thumbnail-240.png` (240 x 240)

**Gallery**, in this order (1270 x 760 each):

1. `gallery-1.jpg`: Save it once. Ask when you forget (the keys example)
2. `gallery-2.jpg`: The right one, not just a similar one
3. `gallery-3.jpg`: Every answer shows its source (real screen)
4. `gallery-4.jpg`: Stays on your phone
5. `gallery-5.jpg`: Save anything in one tap (real screen)

**Video**: Product Hunt takes a YouTube link. Upload `../promo/navmemo-ad-forget.mp4` to YouTube (unlisted is fine) and paste its link.

**Makers**: you ("I made this"). **Links**: https://dark00infinity.github.io/NavMemo/ as the main link, plus the GitHub repository and the article https://www.furevervow.com/post.html?id=9.

## First comment

Paste this in the form's "First comment" box; Product Hunt posts and pins it when the launch goes live:

> Hi Product Hunt! I'm Deepak, and I forget things. Where I put the spare keys, which shelf the passport went on, the Wi-Fi password at my parents' place. I'd write it down or take a screenshot, and then forget where it was among thousands of others.
>
> So I built NavMemo: a second memory that you can just ask. Snap a photo of where you put something and add a line ("spare keys: blue drawer, behind the chargers"), or write a quick note. The screenshots you already take count too: train tickets, bills, a Wi-Fi password someone sent you. Point it at your Screenshots folder and new ones are added automatically. Later, ask in plain words: "where are my keys?", "my train ticket to Jaipur", "when is the electricity bill due?". The answer comes with the photo, note or screenshot it came from, so you can check it in one tap, and if nothing matches it says so instead of guessing.
>
> You don't organise anything: no folders, no tags needed. Dates it finds (bill due dates, expiry dates, appointments) also show up under Due & Upcoming on the home screen, and answers with a date get an Add to Calendar button.
>
> Because you'll keep codes and private things in it, all of it runs on your phone. The AI model (Google's Gemma 4 E2B) is downloaded once and then answers offline. Your notes, photos and the search index are encrypted with keys kept on the phone. There's no account, no cloud sync and no analytics.
>
> What it needs today: Android 10 or newer, a 64-bit phone with about 6 GB of RAM for the AI answers, and about 3 GB free for the one-time model download. Search works on smaller phones too; only the written answers need the model.
>
> I'd really like to know where it gets things wrong. Save a few things you always forget (or let it read your screenshots), ask about them a week later, and tell me what happened.

## Replies to have ready

**"Is it on iPhone?"** Not yet. It's Android only for now, because it relies on on-device models and APIs I've built and tested on Android.

**"Does anything leave my phone?"** Your files, their text and your questions don't. The app goes online to download the AI models once, and ML Kit (Google's on-device text reader) sends Google technical data about its own use, such as the phone model and how long reading took, but not your pictures or their text. The privacy policy has the details.

**"How accurate is it?"** It's good at finding the right item and quoting from it, and every answer shows its source so you can check. The on-device model is small, so it can word an answer badly or misread a photo; that's why the source is always one tap away, and the "Report this answer" button helps me fix the cases it gets wrong.

**"Why not the Play Store?"** It's on its way there. Until then the website has the same app, signed by me, with its checksum shown; when it reaches Play, the website will say how to move over.

**"Why so big a download?"** The answer model is about 2 GB, plus 165 MB for search, which is the price of running it on the phone instead of sending your notes and photos to a server. It downloads over Wi-Fi unless you allow mobile data, and resumes if interrupted.

## On the day

- Reply to every comment, the same day.
- Share the launch page on your own channels (X, LinkedIn, WhatsApp, Reddit where self-promotion is allowed), asking for feedback rather than upvotes.
- Write down every bug or wish people mention; they are your next release.
