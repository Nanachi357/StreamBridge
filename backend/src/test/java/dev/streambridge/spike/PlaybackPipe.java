package dev.streambridge.spike;

import com.sun.jna.platform.win32.*;
import com.sun.jna.ptr.IntByReference;
import java.io.*;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/** Chrome opens this local, single-client byte stream in place of its diagnostic file. */
final class PlaybackPipe extends InputStream {
    private static final int INBOUND_FIRST_INSTANCE = 0x00080001;
    private static final int NONBLOCKING_LOCAL_ONLY = 0x00000009;
    private static final int PIPE_CONNECTED = 535, PIPE_LISTENING = 536;
    private static final int BROKEN_PIPE = 109, NO_DATA = 232;
    private static final long CONNECT_TIMEOUT = Duration.ofSeconds(30).toNanos();
    private static final long IDLE_TIMEOUT = Duration.ofMinutes(2).toNanos();

    final String name = "\\\\.\\pipe\\StreamBridge-" + UUID.randomUUID();
    private final WinNT.HANDLE handle;
    private final byte[] buffer = new byte[64 * 1024];
    private final IntByReference count = new IntByReference();
    private int position, length;
    private Process browser;
    private boolean closed;

    PlaybackPipe() throws IOException {
        handle = Kernel32.INSTANCE.CreateNamedPipe(name, INBOUND_FIRST_INSTANCE, NONBLOCKING_LOCAL_ONLY,
                1, 0, 256 * 1024, 0, null);
        if (WinBase.INVALID_HANDLE_VALUE.equals(handle)) throw new IOException("PLAYBACK_PIPE_CREATE_FAILED");
    }

    void connect(Process process) throws IOException, InterruptedException {
        browser = process;
        long deadline = System.nanoTime() + CONNECT_TIMEOUT;
        while (!Kernel32.INSTANCE.ConnectNamedPipe(handle, null)) {
            int error = Kernel32.INSTANCE.GetLastError();
            if (error == PIPE_CONNECTED) break;
            if (error != PIPE_LISTENING || !process.isAlive() || System.nanoTime() >= deadline) {
                throw new IOException("PLAYBACK_PIPE_CONNECT_FAILED");
            }
            Thread.sleep(50);
        }
        var peer = new WinDef.ULONGByReference();
        if (!Kernel32.INSTANCE.GetNamedPipeClientProcessId(handle, peer)) {
            throw new IOException("PLAYBACK_PIPE_PEER_UNKNOWN");
        }
        long pid = peer.getValue().longValue();
        if (pid != process.pid() && process.descendants().noneMatch(child -> child.pid() == pid)) {
            throw new IOException("PLAYBACK_PIPE_WRONG_CLIENT");
        }
    }

    @Override public int read() throws IOException {
        if (position == length && !fill()) return -1;
        return buffer[position++] & 255;
    }

    @Override public int read(byte[] out, int offset, int requested) throws IOException {
        Objects.checkFromIndexSize(offset, requested, out.length);
        if (requested == 0) return 0;
        if (position == length && !fill()) return -1;
        int amount = Math.min(requested, length - position);
        System.arraycopy(buffer, position, out, offset, amount);
        position += amount;
        return amount;
    }

    private boolean fill() throws IOException {
        long deadline = System.nanoTime() + IDLE_TIMEOUT;
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            boolean ok = Kernel32.INSTANCE.ReadFile(handle, buffer, buffer.length, count, null);
            int error = ok ? 0 : Kernel32.INSTANCE.GetLastError();
            if (ok && count.getValue() > 0) {
                position = 0;
                length = count.getValue();
                return true;
            }
            if (error == BROKEN_PIPE || browser == null || !browser.isAlive()) return false;
            if (error != 0 && error != NO_DATA) throw new IOException("PLAYBACK_PIPE_READ_FAILED");
            if (System.nanoTime() > deadline) throw new IOException("PLAYBACK_PIPE_IDLE_TIMEOUT");
            try {
                Thread.sleep(5);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            }
        }
    }

    @Override public void close() {
        if (!closed) {
            closed = true;
            Kernel32.INSTANCE.CloseHandle(handle);
        }
    }
}
