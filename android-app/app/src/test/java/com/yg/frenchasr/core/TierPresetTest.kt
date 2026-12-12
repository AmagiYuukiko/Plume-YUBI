package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TierPresetTest {

    @Test
    fun asrTierMapsBidirectionally() {
        assertEquals(ModelSpecs.CANARY.id, TierPreset.asrModelId(AsrTier.LIGHT))
        assertEquals(ModelSpecs.QWEN.id, TierPreset.asrModelId(AsrTier.MULTILINGUAL))
        assertEquals(ModelSpecs.COHERE.id, TierPreset.asrModelId(AsrTier.PRECISION))
        assertEquals(ModelSpecs.CLOUD_GEMINI.id, TierPreset.asrModelId(AsrTier.CLOUD))

        assertEquals(AsrTier.LIGHT, TierPreset.asrTierOf(ModelSpecs.CANARY.id))
        assertEquals(AsrTier.MULTILINGUAL, TierPreset.asrTierOf(ModelSpecs.QWEN.id))
        assertEquals(AsrTier.MULTILINGUAL, TierPreset.asrTierOf(ModelSpecs.WHISPER.id))
        assertEquals(AsrTier.MULTILINGUAL, TierPreset.asrTierOf(ModelSpecs.ZIPFORMER_STREAM.id))
        assertEquals(AsrTier.PRECISION, TierPreset.asrTierOf(ModelSpecs.COHERE.id))
        assertEquals(AsrTier.CLOUD, TierPreset.asrTierOf(ModelSpecs.CLOUD_GEMINI.id))
    }

    @Test
    fun translateTierMapsBidirectionally() {
        assertEquals(FreeTranslateParse.GOOGLE, TierPreset.translateEngineId(TranslateTier.FAST_CLOUD))
        assertEquals(FreeTranslateParse.LOCAL_NLLB, TierPreset.translateEngineId(TranslateTier.OFFLINE))
        assertEquals(FreeTranslateParse.GEMINI, TierPreset.translateEngineId(TranslateTier.AI_POLISH))

        assertEquals(TranslateTier.FAST_CLOUD, TierPreset.translateTierOf(FreeTranslateParse.GOOGLE))
        assertEquals(TranslateTier.FAST_CLOUD, TierPreset.translateTierOf(FreeTranslateParse.MYMEMORY))
        assertEquals(TranslateTier.OFFLINE, TierPreset.translateTierOf(FreeTranslateParse.LOCAL_NLLB))
        assertEquals(TranslateTier.OFFLINE, TierPreset.translateTierOf(FreeTranslateParse.LOCAL_OPUS))
        assertEquals(TranslateTier.AI_POLISH, TierPreset.translateTierOf(FreeTranslateParse.GEMINI))
    }

    @Test
    fun tierLabelsIndicesAndDescriptionsAreWellFormed() {
        assertEquals(listOf("轻量", "多语", "精听", "云端"), TierPreset.ASR_LABELS)
        assertEquals(listOf("速译", "离线", "精译"), TierPreset.TRANSLATE_LABELS)

        assertEquals(AsrTier.LIGHT, AsrTier.fromIndex(-1))
        assertEquals(AsrTier.LIGHT, AsrTier.fromIndex(0))
        assertEquals(AsrTier.MULTILINGUAL, AsrTier.fromIndex(1))
        assertEquals(AsrTier.PRECISION, AsrTier.fromIndex(2))
        assertEquals(AsrTier.CLOUD, AsrTier.fromIndex(3))
        assertEquals(AsrTier.CLOUD, AsrTier.fromIndex(99))

        assertEquals(TranslateTier.FAST_CLOUD, TranslateTier.fromIndex(-1))
        assertEquals(TranslateTier.FAST_CLOUD, TranslateTier.fromIndex(0))
        assertEquals(TranslateTier.OFFLINE, TranslateTier.fromIndex(1))
        assertEquals(TranslateTier.AI_POLISH, TranslateTier.fromIndex(2))
        assertEquals(TranslateTier.AI_POLISH, TranslateTier.fromIndex(99))

        for (tier in AsrTier.entries) {
            assertTrue(TierPreset.asrTitle(tier).isNotBlank())
            assertTrue(TierPreset.asrDescription(tier).isNotBlank())
        }
        for (tier in TranslateTier.entries) {
            assertTrue(TierPreset.translateTitle(tier).isNotBlank())
            assertTrue(TierPreset.translateDescription(tier).isNotBlank())
        }
    }
}
