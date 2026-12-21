package com.nourose.musicweb.service;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;

/** Serves local audio with byte-range support so <audio> can seek. */
@Service
public class AudioStreamService {

    private static final int BUFFER_SIZE = 64 * 1024;

    public void stream(String contentType, Path file, HttpServletRequest request,
                       HttpServletResponse response) throws IOException {
        long total = Files.size(file);
        long start = 0;
        long end = total <= 0 ? -1 : total - 1;
        boolean partial = false;

        String range = request.getHeader(HttpHeaders.RANGE);
        if (range != null && range.startsWith("bytes=")) {
            if (total <= 0) {
                response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + total);
                response.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
                return;
            }
            String spec = range.substring(6).split(",", 2)[0].trim();
            String[] parts = spec.split("-", 2);
            try {
                if (parts.length != 2) {
                    throw new NumberFormatException("Invalid range: " + spec);
                }
                String startPart = parts[0].trim();
                String endPart = parts[1].trim();
                if (startPart.isBlank()) {
                    long suffix = Long.parseLong(endPart);
                    if (suffix <= 0) throw new NumberFormatException("Invalid suffix");
                    start = Math.max(0, total - suffix);
                    end = total - 1;
                } else {
                    start = Long.parseLong(startPart);
                    end = endPart.isBlank() ? total - 1 : Math.min(Long.parseLong(endPart), total - 1);
                }
                if (start < 0 || start > end || start >= total) {
                    response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + total);
                    response.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
                    return;
                }
                partial = true; // includes bytes=0-
            } catch (NumberFormatException e) {
                response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + total);
                response.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
                return;
            }
        }

        if (total <= 0) {
            response.setStatus(HttpServletResponse.SC_OK);
            response.setContentType(contentType);
            response.setContentLengthLong(0);
            return;
        }

        long length = end - start + 1;
        response.setContentType(contentType);
        response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setContentLengthLong(length);

        if (partial) {
            response.setStatus(HttpServletResponse.SC_PARTIAL_CONTENT);
            response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + total);
        } else {
            response.setStatus(HttpServletResponse.SC_OK);
        }

        if ("HEAD".equalsIgnoreCase(request.getMethod())) {
            return;
        }

        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
             OutputStream out = response.getOutputStream()) {
            channel.position(start);
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(BUFFER_SIZE);
            long remaining = length;
            while (remaining > 0) {
                buffer.clear();
                buffer.limit((int) Math.min(buffer.capacity(), remaining));
                int read = channel.read(buffer);
                if (read < 0) {
                    break;
                }
                out.write(buffer.array(), 0, read);
                remaining -= read;
            }
        }
    }
}
