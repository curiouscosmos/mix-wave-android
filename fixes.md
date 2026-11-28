# Audio Player & App Audit — Fixes Checklist

## High Severity (Crashes / Broken Features / Infinite Loops)

- [x] **1. `BookmarksFragment` & `ClipHistoryFragment` render completely blank**
  - **Files:** `application/vlc-android/src/org/videolan/vlc/gui/bookmarks/BookmarksFragment.kt:26-41`, `application/vlc-android/src/org/videolan/vlc/gui/cliphistory/ClipHistoryFragment.kt:26-41`, `application/vlc-android/src/org/videolan/vlc/gui/BaseFragment.kt:31`
  - **Details:** Neither fragment overrides `onCreateView()` to inflate `R.layout.fragment_bookmarks` / `R.layout.fragment_clip_history`, and `BaseFragment` does not inflate a layout either. `onCreateView()` returns `null`, so `onViewCreated()` never runs.

- [x] **2. `DiscourseClipService` hangs forever when downloading a track for clipping**
  - **Files:** `application/vlc-android/src/org/videolan/vlc/discourse/DiscourseClipService.kt:95-105`, `application/vlc-android/src/org/videolan/vlc/discourse/DiscourseDownloads.kt:78-81`
  - **Details:** Inside `while (source == null)`, `downloads.progress(audio)` reads the stale in-memory `cache[audio.id]` without refreshing from `DownloadManager`. Progress stays indeterminate forever, and if the download fails, `progress.state` never becomes `FAILED`, causing an infinite 1-second loop until Android's `dataSync` FGS timeout kills the service.

- [x] **3. Detached-fragment crash in `AudioPlayer.updatePlayPause()` → `updatePlayerActions()`**
  - **File:** `application/vlc-android/src/org/videolan/vlc/gui/audio/AudioPlayer.kt:811-838`
  - **Details:** `updatePlayPause()` calls `updatePlayerActions()` (which unconditionally calls `requireContext()` and `getString()`) **before** its `val ctx = context ?: return` guard. Firing during fragment teardown or config change throws `IllegalStateException`.

- [x] **4. Detached-fragment crash after network call in `AudioPlayer` "Discourse" button**
  - **File:** `application/vlc-android/src/org/videolan/vlc/gui/audio/AudioPlayer.kt:434-449`
  - **Details:** Uses `lifecycleScope.launch` (up to 15s network timeout) and then calls `requireContext()` / `requireActivity()` without checking attachment or using `viewLifecycleOwner.lifecycleScope`.

- [x] **5. `AudioBrowserFragment` view leak & detached-fragment crash in `startMixerService()`**
  - **File:** `application/vlc-android/src/org/videolan/vlc/gui/audio/AudioBrowserFragment.kt:370-399`, `681-688`
  - **Details:** `refreshMixerControls` captures view references and `requireContext()` and is never cleared in `onDestroyView()`. `startMixerService()` awaits `PlaybackService.serviceFlow` on `lifecycleScope` and invokes `refreshMixerControls?.invoke()`, crashing if the view is destroyed/detached while the service starts.

---

## Medium Severity (Audio Glitches / NPEs / Broken UX / Leaks)

- [x] **6. Audio Mixer volume spike during fade-in**
  - **File:** `application/vlc-android/src/org/videolan/vlc/PlaybackService.kt:2096-2128`
  - **Details:** `playAudioMixer()` starts at volume `0` and fades up to `mixerVolume`, but the `MediaPlayer.Event.Playing` listener immediately calls `newPlayer.setVolume(mixerVolume)`, causing an audible spike before `fadeAudioMixer()` steps it back down.

- [x] **7. Mixer volume not persisted & shows 50% when `PlaybackService.instance` is null**
  - **File:** `application/vlc-android/src/org/videolan/vlc/gui/audio/AudioBrowserFragment.kt:364-383`
  - **Details:** Adjusting volume before playback starts doesn't persist `KEY_AUDIO_MIXER_VOLUME` to `Settings`, and `update()` hardcodes `service?.mixerVolume ?: 50` instead of reading the saved preference.

