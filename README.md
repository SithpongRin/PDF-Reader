# PDF Reader

A small, fast PDF reader for Android (made for Samsung phones). **No ads, no tracking.**
The APK is about 200 KB and uses Android's built-in PDF engine.

## Features
- Open PDFs from the file picker, from "Open with" in other apps (Telegram, Files…), or from the **All PDFs** list
- Smooth continuous scrolling, or **page by page** swiping
- Pinch zoom, double-tap zoom, and sharp text at any zoom
- Search text (Android 15+)
- Night mode (inverts page colors)
- Remembers the last page; bookmarks
- Go to page, page slider
- **In-app updates from GitHub Releases**

## Install on the phone
1. On the phone, open the [latest release](https://github.com/SithpongRin/PDF-Reader/releases/latest)
2. Download `PDF-Reader-vX.Y.Z.apk` and open it
3. Allow "Install unknown apps" for your browser / My Files when asked

After that the app checks GitHub when you open it and offers new versions itself.

## Publish a new version
1. Push your code changes to `main`
2. GitHub → **Actions** → **Release APK** → **Run workflow**
3. Type the new version (for example `1.0.1`, it must be higher than the last one) and what's new
4. GitHub Actions builds a signed APK and creates the release. Phones pick it up automatically.

## Build on a PC
```
gradlew assembleRelease
```
Signing uses `keystore.properties` + `release.jks` (not in git). In GitHub Actions the key comes from
the repository secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.

> **Keep `release.jks` and `keystore.properties` safe (back them up).** Every update must be signed with
> the same key, or phones will refuse to install it.
