package app.photofinder.feature.indexing

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import java.io.File
import java.util.Locale

/** What the benchmark reports about the device: model, memory and heat. */
internal class DeviceState(
    private val context: Context,
) {
    fun describe(): String {
        val memory = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        val cpus = Runtime.getRuntime().availableProcessors()
        return "${Build.MANUFACTURER} ${Build.MODEL} (${Build.HARDWARE}), Android ${Build.VERSION.RELEASE}, " +
            "$cpus CPUs, ${memory.totalMem / BYTES_PER_MB} MB RAM"
    }

    val debuggable: Boolean
        get() = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    /** Peak resident memory since the process started: Java heap, ONNX Runtime and bitmaps together. */
    fun peakMemoryMb(): Long =
        File("/proc/self/status")
            .readLines()
            .first { it.startsWith("VmHWM:") }
            .filter(Char::isDigit)
            .toLong() / KB_PER_MB

    /** Battery temperature and the system's throttling status, 0 (none) to 6 (shutdown). */
    fun heat(): String {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenths = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val status = context.getSystemService(PowerManager::class.java).currentThermalStatus
        return "%.1f °C, thermal status %d".format(Locale.ROOT, tenths / TENTHS, status)
    }

    private companion object {
        const val BYTES_PER_MB = 1024L * 1024L
        const val KB_PER_MB = 1024L
        const val TENTHS = 10.0
    }
}
