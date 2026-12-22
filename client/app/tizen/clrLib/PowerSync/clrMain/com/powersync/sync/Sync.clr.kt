package com.powersync.sync

import com.powersync.bucket.PowerSyncControlArguments
import com.powersync.build.LIBRARY_VERSION
import com.powersync.connectors.PowerSyncCredentials
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement

internal actual fun userAgent(): String =
    "powersync-kotlin/$LIBRARY_VERSION .NET/${System.Environment.Version} ${System.Runtime.InteropServices.RuntimeInformation.OSDescription}"

/** ktor's engine on .NET reads a response only as fast as it is used, so the stream over HTTP is always the one. */
internal actual fun HttpClient.rSocketSyncStream(
    userAgent: String,
    req: JsonElement,
    credentials: PowerSyncCredentials,
): Flow<PowerSyncControlArguments> = throw UnsupportedOperationException("RSocket is not supported on .NET")

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
internal actual sealed class PowerSyncRSocketError : Throwable()

internal actual fun PowerSyncRSocketError.indicatesInvalidCredentials(): Boolean = false
