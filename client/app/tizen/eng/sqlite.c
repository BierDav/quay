/* SQLite with PowerSync's core extension inside, which every connection gets as it opens. Compiled by Sqlite.targets. */
#define SQLITE_EXTRA_INIT quay_sqlite_init
#include "sqlite3.c"

int sqlite3_powersync_init(sqlite3 *db, char **error, const sqlite3_api_routines *api);

int quay_sqlite_init(const char *unused) {
  (void)unused;
  return sqlite3_auto_extension((void (*)(void))sqlite3_powersync_init);
}
