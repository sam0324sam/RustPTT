package se.lublin.mumla.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class RemoteSpeakersTest {
    private final RemoteSpeakers speakers = new RemoteSpeakers();

    @Test
    public void onlyTalkersInOurChannelCount() {
        speakers.onTalkState(7, true, false);
        assertTrue(speakers.isEmpty());
        speakers.onTalkState(7, true, true);
        assertFalse(speakers.isEmpty());
    }

    /** We changed channel while 7 was talking: its talk end arrives when it is no longer in ours. */
    @Test
    public void talkEndCountsFromAnyChannel() {
        speakers.onTalkState(7, true, true);
        speakers.onTalkState(7, false, false);
        assertTrue(speakers.isEmpty());
    }

    @Test
    public void oneTalkEndLeavesTheOtherTalker() {
        speakers.onTalkState(7, true, true);
        speakers.onTalkState(8, true, true);
        speakers.onTalkState(7, false, false);
        assertFalse(speakers.isEmpty());
        speakers.onTalkState(8, false, true);
        assertTrue(speakers.isEmpty());
    }
}
