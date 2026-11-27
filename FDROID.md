# F-Droid packaging notes

| Field | Value |
| --- | --- |
| Application ID | `app.polya.notes` |
| Version | 1.6.0 |
| Version code | 15 |
| minSdk / targetSdk / compileSdk | 29 / 35 / 35 |
| License | AGPL-3.0-only |
| Gradle project | Root; Android module `app` |
| Build | `./gradlew :app:assembleRelease` with OpenJDK 17 and Android SDK 35 |
| Artifact | `app/build/outputs/apk/release/app-release-unsigned.apk` |

Notes uses Android platform APIs and AndroidX Biometric 1.1.0, which brings AndroidX app, fragment, lifecycle, and support libraries. These retain their Apache 2.0 licensing and bundled notices. There are no Google Play Services, Firebase, advertising or analytics dependencies, and no app internet permission. The declared runtime-facing permissions cover Android biometric checks and persistent job scheduling after reboot. System document providers get their own file access and are independent of Notes.

Before submission, add the actual public repository, tag the corresponding source commit, provide genuine project and funding links, and generate the F-Droid build recipe from that tag. Confirm the published source matches the selected APK. No F-Droid publication or acceptance is represented here. Any cross-channel update depends on actual signing certificates.

Localized app descriptions are in `fastlane/metadata/android/en-US` and `fastlane/metadata/android/ru-RU`.

## Upstream URLs

- Website: https://notes-webforgelabs.netlify.app/
- SourceCode: https://github.com/Webforgelabs-projects/Notes
- Donate: https://notes-webforgelabs.netlify.app/support
