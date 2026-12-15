package com.ytstream.launcher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

public final class LogTailer {

    private final Path file;
    private long position;
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

    public LogTailer(Path file, long startPosition) {
        this.file = file;
        this.position = Math.max(0, startPosition);
    }

    public Path file() {
        return file;
    }

    public List<String> poll() throws IOException {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        long size = Files.size(file);
        if (size < position) {
            position = 0;
            buffer.reset();
        }
        if (size == position) {
            return List.of();
        }
        byte[] chunk = read(size - position);
        if (chunk.length == 0) {
            return List.of();
        }
        buffer.write(chunk, 0, chunk.length);
        byte[] all = buffer.toByteArray();
        int lastNewline = -1;
        for (int i = all.length - 1; i >= 0; i--) {
            if (all[i] == '\n') {
                lastNewline = i;
                break;
            }
        }
        if (lastNewline < 0) {
            return List.of();
        }
        String text = new String(all, 0, lastNewline + 1, StandardCharsets.UTF_8);
        buffer.reset();
        if (lastNewline + 1 < all.length) {
            buffer.write(all, lastNewline + 1, all.length - lastNewline - 1);
        }
        List<String> lines = new ArrayList<>();
        for (String raw : text.split("\n", -1)) {
            String line = raw;
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            if (!line.isEmpty()) {
                lines.add(line);
            }
        }
        return lines;
    }

    private byte[] read(long count) throws IOException {
        int capacity = (int) Math.min(65536, Math.max(1, count));
        ByteBuffer buf = ByteBuffer.allocate(capacity);
        try (SeekableByteChannel channel = Files.newByteChannel(file, StandardOpenOption.READ)) {
            channel.position(position);
            while (buf.hasRemaining() && channel.read(buf) > 0) {
            }
        }
        position += buf.position();
        byte[] data = new byte[buf.position()];
        buf.flip();
        buf.get(data);
        return data;
    }
}
