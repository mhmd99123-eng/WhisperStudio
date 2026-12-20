// From k2-fsa/sherpa-onnx commit 37c91a1 (Apache-2.0), kotlin-api/QnnConfig.kt. Unmodified.
package com.k2fsa.sherpa.onnx

data class QnnConfig(
    var backendLib: String = "",
    var contextBinary: String = "",
    var systemLib: String = "",
    var htpPerfMode: Boolean = false,
)
