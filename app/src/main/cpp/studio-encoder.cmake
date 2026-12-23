# Lets another engine (the phone's NPU, NpuEncoder) do Parakeet's sound encoder. whisper.cpp has no
# such door for Parakeet: without a function set, or when it returns false, nothing changes.
# The function gets the normalized log-mel, [n_len][n_mel], and fills [frames][joint] with the
# encoder's output after the joint network's own projection.
# Included by the app's build and by tools/engine_harness; safe to run again on the same sources.
function(studio_encoder_door parakeet_file)
 file(READ "${parakeet_file}" src)
 string(FIND "${src}" "studio_encoder" have)
 if(have GREATER -1)
  return()
 endif()
 macro(door old new)
  string(FIND "${src}" "${old}" at)
  if(at EQUAL -1)
   message(FATAL_ERROR "studio-encoder.cmake does not fit this parakeet.cpp: ${old}")
  endif()
  string(REPLACE "${old}" "${new}" src "${src}")
 endmacro()
 door("    int32_t n_audio_ctx = 0;\n    int32_t sched_encode_n_audio_ctx = 0;"
  "    int32_t n_audio_ctx = 0;\n    int32_t sched_encode_n_audio_ctx = 0;\n    bool    studio_encoded = false; // enc_out holds what studio_encoder gave")
 door("static bool parakeet_encode_internal(\n"
  "bool (*studio_encoder)(const float * mel, int n_mel, int n_len, float * out, int n_frames, int n_joint) = nullptr;\n
static bool parakeet_studio_encode(parakeet_context & pctx, parakeet_state & pstate) {
    pstate.studio_encoded = false;
    if (!studio_encoder || pstate.mel.n_len <= 0) return false;
    // The last mel frame is the padding of the transform, not sound (as in the original model).
    const int n_len    = pstate.mel.n_len > 1 ? pstate.mel.n_len - 1 : pstate.mel.n_len;
    const int n_frames = (n_len + 7) / 8;
    const int n_joint  = (int) pctx.model.joint.enc_w->ne[1];
    if (n_frames > pstate.enc_out->ne[1] || n_joint > pstate.enc_out->ne[0]) return false;
    const int64_t t_start_us = ggml_time_us();
    std::vector<float> out((size_t) n_frames * n_joint);
    if (!studio_encoder(pstate.mel.data.data(), pstate.mel.n_mel, n_len, out.data(), n_frames, n_joint)) return false;
    for (int t = 0; t < n_frames; ++t) {
        ggml_backend_tensor_set(pstate.enc_out, out.data() + (size_t) t * n_joint, (size_t) t * pstate.enc_out->nb[1], n_joint * sizeof(float));
    }
    pstate.n_frames = n_frames;
    pstate.studio_encoded = true;
    pstate.t_encode_us += ggml_time_us() - t_start_us;
    pstate.n_encode++;
    return true;
}

static bool parakeet_encode_internal(\n")
 door("    struct ggml_tensor * enc  = ggml_mul_mat(ctx0, model.joint.enc_w, enc_out);\n    enc = ggml_add(ctx0, enc, model.joint.enc_b);"
  "    struct ggml_tensor * enc;\n    if (pstate.studio_encoded) {\n        enc = ggml_view_1d(ctx0, enc_out, model.joint.enc_w->ne[1], 0);\n    } else {\n        enc = ggml_mul_mat(ctx0, model.joint.enc_w, enc_out);\n        enc = ggml_add(ctx0, enc, model.joint.enc_b);\n    }")
 door("    if (!parakeet_ensure_encode_sched(*ctx, *state, state->n_audio_ctx)) {"
  "    const bool studio_done = parakeet_studio_encode(*ctx, *state);\n    if (!studio_done && !parakeet_ensure_encode_sched(*ctx, *state, state->n_audio_ctx)) {")
 door("    if (!parakeet_encode_internal(*ctx, *state, 0, params.n_threads, params.abort_callback, params.abort_callback_user_data)) {"
  "    if (!studio_done && !parakeet_encode_internal(*ctx, *state, 0, params.n_threads, params.abort_callback, params.abort_callback_user_data)) {")
 door("    if (!parakeet_ensure_encode_sched(*ctx, *state, n_mel_total)) {"
  "    state->studio_encoded = false;\n    if (!parakeet_ensure_encode_sched(*ctx, *state, n_mel_total)) {")
 file(WRITE "${parakeet_file}" "${src}")
endfunction()
