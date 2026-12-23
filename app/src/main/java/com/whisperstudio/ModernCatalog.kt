package com.whisperstudio

import java.io.File

internal object ModernCatalog {
 const val QWEN = "qwen3-asr-0.6b-int8"
 const val OMNI = "omnilingual-300m-int8"
 const val NEMOTRON = "nemotron-unified-0.6b-int8"
 const val MOON_EN = "moonshine-medium-streaming-en"
 const val MOON_AR = "moonshine-tiny-streaming-ar"
 const val GIGAAM = "gigaam-v2-ru-int8"
 /** Not a transcription model: finds voices that talk at once and reads each on its own ([Overlap]). */
 const val OVERLAP = "overlap-ultra-int8"
 /** Parakeet Ultra's encoder for the NPU of one chip ([NpuEncoder]). */
 const val NPU = "npu-ultra-sm8550"
 const val COHERE = "cohere-transcribe-2-nano-int8"
 /** Languages Cohere Transcribe 2 Nano reads (no Russian). */
 val cohereLanguages = setOf("ar","de","el","en","es","fr","it","ja","ko","nl","pl","pt","vi","zh")

 data class Asset(val path: String,val url: String,val bytes: Long,val sha: String)
 data class Pack(val spec: ModelSpec,val assets: List<Asset>,val contents: Set<String> = emptySet()) {
  val size = assets.sumOf { it.bytes }
  fun installed(folder: File) = folder.isDirectory && File(folder,".verified").readableMarker() &&
      (if(contents.isEmpty()) assets.map { it.path } else contents).all { File(folder,it).length()>0 }
  /** The pack is one plain file (or one plain tar): resumable, and can be imported by hand. */
  val single get() = assets.singleOrNull()?.takeIf { contents.isEmpty() || it.path.endsWith(".tar") }
  private fun File.readableMarker() = isFile && runCatching { readText()==assets.joinToString("\n"){ it.sha } }.getOrDefault(false)
 }
 private const val SHERPA_MODELS = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"
 private fun archive(repoName: String,bytes: Long,sha: String) = listOf(Asset(
    "bundle.tar.bz2",SHERPA_MODELS+"$repoName.tar.bz2",bytes,sha))
 private fun make(key: String,title: String,note: String,assets: List<Asset>,contains: Set<String> = emptySet(),language: String? = null) = Pack(
    ModelSpec(key,title,"${assets.sumOf { it.bytes }/1_000_000} MB",ModelGroup.Modern,note,language=language),assets,contains)
 private const val OMNI_URL = "https://huggingface.co/csukuangfj/sherpa-onnx-omnilingual-asr-1600-languages-300M-ctc-int8-2025-11-12/resolve/6abf1ece20cd2308bdb7d13cd78ec1c44fa4c094/"
 private const val NEMO_URL = "https://huggingface.co/pisar/nemotron-unified-asr-0.6b-sherpa-onnx/resolve/7691099b36bdb2978117a78834442435e55d59f3/"
 val packs = listOf(
    make(COHERE,"Cohere Transcribe 2 Nano · INT8","القارئ الثاني الموصى به للتفريغ الذكي مع Ultra: يعيد السطور المشكوك فيها والأماكن الفاضية، ونادرًا ما يكتب كلامًا من الصمت. 14 لغة منها الإنجليزية والعربية، بدون الروسية. ما يعطي توقيت كل كلمة، فخله قارئًا ثانيًا لا أساسيًا. يوصى بذاكرة 8 GB أو أكثر. (Apache-2.0)",
      archive("sherpa-onnx-cohere-transcribe-2.0-nano-int8",515904224,"9ebcb7a6e2717f685111d515e39e872bc54e9c2bd45c2b16a52e8b619b9cafb3"),
      setOf("cohere-encoder.int8.onnx","cohere-decoder.int8.onnx","tokens.txt")),
    make(QWEN,"Qwen3-ASR 0.6B · INT8","30 لغة تشمل العربية والإنجليزية والفرنسية. يوصى بجهاز بذاكرة 8 GB أو أكثر. يقدر يشتغل احتياطيًا للمقاطع المحددة بعد Ultra.",
      archive("sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25",878702423,"393f8a14e2f5fb96746aaab342997a40641001fbd5bf9592a080a8329178ee96"),
      setOf("conv_frontend.onnx","encoder.int8.onnx","decoder.int8.onnx","tokenizer/merges.txt","tokenizer/tokenizer_config.json","tokenizer/vocab.json")),
    make(NEMOTRON,"Nemotron Labs Unified ASR 0.6B · INT8","25 لغة أوروبية، منها الإنجليزية والروسية والفرنسية. وضع ONNX المحلي التلقائي. يوصى بذاكرة 8 GB أو أكثر.",
      listOf(
      Asset("encoder.onnx",NEMO_URL+"encoder.onnx",659249623,"cc129abcd7f8374bf421d29282047c746c154ca98b6435b358d0cafc926c7250"),
      Asset("decoder.onnx",NEMO_URL+"decoder.onnx",9223194,"18753da5ca260c9252106d9bb9574ff7d14273d7b064daf74ab90fd6db785b32"),
      Asset("joiner.onnx",NEMO_URL+"joiner.onnx",3713589,"4ca733f529e8c695ff971f9a6b940b7909cc9766dffb1e2c854fed759e87edbf"),
      Asset("tokens.txt",NEMO_URL+"tokens.txt",42928,"94139a0b2134fd40664ca72260026fa8a073336bb2f062239c8ecde2c8031763"),
      Asset("LICENSE.md",NEMO_URL+"LICENSE.md",2845,"222d7f77ca2f2c26bf45156776b6d70207a9f963b3d9ff43e659684c1ddd4895"))),
    make(OMNI,"Meta Omnilingual ASR 300M · INT8","أكثر من 1600 لغة، تشمل العربية. يوصى بذاكرة 6 GB أو أكثر.",
      listOf(
      Asset("model.int8.onnx",OMNI_URL+"model.int8.onnx",365352120,"e7c4e54ee4c4c47829cc6667d5d00ed8ea7bef1dcfeef0fce766f77752a2726c"),
      Asset("tokens.txt",OMNI_URL+"tokens.txt",86423,"a7a044c52cb29cbe8b0dc1953e92cefd4ca16b0ed968177b6beab21f9a7d0b31"),
      Asset("LICENSE",OMNI_URL+"LICENSE",581,"a70a523bafbb595c2844104feb313d204904dac91c3d186c05f22a10a71c7a94"))),
    make(MOON_EN,"Moonshine Medium Streaming","الإنجليزية. يوصى بذاكرة 6 GB أو أكثر.",listOf(
      Asset("adapter.ort","https://download.moonshine.ai/model/medium-streaming-en/quantized_26_11_02/adapter.ort",3651256,"cbc25da09b781d3c7e4519fe7e7869d47caa6659e73b7d6f3dcc00613a5947af"),
      Asset("cross_kv.ort","https://download.moonshine.ai/model/medium-streaming-en/quantized_26_11_02/cross_kv.ort",11643720,"5a93856515ee2ba577ab968f1238a55b84e6d4cc55b005f7d82d618d7b2db0fc"),
      Asset("decoder_kv.ort","https://download.moonshine.ai/model/medium-streaming-en/quantized_26_11_02/decoder_kv.ort",147137432,"83916c35fe11999ab1034cbc840602268b4f054282d4d7e0376ff2e55dcd4810"),
      Asset("encoder.ort","https://download.moonshine.ai/model/medium-streaming-en/quantized_26_11_02/encoder.ort",94705336,"29ceb7c83876b44a2c47200f5f864c602e4a91d80fd8a09b17246b5b64f2341d"),
      Asset("frontend.model.ort","https://download.moonshine.ai/model/medium-streaming-en/quantized_26_11_02/frontend.model.ort",28768,"70d3b8de94e3b8e3b81b0fbb019e32a67d3eb40a174292e0db2e3536bdd833ba"),
      Asset("frontend.weights.ort","https://download.moonshine.ai/model/medium-streaming-en/quantized_26_11_02/frontend.weights.ort",11889512,"627934b415c8db6f275a14e59ff419436b27279e00bbc8ea30a274973dfc6dec"),
      Asset("streaming_config.json","https://download.moonshine.ai/model/medium-streaming-en/quantized_26_11_02/streaming_config.json",513,"28e83b7a28e91472692a035e0dae3116422ae43aeb2bef5ed822c44ce89b88af"),
      Asset("tokenizer.bin","https://download.moonshine.ai/model/medium-streaming-en/quantized_26_11_02/tokenizer.bin",249974,"6884b35fd6377d4c4d32336a0bc152f36b64d1e45b6503683cdc238250a8472d"),
    )),
    make(GIGAAM,"GigaAM v2 · روسي متخصص","مخصص للروسية فقط، من SberDevices. أدق من النماذج متعددة اللغات في الروسية، وأخف وأسرع منها (حوالي 172 ميجا). ملاحظة: نص بدون علامات ترقيم ولا حروف كبيرة (أحرف صغيرة فقط). يوصى بذاكرة 3 GB أو أكثر.",
      archive("sherpa-onnx-nemo-transducer-giga-am-v2-russian-2025-04-19",172422327,"6c4bec4c4a70961fc4ec583bf5506089480a9a649c1816ef96b6e4fb8338cd71"),
      setOf("encoder.int8.onnx","decoder.onnx","joiner.onnx","tokens.txt"),language="ru"),
    make(MOON_AR,"Moonshine Arabic Tiny Streaming","العربية. يوصى بذاكرة 4 GB أو أكثر.",listOf(
      Asset("adapter.ort","https://download.moonshine.ai/model/tiny-streaming-ar/quantized_26_08_24/adapter.ort",1318472,"9c1278a338b4ff268fc5741be01446d56ca9cba9ff5f4a75c5e1b2c2e2739361"),
      Asset("cross_kv.ort","https://download.moonshine.ai/model/tiny-streaming-ar/quantized_26_08_24/cross_kv.ort",1288120,"e317af289233894f49da429d4561150c2f61ca86c1b9ca91c6edd3fb4fdeecb5"),
      Asset("decoder_kv.ort","https://download.moonshine.ai/model/tiny-streaming-ar/quantized_26_08_24/decoder_kv.ort",19717336,"5c9a2bf2d9fc543fd4596b3ab4ab8d09f791aac5682eb1379fd8d59e34237db0"),
      Asset("encoder.ort","https://download.moonshine.ai/model/tiny-streaming-ar/quantized_26_08_24/encoder.ort",7772792,"6785ca9932d59265375249a8f3bc62f8333fb4dee6ab7db8dfd6f1daef66f59e"),
      Asset("frontend.model.ort","https://download.moonshine.ai/model/tiny-streaming-ar/quantized_26_08_24/frontend.model.ort",23176,"04c552e66efe3f7206d0a69779864f93bf3cfaf2fa595c9ce5101c8e3854a414"),
      Asset("frontend.weights.ort","https://download.moonshine.ai/model/tiny-streaming-ar/quantized_26_08_24/frontend.weights.ort",2093280,"6cc4d70efffe757452996574d11065e7dac6a7ff0a9be3e2fec1d0266b062b0e"),
      Asset("streaming_config.json","https://download.moonshine.ai/model/tiny-streaming-ar/quantized_26_08_24/streaming_config.json",509,"d31afd7c2dd5ee9ae3fa232312c5b42cb3e4fe1c6e9c53d885f2bea63023790a"),
      Asset("tokenizer.bin","https://download.moonshine.ai/model/tiny-streaming-ar/quantized_26_08_24/tokenizer.bin",135726,"3acea39a89cdf44fa11f10bfdd7d05d9015d901999f8c8fa18988f19dcc6b267"),
    )),
 )
 fun supportedLanguages(key: String) = when(key) {
  QWEN -> "العربية (ar)، الإنجليزية (en)، الصينية (zh)، الكانتونية (yue)، الألمانية (de)، الفرنسية (fr)، الإسبانية (es)، البرتغالية (pt)، الإندونيسية (id)، الإيطالية (it)، الكورية (ko)، الروسية (ru)، التايلندية (th)، الفيتنامية (vi)، اليابانية (ja)، التركية (tr)، الهندية (hi)، الملايوية (ms)، الهولندية (nl)، السويدية (sv)، الدنماركية (da)، الفنلندية (fi)، البولندية (pl)، التشيكية (cs)، الفلبينية (fil)، الفارسية (fa)، اليونانية (el)، المجرية (hu)، المقدونية (mk)، الرومانية (ro)."
  NEMOTRON -> "bg، hr، cs، da، nl، en، et، fi، fr، de، el، hu، it، lv، lt، mt، pl، pt، ro، sk، sl، es، sv، ru، uk"
  OMNI -> "أكثر من 1600 لغة في تحويل Sherpa CTC. من بينها العربية والإنجليزية والفرنسية والإسبانية والألمانية."
  MOON_EN -> "الإنجليزية (en)"
  MOON_AR -> "العربية (ar)"
  GIGAAM -> "الروسية (ru) فقط"
  COHERE -> "الإنجليزية (en)، العربية (ar)، الألمانية (de)، الفرنسية (fr)، الإسبانية (es)، الإيطالية (it)، البرتغالية (pt)، الهولندية (nl)، البولندية (pl)، اليونانية (el)، اليابانية (ja)، الكورية (ko)، الصينية (zh)، الفيتنامية (vi)."
  else -> null
 }
 /** Helpers of a transcription; never offered where a model is chosen. */
 private const val NPU_URL = "https://huggingface.co/timmyboy26/parakeet-ultra-LiteRT-NPU/resolve/291615b16e648b262c3fa3538f9b95b73fd5a69c/parakeet_ultra_encoder_30s_f16_Qualcomm_SM8550.tflite"
 val tools = listOf(Pack(ModelSpec(OVERLAP,"الأصوات المتداخلة · Ultra","1072 MB",ModelGroup.Tools,
    "إذا تكلم شخصان بنفس الوقت، يقرأ كل صوت لحاله ويكتبهم سطرين في نفس المقطع. يشتغل بعد التفريغ على أماكن التداخل فقط. للإنجليزي والروسي و23 لغة أوروبية، بدون العربي. يحتاج ذاكرة 8 GB أو أكثر.",
    "https://github.com/mhmd99123-eng/WhisperStudio/releases/download/models/overlap-ultra-int8.tar"),
    listOf(Asset("bundle.tar","https://github.com/mhmd99123-eng/WhisperStudio/releases/download/models/overlap-ultra-int8.tar",1072261120,"716a83882f741f3d70474b3f0b3bcb5c03337e17d2a50d9354d25cdde8390051")),
    setOf("voices.int8.onnx","voices.int8.data","encoder.int8.onnx","encoder.int8.data","decoder_joint.onnx","vocab.txt","LICENSES.txt")),
   Pack(ModelSpec(NPU,"تسريع Ultra · شريحة NPU","1246 MB",ModelGroup.Tools,
    "يخلي Parakeet Ultra يشتغل على شريحة الذكاء في الجوال بدل المعالج: أسرع وأبرد، والدقة تقريباً نفسها. لشريحة Snapdragon 8 Gen 2 فقط (S23 Ultra). يحتاج نموذج Parakeet Ultra مثبت معه.",NPU_URL),
    listOf(Asset("encoder.tflite",NPU_URL,1246028096,"b5db5b4e5ff014c9d6227ec21bb742421e04733259809cb2c8a351e46c12da37"))))
 /** What this phone can use. */
 val usableTools get() = tools.filter { it.spec.file!=NPU || NpuEncoder.supported }
 fun isTool(key: String) = tools.any { it.spec.file==key }
 fun get(key: String) = (packs+tools).firstOrNull { it.spec.file==key }
}
