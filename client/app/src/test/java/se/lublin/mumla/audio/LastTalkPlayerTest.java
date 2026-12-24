package se.lublin.mumla.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import se.lublin.humla.audio.RxEngineNative;
import se.lublin.mumla.audio.LastTalkPlayer.Result;

public class LastTalkPlayerTest {
    private static final int BUFFERED = 9_600;

    /** What the store answers to {@code open}, and the pieces it then gives. */
    private long mOpen = 1;
    private int mPieces = 10;
    /** After this many reads somebody talks. */
    private int mTalksAfter = Integer.MAX_VALUE;
    private int mReads;
    private final List<Long> mClosed = new ArrayList<>();

    private final List<FakeSpeaker> mSpeakers = new ArrayList<>();
    private boolean mHasSpeaker = true;
    private boolean mSpeakerIsStuck;
    private boolean mAwake;
    private Runnable mDuringWrite = () -> { };
    private final Deque<Runnable> mTasks = new ArrayDeque<>();

    private final LastTalkPlayer mPlayer = new LastTalkPlayer(new LastTalkPlayer.Source() {
        @Override public long open() {
            mReads = 0;
            return mOpen > 0 ? mOpen++ : mOpen;
        }
        @Override public int read(long handle, short[] pcm) {
            assertFalse("read after close", mClosed.contains(handle));
            if (++mReads > mTalksAfter) return RxEngineNative.REPLAY_INTERRUPTED;
            return mReads <= mPieces ? 960 : RxEngineNative.REPLAY_DONE;
        }
        @Override public void close(long handle) { mClosed.add(handle); }
    }, new LastTalkPlayer.Host() {
        @Override public LastTalkPlayer.Speaker openSpeaker() {
            if (!mHasSpeaker) return null;
            mSpeakers.add(new FakeSpeaker());
            return mSpeakers.get(mSpeakers.size() - 1);
        }
        @Override public void keepAwake(boolean on) { mAwake = on; }
    }, mTasks::add);

    /** Plays only what its buffer does not hold. */
    private final class FakeSpeaker implements LastTalkPlayer.Speaker {
        long written;
        boolean cut;
        boolean released;

        @Override public boolean write(short[] pcm, int samples) {
            assertFalse(released);
            mDuringWrite.run();
            written += samples;
            return true;
        }
        @Override public long played() { return mSpeakerIsStuck ? 0 : Math.max(0, written - BUFFERED); }
        @Override public void cut() { assertFalse(released); cut = true; }
        @Override public void release() { released = true; }
    }

    private void runTasks() {
        while (!mTasks.isEmpty()) mTasks.poll().run();
    }

    private void assertAllOver(int playbacks) {
        assertEquals(playbacks, mClosed.size());
        for (FakeSpeaker s : mSpeakers) assertTrue(s.released);
        assertFalse(mAwake);
    }

    @Test
    public void playsToTheLastSampleAndLetsGo() {
        assertEquals(Result.PLAYING, mPlayer.play());
        assertTrue(mAwake);
        runTasks();
        FakeSpeaker s = mSpeakers.get(0);
        assertEquals(10 * 960, s.played());
        assertFalse(s.cut);
        assertAllOver(1);
    }

    @Test
    public void nothingToPlayAndSomebodyTalkingAreTold() {
        mOpen = RxEngineNative.REPLAY_NOTHING;
        assertEquals(Result.NOTHING_TO_PLAY, mPlayer.play());
        mOpen = RxEngineNative.REPLAY_LIVE;
        assertEquals(Result.SOMEBODY_TALKS, mPlayer.play());
        assertTrue(mTasks.isEmpty());
        assertFalse(mAwake);
    }

    @Test
    public void somebodyTalkingCutsIt() {
        mTalksAfter = 4;
        mPlayer.play();
        runTasks();
        assertEquals(4 * 960, mSpeakers.get(0).written);
        assertTrue(mSpeakers.get(0).cut);
        assertAllOver(1);
    }

    @Test
    public void somebodyTalkingWhileTheLastWordsPlayOutCutsItToo() {
        mTalksAfter = 12;
        mPlayer.play();
        runTasks();
        assertTrue(mSpeakers.get(0).cut);
        assertAllOver(1);
    }

    @Test
    public void stopCutsItAtOnce() {
        mPlayer.play();
        mDuringWrite = () -> {
            mPlayer.stop();
            assertTrue("before the write returns", mSpeakers.get(0).cut);
        };
        runTasks();
        assertEquals(960, mSpeakers.get(0).written);
        assertAllOver(1);
    }

    @Test
    public void stopBeforeItBeganPlaysNothing() {
        mPlayer.play();
        mPlayer.stop();
        runTasks();
        assertTrue(mSpeakers.isEmpty());
        assertAllOver(1);
        mPlayer.stop();
    }

    @Test
    public void playingAgainStartsOver() {
        mPlayer.play();
        mPlayer.play();
        assertTrue(mAwake);
        runTasks();
        assertEquals("one at a time", 1, mSpeakers.size());
        assertAllOver(2);
    }

    /** The first one ends late: it must not end the wake lock of the second. */
    @Test
    public void theEndOfAnOldPlaybackLeavesTheNewOneAlone() {
        mPlayer.play();
        mDuringWrite = () -> {
            mDuringWrite = () -> { };
            mPlayer.play();
        };
        mTasks.poll().run();
        assertTrue(mSpeakers.get(0).cut);
        assertTrue(mAwake);
        runTasks();
        assertAllOver(2);
    }

    @Test
    public void withoutAnOutputItEnds() {
        mHasSpeaker = false;
        mPlayer.play();
        runTasks();
        assertAllOver(1);
    }

    @Test(timeout = 10_000)
    public void aSpeakerThatNeverPlaysDoesNotHangIt() {
        mSpeakerIsStuck = true;
        mPlayer.play();
        runTasks();
        assertAllOver(1);
    }
}
