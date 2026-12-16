// SPDX-License-Identifier: GPL-3.0-or-later
package local.isla.panel;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Single-range requests and responses used to read the archive and its members. */
final class FirmwareRange {
    private static final Pattern RANGE = Pattern.compile("bytes +([0-9]+)-([0-9]+)/([0-9]+|\\*)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern UNSATISFIED = Pattern.compile("bytes +\\*/([0-9]+)",
            Pattern.CASE_INSENSITIVE);

    // Explicit bounded range header. Some CDN edges and proxies reject suffix ranges
    // (bytes=-N) with HTTP 501 even though Device already pins the archive size.
    static String requestHeader(long from, long to) {
        if (from < 0 || to < from)
            throw new IllegalArgumentException("invalid firmware byte range: " + from + "-" + to);
        return "bytes=" + from + "-" + to;
    }

    // Start offset of the final up-to-maxBytes slice of an archive of known length.
    static long tailStart(long size, int maxBytes) {
        if (size <= 0 || maxBytes <= 0)
            throw new IllegalArgumentException("invalid firmware tail: size=" + size + " max=" + maxBytes);
        return Math.max(0L, size - maxBytes);
    }

    // getHeaderField returns only the last value. Ambiguous ranges, like missing ones,
    // neither validate a 206 nor prove on a 416 that the archive changed.
    static String singleContentRange(Map<String, List<String>> headers) {
        String value = null;
        for (Map.Entry<String, List<String>> field : headers.entrySet()) {
            if (!"Content-Range".equalsIgnoreCase(field.getKey())) continue;
            if (value != null || field.getValue().size() != 1) return null;
            value = field.getValue().get(0);
        }
        return value;
    }

    // A different archive is a permanent error. A missing or misplaced range can be retried.
    static boolean sameArchive(String header, long size, long from, long to) throws IOException {
        if (from < 0 || to < from)
            throw new IllegalArgumentException("invalid firmware byte range: " + from + "-" + to);
        Matcher range = RANGE.matcher(header == null ? "" : header.trim());
        if (!range.matches()) throw new IOException("invalid firmware Content-Range");
        try {
            if (!"*".equals(range.group(3)) && Long.parseLong(range.group(3)) != size) return false;
            if (Long.parseLong(range.group(1)) != from || Long.parseLong(range.group(2)) != to)
                throw new IOException("unexpected firmware byte range");
            return true;
        } catch (NumberFormatException e) {
            throw new IOException("invalid firmware Content-Range", e);
        }
    }

    // On HTTP 416, RFC 9110 Content-Range: bytes */TOTAL with TOTAL != size proves the archive changed.
    static boolean unsatisfiedSameArchive(String header, long size) {
        Matcher range = UNSATISFIED.matcher(header == null ? "" : header.trim());
        if (!range.matches()) return true;
        try {
            return Long.parseLong(range.group(1)) == size;
        } catch (NumberFormatException e) {
            return true;
        }
    }

    // Only for fixed-size archive metadata. A short read must reach the network retry
    // path before the ZIP parser can mistake it for a malformed archive.
    static byte[] metadata(InputStream in, int count) throws IOException {
        byte[] data = new byte[count];
        new DataInputStream(in).readFully(data);
        return data;
    }
}
