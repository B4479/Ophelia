package io.dsh.localkb

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import java.io.File
import java.io.IOException

/** Compatibility path for user-provided media. No broad storage permission is requested. */
internal fun Context.primarySharedRoot(): File? = runCatching {
    if (Build.VERSION.SDK_INT >= 30)
        getSystemService(StorageManager::class.java)?.primaryStorageVolume?.directory
    else Environment.getExternalStorageDirectory()
}.getOrNull()

/** Retain a real free-space margin while writing an import or restoring a backup.
 * On low space only, ask Android to reclaim eligible cache before opening a file. */
internal object StorageBudget {
    const val MIB = 1024L * 1024L

    // An optional index must never trigger system cache eviction.
    fun canCache(dir: File, reserve: Long) = reserve in 0..(Long.MAX_VALUE-MIB) && dir.usableSpace >= reserve + MIB

    fun requireBytes(context: Context, dir: File, bytes: Long, reserve: Long) {
        require(bytes >= 0L && reserve >= 0L && bytes <= Long.MAX_VALUE - reserve) { "文件大小无效" }
        val need = bytes + reserve
        if (dir.usableSpace >= need) return
        val manager = context.getSystemService(StorageManager::class.java)
        val available = try {
            if (manager == null) false else {
                val volume = manager.getUuidForPath(dir)
                if (manager.getAllocatableBytes(volume) < need) false else {
                    manager.allocateBytes(volume, need)
                    dir.usableSpace >= need
                }
            }
        } catch (_: IOException) { false }
          catch (_: SecurityException) { false }
        require(available) { "存储空间不足，请清理后重试" }
    }
}
