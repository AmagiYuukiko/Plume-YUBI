package com.yg.frenchasr.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeviceProfilerTest {

    @Test
    fun nominalRamRoundsAndroidPhysicalValues() {
        assertEquals(24, DeviceProfiler.nominalRamGb(22500))
        assertEquals(16, DeviceProfiler.nominalRamGb(15200))
        assertEquals(12, DeviceProfiler.nominalRamGb(11300))
        assertEquals(8, DeviceProfiler.nominalRamGb(7500))
        assertEquals(6, DeviceProfiler.nominalRamGb(5600))
        assertEquals(4, DeviceProfiler.nominalRamGb(3700))
    }

    @Test
    fun flagship12GbGetsTierSAndCohereRecommendation() {
        val report = DeviceProfiler.analyze(
            DeviceSpecs(
                totalRamMb = 11400,
                availRamMb = 5800,
                freeStorageMb = 45000,
                cpuCores = 8,
                maxCpuMhz = 4320,
                isArm64 = true,
                socModel = "SM8750",
                deviceModel = "OnePlus PKX110"
            )
        )
        assertEquals(12, report.nominalRamGb)
        assertEquals(DeviceTier.S_FLAGSHIP, report.tier)
        assertEquals(DeviceProfiler.PACK_TIER_C, report.recommendedPack.fileName)
        assertEquals(ModelSpecs.COHERE.id, report.recommendedAsrModelId)
        assertEquals(ModelFit.RECOMMENDED, report.fitOf(ModelSpecs.COHERE.id)?.fit)
        assertEquals(4, report.recommendedThreads)
    }

    @Test
    fun mainstream8GbGetsTierAAndQwenRecommendationWithCohereTight() {
        val report = DeviceProfiler.analyze(
            DeviceSpecs(
                totalRamMb = 7480,
                availRamMb = 3200,
                freeStorageMb = 18000,
                cpuCores = 8,
                maxCpuMhz = 2600,
                isArm64 = true,
                socModel = "SM7550",
                deviceModel = "Xiaomi Redmi"
            )
        )
        assertEquals(8, report.nominalRamGb)
        assertEquals(DeviceTier.A_MAINSTREAM, report.tier)
        assertEquals(DeviceProfiler.PACK_TIER_B, report.recommendedPack.fileName)
        assertEquals(ModelSpecs.QWEN.id, report.recommendedAsrModelId)
        assertEquals(ModelFit.RECOMMENDED, report.fitOf(ModelSpecs.QWEN.id)?.fit)
        assertEquals(ModelFit.TIGHT, report.fitOf(ModelSpecs.COHERE.id)?.fit)
    }

    @Test
    fun lightweight6GbGetsTierBAndCanaryRecommendation() {
        val report = DeviceProfiler.analyze(
            DeviceSpecs(
                totalRamMb = 5500,
                availRamMb = 2100,
                freeStorageMb = 12000,
                cpuCores = 8,
                maxCpuMhz = 2000,
                isArm64 = true,
                socModel = "MT6833",
                deviceModel = "OPPO A58"
            )
        )
        assertEquals(6, report.nominalRamGb)
        assertEquals(DeviceTier.B_LIGHTWEIGHT, report.tier)
        assertEquals(DeviceProfiler.PACK_TIER_A, report.recommendedPack.fileName)
        assertEquals(ModelSpecs.CANARY.id, report.recommendedAsrModelId)
        assertEquals(ModelFit.RECOMMENDED, report.fitOf(ModelSpecs.CANARY.id)?.fit)
        assertEquals(ModelFit.NOT_RECOMMENDED, report.fitOf(ModelSpecs.COHERE.id)?.fit)
    }

    @Test
    fun lowStorageDowngradesAndBlocksLargePackImport() {
        val report = DeviceProfiler.analyze(
            DeviceSpecs(
                totalRamMb = 15200,
                availRamMb = 8000,
                freeStorageMb = 900,
                cpuCores = 8,
                maxCpuMhz = 3300,
                isArm64 = true,
                socModel = "SM8650"
            )
        )
        assertEquals(DeviceTier.C_MINIMAL, report.tier)
        assertTrue(report.warnings.any { "剩余空间不足" in it })
        val packCheck = report.evaluatePack(minRamGb = 8, requiredStorageMb = 1200)
        assertFalse(packCheck.canImport)
        assertEquals(PackFitResult.Severity.BLOCK, packCheck.severity)
    }

    @Test
    fun evaluatePackWarnsWhenRamBelowRequirementButAllowsProceed() {
        val report = DeviceProfiler.analyze(
            DeviceSpecs(
                totalRamMb = 7500,
                availRamMb = 3000,
                freeStorageMb = 25000,
                cpuCores = 8,
                maxCpuMhz = 2400,
                isArm64 = true
            )
        )
        val packCheck = report.evaluatePack(minRamGb = 12, requiredStorageMb = 2200)
        assertTrue(packCheck.canImport)
        assertEquals(PackFitResult.Severity.WARN, packCheck.severity)
        assertTrue(packCheck.message.contains("12GB"))
    }
}
