#include "english_spell_engine.h"
#include <jni.h>
#include <android/log.h>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#define LOG_TAG "EnglishSpellJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static std::mutex g_spell_mutex;
static std::shared_ptr<myasr::spelling::EnglishSpellEngine> g_spell_engine;

static std::shared_ptr<myasr::spelling::EnglishSpellEngine> getSpellEngine() {
    std::lock_guard<std::mutex> lock(g_spell_mutex);
    return g_spell_engine;
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_example_myasr_context_english_infrastructure_EnglishSpellEngine_nativeInitialize(
    JNIEnv* env,
    jobject /* thiz */,
    jstring model_dir
) {
    if (!model_dir) return JNI_FALSE;
    const char* path_chars = env->GetStringUTFChars(model_dir, nullptr);
    if (!path_chars) return JNI_FALSE;
    std::string path(path_chars);
    env->ReleaseStringUTFChars(model_dir, path_chars);

    std::shared_ptr<myasr::spelling::EnglishSpellEngine> engine;
    {
        std::lock_guard<std::mutex> lock(g_spell_mutex);
        if (!g_spell_engine) {
            g_spell_engine = std::make_shared<myasr::spelling::EnglishSpellEngine>();
        }
        engine = g_spell_engine;
    }

    bool success = engine->Initialize(path);
    return success ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_example_myasr_context_english_infrastructure_EnglishSpellEngine_nativeIsReady(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    auto engine = getSpellEngine();
    return (engine && engine->IsReady()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_example_myasr_context_english_infrastructure_EnglishSpellEngine_nativeSyncUserDictionary(
    JNIEnv* env,
    jobject /* thiz */,
    jobjectArray words_jarr,
    jfloatArray priorities_jarr
) {
    auto engine = getSpellEngine();
    if (!engine || words_jarr == nullptr || priorities_jarr == nullptr) {
        return;
    }
    jsize len = env->GetArrayLength(words_jarr);
    if (len < 0) return;
    if (len == 0) {
        engine->SyncUserDictionary({});
        return;
    }
    jsize prios_len = env->GetArrayLength(priorities_jarr);
    if (prios_len < len) {
        LOGE("nativeSyncUserDictionary mismatched lengths: words=%d, prios=%d", len, prios_len);
        return;
    }
    jfloat* prios = env->GetFloatArrayElements(priorities_jarr, nullptr);
    if (prios == nullptr) return;
    std::vector<myasr::spelling::UserSpellWord> user_words;
    user_words.reserve(len);

    for (jsize i = 0; i < len; ++i) {
        jstring w_jstr = static_cast<jstring>(env->GetObjectArrayElement(words_jarr, i));
        if (w_jstr != nullptr) {
            const char* w_cstr = env->GetStringUTFChars(w_jstr, nullptr);
            if (w_cstr != nullptr) {
                user_words.push_back({std::string(w_cstr), prios[i]});
                env->ReleaseStringUTFChars(w_jstr, w_cstr);
            }
            env->DeleteLocalRef(w_jstr);
        }
    }
    env->ReleaseFloatArrayElements(priorities_jarr, prios, JNI_ABORT);

    engine->SyncUserDictionary(user_words);
}

JNIEXPORT jobjectArray JNICALL
Java_com_example_myasr_context_english_infrastructure_EnglishSpellEngine_nativeSuggestTypo(
    JNIEnv* env,
    jobject /* thiz */,
    jstring word,
    jint max_candidates
) {
    auto engine = getSpellEngine();
    if (!engine || !engine->IsReady() || !word) {
        return env->NewObjectArray(0, env->FindClass("java/lang/String"), nullptr);
    }

    const char* word_chars = env->GetStringUTFChars(word, nullptr);
    if (!word_chars) {
        return env->NewObjectArray(0, env->FindClass("java/lang/String"), nullptr);
    }
    std::string w(word_chars);
    env->ReleaseStringUTFChars(word, word_chars);

    auto suggestions = engine->SuggestTypo(w, max_candidates);

    jclass str_cls = env->FindClass("java/lang/String");
    jobjectArray result = env->NewObjectArray(suggestions.size(), str_cls, nullptr);
    if (!result) return nullptr;
    for (size_t i = 0; i < suggestions.size(); ++i) {
        jstring jstr = env->NewStringUTF(suggestions[i].c_str());
        if (jstr != nullptr) {
            env->SetObjectArrayElement(result, i, jstr);
            env->DeleteLocalRef(jstr);
        }
    }
    return result;
}

JNIEXPORT jstring JNICALL
Java_com_example_myasr_context_english_infrastructure_EnglishSpellEngine_nativeCorrectSentence(
    JNIEnv* env,
    jobject /* thiz */,
    jstring text,
    jstring lang
) {
    auto engine = getSpellEngine();
    if (!engine || !engine->IsReady() || !text) {
        return text;
    }

    const char* text_chars = env->GetStringUTFChars(text, nullptr);
    if (!text_chars) return text;
    std::string t(text_chars);
    env->ReleaseStringUTFChars(text, text_chars);

    std::string l = "en";
    if (lang) {
        const char* lang_chars = env->GetStringUTFChars(lang, nullptr);
        if (lang_chars) {
            l = lang_chars;
            env->ReleaseStringUTFChars(lang, lang_chars);
        }
    }

    std::string corrected = engine->CorrectSentence(t, l);
    return env->NewStringUTF(corrected.c_str());
}

} // extern "C"
