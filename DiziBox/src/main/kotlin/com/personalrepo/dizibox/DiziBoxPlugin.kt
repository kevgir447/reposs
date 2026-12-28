package com.personalrepo.dizibox

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.personalrepo.shared.BrowserFetcher
import com.personalrepo.shared.SourcesDialog
import com.personalrepo.shared.SourcesRuntime

@CloudstreamPlugin
class DiziBoxPlugin : Plugin() {
    override fun load(context: Context) {
        SourcesRuntime.init(context, BuildConfig.SOURCES_URL)
        BrowserFetcher.init(context)

        registerMainAPI(DiziBoxProvider())

        openSettings = { ctx ->
            SourcesDialog.show(
                ctx,
                listOf(DiziBoxProvider.SPEC),
                versionLabel = BuildConfig.PLUGIN_VERSION
            )
        }
    }
}
