package com.darkssh.client.terminal;

import android.os.Handler;
import android.os.Looper;
import android.os.Message;

import com.darkssh.client.terminal.emulator.TerminalEmulator;
import com.darkssh.client.terminal.emulator.TerminalSession;
import com.darkssh.client.terminal.emulator.TerminalSessionClient;

import org.jetbrains.annotations.NotNull;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import timber.log.Timber;

/**
 * A TerminalSession that uses SSH transport instead of a local PTY subprocess.
 *
 * <p>Thread-safety: {@link TerminalEmulator} is not thread-safe and is accessed by
 * {@code TerminalView} on the Android main thread (rendering, resize, input). All incoming
 * SSH bytes from {@link #append(byte[], int)} are queued safely from the Relay IO thread and
 * drained into {@link TerminalEmulator#append(byte[], int)} exclusively on the main looper,
 * matching Termux's {@code TerminalSession} threading contract.</p>
 */
public class DarkTerminalSession extends TerminalSession {

    private static final int MSG_NEW_INPUT = 1;
    /** Cap pre-attach / burst queue at 2 MiB so an unattached tab cannot OOM the process. */
    private static final int MAX_PENDING_BYTES = 2 * 1024 * 1024;
    /** Drain at most 64 KiB per main-looper turn so large output bursts never jank/ANR the UI. */
    private static final int MAX_BYTES_PER_DRAIN = 64 * 1024;

    private TerminalEmulator mEmulator;
    private final TerminalSessionClient mClient;
    private final int mTranscriptRows;
    private final Handler mMainThreadHandler = new MainThreadHandler(Looper.getMainLooper());
    private volatile boolean mIsRunning = true;

    /** Thread-safe FIFO queue of incoming SSH output awaiting main-thread processing. */
    private final ArrayDeque<byte[]> mPendingData = new ArrayDeque<>();
    private int mPendingBytes = 0;
    private boolean mDrainScheduled = false;

    /** Callback to receive keyboard input for SSH transport. */
    public interface KeyboardInputListener {
        void onKeyboardInput(byte[] data);
    }

    private volatile KeyboardInputListener mKeyboardListener;

    public DarkTerminalSession(int transcriptRows, TerminalSessionClient client) {
        super("/bin/sh", "/", new String[0], new String[0], transcriptRows, client);
        this.mTranscriptRows = transcriptRows;
        this.mClient = client;
    }

    public void setKeyboardListener(KeyboardInputListener listener) {
        this.mKeyboardListener = listener;
    }

