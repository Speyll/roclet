package com.roclet.mic

private const val PCM16_TO_FLOAT = 1.0f / 32768.0f

/** Converts mono 16-bit PCM samples into interleaved stereo float samples. */
internal fun pcm16ToStereoFloat(source: ShortArray, destination: FloatArray) {
    require(destination.size >= source.size * 2) { "destination buffer is too small" }
    for (i in source.indices) {
        val sample = source[i] * PCM16_TO_FLOAT
        destination[i * 2] = sample
        destination[i * 2 + 1] = sample
    }
}
