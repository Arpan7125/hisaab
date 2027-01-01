package hisaab.demo;

import hisaab.Ledger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Who has which accounts, with limits so that one visitor cannot use up the demo. */
@Component
@Profile("demo")
class Rooms implements AutoCloseable {
    /** Why there is no new room. */
    static class Full extends RuntimeException {
        final int status;

        Full(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private final Ledger ledger;
    private final long pace;
    private final int most, perVisitor, perMinute;
    private final long idle, away;
    private final Map<String, Room> rooms = new HashMap<>();
    private final Map<String, Deque<Long>> opened = new HashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().factory());

    Rooms(Ledger ledger, @Value("${hisaab.demo.pace:700}") long pace, @Value("${hisaab.demo.rooms:200}") int most,
          @Value("${hisaab.demo.per-visitor:10}") int perVisitor, @Value("${hisaab.demo.per-minute:15}") int perMinute,
          @Value("${hisaab.demo.idle:15m}") Duration idle, @Value("${hisaab.demo.away:30s}") Duration away) {
        this.ledger = ledger;
        this.pace = pace;
        this.most = most;
        this.perVisitor = perVisitor;
        this.perMinute = perMinute;
        this.idle = idle.toNanos();
        this.away = away.toNanos();
        sweeper.scheduleWithFixedDelay(this::sweep, 30, 30, TimeUnit.SECONDS);
    }

    synchronized Optional<Room> find(String id) {
        return Optional.ofNullable(rooms.get(id));
    }

    /** Opens a room in place of the visitor's old one, or of one that they left. */
    Room open(String visitor, String instead) {
        Room gone = null;
        Room room;
        synchronized (this) {
            long now = System.nanoTime();
            var times = opened.computeIfAbsent(visitor, v -> new ArrayDeque<>());
            while (!times.isEmpty() && now - times.peekFirst() > TimeUnit.MINUTES.toNanos(1)) {
                times.removeFirst();
            }
            if (times.size() >= perMinute) {
                throw new Full(429, "That was a lot of new books. Wait a minute.");
            }
            var mine = rooms.values().stream().filter(r -> r.owner.equals(visitor)).toList();
            gone = instead == null ? null : rooms.get(instead);
            if (gone == null && mine.size() >= perVisitor) {
                gone = mine.stream().filter(r -> r.idleNanos() > away).max(Comparator.comparingLong(Room::idleNanos)).orElseThrow(
                        () -> new Full(429, "Many people on your network are using the demo."));
            }
            if (gone == null && rooms.size() >= most) {
                throw new Full(503, "The demo is full right now.");
            }
            times.addLast(now);
            byte[] id = new byte[12];
            random.nextBytes(id);
            room = new Room("r" + HexFormat.of().formatHex(id), visitor, ledger, pace);
            rooms.put(room.id, room);
            if (gone != null) {
                rooms.remove(gone.id);
            }
        }
        if (gone != null) {
            close(gone);
        }
        try {
            room.begin();
        } catch (RuntimeException e) {
            synchronized (this) {
                rooms.remove(room.id);
            }
            close(room);
            throw e;
        }
        return room;
    }

    void sweep() {
        List<Room> old;
        synchronized (this) {
            old = new ArrayList<>(rooms.values().stream().filter(r -> r.idleNanos() > idle).toList());
            old.forEach(r -> rooms.remove(r.id));
            long now = System.nanoTime();
            opened.values().removeIf(t -> t.isEmpty() || now - t.peekLast() > TimeUnit.MINUTES.toNanos(1));
        }
        old.forEach(Rooms::close);
    }

    /** One room that cannot be removed must not keep the others from being removed. */
    private static void close(Room room) {
        try {
            room.close();
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(Rooms.class).error("Could not remove the books of a visitor", e);
        }
    }

    synchronized int count() {
        return rooms.size();
    }

    @Override
    public void close() {
        sweeper.shutdownNow();
    }
}
