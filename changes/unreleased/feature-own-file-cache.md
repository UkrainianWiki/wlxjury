section: Features

- Gallery tiles load every image through this server, a small file itself included (#623).

section: Operations

- Image cache: `wlxjury.thumbs.own-file-max-bytes` (default 1 MiB), the largest file itself kept as it came (#623).
- Image cache: `wlxjury.thumbs.download-max-bytes` (default 16 MiB), the most a download from Wikimedia reads (#623).
- Image cache: `wlxjury.thumbs.parallelism` is checked at start (1 to 16), and `download-max-bytes` must be no larger than `pekko.http.parsing.max-to-strict-bytes` (#623).
