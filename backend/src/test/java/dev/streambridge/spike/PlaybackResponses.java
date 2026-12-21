package dev.streambridge.spike;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.LongConsumer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Read Chrome events in memory. Only completed, media-typed responses reach the fragment collector. */
final class PlaybackResponses {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_LINE = 8 * 1024 * 1024;
    private static final int MAX_BUFFERED = 64 * 1024 * 1024;
    private final Map<Long, ByteArrayOutputStream> responses = new HashMap<>();
    private final LongConsumer progress;
    private final PlaybackSeek seek;
    private int buffered;
    private int headersType, bytesType, aliveType, urlRequestSource;

    PlaybackResponses() { this(bytes -> {}); }
    PlaybackResponses(LongConsumer progress) { this(progress, null); }
    PlaybackResponses(LongConsumer progress, PlaybackSeek seek) {
        this.progress = progress;
        this.seek = seek;
    }

    void read(InputStream input, PlayedFragments fragments) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8), 65536);
        var line = new StringBuilder();
        char[] chars = new char[65536];
        boolean initialized = false;
        for (int count; (count = reader.read(chars)) != -1;) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            int start = 0;
            for (int i = 0; i <= count; i++) {
                if (i < count && chars[i] != '\n') continue;
                if (line.length() + i - start > MAX_LINE) throw new IOException("PLAYBACK_EVENT_LIMIT");
                line.append(chars, start, i - start);
                if (i == count) break;
                if (!initialized) {
                    initialize(line);
                    initialized = true;
                } else if (event(line, fragments) && fragments.complete() != null) {
                    return;
                }
                line.setLength(0);
                start = i + 1;
            }
        }
        if (initialized && !line.isEmpty() && event(line, fragments) && fragments.complete() != null) return;
        throw new IOException("PLAYBACK_CLOSED_BEFORE_COMPLETE");
    }

    private static int jsonEnd(StringBuilder line) {
        int end = line.length();
        while (end > 0 && (Character.isWhitespace(line.charAt(end - 1)) || line.charAt(end - 1) == ',')) end--;
        return end;
    }

    private void initialize(StringBuilder line) throws IOException {
        var constants = JSON.readTree(line.substring(0, jsonEnd(line)) + "}").path("constants");
        var types = constants.path("logEventTypes");
        headersType = types.path("HTTP_TRANSACTION_READ_RESPONSE_HEADERS").asInt(-1);
        bytesType = types.path("URL_REQUEST_JOB_FILTERED_BYTES_READ").asInt(-1);
        aliveType = types.path("REQUEST_ALIVE").asInt(-1);
        urlRequestSource = constants.path("logSourceType").path("URL_REQUEST").asInt(-1);
        if (headersType < 0 || bytesType < 0 || aliveType < 0 || urlRequestSource < 0) {
            throw new IOException("PLAYBACK_UNSUPPORTED_CHROME_EVENTS");
        }
    }

    private boolean needed(int type) {
        return type == headersType || !responses.isEmpty() && (type == bytesType || type == aliveType);
    }

    private boolean event(StringBuilder line, PlayedFragments fragments) throws IOException {
        int end = jsonEnd(line);
        if (end == 0 || line.charAt(0) != '{') return false;
        // Chrome normally puts type last. Skip unrelated socket bodies without decoding their JSON.
        int key = line.lastIndexOf(",\"type\":");
        if (key >= 0) {
            int start = key + 8, pos = start;
            while (pos < end && Character.isDigit(line.charAt(pos))) pos++;
            if (pos > start && pos - start <= 6 && pos == end - 1 && line.charAt(pos) == '}'
                    && !needed(Integer.parseInt(line, start, pos, 10))) return false;
        }
        var event = JSON.readTree(line.substring(0, end));
        int type = event.path("type").asInt(-1);
        if (!needed(type)) return false;
        var source = event.path("source");
        long id = source.path("id").asLong(-1);
        if (id <= 0 || source.path("type").asInt(-1) != urlRequestSource) return false;
        if (type == headersType) {
            headers(id, event.path("params").path("headers"));
            if (seek != null && !responses.isEmpty()) seek.busy();
            return false;
        }
        var response = responses.get(id);
        if (response == null) return false;
        if (type == bytesType) {
            append(response, event.path("params"));
            return false;
        }
        if (event.path("phase").asInt(-1) != 2) return false;
        responses.remove(id);
        buffered -= response.size();
        if (response.size() == 0) return false;
        long previous = fragments.bytes();
        boolean intact = fragments.acceptResponse(response.toByteArray());
        if (fragments.bytes() == previous) return false;
        progress.accept(fragments.bytes());
        if (seek != null && intact && responses.isEmpty()) seek.advance();
        return true;
    }

    private void headers(long id, JsonNode headers) throws IOException {
        var previous = responses.remove(id);
        if (previous != null) buffered -= previous.size();
        boolean success = false, denied = false, media = false;
        for (var item : headers) {
            String header = item.asString("");
            if (header.startsWith("HTTP/")) {
                success = header.matches("HTTP/[^ ]+ 200(?: .*)?");
                denied = header.matches("HTTP/[^ ]+ (?:401|403|410)(?: .*)?");
            }
            if (header.regionMatches(true, 0, "content-type:", 0, 13)) {
                media = SabrWire.isContentType(header.substring(13).strip());
            }
        }
        if (denied && media) throw new IOException("SABR_SERVER_REFUSED");
        if (success && media) {
            if (responses.size() >= 64) throw new IOException("PLAYBACK_CONCURRENCY_LIMIT");
            responses.put(id, new ByteArrayOutputStream());
        }
    }

    private void append(ByteArrayOutputStream response, JsonNode params) throws IOException {
        int length = params.path("byte_count").asInt(-1);
        if (length < 0 || length > PlayedFragments.MAX_RESPONSE - response.size() || length > MAX_BUFFERED - buffered) {
            throw new IOException("PLAYBACK_RESPONSE_LIMIT");
        }
        byte[] bytes = params.path("bytes").binaryValue();
        if (bytes == null || bytes.length != length) throw new IOException("PLAYBACK_INVALID_EVENT");
        buffered += length;
        response.writeBytes(bytes);
    }
}
