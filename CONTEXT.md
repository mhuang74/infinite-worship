# Infinite Worship

A web app that plays worship songs as a seamless, endless remix by jumping probabilistically between acoustically similar beats.

## Language

**Song Source**:
How a Song came to exist: a User's own upload, or a selection from the SOW Song Catalog.
_Avoid_: import type, origin, unified catalog

**SOW Song Catalog**:
The collection of songs and recordings managed by the Stream of Worship app. A catalog Song is metadata only; its audio is a Recording, content-addressed by the SHA-256 of its audio. Catalog Songs are curated in SOW; users cannot add to or remove from the Catalog, and catalog contents are the same for all Users.
_Avoid_: SOW library, catalog DB, unified catalog (uploads are never catalog content)

**User**:
A visitor of the app whose Library is kept separate from every other visitor's, distinguished without accounts or login. Each User owns exactly one Library.
_Avoid_: account, profile, session

**Library**:
A User's collection of Songs they chose to listen to: Songs they Imported from the Catalog and Songs they uploaded themselves. A Library never contains Songs uploaded by other Users, and Library membership is the only thing Users see that is personal to them.
_Avoid_: catalog, song list

**Import**:
The act of a User selecting a song from the SOW Song Catalog and adding it to that User's Library. If no Song exists for the recording yet, one is created; either way the User's Library gains an entry immediately. Importing the same recording twice is free: the Analysis already exists.
_Avoid_: SOW song (as a noun), catalog song (as a noun)

**Imported Song**:
A Song whose first existence came from an Import. Re-importing the same recording is free: the Analysis already exists. An admin sync refreshes its Lyrics and Song Sections from SOW; audio and Analysis stay immutable.
_Avoid_: SOW song (as a noun), catalog song (as a noun)

**Song**:
An audio track plus its metadata (title, duration, status), from upload or import. Immutable once ready, except Lyrics and Song Sections, the two mutable-from-SOW fields. A Song is global infrastructure — Library membership, not Song identity, is what Users see.
_Avoid_: track, file, upload (as a noun)

**Upload Visibility**:
Uploaded Songs are visible only to the User who uploaded them; they are never shown to, playable by, or addable by other Users, except through a Share Link: any ready Song can be played from a Share Link and explicitly added to another User's Library.
_Avoid_: publishing, contributing

**Share Link**:
A URL that opens a ready Song for playback for any visitor, without Library membership. Opening a Share Link does not add the Song to the visitor's Library; the visitor may explicitly add it.
_Avoid_: public song, published Song, shared library

**Song ID**:
The identity of a Song. Uploaded Songs are content-addressed: byte-identical audio is one Song regardless of filename or who uploaded it. Identical audio arriving through different sources is two Songs that share their audio-derived artifacts. Every form embeds the audio's Content Hash.
_Avoid_: upload id, file hash, filename-derived id

**Analysis**:
The computed remix structure of a Song's audio: beats with cluster, segment, and jump-candidate assignments. Consumed by the player as JSON. Identical audio is analyzed once regardless of source.
_Avoid_: pickle, jukebox object, segments file

**Song Status**:
Lifecycle of a Song through the analysis pipeline: `pending` (awaiting analysis, after upload or import) → `processing` → `ready` | `failed`. Only `ready` Songs are playable.
_Avoid_: state, job state

**Player**:
The client-side Web Audio scheduler that plays a ready Song forever by jumping between similar beats.
_Avoid_: engine, frontend

**Worker**:
The component that runs audio analysis on a pending Song and produces its Analysis.
_Avoid_: backend, server (the old Flask app is "the legacy backend")

**Content Hash**:
The SHA-256 of a Song's audio. The key under which the Analysis is stored; identical audio from any source shares one Analysis.
_Avoid_: song hash, file hash (ambiguous with Song ID)

**Lyrics**:
Time-synced lyric lines for a Song's original linear recording, displayed one line at a time during playback, following the source position of the audio currently sounding — so they remain correct across jumps. Copied at Import and refreshed from SOW by the admin sync; a Song remains playable with its previous Lyrics if the source is unusable. Only Songs whose catalog recording has curated Lyrics are offered from the SOW Song Catalog.
_Avoid_: LRC (storage format), karaoke overlay

**Line Boundary**:
The moment a Lyrics line begins on the source recording. All parsed line times count as Line Boundaries — including Gap Placeholder lines with empty text. Outside the Jump-Back Zone, the Player's automatic jumps are lyric-aligned: a jump's cut and its landing coincide with Line Boundaries (within the alignment windows), while instrumental stretches — intro, mid-song break, outro — jump freely as before.
_Avoid_: lyric timestamp, line start time

**Song Section**:
A labelled time range of a Song's original recording, copied at Import from the SOW Recording's detected sections (the same sections that drive Song Arrangement) and refreshed from SOW by the admin sync; a Song keeps its previous Song Sections if the source is unusable. A Song Section may contain several Lyrics lines; uploaded Songs have none.
_Avoid_: component, segment, scraped lyric section

