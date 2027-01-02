package com.fearmikey.camera

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.fearmikey.camera.data.engine.stabilizer.ClipTrace
import java.io.File

/**
 * Hands the stabilization test data (ClipTrace) to an app the user picks. Debuggable builds only:
 * release builds write no data, and the FileProvider is declared in the debug manifest.
 */
object AppStabilizerShare {
    fun files(context: Context): List<File> = if (ClipTrace.enabled(context)) ClipTrace.files(context) else emptyList()

    fun share(context: Context) {
        val uris = files(context).map { FileProvider.getUriForFile(context, "${context.packageName}.stabilizerdata", it) }
        if (uris.isEmpty()) return
        val send = Intent(Intent.ACTION_SEND_MULTIPLE).setType("application/gzip")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(null, uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        try {
            context.startActivity(Intent.createChooser(send, context.getString(R.string.share_stabilization_data)))
        } catch (_: ActivityNotFoundException) {
        }
    }
}
