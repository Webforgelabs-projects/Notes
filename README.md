<p align="center"><img src="docs/images/icon.svg" width="96" height="96" alt="Graphite Flow app icon"></p>

<h1 align="center">Graphite Flow</h1>
<p align="center"><strong>Your thoughts. Your data. Your space.</strong></p>
<p align="center">A lightweight, offline-first Android notes app by Webforgelabs.</p>

<p align="center">
  <img alt="Android 10+" src="https://img.shields.io/badge/Android-10%2B-45494f">
  <img alt="Around 3 MB" src="https://img.shields.io/badge/APK-~3%20MB-45494f">
  <img alt="Offline first" src="https://img.shields.io/badge/Offline-first-45494f">
  <a href="LICENSE"><img alt="AGPL-3.0-only" src="https://img.shields.io/badge/License-AGPL--3.0--only-45494f"></a>
</p>

<p align="center">
  <a href="https://notes-webforgelabs.netlify.app/">Website</a> ·
  <a href="https://github.com/Webforgelabs-projects/Notes/releases/latest">Download</a> ·
  <a href="https://github.com/Webforgelabs-projects/Notes/releases">Releases</a> ·
  <a href="https://notes-webforgelabs.netlify.app/support">Support the developer</a>
</p>

<p align="center">
  <img src="docs/images/banner.png" width="100%" alt="Notes — A lightweight notes app for Android">
</p>
s
Graphite Flow is a free, open-source app for quick ideas, personal writing, and checklists. Its native interface pairs graphite tones and Liquid Glass with light and dark themes. English and Russian are available in the app.

## Features

- **Write and find.** Format text, add attachments, and organize notes with folders and tags. Edits save automatically. Use global search or editable in-note search with match navigation, pinned notes, and list or gallery views. Set one-time or recurring note reminders.
- **Protect selected notes.** Lock individual notes with the shared password and optionally unlock them using Android biometrics. Locked content and attachments stay encrypted in backups.
- **Recover deleted notes.** Deleting a folder moves its notes to Trash. Items there can be restored for up to 30 days.
- **Export and back up.** Save a note as TXT, Markdown, or PDF. Export the library to a Markdown ZIP, import TXT, Markdown, and ZIP, or use manual and automatic backups. Restore and import merge data into your library. You can encrypt new manual and automatic backups with your shared password.

## Download

Download the signed APK from the [official website](https://notes-webforgelabs.netlify.app/) or [GitHub Releases](https://github.com/Webforgelabs-projects/Notes/releases). Graphite Flow supports **Android 10 and newer**. Use the SHA-256 checksum supplied with the release to confirm the APK you downloaded. Android may ask you to allow installation from the app you used to open the APK.

## Privacy

Graphite Flow stores your library on your device and works offline without an account, ads, subscriptions, analytics, or telemetry. Password protection encrypts the notes you lock. You choose where to export files and where backups go. Automatic backup is optional and checks for due backups while you use Graphite Flow after you choose a folder. Compatible Android document providers can handle their own uploads. Graphite Flow has no cloud service and does not request internet permission.

## Building from source

Use OpenJDK 17, Android SDK Platform 35 and Build Tools 35.0.0. Set `ANDROID_HOME` to your SDK installation. The included Gradle Wrapper uses Gradle 8.10.2.

```sh
git clone https://github.com/Webforgelabs-projects/Notes.git
cd Notes
./gradlew :app:lintRelease :app:assembleRelease
```

The unsigned release APK is at `app/build/outputs/apk/release/app-release-unsigned.apk`. For a build you can install on a clean device, run `./gradlew :app:assembleDebug` and use `app/build/outputs/apk/debug/app-debug.apk`. On Windows, use `gradlew.bat`.

To sign a release with your own key, run `./build-apk.sh [output.apk]` with `POLYA_KEYSTORE`, `POLYA_KEY_ALIAS`, and `POLYA_KEY_PASS_FILE` set locally. Android requires the same signing certificate to update an existing installation.
s
## Support

If you enjoy using Graphite Flow, you can [support Webforgelabs](https://notes-webforgelabs.netlify.app/support) or star the [repository](https://github.com/Webforgelabs-projects/Notes) to help others find it.

## License

Graphite Flow is licensed under the [GNU Affero General Public License v3.0 only (AGPL-3.0-only)](LICENSE). Third-party licenses and attributions are listed in [Third-party notices](THIRD_PARTY_NOTICES.md).

Developed by **Webforgelabs**.
