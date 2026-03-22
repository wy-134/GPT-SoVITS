package com.yingfanqaq.gptsovits.offline

import android.content.Context
import java.util.Locale

/**
 * Android-side Japanese G2P that matches GPT-SoVITS desktop pipeline:
 * - Split by non-Japanese marks (same regex as GPT_SoVITS/text/japanese.py)
 * - For each Japanese segment: OpenJTalk frontend -> full-context labels -> prosody symbols ([ ] # _)
 * - Map punctuation to v2 symbols (.,!? etc)
 */
class JapanesePhonemizer(
  private val context: Context,
  private val symbols: SymbolsV2,
) {
  fun textToPhoneIds(text: String): LongArray {
    val phones = g2p(text)
    return phones.map { symbols.idOf(it).toLong() }.toLongArray()
  }

  private fun g2p(text: String): List<String> {
    val norm = textNormalize(text)
    val phones = preprocessJap(norm, withProsody = true)
    return phones.map { postReplacePh(it) }
  }

  private fun textNormalize(text: String): String {
    // Avoid repeated punctuation (matches GPT_SoVITS/text/japanese.py behavior).
    return replaceConsecutivePunctuation(text)
  }

  private fun replaceConsecutivePunctuation(text: String): String {
    val punct = PUNCTUATION_CHARS
    val out = StringBuilder(text.length)
    var lastWasPunct = false
    for (ch in text) {
      val isP = punct.contains(ch)
      if (isP && lastWasPunct) continue
      out.append(ch)
      lastWasPunct = isP
    }
    return out.toString()
  }

  private fun symbolsToJapanese(text: String): String {
    // Keep parity with upstream mapping list (currently only one entry).
    return text.replace("％", "パーセント")
  }

  private fun preprocessJap(textIn: String, withProsody: Boolean): List<String> {
    var text = symbolsToJapanese(textIn)
    text = text.lowercase(Locale.US)

    val sentences = JAPANESE_MARKS.split(text)
    val marks = JAPANESE_MARKS.findAll(text).map { it.value }.toList()

    val out = ArrayList<String>(text.length * 2)
    for (i in sentences.indices) {
      val sentence = sentences[i]
      if (sentence.isNotEmpty() && JAPANESE_CHARS.containsMatchIn(sentence)) {
        if (withProsody) {
          val p = openjtalkG2pProsody(sentence)
          if (p.size >= 2) {
            // Drop ^ and $/? markers to match [1:-1].
            out.addAll(p.subList(1, p.size - 1))
          }
        } else {
          // We only use prosody mode in this app.
          out.addAll(kataLikeG2pFallback(sentence))
        }
      }
      if (i < marks.size) {
        val m = marks[i]
        if (m == " ") continue
        val cleaned = m.replace(" ", "")
        if (cleaned.isNotEmpty()) out.add(cleaned)
      }
    }
    return out
  }

  private fun kataLikeG2pFallback(_sentence: String): List<String> {
    // We intentionally do not implement the non-prosody branch.
    // Keeping a minimal fallback avoids crashing if OpenJTalk is unavailable.
    return emptyList()
  }

  /**
   * Port of pyopenjtalk_g2p_prosody() (espnet) used by GPT_SoVITS/text/japanese.py.
   *
   * Returns: ["^", ..., "$"/"?"].
   */
  private fun openjtalkG2pProsody(sentence: String, dropUnvoicedVowels: Boolean = true): List<String> {
    val labels = OpenJTalkG2P.makeLabels(context, sentence)
    val n = labels.size
    if (n == 0) return emptyList()

    val phones = ArrayList<String>(n * 2)
    for (idx in 0 until n) {
      val lab = labels[idx]
      val m = P3_RE.find(lab) ?: continue
      var p3 = m.groupValues[1]
      if (dropUnvoicedVowels && p3.length == 1 && "AEIOU".contains(p3[0])) {
        p3 = p3.lowercase(Locale.US)
      }

      when (p3) {
        "sil" -> {
          if (idx == 0) {
            phones.add("^")
          } else if (idx == n - 1) {
            val e3 = numericFeature(E3_RE, lab)
            if (e3 == 0) phones.add("$")
            else if (e3 == 1) phones.add("?")
          }
          continue
        }
        "pau" -> {
          phones.add("_")
          continue
        }
        else -> phones.add(p3)
      }

      if (idx + 1 >= n) continue

      val a1 = numericFeature(A1_RE, lab)
      val a2 = numericFeature(A2_RE, lab)
      val a3 = numericFeature(A3_RE, lab)
      val f1 = numericFeature(F1_RE, lab)
      val a2Next = numericFeature(A2_RE, labels[idx + 1])

      // accent phrase border (becomes UNK in v2 symbols, but we keep marker for parity)
      if (a3 == 1 && a2Next == 1 && "aeiouAEIOUNcl".contains(p3)) {
        phones.add("#")
      } else if (a1 == 0 && a2Next == a2 + 1 && a2 != f1) {
        // pitch falling
        phones.add("]")
      } else if (a2 == 1 && a2Next == 2) {
        // pitch rising
        phones.add("[")
      }
    }
    return phones
  }

  private fun numericFeature(re: Regex, s: String): Int {
    val m = re.find(s) ?: return -50
    return m.groupValues[1].toIntOrNull() ?: -50
  }

  private fun postReplacePh(ph: String): String {
    return when (ph) {
      "：" -> ","
      "；" -> ","
      "，" -> ","
      "。" -> "."
      "！" -> "!"
      "？" -> "?"
      "\n" -> "."
      "·" -> ","
      "、" -> ","
      "..." -> "…"
      else -> ph
    }
  }

  companion object {
    private val JAPANESE_CHARS = Regex(
      "[A-Za-z\\d\\u3005\\u3040-\\u30ff\\u4e00-\\u9fff\\uff11-\\uff19\\uff21-\\uff3a\\uff41-\\uff5a\\uff66-\\uff9d]"
    )
    private val JAPANESE_MARKS = Regex(
      "[^A-Za-z\\d\\u3005\\u3040-\\u30ff\\u4e00-\\u9fff\\uff11-\\uff19\\uff21-\\uff3a\\uff41-\\uff5a\\uff66-\\uff9d]"
    )

    // Regexes for prosody extraction (matching python implementation).
    private val P3_RE = Regex("\\-(.*?)\\+")
    private val E3_RE = Regex("!(\\d+)_")
    private val A1_RE = Regex("/A:([0-9\\-]+)\\+")
    private val A2_RE = Regex("\\+(\\d+)\\+")
    private val A3_RE = Regex("\\+(\\d+)/")
    private val F1_RE = Regex("/F:(\\d+)_")

    // Keep parity with `text.symbols.punctuation` used by GPT_SoVITS/text/japanese.py.
    private val PUNCTUATION_CHARS: Set<Char> = setOf('!', '?', '…', ',', '.', '-')
  }
}
