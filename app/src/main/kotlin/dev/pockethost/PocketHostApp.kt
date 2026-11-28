package dev.pockethost

import android.app.Application
import android.util.Log
import androidx.work.Configuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Application entry point. Builds the [AppGraph] on a background thread at process start so the
 * encrypted database is open (and crash recovery has run) before anything needs it.
 */
class PocketHostApp : Application(), Configuration.Provider {

    private val startupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Lazily-built service graph. First access blocks until the database is open. */
    val graph: AppGraph by lazy { AppGraph(this) }

    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    private val _startupError = MutableStateFlow<String?>(null)
    val startupError: StateFlow<String?> = _startupError.asStateFlow()

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setMinimumLoggingLevel(Log.INFO)
            .build()

    override fun onCreate() {
        super.onCreate()
        instance = this
        startupScope.launch {
            try {
                graph
                _ready.value = true
            } catch (t: Throwable) {
                Log.e("PocketHost", "startup failed", t)
                _startupError.value = t.message ?: t::class.simpleName
            }
        }
    }

    companion object {
        @Volatile
        lateinit var instance: PocketHostApp
            private set
    }
}
