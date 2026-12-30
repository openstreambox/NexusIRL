package io.github.mesmerize08.nexusirl.media.pipeline

import io.github.mesmerize08.nexusirl.media.mux.nal.getNalUnits
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig

/**
 * The parameter sets of one encoder (SPS and PPS, for HEVC also the VPS), gathered from its codec
 * config buffers and from the start of its key frames.
 *
 * An encoder may deliver them in one buffer, in several, or only inside the key frame. A picture
 * size can only be decoded with all of them, so [isComplete] decides whether it may be shown.
 */
internal class ParameterSets(private val hevc: Boolean) {
    private var vps: ByteArray? = null
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null

    val isComplete: Boolean
        get() = sps != null && pps != null && (vps != null || !hevc)

    val isEmpty: Boolean
        get() = vps == null && sps == null && pps == null

    /** Everything gathered so far; parts that never came are null. */
    val config: MpegTsVideoConfig
        get() = if (hevc) MpegTsVideoConfig.Hevc(vps, sps, pps) else MpegTsVideoConfig.Avc(sps, pps)

    /** Takes over the parts [config] has and keeps the others. */
    fun add(config: MpegTsVideoConfig) {
        when (config) {
            is MpegTsVideoConfig.Avc -> set(null, config.sequenceParameterSet, config.pictureParameterSet)
            is MpegTsVideoConfig.Hevc -> set(
                config.videoParameterSet,
                config.sequenceParameterSet,
                config.pictureParameterSet,
            )
        }
    }

    /** Takes over the parameter sets inside [accessUnit] (Annex B), if it has any. */
    fun addInline(accessUnit: ByteArray) {
        val units = getNalUnits(accessUnit)
            .filter { it.dataLength > 0 }
            .associateBy(
                { nalType(accessUnit[it.dataOffset()].toInt()) },
                { accessUnit.copyOfRange(it.dataOffset(), it.dataOffset() + it.dataLength) },
            )
        if (hevc) {
            set(units[32], units[33], units[34])
        } else {
            set(null, units[7], units[8])
        }
    }

    private fun nalType(header: Int): Int = if (hevc) (header ushr 1) and 0x3F else header and 0x1F

    private fun set(vps: ByteArray?, sps: ByteArray?, pps: ByteArray?) {
        vps?.takeIf { it.isNotEmpty() }?.let { this.vps = it }
        sps?.takeIf { it.isNotEmpty() }?.let { this.sps = it }
        pps?.takeIf { it.isNotEmpty() }?.let { this.pps = it }
    }
}
