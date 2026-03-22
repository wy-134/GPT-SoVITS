#include <jni.h>

#include <cstring>
#include <cstdlib>
#include <mutex>
#include <string>
#include <vector>

#include <android/log.h>
#include <unistd.h>

// OpenJTalk frontend headers (vendored in open_jtalk-1.11).
#include "mecab.h"
#include "njd.h"
#include "jpcommon.h"

#include "text2mecab.h"
#include "mecab2njd.h"
#include "njd_set_pronunciation.h"
#include "njd_set_digit.h"
#include "njd_set_accent_phrase.h"
#include "njd_set_accent_type.h"
#include "njd_set_unvoiced_vowel.h"
#include "njd_set_long_vowel.h"
#include "njd2jpcommon.h"

namespace {

constexpr const char* kLogTag = "openjtalk_g2p";

struct G2pContext {
  std::mutex mu;
  bool loaded = false;
  Mecab mecab{};
  NJD njd{};
  JPCommon jpcommon{};
};

G2pContext g_ctx;

void ClearAllLocked() {
  Mecab_clear(&g_ctx.mecab);
  NJD_clear(&g_ctx.njd);
  JPCommon_clear(&g_ctx.jpcommon);
  g_ctx.loaded = false;
}

bool EnsureInitializedLocked(const char* dict_dir) {
  if (g_ctx.loaded) return true;

  Mecab_initialize(&g_ctx.mecab);
  NJD_initialize(&g_ctx.njd);
  JPCommon_initialize(&g_ctx.jpcommon);

  // Prefer loading the same user dictionary used by GPT-SoVITS desktop pipeline if present.
  // (We ship it as open_jtalk_dic_utf_8-1.11/user.dict in assets.)
  std::string user_dic = std::string(dict_dir) + "/user.dict";

  std::vector<std::string> args;
  args.emplace_back("mecab");
  args.emplace_back("-d");
  args.emplace_back(dict_dir);
  if (access(user_dic.c_str(), R_OK) == 0) {
    args.emplace_back("-u");
    args.emplace_back(user_dic);
  }

  std::vector<char*> argv;
  argv.reserve(args.size());
  for (const auto& a : args) argv.push_back(strdup(a.c_str()));

  MeCab::Model* model = MeCab::createModel(static_cast<int>(argv.size()), argv.data());
  for (char* p : argv) free(p);
  argv.clear();

  if (model == nullptr) {
    __android_log_print(ANDROID_LOG_ERROR, kLogTag, "MeCab::createModel failed for dict dir: %s", dict_dir);
    ClearAllLocked();
    return false;
  }

  MeCab::Tagger* tagger = model->createTagger();
  if (tagger == nullptr) {
    delete model;
    __android_log_print(ANDROID_LOG_ERROR, kLogTag, "model->createTagger() failed for dict dir: %s", dict_dir);
    ClearAllLocked();
    return false;
  }

  MeCab::Lattice* lattice = model->createLattice();
  if (lattice == nullptr) {
    delete model;
    delete tagger;
    __android_log_print(ANDROID_LOG_ERROR, kLogTag, "model->createLattice() failed for dict dir: %s", dict_dir);
    ClearAllLocked();
    return false;
  }

  g_ctx.mecab.model = static_cast<void*>(model);
  g_ctx.mecab.tagger = static_cast<void*>(tagger);
  g_ctx.mecab.lattice = static_cast<void*>(lattice);

  g_ctx.loaded = true;
  return true;
}

jobjectArray MakeEmptyStringArray(JNIEnv* env) {
  jclass stringCls = env->FindClass("java/lang/String");
  return env->NewObjectArray(0, stringCls, nullptr);
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_yingfanqaq_gptsovits_offline_OpenJTalkG2P_nativeInit(JNIEnv* env, jobject /*thiz*/,
                                                             jstring j_dict_dir) {
  if (j_dict_dir == nullptr) return JNI_FALSE;
  const char* dict_dir = env->GetStringUTFChars(j_dict_dir, nullptr);
  if (!dict_dir) return JNI_FALSE;

  std::lock_guard<std::mutex> lock(g_ctx.mu);
  const bool ok = EnsureInitializedLocked(dict_dir);
  env->ReleaseStringUTFChars(j_dict_dir, dict_dir);
  return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_yingfanqaq_gptsovits_offline_OpenJTalkG2P_nativeMakeLabels(JNIEnv* env, jobject /*thiz*/,
                                                                  jstring j_text) {
  if (j_text == nullptr) return MakeEmptyStringArray(env);
  const char* text = env->GetStringUTFChars(j_text, nullptr);
  if (!text) return MakeEmptyStringArray(env);

  std::lock_guard<std::mutex> lock(g_ctx.mu);
  if (!g_ctx.loaded) {
    env->ReleaseStringUTFChars(j_text, text);
    return MakeEmptyStringArray(env);
  }

  // text2mecab writes into caller-provided buffer with no bounds checks.
  const size_t in_len = std::strlen(text);
  const size_t buf_len = in_len * 4 + 4096;
  std::vector<char> buff(buf_len);
  buff[0] = '\0';

  text2mecab(buff.data(), text);

  Mecab_analysis(&g_ctx.mecab, buff.data());
  mecab2njd(&g_ctx.njd, Mecab_get_feature(&g_ctx.mecab), Mecab_get_size(&g_ctx.mecab));
  njd_set_pronunciation(&g_ctx.njd);
  njd_set_digit(&g_ctx.njd);
  njd_set_accent_phrase(&g_ctx.njd);
  njd_set_accent_type(&g_ctx.njd);
  njd_set_unvoiced_vowel(&g_ctx.njd);
  njd_set_long_vowel(&g_ctx.njd);
  njd2jpcommon(&g_ctx.jpcommon, &g_ctx.njd);
  JPCommon_make_label(&g_ctx.jpcommon);

  const int label_size = JPCommon_get_label_size(&g_ctx.jpcommon);
  char** label_feat = JPCommon_get_label_feature(&g_ctx.jpcommon);

  jclass stringCls = env->FindClass("java/lang/String");
  jobjectArray out = env->NewObjectArray(label_size > 0 ? label_size : 0, stringCls, nullptr);

  for (int i = 0; i < label_size; i++) {
    const char* s = label_feat[i] ? label_feat[i] : "";
    jstring js = env->NewStringUTF(s);
    env->SetObjectArrayElement(out, i, js);
    env->DeleteLocalRef(js);
  }

  // Reset internal state so this context can be reused.
  JPCommon_refresh(&g_ctx.jpcommon);
  NJD_refresh(&g_ctx.njd);
  Mecab_refresh(&g_ctx.mecab);

  env->ReleaseStringUTFChars(j_text, text);
  return out;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yingfanqaq_gptsovits_offline_OpenJTalkG2P_nativeRelease(JNIEnv* /*env*/, jobject /*thiz*/) {
  std::lock_guard<std::mutex> lock(g_ctx.mu);
  ClearAllLocked();
}
