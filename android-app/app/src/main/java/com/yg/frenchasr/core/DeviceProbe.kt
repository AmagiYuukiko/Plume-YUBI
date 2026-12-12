package com.yg.frenchasr.core

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import java.io.File

/**
 * Android 端本机硬件探测器（薄壳层）：读取真实物理 RAM、可用存储、64 位架构、CPU 主频与 SoC 型号，
 * 交给纯 Kotlin 的 [DeviceProfiler.analyze] 输出分级报告与推荐离线包。
 */
object DeviceProbe {

    fun probe(ctx: Context, modelsRoot: File): DeviceReport {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        if (am != null) {
            runCatching { am.getMemoryInfo(mi) }
        }
        val totalRamMb = mi.totalMem / (1024L * 1024L)
        val availRamMb = mi.availMem / (1024L * 1024L)

        val storageTarget = if (modelsRoot.exists()) modelsRoot else (ctx.getExternalFilesDir(null) ?: ctx.filesDir)
        val freeStorageMb = runCatching {
            val sf = StatFs(storageTarget.absolutePath)
            sf.availableBytes / (1024L * 1024L)
        }.getOrDefault(0L)

        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val maxCpuMhz = readMaxCpuMhz(cores)
        val isArm64 = Build.SUPPORTED_64_BIT_ABIS.any { it.equals("arm64-v8a", ignoreCase = true) }
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { Build.SOC_MODEL }.getOrNull().orEmpty().ifBlank { Build.HARDWARE.orEmpty() }
        } else {
            Build.HARDWARE.orEmpty()
        }
        val model = "${Build.MANUFACTURER.orEmpty()} ${Build.MODEL.orEmpty()}".trim()

        val specs = DeviceSpecs(
            totalRamMb = totalRamMb,
            availRamMb = availRamMb,
            freeStorageMb = freeStorageMb,
            cpuCores = cores,
            maxCpuMhz = maxCpuMhz,
            isArm64 = isArm64,
            socModel = soc,
            deviceModel = model,
            sdkInt = Build.VERSION.SDK_INT
        )
        return DeviceProfiler.analyze(specs)
    }

    /** 尽力读取大核最高主频（kHz → MHz）；部分国产 ROM 收紧 SELinux 权限时静默回退为 0。 */
    private fun readMaxCpuMhz(cores: Int): Int {
        var maxKhz = 0L
        for (i in 0 until cores.coerceAtMost(16)) {
            val khz = runCatching {
                File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                    .takeIf { it.canRead() }
                    ?.readText()
                    ?.trim()
                    ?.toLongOrNull() ?: 0L
            }.getOrDefault(0L)
            if (khz > maxKhz) maxKhz = khz
        }
        return (maxKhz / 1000L).toInt()
    }
}
