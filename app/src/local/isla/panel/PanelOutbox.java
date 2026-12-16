// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;

/**
 * Priority-ordered outgoing queue and wire framer for PanelLink.
 *
 * Touch, pointer, key, and orientation events are queued ahead of high-rate motion sensor
 * samples, and TIME packets are emitted strictly in wire order when draining so priority
 * reordering can never misassociate a timestamp with the wrong event.
 */
final class PanelOutbox {
    static final int TIME = 0x4D544449;  // 'IDTM'
    static final int TIME_SIZE = 20;
    static final int MAX_SENSOR_BACKLOG = 8;

    static final class Event {
        final boolean hasTime;
        final long nanos;
        final byte[] payload;

        Event(boolean hasTime, long nanos, byte[] payload) {
            this.hasTime = hasTime;
            this.nanos = nanos;
            this.payload = payload;
        }
    }

    private final ArrayDeque<Event> inputQueue = new ArrayDeque<>();
    private final ArrayDeque<Event> sensorQueue = new ArrayDeque<>();
    private long sentTime;

    void enqueueInput(boolean hasTime, long nanos, byte[] payload) {
        inputQueue.addLast(new Event(hasTime, nanos, payload));
    }

    boolean enqueueSensor(long nanos, byte[] payload) {
        if (sensorQueue.size() > MAX_SENSOR_BACKLOG) return false;
        sensorQueue.addLast(new Event(true, nanos, payload));
        return true;
    }

    boolean isEmpty() {
        return inputQueue.isEmpty() && sensorQueue.isEmpty();
    }

    void reset() {
        inputQueue.clear();
        sensorQueue.clear();
        sentTime = 0;
    }

    /**
     * Drains one priority-ordered batch (input before sensors) into `batch`, framing any
     * required TIME packets in the exact order events will be written to the socket.
     *
     * Requires `batch.length` to be at least `TIME_SIZE + max_payload_size` (68 bytes).
     */
    int drainBatch(byte[] batch) {
        ArrayDeque<Event> q = !inputQueue.isEmpty() ? inputQueue : sensorQueue;
        int len = 0;
        while (!q.isEmpty()) {
            Event next = q.peekFirst();
            boolean emitTime = next.hasTime && next.nanos != sentTime;
            int need = (emitTime ? TIME_SIZE : 0) + next.payload.length;
            if (len > 0 && len + need > batch.length) break;
            if (need > batch.length) {
                throw new IllegalArgumentException("batch buffer too small: " + batch.length + " < " + need);
            }
            q.pollFirst();
            if (emitTime) {
                ByteBuffer.wrap(batch, len, TIME_SIZE).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(TIME).putLong(next.nanos).putLong(0);
                len += TIME_SIZE;
                sentTime = next.nanos;
            }
            System.arraycopy(next.payload, 0, batch, len, next.payload.length);
            len += next.payload.length;
        }
        return len;
    }
}
