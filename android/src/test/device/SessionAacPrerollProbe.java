package com.ai.playback.internal;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;

/** Isolated MediaCodec PCM experiment; no playback SDK or physical speaker. */
public final class SessionAacPrerollProbe {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void decode(String input, String output, int channels) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(input);
            int selected = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat candidate = extractor.getTrackFormat(i);
                if ("audio/mp4a-latm".equals(candidate.getString(MediaFormat.KEY_MIME))) {
                    selected = i; format = candidate; break;
                }
            }
            check(selected >= 0, "AAC track missing: " + input);
            extractor.selectTrack(selected);
            codec = MediaCodec.createDecoderByType("audio/mp4a-latm");
            final String name = codec.getName();
            codec.configure(format, null, null, 0);
            codec.start();
            boolean sentEos = false, gotEos = false, outputChecked = false;
            long bytes = 0;
            long deadline = android.os.SystemClock.elapsedRealtime() + 20000;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            try (FileOutputStream target = new FileOutputStream(output)) {
                while (!gotEos && android.os.SystemClock.elapsedRealtime() < deadline) {
                    if (!sentEos) {
                        int index = codec.dequeueInputBuffer(10000);
                        if (index >= 0) {
                            ByteBuffer buffer = codec.getInputBuffer(index);
                            check(buffer != null, "input buffer missing");
                            buffer.clear();
                            int size = extractor.readSampleData(buffer, 0);
                            if (size < 0) {
                                codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                sentEos = true;
                            } else {
                                codec.queueInputBuffer(index, 0, size, Math.max(0, extractor.getSampleTime()), 0);
                                extractor.advance();
                            }
                        }
                    }
                    int index = codec.dequeueOutputBuffer(info, 10000);
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat actual = codec.getOutputFormat();
                        int encoding = actual.containsKey(MediaFormat.KEY_PCM_ENCODING) ?
                            actual.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;
                        check(actual.getInteger(MediaFormat.KEY_SAMPLE_RATE) == 48000 &&
                              actual.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == channels &&
                              encoding == AudioFormat.ENCODING_PCM_16BIT, "unexpected PCM format: " + actual);
                        outputChecked = true;
                    } else if (index >= 0) {
                        ByteBuffer buffer = codec.getOutputBuffer(index);
                        check(buffer != null && info.offset >= 0 && info.size >= 0 &&
                              info.offset + info.size <= buffer.capacity(), "invalid PCM buffer");
                        if (info.size > 0) {
                            byte[] data = new byte[info.size];
                            buffer.position(info.offset); buffer.limit(info.offset + info.size);
                            buffer.get(data); target.write(data); bytes += data.length;
                        }
                        gotEos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        codec.releaseOutputBuffer(index, false);
                    }
                }
            }
            check(gotEos && outputChecked && bytes > 0, "AAC decode incomplete: " + input);
            System.out.println("AAC_DECODE codec=" + name + " bytes=" + bytes + " file=" + input);
        } finally {
            if (codec != null) { try { codec.stop(); } finally { codec.release(); } }
            extractor.release();
        }
    }

    public static void main(String[] args) throws Exception {
        check(args.length >= 3, "remote directory, channel count and test names required");
        int channels = Integer.parseInt(args[1]);
        for (int i = 2; i < args.length; i++) {
            String name = args[i];
            check(name.matches("[a-z0-9-]+"), "invalid test name");
            decode(args[0] + "/" + name + ".aac", args[0] + "/" + name + ".pcm", channels);
        }
        System.out.println("PASS isolated AAC decoder experiment");
    }
}