**Section Type**:
The kind of a Song Section derived from its label: case-insensitive, ignoring punctuation and spacing, and without a trailing number (`Verse 1` and `verse2` are type `verse`; `pre-chorus` is `prechorus`, distinct from `chorus`).
_Avoid_: section label, section name (the verbatim label is separate)

**Song Section Preference**:
The weighting applied to automatic jumps whenever the Song has Song Sections: automatic jumps remain lyric-aligned outside the Jump-Back Zone, and each landing candidate's selection weight is multiplied ×20 when it stays in the same Song Section occurrence and ×5 when it lands in a different Song Section of the same Section Type, multiplied on top of Earlier-Song Preference. Always active for Songs with Song Sections; manual jumps remain unrestricted.

**Shortest Jump Distance**:
The minimum beat-index distance between the leaving beat and an automatic jump's landing beat; user-controlled in whole bars (4 beats each, 1–4 bars, default 2 bars = 8 beats). Manual jumps are unrestricted by this distance.
_Avoid_: jump range, jump size

**Remix Level**:
The user-set baseline attempt probability for normal automatic jumps outside the Jump-Back Zone, displayed as a percentage (15%–85%, default 45%). Manual jumps are unrestricted by it.
_Avoid_: jump probability, remix probability

**Jump-Back Zone**:
The configured end region of a Song, from `max(0, beatCount − jumpBackZoneBars × 4)` to the start of the Crossfade Region. Automatic attempts inside it use the user-set Jump-Back Zone Level instead of Remix Level, bypass the normal 8-beat jump-spacing check and lyric-alignment exit/entry gates, and remain subject to Shortest Jump Distance, Stretch Repeat Cap, and final-crossfade landing exclusion. They may land only on an earlier beat; playback continues sequentially to the crossfade when no earlier landing is eligible. The zone is empty when its configured start is at or after the crossfade boundary.
_Avoid_: Song-End Window, ending boost, outro mode

**Crossfade Region**:
The final effective suffix of a Song, excluded from automatic landings and overlapped into the Song start by the song-end crossfade. Its configured nominal length is `crossfadeBars × 4` beats (1–8 bars, default 5 bars); for each Song it is first shortened down to no less than 1 bar (4 beats) to expose the latest jump-capable departure beat in the nominal suffix, then its start moves later to the earliest beat within ±0.5 s of a Line Boundary in that remaining suffix. If no eligible lyric-aligned start exists — including Songs without Lyrics — playback crossfades only the final 4 beats (1 bar). Playback falls through to it when no earlier landing is eligible. It is derived from a structural per-Song scan that ignores runtime jump-spacing cooldown and Stretch Repeat Cap.
_Avoid_: crossfade length, fade beats, effective crossfade

**Earlier-Song Preference**:
Automatic jumps weight landing candidates by the square of their remaining beats to the end of the Song, favoring landings toward the beginning over landings toward the end; multiplied with Song Section Preference.
_Avoid_: early weighting, backward bias

**Played Stretch**:
A contiguous run of beats heard in source order, beginning at playback start or a jump landing and ending at the beat before the next jump or location boundary. Two Played Stretches are the same exact stretch iff they have the same first and last beat. Pause, seek, restart, a manual jump, a stall skip, or the song-end crossfade starts a new run.
_Avoid_: segment

**Stretch Repeat Cap**:
Automatic playback may play the same Played Stretch at most 8 consecutive times. After the eighth consecutive play ends, an automatic jump may not land on that stretch's first beat. If no other eligible jump candidate remains, playback continues sequentially to the next beat. Manual jumps ignore the cap and reset the repeat count.
_Avoid_: segment

**Landing Fatigue**:
The accumulated disfavor of a beat as an automatic jump landing, halving its selection weight for each automatic jump that landed on it in the current playback session (1/128 after seven landings). Manual jumps do not add to it; stop or restart clears it, while pause, seek, and the song-end crossfade preserve it.
_Avoid_: landing penalty, repeat counter (conflates with Stretch Repeat Cap)

**Kiosk Mode**:
The kiosked Android playback view for placing a tablet in a public place so the rendered characters can be viewed without leaving the app. It exits only after the Kiosk PIN or the build-time admin recovery code, and it is locked with Android screen pinning. Active Kiosk Mode persists across process death and relaunch. The web Zen Mode is not kiosked.
_Avoid_: fullscreen mode, presentation mode, Worship Mode

**Kiosk PIN**:
The 4–6 digit numeric exit credential for Kiosk Mode, stored only as a salted PBKDF2 hash. Cleared by the admin recovery code; changeable from Settings after verifying the current PIN.
_Avoid_: password, unlock code, Worship PIN

**Hot Loop**:
Audible playback whose rolling Playback Window — the last `escapeHotLoopAfterMinutes` of audible time (1–10 minutes, default 3) — has reached the configured duration with at least half of that time in a contiguous span of source beats covering fewer than 25% of the Song's beats. While hot, automatic jump attempts on normal and Jump-Back Zone beats consume no random draw and do not jump; manual jumps remain unrestricted. Pause preserves the accumulated audible window and adds no slices for the paused gap; stop, seek, restart, a manual jump, or the start of the song-end crossfade clears it. Automatic jumps do not clear it.
_Avoid_: trapped loop, repetition detector
