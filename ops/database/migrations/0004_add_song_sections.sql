-- Migration 0004: Song Sections for Song Section Mode.
--
-- `sections` carries the SOW Recording's timed sections (the same data Song
-- Arrangement uses) copied into Infinite Worship at Import. Shape:
--   [{"label": "verse", "start": 31.49, "end": 95.14}, ...]
-- Times are seconds on the original recording's timeline (like LRC lyric
-- times), NOT the worker's trimmed analysis timeline. NULL for uploads, or
-- when the SOW recording has no usable sections.
--
-- Apply to the Neon project AFTER 0003_per_user_library.sql:
--   psql "$NEON_CONNECTION_URI" -f sql/migrations/0004_add_song_sections.sql
--
-- Additive and idempotent: safe to re-run.

ALTER TABLE songs ADD COLUMN IF NOT EXISTS sections jsonb;

COMMENT ON COLUMN songs.sections IS
  'Array of {label, start, end} sections copied from the SOW Recording at Import, times in original-recording seconds; NULL for uploads or when unavailable';
