/*
 * whisper_jni.cpp - JNI bridge between Kotlin and whisper.cpp
 *
 * Calls the real whisper.cpp C API. Built from whisper.cpp source
 * (see app/src/main/cpp/CMakeLists.txt).
 */

#include <jni.h>
#include <algorithm>
#include <cctype>
#include <string>
#include <vector>
#include <cstring>
#include <cmath>
#include <cstdint>

#include "whisper.h"

// ---------------------------------------------------------------------------
// Native field/method IDs (cached on first use)
// ---------------------------------------------------------------------------

static jclass g_segmentCls = nullptr;
static jmethodID g_segmentCtor = nullptr;

// Word-level timestamp result classes (TranscriptionWord + java.util.ArrayList).
static jclass g_wordCls = nullptr;
static jmethodID g_wordCtor = nullptr;
static jclass g_listCls = nullptr;
static jmethodID g_listCtor = nullptr;
static jmethodID g_listAdd = nullptr;

// Cached JavaVM + progress-listener method, used to report whisper progress
// (0..100) back to Kotlin from the native progress callback.
static JavaVM *g_vm = nullptr;
static jclass g_progressCls = nullptr;
static jmethodID g_progressMethod = nullptr;

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void * /*reserved*/) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

// whisper.cpp progress callback: forwards the 0..100 value to the Kotlin
// WhisperProgress listener supplied by the caller.
static void whisper_progress_cb(
        whisper_context * /*ctx*/, whisper_state * /*state*/, int progress, void *user_data) {
    if (g_vm == nullptr || user_data == nullptr) {
        return;
    }
    JNIEnv *env = nullptr;
    if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK || env == nullptr) {
        return;
    }
    if (g_progressCls == nullptr) {
        jclass cls = env->FindClass(
                "com/prakash/pmeeting/transcription/WhisperEngine$WhisperProgress");
        if (cls == nullptr) {
            return;
        }
        g_progressCls = reinterpret_cast<jclass>(env->NewGlobalRef(cls));
        env->DeleteLocalRef(cls);
        g_progressMethod = env->GetMethodID(g_progressCls, "onProgress", "(I)V");
    }
    if (g_progressMethod != nullptr) {
        env->CallVoidMethod(reinterpret_cast<jobject>(user_data), g_progressMethod, progress);
    }
}

// ---------------------------------------------------------------------------
// Helper: convert jbyteArray to float array (16-bit PCM -> float32)
// ---------------------------------------------------------------------------

static void pcm16_to_float(const jbyte *pcm, int n_samples, float *out) {
    for (int i = 0; i < n_samples; ++i) {
        // Little-endian 16-bit PCM. jbyte is signed, so shifting a negative
        // byte left is undefined behaviour; reinterpret each byte as unsigned
        // before assembling the sample.
        const uint8_t lo = static_cast<uint8_t>(pcm[2 * i]);
        const uint8_t hi = static_cast<uint8_t>(pcm[2 * i + 1]);
        const int16_t sample = static_cast<int16_t>(
            (static_cast<uint16_t>(hi) << 8) | static_cast<uint16_t>(lo));
        out[i] = static_cast<float>(sample) / 32768.0f;
    }
}

// ---------------------------------------------------------------------------
// JNI: com.prakash.pmeeting.transcription.WhisperEngine
// ---------------------------------------------------------------------------

// ---------------------------------------------------------------------------
// Word-level timestamp helpers (whisper.cpp DTW token timestamps)
// ---------------------------------------------------------------------------

struct NativeWord {
    std::string text;
    int64_t start; // centiseconds, like whisper's segment timestamps
    int64_t end;
};

static bool has_word_character(const std::string &text) {
    for (unsigned char c : text) {
        // Bytes >= 0x80 are part of a UTF-8 multibyte character; treating them
        // as word characters keeps accented/non-Latin words intact.
        if (std::isalnum(c) != 0 || c >= 0x80) return true;
    }
    return false;
}

static bool is_special_token(const std::string &text) {
    // whisper's control tokens look like "[_BEG_]", "[_TT_123]", etc.
    return text.size() >= 2 && text[0] == '[' && text[1] == '_';
}

static std::string trim_leading_spaces(const std::string &text) {
    size_t i = 0;
    while (i < text.size() && std::isspace(static_cast<unsigned char>(text[i])) != 0) ++i;
    return text.substr(i);
}

