package se.lublin.humla.audio;

import java.util.Arrays;
import java.util.Collection;

/**
 * A simple mixer that downsamples source floating point PCM to shorts, clipping naively.
 * Iterates outer-over-sources with a reusable float accumulator to avoid per-sample Iterator allocation.
 */
public class BasicClippingShortMixer implements IAudioMixer<float[], short[]> {
    private float[] mMixBuffer;
    private float[][] mSourceScratch = new float[4][];

    @Override
    public void mix(Collection<IAudioMixerSource<float[]>> sources, short[] buffer, int bufferOffset,
                    int bufferLength) {
        if (bufferLength <= 0 || sources.isEmpty()) {
            return;
        }
        if (NativeAudio.isAvailable()) {
            int count = sources.size();
            if (mSourceScratch.length < count) {
                mSourceScratch = new float[count][];
            }
            int idx = 0;
            for (IAudioMixerSource<float[]> source : sources) {
                mSourceScratch[idx++] = source.getSamples();
            }
            NativeAudio.mixFloatToShort(mSourceScratch, idx, buffer, bufferOffset, bufferLength);
            return;
        }
        if (mMixBuffer == null || mMixBuffer.length < bufferLength) {
            mMixBuffer = new float[bufferLength];
        } else {
            Arrays.fill(mMixBuffer, 0, bufferLength, 0f);
        }

        final float[] mix = mMixBuffer;
        for (IAudioMixerSource<float[]> source : sources) {
            final float[] samples = source.getSamples();
            final int limit = Math.min(bufferLength, samples.length);
            for (int i = 0; i < limit; i++) {
                mix[i] += samples[i];
            }
        }

        for (int i = 0; i < bufferLength; i++) {
            float sample = mix[i];
            if (sample > 1f) {
                sample = 1f;
            } else if (sample < -1f) {
                sample = -1f;
            }
            buffer[i + bufferOffset] = (short) (sample * Short.MAX_VALUE);
        }
    }
}
