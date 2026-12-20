// From k2-fsa/sherpa-onnx commit 37c91a1 (Apache-2.0), kotlin-api/HomophoneReplacerConfig.kt. Unmodified.
package com.k2fsa.sherpa.onnx

data class HomophoneReplacerConfig(
    var dictDir: String = "", // unused
    var lexicon: String = "",
    var ruleFsts: String = "",
)
