// From k2-fsa/sherpa-onnx commit 37c91a1 (Apache-2.0), kotlin-api/DenoisedAudio.kt. Unmodified.
package com.k2fsa.sherpa.onnx

class DenoisedAudio(
    val samples: FloatArray,
    val sampleRate: Int,
) {
    fun save(filename: String) =
        saveImpl(filename = filename, samples = samples, sampleRate = sampleRate)

    private external fun saveImpl(
        filename: String,
        samples: FloatArray,
        sampleRate: Int
    ): Boolean
}
