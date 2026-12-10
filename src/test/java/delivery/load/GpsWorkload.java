package delivery.load;

import delivery.dispatch.DispatchService;
import delivery.dispatch.DispatchService.Courier;
import delivery.dispatch.DispatchService.Point;
import delivery.dispatch.DispatchService.Transport;

import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/** Open-loop, evenly phased GPS sources in a single JVM. Launch manually; see docs/local-workload.md. */
public final class GpsWorkload {
    private static final int COURIERS = 50_000;
    private static final int MEASURED_CYCLES = 3;
    private static final int WARMUP = COURIERS;
    private static final int MEASURED = COURIERS * MEASURED_CYCLES;
    private static final int TOTAL = WARMUP + MEASURED;
    private record Arrival(int sequence, Instant measuredAt) {}
    private static final Arrival END = new Arrival(-1, Instant.EPOCH);

    private final long period;
    private final Clock clock = Clock.systemUTC();
    private final DispatchService dispatch = new DispatchService(clock);
    private final String[] ids = new String[COURIERS];
    private final Instant[] lastTimestamp = new Instant[COURIERS];
    private final Point[][] fixes = new Point[MEASURED_CYCLES + 1][COURIERS];
    // The producer offers once per scheduled fix and records overflow; it never waits for the consumer.
    private final ArrayBlockingQueue<Arrival> arrivals = new ArrayBlockingQueue<>(COURIERS);

    private GpsWorkload(int seconds) {
        if (seconds < 3 || seconds > 5) throw new IllegalArgumentException("Period must be 3, 4 or 5 seconds");
        period = TimeUnit.SECONDS.toNanos(seconds);
        for (int i = 0; i < COURIERS; i++) {
            ids[i] = "courier-" + i;
            dispatch.register(new Courier(ids[i], "city-" + i % 55, Transport.MOTORBIKE, 4.8, 2));
            for (int cycle = 0; cycle < fixes.length; cycle++) {
                fixes[cycle][i] = new Point(55.0 + (i % 1000) * 0.0001 + cycle * 0.00001, 37.0 + (i / 1000) * 0.0001);
            }
        }
    }

    private long offset(int sequence) { return period * sequence / COURIERS; }

    private static void waitUntil(long due) throws InterruptedException {
        long remaining;
        while ((remaining = due - System.nanoTime()) > 0) {
            if (Thread.interrupted()) throw new InterruptedException();
            LockSupport.parkNanos(remaining);
        }
    }

    private static final class Stats {
        final long[] method = new long[MEASURED];
        final long[] scheduled = new long[MEASURED];
        int warmAccepted;
        int accepted;
        int rejected;
        int samples;
        long finished;
    }

    private Stats consume(long start) throws InterruptedException {
        var stats = new Stats();
        for (Arrival arrival; (arrival = arrivals.take()) != END;) {
            int seq = arrival.sequence;
            long offset = offset(seq);
            int courier = seq % COURIERS;
            var id = ids[courier];
            var fix = fixes[seq / COURIERS][courier];
            var measuredAt = arrival.measuredAt;
            long before = System.nanoTime();
            boolean accepted = dispatch.locate(id, fix, measuredAt);
            long after = System.nanoTime();
            if (seq < WARMUP) {
                if (accepted) stats.warmAccepted++;
                continue;
            }
            if (accepted) stats.accepted++;
            else stats.rejected++;
            stats.method[stats.samples] = after - before;
            stats.scheduled[stats.samples] = after - (start + offset);
            stats.samples++;
            stats.finished = after;
        }
        return stats;
    }

    private void run() throws Exception {
        long start = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
        var task = new FutureTask<>(() -> consume(start));
        var worker = new Thread(task, "gps-ingress");
        worker.start();
        int overflow = 0;
        Stats stats;
        try {
            for (int seq = 0; seq < TOTAL; seq++) {
                waitUntil(start + offset(seq));
                Instant measuredAt = clock.instant();
                lastTimestamp[seq % COURIERS] = measuredAt;
                if (!arrivals.offer(new Arrival(seq, measuredAt))) overflow++;
            }
            // Only shutdown may block, after all scheduled arrivals have been offered.
            while (!arrivals.offer(END, 100, TimeUnit.MILLISECONDS)) {
                if (task.isDone()) task.get();
            }
            stats = task.get();
        } finally {
            worker.interrupt();
            worker.join();
        }
        System.out.printf(Locale.ROOT, "couriers=%d period_s=%d warm_accepted=%d measured_offered=%d accepted=%d rejected=%d queue_dropped=%d%n",
                COURIERS, TimeUnit.NANOSECONDS.toSeconds(period), stats.warmAccepted, MEASURED, stats.accepted, stats.rejected, overflow);
        if (overflow != 0 || stats.warmAccepted != WARMUP || stats.accepted != MEASURED || stats.rejected != 0) {
            throw new IllegalStateException("Valid scheduled fixes were lost or rejected");
        }
        // Replay the final fix and one older fix for every hundredth courier after measurement.
        int replayRejected = 0;
        for (int i = 0; i < COURIERS; i += 100) {
            Instant last = lastTimestamp[i];
            Point point = fixes[MEASURED_CYCLES][i];
            if (!dispatch.locate(ids[i], point, last)) replayRejected++;
            if (!dispatch.locate(ids[i], point, last.minusMillis(1))) replayRejected++;
        }
        if (replayRejected != 2 * COURIERS / 100) throw new IllegalStateException("Stale fix accepted");
        double seconds = (stats.finished - (start + period)) / 1e9;
        System.out.printf(Locale.ROOT, "scheduled_per_s=%.2f accepted_per_s=%.2f elapsed_s=%.6f replays_rejected=%d%n",
                COURIERS * 1e9 / period, stats.accepted / seconds, seconds, replayRejected);
        percentiles("locate", stats.method);
        percentiles("scheduled_to_finish", stats.scheduled);
        System.out.printf("java=%s vm=%s os=%s %s processors=%d max_heap_mib=%d%n",
                System.getProperty("java.version"), System.getProperty("java.vm.name"), System.getProperty("os.name"),
                System.getProperty("os.arch"), Runtime.getRuntime().availableProcessors(),
                Runtime.getRuntime().maxMemory() / (1024 * 1024));
    }

    private static void percentiles(String name, long[] nanos) {
        Arrays.sort(nanos);
        long p95 = nanos[(nanos.length * 95 + 99) / 100 - 1];
        long p99 = nanos[(nanos.length * 99 + 99) / 100 - 1];
        System.out.printf(Locale.ROOT, "%s_us p95=%.3f p99=%.3f max=%.3f%n", name,
                p95 / 1e3, p99 / 1e3, nanos[nanos.length - 1] / 1e3);
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 1) throw new IllegalArgumentException("Usage: GpsWorkload [3|4|5]");
        new GpsWorkload(args.length == 0 ? 3 : Integer.parseInt(args[0])).run();
    }
}