- [x] **8. Mixer Loop toggle re-triggers `OnCheckedChangeListener` recursively**
  - **File:** `application/vlc-android/src/org/videolan/vlc/gui/audio/AudioBrowserFragment.kt:380-398`
  - **Details:** Setting `loop.isChecked = ...` inside `update()` fires the `OnCheckedChangeListener`, which calls `setAudioMixerLoop()` and recursively invokes `update()`.

- [x] **9. Deleted Audio Mixer files persist and fail silently**
  - **Files:** `application/vlc-android/src/org/videolan/vlc/providers/medialibrary/AudioMixerProvider.kt:46-49`, `application/vlc-android/src/org/videolan/vlc/PlaybackService.kt:2054-2058`
  - **Details:** Missing files fall back to an abstract `MediaWrapper`, remain selectable, and `mixerPlayer`'s listener ignores `MediaPlayer.Event.EncounteredError` so `mixerEnabled` stays stuck `true`.

- [x] **10. `DiscourseDownloadStore` NPE when `DownloadManager.query()` returns `null`**
  - **File:** `application/vlc-android/src/org/videolan/vlc/discourse/DiscourseDownloads.kt:188`, `295`
  - **Details:** `manager.query(...).use { cursor -> ... }` doesn't guard against a `null` `Cursor` (happens if system Download Manager is disabled/unavailable).

- [x] **11. Unconditional 1-second `DownloadManager` polling in `AudioPlayer`**
  - **File:** `application/vlc-android/src/org/videolan/vlc/gui/audio/AudioPlayer.kt:294-302`
  - **Details:** Runs continuously while `MainActivity` is in the foreground—even when the player is collapsed and no download is active—querying `DownloadManager` on the main dispatcher every second.

- [x] **12. Activity-scoped `LiveData` observer leak in `AudioPlayer`**
  - **File:** `application/vlc-android/src/org/videolan/vlc/gui/audio/AudioPlayer.kt:490-494`
  - **Details:** `bookmarkModel.dataset.observe(requireActivity())` should use `viewLifecycleOwner` to avoid duplicate observers on view recreation.

- [x] **13. Bookmark button disabled alpha overwritten on player slide (landscape/tablet)**
  - **File:** `application/vlc-android/src/org/videolan/vlc/gui/audio/AudioPlayerAnimator.kt:292-294`
  - **Details:** `binding.playerBookmark.alpha = slideOffset` overwrites the `0.4f` disabled alpha set during the 5s cooldown / 20-bookmark limit.

- [x] **14. Failed like/unlike never shows error toast**
  - **Files:** `application/vlc-android/src/org/videolan/vlc/gui/audio/DiscourseLikesUi.kt:61-72`, `application/vlc-android/src/org/videolan/vlc/discourse/DiscourseRepository.kt:133-180`
  - **Details:** `DiscourseRepository` wraps like/unlike calls in `safely(null)`, swallowing exceptions so `DiscourseLikesUi`'s `catch` block is unreachable.

- [x] **15. Cold-start Discourse deep link skips `StartActivity` init & has no back stack**
  - **File:** `application/vlc-android/src/org/videolan/vlc/StartActivity.kt:164-168`
  - **Details:** Returns early before medialibrary/first-run setup and finishes `StartActivity`, so pressing Back exits the app instead of returning to `MainActivity`.

---

## Low Severity

- [ ] **16. `DebugLogService` missing `foregroundServiceType` on Android 14+**
  - **File:** `application/vlc-android/AndroidManifest.xml:1187-1188`
  - **Details:** Missing `android:foregroundServiceType="specialUse"` and `FOREGROUND_SERVICE_SPECIAL_USE`.

- [ ] **17. Native `MediaPlayer` leak if `old.stop()` throws in `PlayerController.recoverAudioPlayback()`**
  - **File:** `application/vlc-android/src/org/videolan/vlc/media/PlayerController.kt:438-441`
  - **Details:** Needs `try { old.stop() } finally { old.release() }`.

- [ ] **18. Out-of-bounds `index` bug in `PlaylistManager.playIndex()`**
  - **File:** `application/vlc-android/src/org/videolan/vlc/media/PlaylistManager.kt:581-588`
  - **Details:** Clamps `currentIndex = 0` but still calls `mediaList.getMedia(index)`.
