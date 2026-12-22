package se.lublin.humla.audio;

import java.util.Locale;

/**
 * Diagnostic only: peak and RMS level, in dBFS, of the first few seconds of a spurt, in fixed
 * windows. Feed it the PCM a stage hands on; it reports one line when the spurt's measured span
 * is full or when the spurt ends early. Not thread-safe: one thread feeds it.
 */
public final class SpurtLevelMeter {
    public static final String TAG = "MumlaLevel";
    public static final int WINDOW_MS = 500;
    public static final int WINDOWS = 10;

    private final String mName;
    private final int mSampleRate;
    private final int mWindowSamples;
    private final StringBuilder mLine = new StringBuilder(256);
    private boolean mActive;
    private int mWindow;
    private int mInWindow;
    private int mPeak;
    private double mSumSquares;
    private int mSpurt;

    public SpurtLevelMeter(String name, int sampleRate) {
        mName = name;
        mSampleRate = sampleRate;
        mWindowSamples = sampleRate * WINDOW_MS / 1000;
    }

    /** A new spurt starts: later samples are measured from 0 ms. */
    public void start() {
        mActive = true;
        mSpurt++;
        mWindow = 0;
        mInWindow = 0;
        mPeak = 0;
        mSumSquares = 0;
        mLine.setLength(0);
    }

    public int sampleRate() {
        return mSampleRate;
    }

    public boolean isActive() {
        return mActive;
    }

    /**
     * Measures samples [0, count) of pcm. Returns the finished report when this call fills the
     * last window, else null.
     */
    public String feed(short[] pcm, int count) {
        if (!mActive) {
            return null;
        }
        for (int i = 0; i < count; i++) {
            int s = pcm[i];
            int a = s < 0 ? -s : s;
            if (a > mPeak) {
                mPeak = a;
            }
            mSumSquares += (double) s * s;
            if (++mInWindow == mWindowSamples) {
                closeWindow();
                if (mWindow == WINDOWS) {
                    return finish();
                }
            }
        }
        return null;
    }

    /** The spurt ended: returns the report of what was measured (null if nothing). */
    public String end() {
        if (!mActive) {
            return null;
        }
        if (mInWindow > 0) {
            closeWindow();
        }
        if (mWindow == 0) {
            mActive = false;
            return null;
        }
        return finish();
    }

    private void closeWindow() {
        long from = (long) mWindow * WINDOW_MS;
        long to = from + (long) mInWindow * 1000L / mSampleRate;
        double rms = Math.sqrt(mSumSquares / mInWindow);
        mLine.append(' ').append(from).append('-').append(to).append("ms=")
                .append(format(dbfs(mPeak))).append('/').append(format(dbfs(rms)));
        mWindow++;
        mInWindow = 0;
        mPeak = 0;
        mSumSquares = 0;
    }

    private String finish() {
        mActive = false;
        return mName + " spurt " + mSpurt + " peak/rms dBFS per " + WINDOW_MS + " ms:" + mLine;
    }

    static double dbfs(double amplitude) {
        if (amplitude <= 0) {
            return Double.NEGATIVE_INFINITY;
        }
        return 20.0 * Math.log10(amplitude / 32768.0);
    }

    private static String format(double db) {
        if (Double.isInfinite(db)) {
            return "-inf";
        }
        return String.format(Locale.US, "%.1f", db);
    }
}
