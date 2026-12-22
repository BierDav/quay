# SerienStream watch sync

Open **Account → Settings → SerienStream (s.to)** in the app to link an account.
Each Quay profile has its own link, history, and sync status. Quay reads new
watches about every ten minutes and refreshes the full, paginated history
every three hours. It keeps its place in PostgreSQL if a full scan spans
several runs. Unlinking removes the connection and its saved credentials.
Episodes match by the show's IMDb identifier and the season and episode
numbers. Quay holds history for shows it has yet to catalogue and applies it
once the matching episodes exist. Imported watches preserve playback position
and duration. Quay sends newly watched episodes back to SerienStream using
its set-watched request. Resetting an imported watch in Quay keeps that reset local.

Run `quay watch-sync` alongside the server or run one pass with
`quay watch-sync --once`. Apply Quay's migrations before starting the worker.
Set `QUAY_STO_CREDENTIAL_KEY` to the same unpadded base64url 32-byte key on
both processes. Quay uses that key to encrypt account credentials before
saving them in PostgreSQL. Keep the key in the deployment's secret store.

The worker uses the site's regular sign-in form and authenticated episode
history. It stops the current pass if the site blocks the request or the
response format changes. The worker logs counts for history reads, imports
and exports.