    @Override
    public void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mEmulator == null) {
            Timber.d("DarkTerminalSession: Creating emulator %dx%d", columns, rows);
            mEmulator = new TerminalEmulator(this, columns, rows, cellWidthPixels, cellHeightPixels, mTranscriptRows, mClient);
            // The emulator constructor does not report its size (only resize() does). Report it
            // now so the bridge learns the real size before the PTY is requested (bug-029).
            if (mClient != null) {
                mClient.onTerminalSizeChanged(columns, rows, cellWidthPixels, cellHeightPixels);
            }
            drainPendingOnMain();
        } else {
            mEmulator.resize(columns, rows, cellWidthPixels, cellHeightPixels);
            drainPendingOnMain();
        }
    }

    @Override
    public TerminalEmulator getEmulator() {
        return mEmulator;
    }

    @Override
    public void write(byte[] data, int offset, int count) {
        if (!mIsRunning || count <= 0) return;
        byte[] buf = new byte[count];
        System.arraycopy(data, offset, buf, 0, count);
        KeyboardInputListener listener = mKeyboardListener;
        if (listener != null) {
            listener.onKeyboardInput(buf);
        }
    }

    public void append(byte[] data, int len) {
        if (!mIsRunning || data == null || len <= 0) return;
        byte[] buf = Arrays.copyOf(data, len);
        boolean shouldSchedule;
        synchronized (mPendingData) {
            if (!mIsRunning) return;
            mPendingData.addLast(buf);
            mPendingBytes += len;
            while (mPendingBytes > MAX_PENDING_BYTES && mPendingData.size() > 1) {
                byte[] dropped = mPendingData.removeFirst();
                mPendingBytes -= dropped.length;
            }
            shouldSchedule = !mDrainScheduled;
            if (shouldSchedule) {
                mDrainScheduled = true;
            }
        }
        if (shouldSchedule) {
            mMainThreadHandler.sendEmptyMessage(MSG_NEW_INPUT);
        }
    }

    public void append(byte[] data) {
        if (data == null) return;
        append(data, data.length);
    }

    /**
     * Drains queued SSH output into {@link TerminalEmulator} on the main thread.
     * Processes up to {@link #MAX_BYTES_PER_DRAIN} per message turn and reschedules
     * automatically if more bytes remain.
     */
    void drainPendingOnMain() {
        if (!mIsRunning) return;
        TerminalEmulator emulator = mEmulator;
        if (emulator == null) {
            synchronized (mPendingData) {
                mDrainScheduled = false;
            }
            return;
        }

        List<byte[]> batch = new ArrayList<>();
        int drainedBytes = 0;
        boolean hasMore;
        synchronized (mPendingData) {
            while (!mPendingData.isEmpty() && (drainedBytes == 0 || drainedBytes + mPendingData.peekFirst().length <= MAX_BYTES_PER_DRAIN)) {
                byte[] chunk = mPendingData.removeFirst();
                mPendingBytes -= chunk.length;
                drainedBytes += chunk.length;
                batch.add(chunk);
            }
            hasMore = !mPendingData.isEmpty();
            mDrainScheduled = hasMore;
        }

        if (!batch.isEmpty()) {
            for (byte[] chunk : batch) {
                if (!mIsRunning) return;
                emulator.append(chunk, chunk.length);
            }
            mClient.onTextChanged(DarkTerminalSession.this);
        }

        if (hasMore && mIsRunning) {
            mMainThreadHandler.sendEmptyMessage(MSG_NEW_INPUT);
        }
    }

    /**
     * Call on the main thread when a reconnect has opened a new shell, before its output arrives.
     * Shows what the old shell still had queued, then prepares the screen for the new one.
     */
    public void prepareForNewShell() {
        TerminalEmulator emulator = mEmulator;
        if (!mIsRunning || emulator == null) return;
        boolean pending;
        do {
            drainPendingOnMain();
            synchronized (mPendingData) {
                pending = !mPendingData.isEmpty();
            }
        } while (pending);
        emulator.prepareForNewShell();
        mClient.onTextChanged(DarkTerminalSession.this);
    }

    protected void notifyScreenUpdate() {
        mMainThreadHandler.sendEmptyMessage(MSG_NEW_INPUT);
    }

    public void finish() {
        mIsRunning = false;
        mMainThreadHandler.removeCallbacksAndMessages(null);
        synchronized (mPendingData) {
            mPendingData.clear();
            mPendingBytes = 0;
            mDrainScheduled = false;
        }
    }

    @Override
    public String getTitle() {
        return (mEmulator == null) ? null : mEmulator.getTitle();
    }

    @Override
    public void reset() {
        if (mEmulator != null) {
            mEmulator.reset();
            mClient.onTextChanged(DarkTerminalSession.this);
        }
    }

    @Override
    public String getCwd() {
        return null;
    }

    @Override
    public int getExitStatus() {
        return -1;
    }

    protected void cleanupResources(int exitStatus) {
        // No-op for SSH sessions
    }

    class MainThreadHandler extends Handler {
        MainThreadHandler(Looper looper) {
            super(looper);
        }

        @Override
        public void handleMessage(@NotNull Message msg) {
            if (msg.what == MSG_NEW_INPUT) {
                drainPendingOnMain();
            }
        }
    }
}
