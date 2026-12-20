package app.shunt

import android.app.Application
import app.shunt.engine.http.RustHttpEngine
import app.shunt.engine.torrent.TorrentEngine
import app.shunt.system.ShuntRuntime

class ShuntApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ShuntRuntime.install(
            app = this,
            engines = listOf(RustHttpEngine(), TorrentEngine(this)),
            githubRepo = BuildConfig.GITHUB_REPO,
        )
    }
}
