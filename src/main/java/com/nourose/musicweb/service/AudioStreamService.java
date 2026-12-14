package com.nourose.musicweb.service;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/** Serves local audio with byte-range support so <audio> can seek. */
@Service
public class AudioStreamService {

    private static final int BUFFER_SIZE = 64 * 1024;

    public void stream(String contentType, Path file, HttpServletRequest request,
                       HttpServletResponse response) throws IOException {
        long total = Files.size(file);
        long start = 0;
        long end = total - 1;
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
                partial = start > 0 || end < total - 1;
            } catch (NumberFormatException e) {
                response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + total);
                response.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
                return;
            }
        }

        long length = end - start + 1;
        response.setContentType(contentType);
        response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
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

        try (InputStream in = Files.newInputStream(file);
             OutputStream out = response.getOutputStream()) {
            if (start > 0 && in.skip(start) != start) {
                throw new IOException("Could not skip to requested byte range.");
            }
            byte[] buffer = new byte[BUFFER_SIZE];
            long remaining = length;
            while (remaining > 0) {
                int toRead = (int) Math.min(buffer.length, remaining);
                int read = in.read(buffer, 0, toRead);
                if (read < 0) {
                    break;
                }
                out.write(buffer, 0, read);
                remaining -= read;
            }
        }
    }
}
