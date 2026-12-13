# Telegram Folder Backup

An Android app that copies files from selected device folders into separate private Telegram groups. It uses the Telegram user account you sign in with through TDLib.

## Install and use

1. Download **FolderBackup.apk** from [GitHub Releases](https://github.com/rinsanak/Telegram-Folder-Backup/releases/latest) on Android 8 or later. Open the APK to install it.
2. Create Telegram application credentials at [my.telegram.org/apps](https://my.telegram.org/apps) and enter the API ID and API hash in the app. Then sign in using your Telegram phone number, verification code, and two-step password if enabled. Existing Telegram app sessions work alongside this app. The API ID and hash are entered once per device.
3. Tap **Add folder** and choose a folder using Android's folder picker. Confirm the destination before the app creates its private group. Repeat for other folders.
4. **Upload all now** scans every connected folder, including subfolders. **Automatic upload** in Settings schedules rescans about every six hours when the phone is charging on unmetered Wi-Fi and has enough free storage. Android may defer a scan until the requirements are met. **Upload all now** works on your active internet connection, even when automatic uploads are off.
5. Open **Gallery** to browse uploaded originals by folder. Tap a file to download and open it. Albums can also be discovered from the same Telegram account on another device. Android folder grants are device-specific and must be set up again for new backups.
6. Use **Settings → Update now** for later APK versions. Android may ask you to allow installs from Folder Backup and confirm the update.

Android lets you pick accessible folders such as DCIM, Pictures, Movies and Documents. Its file picker restricts the storage root, Download root and other apps' private directories on newer Android versions. Originals are uploaded as documents to retain their bytes and filenames where possible. Telegram applies its normal file and request limits. The app checks that each backup group is private, has only the signed-in account as a member, and has auto-delete disabled. The selected files are stored in Telegram cloud chats. GitHub stores the app source and APK releases.

## Planned for the next update

- [ ] Add a **+** button inside each Gallery folder. Let the user select files manually and upload them to that folder’s linked Telegram group.
- [ ] Detect duplicate files among uploads using identical file contents, including copies with different filenames.
- [ ] Show duplicate uploads in a separate **Duplicates** tab. Identify the folder for each copy and let the user delete selected Telegram copies while keeping the originals on the phone.

- [ ] Rename the app to a short, distinctive name. **TeleKeep** is a working suggestion.
- [ ] Design a new Android launcher icon to match the new name.

Implement these items and publish the APK when the owner requests the next update.

## Build and release

Use JDK 17, Android SDK platform 35, and Android build tools 35.0.0. Run:

```sh
./gradlew :app:assembleDebug :app:lintDebug
```

The debug APK uses Android debug signing. The release APK uses the persistent production key. Install the release APK for in-place updates. The Gradle wrapper and the TDLib bundle are pinned by SHA-256. Starting with v1.0.1, the APK packages only arm64-v8a for the iQOO Z7 Pro. Its native library is compressed in the APK and Android extracts it during installation. R8 shrinks release Java code while preserving the TDLib JNI bindings and WorkManager class names used by v1.0.0. Third-party license texts are included in the APK from the TDLib build bundle. See [upstream TDLib](https://core.telegram.org/tdlib/docs/) and the [Android build recipe](https://github.com/codaki-apps/tdlib-android).

For a regular release, update **both** `versionName` and `versionCode` in `app/build.gradle`, commit to `main`, and run **Android build and release** from the GitHub Actions tab on `main`, or push the corresponding `vMAJOR.MINOR.PATCH` tag. GitHub Actions builds, signs and verifies the APK, then publishes it as `FolderBackup.apk`. Keep the asset name, stable package ID, release repo and signing certificate consistent for updates. The updater checks the GitHub release SHA-256, Android package name, version code and installed signing certificate before opening the installer.

The repository Actions secret `BACKUP_KEY_PASSWORD` is the signing-passphrase source. The first release workflow uses **initialize_signing** to generate the key and save the encrypted `folder-backup.p12.enc` asset under the `signing-key` GitHub prerelease. Keep this prerelease and Actions secret together. The encrypted asset is safe to distribute with the public project when protected by a strong random passphrase. Raw signing keys, phone numbers, Telegram sessions and Telegram API credentials are intentionally kept out of Git. The CI runner removes the plaintext key after use.

For handoff, give the new maintainer access to this repository and let them run the original release workflow. A clone or fork contains the build instructions and source, while release assets and Actions secrets stay with the original repository. Moving release production to a different repository requires transferring the encrypted key asset and securely provisioning the same passphrase in the destination Actions secret through repository-owner-controlled credential migration. Changing the signing key breaks updates for existing installs.

## Maintainer map

| Area | Location |
| --- | --- |
| Telegram authentication, requests and delivery acknowledgements | `Telegram.java` |
| Persistent folder permissions and file enumeration | `Documents.java` |
| Folder mappings and upload receipts | `BackupStore.java` |
| Background scheduling, Telegram group validation and upload staging | `SyncWorker.java` |
| Backup, Gallery and Settings tabs | `MainActivity.java` |
| Remote albums, pagination and previews | `Archive.java` |
| GitHub updater and APK verification | `Updates.java` |
| Android build, signing and publish pipeline | `.github/workflows/android.yml` |

Folder mappings are tied to the Telegram account ID. Upload receipts are keyed by group, Android document identity, size and modification time. The worker stages the original temporarily because TDLib opens local paths. On send confirmation it records the Telegram message ID and removes the staged file. Pending sends can resume, and recent ambiguous sends are reconciled by the metadata fingerprint in their Telegram caption. Providers that return unchanged size and modification time after a content edit will require a new file identity for that edit to be detected. Gallery shows uploaded files even if the original local folder is unavailable. Downloaded previews and opened files can be cached by TDLib.

Before changing a release, sign into a test account on a real Android phone, select two sample folders with a nested photo, video and PDF, verify that each private group gets its own originals, run the manual upload twice, test background scheduling and check that Gallery opens the files. For updater changes, verify an actual upgrade between two production-signed versions.
