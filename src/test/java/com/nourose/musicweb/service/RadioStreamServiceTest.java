package com.nourose.musicweb.service;

import com.nourose.musicweb.model.RadioPlan;
import com.nourose.musicweb.model.Track;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RadioStreamServiceTest {

    private static Track local(String id) {
        return Track.local(id, "Title " + id, id + ".mp3", "audio/mpeg").withDuration(60_000L);
    }

    private static RadioPlan plan(RadioPlan.Segment... segments) {
        return new RadioPlan(List.of(segments));
    }

    @Test
    void commandSeeksFirstTrackAndCrossfadesIntoNext() {
        RadioPlan plan = plan(
                new RadioPlan.Segment(local("a"), 2_500, 6_000),
                new RadioPlan.Segment(local("b"), 0, 0));
        List<Path> files = List.of(Path.of("/music/a.cache"), Path.of("/music/b.cache"));

        List<String> command = RadioStreamService.buildCommand("ffmpeg", plan, files);

        int ss = command.indexOf("-ss");
        assertTrue(ss > 0);
        assertEquals("2.500", command.get(ss + 1));
        assertEquals(ss + 2, command.indexOf("-i"));
        assertEquals("/music/a.cache", command.get(ss + 3));
        assertTrue(command.contains("/music/b.cache"));

        String filter = command.get(command.indexOf("-filter_complex") + 1);
        assertTrue(filter.contains("[0:a]aresample=44100"));
        assertTrue(filter.contains("[1:a]aresample=44100"));
        assertTrue(filter.contains("[a0][a1]acrossfade=d=6.000:c1=tri:c2=tri[x1]"));
        assertEquals("[x1]", command.get(command.indexOf("-map") + 1));
        assertTrue(command.contains("libmp3lame"));
        assertEquals("pipe:1", command.get(command.size() - 1));
    }

    @Test
    void zeroFadeUsesConcatAndSingleSegmentMapsFirstInput() {
        RadioPlan cut = plan(
                new RadioPlan.Segment(local("a"), 0, 0),
                new RadioPlan.Segment(local("b"), 0, 0));
        List<String> two = RadioStreamService.buildCommand("ffmpeg", cut,
                List.of(Path.of("/music/a.cache"), Path.of("/music/b.cache")));
        String filter = two.get(two.indexOf("-filter_complex") + 1);
        assertTrue(filter.contains("[a0][a1]concat=n=2:v=0:a=1[x1]"));
        assertFalse(filter.contains("acrossfade"));
        assertFalse(two.contains("-ss"));

        RadioPlan single = plan(new RadioPlan.Segment(local("a"), 0, 0));
        List<String> one = RadioStreamService.buildCommand("ffmpeg", single, List.of(Path.of("/music/a.cache")));
        assertEquals("[a0]", one.get(one.indexOf("-map") + 1));
        String singleFilter = one.get(one.indexOf("-filter_complex") + 1);
        assertFalse(singleFilter.contains("acrossfade"));
        assertFalse(singleFilter.contains("concat"));
    }

    @Test
    void unresolvedFfmpegPathIsPassedThrough() {
        assertEquals("ffmpeg", RadioStreamService.resolveFfmpeg(""));
        assertEquals("my-ffmpeg", RadioStreamService.resolveFfmpeg("my-ffmpeg"));
    }
}
