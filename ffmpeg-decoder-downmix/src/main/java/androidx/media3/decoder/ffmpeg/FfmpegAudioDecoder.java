/*
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * This modified decoder module is distributed with NuvioTV under GPL-3.0-only.
 * It is based on AndroidX Media3 decoder_ffmpeg; the original Apache-2.0 notice
 * is preserved below. Additional downmix behavior was adapted from Kodi
 * (GPL-2.0-or-later). See this module's NOTICE.md for provenance details.
 */
/*
 * Copyright (C) 2016 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package androidx.media3.decoder.ffmpeg;

import static com.google.common.base.Preconditions.checkNotNull;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.Util;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.decoder.SimpleDecoder;
import androidx.media3.decoder.SimpleDecoderOutputBuffer;
import java.nio.ByteBuffer;
import java.util.List;

/** FFmpeg audio decoder with optional float output for active FFmpeg downmixing. */
/* package */ final class FfmpegAudioDecoder
    extends SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, FfmpegDecoderException> {

  private static final int INITIAL_OUTPUT_BUFFER_SIZE = 65535 * 2;
  private static final int AC3_FRAME_SAMPLES = 1536;
  private static final long AC3_PTS_RESYNC_THRESHOLD_US = 500_000L;

  // ATSC A/52 Table 5.18: half frame size in 16-bit words for each bitrate code (0..18) at 48 kHz.
  private static final int[] AC3_WORDS_PER_SYNCFRAME_48K = {
    64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 448, 512, 640, 768, 896, 1024, 1152, 1280
  };
  private static final int[] AC3_WORDS_PER_SYNCFRAME_44K1 = {
    69, 87, 104, 121, 139, 174, 208, 243, 278, 348, 417, 487, 557, 696, 835, 975, 1114, 1253, 1393
  };
  private static final int[] AC3_WORDS_PER_SYNCFRAME_32K = {
    96, 120, 144, 168, 192, 240, 288, 336, 384, 480, 576, 672, 768, 960, 1152, 1344, 1536, 1728, 1920
  };

  private static final int AUDIO_DECODER_ERROR_INVALID_DATA = -1;
  private static final int AUDIO_DECODER_ERROR_OTHER = -2;

  // FLAC parsing constants
  private static final byte[] flacStreamMarker = {'f', 'L', 'a', 'C'};
  private static final int FLAC_METADATA_TYPE_STREAM_INFO = 0;
  private static final int FLAC_METADATA_BLOCK_HEADER_SIZE = 4;
  private static final int FLAC_STREAM_INFO_DATA_SIZE = 34;

  private final String codecName;
  @Nullable private final byte[] extraData;
  private final @C.PcmEncoding int outputEncoding;
  private volatile int userCenterMixLevelDb;
  private volatile boolean downmixNormalizationEnabled;
  private volatile boolean ac3DspEnabled = true;
  private volatile int ac3GainDb;
  private volatile int ac3NightModeLevel;
  private volatile int ac3DialogueBoostDb;
  private int outputBufferSize;

  private long nativeContext; // May be reassigned on resetting the codec.
  private boolean hasOutputFormat;
  private long ac3BasePtsUs = C.TIME_UNSET;
  private long ac3EmittedFrameCount;
  private volatile int channelCount;
  private volatile int sampleRate;

  public FfmpegAudioDecoder(
      Format format,
      int numInputBuffers,
      int numOutputBuffers,
      int initialInputBufferSize,
      int outputChannelCount,
      @Nullable String requestedOutputLayoutName,
      @C.PcmEncoding int outputEncoding)
      throws FfmpegDecoderException {
    super(new DecoderInputBuffer[numInputBuffers], new SimpleDecoderOutputBuffer[numOutputBuffers]);
    if (!FfmpegLibrary.isAvailable()) {
      throw new FfmpegDecoderException("Failed to load decoder native libraries.");
    }
    checkNotNull(format.sampleMimeType);
    codecName = checkNotNull(FfmpegLibrary.getCodecName(format.sampleMimeType));
    extraData = getExtraData(format.sampleMimeType, format.initializationData);
    this.outputEncoding = outputEncoding;
    outputBufferSize = INITIAL_OUTPUT_BUFFER_SIZE;
    nativeContext =
        ffmpegInitialize(
            codecName,
            extraData,
            format.sampleRate,
            format.channelCount,
            outputChannelCount,
            requestedOutputLayoutName,
            outputEncoding == C.ENCODING_PCM_FLOAT,
            outputEncoding == C.ENCODING_AC3);
    if (nativeContext == 0) {
      throw new FfmpegDecoderException("Initialization failed.");
    }
    setInitialInputBufferSize(initialInputBufferSize);
  }

  @Override
  public String getName() {
    return "ffmpeg" + FfmpegLibrary.getVersion() + "-" + codecName;
  }

  @Override
  protected DecoderInputBuffer createInputBuffer() {
    return new DecoderInputBuffer(
        DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT,
        FfmpegLibrary.getInputBufferPaddingSize());
  }

  @Override
  protected SimpleDecoderOutputBuffer createOutputBuffer() {
    return new SimpleDecoderOutputBuffer(this::releaseOutputBuffer);
  }

  @Override
  protected FfmpegDecoderException createUnexpectedDecodeException(Throwable error) {
    return new FfmpegDecoderException("Unexpected decode error", error);
  }

  @Override
  @Nullable
  protected FfmpegDecoderException decode(
      DecoderInputBuffer inputBuffer, SimpleDecoderOutputBuffer outputBuffer, boolean reset) {
    if (reset) {
      nativeContext = ffmpegReset(nativeContext, extraData);
      ac3BasePtsUs = C.TIME_UNSET;
      ac3EmittedFrameCount = 0L;
      if (nativeContext == 0) {
        return new FfmpegDecoderException("Error resetting (see logcat).");
      }
    }
    final boolean isAc3Transcode = outputEncoding == C.ENCODING_AC3;
    if (isAc3Transcode && ac3BasePtsUs == C.TIME_UNSET && !inputBuffer.isEndOfStream()) {
      ac3BasePtsUs = inputBuffer.timeUs;
      ac3EmittedFrameCount = 0L;
    }
    ByteBuffer inputData = Util.castNonNull(inputBuffer.data);
    int inputSize = inputData.limit();
    ByteBuffer outputData = outputBuffer.init(inputBuffer.timeUs, outputBufferSize);
    int result =
        ffmpegDecode(
            nativeContext,
            inputData,
            inputSize,
            outputBuffer,
            outputData,
            outputBufferSize,
            userCenterMixLevelDb,
            downmixNormalizationEnabled,
            ac3DspEnabled,
            ac3GainDb,
            ac3NightModeLevel,
            ac3DialogueBoostDb,
            inputBuffer.isEndOfStream());
    if (result == AUDIO_DECODER_ERROR_OTHER) {
      return new FfmpegDecoderException("Error decoding (see logcat).");
    } else if (result == AUDIO_DECODER_ERROR_INVALID_DATA) {
      // Treat invalid data errors as non-fatal to match the behavior of MediaCodec. No output will
      // be produced for this buffer, so mark it as skipped to ensure that the audio sink's
      // position is reset when more audio is produced.
      outputBuffer.shouldBeSkipped = true;
      return null;
    } else if (result == 0) {
      if (isAc3Transcode && hasOutputFormat && !inputBuffer.isEndOfStream()) {
        // Normal AC-3 FIFO accumulation (e.g. 1024-sample AAC / 512-sample DTS waiting to reach
        // 1536 samples). Emit a 0-byte buffer instead of setting shouldBeSkipped=true, because
        // DecoderAudioRenderer treats skippedOutputBufferCount > 0 as a discontinuity and calls
        // audioSink.handleDiscontinuity(), draining the AudioTrack and stalling video every ~60ms.
        outputData = checkNotNull(outputBuffer.data);
        outputData.position(0);
        outputData.limit(0);
        return null;
      }
      // There's no need to output empty buffers before output format is established.
      outputBuffer.shouldBeSkipped = true;
      return null;
    }
    if (!hasOutputFormat) {
      channelCount = ffmpegGetChannelCount(nativeContext);
      sampleRate = ffmpegGetSampleRate(nativeContext);
      if (sampleRate == 0 && "alac".equals(codecName)) {
        checkNotNull(extraData);
        // ALAC decoder did not set the sample rate in earlier versions of FFmpeg. See
        // https://trac.ffmpeg.org/ticket/6096.
        ParsableByteArray parsableExtraData = new ParsableByteArray(extraData);
        parsableExtraData.setPosition(extraData.length - 4);
        sampleRate = parsableExtraData.readUnsignedIntToInt();
      }
      hasOutputFormat = true;
    }
    // Get a new reference to the output ByteBuffer in case the native decode method reallocated the
    // buffer to grow its size.
    outputData = checkNotNull(outputBuffer.data);
    outputData.position(0);
    outputData.limit(result);
    if (isAc3Transcode && sampleRate > 0) {
      if (ac3BasePtsUs == C.TIME_UNSET) {
        ac3BasePtsUs = inputBuffer.timeUs;
        ac3EmittedFrameCount = 0L;
      }
      long expectedPtsUs =
          ac3BasePtsUs + (ac3EmittedFrameCount * AC3_FRAME_SAMPLES * 1_000_000L) / sampleRate;
      if (!inputBuffer.isEndOfStream()
          && Math.abs(inputBuffer.timeUs - expectedPtsUs) > AC3_PTS_RESYNC_THRESHOLD_US) {
        ac3BasePtsUs = inputBuffer.timeUs;
        ac3EmittedFrameCount = 0L;
        expectedPtsUs = inputBuffer.timeUs;
      }
      outputBuffer.timeUs = expectedPtsUs;
      ac3EmittedFrameCount += countAc3SyncFrames(outputData, result);
    }
    return null;
  }

  // Called from native code
  @SuppressWarnings("unused")
  private ByteBuffer growOutputBuffer(SimpleDecoderOutputBuffer outputBuffer, int requiredSize) {
    // Use it for new buffer so that hopefully we won't need to reallocate again
    outputBufferSize = requiredSize;
    return outputBuffer.grow(requiredSize);
  }

  @Override
  public void release() {
    super.release();
    ffmpegRelease(nativeContext);
    nativeContext = 0;
  }

  /** Returns the channel count of output audio. */
  public int getChannelCount() {
    return channelCount;
  }

  /** Returns the sample rate of output audio. */
  public int getSampleRate() {
    return sampleRate;
  }

  /** Returns the encoding of output audio. */
  public @C.PcmEncoding int getEncoding() {
    return outputEncoding;
  }

  /** Sets the center-mix offset in dB relative to stream metadata or the default (-3 dB). */
  public void setUserCenterMixLevelDb(int userCenterMixLevelDb) {
    this.userCenterMixLevelDb = userCenterMixLevelDb;
  }

  /** Enables or disables downmix normalization. */
  public void setDownmixNormalizationEnabled(boolean downmixNormalizationEnabled) {
    this.downmixNormalizationEnabled = downmixNormalizationEnabled;
  }

  /**
   * Configures live pre-encode DSP applied to 5.1 planar float PCM before AC-3 encoding
   * (matching Kodi ActiveAE MODE_TRANSCODE).
   */
  public void setAc3DspParams(
      boolean enabled, int gainDb, int nightModeLevel, int dialogueBoostDb) {
    this.ac3DspEnabled = enabled;
    this.ac3GainDb = gainDb;
    this.ac3NightModeLevel = nightModeLevel;
    this.ac3DialogueBoostDb = dialogueBoostDb;
  }

  /**
   * Returns FFmpeg-compatible codec-specific initialization data ("extra data"), or {@code null} if
   * not required.
   */
  @Nullable
  private static byte[] getExtraData(String mimeType, List<byte[]> initializationData) {
    switch (mimeType) {
      case MimeTypes.AUDIO_AAC:
      case MimeTypes.AUDIO_OPUS:
        return initializationData.get(0);
      case MimeTypes.AUDIO_ALAC:
        return getAlacExtraData(initializationData);
      case MimeTypes.AUDIO_VORBIS:
        return getVorbisExtraData(initializationData);
      case MimeTypes.AUDIO_FLAC:
        return getFlacExtraData(initializationData);
      default:
        // Other codecs do not require extra data.
        return null;
    }
  }

  private static byte[] getAlacExtraData(List<byte[]> initializationData) {
    // FFmpeg's ALAC decoder expects an ALAC atom, which contains the ALAC "magic cookie", as extra
    // data. initializationData[0] contains only the magic cookie, and so we need to package it into
    // an ALAC atom. See:
    // https://ffmpeg.org/doxygen/0.6/alac_8c.html
    // https://github.com/macosforge/alac/blob/master/ALACMagicCookieDescription.txt
    byte[] magicCookie = initializationData.get(0);
    int alacAtomLength = 12 + magicCookie.length;
    ByteBuffer alacAtom = ByteBuffer.allocate(alacAtomLength);
    alacAtom.putInt(alacAtomLength);
    alacAtom.putInt(0x616c6163); // type=alac
    alacAtom.putInt(0); // version=0, flags=0
    alacAtom.put(magicCookie, /* offset= */ 0, magicCookie.length);
    return alacAtom.array();
  }

  private static byte[] getVorbisExtraData(List<byte[]> initializationData) {
    byte[] header0 = initializationData.get(0);
    byte[] header1 = initializationData.get(1);
    byte[] extraData = new byte[header0.length + header1.length + 6];
    extraData[0] = (byte) (header0.length >> 8);
    extraData[1] = (byte) (header0.length & 0xFF);
    System.arraycopy(header0, 0, extraData, 2, header0.length);
    extraData[header0.length + 2] = 0;
    extraData[header0.length + 3] = 0;
    extraData[header0.length + 4] = (byte) (header1.length >> 8);
    extraData[header0.length + 5] = (byte) (header1.length & 0xFF);
    System.arraycopy(header1, 0, extraData, header0.length + 6, header1.length);
    return extraData;
  }

  @Nullable
  private static byte[] getFlacExtraData(List<byte[]> initializationData) {
    for (int i = 0; i < initializationData.size(); i++) {
      byte[] out = extractFlacStreamInfo(initializationData.get(i));
      if (out != null) {
        return out;
      }
    }
    return null;
  }

  @Nullable
  private static byte[] extractFlacStreamInfo(byte[] data) {
    int offset = 0;
    if (arrayStartsWith(data, flacStreamMarker)) {
      offset = flacStreamMarker.length;
    }

    if (data.length - offset == FLAC_STREAM_INFO_DATA_SIZE) {
      byte[] streamInfo = new byte[FLAC_STREAM_INFO_DATA_SIZE];
      System.arraycopy(data, offset, streamInfo, 0, FLAC_STREAM_INFO_DATA_SIZE);
      return streamInfo;
    }

    if (data.length >= offset + FLAC_METADATA_BLOCK_HEADER_SIZE) {
      int type = data[offset] & 0x7F;
      int length =
          ((data[offset + 1] & 0xFF) << 16)
              | ((data[offset + 2] & 0xFF) << 8)
              | (data[offset + 3] & 0xFF);

      if (type == FLAC_METADATA_TYPE_STREAM_INFO
          && length == FLAC_STREAM_INFO_DATA_SIZE
          && data.length >= offset + FLAC_METADATA_BLOCK_HEADER_SIZE + FLAC_STREAM_INFO_DATA_SIZE) {
        byte[] streamInfo = new byte[FLAC_STREAM_INFO_DATA_SIZE];
        System.arraycopy(
            data,
            offset + FLAC_METADATA_BLOCK_HEADER_SIZE,
            streamInfo,
            0,
            FLAC_STREAM_INFO_DATA_SIZE);
        return streamInfo;
      }
    }

    return null;
  }

  private static boolean arrayStartsWith(byte[] data, byte[] prefix) {
    if (data.length < prefix.length) {
      return false;
    }
    for (int i = 0; i < prefix.length; i++) {
      if (data[i] != prefix[i]) {
        return false;
      }
    }
    return true;
  }

  /** Counts complete AC-3 syncframes packed in [0, length) of [buffer]. */
  static int countAc3SyncFrames(ByteBuffer buffer, int length) {
    int offset = 0;
    int count = 0;
    while (offset + 5 <= length) {
      int b0 = buffer.get(offset) & 0xFF;
      int b1 = buffer.get(offset + 1) & 0xFF;
      if (b0 != 0x0B || b1 != 0x77) {
        return 1;
      }
      int fscodFrmsizecod = buffer.get(offset + 4) & 0xFF;
      int frameSize = ac3SyncFrameSizeBytes(fscodFrmsizecod);
      if (frameSize <= 0 || offset + frameSize > length) {
        return 1;
      }
      offset += frameSize;
      count++;
    }
    return (offset == length && count > 0) ? count : 1;
  }

  private static int ac3SyncFrameSizeBytes(int fscodFrmsizecod) {
    int fscod = (fscodFrmsizecod >>> 6) & 0x03;
    int frmsizecod = fscodFrmsizecod & 0x3F;
    int bitrateIndex = frmsizecod >>> 1;
    if (bitrateIndex >= AC3_WORDS_PER_SYNCFRAME_48K.length) {
      return -1;
    }
    switch (fscod) {
      case 0: // 48 kHz
        return AC3_WORDS_PER_SYNCFRAME_48K[bitrateIndex] * 2;
      case 1: // 44.1 kHz
        return (AC3_WORDS_PER_SYNCFRAME_44K1[bitrateIndex] + (frmsizecod & 1)) * 2;
      case 2: // 32 kHz
        return AC3_WORDS_PER_SYNCFRAME_32K[bitrateIndex] * 2;
      default:
        return -1;
    }
  }

  private native long ffmpegInitialize(
      String codecName,
      @Nullable byte[] extraData,
      int rawSampleRate,
      int rawChannelCount,
      int outputChannelCount,
      @Nullable String requestedOutputLayoutName,
      boolean outputFloat,
      boolean transcodeToAc3);

  private native int ffmpegDecode(
      long context,
      ByteBuffer inputData,
      int inputSize,
      SimpleDecoderOutputBuffer decoderOutputBuffer,
      ByteBuffer outputData,
      int outputSize,
      int userCenterMixLevelDb,
      boolean downmixNormalizationEnabled,
      boolean ac3DspEnabled,
      int ac3GainDb,
      int ac3NightModeLevel,
      int ac3DialogueBoostDb,
      boolean endOfStream);

  private native int ffmpegGetChannelCount(long context);

  private native int ffmpegGetSampleRate(long context);

  private native long ffmpegReset(long context, @Nullable byte[] extraData);

  private native void ffmpegRelease(long context);
}
