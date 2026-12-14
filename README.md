# TeleKeep

An Android app that copies files from selected device folders into separate private Telegram groups. It uses the Telegram user account you sign in with through TDLib.

## Install and use

1. Download **FolderBackup.apk** from [GitHub Releases](https://github.com/rinsanak/Telegram-Folder-Backup/releases/latest) on Android 8 or later. Open the APK to install it.
2. Create Telegram application credentials at [my.telegram.org/apps](https://my.telegram.org/apps) and enter the API ID and API hash in the app. Then sign in using your Telegram phone number, verification code, and two-step password if enabled. Existing Telegram app sessions work alongside this app. The API ID and hash are entered once per device.
3. On **Home**, use **Add phone folder** to link a device folder. Automatic backup and **Upload all now** recursively scan it and every accessible subfolder. Only photos and videos are uploaded. Each linked folder sends its media to a private Telegram group.
4. Use **Create empty folder** on Home to make a Telegram album without linking a phone folder. Open any album in **Gallery** and tap **+** to pick individual photos and videos to upload. Long-press a folder to rename it.
5. Long-press a Gallery photo or video to start selecting. Tap more items to select them, then use **Move selected** to choose a destination. A move places a Telegram copy in the destination and waits for confirmation before removing the source message. Phone files stay in their original locations.
6. In **Duplicates**, select **Scan for duplicates**. It groups uploads with identical file contents, even if their names differ. Keep one copy and move extra Telegram copies to **Cloud Trash & Undo**. Some files from v1.0.x must be downloaded once to verify their contents.
7. **Automatic upload** schedules scans approximately every six hours when Wi-Fi is available and the phone has enough free storage. Android may delay these scans. Turn on **Upload using mobile data** in Settings to allow mobile data for automatic and manual transfers.
8. Tap the download icon on **Home** to fetch the latest compatible signed APK from GitHub. Confirm installation in Android. Version information is in **Settings**.

Android lets you pick accessible folders such as DCIM, Pictures, Movies and Documents. Its file picker restricts the storage root, Download root and other apps' private directories on newer Android versions. Originals are uploaded as documents to retain their bytes and filenames where possible. Telegram applies its normal file and request limits. The app checks that each backup group is private, has only the signed-in account as a member, and has auto-delete disabled. The selected files are stored in Telegram cloud chats. GitHub stores the app source and APK releases.

## Release notes

**v1.3.3** skips hidden files and subfolders, previews pending duplicate choices, and protects one copy per exact-duplicate group during batch moves to Cloud Trash. Long-press a folder for verification, recovery actions, and removal from Home. Removing a folder preserves phone files and Telegram media.

For a secondary backup, create a dedicated private supergroup per album from your second Telegram account and invite the main account with permission to send files. Keep membership limited to your accounts and turn off auto-delete. Link the invite in TeleKeep under **Secondary backup**. TeleKeep reuses the existing Telegram document, records confirmed copies, and leaves unsuccessful copies pending. Use **Restore from secondary group** in Settings to rebuild an album. On Android 12 or later, **Free up phone storage** rechecks both Telegram copies and the local file before asking Android to move selected originals to Trash.

**v1.2.5** adds a long-press **Download** action for Gallery media. Opening a media item continues to use Telegram's private app storage, while explicit downloads are saved to `Download/TeleKeep`. Existing selection, restore, duplicate and backup metadata behavior is preserved.


**v1.2.3** uses WorkManager’s public result API for backup diagnostics. **v1.2.2** adds an icon-only diagnostic toggle in the top bar. Tap once to record TeleKeep and Telegram operation diagnostics, then tap the stop icon to export one redacted text report. Home and Backup Dashboard show phone-folder photo and video totals and confirmed backup counts after a scan. Failed items display their last known reason. Album and search views chronologically use the original capture date when known, label the upload-date fallback, and can read missing dates from older originals on request. New uploads include the known capture date in their Telegram caption. Telegram still assigns the message timestamp when it receives an upload. TeleKeep spaces outgoing uploads and respects Telegram send wait times. Home, navigation and album controls use accessible icons.

**v1.1.0** adds the TeleKeep name and icon, photos-and-videos-only uploads, empty albums, manual additions, album renaming, multi-select moves, a Duplicates tab, and the Home update icon. Existing Telegram groups, phone-folder links, and upload receipts carry over from v1.0.x.

**v1.2.1** reads Telegram chat history directly and checks the sender and backup marker in the app. This fixes the invalid Telegram search filter that could prevent albums from loading and stop new uploads at the duplicate check. Existing pending items can be retried from their album, and failed file backups can be retried from the Backup Dashboard.

## TeleKeep v1.2.0

- **Restore to phone.** Restore a single item, a selection, or an entire album to an Android folder the user chooses. Record relative source paths for new backups and recreate the subfolder tree during restore. Restore older uploads to their album folder when the original path is unavailable. Preserve original bytes and handle filename collisions without overwriting unrelated files.
- **Backup Dashboard.** Show per-folder backed-up, queued, skipped, and failed counts, the active file and transfer progress when available, last result, and waiting reasons such as charging or Wi-Fi. Mark uploads as backed up after Telegram acknowledges delivery. Offer **Retry failed only**.
- **Gallery Search and Filters.** Search across all albums by filename, source path when known, or album. Filter by photo or video, date range, and size. Show the capture date where available and label the upload date when used as a fallback.
- **Skip duplicates before upload.** Reuse exact content hashes to skip confirmed copies in the same destination album, including when the filename differs. If another album has the same file, show the existing location while allowing an intentional copy in the chosen album.
- **Share to TeleKeep.** Accept one or more photos and videos from the Android share sheet. Let the user select the destination album and confirm the upload.
- **Video Quick Play.** Play and seek in supported Telegram-backed videos with partial downloads. Provide a full-download fallback for incompatible files. Test buffering, seeking, and network interruptions on Android.
- **Similar Photo Stacks.** Group visually similar photos on request using thumbnails, show them separately from exact duplicates, and let the user review and choose which to keep. Avoid automatic removal.
- **Free up phone space.** Preview verified local media and the estimated reclaimable space. Unlock it for an album after a successful verified restore to the phone. Confirm the Telegram copy is still accessible, verify the matching local file, and use Android's confirmation and Trash flow where supported. Keep items outside cleanup when the copy or a recoverable deletion path cannot be verified.
- **Reconnect existing backup.** After switching phones or reinstalling, sign in with the same Telegram account and select an existing TeleKeep album. Explicitly link it to an Android folder selected on the new device and resume backups into the same Telegram group. Preserve the album and uploaded media, avoid creating a replacement group, and reconcile against existing exact-content matches before sending new files.
- **Cloud Trash + Undo.** When removing a backed-up item, including from Duplicates, confirm its copy in a private Telegram Trash group before removing the source message. Offer Undo for a move or deletion and restoration from Trash to the original album. Preserve the album and file identity needed for recovery, and leave original phone files in place.
- **Camera and Phone icons inside each album.** Tapping **+** opens an icon-only choice. **Phone** opens the existing photo/video picker and queues the selection for the open album. **Camera** opens the camera directly and queues the confirmed photo for that album without an extra upload step. Store captured photos only in durable app-private temporary storage while pending, without adding them to the phone Gallery or shared storage. Show the photo as pending in its album while offline. Persist the queue across app restarts and resume the upload automatically when an internet connection returns. Delete the temporary file only after Telegram confirms successful delivery to the selected album.

Existing albums and upload receipts carry over. Backups and camera captures wait for an allowed network. Video playback and photo similarity processing run when requested.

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
| Home, Gallery, Duplicates and Settings navigation | `MainActivity.java` |
| Remote albums, pagination and previews | `Archive.java` |
| Telegram moves and exact duplicate checks | `AlbumFiles.java` |
| Upload progress, failures and search | `Dashboard.java`, `GallerySearch.java` |
| Cloud Trash and persisted move Undo | `CloudTrash.java` |
| Restore and verified phone cleanup | `Recovery.java` |
| Queueing camera, picker and share media | `MediaIntake.java` |
| Video playback and perceptual photo stacks | `QuickVideo.java`, `PhotoStacks.java` |
| GitHub updater and APK verification | `Updates.java` |
| Android build, signing and publish pipeline | `.github/workflows/android.yml` |

Folder mappings are tied to the Telegram account ID. Upload receipts are keyed by group, Android document identity, size and modification time. The worker stages the original temporarily because TDLib opens local paths. On send confirmation it records the Telegram message ID and removes the staged file. Pending sends can resume, and recent ambiguous sends are reconciled by the metadata fingerprint in their Telegram caption. Providers that return unchanged size and modification time after a content edit will require a new file identity for that edit to be detected. Gallery shows uploaded files even if the original local folder is unavailable. Downloaded previews and opened files can be cached by TDLib.

Before changing a release, sign into a test account on a real Android phone, select two sample folders with a nested photo, video and PDF, verify that each private group gets its own original photos and videos while excluding the PDF, and run the scan twice. Test a manual upload to a new empty album, long-press rename, multi-select moves, duplicate detection after renaming an identical file, and deletion while the keeper stays available. Verify the charging-only schedule and Gallery playback. For updater changes, verify an actual upgrade between two production-signed versions.
