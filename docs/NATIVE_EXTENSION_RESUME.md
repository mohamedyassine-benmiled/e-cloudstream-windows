# Optional native extension resume

The additive API lives in `library/src/commonMain/kotlin/com/lagradost/cloudstream3/resume` and is meant to be identical in the e-cloudstream Android and Windows forks.

It is on by default. Starting the app with `-Dcloudstream.nativeResume.experimental=false` switches it off, in the app and in the extension sandbox alike. An extension must ask `NativeResumeBridge.getCapabilities().supports(...)` before it leaves out a fallback of its own; that the class exists says nothing.

An extension that registers no `ContinueWatchingSource` is not affected by any of this: no extra row, no extra requests, no notice.

## Provider-owned Home rows

A row exists only while the extension has cards of a signed-in account to show (`NativeResumeShelf.hasHomeRow`):

| Situation | Home |
| --- | --- |
| Signed in, with entries | The extra row, in front of the extension's own rows |
| Signed out (`getAccountId` is null), login expired, empty list | No row and no notice |
| The first request failed | No row and no notice; asked again with the next refresh |
| A later refresh failed | The row on screen stays |
| Another account, app profile or extension | The old row goes at once |

- Both the provider name and the plugin identity must match the selected source. A row never appears inside another extension, not even one with the same provider name.
- Rows pass through the ordinary Home pipeline: ordering, hiding, pagination, "See all". Cards show progress and time left, and offer resume, open title page and hide on this device.
- Coming back to Home asks the account again (`NativeContinueWatching.refresh`) without emptying the row. Pages already loaded are kept when the first page did not change.
- `NEW_EPISODES` adds a second row, "Watching – New Episodes". It reads the whole account list, so it is refreshed at most every 10 minutes. Its cards start at zero after a fresh check.
- `TITLE_PROGRESS` marks the episodes of a series page: earlier ones of the same season and audio edition count as watched, the saved one uses the account's position, later ones follow the spoiler setting. This lives in memory only.
- Fetching never writes local history. The app's own Continue Watching is unchanged.
- Register once, in `load()`, whether or not someone is signed in, and answer `getAccountId` with null while nobody is. After a login or logout call `ResumeRegistration.invalidate()`. Do not call it while answering a request.

## Extensions in the Windows sandbox

On Windows extensions run in a process of their own (`isolate/ExtensionWorker`), where the app cannot see what they register. `isolate/ResumeLink.kt` connects the two; an extension needs nothing special for it.

- `loadPlugin` answers with the sources the extension registered (path, provider, capabilities). For each one that belongs to a provider of that file the app registers a stand-in (`SandboxedResumeSource`).
- Calls of the stand-in are the `resume` operation of the pipe (`account`, `list`, `new`, `title`, `resolve`, `progress`). The answer is a value or the name of a `ResumeFailure`, never the extension's message.
- The sandbox is untrusted. Descriptions are limited to 256 entries and known capabilities. Answers go through the same `ResumeProviderRegistry` checks as those of an extension in the app; data that does not fit is `INVALID_RESPONSE`.
- Both registries allow 20 seconds. The app's runs out first and cancels the call in the sandbox. The pipe's own limit of 25 seconds is only a backstop. Starting a stopped sandbox counts towards the 20 seconds.
- A restarted sandbox loads its extensions again, which registers their sources there; the stand-ins in the app stay as they are.
- `invalidate()` in the sandbox reaches the app as `resumeChanged`, which reloads at most once every 3 seconds.
- An extension's settings page is a copy of the extension that runs in the app and registers nothing. `registerContinueWatchingSource` gives that copy an inert registration whose `invalidate()` works. Closing the page reloads the rows too. Saving a preference alone does not: extensions save while they answer, and that would never end.
- On Linux, and for extensions trusted to run in the app, sources are registered directly.

## Progress reporting

An extension that declares `REPORT_PROGRESS` gets `reportProgress(ResumePlaybackEvent)` from the player (`resume/NativeProgressReporter.kt`). Whether anything is uploaded, and the user's consent to it, is the extension's business. The app's own history is written as always.

- `episode.episodeId` is the extension's own episode `data`; `itemId` and `episode.seriesId` are the URL of the title page. They are **not** the ids of the extension's account entries.
- Reports are sent about every 20 seconds of playback (`PERIODIC`) and at once on `PAUSE`, `ENDED` and `EXIT`. When the source or episode changes, the last position is sent before the next one starts, usually as `PAUSE`. `EPISODE_CHANGE` is sent only if that position was not reported yet. `SEEK` is not used. Buffering is not reported.
- Live streams, NSFW titles, trailers, local files and videos shorter than 30 seconds are not reported.
- `sequence` rises within a `sessionId` (one player). A report can arrive twice, and a retried one of an earlier episode can arrive after one of a later episode: compare `sequence` before treating a report as the title watched last.
- The account is looked up when a report is delivered. Nobody signed in, or another app profile by then: it is dropped.
- `RETRY_LATER`, a failure or a timeout is tried again after 10 and 30 seconds unless a newer report of that episode exists. Nothing is kept on disk, so a report can be lost when the app closes.
- After an accepted `EXIT` the account row and the title page are asked for again.
- During playback the sandbox may be stopped to free memory. A periodic report does not start it again; pause, end and exit do.

## Minimal host integration policy

- Reuse the existing local Continue Watching card presentation and resume/player flow.
- Add generic inputs for remote episode identity, exact position/duration, display metadata, and scoped callbacks.
- Preserve existing local-history behaviour; fetching remote entries must not create local watches.
- Keep provider HTTP/authentication logic, website matching, and **prefer dub over sub** settings inside the extension, not the app.
- A resolver may choose another audio edition of the requested episode/season, not another episode.
- Expose capabilities only after their UI/player behaviour is installed and tested.
- Preserve old plugin constructors/interfaces. An updated extension must load its optional adapter only after successful version/capability detection on a supported host.

## Current contract

- `RemoteResumeEntry`: stable account/item/episode identities, artwork, episode/season/audio, exact timestamp/duration, optional remote ordering metadata, and a bounded opaque resolver token.
- `ResumeProgress`: retains raw milliseconds while providing clamped seek position, known-duration progress fraction, and remaining time. Unknown duration remains unknown.
- `ContinueWatchingSource`: optional list, exact episode resolver, and player-progress handler.
- `ResumeProviderRegistry`: host-owned source keys, capability/version validation, per-source error isolation, account response validation, bounded calls, and cancellation/invalidation when a source is closed/unregistered.
- No credentials or expiring stream URLs belong in list records or logs. Cancellation cannot undo a network request already accepted by a remote server.

## Tests

```powershell
.\gradlew.bat :library:jvmTest --tests 'com.lagradost.cloudstream3.resume.*'
```

```powershell
.\gradlew.bat :app:test --tests 'com.lagradost.desktop.resume.*' --tests 'com.lagradost.desktop.isolate.ResumeLinkTest'
```

The app tests cover when a row exists, what a refresh keeps, the sandbox stand-in (every call as bytes, failures, signed out, malformed answers, restart) and the progress reporter. In them both ends of the pipe run in one process; the real sandbox process with a real extension is an acceptance test.

The library tests cover version negotiation, raw/clamped timestamps, duration handling, malformed/cross-account records, provider isolation, timeout, caller cancellation, unregister cleanup, stale registration handles, and extension-controlled audio substitution. They do not constitute native UI, full-app, or stock-extension binary compatibility tests.

Signed-in UI/resume and device behaviour remain acceptance tests. No alternative player is planned.
