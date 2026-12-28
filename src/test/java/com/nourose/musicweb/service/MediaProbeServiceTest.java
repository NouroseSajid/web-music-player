package com.nourose.musicweb.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MediaProbeServiceTest {

    @Test
    void derivesFfprobeBesideConfiguredFfmpeg() {
        assertEquals("ffprobe", MediaProbeService.resolveFfprobe("", "ffmpeg"));
        assertEquals("/opt/tools/ffprobe",
                MediaProbeService.resolveFfprobe("", "/opt/tools/ffmpeg"));
        assertEquals("/opt/tools/ffmpeg/bin/ffprobe",
                MediaProbeService.resolveFfprobe("", "/opt/tools/ffmpeg/bin/ffmpeg"));
    }

    @Test
    void explicitFfprobePathWins() {
        assertEquals("/custom/ffprobe", MediaProbeService.resolveFfprobe("/custom/ffprobe", "/opt/ffmpeg"));
    }
}
