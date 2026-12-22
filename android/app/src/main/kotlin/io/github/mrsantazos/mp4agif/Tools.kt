package io.github.mrsantazos.mp4agif

import android.content.Context
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import java.io.File

/** Los programas que lleva la app: yt-dlp (con Python) y ffmpeg. */
object Tools {
    /** La primera vez los descomprime, y tarda unos segundos. */
    @Synchronized fun prepare(context: Context) {
        YoutubeDL.init(context)
        FFmpeg.init(context)
    }

    /** name: ffmpeg o ffprobe. */
    fun process(context: Context, name: String, args: List<String>): ProcessBuilder {
        val programs = context.applicationInfo.nativeLibraryDir
        val packages = File(context.noBackupFilesDir, "youtubedl-android/packages")
        val builder = ProcessBuilder(listOf("$programs/lib$name.so") + args)
        builder.environment()["LD_LIBRARY_PATH"] =
            listOf("$packages/python/usr/lib", "$packages/ffmpeg/usr/lib", programs).joinToString(":")
        builder.environment()["TMPDIR"] = context.cacheDir.path
        return builder
    }
}
