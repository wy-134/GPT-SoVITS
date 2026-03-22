package com.yingfanqaq.gptsovits.offline

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

object WavWriter {
  fun writeFloat32MonoToWav(file: File, samples: FloatArray, sampleRate: Int) {
    val pcm = ShortArray(samples.size)
    for (i in samples.indices) {
      val v = min(1.0f, max(-1.0f, samples[i]))
      pcm[i] = (v * Short.MAX_VALUE).toInt().toShort()
    }
    writePcm16Mono(file, pcm, sampleRate)
  }

  private fun writePcm16Mono(file: File, pcm: ShortArray, sampleRate: Int) {
    val numChannels = 1
    val bitsPerSample = 16
    val byteRate = sampleRate * numChannels * bitsPerSample / 8
    val blockAlign = (numChannels * bitsPerSample / 8).toShort()
    val dataSize = pcm.size * 2
    val riffSize = 36 + dataSize

    FileOutputStream(file).use { out ->
      val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
      header.put("RIFF".toByteArray(Charsets.US_ASCII))
      header.putInt(riffSize)
      header.put("WAVE".toByteArray(Charsets.US_ASCII))
      header.put("fmt ".toByteArray(Charsets.US_ASCII))
      header.putInt(16) // PCM
      header.putShort(1) // audio format = PCM
      header.putShort(numChannels.toShort())
      header.putInt(sampleRate)
      header.putInt(byteRate)
      header.putShort(blockAlign)
      header.putShort(bitsPerSample.toShort())
      header.put("data".toByteArray(Charsets.US_ASCII))
      header.putInt(dataSize)
      out.write(header.array())

      val data = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
      for (s in pcm) data.putShort(s)
      out.write(data.array())
      out.flush()
    }
  }
}

