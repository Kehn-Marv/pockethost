# Moving an existing app and its data to PocketHost

This guide covers bringing an app that already runs somewhere else (a laptop, a VPS, Docker,
Fly.io, Heroku) to PocketHost together with its data, credentials and database schema. The
"Moving an app?" button on a project's Data card shows the short version in the app.

## The move in six steps

1. **Bring the code** into a project: a ZIP file, a folder on the phone, or a Git repository
   (Projects, New). Add a `pockethost.yaml` ([MANIFEST.md](MANIFEST.md)) that declares the
   app's volumes, for example `data` mounted at `data/`.
2. **Bring the credentials**: Config tab, Import .env (or Paste). See
   [Environment variables and secrets](#environment-variables-and-secrets).
3. **Take a consistent copy of the data** on the old host. See
   [Taking a consistent copy](#taking-a-consistent-copy).
4. **Import the data** into the volume: Overview tab, Data card, Import. Review what PocketHost
   found, then choose Replace or Merge.
5. **Deploy and start** the project, and check that it works with the imported data.
6. **Switch over**: stop the old app, take the final copy, import it again with Replace, then point
   clients at the phone. If both copies keep running, their data drifts apart.

## Where data lives on PocketHost

- A **volume** is a folder that survives deploys, rollbacks, restarts, reboots and app updates.
  The manifest mounts each volume at a path inside the app, for example `data/`, and the app also
  finds the first volume in `$POCKETHOST_DATA_DIR` (and each one in `$POCKETHOST_VOLUME_<NAME>`).
- A project without declared volumes still has one, named `data`, available through
  `$POCKETHOST_DATA_DIR`.
- Android deletes app data when PocketHost is uninstalled, when its storage is cleared, and on a
  factory reset. Use encrypted backups (Storage) or Export to keep a copy elsewhere.
- **Use relative paths.** Paths relative to the data folder keep working. Absolute paths that the
  old server saved, such as `/var/app/uploads/1.png` in a database row, do not exist on the
  phone; rewrite them, or have the app join them with `$POCKETHOST_DATA_DIR`.

## Taking a consistent copy

PocketHost checks what it imports but cannot repair a copy that was taken while the data was
changing. Take the copy with one of these methods.

### SQLite

Any of these produces a single, consistent file, even while the app is running:

```sh
sqlite3 app.db ".backup export.db"        # SQLite's online backup
sqlite3 app.db "VACUUM INTO 'export.db'"  # SQLite 3.27 or newer; also compacts the file
```

Rename `export.db` back to the name the app expects before importing, or import it and rename it
afterwards. Alternatively, stop the app and copy the database file together with its `-wal` file
if one exists.

During an import, PocketHost:

- finds SQLite databases by their file header, whatever their name;
- warns when a database arrives with a non-empty `-wal` or `-journal` file, which means it was
  open when it was copied;
- removes `-shm` files, which are scratch memory for one machine (SQLite recreates them);
- opens each database with the same SQLite library the app will use (the one in the embedded
  Python) and runs `PRAGMA integrity_check`. A database that fails, or that needs a newer SQLite
  than PocketHost's, blocks the import. Opening the database also applies a `-wal` file that came
  with it.

### Files (uploads, JSON, models)

Archive the folder's contents, not the folder's absolute path:

```sh
tar czf data.tgz -C /srv/app/data .       # Linux or macOS
```

On Windows, right-click the folder and choose "Compress to ZIP file". Files that change while the
archive is written may be inconsistent; stop the app for the final copy.

### Docker volumes

```sh
docker run --rm -v myvol:/data -v "$PWD":/out alpine tar czf /out/data.tgz -C /data .
```

For a bind mount, archive the host directory with `tar` as above.

### Fly.io volumes

Take a consistent SQLite copy inside the machine, then download it:

```sh
fly ssh console -C "sqlite3 /data/app.db '.backup /data/export.db'"
fly ssh sftp get /data/export.db
```

This needs the `sqlite3` program in the image; otherwise stop the app and copy the files. Fly.io
cannot show secret values again (`fly secrets list` shows only names), so take the values from
your own records.

### Heroku and other platforms without a persistent disk

Their filesystems are reset on every restart, so the data is normally in a managed database. See
[Server databases](#server-databases-postgresql-mysql-redis). `heroku config --shell` prints the
config vars as `NAME=value` lines that Import .env understands.

## Getting the file onto the phone

- **File or archive**: copy it to the phone (USB, a cloud drive app, a download) and choose it
  in the system file picker.
- **Folder**: choose a folder on the phone; PocketHost copies what is inside it.
- **Download from a URL**: an `https://` link, for example a time-limited link from object storage.
  Give the SHA-256 checksum to make PocketHost reject a damaged or different file
  (`sha256sum data.tgz`, `shasum -a 256 data.tgz` or `Get-FileHash data.tgz`). An interrupted
  download resumes when you import again with the same URL. Redirects are followed only from
  https to https; if a link redirects to plain `http://`, use the final https address instead.

## Importing

1. Overview tab, Data card, Import on the volume. Choose the source.
2. PocketHost copies or extracts it into a staging folder. Your current data is not touched yet.
3. The review shows the number of files and their size, the top-level names, the database checks,
   and any warnings. Choose:
   - **Replace** (the default): the volume afterwards holds exactly the imported files.
   - **Merge**: the imported files are added; a file with the same path is overwritten, everything
     else is kept.
4. PocketHost stops the app if it is running, takes a snapshot of the current volume, switches the
   imported data in, starts the app again and waits for its health check. The result appears as a
   message, and the Data card shows "Undo import".

**Undo import** restores the snapshot taken just before the import (a safety snapshot of the
replaced data is kept as well). PocketHost keeps the newest 3 snapshots it takes on its own;
snapshots you take yourself are kept until you delete them.

### Formats and limits

| Accepted | Notes |
|---|---|
| ZIP | Including ZIP64. Detected by content, not by file name. |
| tar, tar.gz | POSIX ustar, pax headers and GNU long names, as written by `tar`, Docker and Python's `tarfile`. |
| A single file | Stored under its own name, for example `app.db`. A `.gz` file that is not a tar archive is stored as it is. |
| A folder | Copied from the system file picker. |

- If the archive's only top-level entry is a folder named like the volume (for example `data/`),
  its contents are imported. Any other single folder is imported as a folder.
- Symbolic links, hard links and device files are skipped and listed; PocketHost never creates
  them.
- An entry with an absolute path or `..` rejects the whole archive. Recreate it with
  `tar -C <folder> .` or by zipping the folder's contents.
- Sparse and multi-volume tar archives are refused.
- `__MACOSX` folders and `.DS_Store` files are dropped.
- The import may use the free storage minus 256 MB (kept free for the phone) minus room for the
  snapshot of the current volume. At most 200,000 entries.

### Data folders inside a project archive

When a new project is created from a ZIP, folder or Git repository, folders that its manifest
declares as volumes are moved out of the source and into the volumes. The data is then stored once
and is not copied into every deployment. When "Pull latest from Git" brings such a folder, it goes
into an empty volume only while the app is stopped; otherwise it is left out and PocketHost says
how to import it.

## Environment variables and secrets

Config tab, Environment: **Import .env** picks a file; **Paste** takes the lines directly.

- Understood: `NAME=value`, `export NAME=value`, spaces around `=`, comments (`#`), unquoted values
  with ` # comment`, single-quoted values (taken literally) and double-quoted values with
  `\n \r \t \" \\`. Quoted values may span lines.
- `${OTHER}` references are not expanded; the value is imported as written, with a note.
- PocketHost suggests a secret when the name contains TOKEN, SECRET, PASSWORD, PASSWD, APIKEY,
  API_KEY, PRIVATE, CREDENTIAL or DSN, when a part of the name between underscores is KEY, PASS,
  PWD, AUTH, SALT, COOKIE, SIGNING, SIGNATURE or WEBHOOK, or when the value is a URL with a
  password (`postgres://user:pw@host/db`). You can change each choice before importing.
- `PORT`, `PORT_*`, `POCKETHOST_*`, `PYTHONHOME` and `LD_LIBRARY_PATH` cannot be imported:
  PocketHost sets them itself. `PATH`, `HOME`, `TMPDIR`, `PYTHONPATH`, `SSL_CERT_FILE`,
  `REQUESTS_CA_BUNDLE`, `PIP_CERT` and `VIRTUAL_ENV` are off by default because they describe the
  old machine.
- A name ends up as either a variable or a secret, never both. Secrets are encrypted on the phone
  and masked in logs; variables are visible in the app. Restart the project to apply them.
- Move credentials out of data files (for example a `config.json` with an API key) into secrets.
  Files in volumes are protected only by Android's storage encryption, and they go into every
  backup even when "Include secrets" is off.

## Server databases (PostgreSQL, MySQL, Redis)

PocketHost cannot run database servers: an Android app can only run programs shipped inside its
APK, and PocketHost ships Python. There are two ways forward.

**Keep the database where it is.** Store its connection URL as a secret (for example
`DATABASE_URL`) and let the app connect over the internet. Use TLS (`sslmode=require` for
PostgreSQL), and expect higher latency than on the old server. A phone's address changes, so a
database that only accepts known IP addresses needs a different rule.

**Convert to SQLite before importing.** This is a change to the app, not only to the data:

```sh
pip install db-to-sqlite psycopg2-binary
db-to-sqlite "postgresql://user:password@host/dbname" app.db --all
```

`db-to-sqlite` copies tables through SQLAlchemy, so MySQL works with a MySQL driver and a
`mysql://` URL. Check the result before relying on it:

- SQLite has flexible column types: dates, decimals and booleans may come back as text or numbers.
- PostgreSQL arrays, JSONB, enums and custom types have no direct SQLite equivalent.
- Sequences, triggers, stored procedures and some constraints are not copied.
- The app must switch to SQLite (for example `sqlite3` or SQLAlchemy with a `sqlite:///` URL), and
  database-specific SQL needs changes.

For Redis, export what the app needs with a short script (for example with `redis-py`, iterate with
`SCAN` and write the values to JSON or SQLite), then import that file.

PocketHost does not convert databases itself: the type and feature differences above make a silent
automatic conversion unsafe.

## Schema migrations on deploy (`migrate:`)

If the new version of the app changes the database schema, add a `migrate:` command to the
manifest:

```yaml
migrate: python manage.py migrate
```

On every deploy, PocketHost then:

1. stops the app if it is running and takes a snapshot of all volumes;
2. runs the command once with the new code and the project's data, variables, secrets and
   filesystem guard, exactly as the app would run (it is not run through a shell, so put several
   steps in one script);
3. if the command fails or runs longer than 15 minutes, restores the snapshot and keeps the
   previous version active;
4. otherwise activates the new version and starts it, if the app was running.

If a deploy of a running project does not become healthy, PocketHost rolls the code back to the
previous version automatically. It does not roll the data back automatically, because that would
discard changes made in the meantime; instead the Overview tab offers to restore the data from the
snapshot taken before the deploy.

Use the framework's own migration tool and list it in `requirements.txt`. The command always runs
with PocketHost's Python (a leading `python` is optional), so start a tool by its module name:
`python manage.py migrate` for Django, `python -m alembic upgrade head` for Alembic. A bare
`alembic upgrade head` would make Python look for a file named `alembic`.

## After the move

- **Clients**: share the service on the local network or through your relay (Sharing card) and
  update the addresses your clients use.
- **Telegram bots**: stop the old instance. If it used a webhook, remove it
  (`https://api.telegram.org/bot<token>/deleteWebhook`). While another program polls or a webhook
  is set, Telegram answers PocketHost with HTTP 409 and the bot shows a conflict.
- **Taking data out again**: Export on the Data card writes a plain ZIP of one volume (not
  encrypted). A backup (Storage) is encrypted and restores into PocketHost.

## Not supported

| Feature | Why not |
|---|---|
| Automatic PostgreSQL or MySQL to SQLite conversion | Type and feature differences make silent conversion unsafe; convert deliberately and check the result. |
| Live sync or replication from the old host | It needs extra programs on the phone or long-lived credentials for the old host. A final copy at switch-over is simpler and safe. |
| Pulling data over SSH or SFTP from inside the app | It would keep server credentials on the phone. Download the file elsewhere and import it, or serve it at an https URL. |

## Troubleshooting

| Message | What to do |
|---|---|
| Not enough free storage | Free up space. The import needs room for the new data, a snapshot of the current volume, and 256 MB kept free. |
| `<file>` is damaged or unreadable | Copy the database again with `sqlite3 app.db ".backup export.db"`. If it was made with a newer SQLite than the phone's, use features the older version understands, or convert it. |
| `<file>` came with its -wal file | The copy was taken while the database was open. Rows may be missing or inconsistent; copy it again with `.backup`. |
| tries to escape the data folder / uses an absolute path | The archive was made with absolute paths or `..`. Recreate it with `tar -C <folder> .`. |
| Sparse files are not supported | Create the archive without `--sparse` (`-S`). |
| The app did not become healthy | Check the Logs tab. If the app cannot use the imported data, use Undo import. |
| The download was interrupted | Import again with the same URL; it resumes where it stopped. |
| Wait until a deploy finishes | Only one deploy, import or restore runs per project at a time. |
