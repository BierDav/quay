package io.github.bierdav.quay

import android.app.Application
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import quay.data.di.ActiveProfileHost

class QuayApplication : Application() {
    internal val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val profileHost = ActiveProfileHost(scope = appScope)

    internal lateinit var phoneAuth: PhoneAuth
        private set

    override fun onCreate() {
        super.onCreate()
        PhoneDownloads.init(this)
        phoneAuth = PhoneAuth(this, profileHost, DatabaseDriverFactory(applicationContext))
        appScope.launch { phoneAuth.start() }
    }
}
