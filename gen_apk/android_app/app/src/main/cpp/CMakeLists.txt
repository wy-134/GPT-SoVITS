cmake_minimum_required(VERSION 3.22.1)

project(openjtalk_g2p LANGUAGES C CXX)

# OpenJTalk/MeCab 1.11 still contains legacy C++ patterns (e.g. register),
# so C++14 is safer than C++17 for Android NDK builds.
set(CMAKE_CXX_STANDARD 14)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# OpenJTalk 1.11 sources are vendored under android_app/third_party.
set(OPENJTALK_DIR "${CMAKE_CURRENT_LIST_DIR}/../../../../third_party/open_jtalk-1.11")
set(MECAB_SRC_DIR "${OPENJTALK_DIR}/mecab/src")

add_library(
  openjtalk_g2p
  SHARED
  openjtalk_g2p_jni.cpp

  # MeCab (vendored in OpenJTalk)
  ${MECAB_SRC_DIR}/char_property.cpp
  ${MECAB_SRC_DIR}/connector.cpp
  ${MECAB_SRC_DIR}/context_id.cpp
  ${MECAB_SRC_DIR}/dictionary.cpp
  ${MECAB_SRC_DIR}/dictionary_compiler.cpp
  ${MECAB_SRC_DIR}/dictionary_generator.cpp
  ${MECAB_SRC_DIR}/dictionary_rewriter.cpp
  ${MECAB_SRC_DIR}/eval.cpp
  ${MECAB_SRC_DIR}/feature_index.cpp
  ${MECAB_SRC_DIR}/iconv_utils.cpp
  ${MECAB_SRC_DIR}/lbfgs.cpp
  ${MECAB_SRC_DIR}/learner.cpp
  ${MECAB_SRC_DIR}/learner_tagger.cpp
  ${MECAB_SRC_DIR}/libmecab.cpp
  ${MECAB_SRC_DIR}/mecab.cpp
  ${MECAB_SRC_DIR}/nbest_generator.cpp
  ${MECAB_SRC_DIR}/param.cpp
  ${MECAB_SRC_DIR}/string_buffer.cpp
  ${MECAB_SRC_DIR}/tagger.cpp
  ${MECAB_SRC_DIR}/tokenizer.cpp
  ${MECAB_SRC_DIR}/utils.cpp
  ${MECAB_SRC_DIR}/viterbi.cpp
  ${MECAB_SRC_DIR}/writer.cpp

  # OpenJTalk frontend (label generation)
  ${OPENJTALK_DIR}/text2mecab/text2mecab.c
  ${OPENJTALK_DIR}/mecab2njd/mecab2njd.c
  ${OPENJTALK_DIR}/njd/njd.c
  ${OPENJTALK_DIR}/njd/njd_node.c
  ${OPENJTALK_DIR}/njd_set_pronunciation/njd_set_pronunciation.c
  ${OPENJTALK_DIR}/njd_set_digit/njd_set_digit.c
  ${OPENJTALK_DIR}/njd_set_accent_phrase/njd_set_accent_phrase.c
  ${OPENJTALK_DIR}/njd_set_accent_type/njd_set_accent_type.c
  ${OPENJTALK_DIR}/njd_set_unvoiced_vowel/njd_set_unvoiced_vowel.c
  ${OPENJTALK_DIR}/njd_set_long_vowel/njd_set_long_vowel.c
  ${OPENJTALK_DIR}/njd2jpcommon/njd2jpcommon.c
  ${OPENJTALK_DIR}/jpcommon/jpcommon.c
  ${OPENJTALK_DIR}/jpcommon/jpcommon_node.c
  ${OPENJTALK_DIR}/jpcommon/jpcommon_label.c
)

target_include_directories(
  openjtalk_g2p
  PRIVATE
  ${MECAB_SRC_DIR}
  ${OPENJTALK_DIR}/text2mecab
  ${OPENJTALK_DIR}/mecab2njd
  ${OPENJTALK_DIR}/njd
  ${OPENJTALK_DIR}/njd_set_pronunciation
  ${OPENJTALK_DIR}/njd_set_digit
  ${OPENJTALK_DIR}/njd_set_accent_phrase
  ${OPENJTALK_DIR}/njd_set_accent_type
  ${OPENJTALK_DIR}/njd_set_unvoiced_vowel
  ${OPENJTALK_DIR}/njd_set_long_vowel
  ${OPENJTALK_DIR}/njd2jpcommon
  ${OPENJTALK_DIR}/jpcommon
)

# Match the UTF-8 dictionary shipped with pyopenjtalk/open_jtalk_dic_utf_8-1.11 (sys.dic version=102).
target_compile_definitions(
  openjtalk_g2p
  PRIVATE
  # Simulate key configure-time macros from mecab/config.h for Android NDK.
  HAVE_STDINT_H
  HAVE_STDLIB_H
  HAVE_STRING_H
  HAVE_STRINGS_H
  HAVE_MEMORY_H
  HAVE_CTYPE_H
  HAVE_DIRENT_H
  HAVE_OPENDIR
  HAVE_SYS_TYPES_H
  HAVE_SYS_STAT_H
  HAVE_FCNTL_H
  HAVE_UNISTD_H
  HAVE_SYS_MMAN_H
  HAVE_MMAP
  HAVE_GETENV
  HAVE_GETPAGESIZE
  HAVE_SETJMP
  HAVE_SETJMP_H
  STDC_HEADERS

  MECAB_USE_UTF8_ONLY
  CHARSET_UTF_8
  DIC_VERSION=102
  MECAB_DEFAULT_RC=\"dummy\"
  PACKAGE=\"open_jtalk\"
  VERSION=\"1.11\"
)

target_compile_options(
  openjtalk_g2p
  PRIVATE
  $<$<COMPILE_LANGUAGE:CXX>:-std=gnu++14>
  $<$<COMPILE_LANGUAGE:C>:-std=c11>
  -Wall
  -Wno-unused-parameter
  -Wno-unused-variable
  -Wno-unused-function
)

find_library(log-lib log)
target_link_libraries(openjtalk_g2p ${log-lib})