/**
 * Groups whisper BPE tokens into words for one segment.
 *
 * GPT-2 BPE marks a new word with a leading space (" world"), while sub-word
 * pieces ("believ", "able") and punctuation (".") do not. Punctuation is kept
 * attached to the preceding word, preserving the original sentence text.
 *
 * Token start times come from DTW (t_dtw). A word's end is bounded by the next
 * word's start and a conservative spoken-duration estimate, so a long pause
 * after a word is not attributed to that word. No sentence duration is divided
 * evenly.
 */
static std::vector<NativeWord> build_words(whisper_context *ctx, int i_segment) {
    std::vector<NativeWord> words;
    const int n_tokens = whisper_full_n_tokens(ctx, i_segment);
    const whisper_token eot = whisper_token_eot(ctx);

    NativeWord current{};
    bool has_current = false;

    auto flush = [&]() {
        if (has_current && !current.text.empty()) {
            words.push_back(current);
        }
        current = NativeWord{};
        has_current = false;
    };

    for (int j = 0; j < n_tokens; ++j) {
        const whisper_token_data data = whisper_full_get_token_data(ctx, i_segment, j);
        if (data.id >= eot) continue;

        const char *raw = whisper_full_get_token_text(ctx, i_segment, j);
        if (raw == nullptr) continue;
        std::string token_text(raw);
        if (token_text.empty() || is_special_token(token_text)) continue;

        // t_dtw is the DTW-aligned start of the token in centiseconds. When
        // DTW is enabled every text token gets one (0 is a valid start).
        const int64_t token_start = data.t_dtw;
        if (token_start < 0) continue;

        const bool leading_space =
            std::isspace(static_cast<unsigned char>(token_text[0])) != 0;
        const std::string content =
            leading_space ? trim_leading_spaces(token_text) : token_text;
        if (content.empty()) continue;

        const bool word_like = has_word_character(content);

        if (!has_current) {
            current.text = content;
            current.start = token_start;
            current.end = token_start;
            has_current = true;
        } else if (leading_space && word_like) {
            // A leading space before a word character starts a new word.
            flush();
            current.text = content;
            current.start = token_start;
            current.end = token_start;
            has_current = true;
        } else {
            // Sub-word piece, or punctuation (possibly space-separated).
            if (leading_space && !current.text.empty()) current.text += " ";
            current.text += content;
            current.end = token_start;
        }
    }
    flush();

    // Bound each word's end so pauses between words are not highlighted as
    // part of the previous word.
    const int64_t segment_end = whisper_full_get_segment_t1(ctx, i_segment);
    for (size_t k = 0; k < words.size(); ++k) {
        const int64_t next_start =
            (k + 1 < words.size()) ? words[k + 1].start : segment_end;

        int chars = 0;
        for (unsigned char c : words[k].text) {
            if (std::isalnum(c) != 0 || c >= 0x80) ++chars;
        }
        int64_t cap = 30 + static_cast<int64_t>(chars) * 7; // 300ms + 70ms/char
        cap = std::clamp<int64_t>(cap, 30, 180);            // 300ms .. 1.8s

        int64_t end = words[k].start + cap;
        if (next_start > words[k].start && next_start < end) {
            end = next_start;
        }
        if (end <= words[k].start) {
            end = words[k].start + 5;
        }
        words[k].end = end;
    }

    return words;
}

static jobjectArray build_word_array(JNIEnv *env, const std::vector<NativeWord> &words) {
    if (!g_wordCls) {
        jclass cls = env->FindClass("com/prakash/pmeeting/data/model/TranscriptionWord");
        if (cls == nullptr) return nullptr;
        g_wordCls = reinterpret_cast<jclass>(env->NewGlobalRef(cls));
        env->DeleteLocalRef(cls);
        g_wordCtor = env->GetMethodID(g_wordCls, "<init>", "(Ljava/lang/String;JJ)V");
    }

    jobjectArray array = env->NewObjectArray(
        static_cast<jsize>(words.size()), g_wordCls, nullptr);
    for (size_t i = 0; i < words.size(); ++i) {
        jstring jtext = env->NewStringUTF(words[i].text.c_str());
        jobject word = env->NewObject(
            g_wordCls, g_wordCtor, jtext,
            static_cast<jlong>(words[i].start),
            static_cast<jlong>(words[i].end));
        env->SetObjectArrayElement(array, static_cast<jsize>(i), word);
        env->DeleteLocalRef(word);
        env->DeleteLocalRef(jtext);
    }
    return array;
}

