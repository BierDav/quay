package quay.data.sync

import com.powersync.DatabaseDriverFactory

/** The TV's [QuayConnectionFactory], which keeps the profiles' databases in [dataDirectory] (Tizen `Application.Current.DirectoryInfo.Data`). */
fun QuayConnectionFactory(dataDirectory: String): QuayConnectionFactory = DatabaseDriverFactory(dataDirectory)
