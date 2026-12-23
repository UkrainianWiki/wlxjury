section: Operations

- Start: the app reads the column names of its own database's tables only, also when its database account can see another database with tables of the same names. Before the deploy, add `&nullDatabaseMeansCurrent=true` to the end of `db.default.url` in the server's `/etc/wlxjury-runtime/production.conf` (wlxjury-infra's `production.conf.j2`), as in `conf/wlxjury/production.conf` (#568).
