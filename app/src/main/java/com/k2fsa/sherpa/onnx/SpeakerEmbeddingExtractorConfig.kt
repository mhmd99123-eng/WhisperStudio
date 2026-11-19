// From k2-fsa/sherpa-onnx v1.13.6 (Apache-2.0), kotlin-api/SpeakerEmbeddingExtractorConfig.kt. Unmodified.
package com.k2fsa.sherpa.onnx

data class SpeakerEmbeddingExtractorConfig(
    val model: String = "",
    var numThreads: Int = 1,
    var debug: Boolean = false,
    var provider: String = "cpu",
)
