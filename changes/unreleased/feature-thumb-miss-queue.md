section: Features

- Thumbnails: one download limit towards Wikimedia for the galleries, "Download images locally" and the size jobs; a thumbnail that waits too long loads from Commons instead (#611).

section: Operations

- Thumbnails: new settings `wlxjury.thumbs.fetches` (3), `miss-wait` (20 seconds), `miss-queue` (100) and `decoders` (4), checked at start (#611).
- Thumbnails: the start fails if `production.conf` sets a `wlxjury.thumbs` limit outside its range: `fetches` and `decoders` 1–16, `miss-wait` 1 second to 5 minutes (with its unit), `miss-queue` 1–10000, and the existing `rate-per-second` 1–100 and `max-attempts` 1–10 (#611).