static jobject build_word_list(JNIEnv *env, const std::vector<NativeWord> &words) {
    if (!g_listCls) {
        jclass cls = env->FindClass("java/util/ArrayList");
        if (cls == nullptr) return nullptr;
        g_listCls = reinterpret_cast<jclass>(env->NewGlobalRef(cls));
        env->DeleteLocalRef(cls);
        g_listCtor = env->GetMethodID(g_listCls, "<init>", "()V");
        g_listAdd = env->GetMethodID(g_listCls, "add", "(Ljava/lang/Object;)Z");
    }

    jobject list = env->NewObject(g_listCls, g_listCtor);
    if (list == nullptr) return nullptr;

    jobjectArray array = build_word_array(env, words);
    if (array != nullptr) {
        const jsize n = env->GetArrayLength(array);
        for (jsize i = 0; i < n; ++i) {
            jobject word = env->GetObjectArrayElement(array, i);
            env->CallBooleanMethod(list, g_listAdd, word);
            env->DeleteLocalRef(word);
        }
        env->DeleteLocalRef(array);
    }
    return list;
}

// Builds the TranscriptionSegment[] result from a finished whisper context.
// When [word_timestamps] is true the DTW-aligned words are attached to each
// segment; otherwise each segment's word list is empty.
static jobjectArray build_segments(JNIEnv *env, whisper_context *ctx, bool word_timestamps) {
    int n_segments = whisper_full_n_segments(ctx);

    if (!g_segmentCls) {
        jclass cls = env->FindClass("com/prakash/pmeeting/data/model/TranscriptionSegment");
        if (cls == nullptr) return nullptr;
        g_segmentCls = reinterpret_cast<jclass>(env->NewGlobalRef(cls));
        env->DeleteLocalRef(cls);
        g_segmentCtor = env->GetMethodID(
            g_segmentCls, "<init>", "(JJLjava/lang/String;Ljava/util/List;)V");
    }

    jobjectArray segments = env->NewObjectArray(n_segments, g_segmentCls, nullptr);

    for (int i = 0; i < n_segments; ++i) {
        const char *text = whisper_full_get_segment_text(ctx, i);
        int64_t t0 = whisper_full_get_segment_t0(ctx, i);
        int64_t t1 = whisper_full_get_segment_t1(ctx, i);

        jstring jtext = env->NewStringUTF(text ? text : "");
        // The Kotlin constructor parameter is non-null, so always pass a list
        // (empty when word timestamps are unavailable for this segment).
        const std::vector<NativeWord> words =
            word_timestamps ? build_words(ctx, i) : std::vector<NativeWord>{};
        jobject jwords = build_word_list(env, words);
        jobject segment = env->NewObject(g_segmentCls, g_segmentCtor,
                                         static_cast<jlong>(t0),
                                         static_cast<jlong>(t1),
                                         jtext,
                                         jwords);
        env->SetObjectArrayElement(segments, i, segment);
        if (jwords != nullptr) env->DeleteLocalRef(jwords);
        env->DeleteLocalRef(segment);
        env->DeleteLocalRef(jtext);
    }

    return segments;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_prakash_pmeeting_transcription_WhisperEngine_nativeInit(
        JNIEnv *env, jobject /*thiz*/, jstring modelPath, jint dtwPreset) {

    const char *path = env->GetStringUTFChars(modelPath, nullptr);
    whisper_context_params cparams = whisper_context_default_params();
    if (dtwPreset > 0) {
        // Word-level timestamps require DTW alignment heads. flash_attn is
        // incompatible with DTW in whisper.cpp, so it must be disabled or the
        // library silently turns DTW off.
        cparams.dtw_token_timestamps = true;
        cparams.dtw_aheads_preset =
            static_cast<enum whisper_alignment_heads_preset>(dtwPreset);
        cparams.flash_attn = false;
    }
    whisper_context *ctx = whisper_init_from_file_with_params(path, cparams);
    env->ReleaseStringUTFChars(modelPath, path);

    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT void JNICALL
Java_com_prakash_pmeeting_transcription_WhisperEngine_nativeFree(
        JNIEnv *env, jobject /*thiz*/, jlong ctxPtr) {

    whisper_context *ctx = reinterpret_cast<whisper_context *>(ctxPtr);
    if (ctx) {
        whisper_free(ctx);
    }
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_prakash_pmeeting_transcription_WhisperEngine_nativeTranscribe(
        JNIEnv *env, jobject /*thiz*/, jlong ctxPtr, jbyteArray pcm16, jint sampleRate,
        jint nThreads, jstring language, jboolean wordTimestamps) {

    whisper_context *ctx = reinterpret_cast<whisper_context *>(ctxPtr);
    if (!ctx) {
        return nullptr;
    }

    jbyte *pcm = env->GetByteArrayElements(pcm16, nullptr);
    jsize n_bytes = env->GetArrayLength(pcm16);
    int n_samples = n_bytes / 2;

    std::vector<float> samples(n_samples);
    pcm16_to_float(pcm, n_samples, samples.data());

    env->ReleaseByteArrayElements(pcm16, pcm, JNI_ABORT);

    // Configure transcription parameters using the real whisper API
    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.print_progress = 0;
    params.print_timestamps = 0;
    params.print_realtime = 0;
    params.n_threads = nThreads > 0 ? nThreads : 4;
    params.n_max_text_ctx = 16384;
    params.offset_ms = 0;
    params.duration_ms = 0;

    // Run transcription
    const char *lang = nullptr;
    if (language != nullptr) {
        lang = env->GetStringUTFChars(language, nullptr);
        if (lang != nullptr) {
            params.language = lang;
            params.detect_language = false;
        }
    } else {
        // No language was supplied: let whisper auto-detect it instead of
        // silently forcing English (whisper_full_default_params uses "en").
        // detect_language stays false so whisper detects and then transcribes.
        params.language = nullptr;
        params.detect_language = false;
    }

    int result = whisper_full(ctx, params, samples.data(), n_samples);

    if (lang != nullptr) {
        env->ReleaseStringUTFChars(language, lang);
    }

    // NOTE: do NOT call whisper_free_params(&params) here. whisper_free_params
    // performs `delete params`, which is only valid for the heap-allocated
    // struct returned by whisper_full_default_params_by_ref(). `params` above
    // is a stack value, so deleting it corrupts the heap (Scudo abort).

    if (result != 0) {
        return nullptr;
    }

    return build_segments(env, ctx, wordTimestamps == JNI_TRUE);
}

// New overload: same as nativeTranscribe but reports progress (0..100) to the
// supplied WhisperProgress listener while whisper_full runs.
extern "C" JNIEXPORT jobject JNICALL
Java_com_prakash_pmeeting_transcription_WhisperEngine_nativeTranscribeProgress(
        JNIEnv *env, jobject /*thiz*/, jlong ctxPtr, jbyteArray pcm16, jint sampleRate,
        jint nThreads, jstring language, jboolean wordTimestamps, jobject listener) {

    whisper_context *ctx = reinterpret_cast<whisper_context *>(ctxPtr);
    if (!ctx) {
        return nullptr;
    }

    jbyte *pcm = env->GetByteArrayElements(pcm16, nullptr);
    jsize n_bytes = env->GetArrayLength(pcm16);
    int n_samples = n_bytes / 2;

    std::vector<float> samples(n_samples);
    pcm16_to_float(pcm, n_samples, samples.data());

    env->ReleaseByteArrayElements(pcm16, pcm, JNI_ABORT);

    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.print_progress = 0;
    params.print_timestamps = 0;
    params.print_realtime = 0;
    params.n_threads = nThreads > 0 ? nThreads : 4;
    params.n_max_text_ctx = 16384;
    params.offset_ms = 0;
    params.duration_ms = 0;

    const char *lang = nullptr;
    if (language != nullptr) {
        lang = env->GetStringUTFChars(language, nullptr);
        if (lang != nullptr) {
            params.language = lang;
            params.detect_language = false;
        }
    } else {
        params.language = nullptr;
        params.detect_language = false;
    }

    if (listener != nullptr) {
        params.progress_callback = whisper_progress_cb;
        params.progress_callback_user_data = listener;
    }

    int result = whisper_full(ctx, params, samples.data(), n_samples);

    if (lang != nullptr) {
        env->ReleaseStringUTFChars(language, lang);
    }

    if (result != 0) {
        return nullptr;
    }

    return build_segments(env, ctx, wordTimestamps == JNI_TRUE);
}
