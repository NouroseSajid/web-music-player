package com.nourose.musicweb.service;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RadioStreamServiceTest {

    /** MPEG-1 Layer III, 128 kbps, 44.1 kHz, no padding: 417-byte frames. */
    private static byte[] frame(int fill) {
        byte[] bytes = new byte[417];
        bytes[0] = (byte) 0xFF;
        bytes[1] = (byte) 0xFB;
        bytes[2] = (byte) 0x90;
        bytes[3] = 0x00;
        bytes[4] = (byte) fill;
        return bytes;
    }

    @Test
    void commandSeeksAndEmitsRawFramesWithoutHeaders() {
        List<String> command = RadioStreamService.buildCommand(
                "ffmpeg", Path.of("/music/a.cache"), 2_500);

        int ss = command.indexOf("-ss");
        assertTrue(ss > 0);
        assertEquals("2.500", command.get(ss + 1));
        assertEquals(ss + 2, command.indexOf("-i"));
        assertEquals("/music/a.cache", command.get(ss + 3));
        assertTrue(command.contains("libmp3lame"));
        assertEquals("192k", command.get(command.indexOf("-b:a") + 1));
        assertEquals("44100", command.get(command.indexOf("-ar") + 1));
        assertEquals("2", command.get(command.indexOf("-ac") + 1));
        assertEquals("0", command.get(command.indexOf("-write_xing") + 1));
        assertEquals("0", command.get(command.indexOf("-id3v2_version") + 1));
        assertEquals("mp3", command.get(command.indexOf("-f") + 1));
        assertEquals("pipe:1", command.get(command.size() - 1));
        assertFalse(command.contains("-filter_complex"), "tracks are encoded one at a time");
    }

    @Test
    void commandOmitsSeekAtStartOfTrack() {
        List<String> command = RadioStreamService.buildCommand(
                "ffmpeg", Path.of("/music/a.cache"), 0);
        assertFalse(command.contains("-ss"));
        assertEquals("/music/a.cache", command.get(command.indexOf("-i") + 1));
    }

    @Test
    void frameLengthMatchesMpeg1Layer3Header() {
        assertEquals(417, RadioStreamService.frameLength(frame(0)));
        // Padding bit adds one byte.
        byte[] padded = frame(0);
        padded[2] = (byte) (padded[2] | 0x02);
        assertEquals(418, RadioStreamService.frameLength(padded));
        // Not an MPEG-1 Layer III frame.
        assertEquals(-1, RadioStreamService.frameLength(new byte[]{(byte) 0xFF, (byte) 0xFB, 0x00, 0x00}));
        assertEquals(-1, RadioStreamService.frameLength(new byte[]{0x49, 0x44, 0x33, 0x03}));
    }

    @Test
    void readsConsecutiveFramesAndStopsOnPartialTail() throws IOException {
        byte[] first = frame(1);
        byte[] second = frame(2);
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        stream.write(first);
        stream.write(second);
        stream.write(first, 0, 100); // truncated tail

        ByteArrayInputStream in = new ByteArrayInputStream(stream.toByteArray());
        assertArrayEquals(first, RadioStreamService.readMp3Frame(in));
        assertArrayEquals(second, RadioStreamService.readMp3Frame(in));
        assertNull(RadioStreamService.readMp3Frame(in));
    }

    @Test
    void skipsId3v2TagBeforeFirstFrame() throws IOException {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        stream.write("ID3".getBytes(StandardCharsets.US_ASCII));
        stream.write(new byte[]{4, 0, 0, 0, 0, 0, 10}); // syncsafe size = 10 bytes
        stream.write(new byte[10]);                     // tag payload
        byte[] first = frame(7);
        stream.write(first);

        ByteArrayInputStream in = new ByteArrayInputStream(stream.toByteArray());
        assertArrayEquals(first, RadioStreamService.readMp3Frame(in));
        assertNull(RadioStreamService.readMp3Frame(in));
    }

    @Test
    void unresolvedFfmpegPathIsPassedThrough() {
        assertEquals("ffmpeg", RadioStreamService.resolveFfmpeg(""));
        assertEquals("my-ffmpeg", RadioStreamService.resolveFfmpeg("my-ffmpeg"));
    }
}
